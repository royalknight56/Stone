//! The macOS APK session's framework Binder context manager.

mod graphics_allocator;

use std::collections::HashMap;
use std::sync::{Arc, Mutex, Weak};

use aim_binder_driver::{Credentials, Device, Driver, Errno};
use aim_binder_host::local::{Call, LocalProcess, Reply, Service, Strong};
use aim_binder_host::parcel::{
    BAD_VALUE, Binder, EX_ILLEGAL_STATE, Exception, Parcel, UNKNOWN_TRANSACTION,
};

const DESCRIPTOR: &str = "com.trebledot.stone.IIsolatedServiceRegistry";
const SERVICE_MANAGER_DESCRIPTOR: &str = "android.os.IServiceManager";
// Transaction order from Android 16's IServiceManager.aidl.
const GET_SERVICE: u32 = 1;
const GET_SERVICE2: u32 = 2;
const CHECK_SERVICE: u32 = 3;
const CHECK_SERVICE2: u32 = 4;
const LIST_SERVICES: u32 = 6;
const IS_DECLARED: u32 = 9;
const GET_DECLARED_INSTANCES: u32 = 10;
const UPDATABLE_VIA_APEX: u32 = 11;
const LOOKUP: u32 = 1 + 0x5350;
const PUBLISH: u32 = 1 + 0x5351;
const RELEASE: u32 = 1 + 0x5352;
const APP_UID: u32 = 10000;
const ISOLATED_UIDS: std::ops::RangeInclusive<u32> = 99000..=99999;
const MAX_SLOTS: usize = 64;

#[derive(Default)]
struct State {
    owner_pid: Option<i32>,
    next_generation: u64,
    slots: HashMap<String, Slot>,
}

struct Slot {
    generation: u64,
    publication: Option<Publication>,
}

struct Publication {
    binder: Arc<Strong>,
    death_cookie: u64,
}

struct Registry {
    process: Weak<LocalProcess>,
    state: Arc<Mutex<State>>,
    graphics_allocator: Option<Binder>,
}

pub(super) fn start(
    driver: &Arc<Driver>,
    pid: i32,
    graphics: bool,
) -> Result<Arc<LocalProcess>, Errno> {
    let process = LocalProcess::open(
        driver,
        Device::Binder,
        Credentials {
            pid,
            euid: 1000,
            security_context: None,
        },
    );
    let graphics_allocator =
        graphics.then(|| process.add_service(Arc::new(graphics_allocator::Allocator::new(pid))));
    let service = process.add_service(Arc::new(Registry {
        process: Arc::downgrade(&process),
        state: Arc::new(Mutex::new(State::default())),
        graphics_allocator,
    }));
    process.become_context_manager(service)?;
    process.start();
    Ok(process)
}

impl Service for Registry {
    fn descriptor(&self) -> &str {
        SERVICE_MANAGER_DESCRIPTOR
    }

    fn transact(&self, call: &mut Call<'_>) -> Reply {
        if call.is_oneway() {
            return Err(BAD_VALUE);
        }
        if matches!(
            call.code,
            GET_SERVICE
                | GET_SERVICE2
                | CHECK_SERVICE
                | CHECK_SERVICE2
                | LIST_SERVICES
                | IS_DECLARED
                | GET_DECLARED_INSTANCES
                | UPDATABLE_VIA_APEX
        ) {
            return native_service_lookup(call, self.graphics_allocator);
        }
        let allowed = match call.code {
            LOOKUP | RELEASE => call.sender_euid == APP_UID,
            PUBLISH => ISOLATED_UIDS.contains(&call.sender_euid),
            _ => return Err(UNKNOWN_TRANSACTION),
        };
        if !allowed || call.sender_pid <= 0 {
            return Ok(exception(Exception::security(
                "Invalid isolated service registry caller",
            )));
        }
        call.data.enforce_interface(DESCRIPTOR)?;
        let token = call.data.read_string16()?.ok_or(BAD_VALUE)?;
        if token.len() != 32
            || !token
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return Err(BAD_VALUE);
        }
        let handle = if call.code == PUBLISH {
            match call.data.read_binder()? {
                Some(Binder::Handle(handle)) if handle != 0 => Some(handle),
                _ => return Err(BAD_VALUE),
            }
        } else {
            None
        };
        if call.data.remaining() != 0 {
            return Err(BAD_VALUE);
        }

