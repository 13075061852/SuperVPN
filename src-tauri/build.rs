fn main() {
    use std::{env, path::PathBuf, process::Command};
    for path in [
        "domain.js",
        "../shared",
        "../desktop/program-rules.cjs",
        "../electron/terminal-proxy.cjs",
        "../package-lock.json",
    ] {
        println!("cargo:rerun-if-changed={path}");
    }
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("domain.js");
    let status = Command::new("node")
        .args(["-e", "require('esbuild').buildSync({entryPoints:['domain.js'],outfile:process.argv[1],bundle:true,format:'iife',platform:'browser',target:'es2022',minify:true})"])
        .arg(out)
        .status().expect("Node.js is required to compile shared proxy rules");
    assert!(
        status.success(),
        "Install the locked JS dependencies with npm ci"
    );
    // GCC 16 on Windows can inject its own default-manifest.o, hiding the
    // Common Controls v6 dependency. Keep the rest of its endfile spec intact.
    if env::var("CARGO_CFG_TARGET_ENV").as_deref() == Ok("gnu") {
        if let Ok(output) = Command::new("gcc").arg("-dumpspecs").output() {
            let specs = String::from_utf8_lossy(&output.stdout).replace("\r\n", "\n");
            let manifest = "%{!shared:%:if-exists(default-manifest.o%s)}";
            if let Some(line) = specs
                .split_once("*endfile:\n")
                .and_then(|(_, body)| body.lines().next())
                .filter(|s| s.contains(manifest))
            {
                let path = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("tauri.specs");
                std::fs::write(
                    &path,
                    format!("*endfile:\n{}\n\n", line.replace(manifest, "")),
                )
                .unwrap();
                println!("cargo:rustc-link-arg=-specs={}", path.display());
            }
        }
    }
    tauri_build::build()
}
