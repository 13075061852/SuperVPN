//! Native Windows adapters. Raw settings and credential data stay in the backend.
//! Run shell dialogs and discovery on a blocking worker, never the WebView thread.

mod credentials;
mod preferences;
mod programs;
mod registry;

pub use credentials::{protect, read_legacy_state, unprotect};
pub use preferences::read_legacy_preferences;
pub use programs::{pick_process, scan_programs};
pub use registry::{
    proxy_matches, read_environment, read_proxy, restore_proxy, set_autostart, set_proxy,
    write_environment, PROXY_CHANGED,
};

use serde_json::{json, Value};
use windows_sys::Win32::UI::Shell::IsUserAnAdmin;

pub fn is_admin() -> Result<bool, String> {
    // SAFETY: this shell helper takes no arguments and uses the process token.
    Ok(unsafe { IsUserAnAdmin() != 0 })
}

pub fn read_startup() -> Result<Value, String> {
    // A failed query is not evidence that the user has no prior settings.
    // In particular, never reconcile a terminal backup against an unreadable key.
    Ok(json!({
        "admin": is_admin()?,
        "environment": read_environment().ok(),
        "proxy": read_proxy().ok(),
    }))
}

#[cfg(all(test, feature = "qa"))]
mod tests {
    use super::*;
    use std::{hint::black_box, time::Instant};

    #[test]
    fn readonly_windows_benchmark() {
        fn median_ns<T>(mut f: impl FnMut() -> T, repeats: usize) -> u128 {
            let mut samples = [0; 101];
            for sample in &mut samples {
                let start = Instant::now();
                for _ in 0..repeats {
                    black_box(f());
                }
                *sample = start.elapsed().as_nanos();
            }
            samples.sort_unstable();
            samples[samples.len() / 2]
        }
        let expected = read_proxy().unwrap();
        for count in [1, 2] {
            let startup = median_ns(|| read_startup().unwrap(), count);
            let proxy = median_ns(|| proxy_matches(&expected).unwrap(), count);
            println!("101 样本，连续 {count} 次读取中位数 read_startup={startup} ns，proxy_matches={proxy} ns");
        }
    }
}
