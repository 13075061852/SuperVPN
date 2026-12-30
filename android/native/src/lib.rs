//! Snapshot v2 keeps the Android JSON schema. Only the in-process JNI transfer
//! uses a length-delimited frame; no native handles, disk I/O or key material.
use jni::{
    objects::{JByteArray, JObject},
    sys::jbyteArray,
    JNIEnv,
};
use serde::{Deserialize, Serialize};
use serde_json::value::RawValue;
use std::{collections::BTreeMap, ptr, str};

const MAX_BYTES: usize = 16 * 1024 * 1024;
const MAX_ROWS: usize = 20_000;

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Row<'a> {
    id: String,
    name: String,
    protocol: String,
    host: String,
    port: i32,
    // Preserve arbitrary nested fields, numeric types and key order as written
    // by JSONObject. Never translate a provider's protocol options here.
    #[serde(borrow)]
    outbound: &'a RawValue,
    #[serde(skip_serializing_if = "Option::is_none")]
    subscription_id: Option<String>,
    insecure_requested: bool,
    favorite: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    original_name: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    raw_link: Option<String>,
}

fn put(out: &mut Vec<u8>, value: Option<&str>) {
    if let Some(s) = value {
        out.extend_from_slice(&(s.len() as i32).to_be_bytes());
        out.extend_from_slice(s.as_bytes());
    } else {
        out.extend_from_slice(&(-1_i32).to_be_bytes());
    }
}

fn decode(json: &[u8]) -> Option<Vec<u8>> {
    let mut metadata: BTreeMap<String, &RawValue> = serde_json::from_slice(json).ok()?;
    if metadata.get("version")?.get() != "2" {
        return None;
    }
    let nodes: Vec<Row> = serde_json::from_str(metadata.remove("nodes")?.get()).ok()?;
    if nodes.len() > MAX_ROWS {
        return None;
    }
    let mut frame = Vec::with_capacity(json.len());
    put(&mut frame, Some(&serde_json::to_string(&metadata).ok()?));
    frame.extend_from_slice(&(nodes.len() as i32).to_be_bytes());
    for node in nodes {
        if !node.outbound.get().starts_with('{') {
            return None;
        }
        for text in [&node.id, &node.name, &node.protocol, &node.host] {
            put(&mut frame, Some(text));
        }
        frame.extend_from_slice(&node.port.to_be_bytes());
        put(&mut frame, Some(node.outbound.get()));
        put(&mut frame, node.subscription_id.as_deref());
        frame.push(node.insecure_requested as u8);
        frame.push(node.favorite as u8);
        put(&mut frame, node.original_name.as_deref());
        put(&mut frame, node.raw_link.as_deref());
    }
    Some(frame)
}

struct Reader<'a>(&'a [u8]);
impl<'a> Reader<'a> {
    fn int(&mut self) -> Option<i32> {
        Some(i32::from_be_bytes(self.0.split_off(..4)?.try_into().ok()?))
    }

    fn text(&mut self) -> Option<Option<&'a str>> {
        let n = self.int()?;
        if n == -1 {
            return Some(None);
        }
        let bytes = self.0.split_off(..usize::try_from(n).ok()?)?;
        Some(Some(str::from_utf8(bytes).ok()?))
    }

    fn flag(&mut self) -> Option<bool> {
        match self.0.split_off_first()? {
            0 => Some(false),
            1 => Some(true),
            _ => None,
        }
    }
}

