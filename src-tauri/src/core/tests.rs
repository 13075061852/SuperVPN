//! All tests own their temporary directory, ports and child processes. Only
//! the opt-in benchmark can read Windows proxy settings. Writes always stay in memory.
use super::*;
use std::sync::atomic::{AtomicBool, AtomicUsize};
use tempfile::TempDir;

fn original() -> Value {
    json!({"ProxyEnable":0, "ProxyServer":null, "ProxyOverride":"localhost", "AutoConfigURL":null})
}

#[derive(Default)]
struct FakeProxy {
    value: Mutex<Value>,
    readonly_snapshot: OnceLock<Value>,
    readonly_matches: AtomicUsize,
    sets: AtomicUsize,
    restores: AtomicUsize,
    fail_restore: AtomicBool,
    fail_set: AtomicBool,
}

impl Proxy for FakeProxy {
    fn read(&self) -> Result<Value> {
        Ok(self.value.lock().unwrap().clone())
    }
    fn matches(&self, target: &Value) -> Result<bool> {
        if let Some(snapshot) = self.readonly_snapshot.get() {
            if !matches!(windows::proxy_matches(snapshot), Ok(true)) {
                return Err("系统代理只读比对未通过，基准已停止".into());
            }
            self.readonly_matches.fetch_add(1, Ordering::Relaxed);
        }
        Ok(self.read()? == *target)
    }
    fn set(&self, target: &Value, expected: &Value) -> Result<()> {
        let mut current = self.value.lock().unwrap();
        if *current != *expected {
            return Err(windows::PROXY_CHANGED.into());
        }
        *current = target.clone();
        self.sets.fetch_add(1, Ordering::Relaxed);
        if self.fail_set.load(Ordering::Relaxed) {
            return Err("模拟写入后校验失败".into());
        }
        Ok(())
    }
    fn restore(&self, record: &Value) -> Result<bool> {
        if self.fail_restore.load(Ordering::Relaxed) {
            return Err("模拟恢复失败".into());
        }
        let mut current = self.value.lock().unwrap();
        if current["ProxyEnable"] != 1 || current["ProxyServer"] != record["owned"] {
            return Ok(false);
        }
        assert_eq!(record["values"], original());
        let mut previous = record["values"].clone();
        if let Some(target) = record.get("target") {
            for name in ["ProxyOverride", "AutoConfigURL"] {
                if target[name] != current[name] {
                    previous[name] = current[name].clone();
                }
            }
        }
        *current = previous;
        self.restores.fetch_add(1, Ordering::Relaxed);
        Ok(true)
    }
}

fn fixture(
    emit: impl Fn(CoreEvent) + Send + Sync + 'static,
) -> (Core, Arc<FakeProxy>, TempDir, Value, Value) {
    let dir = tempfile::tempdir().unwrap();
    let exe = std::env::var_os("SUPERVPN_BENCH_CORE")
        .map(PathBuf::from)
        .unwrap_or_else(|| {
            Path::new(env!("CARGO_MANIFEST_DIR")).join("../resources/core/sing-box.exe")
        });
    let proxy = Arc::new(FakeProxy {
        value: Mutex::new(original()),
        ..Default::default()
    });
    let mut core = Core::new(dir.path().into(), exe, emit);
    let inner = Arc::get_mut(&mut core.0).unwrap();
    inner.proxy = proxy.clone();
    let listener = || TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let (a, b) = (listener(), listener());
    let mixed = a.local_addr().unwrap().port();
    inner.controller_port = b.local_addr().unwrap().port();
    let config = json!({
        "log":{"level":"info", "timestamp":true},
        "inbounds":[{"type":"mixed", "listen":"127.0.0.1", "listen_port":mixed}],
        "route":{"rules":[{"action":"reject"}]},
        "experimental":{"clash_api":{"default_mode":"Rule"}}
    });
    let settings = json!({"mixedPort":mixed,"bypassLan":true});
    (core, proxy, dir, config, settings)
}

