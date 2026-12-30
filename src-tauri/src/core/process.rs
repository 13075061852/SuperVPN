use super::{Client, CoreEvent, Emit, Result, Value, EXITED};
use rand::{rngs::OsRng, RngCore};
use reqwest::{header::HeaderValue, redirect::Policy};
use serde_json::json;
use std::{
    io::{BufRead, BufReader, Read, Write},
    path::Path,
    process::{Child, Command, ExitStatus, Stdio},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::{self, Receiver, SyncSender},
        Arc, OnceLock,
    },
    thread,
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

const CHECK_FAILED: &str = "内核配置检查失败，请检查节点和分流规则";
const CORE_ERROR: &str = "无法启动 sing-box 内核，请检查内核文件";
const STOP_FAILED: &str = "内核未能及时停止，请稍后重试";
const IO_ERROR: &str = "无法建立内核通信管道";
const START_TIMEOUT: &str = "内核启动超时，请查看日志";
const CONTROL_FAILED: &str = "内核控制接口尚未就绪";

pub(super) struct Controller {
    client: Client,
    auth: HeaderValue,
    url: String,
}

impl Controller {
    fn get(&self, path: &str, timeout: Duration, limit: u64) -> Result<Value> {
        let res = self
            .client
            .get(format!("{}{path}", self.url))
            .header(reqwest::header::AUTHORIZATION, self.auth.clone())
            .timeout(timeout)
            .send()
            .map_err(|_| CONTROL_FAILED)?;
        if !res.status().is_success() {
            return Err(CONTROL_FAILED.into());
        }
        let mut body = Vec::new();
        res.take(limit)
            .read_to_end(&mut body)
            .map_err(|_| CONTROL_FAILED)?;
        serde_json::from_slice(&body).map_err(|_| CONTROL_FAILED.into())
    }

    pub(super) fn stats(&self) -> Option<(u64, u64, usize)> {
        let body = self
            .get("/connections", Duration::from_secs(1), 16 << 20)
            .ok()?;
        Some((
            body["uploadTotal"].as_u64()?,
            body["downloadTotal"].as_u64()?,
            body["connections"].as_array().map_or(0, Vec::len),
        ))
    }

    pub(super) fn apply_mode(&self, mode: &str) -> Result<()> {
        let name = match mode {
            "rule" => "Rule",
            "direct" => "Direct",
            "global" => "Global",
            _ => return Err("无效的出站模式".into()),
        };
        let timeout = Duration::from_secs(2);
        let res = self
            .client
            .patch(format!("{}/configs", self.url))
            .header(reqwest::header::AUTHORIZATION, self.auth.clone())
            .timeout(timeout)
            .json(&json!({"mode": name}))
            .send()
            .map_err(|_| "出站模式切换失败")?;
        if !res.status().is_success() {
            return Err("出站模式切换失败".into());
        }
        // sing-box may return HTTP 204 for modes it silently ignored.
        let actual = self.get("/configs", timeout, 128 << 10)?;
        if actual["mode"]
            .as_str()
            .is_some_and(|v| v.eq_ignore_ascii_case(name))
        {
            Ok(())
        } else {
            Err("内核未确认新的出站模式".into())
        }
    }
}

/// Use exactly the same bytes for check and run. The config contains node
/// credentials, so it is piped through stdin, never a file or command line.
pub(super) struct Staged {
    bytes: Arc<Zeroizing<Vec<u8>>>,
    endpoint: String,
    auth: HeaderValue,
    redactions: Arc<Vec<Zeroizing<String>>>,
}

