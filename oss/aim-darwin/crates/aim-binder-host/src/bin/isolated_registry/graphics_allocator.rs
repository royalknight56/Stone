//! Android Gralloc5 allocator over the session's framework Binder.
//!
//! The wire format is Android 16's frozen android.hardware.graphics.allocator
//! V2. The AIM mapper and EGL driver use the same handle and shared metadata.

use std::fs::{self, File, OpenOptions};
use std::io;
use std::os::fd::{AsFd, AsRawFd};
use std::os::unix::fs::OpenOptionsExt;
use std::sync::atomic::{AtomicU32, Ordering};

use aim_binder_driver::File as BinderFile;
use aim_binder_host::local::{Call, Reply, Service};
use aim_binder_host::parcel::{
    BAD_VALUE, EX_SERVICE_SPECIFIC, Exception, Parcel, Reader, StatusCode, UNKNOWN_TRANSACTION,
};
use aim_gralloc::metadata::{MAX_RESERVED_SIZE, SharedMetadata};
use aim_gralloc::{Descriptor, Handle, Layout, Unsupported};

pub(super) const DESCRIPTOR: &str = "android.hardware.graphics.allocator.IAllocator";
pub(super) const INSTANCE: &str = "android.hardware.graphics.allocator.IAllocator/default";
pub(super) const MAPPER_INSTANCE: &str = "mapper/aim";
const MAPPER_SUFFIX: &str = "aim";
const ALLOCATOR_VERSION: i32 = 2;
const ALLOCATOR_HASH: &str = "9499fec09c544e9de5be3c87125721600f8ade66";
const ALLOCATE: u32 = 1;
const ALLOCATE2: u32 = 2;
const IS_SUPPORTED: u32 = 3;
const GET_MAPPER_SUFFIX: u32 = 4;
const GET_INTERFACE_HASH: u32 = 16_777_214;
const GET_INTERFACE_VERSION: u32 = 16_777_215;

const BAD_DESCRIPTOR: i32 = 0;
const NO_RESOURCES: i32 = 1;
const UNSUPPORTED: i32 = 2;
const MAX_BATCH_COUNT: i32 = 64;
const MAX_BATCH_BYTES: u64 = 512 * 1024 * 1024;

pub(super) struct Allocator {
    pid: u32,
    next_id: AtomicU32,
}

impl Allocator {
    pub(super) fn new(pid: i32) -> Self {
        Self {
            pid: pid as u32,
            next_id: AtomicU32::new(1),
        }
    }

    fn allocate(&self, descriptor: &BufferDescriptor, count: i32) -> Result<Parcel, i32> {
        if count <= 0 {
            return Err(BAD_DESCRIPTOR);
        }
        let layout = descriptor.layout()?;
        let probe = Handle::new(&descriptor.layout_request, &layout, 0);
        if count > MAX_BATCH_COUNT || probe.total_size() > MAX_BATCH_BYTES / count as u64 {
            return Err(NO_RESOURCES);
        }

        let mut reply = Parcel::new();
        reply.write_no_exception();
        reply.write_i32(1); // Non-null AllocationResult.
        let start = reply.position();
        reply.write_i32(0);
        reply.write_i32(layout.stride as i32);
        reply.write_i32(count);
        for _ in 0..count {
            let id =
                u64::from(self.pid) << 32 | u64::from(self.next_id.fetch_add(1, Ordering::Relaxed));
            let handle = Handle::new(&descriptor.layout_request, &layout, id);
            let file = create_buffer(&handle, &descriptor.name).map_err(|_| NO_RESOURCES)?;
            let capability =
                aim_binder_host::server::file_from_fd(file.as_fd()).ok_or(NO_RESOURCES)?;
            write_handle(&mut reply, &handle, capability);
        }
        reply.set_i32_at(start, (reply.position() - start) as i32);
        Ok(reply)
    }
}

impl Service for Allocator {
    fn descriptor(&self) -> &str {
        DESCRIPTOR
    }

