//! The installed name is the library's soname.
fn main() {
    println!("cargo::rustc-cdylib-link-arg=-Wl,-soname,mapper.aim.so");
    println!("cargo::rustc-cdylib-link-arg=-Wl,-z,max-page-size=16384");
}
