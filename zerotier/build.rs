//! Compiles the ZeroTierOne core (`deps/ZeroTierOne`, pinned in
//! deps/deps.list) plus `src/shim.cpp`, the flat C API this crate binds.
//! The source list is upstream's `CORE_OBJS` from objects.mk, so a pin
//! bump picks up added or removed files by itself.

use std::env;
use std::fs;
use std::path::PathBuf;

fn main() {
    let manifest = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let zt = manifest.join("../deps/ZeroTierOne");
    let objects = fs::read_to_string(zt.join("objects.mk"))
        .expect("deps/ZeroTierOne missing: run scripts/ensure-deps.sh zerotier");

    let mut sources = Vec::new();
    let mut in_core = false;
    for line in objects.lines() {
        let line = line.trim();
        if line.starts_with("CORE_OBJS") {
            in_core = true;
            continue;
        }
        if !in_core {
            continue;
        }
        if line.is_empty() {
            break;
        }
        let obj = line.trim_end_matches('\\').trim();
        if let Some(stem) = obj.strip_suffix(".o") {
            sources.push(zt.join(format!("{stem}.cpp")));
        }
    }
    assert!(sources.len() > 10, "no CORE_OBJS in deps/ZeroTierOne/objects.mk");
    let prom = zt.join("ext/prometheus-cpp-lite-1.0");
    sources.push(prom.join("simpleapi/src/simpleapi.cpp"));
    sources.push(manifest.join("src/shim.cpp"));

    let target = env::var("TARGET").unwrap();
    let mut build = cc::Build::new();
    build
        .cpp(true)
        .std("c++17")
        .opt_level(2)
        .define("NDEBUG", None)
        .warnings(false)
        .flag_if_supported("-Wno-deprecated")
        .include(zt.join("include"))
        .include(zt.join("node"))
        // First, so its save_to_file.h (no polling thread) wins.
        .include(manifest.join("src/stubs"))
        .include(prom.join("core/include"))
        .include(prom.join("simpleapi/include"))
        .flag(format!("-isystem{}", zt.join("ext").display()))
        .files(&sources);
    if target.starts_with("aarch64") {
        // Without it the core's AES and GMAC code for these CPUs is not
        // compiled in, and every packet is encrypted in software. As in
        // upstream's make-linux.mk; the core asks the CPU at run time.
        build.flag("-march=armv8-a+crypto");
    }
    if target.contains("android") {
        // Release APKs don't ship libc++_shared.so; link libc++ statically.
        // Plain -l names resolve to the NDK's .a archives at final link.
        build.cpp_link_stdlib(None);
        println!("cargo:rustc-link-lib=c++_static");
        println!("cargo:rustc-link-lib=c++abi");
    }
    build.compile("ztcore");

    println!("cargo:rerun-if-changed=src/shim.cpp");
    println!("cargo:rerun-if-changed=src/stubs/prometheus/save_to_file.h");
    println!("cargo:rerun-if-changed=../deps/ZeroTierOne/objects.mk");
    println!("cargo:rerun-if-changed=../deps/ZeroTierOne/node");
    println!("cargo:rerun-if-changed=../deps/ZeroTierOne/include");
}