impl Staged {
    pub(super) fn create(config: &Value, port: u16, controller_port: u16) -> Result<Self> {
        let mut config = config.clone();
        let inbound = config
            .get_mut("inbounds")
            .and_then(Value::as_array_mut)
            .filter(|v| v.len() == 1 && v[0]["type"] == "mixed")
            .and_then(|v| v.first_mut())
            .ok_or("无效的本地代理配置")?;
        inbound["listen"] = json!("127.0.0.1");
        inbound["listen_port"] = json!(port);
        let endpoint = format!("127.0.0.1:{controller_port}");
        let mut key = Zeroizing::new([0_u8; 32]);
        OsRng
            .try_fill_bytes(key.as_mut())
            .map_err(|_| "无法创建内核控制凭据")?;
        let secret = Zeroizing::new(key.iter().map(|b| format!("{b:02x}")).collect::<String>());
        let mut auth = HeaderValue::from_str(&format!("Bearer {}", secret.as_str()))
            .map_err(|_| CORE_ERROR)?;
        auth.set_sensitive(true);
        let api = config
            .pointer_mut("/experimental/clash_api")
            .and_then(Value::as_object_mut)
            .ok_or("无效的内核控制配置")?;
        api.insert("external_controller".into(), json!(endpoint));
        api.insert("secret".into(), json!(secret.as_str()));
        let mut redactions = vec![secret];
        if let Some(nodes) = config["outbounds"].as_array() {
            for node in nodes {
                for key in [
                    "password",
                    "uuid",
                    "private_key",
                    "token",
                    "auth_str",
                    "username",
                ] {
                    if let Some(value) = node[key].as_str().filter(|s| !s.is_empty()) {
                        redactions.push(Zeroizing::new(value.to_owned()));
                    }
                }
            }
        }
        let bytes = serde_json::to_vec(&config).map_err(|_| CHECK_FAILED)?;
        Ok(Self {
            bytes: Arc::new(Zeroizing::new(bytes)),
            endpoint,
            auth,
            redactions: Arc::new(redactions),
        })
    }

    pub(super) fn validate(
        &self,
        exe: &Path,
        shared: &OnceLock<Client>,
        check: &impl Fn() -> Result<()>,
    ) -> Result<Controller> {
        let mut probe = self.spawn(exe, None)?;
        let deadline = Instant::now() + Duration::from_secs(15);
        let client = if let Some(client) = shared.get() {
            client.clone()
        } else {
            // Never pass controller credentials through an OS/environment proxy
            // or a redirect, even while the system proxy points at this process.
            let client = Client::builder()
                .no_proxy()
                .redirect(Policy::none())
                .use_native_tls()
                .build()
                .map_err(|_| "无法初始化本地内核控制器")?;
            let _ = shared.set(client.clone());
            client
        };
        loop {
            check()?;
            if let Some(status) = probe.status()? {
                if !status.success() {
                    return Err(CHECK_FAILED.into());
                }
                break;
            }
            if Instant::now() >= deadline {
                return Err("内核配置检查超时".into());
            }
            wait_step(&probe.child);
        }
        Ok(Controller {
            client,
            auth: self.auth.clone(),
            url: format!("http://{}", self.endpoint),
        })
    }

    pub(super) fn launch(self, exe: &Path, emit: Emit) -> Result<Running> {
        self.spawn(exe, Some(emit))
    }

    fn spawn(&self, exe: &Path, emit: Option<Emit>) -> Result<Running> {
        let output = || {
            if emit.is_some() {
                Stdio::piped()
            } else {
                Stdio::null()
            }
        };
        let mut cmd = Command::new(exe);
        cmd.args([if emit.is_some() { "run" } else { "check" }, "-c", "stdin"])
            .stdin(Stdio::piped())
            .stdout(output())
            .stderr(output());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            use windows_sys::Win32::System::Threading::CREATE_NO_WINDOW;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }
        let child = cmd.spawn().map_err(|_| CORE_ERROR)?;
        let (wake, started) = mpsc::sync_channel(1);
        let mut running = Running {
            child,
            started,
            logging: Arc::new(AtomicBool::new(true)),
            #[cfg(windows)]
            job: None,
        };
        #[cfg(windows)]
        {
            running.job = Some(bind_lifetime(&running.child)?);
        }
        if let Some(emit) = emit {
            let stdout = running.child.stdout.take().ok_or(IO_ERROR)?;
            let stderr = running.child.stderr.take().ok_or(IO_ERROR)?;
            for reader in [Box::new(stdout) as Box<dyn Read + Send>, Box::new(stderr)] {
                let emit = emit.clone();
                let logging = running.logging.clone();
                let redactions = self.redactions.clone();
                let wake = wake.clone();
                thread::Builder::new()
                    .name("core-output".into())
                    .spawn(move || read_log(reader, emit, logging, redactions, wake))
                    .map_err(|_| IO_ERROR)?;
            }
        }
        // Large configs can fill the pipe. Never block the worker on a stalled
        // reader: cancellation and the deadline must still terminate the child.
        let bytes = self.bytes.clone();
        let mut stdin = running.child.stdin.take().ok_or(IO_ERROR)?;
        thread::Builder::new()
            .name("core-input".into())
            .spawn(move || {
                let _ = stdin.write_all(&bytes);
            })
            .map_err(|_| IO_ERROR)?;
        Ok(running)
    }
}

