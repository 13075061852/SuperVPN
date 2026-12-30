//! Public GitHub Releases only. The UI supplies one confirmation bool, never
//! metadata, a download URL, an executable path or command-line arguments.
use base64::{engine::general_purpose::STANDARD, Engine};
use reqwest::{blocking::Client, redirect::Policy, Url};
use semver::Version;
use serde::Deserialize;
use serde_json::{json, Value};
use sha2::{Digest, Sha512};
use std::{
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    path::{Path, PathBuf},
    sync::{Arc, Condvar, Mutex, MutexGuard},
    thread,
    time::{Duration, Instant},
};

const CURRENT: &str = env!("CARGO_PKG_VERSION");
const RELEASES: &str = "https://github.com/13075061852/SuperVPN/releases";
const METADATA_LIMIT: u64 = 128 * 1024;
const INSTALLER_LIMIT: u64 = 2 * 1024 * 1024 * 1024;
const NETWORK: &str = "更新检查或下载失败，请检查网络及发布源";
const INTEGRITY: &str = "更新校验失败，未启动安装，请重新检查更新";
const INVALID_FILE: &str = "更新文件不存在或校验失败，请重新检查下载";
const NOT_READY: &str = "更新尚未下载完成";
const POLL: Duration = Duration::from_secs(60);
const FEEDBACK: Duration = Duration::from_secs(3);

type Checked<T> = Result<T, &'static str>;
type Body = Box<dyn Read + Send>;
type Fetch = dyn Fn(&str) -> Checked<Body> + Send + Sync;

#[derive(Deserialize)]
struct Metadata {
    version: String,
    path: String,
    sha512: String,
    files: Vec<Asset>,
}

#[derive(Deserialize)]
struct Asset {
    url: String,
    sha512: String,
    size: u64,
}

#[derive(Clone)]
struct Release {
    version: String,
    name: String,
    size: u64,
    digest: [u8; 64],
}

fn parse_release(mut body: Body) -> Checked<Option<Release>> {
    let mut bytes = Vec::new();
    body.by_ref()
        .take(METADATA_LIMIT + 1)
        .read_to_end(&mut bytes)
        .map_err(|_| NETWORK)?;
    if bytes.len() as u64 > METADATA_LIMIT {
        return Err(INTEGRITY);
    }
    let meta: Metadata = serde_yaml::from_slice(&bytes).map_err(|_| INTEGRITY)?;
    if meta.version.len() > 80 {
        return Err(INTEGRITY);
    }
    let version = Version::parse(&meta.version).map_err(|_| INTEGRITY)?;
    let current = Version::parse(CURRENT).map_err(|_| INTEGRITY)?;
    if !version.pre.is_empty() || !version.cmp_precedence(&current).is_gt() {
        return Ok(None);
    }
    let name = format!("SuperVPN-Setup-{version}.exe");
    let [file] = meta.files.as_slice() else {
        return Err(INTEGRITY);
    };
    if meta.path != name
        || file.url != name
        || file.sha512 != meta.sha512
        || !(2..=INSTALLER_LIMIT).contains(&file.size)
    {
        return Err(INTEGRITY);
    }
    let digest = STANDARD
        .decode(meta.sha512)
        .map_err(|_| INTEGRITY)?
        .try_into()
        .map_err(|_| INTEGRITY)?;
    Ok(Some(Release {
        version: meta.version,
        name,
        size: file.size,
        digest,
    }))
}

fn allowed_redirect(url: &Url) -> bool {
    if url.scheme() != "https"
        || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
        || url.fragment().is_some()
    {
        return false;
    }
    match url.host_str() {
        Some("github.com") => {
            // /releases/latest/download/latest.yml redirects through a tagged asset.
            let Some(tail) = url
                .path()
                .strip_prefix("/13075061852/SuperVPN/releases/download/v")
            else {
                return false;
            };
            let Some((version, name)) = tail.split_once('/') else {
                return false;
            };
            url.query().is_none()
                && version.len() <= 80
                && Version::parse(version).is_ok()
                && (name == "latest.yml" || name == format!("SuperVPN-Setup-{version}.exe"))
        }
        Some(
            "release-assets.githubusercontent.com"
            | "objects.githubusercontent.com"
            | "github-releases.githubusercontent.com",
        ) => url.path().starts_with("/github-production-release-asset/"),
        _ => false,
    }
}