        let mut state = self.state.lock().unwrap();
        if call.code != PUBLISH && state.owner_pid.is_some_and(|pid| pid != call.sender_pid) {
            return Ok(exception(Exception::security(
                "Isolated service registry belongs to another process",
            )));
        }
        let mut reply = Parcel::new();
        reply.write_no_exception();
        match call.code {
            LOOKUP => {
                // The app reserves a nonce before it hands it to a newly
                // started child. A child never creates or replaces a slot.
                let binder = match state.slots.get(&token) {
                    Some(slot) => slot
                        .publication
                        .as_ref()
                        .map(|published| published.binder.clone()),
                    None => {
                        if state.slots.len() == MAX_SLOTS {
                            return Ok(exception(Exception::new(
                                EX_ILLEGAL_STATE,
                                "Too many isolated services",
                            )));
                        }
                        state.owner_pid = Some(call.sender_pid);
                        let generation = state.next_generation;
                        state.next_generation += 1;
                        state.slots.insert(
                            token,
                            Slot {
                                generation,
                                publication: None,
                            },
                        );
                        None
                    }
                };
                reply.write_binder(binder.as_ref().map(|binder| binder.binder()));
                if let Some(binder) = binder {
                    reply.keep_alive(binder);
                }
            }
            PUBLISH => {
                let Some(slot) = state
                    .slots
                    .get_mut(&token)
                    .filter(|slot| slot.publication.is_none())
                else {
                    reply.write_bool(false);
                    return Ok(reply);
                };
                let process = self.process.upgrade().ok_or(BAD_VALUE)?;
                let binder = Arc::new(process.strong(handle.unwrap()));
                let weak_state = Arc::downgrade(&self.state);
                let generation = slot.generation;
                let death_cookie = process.link_to_death(
                    &binder,
                    Box::new(move || {
                        if let Some(state) = weak_state.upgrade() {
                            let mut state = state.lock().unwrap();
                            if state
                                .slots
                                .get(&token)
                                .is_some_and(|slot| slot.generation == generation)
                            {
                                state.slots.remove(&token);
                            }
                        }
                    }),
                );
                slot.publication = Some(Publication {
                    binder,
                    death_cookie,
                });
                reply.write_bool(true);
            }
            RELEASE => {
                let slot = state.slots.remove(&token);
                drop(state);
                reply.write_bool(slot.is_some());
                if let Some(published) = slot.and_then(|slot| slot.publication)
                    && let Some(process) = self.process.upgrade()
                {
                    process.clear_death(&published.binder, published.death_cookie);
                }
            }
            _ => unreachable!(),
        }
        Ok(reply)
    }
}

/// The APK runtime supplies Java services locally. Lookups here expose the
/// session's installed native services and their passthrough HAL declarations.
fn native_service_lookup(call: &mut Call<'_>, graphics_allocator: Option<Binder>) -> Reply {
    call.data.enforce_interface(SERVICE_MANAGER_DESCRIPTOR)?;
    let (name, priorities) = if call.code == LIST_SERVICES {
        (String::new(), call.data.read_i32()?)
    } else {
        (call.data.read_string16()?.ok_or(BAD_VALUE)?, 0)
    };
    if call.data.remaining() != 0 {
        return Err(BAD_VALUE);
    }

    let mut reply = Parcel::new();
    reply.write_no_exception();
    let requested = graphics_allocator.filter(|_| name == graphics_allocator::INSTANCE);
    match call.code {
        GET_SERVICE | CHECK_SERVICE => write_native_service(&mut reply, requested),
        GET_SERVICE2 | CHECK_SERVICE2 => {
            reply.write_i32(1); // Non-null Service union.
            reply.write_i32(0); // serviceWithMetadata.
            reply.write_i32(1); // Non-null ServiceWithMetadata parcelable.
            let start = reply.position();
            reply.write_i32(0); // Parcelable size, including this word.
            write_native_service(&mut reply, requested);
            reply.write_bool(false); // isLazyService.
            reply.set_i32_at(start, (reply.position() - start) as i32);
        }
        LIST_SERVICES => {
            const DUMP_FLAG_PRIORITY_DEFAULT: i32 = 1 << 3;
            let listed =
                graphics_allocator.is_some() && priorities & DUMP_FLAG_PRIORITY_DEFAULT != 0;
            reply.write_i32(i32::from(listed));
            if listed {
                reply.write_string16(Some(graphics_allocator::INSTANCE));
            }
        }
        GET_DECLARED_INSTANCES => {
            let instance = graphics_allocator.is_some() && name == graphics_allocator::DESCRIPTOR;
            reply.write_i32(i32::from(instance));
            if instance {
                reply.write_string16(Some("default"));
            }
        }
        IS_DECLARED => reply.write_bool(
            requested.is_some()
                || (graphics_allocator.is_some() && name == graphics_allocator::MAPPER_INSTANCE),
        ),
        UPDATABLE_VIA_APEX => reply.write_string16(None),
        _ => unreachable!(),
    }
    Ok(reply)
}

fn write_native_service(reply: &mut Parcel, service: Option<Binder>) {
    match service {
        Some(service) => reply.write_vintf_binder(service),
        None => reply.write_binder(None),
    }
}