#[test]
fn startup_restores_legacy_backup_and_cleans_only_known_runtime_names() {
    let (core, proxy, dir, ..) = fixture(|_| {});
    let missing = dir.path().join("first-run");
    recover_startup(&missing).unwrap();
    assert!(!missing.exists());
    let owned = proxy_settings(12345, true);
    *proxy.value.lock().unwrap() = owned.clone();
    let record = json!({"values":original(), "owned":owned["ProxyServer"]});
    let file = dir.path().join("proxy-recovery.json");
    fs::write(&file, record.to_string()).unwrap();
    let stale = [
        "runtime-13.json",
        "runtime-10-core-12.json",
        "runtime-10-speed.json",
        "runtime-11-check.json",
        "runtime-11-check-3.json",
        "proxy-recovery.json.tmp",
    ];
    let keep = [
        "runtime-.json",
        "runtime-10-core-.json",
        "runtime-11-check-4.json",
        "runtime-222-.json",
        "state.bin",
    ];
    for name in stale.into_iter().chain(keep) {
        fs::write(dir.path().join(name), b"").unwrap();
    }
    proxy.fail_restore.store(true, Ordering::Relaxed);
    assert!(core.startup().is_err());
    assert!(file.exists());
    proxy.fail_restore.store(false, Ordering::Relaxed);
    core.startup().unwrap();
    assert_eq!(proxy.read().unwrap(), original());
    assert!(!file.exists());
    assert!(stale.iter().all(|name| !dir.path().join(name).exists()));
    assert!(keep.iter().all(|name| dir.path().join(name).exists()));
    fs::write(&file, b"{").unwrap();
    assert!(core.startup().is_err());
    assert!(file.exists());
}

#[test]
fn bypass_journal_recovers_either_side_of_a_crash_and_preserves_foreign_edits() {
    let (core, proxy, dir, ..) = fixture(|_| {});
    let old = proxy_settings(12345, true);
    let new = proxy_settings(12345, false);
    for live in [&old, &new] {
        *proxy.value.lock().unwrap() = live.clone();
        core.0.save_recovery(&old, &original(), Some(&new)).unwrap();
        core.startup().unwrap();
        assert_eq!(proxy.read().unwrap(), original());
    }
    *proxy.value.lock().unwrap() = old.clone();
    core.0.update_bypass(&new, &old, &original()).unwrap();
    let record = fs::read(dir.path().join("proxy-recovery.json")).unwrap();
    let backup: Value = serde_json::from_slice(&record).unwrap();
    assert_eq!(backup["target"], new);
    assert_eq!(backup["values"], original());
    assert!(backup.get("pendingTarget").is_none());
    let mut external = original();
    external["AutoConfigURL"] = json!("https://example.invalid/local.pac");
    proxy.value.lock().unwrap()["AutoConfigURL"] = external["AutoConfigURL"].clone();
    core.stop().unwrap();
    assert_eq!(proxy.read().unwrap(), external);
}

#[test]
fn foreign_proxy_at_same_address_is_never_restored_after_a_failed_compare() {
    let (core, proxy, dir, ..) = fixture(|_| {});
    let external = proxy_settings(12345, true);
    *proxy.value.lock().unwrap() = external.clone();
    assert_eq!(
        core.0.apply_proxy(&external, &original()).unwrap_err(),
        PROXY_CONFLICT
    );
    core.stop().unwrap();
    assert_eq!(proxy.read().unwrap(), external);
    assert_eq!(dir.path().read_dir().unwrap().count(), 0);
}

#[test]
fn conflicting_ports_and_invalid_bindings_are_rejected_before_spawn() {
    let (core, _, _, config, mut settings) = fixture(|_| {});
    let busy = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    for port in [
        0,
        1023,
        core.0.controller_port,
        busy.local_addr().unwrap().port(),
    ] {
        settings["mixedPort"] = json!(port);
        assert!(core
            .start(&config, &settings, false)
            .unwrap_err()
            .contains("端口"));
    }
    assert!(Staged::create(&json!({"inbounds":[{"type":"tun"}]}), 12345, 12346).is_err());
    assert_eq!(core.port(), None);
}