fn fetch(url: &str) -> Checked<Body> {
    let client = Client::builder()
        .use_native_tls()
        .https_only(true)
        .referer(false)
        .user_agent(concat!("SuperVPN/", env!("CARGO_PKG_VERSION")))
        .connect_timeout(Duration::from_secs(15))
        .redirect(Policy::custom(|attempt| {
            if attempt.previous().len() <= 4 && allowed_redirect(attempt.url()) {
                attempt.follow()
            } else {
                attempt.stop()
            }
        }))
        .build()
        .map_err(|_| NETWORK)?;
    let timeout = if url.ends_with(".yml") { 30 } else { 900 };
    let response = client
        .get(url)
        .timeout(Duration::from_secs(timeout))
        .send()
        .map_err(|_| NETWORK)?;
    if response.status() != 200 {
        return Err(NETWORK);
    }
    Ok(Box::new(response))
}

fn check_bytes(
    input: &mut dyn Read,
    release: &Release,
    mut consume: impl FnMut(&[u8], u64) -> Checked<()>,
) -> Checked<()> {
    let mut hash = Sha512::new();
    let mut count = 0;
    let mut buf = vec![0; 128 * 1024];
    loop {
        let len = input.read(&mut buf).map_err(|_| NETWORK)?;
        if len == 0 {
            break;
        }
        let start = count;
        count += len as u64;
        if count > release.size {
            return Err(INTEGRITY);
        }
        // The prefix may be split across reads.
        for (i, byte) in buf[..len]
            .iter()
            .take(2_usize.saturating_sub(start as usize))
            .enumerate()
        {
            if *byte != b"MZ"[start as usize + i] {
                return Err(INTEGRITY);
            }
        }
        hash.update(&buf[..len]);
        consume(&buf[..len], count)?;
    }
    if count != release.size || hash.finalize()[..] != release.digest {
        return Err(INTEGRITY);
    }
    Ok(())
}

fn safe_path(path: &Path, directory: bool) -> Checked<()> {
    let info = path.symlink_metadata().map_err(|_| INTEGRITY)?;
    #[cfg(windows)]
    {
        use std::os::windows::fs::MetadataExt;
        use windows_sys::Win32::Storage::FileSystem::FILE_ATTRIBUTE_REPARSE_POINT;
        if info.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT != 0 {
            return Err(INTEGRITY);
        }
    }
    if (directory && info.is_dir()) || (!directory && info.is_file()) {
        Ok(())
    } else {
        Err(INTEGRITY)
    }
}

fn verified_file(dir: &Path, release: &Release) -> Checked<File> {
    let path = dir.join(&release.name);
    safe_path(dir, true)?;
    safe_path(&path, false)?;
    let mut options = OpenOptions::new();
    options.read(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        use windows_sys::Win32::Storage::FileSystem::{
            FILE_FLAG_OPEN_REPARSE_POINT, FILE_SHARE_READ,
        };
        // Keep this handle through the interactive launch to prevent replacement
        // between the last SHA-512 check and CreateProcess.
        options
            .share_mode(FILE_SHARE_READ)
            .custom_flags(FILE_FLAG_OPEN_REPARSE_POINT);
    }
    let mut file = options.open(path).map_err(|_| INTEGRITY)?;
    let meta = file.metadata().map_err(|_| INTEGRITY)?;
    if !meta.is_file() || meta.len() != release.size {
        return Err(INTEGRITY);
    }
    check_bytes(&mut file, release, |_, _| Ok(()))?;
    Ok(file)
}

struct State {
    view: Value,
    release: Option<Release>,
    verified: Option<File>,
    manual: bool,
    started: bool,
    disposed: bool,
    generation: u64,
}

struct Service {
    dir: PathBuf,
    enabled: bool,
    fetch: Box<Fetch>,
    notify: Box<dyn Fn(Value) + Send + Sync>,
    state: Mutex<State>,
    stop: Condvar,
}

#[derive(Clone)]
pub struct Updates(Arc<Service>);