    fn transact(&self, call: &mut Call<'_>) -> Reply {
        call.data.enforce_interface(DESCRIPTOR)?;
        if call.is_oneway() {
            return Err(BAD_VALUE);
        }
        let mut reply = Parcel::new();
        reply.write_no_exception();
        match call.code {
            ALLOCATE => {
                let len = usize::try_from(call.data.read_i32()?).map_err(|_| BAD_VALUE)?;
                call.data.skip(len)?;
                call.data.read_i32()?;
                require_end(&call.data)?;
                return Ok(allocation_error(UNSUPPORTED)); // Gralloc4 opaque descriptors.
            }
            ALLOCATE2 => {
                let descriptor = BufferDescriptor::read(&mut call.data)?;
                let count = call.data.read_i32()?;
                require_end(&call.data)?;
                return Ok(self
                    .allocate(&descriptor, count)
                    .unwrap_or_else(allocation_error));
            }
            IS_SUPPORTED => {
                let descriptor = BufferDescriptor::read(&mut call.data)?;
                reply.write_bool(descriptor.layout().is_ok());
            }
            GET_MAPPER_SUFFIX => reply.write_string16(Some(MAPPER_SUFFIX)),
            GET_INTERFACE_VERSION => reply.write_i32(ALLOCATOR_VERSION),
            GET_INTERFACE_HASH => reply.write_string16(Some(ALLOCATOR_HASH)),
            _ => return Err(UNKNOWN_TRANSACTION),
        }
        require_end(&call.data)?;
        Ok(reply)
    }
}

struct BufferDescriptor {
    name: [u8; 128],
    layout_request: Descriptor,
    has_additional_options: bool,
}

impl BufferDescriptor {
    fn read(data: &mut Reader<'_>) -> Result<Self, StatusCode> {
        const V2_SIZE: usize = 172;
        if data.read_i32()? != 1 {
            return Err(BAD_VALUE);
        }
        let start = data.position();
        let available = data.remaining();
        let len = usize::try_from(data.read_i32()?).map_err(|_| BAD_VALUE)?;
        if len < V2_SIZE || len > available || len % 4 != 0 || data.read_i32()? != 128 {
            return Err(BAD_VALUE);
        }
        let name_start = data.position();
        data.skip(128)?;
        let name = data.since(name_start).0.try_into().map_err(|_| BAD_VALUE)?;
        let layout_request = Descriptor {
            width: data.read_i32()?,
            height: data.read_i32()?,
            layer_count: data.read_i32()?,
            format: data.read_i32()?,
            usage: data.read_i64()? as u64,
            reserved_size: data.read_i64()?,
        };
        let options = data.read_i32()?;
        if options < 0 {
            return Err(BAD_VALUE);
        }
        data.set_position(start + len);
        Ok(Self {
            name,
            layout_request,
            has_additional_options: options != 0,
        })
    }

    fn layout(&self) -> Result<Layout, i32> {
        let layout = self.layout_request.layout().map_err(|error| match error {
            Unsupported::BadDescriptor => BAD_DESCRIPTOR,
            Unsupported::Unsupported => UNSUPPORTED,
        })?;
        if self.has_additional_options
            || self.layout_request.reserved_size as u64 > MAX_RESERVED_SIZE
        {
            return Err(UNSUPPORTED);
        }
        Ok(layout)
    }
}

fn require_end(data: &Reader<'_>) -> Result<(), StatusCode> {
    if data.remaining() != 0 {
        return Err(BAD_VALUE);
    }
    Ok(())
}

fn allocation_error(error: i32) -> Parcel {
    let mut reply = Parcel::new();
    let mut status = Exception::new(EX_SERVICE_SPECIFIC, "");
    status.service_specific = error;
    reply.write_exception(&status);
    reply
}

fn write_handle(reply: &mut Parcel, handle: &Handle, file: BinderFile) {
    reply.write_i32(1); // Non-null NativeHandle array element.
    let start = reply.position();
    reply.write_i32(0);
    reply.write_i32(1); // One ParcelFileDescriptor.
    reply.write_i32(1); // Non-null ParcelFileDescriptor.
    reply.write_i32(0); // No communication channel.
    reply.write_file(file);
    let words = handle.to_ints();
    reply.write_i32(words.len() as i32);
    for word in words {
        reply.write_i32(word);
    }
    reply.set_i32_at(start, (reply.position() - start) as i32);
}

fn create_buffer(handle: &Handle, name: &[u8]) -> io::Result<File> {
    let path = std::env::temp_dir().join(format!("gralloc-{:016x}", handle.id));
    let file = OpenOptions::new()
        .read(true)
        .write(true)
        .create_new(true)
        .mode(0o600)
        .open(&path)?;
    // Publish only the open reference. Guests never need access to the backing path.
    fs::remove_file(&path)?;
    file.set_len(handle.total_size())?;
    let length = handle.metadata_size() as usize;
    // SAFETY: the file was sized to contain this page-aligned metadata region.
    unsafe {
        let base = libc::mmap(
            std::ptr::null_mut(),
            length,
            libc::PROT_READ | libc::PROT_WRITE,
            libc::MAP_SHARED,
            file.as_raw_fd(),
            handle.metadata_offset as libc::off_t,
        );
        if base == libc::MAP_FAILED {
            return Err(io::Error::last_os_error());
        }
        (*base.cast::<SharedMetadata>()).init(name);
        libc::munmap(base, length);
    }
    Ok(file)
}