// Emit only the nodes array. Android remains responsible for all other fields.
fn encode(frame: &[u8]) -> Option<Vec<u8>> {
    let mut input = Reader(frame);
    let count = usize::try_from(input.int()?).ok()?;
    if count > MAX_ROWS {
        return None;
    }
    let mut json = Vec::with_capacity(frame.len());
    json.push(b'[');
    for index in 0..count {
        let row = Row {
            id: input.text()??.into(),
            name: input.text()??.into(),
            protocol: input.text()??.into(),
            host: input.text()??.into(),
            port: input.int()?,
            outbound: serde_json::from_str(input.text()??).ok()?,
            subscription_id: input.text()?.map(str::to_owned),
            insecure_requested: input.flag()?,
            favorite: input.flag()?,
            original_name: input.text()?.map(str::to_owned),
            raw_link: input.text()?.map(str::to_owned),
        };
        if !row.outbound.get().starts_with('{') {
            return None;
        }
        if index > 0 {
            json.push(b',')
        }
        serde_json::to_writer(&mut json, &row).ok()?;
        if json.len() > MAX_BYTES {
            return None;
        }
    }
    json.push(b']');
    input.0.is_empty().then_some(json)
}

fn transfer(env: JNIEnv, bytes: JByteArray, operation: fn(&[u8]) -> Option<Vec<u8>>) -> jbyteArray {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        let size = env.get_array_length(&bytes).ok()?;
        if !(1..=MAX_BYTES as i32).contains(&size) {
            return None;
        }
        let input = env.convert_byte_array(bytes).ok()?;
        let result = operation(&input)?;
        if result.len() > MAX_BYTES {
            return None;
        }
        Some(env.byte_array_from_slice(&result).ok()?.into_raw())
    }))
    .ok()
    .flatten()
    .unwrap_or(ptr::null_mut())
}

#[no_mangle]
pub extern "system" fn Java_app_supervpn_android_data_NativeState_encodeRows(
    env: JNIEnv,
    _obj: JObject,
    input: JByteArray,
) -> jbyteArray {
    transfer(env, input, encode)
}

#[no_mangle]
pub extern "system" fn Java_app_supervpn_android_data_NativeState_decodeState(
    env: JNIEnv,
    _obj: JObject,
    input: JByteArray,
) -> jbyteArray {
    transfer(env, input, decode)
}

#[cfg(test)]
mod tests {
    use super::*;
    const SAMPLE: &str = r#"{"version":2,"nodes":[{"id":"a","name":"東京\u0000測試","host":"test.invalid","protocol":"socks","port":123,"outbound":{"type":"socks","extra":[true,"a\/b",1234567890123456789]},"favorite":true,"insecureRequested":false,"originalName":"old","rawLink":"opaque"}],"settings":{"a":true}}"#;

    #[test]
    fn preserves_opaque_options_and_round_trips() {
        let frame = decode(SAMPLE.as_bytes()).unwrap();
        let mut reader = Reader(&frame);
        assert_eq!(
            reader.text(),
            Some(Some(r#"{"settings":{"a":true},"version":2}"#))
        );
        let json = String::from_utf8(encode(reader.0).unwrap()).unwrap();
        assert!(json.contains(r#""extra":[true,"a\/b",1234567890123456789]"#));
        let restored = format!(r#"{{"version":2,"nodes":{json},"settings":{{"a":true}}}}"#);
        assert_eq!(decode(restored.as_bytes()).unwrap(), frame);
    }
    #[test]
    fn rejects_invalid_lengths_malformed_or_trailing_data() {
        let frame = decode(SAMPLE.as_bytes()).unwrap();
        let mut reader = Reader(&frame);
        reader.text().unwrap();
        for i in 0..reader.0.len() {
            assert!(encode(&reader.0[..i]).is_none());
        }
        let mut extra = reader.0.to_vec();
        extra.push(0);
        assert!(encode(&extra).is_none());
        assert!(encode(&[0, 0, 0, 1, 0xff, 0xff, 0xff, 0xfe]).is_none());
        assert!(encode(&[0xff; 4]).is_none());
        assert!(decode(br#"{"version":1,"nodes":[]}"#).is_none());
        assert!(decode(
            SAMPLE
                .replace(
                    r#""outbound":{"type":"socks","extra":[true,"a\/b",1234567890123456789]}"#,
                    r#""outbound":false"#
                )
                .as_bytes()
        )
        .is_none());
    }
}