#[cfg(windows)]
#[test]
fn isolated_reconnect_preserves_working_session_and_switches_modes_and_ports() {
    let (core, proxy, dir, mut config, mut settings) = fixture(|_| {});
    config["route"]["rules"] = json!([
        {"clash_mode":"Rule","action":"reject"}, {"clash_mode":"Global","action":"reject"},
        {"clash_mode":"Direct","action":"reject"}, {"action":"reject"}
    ]);
    core.start(&config, &settings, false).unwrap();
    let port = core.port().unwrap();
    let pid = || core.0.lock().as_ref().unwrap().child.child.id();
    let first = pid();
    let files = dir.path().read_dir().unwrap().collect::<Vec<_>>();
    assert_eq!(files.len(), 1);
    assert_eq!(
        files[0].as_ref().unwrap().file_name(),
        "proxy-recovery.json"
    );
    assert_eq!(core.poll().unwrap()["connections"], 0);
    for mode in ["direct", "global", "rule"] {
        core.apply_mode(mode).unwrap();
    }
    assert!(core.apply_mode("unknown").is_err());
    let mut invalid = config.clone();
    invalid["unexpected_field"] = json!(true);
    assert!(core.start(&invalid, &settings, true).is_err());
    assert_eq!(core.port(), Some(port));
    assert_eq!(pid(), first);
    core.start(&config, &settings, true).unwrap();
    assert_ne!(pid(), first);
    assert_eq!(proxy.sets.load(Ordering::Relaxed), 1);
    assert_eq!(proxy.restores.load(Ordering::Relaxed), 0);
    settings["bypassLan"] = json!(false);
    core.start(&config, &settings, true).unwrap();
    assert_eq!(proxy.read().unwrap(), proxy_settings(port, false));
    let backup = fs::read(dir.path().join("proxy-recovery.json")).unwrap();
    assert_eq!(
        serde_json::from_slice::<Value>(&backup).unwrap()["target"],
        proxy_settings(port, false)
    );
    let next = TcpListener::bind((Ipv4Addr::LOCALHOST, 0))
        .unwrap()
        .local_addr()
        .unwrap()
        .port();
    settings["mixedPort"] = json!(next);
    core.start(&config, &settings, true).unwrap();
    assert_eq!(core.port(), Some(next));
    assert_eq!(proxy.restores.load(Ordering::Relaxed), 1);
    assert_eq!(proxy.read().unwrap(), proxy_settings(next, false));
    let external = proxy_settings(port, true);
    *proxy.value.lock().unwrap() = external.clone();
    assert_eq!(
        core.start(&config, &settings, true).unwrap_err(),
        PROXY_CONFLICT
    );
    assert_eq!(core.port(), Some(next));
    core.stop().unwrap();
    assert_eq!(proxy.read().unwrap(), external);
    assert_eq!(dir.path().read_dir().unwrap().count(), 0);
}

#[cfg(windows)]
#[test]
fn isolated_start_failure_and_unexpected_exit_retry_recovery_exactly_once() {
    let unexpected = Arc::new(AtomicUsize::new(0));
    let notify = unexpected.clone();
    let (core, proxy, dir, config, settings) = fixture(move |event| {
        if let CoreEvent::Stopped { unexpected: true } = event {
            notify.fetch_add(1, Ordering::Relaxed);
        }
    });
    proxy.fail_set.store(true, Ordering::Relaxed);
    assert!(core.start(&config, &settings, false).is_err());
    assert_eq!(core.port(), None);
    assert_eq!(proxy.read().unwrap(), original());
    proxy.fail_set.store(false, Ordering::Relaxed);
    core.start(&config, &settings, false).unwrap();
    core.poll_exit();
    assert_eq!(unexpected.load(Ordering::Relaxed), 0);
    {
        let mut session = core.0.lock();
        let child = &mut session.as_mut().unwrap().child.child;
        child.kill().unwrap();
        child.wait().unwrap();
        // A worker can own the lock during replacement. Never wait behind it.
        core.poll_exit();
        assert!(core.port().is_some());
    }
    proxy.fail_restore.store(true, Ordering::Relaxed);
    core.poll_exit();
    assert_eq!(core.port(), None);
    core.poll_exit();
    assert!(core.poll().is_none());
    assert_eq!(core.port(), None);
    assert_eq!(unexpected.load(Ordering::Relaxed), 1);
    assert!(dir.path().join("proxy-recovery.json").exists());
    proxy.fail_restore.store(false, Ordering::Relaxed);
    core.stop().unwrap();
    core.stop().unwrap();
    assert_eq!(proxy.read().unwrap(), original());
    assert_eq!(dir.path().read_dir().unwrap().count(), 0);
}

