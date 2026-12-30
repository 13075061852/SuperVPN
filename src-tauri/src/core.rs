//! Own the Windows proxy and the corresponding sing-box process as one session.
//! Mutations run on the desktop worker. Cancellation and reading the active port
//! never take the session lock, including from an event callback.
use crate::windows;
use reqwest::blocking::Client;
use serde_json::{json, Value};
use std::{
    fs::{self, OpenOptions},
    io::{ErrorKind, Write},
    net::{Ipv4Addr, TcpListener},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU16, AtomicU64, Ordering},
        Arc, Mutex, MutexGuard, OnceLock, TryLockError,
    },
    time::Instant,
};

mod process;
#[cfg(windows)]
pub(crate) use process::bind_lifetime;
use process::{Controller, Running, Staged};
#[cfg(test)]
mod tests;

pub const CONTROLLER_PORT: u16 = 19090;
const PROXY_CONFLICT: &str = "系统代理已被其他程序修改，未覆盖";
const CANCELLED: &str = "已取消连接";
const EXITED: &str = "代理内核已退出，请查看日志";
type Result<T> = std::result::Result<T, String>;
type Emit = Arc<dyn Fn(CoreEvent) + Send + Sync>;

pub enum CoreEvent {
    Stage(&'static str),
    Log(String, &'static str),
    Stopped { unexpected: bool },
}

pub fn port_available(port: u16) -> Result<()> {
    TcpListener::bind((Ipv4Addr::LOCALHOST, port))
        .map(drop)
        .map_err(|_| format!("端口 {port} 已被占用，请修改端口或关闭占用程序"))
}

fn proxy_settings(port: u16, bypass: bool) -> Value {
    let exclusions = if bypass {
        "<local>;localhost;127.*;10.*;192.168.*;172.16.*;172.17.*;172.18.*;172.19.*;172.2?.*;172.30.*;172.31.*"
    } else {
        "localhost;127.*"
    };
    json!({
        "ProxyEnable": 1,
        "ProxyServer": format!("127.0.0.1:{port}"),
        "ProxyOverride": exclusions,
        "AutoConfigURL": null,
    })
}

trait Proxy: Send + Sync {
    fn read(&self) -> Result<Value>;
    fn matches(&self, target: &Value) -> Result<bool>;
    fn set(&self, target: &Value, expected: &Value) -> Result<()>;
    fn restore(&self, backup: &Value) -> Result<bool>;
}

struct WindowsProxy;
impl Proxy for WindowsProxy {
    fn read(&self) -> Result<Value> {
        windows::read_proxy()
    }
    fn matches(&self, target: &Value) -> Result<bool> {
        windows::proxy_matches(target)
    }
    fn set(&self, target: &Value, expected: &Value) -> Result<()> {
        windows::set_proxy(target, Some(expected))
    }
    fn restore(&self, backup: &Value) -> Result<bool> {
        windows::restore_proxy(backup)
    }
}

/// Run after the single-instance lock, before migration or decryption. The
/// current app's recovery file must be usable even when state.bin is corrupt.
pub fn recover_startup(dir: &Path) -> Result<()> {
    startup_with(dir, &WindowsProxy)
}

fn startup_with(dir: &Path, proxy: &dyn Proxy) -> Result<()> {
    if !dir.try_exists().map_err(|_| "无法检查系统代理恢复记录")? {
        return Ok(());
    }
    let recovery = recover_proxy(dir, proxy);
    let cleanup = clean_stale_files(dir);
    recovery?;
    cleanup
}

fn recover_proxy(dir: &Path, proxy: &dyn Proxy) -> Result<bool> {
    let file = dir.join("proxy-recovery.json");
    let bytes = match fs::read(&file) {
        Ok(bytes) => bytes,
        Err(err) if err.kind() == ErrorKind::NotFound => return Ok(false),
        Err(_) => return Err("无法读取系统代理恢复记录".into()),
    };
    let mut backup: Value = serde_json::from_slice(&bytes).map_err(|_| "系统代理恢复记录损坏")?;
    // An interrupted LAN bypass change can leave either snapshot in the
    // registry. A foreign edit must not be mistaken for our new snapshot.
    if let Some(next) = backup.get("pendingTarget") {
        if proxy.matches(next).map_err(proxy_error)? {
            backup["target"] = next.clone();
        }
    }
    let restored = proxy.restore(&backup).map_err(proxy_error)?;
    fs::remove_file(file).map_err(|_| "无法移除系统代理恢复记录")?;
    Ok(restored)
}

struct Totals {
    at: Instant,
    upload: u64,
    download: u64,
}

struct Session {
    child: Running,
    controller: Arc<Controller>,
    previous: Value,
    target: Value,
    totals: Option<Totals>,
}

struct Inner {
    dir: PathBuf,
    exe: PathBuf,
    emit: Emit,
    proxy: Arc<dyn Proxy>,
    controller_port: u16,
    client: OnceLock<Client>,
    session: Mutex<Option<Session>>,
    port: AtomicU16,
    cancellation: AtomicU64,
}

#[derive(Clone)]
pub struct Core(Arc<Inner>);

impl Core {
    pub fn new(
        data_dir: PathBuf,
        exe: PathBuf,
        emit: impl Fn(CoreEvent) + Send + Sync + 'static,
    ) -> Self {
        Self(Arc::new(Inner {
            dir: data_dir,
            exe,
            emit: Arc::new(emit),
            proxy: Arc::new(WindowsProxy),
            controller_port: CONTROLLER_PORT,
            client: OnceLock::new(),
            session: Mutex::new(None),
            port: AtomicU16::new(0),
            cancellation: AtomicU64::new(0),
        }))
    }

    pub fn startup(&self) -> Result<()> {
        let inner = &self.0;
        let current = inner.lock();
        if current.is_some() {
            return Err("当前已有连接，无法执行启动清理".into());
        }
        startup_with(&inner.dir, inner.proxy.as_ref())
    }

    pub fn port(&self) -> Option<u16> {
        match self.0.port.load(Ordering::Acquire) {
            0 => None,
            port => Some(port),
        }
    }

    pub fn cancel(&self) {
        self.0.cancellation.fetch_add(1, Ordering::AcqRel);
    }

    pub fn stop(&self) -> Result<()> {
        self.cancel();
        let inner = &self.0;
        inner.retire(&mut inner.lock(), true, false)
    }

    pub fn start(&self, config: &Value, settings: &Value, replacing: bool) -> Result<()> {
        let inner = &self.0;
        let epoch = inner.cancellation.load(Ordering::Acquire);
        let check = || {
            if inner.cancellation.load(Ordering::Acquire) != epoch {
                Err(CANCELLED.to_owned())
            } else {
                Ok(())
            }
        };
        let mut current = inner.lock();
        check()?;
        (inner.emit)(CoreEvent::Stage("check"));
        check()?;
        if replacing {
            if self.port().is_none() {
                return Err("当前连接已结束".into());
            }
            inner.ensure_alive(&mut current)?;
        } else {
            inner.retire(&mut current, true, false)?;
        }

        let port = settings["mixedPort"]
            .as_u64()
            .and_then(|p| u16::try_from(p).ok())
            .filter(|p| *p >= 1024 && *p != inner.controller_port)
            .ok_or("代理端口须为 1024–65535 且不可与控制端口相同")?;
        let target = proxy_settings(port, settings["bypassLan"].as_bool().unwrap_or(true));
        let same_port = self.port() == Some(port);
        if !same_port {
            port_available(port)?;
        }
        if !replacing {
            port_available(inner.controller_port)?;
        }

        // A rejected candidate never tears down a working connection.
        let staged = Staged::create(config, port, inner.controller_port)?;
        let controller = staged.validate(&inner.exe, &inner.client, &check)?;
        check()?;
        let (previous, old_target) = if replacing {
            let old = inner.ensure_alive(&mut current)?;
            if !inner.proxy.matches(&old.target)? {
                return Err(PROXY_CONFLICT.into());
            }
            (old.previous.clone(), Some(old.target.clone()))
        } else {
            (inner.proxy.read()?, None)
        };
        check()?;

        // After crossing this point every failure must restore our own proxy,
        // including a lost port or cancellation before spawn.
        let result = (|| {
            if replacing {
                inner.retire(&mut current, false, false)?;
                if !same_port && !inner.recover_proxy()? {
                    return Err(PROXY_CONFLICT.to_owned());
                }
                port_available(inner.controller_port)?;
                port_available(port)?;
            }
            check()?;
            (inner.emit)(CoreEvent::Stage("start"));
            check()?;
            let child = staged.launch(&inner.exe, inner.emit.clone())?;
            let active = current.insert(Session {
                child,
                controller: Arc::new(controller),
                previous,
                target,
                totals: None,
            });
            active.child.wait_ready(&active.controller, &check)?;
            check()?;
            if let Some(expected) = old_target.as_ref().filter(|_| same_port) {
                if expected == &active.target {
                    // During restart another program may have taken ownership.
                    if !inner.proxy.matches(&active.target)? {
                        return Err(PROXY_CONFLICT.into());
                    }
                } else {
                    (inner.emit)(CoreEvent::Stage("proxy"));
                    check()?;
                    inner.update_bypass(&active.target, expected, &active.previous)?;
                }
            } else {
                (inner.emit)(CoreEvent::Stage("proxy"));
                check()?;
                inner.apply_proxy(&active.target, &active.previous)?;
            }
            active.child.ensure_alive()?;
            check()?;
            inner.port.store(port, Ordering::Release);
            Ok(())
        })();
        if result.is_err() {
            inner.retire(&mut current, true, false)?;
        }
        result
    }

    /// The caller also uses this for rollback if persisting the mode fails.
    pub fn apply_mode(&self, mode: &str) -> Result<()> {
        let inner = &self.0;
        let mut current = inner.lock();
        let active = inner.ensure_alive(&mut current)?;
        let result = active.controller.apply_mode(mode);
        inner.ensure_alive(&mut current)?;
        result
    }

    /// Called by the background UI ticker without holding the model lock.
    /// Skip busy generations. Healthy checks only try_wait on our child handle.
    pub fn poll_exit(&self) {
        if self.port().is_some() {
            if let Some(mut current) = self.0.try_lock() {
                let _ = self.0.ensure_alive(&mut current);
            }
        }
    }

    /// Never wait for the worker during a connection change, or hold its lock
    /// across the stats request. An old controller cannot publish stale totals.
    pub fn poll(&self) -> Option<Value> {
        let inner = &self.0;
        let controller = {
            let mut current = inner.try_lock()?;
            inner.ensure_alive(&mut current).ok()?.controller.clone()
        };
        let stats = controller.stats();
        let mut current = inner.try_lock()?;
        let active = inner.ensure_alive(&mut current).ok()?;
        if !Arc::ptr_eq(&controller, &active.controller) {
            return None;
        }
        let Some((upload, download, connections)) = stats else {
            active.totals = None;
            return Some(json!({"upSpeed": 0, "downSpeed": 0, "connections": 0}));
        };
        let at = Instant::now();
        let previous = active.totals.replace(Totals {
            at,
            upload,
            download,
        });
        let (up, down) = previous.map_or((0.0, 0.0), |old| {
            let elapsed = at.duration_since(old.at).as_secs_f64().max(0.001);
            (
                upload.saturating_sub(old.upload) as f64 / elapsed,
                download.saturating_sub(old.download) as f64 / elapsed,
            )
        });
        Some(json!({"upSpeed": up, "downSpeed": down, "connections": connections}))
    }
}

impl Inner {
    fn lock(&self) -> MutexGuard<'_, Option<Session>> {
        self.session.lock().unwrap_or_else(|e| e.into_inner())
    }

    fn try_lock(&self) -> Option<MutexGuard<'_, Option<Session>>> {
        match self.session.try_lock() {
            Ok(g) => Some(g),
            Err(TryLockError::Poisoned(e)) => Some(e.into_inner()),
            Err(TryLockError::WouldBlock) => None,
        }
    }