fn exception(value: Exception) -> Parcel {
    let mut reply = Parcel::new();
    reply.write_exception(&value);
    reply
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{Duration, Instant};

    const TOKEN: &str = "0123456789abcdef0123456789abcdef";

    struct ChildService;

    impl Service for ChildService {
        fn descriptor(&self) -> &str {
            "stone.test.IChildService"
        }

        fn transact(&self, _: &mut Call<'_>) -> Reply {
            let mut reply = Parcel::new();
            reply.write_i32(42);
            Ok(reply)
        }
    }

    fn peer(driver: &Arc<Driver>, pid: i32, euid: u32) -> Arc<LocalProcess> {
        LocalProcess::open(
            driver,
            Device::Binder,
            Credentials {
                pid,
                euid,
                security_context: None,
            },
        )
    }

    fn request(token: &str) -> Parcel {
        let mut request = Parcel::new();
        request.write_interface_token(DESCRIPTOR);
        request.write_string16(Some(token));
        request
    }

    fn lookup(browser: &LocalProcess, token: &str) -> Option<Binder> {
        let reply = browser.transact(0, LOOKUP, &request(token), false).unwrap();
        let mut reader = reply.reader();
        reader.read_exception().unwrap().unwrap();
        reader.read_binder().unwrap()
    }

    fn publish(child: &LocalProcess, binder: Binder) -> bool {
        let mut payload = request(TOKEN);
        payload.write_binder(Some(binder));
        let reply = child.transact(0, PUBLISH, &payload, false).unwrap();
        let mut reader = reply.reader();
        reader.read_exception().unwrap().unwrap();
        reader.read_bool().unwrap()
    }

    #[test]
    fn android_clients_can_query_missing_native_services() {
        let driver = Driver::new();
        let registry = start(&driver, 100, false).unwrap();
        let browser = peer(&driver, 101, APP_UID);
        for code in [
            GET_SERVICE,
            GET_SERVICE2,
            CHECK_SERVICE,
            CHECK_SERVICE2,
            IS_DECLARED,
        ] {
            let mut request = Parcel::new();
            request.write_interface_token(SERVICE_MANAGER_DESCRIPTOR);
            request.write_string16(Some("test.absent"));
            let reply = browser.transact(0, code, &request, false).unwrap();
            let mut reader = reply.reader();
            reader.read_exception().unwrap().unwrap();
            if code == IS_DECLARED {
                assert!(!reader.read_bool().unwrap());
            } else if matches!(code, GET_SERVICE2 | CHECK_SERVICE2) {
                assert_eq!(reader.read_i32().unwrap(), 1);
                assert_eq!(reader.read_i32().unwrap(), 0);
                assert_eq!(reader.read_i32().unwrap(), 1);
                let parcelable_size = reader.remaining();
                assert_eq!(reader.read_i32().unwrap() as usize, parcelable_size);
                assert_eq!(reader.read_binder().unwrap(), None);
                assert!(!reader.read_bool().unwrap());
            } else {
                assert_eq!(reader.read_binder().unwrap(), None);
            }
            assert_eq!(reader.remaining(), 0);
        }
        browser.shutdown().unwrap();
        registry.shutdown().unwrap();
    }

    #[test]
    fn reserved_binder_crosses_processes_and_is_removed_on_death() {
        let driver = Driver::new();
        let registry = start(&driver, 100, false).unwrap();
        let browser = peer(&driver, 101, APP_UID);
        let child = peer(&driver, 102, 99000);
        let other_app = peer(&driver, 103, APP_UID);
        child.start();
        let endpoint = child.add_service(Arc::new(ChildService));

        assert!(!publish(&child, endpoint));
        assert_eq!(lookup(&browser, TOKEN), None);
        for excluded in [&child, &other_app] {
            let reply = excluded
                .transact(0, LOOKUP, &request(TOKEN), false)
                .unwrap();
            assert!(reply.reader().read_exception().unwrap().is_err());
        }
        assert!(publish(&child, endpoint));
        assert!(!publish(&child, endpoint));

        // Keep the outgoing transaction buffer alive until the recipient
        // acquires its own strong reference, as libbinder does.
        let reply = browser.transact(0, LOOKUP, &request(TOKEN), false).unwrap();
        let mut reader = reply.reader();
        reader.read_exception().unwrap().unwrap();
        let Some(Binder::Handle(handle)) = reader.read_binder().unwrap() else {
            panic!("missing isolated binder");
        };
        let received = browser.strong(handle);
        let answer = received.transact(1, &Parcel::new(), false).unwrap();
        assert_eq!(answer.reader().read_i32().unwrap(), 42);
        drop((answer, received, reply));

        child.shutdown().unwrap();
        let deadline = Instant::now() + Duration::from_secs(2);
        while lookup(&browser, TOKEN).is_some() {
            assert!(Instant::now() < deadline, "isolated binder was not removed");
            std::thread::sleep(Duration::from_millis(5));
        }
        let released = browser
            .transact(0, RELEASE, &request(TOKEN), false)
            .unwrap();
        let mut reader = released.reader();
        reader.read_exception().unwrap().unwrap();
        assert!(reader.read_bool().unwrap());
        drop(released);
        other_app.shutdown().unwrap();
        browser.shutdown().unwrap();
        registry.shutdown().unwrap();
    }
}