impl Updates {
    pub fn new(
        dir: PathBuf,
        enabled: bool,
        notify: impl Fn(Value) + Send + Sync + 'static,
    ) -> Self {
        let view = json!({
            "supported":enabled, "currentVersion":CURRENT, "phase":if enabled { "idle" } else { "development" },
            "version":null,"percent":0,"transferred":0,"total":0,"error":null,"feedback":null,
        });
        Self(Arc::new(Service {
            dir: dir.join("updates"),
            enabled,
            fetch: Box::new(fetch),
            notify: Box::new(notify),
            stop: Condvar::new(),
            state: Mutex::new(State {
                view,
                release: None,
                verified: None,
                manual: false,
                started: false,
                disposed: false,
                generation: 0,
            }),
        }))
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.0.state.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn view(&self) -> Value {
        self.lock().view.clone()
    }

    fn publish(&self, state: MutexGuard<'_, State>) {
        let snapshot = state.view.clone();
        drop(state);
        (self.0.notify)(snapshot);
    }

    pub fn start(&self) {
        let mut state = self.lock();
        if !self.0.enabled || state.started || state.disposed {
            return;
        }
        state.started = true;
        drop(state);
        let service = self.clone();
        thread::spawn(move || loop {
            service.check(false);
            let (guard, _) = service
                .0
                .stop
                .wait_timeout_while(service.lock(), POLL, |s| !s.disposed)
                .unwrap_or_else(|e| e.into_inner());
            if guard.disposed {
                break;
            }
        });
    }

    pub fn check(&self, manual: bool) {
        let mut state = self.lock();
        if !self.0.enabled || state.disposed {
            return;
        }
        match state.view["phase"].as_str() {
            Some("checking" | "downloading") => {
                state.manual |= manual;
                return;
            }
            Some("ready" | "installing") => return,
            _ => (),
        }
        state.generation += 1;
        state.manual = manual;
        state.view["error"] = Value::Null;
        state.view["feedback"] = Value::Null;
        state.view["phase"] = json!("checking");
        self.publish(state);
        let service = self.clone();
        let spawn = thread::Builder::new()
            .name("check-update".into())
            .spawn(move || {
                let result = service.download();
                service.finish(result);
            });
        if spawn.is_err() {
            self.finish(Err(NETWORK));
        }
    }

    fn download(&self) -> Checked<Option<Release>> {
        let metadata = (self.0.fetch)(&format!("{RELEASES}/latest/download/latest.yml"))?;
        let Some(release) = parse_release(metadata)? else {
            return Ok(None);
        };
        let mut state = self.lock();
        if state.disposed {
            return Err(NETWORK);
        }
        state.view["phase"] = json!("downloading");
        state.view["version"] = json!(release.version);
        state.view["percent"] = json!(0);
        state.view["transferred"] = json!(0);
        state.view["total"] = json!(release.size);
        self.publish(state);
        let dir = &self.0.dir;
        fs::create_dir_all(dir).map_err(|_| NETWORK)?;
        safe_path(dir, true)?;
        let file = dir.join(&release.name);
        if file.try_exists().map_err(|_| NETWORK)? {
            safe_path(&file, false)?;
            if verified_file(dir, &release).is_ok() {
                return Ok(Some(release));
            }
        }
        let url = format!("{RELEASES}/download/v{}/{}", release.version, release.name);
        let mut stream = (self.0.fetch)(&url)?;
        let tmp = dir.join(format!("setup-{:016x}.part", rand::random::<u64>()));
        let mut writer = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)
            .map_err(|_| NETWORK)?;
        let mut last = Instant::now();
        let result = check_bytes(&mut stream, &release, |bytes, count| {
            if self.lock().disposed {
                return Err(NETWORK);
            }
            writer.write_all(bytes).map_err(|_| NETWORK)?;
            if last.elapsed() >= Duration::from_millis(200) || count == release.size {
                last = Instant::now();
                let mut state = self.lock();
                if state.disposed {
                    return Err(NETWORK);
                }
                state.view["transferred"] = json!(count);
                state.view["percent"] = json!(100.0 * count as f64 / release.size as f64);
                self.publish(state);
            }
            Ok(())
        })
        .and_then(|()| writer.sync_all().map_err(|_| NETWORK));
        drop(writer);
        if let Err(error) = result.and_then(|()| fs::rename(&tmp, file).map_err(|_| NETWORK)) {
            let _ = fs::remove_file(tmp);
            return Err(error);
        }
        Ok(Some(release))
    }

    fn finish(&self, result: Checked<Option<Release>>) {
        let mut state = self.lock();
        if state.disposed {
            return;
        }
        let phase = match result {
            Ok(Some(release)) => {
                state.view["transferred"] = json!(release.size);
                state.view["percent"] = json!(100);
                state.release = Some(release);
                "ready"
            }
            Ok(None) => "current",
            Err(error) => {
                state.view["error"] = json!(error);
                "error"
            }
        };
        state.view["phase"] = json!(phase);
        let feedback = std::mem::take(&mut state.manual) && phase != "ready";
        if feedback {
            state.view["feedback"] = json!(phase);
        }
        let generation = state.generation;
        self.publish(state);
        if feedback {
            let service = self.clone();
            thread::spawn(move || {
                let (mut state, _) = service
                    .0
                    .stop
                    .wait_timeout_while(service.lock(), FEEDBACK, |s| !s.disposed)
                    .unwrap_or_else(|e| e.into_inner());
                if !state.disposed && state.generation == generation {
                    state.view["feedback"] = Value::Null;
                    service.publish(state);
                }
            });
        }
    }