#[cfg(windows)]
#[test]
fn lost_port_during_spawn_prevents_takeover_and_late_proxy_edits_win() {
    type Hook = Box<dyn FnOnce() + Send>;
    let hook = Arc::new(Mutex::new(None::<Hook>));
    let callback = hook.clone();
    let (core, proxy, dir, config, settings) = fixture(move |event| {
        if matches!(event, CoreEvent::Stage("start")) {
            if let Some(action) = callback.lock().unwrap().take() {
                action();
            }
        }
    });
    let blocker = Arc::new(Mutex::new(None));
    let listener = blocker.clone();
    let port = settings["mixedPort"].as_u64().unwrap() as u16;
    *hook.lock().unwrap() = Some(Box::new(move || {
        *listener.lock().unwrap() = Some(TcpListener::bind((Ipv4Addr::LOCALHOST, port)).unwrap());
    }));
    assert!(core.start(&config, &settings, false).is_err());
    assert_eq!(core.port(), None);
    assert_eq!(proxy.sets.load(Ordering::Relaxed), 0);
    blocker.lock().unwrap().take();
    core.start(&config, &settings, false).unwrap();
    let edited = proxy.clone();
    *hook.lock().unwrap() = Some(Box::new(move || {
        *edited.value.lock().unwrap() = original();
    }));
    assert_eq!(
        core.start(&config, &settings, true).unwrap_err(),
        PROXY_CONFLICT
    );
    assert_eq!(core.port(), None);
    assert_eq!(proxy.read().unwrap(), original());
    assert_eq!(proxy.restores.load(Ordering::Relaxed), 0);
    assert_eq!(dir.path().read_dir().unwrap().count(), 0);
}

#[cfg(windows)]
#[test]
fn cancellation_during_check_keeps_the_working_process() {
    let cancel = Arc::new(Mutex::new(None::<Core>));
    let callback = cancel.clone();
    let (core, proxy, _dir, config, settings) = fixture(move |event| {
        if matches!(event, CoreEvent::Stage("check")) {
            if let Some(c) = callback.lock().unwrap().take() {
                c.cancel();
            }
        }
    });
    core.start(&config, &settings, false).unwrap();
    let port = core.port();
    *cancel.lock().unwrap() = Some(core.clone());
    assert_eq!(core.start(&config, &settings, true).unwrap_err(), CANCELLED);
    assert_eq!(core.port(), port);
    assert_eq!(proxy.sets.load(Ordering::Relaxed), 1);
    core.stop().unwrap();
}

#[cfg(windows)]
#[test]
#[ignore = "explicit local benchmark, loopback only and simulated proxy"]
fn benchmark_loopback() {
    let stages = Arc::new(Mutex::new(Vec::new()));
    let sample = stages.clone();
    let (core, proxy, _dir, config, settings) = fixture(move |event| {
        if let CoreEvent::Stage(stage) = event {
            sample.lock().unwrap().push((stage, Instant::now()));
        }
    });
    let readonly = std::env::var("SUPERVPN_BENCH_READONLY").as_deref() == Ok("1");
    if readonly {
        // Keep the real snapshot separate from both the simulated proxy and
        // its recovery journal. Never include the snapshot in assertion errors.
        let snapshot =
            windows::read_proxy().unwrap_or_else(|_| panic!("无法读取系统代理快照，基准已停止"));
        assert!(proxy.readonly_snapshot.set(snapshot).is_ok());
    }
    let rounds = std::env::var("SUPERVPN_BENCH_ROUNDS")
        .ok()
        .and_then(|n| n.parse::<usize>().ok())
        .unwrap_or(7)
        .clamp(1, 100);
    let mut samples = Vec::new();
    for i in 0..=rounds {
        stages.lock().unwrap().clear();
        let begin = Instant::now();
        core.start(&config, &settings, false).unwrap();
        let ready = Instant::now();
        core.start(&config, &settings, true).unwrap();
        let reconnected = Instant::now();
        core.stop().unwrap();
        let end = Instant::now();
        if readonly {
            assert_eq!(proxy.readonly_matches.load(Ordering::Relaxed), 2 * (i + 1));
        }
        let timeline = stages.lock().unwrap();
        let stage = |name| timeline.iter().find(|(s, _)| *s == name).unwrap().1;
        let ms = |a: Instant, b: Instant| (b - a).as_secs_f64() * 1000.0;
        let row = [
            ms(begin, stage("start")),
            ms(stage("start"), stage("proxy")),
            ms(stage("proxy"), ready),
            ms(begin, ready),
            ms(ready, reconnected),
            ms(reconnected, end),
        ];
        if i > 0 {
            samples.push(row);
        }
    }
    let median = |index: usize| {
        let mut v: Vec<_> = samples.iter().map(|r| r[index]).collect();
        v.sort_by(f64::total_cmp);
        (v[(rounds - 1) / 2] + v[rounds / 2]) / 2.0
    };
    println!(
        "{}",
        json!({"rounds":rounds, "warmup":1, "rowsMs":samples,
        "checkMs":median(0), "readyMs":median(1), "proxyMs":median(2),
        "connectMs":median(3), "reconnectMs":median(4), "stopMs":median(5)})
    );
}
