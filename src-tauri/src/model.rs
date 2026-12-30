use crate::domain;
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}
pub fn flag(v: &Value) -> bool {
    v.as_bool().unwrap_or(false)
}
pub fn text(v: &Value) -> &str {
    v.as_str().unwrap_or_default()
}
pub fn items(v: &Value) -> &[Value] {
    v.as_array().map(Vec::as_slice).unwrap_or_default()
}
pub fn merge(v: &mut Value, extra: Value) {
    if let (Some(a), Value::Object(b)) = (v.as_object_mut(), extra) {
        a.extend(b);
    }
}
pub fn node(s: &Value) -> Option<&Value> {
    items(&s["nodes"])
        .iter()
        .find(|n| n["id"] == s["selectedNodeId"])
}
pub fn same_line(s: &Value, session: &Value) -> bool {
    if !flag(&session["connected"]) {
        return false;
    }
    let Some(active) = node(s) else { return false };
    active["id"] == session["nodeId"]
        || (!session["subscriptionId"].is_null()
            && active["subscriptionId"] == session["subscriptionId"]
            && ["host", "port", "protocol", "name"]
                .iter()
                .all(|k| active[*k] == session["node"][*k]))
}
pub fn snapshot(n: &Value) -> Value {
    json!({"id":n["id"],"host":n["host"],"name":n["name"],"protocol":n["protocol"],"port":n["port"],"subscriptionId":n["subscriptionId"]})
}
pub fn digest(config: &Value) -> [u8; 32] {
    let mut network = config.clone();
    network.as_object_mut().unwrap().remove("log");
    if let Some(api) = network["experimental"]["clash_api"].as_object_mut() {
        api.remove("secret");
        api.remove("default_mode");
    }
    Sha256::digest(network.to_string().as_bytes()).into()
}
fn idle() -> Value {
    json!({"connected":false,"startedAt":null,"upSpeed":0,"downSpeed":0,"connections":0})
}
pub struct Model {
    pub state: Value,
    pub session: Value,
    pub info: Value,
    pub activity: Value,
    pub due: Option<Instant>,
    running: Option<[u8; 32]>,
    saved: Option<[u8; 32]>,
    pub logs: std::collections::VecDeque<Value>,
    pub dirty: bool,
    pub revision: u64,
    pub speed: Value,
    pub tests: Value,
    pub busy: bool,
    pub report: Value,
    pub pinned: bool,
    pub update: Value,
}
impl Model {
    pub fn new(state: Value, admin: bool, installed: bool, core: bool) -> Self {
        let info = json!({"desktop":true,"native":true,"autoReconnect":true,"programDiscovery":true,"speedTesting":true,"websiteRouting":true,
            "websiteOpening":true,"connectedEditing":true,"connectedNodeEditing":true,"connectedNodeDeletion":true,
            "admin":admin,"coreReady":core,"version":env!("CARGO_PKG_VERSION"),"packaged":installed,"development":!installed});
        Self {
            state,
            info,
            activity: json!({}),
            session: idle(),
            due: None,
            running: None,
            saved: None,
            logs: Default::default(),
            dirty: false,
            revision: 0,
            speed: json!({"running":false}),
            tests: json!({"running":false,"total":0,"completed":0,"concurrency":0}),
            busy: false,
            report: Value::Null,
            pinned: false,
            update: Value::Null,
        }
    }
    pub fn connected(&self) -> bool {
        flag(&self.session["connected"])
    }
    pub fn needs_restart(&self) -> bool {
        self.running.is_some() && self.running != self.saved
    }
    pub fn automatic(&self) -> bool {
        self.needs_restart()
            && self.saved.is_some()
            && self.state["settings"]["autoReconnect"] != false
            && same_line(&self.state, &self.session)
    }
    pub fn ready(&mut self, config: &Value, n: &Value) {
        self.running = Some(digest(config));
        self.saved = self.running;
        self.due = None;
        self.session = json!({"connected":true,"startedAt":now(),"upSpeed":0,"downSpeed":0,"connections":0,"node":snapshot(n),"nodeId":n["id"],"subscriptionId":n["subscriptionId"]});
    }
    pub fn stopped(&mut self, unexpected: bool) {
        self.running = None;
        self.saved = None;
        self.due = None;
        self.session = idle();
        self.dirty = true;
        if unexpected {
            self.activity = json!({"error":"代理内核意外退出，当前未连接"});
        }
    }
    pub fn persisted(&mut self, next: Value, schedule: bool) {
        let enabled_now = self.state["settings"]["autoReconnect"] == false
            && next["settings"]["autoReconnect"] == true;
        self.state = next;
        self.dirty = true;
        self.revision += 1;
        if !self.connected() {
            self.due = None;
            return;
        }
        let before = self.saved;
        self.saved = domain::run("config", &self.state, &Value::Null)
            .ok()
            .map(|config| digest(&config));
        if before != self.saved {
            self.activity["error"] = Value::Null;
        }
        if !schedule || !self.automatic() {
            self.due = None;
        } else if before != self.saved || enabled_now {
            self.due = Some(Instant::now() + Duration::from_millis(650));
        }
    }
    pub fn log(&mut self, message: &str, level: &str) {
        if self.logs.len() >= 200 {
            self.logs.pop_front();
        }
        self.logs
            .push_back(json!({"message":message,"level":level,"time":now()}));
        self.dirty = true;
    }
    pub fn view(&self, port: Option<u16>) -> Value {
        let s = &self.state;
        let subscriptions = items(&s["subscriptions"]);
        let honor = s["settings"]["honorImportedInsecure"] != false;
        let by_id: std::collections::HashMap<_, _> =
            subscriptions.iter().map(|v| (text(&v["id"]), v)).collect();
        let mut legacy = std::collections::HashMap::<&str, Vec<&Value>>::new();
        let public_nodes: Vec<_> = items(&s["nodes"])
            .iter()
            .map(|n| {
                if n["subscriptionId"].is_null()
                    && n["protocol"] == "HTTPS"
                    && n["name"] == format!("{}:{}", text(&n["host"]), n["port"])
                {
                    legacy.entry(text(&n["host"])).or_default().push(&n["id"]);
                }
                let mut public = snapshot(n);
                let source = by_id
                    .get(text(&n["subscriptionId"]))
                    .copied()
                    .unwrap_or(&Value::Null);
                public["insecureRequested"] = n["insecureRequested"].clone();
                public["tlsInsecureAllowed"] = json!(
                    flag(&n["insecureRequested"])
                        && source["certificatePolicy"] != "strict"
                        && (honor || flag(&source["allowInsecure"]))
                );
                public
            })
            .collect();
        let subs: Vec<_> = subscriptions
            .iter()
            .map(|sub| {
                let mut public = sub.clone();
                if let Some(fields) = public.as_object_mut() {
                    fields.remove("url");
                } else {
                    return Value::Null;
                }
                public["allowInsecure"] = json!(
                    sub["certificatePolicy"] != "strict" && (honor || flag(&sub["allowInsecure"]))
                );
                let host = url::Url::parse(text(&sub["url"]))
                    .ok()
                    .and_then(|u| u.host_str().map(str::to_owned));
                let ids = host
                    .as_deref()
                    .and_then(|h| legacy.get(h))
                    .map(Vec::as_slice)
                    .unwrap_or_default();
                public["legacyNodeIds"] = json!(ids);
                public
            })
            .collect();
        let mut activity = self.activity.clone();
        let pending =
            self.connected() && port.map(u64::from) != s["settings"]["mixedPort"].as_u64();
        merge(
            &mut activity,
            json!({"portPending":pending,"pending":self.due.is_some(),"canReconnect":same_line(s,&self.session)}),
        );
        let backup = &s["terminalProxyBackup"];
        let mut view = json!({"nodes":public_nodes,"subscriptions":subs,"environment":self.info,
            "terminalProxy":{"enabled":!backup.is_null(),"address":backup["owned"].as_str().map(String::from).unwrap_or_else(||format!("http://127.0.0.1:{}",s["settings"]["mixedPort"]))},
            "windowState":{"alwaysOnTop":self.pinned},"session":self.session,"connection":activity,"reconnectRequired":self.needs_restart(),
            "testProgress":self.tests,"speedTest":self.speed,"importReport":self.report,"updateInfo":self.update,"logs":self.logs,"busy":self.busy});
        for key in [
            "settings",
            "rules",
            "mode",
            "nodeChecks",
            "websiteRules",
            "selectedNodeId",
            "informationNodes",
            "unsupportedNodes",
        ] {
            view[key] = s[key].clone();
        }
        view
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn setup() -> Model {
        let mut s = domain::run("initial", &json!({}), &Value::Null).unwrap();
        s["subscriptions"] =
            json!([{"id":"sub","url":"https://test.invalid/private-path","name":"Demo"}]);
        s["nodes"] = json!([{"id":"node","host":"test.invalid","port":443,"protocol":"HTTPS","name":"Test","subscriptionId":"sub","outbound":{"tag":"proxy","type":"http","server":"test.invalid","server_port":443,"password":"sensitive"}}]);
        s["selectedNodeId"] = json!("node");
        s["terminalProxyBackup"] =
            json!({"owned":"http://127.0.0.1:17890","values":{"HTTP_PROXY":{"value":"sensitive"}}});
        let config = domain::run("config", &s, &Value::Null).unwrap();
        let mut m = Model::new(s.clone(), false, false, true);
        m.ready(&config, node(&s).unwrap());
        m
    }
    #[test]
    fn view_never_transports_private_settings() {
        let m = setup();
        let text = m.view(Some(17890)).to_string();
        for secret in [
            "sensitive",
            "outbound\"",
            "private-path",
            "terminalProxyBackup",
        ] {
            assert!(!text.contains(secret));
        }
    }
    #[test]
    fn reconnect_is_effective_cancellable_and_line_bound() {
        let mut m = setup();
        let initial = m.state.clone();
        let mut next = initial.clone();
        next["settings"]["outboundMode"] = json!("direct");
        m.persisted(next.clone(), true);
        assert!(!m.needs_restart());
        next["settings"]["bypassLan"] = json!(false);
        m.persisted(next.clone(), true);
        assert!(m.due.is_some());
        m.persisted(initial, true);
        assert!(!m.needs_restart() && m.due.is_none());
        next["settings"]["autoReconnect"] = json!(false);
        m.persisted(next.clone(), true);
        assert!(m.needs_restart() && m.due.is_none());
        next["settings"]["autoReconnect"] = json!(true);
        m.persisted(next.clone(), true);
        assert!(m.due.is_some());
        next["selectedNodeId"] = Value::Null;
        m.persisted(next, true);
        assert!(m.due.is_none() && m.connected());
        m.stopped(false);
        assert!(!m.needs_restart());
    }
}