    /// Verification precedes any teardown. Starting the installer is owned by
    /// the explicit install command, never by polling, download or normal exit.
    pub fn prepare(&self, confirmed: bool) -> Result<PathBuf, String> {
        if !confirmed {
            return Err("请点击安装更新，确认退出软件并启动安装向导".into());
        }
        let mut state = self.lock();
        if !self.0.enabled || state.disposed || state.view["phase"] != "ready" {
            return Err(NOT_READY.into());
        }
        let release = state.release.clone().ok_or(NOT_READY)?;
        state.view["phase"] = json!("installing");
        state.view["error"] = Value::Null;
        self.publish(state);
        let result = verified_file(&self.0.dir, &release);
        let mut state = self.lock();
        if state.disposed || state.view["phase"] != "installing" {
            return Err(NOT_READY.into());
        }
        match result {
            Ok(verified) => {
                state.verified = Some(verified);
                Ok(self.0.dir.join(&release.name))
            }
            Err(_) => {
                state.release = None;
                state.view["phase"] = json!("error");
                state.view["error"] = json!(INVALID_FILE);
                self.publish(state);
                Err(INVALID_FILE.into())
            }
        }
    }

    pub fn failed(&self) {
        let mut state = self.lock();
        if !state.disposed && state.view["phase"] == "installing" {
            state.verified = None;
            state.view["phase"] = json!("ready");
            state.view["error"] = json!("无法安全退出或启动安装，未自动安装，请重试");
            self.publish(state);
        }
    }

    pub fn dispose(&self) {
        self.lock().disposed = true;
        self.0.stop.notify_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        io::Cursor,
        sync::{
            atomic::{AtomicUsize, Ordering},
            mpsc::{channel, Receiver},
            Barrier,
        },
    };
    use tempfile::TempDir;

    const NEXT: &str = "99.0.0";
    const BYTES: &[u8] = b"MZ-test-bytes-only";

    fn metadata(version: &str) -> Value {
        let name = format!("SuperVPN-Setup-{version}.exe");
        let hash = STANDARD.encode(Sha512::digest(BYTES));
        json!({
            "version":version, "sha512":hash,"path":name,
            "files":[{"url":name, "size":BYTES.len(), "sha512":hash}],
        })
    }

    fn body(data: impl Into<Vec<u8>>) -> Body {
        Box::new(Cursor::new(data.into()))
    }

    fn fixture(
        enabled: bool,
        fetch: impl Fn(&str) -> Checked<Body> + Send + Sync + 'static,
    ) -> (Updates, Receiver<Value>, TempDir) {
        let (tx, rx) = channel();
        let dir = tempfile::tempdir().unwrap();
        let mut service = Updates::new(dir.path().to_owned(), enabled, move |value| {
            let _ = tx.send(value);
        });
        Arc::get_mut(&mut service.0).unwrap().fetch = Box::new(fetch);
        (service, rx, dir)
    }

    fn wait(rx: &Receiver<Value>, phase: &str) -> Value {
        loop {
            let info = rx.recv_timeout(Duration::from_secs(5)).unwrap();
            if info["phase"] == phase {
                return info;
            }
        }
    }

    #[test]
    fn validates_metadata_and_ignores_downgrades_and_prerelease_versions() {
        for version in [
            CURRENT,
            "0.0.0",
            "99.0.0-alpha",
            &format!("{CURRENT}+build"),
        ] {
            assert!(parse_release(body(metadata(version).to_string()))
                .unwrap()
                .is_none());
        }
        let yaml = serde_yaml::to_string(&metadata(NEXT)).unwrap();
        assert_eq!(
            parse_release(body(yaml)).unwrap().unwrap().size,
            BYTES.len() as u64
        );
        for (path, bad) in [
            ("/version", json!("99.0.0/evil")),
            ("/path", json!("../payload.exe")),
            ("/files/0/url", json!("https://example.invalid/payload.exe")),
            ("/files/0/size", json!(INSTALLER_LIMIT + 1)),
            ("/files/0/sha512", json!("different")),
            ("/sha512", json!("invalid")),
            ("/files", json!([])),
        ] {
            let mut data = metadata(NEXT);
            *data.pointer_mut(path).unwrap() = bad;
            assert!(parse_release(body(data.to_string())).is_err());
        }
        assert!(parse_release(body(vec![0; METADATA_LIMIT as usize + 1])).is_err());
    }