pub(super) struct Running {
    pub(super) child: Child,
    started: Receiver<()>,
    logging: Arc<AtomicBool>,
    #[cfg(windows)]
    job: Option<std::os::windows::io::OwnedHandle>,
}

impl Running {
    fn status(&mut self) -> Result<Option<ExitStatus>> {
        self.child.try_wait().map_err(|_| "无法读取内核状态".into())
    }

    pub(super) fn ensure_alive(&mut self) -> Result<()> {
        if self.status()?.is_some() {
            return Err(EXITED.into());
        }
        Ok(())
    }

    pub(super) fn wait_ready(
        &mut self,
        controller: &Controller,
        check: &impl Fn() -> Result<()>,
    ) -> Result<()> {
        let deadline = Instant::now() + Duration::from_secs(8);
        let mut intervals = [35, 45, 60, 100].into_iter().chain(std::iter::repeat(180));
        loop {
            let interval = Duration::from_millis(intervals.next().unwrap());
            let next = (Instant::now() + interval).min(deadline);
            let hinted = loop {
                check()?;
                self.ensure_alive()?;
                let left = next.saturating_duration_since(Instant::now());
                if left.is_zero() {
                    break false;
                }
                let slice = left.min(Duration::from_millis(20));
                match self.started.recv_timeout(slice) {
                    Ok(()) => break true,
                    Err(mpsc::RecvTimeoutError::Disconnected) => thread::sleep(slice),
                    Err(mpsc::RecvTimeoutError::Timeout) => (),
                }
            };
            check()?;
            self.ensure_alive()?;
            let left = deadline.saturating_duration_since(Instant::now());
            if left.is_zero() {
                return Err(START_TIMEOUT.into());
            }
            // A log line only wakes this probe. An authenticated /version
            // response is required even if the process printed "started".
            let timeout = if hinted {
                Duration::from_millis(500)
            } else {
                interval
            };
            if let Ok(version) = controller.get("/version", left.min(timeout), 64 << 10) {
                if version["version"].as_str().is_some_and(|s| !s.is_empty()) {
                    return self.ensure_alive();
                }
            }
        }
    }

    pub(super) fn terminate(&mut self) -> Result<()> {
        self.logging.store(false, Ordering::Release);
        if self.status()?.is_some() {
            return Ok(());
        }
        if self.child.kill().is_err() && self.status()?.is_none() {
            return Err(STOP_FAILED.into());
        }
        let deadline = Instant::now() + Duration::from_secs(4);
        while self.status()?.is_none() {
            if Instant::now() >= deadline {
                return Err(STOP_FAILED.into());
            }
            wait_step(&self.child);
        }
        Ok(())
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        let _ = self.terminate();
    }
}

#[cfg(windows)]
fn wait_step(child: &Child) {
    use std::os::windows::io::AsRawHandle;
    use windows_sys::Win32::System::Threading::WaitForSingleObject;
    // SAFETY: the borrowed child owns a live process handle for this wait.
    unsafe {
        WaitForSingleObject(child.as_raw_handle(), 20);
    }
}

#[cfg(not(windows))]
fn wait_step(_: &Child) {
    thread::sleep(Duration::from_millis(10));
}

