//! The Android NDK has no nativewindow LL-NDK stub. Link against the copy
//! from the Android image that will load the driver.

fn main() {
    let image_lib = std::env::var("STONE_ANDROID_IMAGE_LIB64")
        .expect("STONE_ANDROID_IMAGE_LIB64 must point to the Android image's system/lib64 directory");
    println!("cargo::rerun-if-env-changed=STONE_ANDROID_IMAGE_LIB64");
    println!("cargo::rerun-if-changed={image_lib}/libnativewindow.so");
    println!("cargo::rustc-link-search=native={image_lib}");
    println!("cargo::rustc-cdylib-link-arg=-Wl,-soname,libGLES_aim.so");
    println!("cargo::rustc-cdylib-link-arg=-Wl,-z,max-page-size=16384");
}
