//! `aim-binderd --service NAME [--stone-isolated-registry [--stone-graphics-allocator]]`
//!
//! Serves the binder driver under the bootstrap name NAME until killed.
//! Guests reach it with `linux-run --binder NAME`.
//! With the Stone registry enabled, write a single readiness byte to stdout
//! after the context manager has been installed.

use std::io::Write;

#[path = "isolated_registry/mod.rs"]
mod isolated_registry;

fn usage() -> ! {
    eprintln!(
        "usage: aim-binderd --service NAME [--stone-isolated-registry [--stone-graphics-allocator]]"
    );
    std::process::exit(2);
}

fn main() {
    let mut args = std::env::args().skip(1);
    let name = match (args.next().as_deref(), args.next()) {
        (Some("--service"), Some(name)) => name,
        _ => usage(),
    };
    let (registry, graphics_allocator) = match args.next().as_deref() {
        Some("--stone-isolated-registry") => match args.next().as_deref() {
            Some("--stone-graphics-allocator") if args.next().is_none() => (true, true),
            None => (true, false),
            _ => usage(),
        },
        None => (false, false),
        _ => usage(),
    };
    let _registry = start(&name, registry, graphics_allocator).unwrap_or_else(|e| {
        eprintln!("aim-binderd: {e}");
        std::process::exit(1);
    });
    if registry {
        let mut ready = std::io::stdout().lock();
        ready
            .write_all(&[1])
            .and_then(|_| ready.flush())
            .unwrap_or_else(|error| {
                eprintln!("aim-binderd: could not signal readiness: {error}");
                std::process::exit(1);
            });
    }
    loop {
        std::thread::park();
    }
}

fn start(
    name: &str,
    registry: bool,
    graphics_allocator: bool,
) -> Result<Option<std::sync::Arc<aim_binder_host::local::LocalProcess>>, String> {
    let server = aim_binder_host::server::Server::start(name)?;
    registry
        .then(|| {
            isolated_registry::start(
                server.driver(),
                std::process::id() as i32,
                graphics_allocator,
            )
            .map_err(|error| format!("isolated service registry: Binder errno {error}"))
        })
        .transpose()
}
