use serde_json::{json, Value};
use std::{io, ptr};
use windows_sys::Win32::{
    Networking::WinInet::{
        InternetSetOptionW, INTERNET_OPTION_REFRESH, INTERNET_OPTION_SETTINGS_CHANGED,
    },
    UI::WindowsAndMessaging::{
        SendMessageTimeoutW, HWND_BROADCAST, SMTO_ABORTIFHUNG, WM_SETTINGCHANGE,
    },
};
use winreg::{enums::*, RegKey, RegValue};

const INTERNET: &str = r"Software\Microsoft\Windows\CurrentVersion\Internet Settings";
const ENVIRONMENT: &str = "Environment";
const RUN: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
const RUN_NAME: &str = "app.supervpn.desktop";
const PROXY: &[&str] = &[
    "ProxyServer",
    "ProxyOverride",
    "AutoConfigURL",
    "ProxyEnable",
];
const ENV: &[&str] = &["HTTP_PROXY", "HTTPS_PROXY"];
const BAD_SNAPSHOT: &str = "无效的代理设置快照";
const READ_ERROR: &str = "无法读取 Windows 代理设置";
const WRITE_ERROR: &str = "无法写入 Windows 代理设置";
const ENV_CHANGED: &str = "代理环境变量已被其他程序修改，未覆盖";

/// Only returned for an expected-value mismatch **before** any writes.
/// The session owner uses this to discard its unused recovery record.
pub const PROXY_CHANGED: &str = "PROXY_CHANGED";

fn raw_string(value: &RegValue) -> Result<String, String> {
    let (pairs, trailing) = value.bytes.as_chunks::<2>();
    if !trailing.is_empty() {
        return Err(READ_ERROR.into());
    }
    let mut data: Vec<u16> = pairs.iter().copied().map(u16::from_le_bytes).collect();
    if data.last() == Some(&0) {
        data.pop();
    }
    if data.contains(&0) {
        return Err(READ_ERROR.into());
    }
    String::from_utf16(&data).map_err(|_| READ_ERROR.into())
}

fn decode(name: &str, raw: Option<RegValue>) -> Result<Value, String> {
    let Some(raw) = raw else {
        return Ok(if ENV.contains(&name) {
            json!({"exists": false})
        } else {
            Value::Null
        });
    };
    if ENV.contains(&name) {
        let kind = match raw.vtype {
            REG_SZ => "String",
            REG_EXPAND_SZ => "ExpandString",
            _ => return Err(READ_ERROR.into()),
        };
        return Ok(json!({"exists":true, "value":raw_string(&raw)?, "kind":kind}));
    }
    match (name, &raw.vtype) {
        ("ProxyEnable", &REG_DWORD) if raw.bytes.len() == 4 => {
            let value = u32::from_le_bytes(raw.bytes[..].try_into().map_err(|_| READ_ERROR)?);
            if value <= 1 {
                return Ok(json!(value));
            }
        }
        ("ProxyEnable", _) => {}
        // The Electron system-proxy snapshot stores plain string values only.
        // Reject unsupported types rather than silently lose their original kind.
        (_, &REG_SZ) => return Ok(json!(raw_string(&raw)?)),
        _ => {}
    }
    Err(READ_ERROR.into())
}

fn encode(name: &str, value: &Value) -> Result<Option<RegValue>, String> {
    let (text, vtype) = if ENV.contains(&name) {
        if value == &json!({"exists": false}) {
            return Ok(None);
        }
        if value["exists"] != true || value.as_object().map(|v| v.len()) != Some(3) {
            return Err(BAD_SNAPSHOT.into());
        }
        let kind = match value["kind"].as_str() {
            Some("String") => REG_SZ,
            Some("ExpandString") => REG_EXPAND_SZ,
            _ => return Err(BAD_SNAPSHOT.into()),
        };
        (value["value"].as_str(), kind)
    } else if value.is_null() {
        return Ok(None);
    } else if name == "ProxyEnable" {
        let number = value.as_u64().filter(|n| *n <= 1).ok_or(BAD_SNAPSHOT)?;
        return Ok(Some(RegValue {
            bytes: (number as u32).to_le_bytes().into(),
            vtype: REG_DWORD,
        }));
    } else {
        (value.as_str(), REG_SZ)
    };
    let text = text.filter(|s| !s.contains('\0')).ok_or(BAD_SNAPSHOT)?;
    Ok(Some(RegValue {
        bytes: text
            .encode_utf16()
            .chain([0])
            .flat_map(u16::to_le_bytes)
            .collect(),
        vtype,
    }))
}

