//! Read-only discovery. Never execute a candidate or inspect process arguments.

use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::{
    collections::{HashMap, HashSet},
    fs::{self, File},
    io::Read,
    os::windows::fs::MetadataExt,
    path::{Component, Path, PathBuf},
    ptr,
    sync::Mutex,
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use windows_sys::Win32::{
    Foundation::CloseHandle,
    Globalization::{MultiByteToWideChar, CP_ACP, MB_ERR_INVALID_CHARS},
    Storage::FileSystem::{GetDriveTypeW, FILE_ATTRIBUTE_REPARSE_POINT},
    System::{
        Environment::ExpandEnvironmentStringsW,
        ProcessStatus::K32EnumProcesses,
        Threading::{
            OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
            PROCESS_QUERY_LIMITED_INFORMATION,
        },
        WindowsProgramming::DRIVE_FIXED,
    },
    UI::{
        Controls::Dialogs::{
            CommDlgExtendedError, GetOpenFileNameW, OFN_DONTADDTORECENT, OFN_EXPLORER,
            OFN_FILEMUSTEXIST, OFN_NOCHANGEDIR, OFN_NODEREFERENCELINKS, OFN_PATHMUSTEXIST,
            OPENFILENAMEW,
        },
        Shell::{
            SHGetFolderPathW, CSIDL_COMMON_STARTMENU, CSIDL_FLAG_DONT_VERIFY, CSIDL_STARTMENU,
        },
    },
};
use winreg::{enums::*, RegKey};

const ERROR: &str = "无法识别系统程序，请重试或手动添加";
const MAX_RECORDS: usize = 6000;
const MAX_APPS: usize = 2000;
const MAX_PATHS: usize = 32;
const MAX_PATH_LEN: usize = 2048;

fn wide(buf: &[u16]) -> Option<String> {
    let end = buf.iter().position(|c| *c == 0)?;
    String::from_utf16(&buf[..end]).ok()
}

fn valid_exe(path: &Path) -> Option<&str> {
    let file = path.file_name()?.to_str()?;
    if file.len() > 4
        && file.to_ascii_lowercase().ends_with(".exe")
        && !file
            .chars()
            .any(|c| c.is_control() || r#"\/:*?"<>|"#.contains(c))
    {
        Some(file)
    } else {
        None
    }
}

pub fn pick_process() -> Result<Option<String>, String> {
    let mut buffer = vec![0u16; 32768];
    let mut dialog = OPENFILENAMEW {
        lStructSize: std::mem::size_of::<OPENFILENAMEW>() as u32,
        lpstrFilter: windows_sys::w!("应用程序 (*.exe)\0*.exe\0"),
        lpstrTitle: windows_sys::w!("选择要分流的程序"),
        lpstrFile: buffer.as_mut_ptr(),
        nMaxFile: buffer.len() as u32,
        nFilterIndex: 1,
        Flags: OFN_FILEMUSTEXIST
            | OFN_PATHMUSTEXIST
            | OFN_NOCHANGEDIR
            | OFN_NODEREFERENCELINKS
            | OFN_DONTADDTORECENT
            | OFN_EXPLORER,
        ..Default::default()
    };
    // SAFETY: the strings and writable file buffer outlive this synchronous call.
    if unsafe { GetOpenFileNameW(&mut dialog) } == 0 {
        return if unsafe { CommDlgExtendedError() } == 0 {
            Ok(None)
        } else {
            Err("无法打开程序选择窗口".into())
        };
    }
    let selected = wide(&buffer).ok_or("无效的程序名")?;
    valid_exe(Path::new(&selected))
        .map(|s| Some(s.to_owned()))
        .ok_or_else(|| "请选择 .exe 程序".into())
}

#[derive(Default)]
struct App {
    process: String,
    name: String,
    running: bool,
    paths: Vec<String>,
    sources: Vec<&'static str>,
    rank: u8,
}

#[derive(Default)]
struct Scan {
    apps: HashMap<String, App>,
    records: usize,
    partial: bool,
    checked: HashMap<PathBuf, bool>,
    visited: HashSet<String>,
    fixed: HashMap<u8, bool>,
    windows: Option<PathBuf>,
}

fn candidate_path(file: &str) -> Option<u8> {
    let bytes = file.as_bytes();
    if bytes.len() < 3
        || bytes.len() > MAX_PATH_LEN * 4
        || !bytes[0].is_ascii_alphabetic()
        || &bytes[1..3] != b":\\"
        || file[3..]
            .chars()
            .any(|c| c.is_control() || r#"/:*?"<>|"#.contains(c))
        || Path::new(file)
            .components()
            .any(|c| c == Component::ParentDir)
    {
        return None;
    }
    Some(bytes[0].to_ascii_uppercase())
}

fn skipped(exe: &str) -> bool {
    let exe = exe.trim_end_matches(".exe");
    matches!(
        exe,
        "uninstall"
            | "setup"
            | "update"
            | "updater"
            | "crashpad_handler"
            | "svchost"
            | "conhost"
            | "dllhost"
            | "runtimebroker"
            | "werfault"
    ) || exe
        .strip_prefix("unins")
        .is_some_and(|suffix| suffix.bytes().all(|c| c.is_ascii_digit()))
}

fn expand(value: &str) -> Option<String> {
    let value = value.trim().trim_matches('"');
    if !value.contains('%') {
        return Some(value.to_string());
    }
    let text: Vec<u16> = value.encode_utf16().chain([0]).collect();
    let mut buffer = [0; MAX_PATH_LEN + 1];
    // SAFETY: both UTF-16 buffers are valid for the duration of the call.
    let size = unsafe {
        ExpandEnvironmentStringsW(text.as_ptr(), buffer.as_mut_ptr(), buffer.len() as u32)
    };
    if size == 0 || size as usize > buffer.len() {
        return None;
    }
    wide(&buffer)
}

fn icon_file(raw: &str) -> Option<String> {
    let path = match raw.rsplit_once(',') {
        Some((name, index)) if index.trim().parse::<i32>().is_ok() => name,
        _ => raw,
    };
    let path = expand(path)?;
    valid_exe(Path::new(&path))?;
    Some(path)
}

impl Scan {
    fn full(&self) -> bool {
        self.records >= MAX_RECORDS
    }

    fn local(&mut self, path: &Path) -> bool {
        let Some(drive) = path.to_str().and_then(candidate_path) else {
            return false;
        };
        let fixed = self.fixed.entry(drive).or_insert_with(|| {
            let root = [drive as u16, b':' as u16, b'\\' as u16, 0];
            // SAFETY: root is a local, NUL-terminated drive path.
            unsafe { GetDriveTypeW(root.as_ptr()) == DRIVE_FIXED }
        });
        if !*fixed {
            return false;
        }
        // Refuse directory junctions as well as file symlinks before following
        // a registry or shell path into a potentially remote location.
        let mut current = PathBuf::new();
        for part in path.components() {
            current.push(part);
            if !matches!(part, Component::Normal(_)) {
                continue;
            }
            if !*self.checked.entry(current.clone()).or_insert_with(|| {
                fs::symlink_metadata(&current)
                    .is_ok_and(|m| m.file_attributes() & FILE_ATTRIBUTE_REPARSE_POINT == 0)
            }) {
                return false;
            }
        }
        true
    }

    fn add(&mut self, path: &Path, title: &str, source: &'static str) {
        let Some(exe) = valid_exe(path) else { return };
        let key = exe.to_lowercase();
        if self.full() || skipped(&key) {
            return;
        }
        if source == "running"
            && self.windows.as_ref().is_some_and(|p| path.starts_with(p))
            && !matches!(
                key.as_str(),
                "notepad.exe"
                    | "mspaint.exe"
                    | "calc.exe"
                    | "explorer.exe"
                    | "cmd.exe"
                    | "powershell.exe"
                    | "pwsh.exe"
                    | "windowsterminal.exe"
            )
        {
            return;
        }
        if !self.local(path) || !path.is_file() {
            return;
        }
        self.record(path, title, source);
    }

    fn record(&mut self, path: &Path, title: &str, source: &'static str) {
        let (Some(exe), Some(file)) = (valid_exe(path), path.to_str()) else {
            return;
        };
        let rank = match source {
            "running" => 1,
            "registry" => 2,
            "start-menu" => 3,
            _ => return,
        };
        let group = self.apps.entry(exe.to_lowercase()).or_insert_with(|| App {
            process: exe.to_owned(),
            name: exe[..exe.len() - 4].to_owned(),
            ..Default::default()
        });
        let title = title.trim().replace(char::is_control, " ");
        if rank > group.rank && !title.is_empty() {
            group.rank = rank;
            group.name = title.chars().take(120).collect();
        }
        group.running |= source == "running";
        if group.paths.len() < MAX_PATHS
            && !group.paths.iter().any(|p| p.eq_ignore_ascii_case(file))
        {
            group.paths.push(file.to_owned());
        }
        if !group.sources.contains(&source) {
            group.sources.push(source);
        }
        self.records += 1;
    }

    fn running(&mut self) {
        let mut pids = [0u32; 8192];
        let mut bytes = 0;
        let size = std::mem::size_of_val(&pids) as u32;
        // SAFETY: pids has exactly size bytes. The process image query returns
        // only the executable path, with the handle closed on either outcome.
        if unsafe { K32EnumProcesses(pids.as_mut_ptr(), size, &mut bytes) } == 0 {
            self.partial = true;
            return;
        }
        self.partial |= bytes >= size;
        let mut buf = [0u16; MAX_PATH_LEN];
        for pid in pids.into_iter().take(bytes as usize / 4) {
            if self.full() {
                break;
            }
            let handle = unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid) };
            if handle.is_null() {
                continue;
            }
            let mut len = buf.len() as u32;
            let ok = unsafe {
                let ok = QueryFullProcessImageNameW(
                    handle,
                    PROCESS_NAME_WIN32,
                    buf.as_mut_ptr(),
                    &mut len,
                );
                CloseHandle(handle);
                ok
            };
            if ok != 0 {
                if let Ok(path) = String::from_utf16(&buf[..len as usize]) {
                    self.add(Path::new(&path), "", "running");
                }
            }
        }
    }

    fn install_dir(&mut self, path: &Path, title: &str) {
        if !self.local(path) || !self.visited.insert(path.to_string_lossy().to_lowercase()) {
            return;
        }
        let Ok(files) = fs::read_dir(path) else {
            return;
        };
        for file in files
            .flatten()
            .filter(|entry| valid_exe(&entry.path()).is_some())
            .take(40)
        {
            if self.full() {
                break;
            }
            self.add(&file.path(), title, "registry");
        }
    }

    fn registry(&mut self) {
        for (hive, branch) in [
            (HKEY_CURRENT_USER, "Software"),
            (HKEY_LOCAL_MACHINE, "Software"),
            (HKEY_LOCAL_MACHINE, r"Software\WOW6432Node"),
        ] {
            let base = RegKey::predef(hive);
            for suffix in ["App Paths", "Uninstall"] {
                let path = format!(r"{branch}\Microsoft\Windows\CurrentVersion\{suffix}");
                let Ok(parent) = base.open_subkey(&path) else {
                    continue;
                };
                for entry in parent.enum_keys().flatten().take(6000) {
                    if self.full() {
                        return;
                    }
                    let Ok(key) = parent.open_subkey_with_flags(entry, KEY_QUERY_VALUE) else {
                        continue;
                    };
                    let string = |name: &str| key.get_value::<String, _>(name).ok();
                    if suffix == "App Paths" {
                        if let Some(file) = string("").and_then(|s| expand(&s)) {
                            self.add(Path::new(&file), "", "registry");
                        }
                    } else if key.get_value::<u32, _>("SystemComponent").ok() != Some(1) {
                        let Some(name) = string("DisplayName") else {
                            continue;
                        };
                        if let Some(file) = string("DisplayIcon").and_then(|s| icon_file(&s)) {
                            self.add(Path::new(&file), &name, "registry");
                        }
                        if let Some(dir) = string("InstallLocation").and_then(|s| expand(&s)) {
                            self.install_dir(Path::new(&dir), &name);
                        }
                    }
                }
            }
        }
    }

    fn start_menu(&mut self) {
        for menu in [CSIDL_STARTMENU, CSIDL_COMMON_STARTMENU] {
            let mut buf = [0u16; 260];
            // SAFETY: SHGetFolderPathW requires a MAX_PATH output buffer.
            let hr = unsafe {
                SHGetFolderPathW(
                    ptr::null_mut(),
                    (menu | CSIDL_FLAG_DONT_VERIFY) as i32,
                    ptr::null_mut(),
                    0,
                    buf.as_mut_ptr(),
                )
            };
            if hr != 0 {
                continue;
            }
            let Some(root) = wide(&buf) else { continue };
            let mut queue = vec![PathBuf::from(root)];
            let mut budget = 2000;
            while let Some(dir) = queue.pop() {
                if !self.local(&dir) {
                    continue;
                }
                let Ok(entries) = fs::read_dir(dir) else {
                    continue;
                };
                for entry in entries.flatten() {
                    if self.full() || budget == 0 {
                        self.partial = true;
                        return;
                    }
                    let path = entry.path();
                    let Ok(kind) = entry.file_type() else {
                        continue;
                    };
                    if kind.is_dir() {
                        queue.push(path);
                        continue;
                    }
                    if !kind.is_file()
                        || !path
                            .extension()
                            .is_some_and(|e| e.eq_ignore_ascii_case("lnk"))
                        || !self.local(&path)
                    {
                        continue;
                    }
                    budget -= 1;
                    if let Some(target) = shortcut_path(&path) {
                        let name = path
                            .file_stem()
                            .and_then(|n| n.to_str())
                            .unwrap_or_default();
                        self.add(Path::new(&target), name, "start-menu");
                    }
                }
            }
        }
    }

    fn result(self) -> Value {
        let partial = self.partial || self.full() || self.apps.len() > MAX_APPS;
        let mut apps: Vec<_> = self.apps.into_iter().collect();
        apps.sort_by_cached_key(|(key, app)| (!app.running, app.name.to_lowercase(), key.clone()));
        let programs = apps
            .into_iter()
            .take(MAX_APPS)
            .map(|(key, app)| {
                let digest = format!("{:x}", Sha256::digest(key.as_bytes()));
                json!({"id": &digest[..16], "process":app.process, "name":app.name,
                "running":app.running,"paths":app.paths,"sources":app.sources})
            })
            .collect::<Vec<_>>();
        let time = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_millis() as u64;
        json!({"programs":programs,"partial":partial,"scannedAt":time})
    }
}

// Read only the local LinkInfo section of a Shell Link. Unlike resolving the
// shortcut via the shell, this cannot invoke a handler or follow a network link.
fn shortcut_path(path: &Path) -> Option<String> {
    let mut data = Vec::new();
    File::open(path)
        .ok()?
        .take(128 * 1024)
        .read_to_end(&mut data)
        .ok()?;
    link_info(&data)
}

fn link_info(data: &[u8]) -> Option<String> {
    fn number(buf: &[u8], at: usize) -> Option<usize> {
        Some(u32::from_le_bytes(buf.get(at..at + 4)?.try_into().ok()?) as usize)
    }
    if number(data, 0)? != 76
        || data.get(4..20)? != [1, 20, 2, 0, 0, 0, 0, 0, 192, 0, 0, 0, 0, 0, 0, 70]
    {
        return None;
    }
    let flags = number(data, 20)?;
    if flags & 2 == 0 {
        return None;
    }
    let mut offset = 76;
    if flags & 1 != 0 {
        offset += 2 + u16::from_le_bytes(data.get(76..78)?.try_into().ok()?) as usize;
    }
    let info = data.get(offset..)?;
    let info = info.get(..number(info, 0)?)?;
    let header = number(info, 4)?;
    if header < 28 || header > info.len() || number(info, 8)? & 1 == 0 {
        return None;
    }
    let unicode = header >= 36 && number(info, 28)? > 0;
    let start = number(info, if unicode { 28 } else { 16 })?;
    if start < header {
        return None;
    }
    let target = info.get(start..)?;
    if unicode {
        let units = target
            .as_chunks::<2>()
            .0
            .iter()
            .take(MAX_PATH_LEN + 1)
            .copied()
            .map(u16::from_le_bytes)
            .collect::<Vec<_>>();
        return wide(&units);
    }
    let length = target.iter().position(|b| *b == 0)?;
    let mut buf = [0; MAX_PATH_LEN];
    // SAFETY: target has at least length bytes, and the fixed-size destination
    // is passed together with its exact number of writable UTF-16 units.
    let count = unsafe {
        MultiByteToWideChar(
            CP_ACP,
            MB_ERR_INVALID_CHARS,
            target.as_ptr(),
            length as i32,
            buf.as_mut_ptr(),
            buf.len() as i32,
        )
    };
    if count <= 0 {
        return None;
    }
    String::from_utf16(&buf[..count as usize]).ok()
}

pub fn scan_programs(force: bool) -> Result<Value, String> {
    static CACHE: Mutex<Option<(Instant, Value)>> = Mutex::new(None);
    let request = Instant::now();
    let mut cache = CACHE.lock().map_err(|_| ERROR)?;
    if let Some((at, value)) = cache.as_ref() {
        if *at >= request || (!force && at.elapsed() < Duration::from_secs(30)) {
            return Ok(value.clone());
        }
    }
    let mut scan = Scan {
        windows: std::env::var_os("WINDIR").map(PathBuf::from),
        ..Default::default()
    };
    scan.running();
    scan.registry();
    scan.start_menu();
    let result = scan.result();
    *cache = Some((Instant::now(), result.clone()));
    Ok(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn candidates_reject_arguments_unc_parent_traversals_and_installers() {
        for value in [
            r"\\remote\share\app.exe",
            r"C:\x\..\app.exe",
            r"file://app.exe",
            r"C:\app.exe:stream",
            r"C:\foo?.exe",
        ] {
            assert!(candidate_path(value).is_none());
        }
        assert!(skipped("unins001.exe"));
        assert!(!skipped("browser.exe"));
        assert_eq!(
            icon_file(r#""C:\Apps\Browser.exe", -5"#).as_deref(),
            Some(r"C:\Apps\Browser.exe")
        );
        assert!(icon_file(r"C:\Apps\Browser.exe --flags").is_none());
        assert!(valid_exe(Path::new(r"C:\Apps\text.txt")).is_none());
    }

    #[test]
    fn grouping_prioritizes_start_menu_names_and_stable_exe_identity() {
        let mut scan = Scan::default();
        scan.record(Path::new(r"C:\App\Browser.exe"), "Browser", "running");
        scan.record(Path::new(r"D:\App\browser.EXE"), "网页浏览器", "start-menu");
        scan.record(Path::new(r"D:\App\browser.exe"), "Browser", "registry");
        let output = scan.result();
        assert_eq!(output["programs"].as_array().unwrap().len(), 1);
        let app = &output["programs"][0];
        assert_eq!(app["paths"].as_array().unwrap().len(), 2);
        assert_eq!(app["name"], "网页浏览器");
        assert_eq!(app["process"], "Browser.exe");
        assert_eq!(app["running"], true);
        assert_eq!(app["id"].as_str().unwrap().len(), 16);
    }

    #[test]
    fn links_extract_local_unicode_target_only_and_handle_truncation() {
        let path = r"C:\测试\示例.exe";
        let mut data = vec![0; 76 + 36];
        data[0] = 76;
        data[4..20].copy_from_slice(&[1, 20, 2, 0, 0, 0, 0, 0, 192, 0, 0, 0, 0, 0, 0, 70]);
        data[20] = 2;
        data[80] = 36;
        data[84] = 1;
        data[104] = 36;
        data.extend(path.encode_utf16().chain([0]).flat_map(u16::to_le_bytes));
        data[76] = (data.len() - 76) as u8;
        for end in 0..data.len() {
            assert!(link_info(&data[..end]).is_none());
        }
        data.extend(b"ignored arguments");
        assert_eq!(link_info(&data).as_deref(), Some(path));
        data[84] = 2;
        assert!(link_info(&data).is_none());
    }
}
