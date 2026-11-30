"""Launch lower-privilege Android service processes for an APK session."""

from contextlib import contextmanager
from dataclasses import dataclass
import json
from pathlib import Path
import re
import socket
import subprocess
import sys
from tempfile import TemporaryDirectory
from threading import Event, Thread


_TOKEN = re.compile(rb"[0-9a-f]{32}")
_JAVA_NAME = re.compile(rb"[A-Za-z_$][A-Za-z0-9_$]*(?:\.[A-Za-z_$][A-Za-z0-9_$]*)+")
_MAX_CHILDREN = 8
_FIRST_ISOLATED_UID = 99000


def _path_filter(operation, path):
    return f"({operation} {json.dumps(str(path), ensure_ascii=False)})"


def _sandbox(root, read_roots, loader, guest, binder_name, binder_sockets, socket_inodes, token):
    root_filter = _path_filter("subpath", root)
    broker_filter = _path_filter("subpath", binder_sockets.resolve(strict=True))
    inode_filter = _path_filter("subpath", socket_inodes.resolve(strict=True))
    host_libraries = '(subpath "/System/Library") (subpath "/usr/lib")'
    devices = '(literal "/dev/null") (literal "/dev/zero") (literal "/dev/random") (literal "/dev/urandom")'
    reads = " ".join(_path_filter("subpath", item) for item in read_roots)
    executables = " ".join(_path_filter("literal", path) for path in (loader, loader.with_name("aim-lock-holder"), guest))
    locks = f'(global-name-prefix "dev.aim.posix.{token}.")'
    return "\n".join((
        '(version 1)', '(deny default)',
        '(allow file-read* (literal "/"))',  # dyld opens a directory handle before resolving its shared cache.
        '(allow file-read-metadata sysctl-read)',
        '(allow file-read-xattr (xattr "dev.aim.ashmem"))',  # Read protection on a transferred anonymous region.
        f'(allow file-read* {root_filter} {broker_filter} {inode_filter} {host_libraries} {devices} {reads} {executables})',
        f'(allow file-map-executable {root_filter} {host_libraries} {reads} {executables})',
        f'(allow file-write* {root_filter} {inode_filter} (literal "/dev/null"))',
        f'(allow process-exec {executables})',
        '(allow process-fork)',
        '(allow process-info* signal (target same-sandbox))',
        f'(allow mach-lookup (global-name {json.dumps(binder_name)}) {locks})',
        f'(allow mach-register {locks})',
        # Only this session's Binder file-descriptor transport and the child's local IPC.
        f'(allow network-outbound (remote unix-socket {broker_filter}) (remote unix-socket {root_filter}))',
        f'(allow network-bind network-inbound (local unix-socket {root_filter}))',
    ))


@dataclass
class _Child:
    process: subprocess.Popen
    directory: TemporaryDirectory
    uid: int


class _IsolatedProcesses:
    def __init__(self, launch, stop_guest):
        self.launch = launch
        self.stop_guest = stop_guest
        self.children = {}

    def stop(self, token):
        child = self.children.pop(token, None)
        if child is None:
            return False
        try:
            # The inherited pipe also ends the guest if this launcher is killed.
            child.process.stdin.close()
            try:
                child.process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                self.stop_guest(child.process)
        finally:
            child.directory.cleanup()
        return True

    def reap(self):
        for token, child in tuple(self.children.items()):
            if child.process.poll() is not None:
                self.stop(token)

    def dispatch(self, request):
        if not request.endswith(b"\n") or len(request) > 512:
            return False
        fields = request[:-1].split(b" ")
        if len(fields) < 2 or not _TOKEN.fullmatch(fields[1]):
            return False
        action, token = fields[:2]
        if action == b"stop" and len(fields) == 2:
            return self.stop(token)
        if (action != b"start" or len(fields) != 4 or token in self.children
                or len(self.children) >= _MAX_CHILDREN or not all(map(_JAVA_NAME.fullmatch, fields[2:]))):
            return False
        allocated = {child.uid for child in self.children.values()}
        uid = next(candidate for candidate in range(_FIRST_ISOLATED_UID, _FIRST_ISOLATED_UID + _MAX_CHILDREN)
                   if candidate not in allocated)
        self.children[token] = self.launch(token.decode(), fields[2].decode(), fields[3].decode(), uid)
        return True


