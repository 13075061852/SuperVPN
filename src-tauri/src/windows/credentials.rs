//! User-scoped DPAPI for the new store. Electron files are import-only.

use aes_gcm::{aead::Aead, Aes256Gcm, KeyInit, Nonce};
use base64::{engine::general_purpose::STANDARD, Engine};
use serde_json::Value;
use std::{
    fs::File,
    io::{self, Read},
    path::Path,
    ptr, slice,
};
use windows_sys::Win32::{
    Foundation::LocalFree,
    Security::Cryptography::{
        CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
    },
};
use zeroize::{Zeroize, Zeroizing};

const PROTECTION_ERROR: &str = "无法使用当前 Windows 帐户保护本地配置";
const RECOVERY_ERROR: &str = "无法使用当前 Windows 帐户解密本地配置";
const IMPORT_ERROR: &str = "旧版本地配置读取或解密失败，原文件已保留";

pub fn protect(data: &[u8]) -> Result<Vec<u8>, String> {
    dpapi(data, true)
}

pub fn unprotect(data: &[u8]) -> Result<Vec<u8>, String> {
    dpapi(data, false)
}

fn dpapi(data: &[u8], encrypt: bool) -> Result<Vec<u8>, String> {
    let message = if encrypt {
        PROTECTION_ERROR
    } else {
        RECOVERY_ERROR
    };
    let input = CRYPT_INTEGER_BLOB {
        cbData: data.len().try_into().map_err(|_| message)?,
        pbData: data.as_ptr().cast_mut(),
    };
    let mut output = CRYPT_INTEGER_BLOB::default();
    // SAFETY: DPAPI borrows the input bytes without modifying them. It owns no
    // references after the call, and returns a LocalAlloc buffer on success.
    let ok = unsafe {
        if encrypt {
            CryptProtectData(
                &input,
                ptr::null(),
                ptr::null(),
                ptr::null(),
                ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        } else {
            CryptUnprotectData(
                &input,
                ptr::null_mut(),
                ptr::null(),
                ptr::null(),
                ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut output,
            )
        }
    };
    if ok == 0 || output.pbData.is_null() {
        return Err(message.into());
    }
    // SAFETY: output is now exclusively owned, has cbData bytes, and is released
    // exactly once here. Scrub the native buffer before handing it back to Windows.
    unsafe {
        let bytes = slice::from_raw_parts_mut(output.pbData, output.cbData as usize);
        let result = bytes.to_vec();
        bytes.zeroize();
        LocalFree(output.pbData.cast());
        Ok(result)
    }
}

fn read_limited(path: &Path, limit: u64) -> Result<Option<Vec<u8>>, String> {
    let file = match File::open(path) {
        Ok(file) => file,
        Err(e) if e.kind() == io::ErrorKind::NotFound => return Ok(None),
        Err(_) => return Err(IMPORT_ERROR.into()),
    };
    let mut data = Vec::new();
    file.take(limit + 1)
        .read_to_end(&mut data)
        .map_err(|_| IMPORT_ERROR)?;
    if data.is_empty() || data.len() as u64 > limit {
        return Err(IMPORT_ERROR.into());
    }
    Ok(Some(data))
}

/// Import an Electron safeStorage file from the profile directory supplied by
/// the application. The caller commits new DPAPI state separately, after validation.
pub fn read_legacy_state(dir: &Path) -> Result<Option<Value>, String> {
    let Some(state) = read_limited(&dir.join("state.bin"), 64 * 1024 * 1024)? else {
        return Ok(None);
    };
    let plaintext = if let Some(blob) = state.strip_prefix(b"v10") {
        // Chromium's Windows v10 format: 12-byte IV, ciphertext, 16-byte GCM tag.
        if blob.len() < 12 + 16 {
            return Err(IMPORT_ERROR.into());
        }
        let local = read_limited(&dir.join("Local State"), 8 * 1024 * 1024)?.ok_or(IMPORT_ERROR)?;
        let local: Value = serde_json::from_slice(&local).map_err(|_| IMPORT_ERROR)?;
        let encoded = local["os_crypt"]["encrypted_key"]
            .as_str()
            .ok_or(IMPORT_ERROR)?;
        let wrapped = STANDARD.decode(encoded).map_err(|_| IMPORT_ERROR)?;
        let wrapped = wrapped.strip_prefix(b"DPAPI").ok_or(IMPORT_ERROR)?;
        let key = Zeroizing::new(unprotect(wrapped).map_err(|_| IMPORT_ERROR)?);
        let cipher = Aes256Gcm::new_from_slice(&key).map_err(|_| IMPORT_ERROR)?;
        let (iv, ciphertext) = blob.split_at(12);
        Zeroizing::new(
            cipher
                .decrypt(Nonce::from_slice(iv), ciphertext)
                .map_err(|_| IMPORT_ERROR)?,
        )
    } else {
        // Pre-v10 Windows Chromium protected the complete blob directly.
        Zeroizing::new(unprotect(&state).map_err(|_| IMPORT_ERROR)?)
    };
    let decoded: Value = serde_json::from_slice(&plaintext).map_err(|_| IMPORT_ERROR)?;
    if !decoded["nodes"].is_array() || !decoded["settings"].is_object() {
        return Err(IMPORT_ERROR.into());
    }
    Ok(Some(decoded))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    use std::fs;

    #[test]
    fn dpapi_roundtrip_and_tamper_rejection() {
        let sample = b"synthetic user state";
        let mut protected = protect(sample).unwrap();
        assert_ne!(protected, sample);
        assert_eq!(unprotect(&protected).unwrap(), sample);
        protected[0] ^= 1;
        assert_eq!(unprotect(&protected).unwrap_err(), RECOVERY_ERROR);
    }

    #[test]
    fn synthetic_chromium_v10_is_read_only_and_authenticated() {
        let temp = tempfile::tempdir().unwrap();
        let dir = temp.path();
        assert!(read_legacy_state(dir).unwrap().is_none());
        let state = json!({"nodes":[], "settings":{"label":"测试"}, "subscriptions":[]});
        let key = [0x42; 32];
        let iv = [0x31; 12];
        let payload = Aes256Gcm::new_from_slice(&key)
            .unwrap()
            .encrypt(Nonce::from_slice(&iv), state.to_string().as_bytes())
            .unwrap();
        let mut encrypted = [b"v10".as_slice(), &iv, &payload].concat();
        fs::write(dir.join("state.bin"), &encrypted).unwrap();
        assert_eq!(read_legacy_state(dir).unwrap_err(), IMPORT_ERROR);
        let wrapped = [b"DPAPI".as_slice(), &protect(&key).unwrap()].concat();
        let local = json!({"os_crypt":{"encrypted_key": STANDARD.encode(wrapped)}}).to_string();
        fs::write(dir.join("Local State"), &local).unwrap();
        assert_eq!(read_legacy_state(dir).unwrap(), Some(state));
        assert_eq!(fs::read(dir.join("state.bin")).unwrap(), encrypted);
        assert_eq!(fs::read_to_string(dir.join("Local State")).unwrap(), local);
        assert_eq!(fs::read_dir(dir).unwrap().count(), 2);
        encrypted[16] ^= 1;
        fs::write(dir.join("state.bin"), &encrypted).unwrap();
        assert_eq!(read_legacy_state(dir).unwrap_err(), IMPORT_ERROR);
        fs::write(dir.join("state.bin"), b"v10truncated").unwrap();
        assert_eq!(read_legacy_state(dir).unwrap_err(), IMPORT_ERROR);
    }

    #[test]
    fn legacy_direct_dpapi_refuses_malformed_documents() {
        let temp = tempfile::tempdir().unwrap();
        let file = temp.path().join("state.bin");
        for data in [b"unknown".as_slice(), b"{}", b"[]", b"null"] {
            fs::write(&file, protect(data).unwrap()).unwrap();
            assert_eq!(read_legacy_state(temp.path()).unwrap_err(), IMPORT_ERROR);
        }
        let state = json!({"nodes":[], "settings":{}});
        fs::write(file, protect(state.to_string().as_bytes()).unwrap()).unwrap();
        assert_eq!(read_legacy_state(temp.path()).unwrap(), Some(state));
    }
}
