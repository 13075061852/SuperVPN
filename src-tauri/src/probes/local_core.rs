//! One private loopback listener and one authenticated route per input node.
//! The user's active core, proxy settings and on-disk configuration are not used.
use super::Failure;
use base64::{engine::general_purpose::STANDARD, Engine};
use rand::{rngs::OsRng, RngCore};
use serde_json::{json, Value};
use std::{
    io::{BufRead, BufReader, Read},
    net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream},
    path::Path,
    process::{Child, Command, Stdio},
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc, Arc, Mutex,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

struct Diagnostics {
    startup: Failure,
    nodes: Vec<Failure>,
}
impl Diagnostics {
    fn record(&mut self, line: &str) {
        let failure = Failure::classify(line);
        self.startup = self.startup.min(failure);
        for tag in line.split("[latency-out-").skip(1) {
            let Some((index, _)) = tag.split_once(']') else {
                continue;
            };
            if let Ok(index) = index.parse::<usize>() {
                if let Some(slot) = self.nodes.get_mut(index) {
                    *slot = (*slot).min(failure);
                }
            }
        }
    }
}

pub(super) struct Probe<'a> {
    pub(super) address: SocketAddr,
    prefix: String,
    password: Zeroizing<String>,
    cancel: &'a AtomicBool,
    exited: AtomicBool,
    diagnostics: Arc<Mutex<Diagnostics>>,
}

impl<'a> Probe<'a> {
    pub(super) fn new(port: u16, count: usize, cancel: &'a AtomicBool) -> Result<Self, Failure> {
        let mut random = Zeroizing::new([0u8; 40]);
        OsRng
            .try_fill_bytes(random.as_mut())
            .map_err(|_| Failure::Core)?;
        let hex = |bytes: &[u8]| bytes.iter().map(|b| format!("{b:02x}")).collect::<String>();
        Ok(Self {
            address: (Ipv4Addr::LOCALHOST, port).into(),
            prefix: hex(&random[..8]),
            password: Zeroizing::new(hex(&random[8..])),
            cancel,
            exited: AtomicBool::new(false),
            diagnostics: Arc::new(Mutex::new(Diagnostics {
                startup: Failure::Core,
                nodes: vec![Failure::Connection; count],
            })),
        })
    }

    fn username(&self, index: usize) -> String {
        format!("{}-{index}", self.prefix)
    }
    pub(super) fn authorization(&self, index: usize) -> Zeroizing<String> {
        let secret = Zeroizing::new(format!(
            "{}:{}",
            self.username(index),
            self.password.as_str()
        ));
        Zeroizing::new(STANDARD.encode(secret.as_bytes()))
    }
    pub(super) fn cancelled(&self) -> bool {
        self.cancel.load(Ordering::Acquire)
    }
    pub(super) fn exited(&self) -> bool {
        self.exited.load(Ordering::Acquire)
    }
    pub(super) fn stopped(&self) -> bool {
        self.cancelled() || self.exited()
    }
    pub(super) fn failure(&self, index: usize, error: Failure) -> Failure {
        // Give the child's log pipe time to deliver the matching outbound's
        // error. Never use another outbound's diagnostic for this result.
        if !self.stopped() {
            thread::sleep(Duration::from_millis(30));
        }
        let detail = self.diagnostics.lock().unwrap().nodes[index];
        detail.min(if self.exited() { Failure::Core } else { error })
    }

    pub(super) fn config(&self, nodes: &[Value], config: &Value) -> Result<Value, Failure> {
        let bootstrap = config["dns"]["servers"]
            .as_array()
            .and_then(|servers| servers.iter().find(|server| server["tag"] == "bootstrap"))
            .ok_or(Failure::Core)?;
        let mut users = Vec::with_capacity(nodes.len());
        let mut outbounds = Vec::with_capacity(nodes.len());
        let mut rules = Vec::with_capacity(nodes.len() + 1);
        for (index, node) in nodes.iter().enumerate() {
            let username = self.username(index);
            let tag = format!("latency-out-{index}");
            let mut outbound = node["outbound"].as_object().ok_or(Failure::Core)?.clone();
            outbound.insert("tag".into(), json!(tag));
            users.push(json!({"username":username,"password":self.password.as_str()}));
            outbounds.push(outbound);
            rules.push(json!({"inbound":["latency-in"],"auth_user":[username],"action":"route","outbound":tag}));
        }
        rules.push(json!({"action":"reject"}));
        Ok(json!({
            "log":{"level":"error","timestamp":false},
            "dns":{"servers":[bootstrap],"final":"bootstrap","strategy":"prefer_ipv4"},
            "inbounds":[{"type":"mixed","tag":"latency-in","listen":"127.0.0.1","listen_port":self.address.port(),"users":users}],
            "outbounds":outbounds,
            "route":{"auto_detect_interface":true,"default_domain_resolver":"bootstrap","rules":rules}
        }))
    }
}

