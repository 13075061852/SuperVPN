use crate::{domain, windows};
use serde_json::{json, Value};
use std::{
    fs,
    io::{ErrorKind, Write},
    path::{Path, PathBuf},
};
use zeroize::Zeroizing;

type Result<T> = std::result::Result<T, String>;
const SAVE: &str = "本地配置保存失败，原文件未覆盖";
const READ: &str = "本地配置无法读取，请检查系统账户或备份。未覆盖现有数据";
pub struct Store {
    pub dir: PathBuf,
    pub installed: bool,
}

impl Store {
    pub fn load(&self, legacy: Option<&Path>) -> Result<Value> {
        fs::create_dir_all(&self.dir).map_err(|_| SAVE)?;
        let mut data = match fs::read(self.dir.join("state.bin")) {
            Ok(bytes) => {
                let clear = Zeroizing::new(windows::unprotect(&bytes)?);
                serde_json::from_slice::<Value>(&clear).map_err(|_| READ)?
            }
            Err(e) if e.kind() == ErrorKind::NotFound => {
                if let Some(dir) = legacy {
                    let mut state = windows::read_legacy_state(dir)?.unwrap_or_else(|| json!({}));
                    if !state.is_object() {
                        return Err(READ.into());
                    }
                    let prefs = windows::read_legacy_preferences(dir)?;
                    // Import a stale recovery record only during the initial
                    // migration, after obtaining a consistent legacy profile.
                    let recovery = dir.join("proxy-recovery.json");
                    if recovery.try_exists().map_err(|_| READ)? {
                        let bytes = fs::read(&recovery).map_err(|_| READ)?;
                        let record: Value = serde_json::from_slice(&bytes).map_err(|_| READ)?;
                        if !record["values"].is_object() || !record["owned"].is_string() {
                            return Err(READ.into());
                        }
                        let mut tmp =
                            tempfile::NamedTempFile::new_in(&self.dir).map_err(|_| SAVE)?;
                        tmp.write_all(&bytes)
                            .and_then(|_| tmp.as_file().sync_all())
                            .map_err(|_| SAVE)?;
                        tmp.persist_noclobber(self.dir.join("proxy-recovery.json"))
                            .map_err(|_| SAVE)?;
                    }
                    state["migratedPreferences"] = prefs;
                    state
                } else {
                    json!({})
                }
            }
            Err(_) => return Err(READ.into()),
        };
        if !data.is_object() {
            return Err(READ.into());
        }
        if cfg!(feature = "qa") && data.get("nodes").is_none() {
            data["migratedPreferences"] = json!({"supervpn.autoConnect":"false"});
        }
        for key in [
            "nodes",
            "subscriptions",
            "rules",
            "informationNodes",
            "unsupportedNodes",
            "websiteRules",
        ] {
            if let Some(entries) = data.get(key) {
                if !entries
                    .as_array()
                    .is_some_and(|items| items.iter().all(Value::is_object))
                {
                    return Err(READ.into());
                }
            }
        }
        if data.get("settings").is_some_and(|v| !v.is_object()) {
            return Err(READ.into());
        }
        let startup = windows::read_startup()?;
        // QA measures the same read-only startup path but never imports
        // the operator's terminal settings into its synthetic profile.
        let env = if cfg!(feature = "qa") {
            &Value::Null
        } else {
            &startup["environment"]
        };
        let state = domain::run("initial", &data, env)?;
        if data != state || !self.dir.join("state.bin").is_file() {
            self.save(&state)?
        }
        Ok(json!({"state":state,"admin":startup["admin"].as_bool().unwrap_or(false)}))
    }
    pub fn save(&self, state: &Value) -> Result<()> {
        let original = Zeroizing::new(serde_json::to_vec(state).map_err(|_| SAVE)?);
        let bytes = windows::protect(&original)?;
        let mut temp = tempfile::NamedTempFile::new_in(&self.dir).map_err(|_| SAVE)?;
        temp.write_all(&bytes)
            .and_then(|_| temp.as_file().sync_all())
            .map_err(|_| SAVE)?;
        temp.persist(self.dir.join("state.bin")).map_err(|_| SAVE)?;
        Ok(())
    }
    pub fn terminal(
        &self,
        state: &Value,
        enabled: bool,
        recovery: &mut Option<Value>,
    ) -> Result<Value> {
        let backup = &state["terminalProxyBackup"];
        if enabled && !backup.is_null() {
            return Ok(state.clone());
        }
        let addr = format!("http://127.0.0.1:{}", state["settings"]["mixedPort"]);
        let owned = backup["owned"].as_str().unwrap_or(&addr);
        let current = windows::read_environment()?;
        let target = terminal_target(owned, backup, &current, enabled)?;
        let mut next = state.clone();
        if enabled {
            let original = terminal_target(owned, &Value::Null, &current, false)?;
            next["terminalProxyBackup"] = json!({"owned":addr,"values":original});
            self.save(&next)?;
            *recovery = Some(next["terminalProxyBackup"].clone());
        } else {
            next.as_object_mut().unwrap().remove("terminalProxyBackup");
        }
        if let Err(err) = windows::write_environment(&target, Some(&current)) {
            if enabled && windows::read_environment().as_ref() == Ok(&current) {
                self.save(state)?;
                *recovery = None;
            }
            return Err(err);
        }
        if !enabled {
            self.save(&next)?;
        }
        Ok(next)
    }
}
fn terminal_target(owned: &str, backup: &Value, current: &Value, enabled: bool) -> Result<Value> {
    let mut target = json!({});
    for k in ["HTTP_PROXY", "HTTPS_PROXY"] {
        let is_owned = |item: &Value| {
            item["exists"] == true
                && item["value"]
                    .as_str()
                    .is_some_and(|v| v.trim().trim_end_matches('/').eq_ignore_ascii_case(owned))
        };
        let original = if backup.is_null() {
            &current[k]
        } else {
            &backup["values"][k]
        };
        let restore = if is_owned(original) || original["exists"] != true {
            json!({"exists":false})
        } else {
            original.clone()
        };
        target[k] = if enabled {
            json!({"exists":true,"value":owned,"kind":"String"})
        } else {
            if !backup.is_null() && !is_owned(&current[k]) && current[k] != restore {
                return Err("终端代理已被其他程序修改，保留原值备份".into());
            }
            restore
        };
    }
    Ok(target)
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn encrypted_save_and_read_error_preserve_data() {
        let tmp = tempfile::tempdir().unwrap();
        let store = Store {
            dir: tmp.path().to_owned(),
            installed: false,
        };
        let original = json!({"nodes":[],"fixture":"mock private value"});
        store.save(&original).unwrap();
        let path = tmp.path().join("state.bin");
        let bytes = fs::read(&path).unwrap();
        assert!(!String::from_utf8_lossy(&bytes).contains("mock private value"));
        assert_eq!(
            serde_json::from_slice::<Value>(&windows::unprotect(&bytes).unwrap()).unwrap(),
            original
        );
        fs::write(&path, b"corrupt fixture").unwrap();
        assert!(store.load(None).is_err());
        assert_eq!(fs::read(path).unwrap(), b"corrupt fixture");
    }
    #[test]
    fn legacy_import_is_one_time_and_never_modifies_the_original() {
        let tmp = tempfile::tempdir().unwrap();
        let legacy = tmp.path().join("legacy");
        fs::create_dir_all(&legacy).unwrap();
        let store = Store {
            dir: tmp.path().join("new"),
            installed: false,
        };
        let original = json!({"nodes":[],"subscriptions":[],"settings":{"mixedPort":28192,"autoReconnect":false}});
        let cipher = windows::protect(&serde_json::to_vec(&original).unwrap()).unwrap();
        fs::write(legacy.join("state.bin"), &cipher).unwrap();
        let data = store.load(Some(&legacy)).unwrap();
        assert_eq!(data["state"]["settings"]["mixedPort"], 28192);
        assert_eq!(data["state"]["settings"]["autoReconnect"], false);
        assert_eq!(fs::read(legacy.join("state.bin")).unwrap(), cipher);
        fs::write(legacy.join("state.bin"), b"invalid").unwrap();
        assert_eq!(store.load(Some(&legacy)).unwrap()["state"], data["state"]);
    }
    #[test]
    fn malformed_legacy_items_never_commit_a_partial_migration() {
        let tmp = tempfile::tempdir().unwrap();
        let original = json!({"nodes":[],"subscriptions":[null],"settings":{}});
        fs::write(
            tmp.path().join("state.bin"),
            windows::protect(&serde_json::to_vec(&original).unwrap()).unwrap(),
        )
        .unwrap();
        let store = Store {
            dir: tmp.path().join("new"),
            installed: false,
        };
        assert!(store.load(Some(tmp.path())).is_err());
        assert!(!store.dir.join("state.bin").exists());
    }
    #[test]
    fn terminal_never_overwrites_external_edits() {
        let addr = "http://127.0.0.1:17890";
        let orig = json!({"HTTP_PROXY":{"exists":true,"value":"%MY_VAR%","kind":"ExpandString"},"HTTPS_PROXY":{"exists":false}});
        let backup = json!({"owned":addr,"values":orig});
        let mut active = terminal_target(addr, &Value::Null, &orig, true).unwrap();
        assert_eq!(
            terminal_target(addr, &backup, &active, false).unwrap(),
            orig
        );
        active["HTTP_PROXY"]["value"] = json!("external");
        assert!(terminal_target(addr, &backup, &active, false).is_err());
    }
}