    fn ensure_alive<'a>(&self, current: &'a mut Option<Session>) -> Result<&'a mut Session> {
        if self.port.load(Ordering::Acquire) == 0 {
            return Err("当前连接已结束".into());
        }
        if current
            .as_mut()
            .is_some_and(|s| s.child.ensure_alive().is_err())
        {
            if let Err(err) = self.retire(current, true, true) {
                (self.emit)(CoreEvent::Log(err.clone(), "error"));
                return Err(err);
            }
            return Err(EXITED.into());
        }
        current.as_mut().ok_or_else(|| "当前连接已结束".into())
    }

    fn retire(&self, current: &mut Option<Session>, restore: bool, unexpected: bool) -> Result<()> {
        if self.port.swap(0, Ordering::AcqRel) != 0 {
            (self.emit)(CoreEvent::Stopped { unexpected });
            if unexpected {
                (self.emit)(CoreEvent::Log(
                    "内核意外退出，正在恢复系统代理".into(),
                    "error",
                ));
            }
        }
        let stopped = match current {
            Some(active) => active.child.terminate(),
            None => Ok(()),
        };
        if stopped.is_ok() {
            *current = None;
        }
        if restore {
            self.recover_proxy()?;
        }
        stopped
    }

    fn recover_proxy(&self) -> Result<bool> {
        recover_proxy(&self.dir, self.proxy.as_ref())
    }

    fn save_recovery(
        &self,
        target: &Value,
        previous: &Value,
        pending: Option<&Value>,
    ) -> Result<()> {
        let file = self.dir.join("proxy-recovery.json");
        let tmp = self.dir.join("proxy-recovery.json.tmp");
        let mut record =
            json!({"values": previous, "owned": target["ProxyServer"], "target": target});
        if let Some(next) = pending {
            record["pendingTarget"] = next.clone();
        }
        let mut handle = OpenOptions::new()
            .create_new(true)
            .write(true)
            .open(&tmp)
            .map_err(|_| "无法创建系统代理恢复记录")?;
        let write = handle
            .write_all(record.to_string().as_bytes())
            .and_then(|_| handle.sync_all());
        drop(handle);
        if write.and_then(|_| fs::rename(&tmp, &file)).is_err() {
            let _ = fs::remove_file(tmp);
            return Err("无法保存系统代理恢复记录".into());
        }
        Ok(())
    }

    fn update_bypass(&self, target: &Value, expected: &Value, previous: &Value) -> Result<()> {
        // Keep the original user's snapshot. Journal both possible targets until
        // the live registry write succeeds so a crash cannot strand a bypass list.
        self.save_recovery(expected, previous, Some(target))?;
        match self.proxy.set(target, expected) {
            Ok(()) => self.save_recovery(target, previous, None),
            Err(err) => {
                if err == windows::PROXY_CHANGED {
                    self.save_recovery(expected, previous, None)?;
                }
                Err(proxy_error(err))
            }
        }
    }

    fn apply_proxy(&self, target: &Value, previous: &Value) -> Result<()> {
        self.save_recovery(target, previous, None)?;
        let result = self.proxy.set(target, previous);
        // The compare-and-set rejected the write. Even if another program chose
        // the same endpoint, the proxy is not ours to restore.
        if matches!(&result, Err(err) if err == windows::PROXY_CHANGED) {
            fs::remove_file(self.dir.join("proxy-recovery.json"))
                .map_err(|_| "无法移除系统代理恢复记录")?;
        }
        result.map_err(proxy_error)
    }
}