struct Worker {
    child: Child,
    pipes: Vec<JoinHandle<()>>,
    #[cfg(windows)]
    job: Option<std::os::windows::io::OwnedHandle>,
}

impl Drop for Worker {
    fn drop(&mut self) {
        let _ = self.child.kill();
        #[cfg(windows)]
        drop(self.job.take());
        let _ = self.child.wait();
        for pipe in self.pipes.drain(..) {
            let _ = pipe.join();
        }
    }
}

impl Worker {
    fn start(core: &Path, config: Value, probe: &Probe) -> Result<Self, Failure> {
        let mut command = Command::new(core);
        command
            .args(["run", "-c", "stdin"])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(windows_sys::Win32::System::Threading::CREATE_NO_WINDOW);
        }
        let child = command.spawn().map_err(|_| Failure::Core)?;
        let mut worker = Self {
            child,
            pipes: Vec::new(),
            #[cfg(windows)]
            job: None,
        };
        #[cfg(windows)]
        {
            worker.job =
                Some(crate::core::bind_lifetime(&worker.child).map_err(|_| Failure::Core)?);
        }
        let out = worker.child.stdout.take().ok_or(Failure::Core)?;
        let err = worker.child.stderr.take().ok_or(Failure::Core)?;
        for reader in [Box::new(out) as Box<dyn Read + Send>, Box::new(err)] {
            let diagnostics = probe.diagnostics.clone();
            worker.pipes.push(thread::Builder::new().spawn(move || {
                let mut lines=BufReader::new(reader);
                let mut buf=Vec::new();
                loop {
                    buf.clear();
                    if !matches!(lines.by_ref().take(16_384).read_until(b'\n',&mut buf),Ok(n) if n>0){ break; }
                    let line=String::from_utf8_lossy(&buf);
                    diagnostics.lock().unwrap().record(&line);
                }
            }).map_err(|_|Failure::Core)?);
        }
        let mut input = worker.child.stdin.take().ok_or(Failure::Core)?;
        // A large batch can fill stdin. Keep cancellation and startup timeout
        // responsive even if the binary stops reading before it consumes it.
        worker.pipes.push(
            thread::Builder::new()
                .spawn(move || {
                    let mut writer = std::io::BufWriter::new(&mut input);
                    let _ = serde_json::to_writer(&mut writer, &config);
                })
                .map_err(|_| Failure::Core)?,
        );
        Ok(worker)
    }
    fn alive(&mut self) -> bool {
        matches!(self.child.try_wait(), Ok(None))
    }
    fn wait_ready(&mut self, probe: &Probe) -> bool {
        let until = Instant::now() + Duration::from_secs(4);
        while Instant::now() < until && !probe.cancelled() && self.alive() {
            if TcpStream::connect_timeout(&probe.address, Duration::from_millis(100)).is_ok() {
                return self.alive();
            }
            thread::sleep(Duration::from_millis(75));
        }
        false
    }
}

pub(super) fn with_core(
    nodes: &[Value],
    config: &Value,
    core: &Path,
    cancel: &AtomicBool,
    run: impl FnOnce(&Probe),
) -> Result<(), Failure> {
    if cancel.load(Ordering::Acquire) {
        return Ok(());
    }
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).map_err(|_| Failure::Core)?;
    let port = listener.local_addr().map_err(|_| Failure::Core)?.port();
    let probe = Probe::new(port, nodes.len(), cancel)?;
    let isolated = probe.config(nodes, config)?;
    drop(listener);
    if probe.cancelled() {
        return Ok(());
    }
    let mut worker = Worker::start(core, isolated, &probe)?;
    if !worker.wait_ready(&probe) {
        drop(worker);
        return Err(probe.diagnostics.lock().unwrap().startup);
    }
    thread::scope(|scope| {
        let (done, rx) = mpsc::channel::<()>();
        let probe = &probe;
        // Dropping our private process also interrupts every blocked tunnel.
        // The done channel is disconnected on normal return and on unwinding.
        scope.spawn(move || {
            while !probe.cancelled() {
                if !worker.alive() {
                    probe.exited.store(true, Ordering::Release);
                    break;
                }
                if !matches!(
                    rx.recv_timeout(Duration::from_millis(20)),
                    Err(mpsc::RecvTimeoutError::Timeout)
                ) {
                    break;
                }
            }
            drop(worker);
        });
        run(probe);
        drop(done);
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn keep_classified_errors_private_and_isolated() {
        let mut diagnostics = Diagnostics {
            startup: Failure::Core,
            nodes: vec![Failure::Connection; 11],
        };
        diagnostics.record("auth [latency-out-1] authentication failed");
        diagnostics.record("[latency-out-10] x509: certificate signed by unknown authority");
        diagnostics.record("[latency-out-1] connection reset");
        diagnostics.record("[latency-out-25] unknown field");
        assert_eq!(diagnostics.nodes[1], Failure::Auth);
        assert_eq!(diagnostics.nodes[10], Failure::Trust);
        assert_eq!(diagnostics.nodes[0], Failure::Connection);
    }
}