#[cfg(windows)]
pub(crate) fn bind_lifetime(child: &Child) -> Result<std::os::windows::io::OwnedHandle> {
    use std::os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle};
    use windows_sys::Win32::System::JobObjects::{
        AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
        SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
        JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    };
    // SAFETY: the unnamed job handle is unique and non-inheritable. Both
    // borrowed handles remain valid through assignment; the matching structure
    // is initialized and lives through the SetInformationJobObject call.
    unsafe {
        let raw = CreateJobObjectW(std::ptr::null(), std::ptr::null());
        if raw.is_null() {
            return Err(CORE_ERROR.into());
        }
        let job = OwnedHandle::from_raw_handle(raw);
        let mut info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
        info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        if SetInformationJobObject(
            raw,
            JobObjectExtendedLimitInformation,
            (&info as *const JOBOBJECT_EXTENDED_LIMIT_INFORMATION).cast(),
            std::mem::size_of_val(&info) as u32,
        ) == 0
            || AssignProcessToJobObject(raw, child.as_raw_handle()) == 0
        {
            return Err(CORE_ERROR.into());
        }
        Ok(job)
    }
}

fn read_log(
    stream: impl Read,
    emit: Emit,
    logging: Arc<AtomicBool>,
    redactions: Arc<Vec<Zeroizing<String>>>,
    started: SyncSender<()>,
) {
    let mut input = BufReader::new(stream);
    let mut buf = Vec::with_capacity(2048);
    let mut overflow = false;
    let mut hinted = false;
    while logging.load(Ordering::Acquire) {
        buf.clear();
        match input.by_ref().take(8192).read_until(b'\n', &mut buf) {
            Ok(0) | Err(_) => break,
            Ok(_) => (),
        }
        if buf.len() == 8192 && !buf.ends_with(b"\n") {
            overflow = true;
            continue;
        }
        if std::mem::take(&mut overflow) || !logging.load(Ordering::Acquire) {
            continue;
        }
        let mut ansi = false;
        let line: String = String::from_utf8_lossy(&buf)
            .chars()
            .filter(|&c| {
                if c == '\x1b' {
                    ansi = true;
                }
                if ansi {
                    if c == 'm' {
                        ansi = false;
                    }
                    return false;
                }
                !c.is_control()
            })
            .collect();
        let lower = line.to_ascii_lowercase();
        if !hinted && lower.contains("sing-box started") {
            let _ = started.try_send(());
            hinted = true;
        }
        if line.trim().is_empty() {
            continue;
        }
        let level = if lower.contains("error") || lower.contains("fatal") {
            "error"
        } else if lower.contains("warn") {
            "warn"
        } else {
            "info"
        };
        let sensitive = [
            "://",
            "authorization",
            "password",
            "secret",
            "token=",
            "private_key",
            "@",
        ]
        .iter()
        .any(|s| lower.contains(s))
            || redactions.iter().any(|s| line.contains(s.as_str()));
        let message = if sensitive {
            "内核日志包含敏感信息，已隐藏".into()
        } else {
            line.chars().take(1200).collect()
        };
        (emit)(CoreEvent::Log(message, level));
    }
}

#[cfg(test)]
#[test]
fn startup_hint_strips_ansi_and_sensitive_log_lines_are_redacted() {
    let input = b"\x1b[32mINFO\x1b[0m sing-box started (0.1s)\r\nERROR demo-value-abc\nWARN https://example.invalid/hidden\n";
    let (wake, hint) = mpsc::sync_channel(1);
    let (send, events) = mpsc::channel();
    read_log(
        input.as_slice(),
        Arc::new(move |event| {
            if let CoreEvent::Log(message, level) = event {
                send.send((message, level)).unwrap();
            }
        }),
        Arc::new(AtomicBool::new(true)),
        Arc::new(vec![Zeroizing::new("demo-value-abc".into())]),
        wake,
    );
    assert_eq!(hint.try_recv(), Ok(()));
    let logs: Vec<_> = events.into_iter().collect();
    assert_eq!(logs.len(), 3);
    assert_eq!(logs[0].0, "INFO sing-box started (0.1s)");
    assert_eq!(logs[1].1, "error");
    assert_eq!(logs[2].1, "warn");
    assert!(logs[1..].iter().all(|(line, _)| line.ends_with("已隐藏")));
}