    #[test]
    fn redirects_are_restricted_to_https_release_assets() {
        for url in [
            "https://github.com/13075061852/SuperVPN/releases/download/v0.7.0/latest.yml",
            "https://release-assets.githubusercontent.com/github-production-release-asset/1/demo?sig=mock",
        ] {
            assert!(allowed_redirect(&Url::parse(url).unwrap()));
        }
        for url in [
            "http://github.com/13075061852/SuperVPN/releases/download/v0.7.0/latest.yml",
            "https://github.com/other/repo/releases/download/v0.7.0/latest.yml",
            "https://github.com/13075061852/SuperVPN/releases/download/v0.7.0/renamed.exe",
            "https://release-assets.githubusercontent.com.example.invalid/github-production-release-asset/1/demo",
            "https://localhost:12345/payload",
            "https://example@github.com/13075061852/SuperVPN/releases/download/v0.7.0/latest.yml",
        ] {
            assert!(!allowed_redirect(&Url::parse(url).unwrap()));
        }
    }

    #[test]
    fn auto_download_is_verified_on_confirmation_and_failed_preparation_is_recoverable() {
        let (service, rx, dir) = fixture(true, |url| {
            if url.ends_with(".yml") {
                assert_eq!(url, format!("{RELEASES}/latest/download/latest.yml"));
                return Ok(body(metadata(NEXT).to_string()));
            }
            assert_eq!(
                url,
                format!("{RELEASES}/download/v{NEXT}/SuperVPN-Setup-{NEXT}.exe")
            );
            Ok(body(BYTES))
        });
        service.start();
        service.start();
        let start = wait(&rx, "downloading");
        assert_eq!(start["total"], BYTES.len());
        let ready = wait(&rx, "ready");
        assert_eq!(ready["percent"], 100);
        assert!(!ready.to_string().contains(".exe"));
        assert!(service.prepare(false).unwrap_err().contains("确认"));
        let path = service.prepare(true).unwrap();
        assert!(path.starts_with(dir.path()));
        assert_eq!(fs::read(&path).unwrap(), BYTES);
        assert!(service.prepare(true).is_err());
        #[cfg(windows)]
        assert!(fs::write(&path, b"overwrite").is_err());
        service.failed();
        assert_eq!(service.view()["phase"], "ready");
        let mut corrupt = BYTES.to_vec();
        corrupt[2] ^= 1;
        fs::write(&path, corrupt).unwrap();
        assert_eq!(service.prepare(true).unwrap_err(), INVALID_FILE);
        assert_eq!(service.view()["phase"], "error");
        service.check(true);
        wait(&rx, "checking");
        wait(&rx, "ready");
        assert_eq!(fs::read(&path).unwrap(), BYTES);
        service.dispose();
        assert!(service.prepare(true).is_err());
    }

    #[test]
    fn bad_digest_truncated_and_oversized_downloads_do_not_leave_executables() {
        for bytes in [
            b"MZ-truncated".as_slice(),
            b"MZ-test-bytes-onlY",
            b"MZ-test-bytes-only-extra",
        ] {
            let (service, rx, _dir) = fixture(true, move |url| {
                Ok(if url.ends_with(".yml") {
                    body(metadata(NEXT).to_string())
                } else {
                    body(bytes)
                })
            });
            service.check(true);
            let state = wait(&rx, "error");
            assert_eq!(state["error"], INTEGRITY);
            assert_eq!(state["feedback"], "error");
            assert_eq!(service.0.dir.read_dir().unwrap().count(), 0);
            assert!(service.prepare(true).is_err());
            service.dispose();
        }
    }

    #[test]
    fn manual_check_joins_background_poll_and_development_never_fetches() {
        let (disabled, _, _dir) = fixture(false, |_| panic!("disabled fetch"));
        disabled.start();
        disabled.check(true);
        assert_eq!(disabled.view()["phase"], "development");
        assert!(disabled.prepare(true).is_err());
        let gate = Arc::new(Barrier::new(2));
        let count = Arc::new(AtomicUsize::new(0));
        let (waiter, calls) = (gate.clone(), count.clone());
        let (service, rx, _dir) = fixture(true, move |_| {
            calls.fetch_add(1, Ordering::Relaxed);
            waiter.wait();
            Ok(body(metadata(CURRENT).to_string()))
        });
        service.check(false);
        service.check(true);
        gate.wait();
        assert_eq!(wait(&rx, "current")["feedback"], "current");
        assert_eq!(count.load(Ordering::Relaxed), 1);
        service.dispose();
        service.check(true);
        assert_eq!(count.load(Ordering::Relaxed), 1);
    }
}