impl Drop for Inner {
    fn drop(&mut self) {
        // The normal exit path uses stop() so errors can be shown to the user.
        // Still release a live session if the worker unwinds unexpectedly.
        let session = self.session.get_mut().unwrap_or_else(|e| e.into_inner());
        if let Some(mut active) = session.take() {
            let _ = active.child.terminate();
            let _ = self.recover_proxy();
        }
    }
}

fn proxy_error(err: String) -> String {
    if err == windows::PROXY_CHANGED {
        PROXY_CONFLICT.to_owned()
    } else {
        err
    }
}

fn runtime_file(name: &str) -> bool {
    let Some(stem) = name
        .strip_prefix("runtime-")
        .and_then(|s| s.strip_suffix(".json"))
    else {
        return false;
    };
    let digits = |s: &str| !s.is_empty() && s.bytes().all(|b| b.is_ascii_digit());
    let (pid, suffix) = stem.split_once('-').unwrap_or((stem, ""));
    digits(pid)
        && (stem == pid
            || matches!(
                suffix,
                "speed" | "check" | "check-0" | "check-1" | "check-2" | "check-3"
            )
            || suffix.strip_prefix("core-").is_some_and(digits))
}

fn clean_stale_files(dir: &Path) -> Result<()> {
    let err = "无法清理旧的临时配置";
    for entry in fs::read_dir(dir).map_err(|_| err)? {
        let entry = entry.map_err(|_| err)?;
        let filename = entry.file_name();
        let Some(name) = filename.to_str() else {
            continue;
        };
        if (runtime_file(name) || name == "proxy-recovery.json.tmp")
            && entry.file_type().map_err(|_| err)?.is_file()
        {
            fs::remove_file(entry.path()).map_err(|_| err)?;
        }
    }
    Ok(())
}