fn validate(snapshot: &Value, fields: &[&str]) -> Result<(), String> {
    let object = snapshot
        .as_object()
        .filter(|v| v.len() == fields.len())
        .ok_or(BAD_SNAPSHOT)?;
    for &name in fields {
        encode(name, object.get(name).ok_or(BAD_SNAPSHOT)?)?;
    }
    Ok(())
}

trait Settings {
    fn read(&self, name: &str) -> Result<Value, String>;
    fn write(&self, name: &str, value: &Value) -> Result<(), String>;
    fn notify(&self, fields: &[&str]) -> Result<(), String>;

    fn snapshot(&self, fields: &[&str]) -> Result<Value, String> {
        let mut result = json!({});
        for &name in fields {
            result[name] = self.read(name)?;
        }
        Ok(result)
    }
}

impl Settings for RegKey {
    fn read(&self, name: &str) -> Result<Value, String> {
        match self.get_raw_value(name) {
            Ok(raw) => decode(name, Some(raw)),
            Err(e) if e.kind() == io::ErrorKind::NotFound => decode(name, None),
            Err(_) => Err(READ_ERROR.into()),
        }
    }

    fn write(&self, name: &str, value: &Value) -> Result<(), String> {
        match encode(name, value)? {
            Some(raw) => self.set_raw_value(name, &raw),
            None => self.delete_value(name),
        }
        .map_err(|_| WRITE_ERROR.into())
    }

    fn notify(&self, fields: &[&str]) -> Result<(), String> {
        if fields == ENV {
            let section = windows_sys::w!("Environment");
            // SAFETY: the section name is a static NUL-terminated UTF-16 string.
            // Broadcast is best effort; a hung recipient does not undo a saved value.
            unsafe {
                SendMessageTimeoutW(
                    HWND_BROADCAST,
                    WM_SETTINGCHANGE,
                    0,
                    section as isize,
                    SMTO_ABORTIFHUNG,
                    500,
                    ptr::null_mut(),
                );
            }
        } else {
            for option in [INTERNET_OPTION_SETTINGS_CHANGED, INTERNET_OPTION_REFRESH] {
                // SAFETY: these process-independent options take no buffer or handle.
                if unsafe { InternetSetOptionW(ptr::null_mut(), option, ptr::null_mut(), 0) } == 0 {
                    return Err("系统代理刷新失败".into());
                }
            }
        }
        Ok(())
    }
}

// Registry values are independent. Check the whole expected snapshot immediately
// before each mutation and verify again after the notification. On failure, undo
// only the intermediate state we can still attribute to this operation.
fn update(
    store: &impl Settings,
    fields: &[&str],
    target: &Value,
    expected: Option<&Value>,
) -> Result<(), String> {
    validate(target, fields)?;
    let before = store.snapshot(fields)?;
    let changed = if fields == ENV {
        ENV_CHANGED
    } else {
        PROXY_CHANGED
    };
    if let Some(expected) = expected {
        validate(expected, fields)?;
        if expected != &before {
            return Err(changed.into());
        }
    }
    if *target == before {
        return Ok(());
    }
    let mut pending = before.clone();
    let mut written = Vec::new();
    let outcome = (|| {
        for &name in fields {
            if before[name] == target[name] {
                continue;
            }
            if store.snapshot(fields)? != pending {
                return Err(if written.is_empty() {
                    changed
                } else {
                    "代理设置发生变化，已停止写入"
                }
                .into());
            }
            store.write(name, &target[name])?;
            pending[name] = target[name].clone();
            written.push(name);
        }
        store.notify(fields)?;
        if store.snapshot(fields)? != *target {
            return Err("代理设置未通过复核".into());
        }
        Ok(())
    })();
    if outcome.is_err() && !written.is_empty() {
        let mut reverted = false;
        for name in written.into_iter().rev() {
            if store.snapshot(fields).ok().as_ref() != Some(&pending)
                || store.write(name, &before[name]).is_err()
            {
                break;
            }
            pending[name] = before[name].clone();
            reverted = true;
        }
        if reverted {
            let _ = store.notify(fields);
        }
    }
    outcome
}

fn open_proxy(access: u32) -> Result<RegKey, String> {
    RegKey::predef(HKEY_CURRENT_USER)
        .open_subkey_with_flags(INTERNET, access)
        .map_err(|_| {
            if access == KEY_QUERY_VALUE {
                READ_ERROR
            } else {
                WRITE_ERROR
            }
            .into()
        })
}

pub fn read_proxy() -> Result<Value, String> {
    open_proxy(KEY_QUERY_VALUE)?.snapshot(PROXY)
}

pub fn proxy_matches(expected: &Value) -> Result<bool, String> {
    validate(expected, PROXY)?;
    Ok(read_proxy()? == *expected)
}

