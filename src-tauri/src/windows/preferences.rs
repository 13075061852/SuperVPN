//! Import only allowlisted renderer preferences from Electron's file:// origin.
//! LevelDB recovery creates and deletes files, so it runs in an in-memory
//! filesystem. The original database is opened read-only, never by the engine.

use rusty_leveldb::{in_memory, LdbIterator, DB};
use serde_json::{json, Value};
use std::{
    fs::{self, File, OpenOptions},
    io::{Read, Write},
    os::windows::fs::OpenOptionsExt,
    path::Path,
};

const ERROR: &str = "无法安全读取旧版偏好设置，请先退出旧版客户端";
const ORIGIN: &[u8] = b"_file://\0";
const MAX_BYTES: u64 = 64 * 1024 * 1024;

// The LevelDB recovery reader stops at a damaged record, potentially losing
// the last change to autoConnect. Reject a corrupt or truncated journal first.
fn valid_journal(data: &[u8]) -> bool {
    let mut fragmented = false;
    for block in data.chunks(32768) {
        let mut tail = block;
        while tail.len() >= 7 {
            let len = u16::from_le_bytes([tail[4], tail[5]]) as usize;
            if len + 7 > tail.len() {
                return false;
            }
            match (tail[6], fragmented) {
                (1, false) | (4, true) => fragmented = false,
                (2, false) | (3, true) => fragmented = true,
                _ => return false,
            }
            let crc = crc32c::crc32c(&tail[6..len + 7])
                .rotate_right(15)
                .wrapping_add(0xa282ead8);
            if tail[..4] != crc.to_le_bytes() {
                return false;
            }
            tail = &tail[len + 7..];
        }
        if !tail.is_empty() && (block.len() != 32768 || tail.iter().any(|b| *b != 0)) {
            return false;
        }
    }
    !fragmented
}

fn string(bytes: &[u8]) -> Result<String, String> {
    match bytes.split_first() {
        Some((1, text)) => Ok(text.iter().copied().map(char::from).collect()),
        Some((0, text)) => {
            let (pairs, trailing) = text.as_chunks::<2>();
            if !trailing.is_empty() {
                return Err(ERROR.into());
            }
            let text: Vec<_> = pairs.iter().copied().map(u16::from_le_bytes).collect();
            String::from_utf16(&text).map_err(|_| ERROR.into())
        }
        _ => Err(ERROR.into()),
    }
}

fn allowlisted(name: &str) -> bool {
    matches!(
        name,
        "supervpn.autoConnect" | "supervpn.hideUnavailable" | "supervpn.selectedSource"
    ) || name.strip_prefix("supervpn.quotaGB.").is_some_and(|id| {
        !id.is_empty()
            && id.len() <= 128
            && id
                .bytes()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
    })
}

fn parse_preferences(mut db: DB) -> Result<Value, String> {
    let snapshot = db.get_snapshot();
    if db
        .get_at(&snapshot, b"VERSION")
        .map_err(|_| ERROR)?
        .as_deref()
        != Some(b"1")
    {
        return Err(ERROR.into());
    }
    let mut result = json!({});
    let mut iterator = db.new_iter_at(snapshot).map_err(|_| ERROR)?;
    iterator.seek(ORIGIN);
    while let Some((key, value)) = iterator.current() {
        let Some(key) = key.strip_prefix(ORIGIN) else {
            break;
        };
        let name = string(key)?;
        if allowlisted(&name) {
            let value = string(&value)?;
            if value.len() > 512
                || value.contains('\0')
                || (name == "supervpn.autoConnect" && !matches!(value.as_str(), "true" | "false"))
            {
                return Err(ERROR.into());
            }
            result[name] = Value::String(value);
        }
        if !iterator.advance() {
            break;
        }
    }
    Ok(result)
}

