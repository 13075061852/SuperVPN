use super::*;
use std::cell::{Cell, RefCell};

#[test]
fn login_command_quotes_paths_and_retains_silent_start_argument() {
    use std::path::Path;
    assert_eq!(
        login_command(Path::new(r"C:\测试 Apps\SuperVPN.exe")).unwrap(),
        r#""C:\测试 Apps\SuperVPN.exe" --autostart"#
    );
    assert!(login_command(Path::new("relative.exe")).is_err());
    assert!(login_command(Path::new(r#"C:\bad"path.exe"#)).is_err());
    assert!(login_command(Path::new(&format!("C:\\{}.exe", "x".repeat(260)))).is_err());
}

// A memory-only implementation; neither writes nor notifications reach Windows.
#[derive(Default)]
struct Memory {
    state: RefCell<Value>,
    writes: Cell<usize>,
    fail_at: usize,
    external_after: usize,
    notified: Cell<usize>,
    fail_notify: bool,
}

impl Memory {
    fn new(state: Value) -> Self {
        Self {
            state: RefCell::new(state),
            ..Self::default()
        }
    }
}

impl Settings for Memory {
    fn read(&self, name: &str) -> Result<Value, String> {
        Ok(self.state.borrow()[name].clone())
    }

    fn write(&self, name: &str, value: &Value) -> Result<(), String> {
        let count = self.writes.get() + 1;
        self.writes.set(count);
        if count == self.fail_at {
            return Err(WRITE_ERROR.into());
        }
        let mut state = self.state.borrow_mut();
        state[name] = decode(name, encode(name, value)?)?;
        if count == self.external_after {
            state["ProxyServer"] = json!("external");
        }
        Ok(())
    }

    fn notify(&self, _: &[&str]) -> Result<(), String> {
        self.notified.set(self.notified.get() + 1);
        if self.fail_notify {
            return Err("通知失败".into());
        }
        Ok(())
    }
}

fn original() -> Value {
    json!({"ProxyServer":null,"ProxyOverride":"","AutoConfigURL":"https://example.test/中文","ProxyEnable":0})
}

fn local() -> Value {
    json!({"ProxyServer":"127.0.0.1:17890","ProxyOverride":"<local>","AutoConfigURL":null,"ProxyEnable":1})
}

#[test]
fn proxy_apply_preserves_empty_missing_unicode_and_original_values() {
    let memory = Memory::new(original());
    let backup = json!({"owned": local()["ProxyServer"], "values":original()});
    update(&memory, PROXY, &local(), Some(&original())).unwrap();
    assert_eq!(memory.snapshot(PROXY).unwrap(), local());
    let restored = restore(
        &backup,
        || memory.snapshot(PROXY),
        |target, expected| update(&memory, PROXY, target, Some(expected)),
    )
    .unwrap();
    assert!(restored);
    assert_eq!(memory.snapshot(PROXY).unwrap(), original());
    assert_eq!(memory.notified.get(), 2);
}

#[test]
fn stale_targets_disabled_or_foreign_ownership_never_trigger_writes() {
    let memory = Memory::new(local());
    for (name, value) in [
        ("ProxyOverride", json!("<LOCAL>")),
        ("ProxyServer", json!("other")),
        ("AutoConfigURL", json!("")),
        ("ProxyEnable", json!(0)),
    ] {
        let mut stale = local();
        stale[name] = value;
        assert_eq!(
            update(&memory, PROXY, &original(), Some(&stale)).unwrap_err(),
            PROXY_CHANGED
        );
    }
    let backup = json!({"owned":local()["ProxyServer"],"values":original()});
    let mut disabled = local();
    disabled["ProxyEnable"] = json!(0);
    for current in [disabled, original()] {
        assert!(!restore(
            &backup,
            || Ok(current.clone()),
            |_, _| panic!("unexpected write")
        )
        .unwrap());
    }
    assert_eq!(
        restore(&backup, || Ok(local()), |_, _| Err(WRITE_ERROR.into())).unwrap_err(),
        WRITE_ERROR
    );
    assert_eq!(memory.writes.get(), 0);
    assert_eq!(memory.notified.get(), 0);
}

#[test]
fn restore_preserves_external_pac_and_bypass_edits_independently() {
    let backup = json!({"owned": local()["ProxyServer"], "values":original(), "target":local()});
    for edits in [
        json!({}),
        json!({"AutoConfigURL":"https://example.test/new.pac"}),
        json!({"AutoConfigURL":""}),
        json!({"ProxyOverride":null}),
        json!({"ProxyOverride":"<LOCAL>"}),
        json!({"ProxyOverride":"private.test", "AutoConfigURL":"https://example.test/new.pac"}),
    ] {
        let mut external = local();
        let mut expected = original();
        for (field, value) in edits.as_object().unwrap() {
            external[field] = value.clone();
            expected[field] = value.clone();
        }
        let memory = Memory::new(external);
        assert!(restore(
            &backup,
            || memory.snapshot(PROXY),
            |target, before| update(&memory, PROXY, target, Some(before)),
        )
        .unwrap());
        assert_eq!(memory.snapshot(PROXY).unwrap(), expected);
        assert_eq!(memory.notified.get(), 1);
    }
}

#[test]
fn restore_rechecks_ownership_after_a_race_and_retains_a_still_needed_record() {
    let backup = json!({"owned": local()["ProxyServer"], "values":original(), "target":local()});
    for (field, value, ours) in [
        ("ProxyOverride", json!("edited"), true),
        ("ProxyServer", json!("other:8080"), false),
        ("ProxyEnable", json!(0), false),
    ] {
        let memory = Memory::new(local());
        let first = Cell::new(true);
        let restored = restore(
            &backup,
            || memory.snapshot(PROXY),
            |target, before| {
                if first.replace(false) {
                    memory.state.borrow_mut()[field] = value.clone();
                }
                update(&memory, PROXY, target, Some(before))
            },
        )
        .unwrap();
        let mut expected = if ours { original() } else { local() };
        expected[field] = value;
        assert_eq!(restored, ours);
        assert_eq!(memory.snapshot(PROXY).unwrap(), expected);
        assert_eq!(memory.notified.get(), usize::from(ours));
    }
    let error = restore(&backup, || Ok(local()), |_, _| Err(PROXY_CHANGED.into())).unwrap_err();
    assert!(error.contains("保留恢复记录"));
}

#[test]
fn malformed_target_is_not_treated_as_a_legacy_record() {
    let mut disabled = local();
    disabled["ProxyEnable"] = json!(0);
    let mut other = local();
    other["ProxyServer"] = json!("other:8080");
    for target in [Value::Null, json!({}), disabled, other] {
        let backup = json!({"owned":local()["ProxyServer"],"values":original(),"target":target});
        let error =
            restore(&backup, || Ok(local()), |_, _| panic!("unexpected write")).unwrap_err();
        assert_eq!(error, BAD_SNAPSHOT);
    }
}

#[test]
fn partial_write_and_refresh_failure_revert_only_our_intermediate_state() {
    let partial = Memory {
        fail_at: 3,
        ..Memory::new(original())
    };
    assert!(update(&partial, PROXY, &local(), None).is_err());
    assert_eq!(partial.snapshot(PROXY).unwrap(), original());
    assert_eq!(partial.writes.get(), 5);
    let notify = Memory {
        fail_notify: true,
        ..Memory::new(original())
    };
    assert!(update(&notify, PROXY, &local(), None).is_err());
    assert_eq!(notify.snapshot(PROXY).unwrap(), original());
    for count in [1, 4] {
        let raced = Memory {
            external_after: count,
            ..Memory::new(original())
        };
        assert_ne!(
            update(&raced, PROXY, &local(), None).unwrap_err(),
            PROXY_CHANGED
        );
        assert_eq!(raced.read("ProxyServer").unwrap(), "external");
        assert_eq!(raced.writes.get(), count);
    }
}

#[test]
fn terminal_types_are_not_expanded_and_disabled_entries_are_deleted() {
    let original = json!({"HTTP_PROXY":{"exists":true,"kind":"ExpandString","value":"http://%HOST%:8888"},
        "HTTPS_PROXY":{"exists":false}});
    let desired = json!({"HTTP_PROXY":{"exists":true,"kind":"String","value":"http://127.0.0.1:17890"},
        "HTTPS_PROXY":{"exists":true,"kind":"String","value":""}});
    let memory = Memory::new(original.clone());
    update(&memory, ENV, &desired, Some(&original)).unwrap();
    assert_eq!(memory.snapshot(ENV).unwrap(), desired);
    assert_eq!(
        update(&memory, ENV, &original, Some(&original)).unwrap_err(),
        ENV_CHANGED
    );
    update(&memory, ENV, &original, Some(&desired)).unwrap();
    assert_eq!(memory.snapshot(ENV).unwrap(), original);
    assert_eq!(memory.notified.get(), 2);
}

#[test]
fn invalid_data_fails_closed_before_first_write() {
    let memory = Memory::new(original());
    for (name, value) in [
        ("ProxyEnable", json!(2)),
        ("Other", json!("x")),
        ("ProxyServer", json!("embedded\0nul")),
        ("AutoConfigURL", json!(3)),
    ] {
        let mut invalid = local();
        invalid[name] = value;
        assert_eq!(
            update(&memory, PROXY, &invalid, None).unwrap_err(),
            BAD_SNAPSHOT
        );
    }
    assert!(decode(
        "ProxyOverride",
        Some(RegValue {
            bytes: vec![0],
            vtype: REG_SZ
        })
    )
    .is_err());
    assert!(decode(
        "ProxyEnable",
        Some(RegValue {
            bytes: vec![0, 0],
            vtype: REG_SZ
        })
    )
    .is_err());
    assert!(encode(
        "HTTP_PROXY",
        &json!({"exists":true,"kind":"Unsupported","value":"abc"})
    )
    .is_err());
    assert_eq!(memory.writes.get(), 0);
}
