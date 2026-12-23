fn main() {
    // Use the Android library from the same Tauri crate that produced the JNI bindings.
    let path = std::env::var("DEP_TAURI_ANDROID_LIBRARY_PATH").expect("Build for Android");
    let output = "target/tauri-android-path";
    std::fs::create_dir_all("target").unwrap();
    std::fs::write(output, path).unwrap();
    println!("cargo:rerun-if-changed={output}");
    println!("cargo:rerun-if-changed=../dist");
    tauri_build::build();
}