pub fn read_legacy_preferences(dir: &Path) -> Result<Value, String> {
    let source = dir.join("Local Storage").join("leveldb");
    if !source.try_exists().map_err(|_| ERROR)? {
        return Ok(json!({}));
    }
    // An exclusive read handle prevents taking a torn snapshot while Chromium
    // is still writing, or while the old client is opening the same database.
    let _lock = OpenOptions::new()
        .read(true)
        .share_mode(0)
        .open(source.join("LOCK"))
        .map_err(|_| ERROR)?;
    let dst = Path::new("supervpn-memory-import");
    let mut options = in_memory();
    options.create_if_missing = false;
    options.paranoid_checks = true;
    let mut remaining = MAX_BYTES;
    let mut count = 0;
    for entry in fs::read_dir(&source).map_err(|_| ERROR)? {
        let entry = entry.map_err(|_| ERROR)?;
        let file = entry.file_name();
        let name = file.to_str().ok_or(ERROR)?;
        let journal = name.starts_with("MANIFEST-") || name.ends_with(".log");
        if !(journal || name == "CURRENT" || name.ends_with(".ldb") || name.ends_with(".sst")) {
            continue;
        }
        count += 1;
        if count > 1024 || !entry.file_type().map_err(|_| ERROR)?.is_file() {
            return Err(ERROR.into());
        }
        let mut data = Vec::new();
        File::open(entry.path())
            .map_err(|_| ERROR)?
            .take(remaining + 1)
            .read_to_end(&mut data)
            .map_err(|_| ERROR)?;
        remaining = remaining.checked_sub(data.len() as u64).ok_or(ERROR)?;
        if journal && !valid_journal(&data) {
            return Err(ERROR.into());
        }
        options
            .env
            .open_writable_file(&dst.join(file))
            .map_err(|_| ERROR)?
            .write_all(&data)
            .map_err(|_| ERROR)?;
    }
    // Invalid legacy storage must never cause a fresh profile or a default-on
    // connection. Some malformed LevelDB structures trigger assertions in the reader.
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        parse_preferences(DB::open(dst, options).map_err(|_| ERROR)?)
    }))
    .map_err(|_| ERROR.to_owned())?
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn import_reads_compacted_table_and_newer_edits() {
        let dir = tempfile::tempdir().unwrap();
        let source = dir.path().join("Local Storage").join("leveldb");
        fs::create_dir_all(&source).unwrap();
        {
            let mut db = DB::open(
                &source,
                rusty_leveldb::Options {
                    compressor: 1, // Snappy, as used by Chromium.
                    ..Default::default()
                },
            )
            .unwrap();
            db.put(b"VERSION", b"1").unwrap();
            db.put(b"_file://\0\x01supervpn.autoConnect", b"\x01false")
                .unwrap();
            db.put(b"_file://\0\x01supervpn.selectedSource", b"\x01old")
                .unwrap();
            db.compact_range(b"", b"\xff").unwrap();
            db.put(b"_file://\0\x01supervpn.selectedSource", b"\x01new")
                .unwrap();
            db.flush().unwrap();
        }
        let table = fs::read_dir(&source)
            .unwrap()
            .flatten()
            .find(|entry| entry.path().extension().is_some_and(|v| v == "ldb"))
            .unwrap()
            .path();
        assert_eq!(
            read_legacy_preferences(dir.path()).unwrap(),
            json!({"supervpn.autoConnect":"false","supervpn.selectedSource":"new"})
        );
        let mut corrupt = fs::read(&table).unwrap();
        corrupt[0] ^= 1;
        fs::write(table, corrupt).unwrap();
        assert_eq!(read_legacy_preferences(dir.path()).unwrap_err(), ERROR);
    }

    #[test]
    fn leveldb_import_uses_live_values_only_and_never_mutates_source() {
        let dir = tempfile::tempdir().unwrap();
        let source = dir.path().join("Local Storage").join("leveldb");
        assert_eq!(read_legacy_preferences(dir.path()).unwrap(), json!({}));
        fs::create_dir_all(&source).unwrap();
        {
            let mut db = DB::open(&source, Default::default()).unwrap();
            db.put(b"VERSION", b"1").unwrap();
            db.put(b"_file://\0\x01supervpn.autoConnect", b"\x01true")
                .unwrap();
            db.put(b"_file://\0\x01supervpn.autoConnect", b"\x01false")
                .unwrap();
            db.put(b"_file://\0\x01supervpn.hideUnavailable", b"\x01true")
                .unwrap();
            db.put(b"_file://\0\x01supervpn.quotaGB.dead", b"\x0110")
                .unwrap();
            db.delete(b"_file://\0\x01supervpn.quotaGB.dead").unwrap();
            db.put(b"_file://\0\x01supervpn.quotaGB.a-b", b"\x01100.5")
                .unwrap();
            db.put(b"_file://\0\x01supervpn.other", b"\x01ignored")
                .unwrap();
            db.put(
                b"_https://example.test\0\x01supervpn.autoConnect",
                b"\x01true",
            )
            .unwrap();
            let mut value = vec![0];
            value.extend("模拟".encode_utf16().flat_map(u16::to_le_bytes));
            db.put(b"_file://\0\x01supervpn.selectedSource", &value)
                .unwrap();
            db.flush().unwrap();
        }
        let snapshot = || {
            fs::read_dir(&source)
                .unwrap()
                .map(|e| {
                    let e = e.unwrap();
                    (e.file_name(), fs::read(e.path()).unwrap())
                })
                .collect::<std::collections::BTreeMap<_, _>>()
        };
        let original = snapshot();
        let expected = json!({"supervpn.autoConnect":"false","supervpn.hideUnavailable":"true",
            "supervpn.quotaGB.a-b":"100.5","supervpn.selectedSource":"模拟"});
        assert_eq!(read_legacy_preferences(dir.path()).unwrap(), expected);
        assert_eq!(snapshot(), original);
        let locked = File::open(source.join("LOCK")).unwrap();
        assert_eq!(read_legacy_preferences(dir.path()).unwrap_err(), ERROR);
        drop(locked);
        let journal = fs::read_dir(&source)
            .unwrap()
            .flatten()
            .find(|e| e.path().extension().is_some_and(|v| v == "log"))
            .unwrap()
            .path();
        let mut data = fs::read(&journal).unwrap();
        data.pop();
        fs::write(&journal, data).unwrap();
        assert_eq!(read_legacy_preferences(dir.path()).unwrap_err(), ERROR);
    }
}
