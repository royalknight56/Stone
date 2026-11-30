"""Bridge Android's private dnsproxyd socket to the macOS system resolver."""

from contextlib import contextmanager
import os
from pathlib import Path
import socket
import socketserver
import struct
from threading import BoundedSemaphore, Thread


# Android 16's DnsProxyListener.cpp and Bionic's netdb.h define the wire ABI.
# Android uses Linux sockaddr layouts even when Stone is hosted by Darwin.
_SUCCESS = b"222\0"
_FAILURE = b"401\0"
_MAX_REQUEST = 1024
_QUERY_LIMIT = 12
_LOCAL_NAMESERVERS = 1 << 31
_HOST_NETWORK_ID = 100  # One host network, as exposed by ArtConnectivity.
_FAMILIES = {0: socket.AF_UNSPEC, 2: socket.AF_INET, 10: socket.AF_INET6}
_TYPES = {0: 0, 1: socket.SOCK_STREAM, 2: socket.SOCK_DGRAM, 3: socket.SOCK_RAW}
_ANDROID_FAMILY = {value: key for key, value in _FAMILIES.items()}
_ANDROID_TYPE = {value: key for key, value in _TYPES.items()}
_FLAGS = {
    0x001: socket.AI_PASSIVE,
    0x002: socket.AI_CANONNAME,
    0x004: socket.AI_NUMERICHOST,
    0x008: socket.AI_NUMERICSERV,
    0x100: socket.AI_ALL,
    0x400: socket.AI_ADDRCONFIG,
    0x800: socket.AI_V4MAPPED,
}
_KNOWN_FLAGS = sum(_FLAGS)
_ERRORS = {
    socket.EAI_AGAIN: 2,
    socket.EAI_BADFLAGS: 3,
    socket.EAI_FAIL: 4,
    socket.EAI_FAMILY: 5,
    socket.EAI_MEMORY: 6,
    socket.EAI_NONAME: 8,
    socket.EAI_SERVICE: 9,
    socket.EAI_SOCKTYPE: 10,
}


def _blob(data):
    return struct.pack("!I", len(data)) + data


def _cstring(name):
    return name.encode("idna") + b"\0" if name else b""


def _sockaddr(family, address):
    prefix = struct.pack("<H", _ANDROID_FAMILY[family])
    host, port, *extra = address
    port_bytes = struct.pack("!H", port)
    if family == socket.AF_INET:
        return prefix + port_bytes + socket.inet_pton(family, host) + bytes(8)
    flowinfo, scope = extra
    return (prefix + port_bytes + struct.pack("!I", flowinfo)
            + socket.inet_pton(family, host) + struct.pack("<I", scope))


def _address_info(arguments):
    host, service, *hints = arguments
    flags, family, kind, protocol = map(int, hints)
    if (flags, family, kind, protocol) == (-1, -1, -1, -1):
        flags = family = kind = protocol = 0
    if flags & ~_KNOWN_FLAGS or protocol < 0 or protocol > 255:
        raise ValueError("invalid resolver hints")
    host_flags = 0
    for android_flag, host_flag in _FLAGS.items():
        if flags & android_flag:
            host_flags |= host_flag
    resolved = socket.getaddrinfo(
        None if host == b"^" else host,
        None if service == b"^" else service,
        _FAMILIES[family], _TYPES[kind], protocol, host_flags,
    )
    response = bytearray(_SUCCESS)
    for family, kind, protocol, canonical, address in resolved:
        response.extend(struct.pack("!IIIII", 1, flags, _ANDROID_FAMILY[family],
                                    _ANDROID_TYPE[kind], protocol))
        response.extend(_blob(_sockaddr(family, address)))
        response.extend(_blob(_cstring(canonical)))
    response.extend(struct.pack("!I", 0))
    return response


def _host_by_address(arguments):
    address, size, family = arguments
    family = int(family)
    host_family = _FAMILIES[family]
    ip = socket.inet_pton(host_family, address.decode("ascii"))
    if len(ip) != int(size):
        raise ValueError("invalid address length")
    host = socket.inet_ntop(host_family, ip)
    sockaddr = (host, 0) if host_family == socket.AF_INET else (host, 0, 0, 0)
    name, _ = socket.getnameinfo(sockaddr, socket.NI_NAMEREQD | socket.NI_NUMERICSERV)
    # hostent lengths are big-endian, and each wire address occupies 16 bytes.
    return (_SUCCESS + _blob(_cstring(name)) + struct.pack("!III", 0, family, len(ip))
            + _blob(ip.ljust(16, b"\0")) + struct.pack("!I", 0))


class _Request(socketserver.BaseRequestHandler):
    def handle(self):
        self.request.settimeout(5)
        try:
            data = self.read_command()
            command, *arguments, network = data.split()
            net_id = int(network)
            if (not 0 <= net_id < 1 << 32
                    or (net_id & ~_LOCAL_NAMESERVERS) not in (0, _HOST_NETWORK_ID)):
                raise ValueError("unknown Android network")
            if command == b"getaddrinfo":
                response = _address_info(arguments)
            elif command == b"gethostbyaddr":
                response = _host_by_address(arguments)
            else:
                raise ValueError("unsupported Android resolver command")
        except socket.gaierror as error:
            response = _FAILURE + _blob(struct.pack("<i", _ERRORS.get(error.errno, 4)))
        except (KeyError, OSError, ValueError):
            response = _FAILURE + _blob(struct.pack("<i", 4))
        try:
            self.request.sendall(response)
        except OSError:
            pass  # The guest can abandon a lookup.

    def read_command(self):
        command = bytearray()
        while len(command) < _MAX_REQUEST:
            chunk = self.request.recv(_MAX_REQUEST - len(command))
            if not chunk:
                break
            head, end, _ = chunk.partition(b"\0")
            command.extend(head)
            if end:
                return bytes(command)
        raise ValueError("invalid Android resolver command")


class _Server(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
    daemon_threads = True
    block_on_close = False

    def __init__(self, path):
        self.pending = BoundedSemaphore(_QUERY_LIMIT)
        super().__init__(str(path), _Request)

    def process_request(self, request, client):
        if not self.pending.acquire(blocking=False):
            self.shutdown_request(request)
            return
        try:
            super().process_request(request, client)
        except BaseException:
            self.pending.release()
            raise

    def process_request_thread(self, request, client):
        try:
            super().process_request_thread(request, client)
        finally:
            self.pending.release()


@contextmanager
def android_dns_proxy(path):
    """Serve one Stone session. The caller owns the enclosing private directory."""
    with _Server(path) as server:
        try:
            # The guest connects with its unprivileged Android application UID.
            os.chmod(path, 0o666)
            worker = Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True)
            worker.start()
            try:
                yield
            finally:
                server.shutdown()
                worker.join()
        finally:
            Path(path).unlink(missing_ok=True)