pub fn set_proxy(target: &Value, expected: Option<&Value>) -> Result<(), String> {
    update(
        &open_proxy(KEY_QUERY_VALUE | KEY_SET_VALUE)?,
        PROXY,
        target,
        expected,
    )
}

fn owned_by(current: &Value, owned: &str) -> bool {
    current["ProxyEnable"] == 1 && current["ProxyServer"].as_str() == Some(owned)
}

fn restore(
    backup: &Value,
    read: impl Fn() -> Result<Value, String>,
    write: impl Fn(&Value, &Value) -> Result<(), String>,
) -> Result<bool, String> {
    let owned = backup["owned"]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or(BAD_SNAPSHOT)?;
    validate(&backup["values"], PROXY)?;
    let target = backup.get("target");
    if let Some(target) = target {
        validate(target, PROXY)?;
        if !owned_by(target, owned) {
            return Err(BAD_SNAPSHOT.into());
        }
    }

    // A stale compare-and-set guarantees zero writes. Recheck ownership and
    // recompute the merge once if another app edited a setting in that gap.
    for attempt in 0..2 {
        let current = read()?;
        if !owned_by(&current, owned) {
            return Ok(false);
        }
        let mut values = backup["values"].clone();
        // Legacy Electron records lack the target and retain their original
        // restore behavior. For new records, roll back only untouched fields.
        if let Some(target) = target {
            for name in ["AutoConfigURL", "ProxyOverride"] {
                if current[name] != target[name] {
                    values[name] = current[name].clone();
                }
            }
        }
        match write(&values, &current) {
            Ok(()) => return Ok(true),
            Err(e) if e == PROXY_CHANGED && attempt == 0 => continue,
            Err(e) if e == PROXY_CHANGED => break,
            Err(e) => return Err(e),
        }
    }
    // Never signal a successful skip if the system still points to the
    // stopped proxy. The caller must retain its recovery record for retry.
    if owned_by(&read()?, owned) {
        return Err("系统代理设置仍在变化，已保留恢复记录，请稍后重试".into());
    }
    Ok(false)
}

pub fn restore_proxy(backup: &Value) -> Result<bool, String> {
    // Foreign/disabled proxy: no write access or notification needed.
    restore(backup, read_proxy, |target, expected| {
        set_proxy(target, Some(expected))
    })
}

pub fn read_environment() -> Result<Value, String> {
    match RegKey::predef(HKEY_CURRENT_USER).open_subkey_with_flags(ENVIRONMENT, KEY_QUERY_VALUE) {
        Ok(key) => key.snapshot(ENV),
        Err(e) if e.kind() == io::ErrorKind::NotFound => {
            Ok(json!({"HTTP_PROXY":{"exists":false},"HTTPS_PROXY":{"exists":false}}))
        }
        Err(_) => Err(READ_ERROR.into()),
    }
}

pub fn write_environment(target: &Value, expected: Option<&Value>) -> Result<(), String> {
    validate(target, ENV)?;
    let current = read_environment()?;
    if expected.is_some_and(|value| *value != current) {
        return Err(ENV_CHANGED.into());
    }
    if current == *target {
        return Ok(());
    }
    let (key, _) = RegKey::predef(HKEY_CURRENT_USER)
        .create_subkey_with_flags(ENVIRONMENT, KEY_QUERY_VALUE | KEY_SET_VALUE)
        .map_err(|_| WRITE_ERROR)?;
    update(&key, ENV, target, Some(&current))
}

fn login_command(exe: &std::path::Path) -> Result<String, String> {
    const ERROR: &str = "程序路径不适用于开机自启";
    let name = exe.to_str().ok_or(ERROR)?;
    if !exe.is_absolute() || name.contains(['"', '\0']) {
        return Err(ERROR.into());
    }
    let command = format!("\"{name}\" --autostart");
    if command.encode_utf16().count() > 260 {
        return Err(ERROR.into());
    }
    Ok(command)
}

pub fn set_autostart(enabled: bool) -> Result<(), String> {
    const ERROR: &str = "无法修改开机自启设置";
    let hkcu = RegKey::predef(HKEY_CURRENT_USER);
    if !enabled {
        let result = hkcu
            .open_subkey_with_flags(RUN, KEY_SET_VALUE)
            .and_then(|key| key.delete_value(RUN_NAME));
        return match result {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(()),
            Err(_) => Err(ERROR.into()),
        };
    }
    let exe = std::env::current_exe().map_err(|_| ERROR)?;
    let command = login_command(&exe)?;
    let (key, _) = hkcu
        .create_subkey_with_flags(RUN, KEY_SET_VALUE)
        .map_err(|_| ERROR)?;
    key.set_value(RUN_NAME, &command).map_err(|_| ERROR.into())
}

#[cfg(test)]
#[path = "registry_tests.rs"]
mod tests;