def _prepare_child(parent, root, guest_files):
    read_roots = []
    entries = []
    for line in (parent / "path-map").read_text().splitlines():
        kind, mount, directory = line.split("\t")
        if kind in ("root", "ro"):
            path = Path(directory).resolve(strict=True)
            entries.append(line)
            read_roots.append(path)
        elif mount.count("/") == 1:
            path = root / mount[1:]
            path.mkdir()
            entries.append(f"{kind}\t{mount}\t{path}")

    data = root / "data/local/tmp"
    data.mkdir(parents=True)
    (root / "data/user/0").mkdir(parents=True)
    (root / "storage/emulated/0").mkdir(parents=True)
    (root / "dev/__properties__").mkdir()
    (root / "dev/socket").mkdir()
    for mount in (*guest_files, "/linkerconfig/ld.config.txt", "/dev/__properties__/property_info"):
        path = parent / mount.lstrip("/")
        entries.append(f"ro\t{mount}\t{path}")
        read_roots.append(path)
    path_map = root / "path-map"
    path_map.write_text("\n".join(entries) + "\n")
    return path_map, read_roots


@contextmanager
def isolated_processes(endpoint, parent, guest_command, environment, binder_name, binder_sockets, socket_inodes, stop_guest,
                       graphics_roots=()):
    loader = Path(guest_command[0]).resolve(strict=True)

    def launch(token, owner, service, uid):
        directory = TemporaryDirectory(prefix="stone-isolated-", dir="/tmp")
        try:
            root = Path(directory.name).resolve(strict=True)
            path_map, read_roots = _prepare_child(parent, root, (
                "/data/local/tmp/stone-apk-guest", "/data/local/tmp/bootstrap.dex", "/data/local/tmp/boot.properties",
            ))
            profile = root / "worker.sb"
            profile.write_text(_sandbox(root, (*read_roots, *graphics_roots), loader,
                parent / "data/local/tmp/stone-apk-guest", binder_name, binder_sockets, socket_inodes, token))
            host_tmp = root / "host-tmp"
            host_tmp.mkdir()
            # Preserve runner options but start an independent mount and PID namespace.
            command = list(guest_command)
            command[command.index("--path-map") + 1] = path_map
            command[command.index("--cache") + 1] = root / "translated"
            process = subprocess.Popen(["/usr/bin/sandbox-exec", "-f", profile, *command], cwd=root,
                stdin=subprocess.PIPE, stdout=sys.stderr, start_new_session=True, env={
                    **environment, "TMPDIR": str(host_tmp), "STONE_ISOLATED_TOKEN": token,
                    "AIM_PRIVATE_POSIX_NAMESPACE": token,
                    "STONE_ISOLATED_OWNER": owner, "STONE_ISOLATED_SERVICE": service, "STONE_ISOLATED_UID": str(uid),
                })
            return _Child(process, directory, uid)
        except BaseException:
            directory.cleanup()
            raise

    children = _IsolatedProcesses(launch, stop_guest)
    done = Event()
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
        listener.bind(str(endpoint))
        listener.listen(_MAX_CHILDREN)
        listener.settimeout(0.2)

        def serve():
            try:
                while not done.is_set():
                    children.reap()
                    try:
                        peer, _ = listener.accept()
                    except socket.timeout:
                        continue
                    with peer:
                        peer.settimeout(1)
                        try:
                            with peer.makefile("rb") as stream:
                                accepted = children.dispatch(stream.readline(513))
                            peer.sendall(b"1" if accepted else b"0")
                        except (OSError, ValueError) as error:
                            print(f"Stone isolated service request failed: {error}", file=sys.stderr)
            finally:
                for token in tuple(children.children):
                    children.stop(token)

        worker = Thread(target=serve, name="Stone isolated services")
        worker.start()
        try:
            yield
        finally:
            done.set()
            worker.join()
