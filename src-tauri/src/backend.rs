use crate::{
    core::{port_available, Core, CoreEvent, CONTROLLER_PORT},
    domain,
    model::*,
    probes,
    store::Store,
    subscriptions,
    update::Updates,
    windows,
};
use serde_json::{json, Value};
use std::{
    path::{Path, PathBuf},
    sync::{
        atomic::{
            AtomicBool,
            Ordering::{Acquire, Release},
        },
        Arc, Mutex, MutexGuard,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};
use tauri::{AppHandle, Emitter, Manager};

type Result<T> = std::result::Result<T, String>;
pub struct Backend {
    pub store: Store,
    model: Arc<Mutex<Model>>,
    core: Core,
    exe: PathBuf,
    updates: Updates,
    network: Arc<probes::NetworkQueue>,
    action: Mutex<()>,
    pub quitting: AtomicBool,
    disconnect: AtomicBool,
    testing: AtomicBool,
    cancel: Arc<AtomicBool>,
    test_thread: Mutex<Option<JoinHandle<()>>>,
}

fn clean_error(err: String) -> String {
    if err == windows::PROXY_CHANGED {
        "系统代理已被其他程序修改，未覆盖".to_string()
    } else {
        err
    }
}
fn running(model: &Arc<Mutex<Model>>) -> MutexGuard<'_, Model> {
    model.lock().unwrap_or_else(|e| e.into_inner())
}
impl Backend {
    pub fn new(store: Store, legacy: Option<&Path>, exe: PathBuf) -> Result<Arc<Self>> {
        if !cfg!(feature = "qa") {
            std::fs::create_dir_all(&store.dir).map_err(|_| "无法创建配置目录")?;
            crate::core::recover_startup(&store.dir).map_err(clean_error)?;
        }
        let mut initial = store.load(legacy)?;
        let network = Arc::new(probes::NetworkQueue::default());
        let active_network = network.clone();
        let data = Arc::new(Mutex::new(Model::new(
            initial["state"].take(),
            flag(&initial["admin"]),
            store.installed,
            exe.is_file(),
        )));
        let target = data.clone();
        let core = Core::new(store.dir.clone(), exe.clone(), move |evt| {
            if matches!(evt, CoreEvent::Stopped { .. }) {
                active_network.cancel();
            }
            let mut m = running(&target);
            match evt {
                CoreEvent::Stage(stage) => m.activity["stage"] = json!(stage),
                CoreEvent::Log(message, level) => m.log(&message, level),
                CoreEvent::Stopped { unexpected } => m.stopped(unexpected),
            }
            m.dirty = true;
        });
        if !cfg!(feature = "qa") && store.dir.join("proxy-recovery.json").exists() {
            core.startup().map_err(clean_error)?;
        }
        let target = data.clone();
        let updates = Updates::new(store.dir.clone(), store.installed, move |info| {
            let mut m = running(&target);
            m.update = info;
            m.dirty = true;
        });
        running(&data).update = updates.view();
        let backend = Arc::new(Self {
            store,
            model: data,
            core,
            exe,
            updates,
            network,
            action: Mutex::new(()),
            quitting: AtomicBool::new(false),
            disconnect: AtomicBool::new(false),
            testing: AtomicBool::new(false),
            cancel: Arc::new(AtomicBool::new(false)),
            test_thread: Mutex::new(None),
        });
        backend.lock().log(
            if backend.exe.is_file() {
                "客户端就绪，等待连接"
            } else {
                "尚未安装 sing-box 内核"
            },
            "info",
        );
        Ok(backend)
    }
    pub fn lock(&self) -> MutexGuard<'_, Model> {
        running(&self.model)
    }
    fn view(&self) -> Value {
        self.lock().view(self.core.port())
    }
    pub fn start(self: &Arc<Self>, app: AppHandle) {
        self.updates.start();
        let ui = self.clone();
        thread::spawn(move || {
            let mut tooltip = false;
            let mut next_check = Instant::now();
            while !ui.quitting.load(Acquire) {
                thread::sleep(Duration::from_millis(40));
                if next_check <= Instant::now() && ui.core.port().is_some() {
                    next_check = Instant::now() + Duration::from_millis(150);
                    ui.core.poll_exit();
                }
                let (data, due) = {
                    let mut model = ui.lock();
                    let due =
                        !model.busy && model.due.is_some_and(|deadline| deadline <= Instant::now());
                    let data = if std::mem::take(&mut model.dirty) {
                        Some(model.view(ui.core.port()))
                    } else {
                        None
                    };
                    (data, due)
                };
                if let Some(data) = data {
                    let ready = data["updateInfo"]["phase"] == "ready";
                    if ready != tooltip {
                        tooltip = ready;
                        if let Some(tray) = app.tray_by_id("main") {
                            let _ = tray.set_tooltip(Some(if ready {
                                "SuperVPN · 更新已下载"
                            } else {
                                "SuperVPN"
                            }));
                        }
                    }
                    let _ = app.emit("client-update", data);
                }
                if due && !cfg!(feature = "qa") {
                    let target = ui.clone();
                    let mut m = ui.lock();
                    if m.due.is_some_and(|due| due <= Instant::now()) && !m.busy {
                        // Mark the attempt in flight. A later edit replaces this deadline.
                        m.due = Some(Instant::now() + Duration::from_millis(150));
                        let revision = m.revision;
                        drop(m);
                        thread::spawn(move || {
                            let _ = target.apply("automatic", &json!(revision));
                        });
                    }
                }
            }
        });
        if cfg!(feature = "qa") {
            return;
        }
        let stats = self.clone();
        thread::spawn(move || {
            while !stats.quitting.load(Acquire) {
                thread::sleep(Duration::from_millis(1500));
                let started = stats.lock().session["startedAt"].as_u64();
                if started.is_some() {
                    if let Some(patch) = stats.core.poll() {
                        let mut m = stats.lock();
                        if started == m.session["startedAt"].as_u64() {
                            merge(&mut m.session, patch);
                            m.dirty = true;
                        }
                    }
                }
            }
        });
        let usage = self.clone();
        thread::spawn(move || {
            thread::sleep(Duration::from_secs(5));
            while !usage.quitting.load(Acquire) {
                let list = usage.lock().state["subscriptions"].clone();
                for sub in items(&list) {
                    if usage.quitting.load(Acquire) || usage.lock().busy {
                        break;
                    }
                    let Ok(parsed) = subscriptions::fetch(text(&sub["url"]), usage.core.port())
                    else {
                        continue;
                    };
                    let Ok(_guard) = usage.action.try_lock() else {
                        continue;
                    };
                    if usage.quitting.load(Acquire) {
                        break;
                    }
                    let mut m = usage.lock();
                    if items(&m.state["subscriptions"]).contains(sub) {
                        if let Ok(next) = usage_state(&m.state, &sub["id"], &parsed) {
                            if next != m.state && usage.store.save(&next).is_ok() {
                                m.state = next;
                                m.dirty = true;
                            }
                        }
                    }
                }
                thread::sleep(Duration::from_secs(900));
            }
        });
    }
    fn cancel_test(&self) {
        self.cancel.store(true, Release);
        if let Some(job) = self
            .test_thread
            .lock()
            .unwrap_or_else(|err| err.into_inner())
            .take()
        {
            let _ = job.join();
        }
    }
    pub fn stop_for_exit(&self) -> Result<()> {
        self.quitting.store(true, Release);
        self.core.cancel();
        self.network.cancel();
        let _guard = self.action.lock().unwrap_or_else(|err| err.into_inner());
        self.cancel_test();
        let stopped = if cfg!(feature = "qa") {
            Ok(())
        } else {
            self.core.stop().map_err(clean_error)
        };
        self.updates.dispose();
        stopped
    }
    pub fn call(self: &Arc<Self>, app: &AppHandle, method: &str, p: &Value) -> Result<Value> {
        if self.quitting.load(Acquire) {
            return Err("客户端正在退出".into());
        }
        let window = app.get_webview_window("main").ok_or("窗口已关闭")?;
        match method {
            #[cfg(feature = "qa")]
            "qaReady" if std::env::var_os("SUPERVPN_QA_BENCH").is_some() => {
                println!("QA_READY {}", p.as_u64().unwrap_or_default());
                crate::quit(app);
                return Ok(Value::Null);
            }
            "get" => return Ok(self.view()),
            "minimize" => {
                window.minimize().map_err(|_| "窗口最小化失败")?;
                return Ok(Value::Null);
            }
            "close" => {
                window.close().map_err(|_| "关闭窗口失败")?;
                return Ok(Value::Null);
            }
            "alwaysOnTop" => {
                let enabled = p.as_bool().ok_or("置顶参数错误")?;
                window
                    .set_always_on_top(enabled)
                    .map_err(|_| "窗口置顶失败")?;
                let actual = window.is_always_on_top().map_err(|_| "无法确认置顶状态")?;
                self.lock().pinned = actual;
                if actual != enabled {
                    return Err("未能应用置顶设置".into());
                }
                return Ok(self.view());
            }
            "networkInfo" => {
                if cfg!(feature = "qa") {
                    return Ok(json!({"localIps":[],"publicIp":null,"error":"隔离验证"}));
                }
                let (connected, port, started, mode) = {
                    let m = self.lock();
                    if !m.activity["kind"].is_null() {
                        return Err("正在切换连接".into());
                    }
                    (
                        m.connected(),
                        self.core.port().unwrap_or(0),
                        m.session["startedAt"].as_u64().unwrap_or_default(),
                        text(&m.state["settings"]["outboundMode"]).to_owned(),
                    )
                };
                return self
                    .network
                    .request(connected, "system", port, started, &mode);
            }
            "programs" => {
                return if cfg!(feature = "qa") {
                    Ok(json!({"programs":[], "running":[], "installed":[]}))
                } else {
                    windows::scan_programs(p["refresh"] == true)
                }
            }
            "pickProcess" if !cfg!(feature = "qa") => return Ok(json!(windows::pick_process()?)),
            "openWebsite" if !cfg!(feature = "qa") => {
                let url = domain::run("open", &self.lock().state, p)?;
                open_browser(text(&url))?;
                return Ok(self.view());
            }
            "checkForUpdates" => {
                if !self.store.installed {
                    return Err("自动更新仅在安装版可用".into());
                }
                self.updates.check(true);
                return Ok(self.view());
            }
            "installUpdate" => {
                if !self.store.installed {
                    return Err("安装更新仅在安装版可用".into());
                }
                let path = self.updates.prepare(p["confirmed"] == true)?;
                let Ok(_guard) = self.action.try_lock() else {
                    self.updates.failed();
                    return Err("正在处理其他操作，请稍后重试".into());
                };
                self.core.cancel();
                self.cancel_test();
                if self.core.stop().is_err() || std::process::Command::new(path).spawn().is_err() {
                    self.updates.failed();
                    return Err("无法安全退出或启动安装程序，请重试".into());
                }
                crate::quit(app);
                return Ok(self.view());
            }
            "automatic" => return Err("不支持的操作".into()),
            _ => {}
        }
        if cfg!(feature = "qa")
            && !matches!(
                method,
                "settings"
                    | "mode"
                    | "setWebsiteRule"
                    | "deleteWebsiteRule"
                    | "setProgramRule"
                    | "addRule"
                    | "toggleRule"
                    | "deleteRule"
                    | "import"
                    | "editNode"
                    | "deleteNode"
                    | "selectNode"
                    | "clearLogs"
                    | "dismissReport"
            )
        {
            return Err("隔离验证不访问真实系统或网络".into());
        }
        self.apply(method, p)
    }
    pub fn apply(self: &Arc<Self>, method: &str, p: &Value) -> Result<Value> {
        let disconnect = method == "disconnect";
        let _guard = if disconnect {
            self.disconnect.store(true, Release);
            self.core.cancel();
            self.network.cancel();
            self.action.lock().map_err(|_| "无法获取当前连接")?
        } else {
            self.action
                .try_lock()
                .map_err(|_| "正在处理上一项操作，请稍候")?
        };
        if self.quitting.load(Acquire) {
            return Err("客户端正在退出".into());
        }
        {
            let mut m = self.lock();
            if method == "automatic"
                && (!m.automatic()
                    || m.due.is_none()
                    || p.as_u64() != Some(m.revision)
                    || self.disconnect.load(Acquire))
            {
                return Ok(m.view(self.core.port()));
            }
            if disconnect || method == "automatic" {
                m.due = None;
            }
            m.busy = true;
            m.dirty = true;
        }
        let result = self.perform(method, p).map_err(clean_error);
        let mut m = self.lock();
        m.busy = false;
        m.dirty = true;
        if disconnect {
            self.disconnect.store(false, Release);
        }
        if let Err(error) = result {
            if method == "automatic"
                && !self.disconnect.load(Acquire)
                && !self.quitting.load(Acquire)
            {
                m.activity["error"] = json!(if m.connected() {
                    "自动重连失败，仍在使用原配置"
                } else {
                    "自动重连失败，当前未连接"
                });
                m.log(&error, "error");
            }
            return Err(error);
        }
        Ok(m.view(self.core.port()))
    }
    fn connect(&self, kind: &str) -> Result<()> {
        if cfg!(feature = "qa") {
            return Err("隔离验证不接管网络".into());
        }
        let started = Instant::now();
        let (config, settings, n) = {
            let mut m = self.lock();
            let replacing = kind != "connect";
            if !replacing && m.connected() {
                return Ok(());
            }
            if replacing && !m.connected() {
                return Err("当前连接已结束".into());
            }
            if matches!(kind, "reconnect" | "automatic") && !same_line(&m.state, &m.session) {
                return Err("当前线路已变更，请手动选择".into());
            }
            if !self.exe.is_file() {
                return Err("未找到 sing-box 内核".into());
            }
            m.due = None;
            let n = node(&m.state).ok_or("请先导入并选择一个节点")?.clone();
            let config = domain::run("config", &m.state, &Value::Null)?;
            m.activity = json!({"kind":kind,"stage":"check"});
            m.dirty = true;
            (config, m.state["settings"].clone(), n)
        };
        self.network.cancel();
        let cancelled = || self.quitting.load(Acquire) || self.disconnect.load(Acquire);
        let result = if cancelled() {
            Err("已取消连接".into())
        } else {
            self.core.start(&config, &settings, kind != "connect")
        };
        let mut m = self.lock();
        m.activity = json!({});
        m.dirty = true;
        result?;
        if cancelled() || self.core.port().is_none() {
            return Err("连接已停止".into());
        }
        m.ready(&config, &n);
        m.log(
            &format!(
                "本地代理已就绪，用时 {} ms。远端可用性请用实际请求验证",
                started.elapsed().as_millis()
            ),
            "info",
        );
        Ok(())
    }
    fn perform(self: &Arc<Self>, method: &str, p: &Value) -> Result<()> {
        match method {
            "connect" | "automatic" | "reconnect" => return self.connect(method),
            "disconnect" => {
                self.lock().activity = json!({"kind":"disconnect","stage":"restore"});
                let result = self.core.stop();
                let mut m = self.lock();
                m.activity = json!({});
                result?;
                m.log("已断开连接", "info");
                return Ok(());
            }
            "dismissConnectionError" => {
                self.lock().activity["error"] = Value::Null;
                return Ok(());
            }
            "clearLogs" => {
                self.lock().logs.clear();
                return Ok(());
            }
            "dismissReport" => {
                self.lock().report = Value::Null;
                return Ok(());
            }
            "cancelTests" | "cancelSpeedTest" => {
                self.cancel_test();
                return Ok(());
            }
            "testNodes" | "speedTest" => return self.begin_test(method == "speedTest", p),
            "mode" => {
                return if p == "system" {
                    Ok(())
                } else {
                    Err("当前版本仅支持系统代理".into())
                }
            }
            "subscriptionSecurity" => {
                if self.lock().connected() {
                    return Err("请先断开当前代理，再修改证书策略".into());
                }
                self.cancel_test();
            }
            _ => {}
        }
        let (state, session) = {
            let m = self.lock();
            (m.state.clone(), m.session.clone())
        };
        let connected = flag(&session["connected"]);
        let testing = self.testing.load(Acquire);
        let mut active_edit = false;
        let mut report = None;
        let mut saved = false;
        let mut next = match method {
            "terminalProxy" => {
                let enable = p.as_bool().ok_or("终端代理参数错误")?;
                if enable
                    && connected
                    && self.core.port().map(u64::from) != state["settings"]["mixedPort"].as_u64()
                {
                    return Err("请先重连，使新的本地端口生效".into());
                }
                saved = true;
                let mut recovery = None;
                match self.store.terminal(&state, enable, &mut recovery) {
                    Ok(value) => value,
                    Err(error) => {
                        if let Some(backup) = recovery {
                            self.lock().state["terminalProxyBackup"] = backup;
                        }
                        return Err(error);
                    }
                }
            }
            "settings" => self.settings(&state, p, connected)?,
            "refreshSubscriptionUsage" => {
                let sub = items(&state["subscriptions"])
                    .iter()
                    .find(|sub| sub["id"] == *p)
                    .ok_or("订阅不存在")?;
                let result = subscriptions::fetch(text(&sub["url"]), self.core.port())?;
                usage_state(&state, p, &result)?
            }
            "import" | "editSubscription" | "refreshSubscription" => {
                let mut entries = domain::run(
                    "prepare",
                    &state,
                    &json!({"method":method,"p":p,"testing":testing}),
                )?;
                for entry in entries.as_array_mut().ok_or("导入格式错误")? {
                    if entry["kind"] != "subscription" {
                        continue;
                    }
                    if cfg!(feature = "qa") {
                        return Err("隔离验证不能下载订阅".into());
                    }
                    if self.quitting.load(Acquire) || self.disconnect.load(Acquire) {
                        return Err("已取消导入".into());
                    }
                    let parsed = subscriptions::fetch(text(&entry["url"]), self.core.port())
                        .map_err(|err| match entry["lineNumber"].as_u64() {
                            Some(n) => format!("第 {n} 行：{err}"),
                            None => err,
                        })?;
                    merge(entry, parsed);
                }
                let mut result = domain::run(
                    "import",
                    &state,
                    &json!({"entries":entries,"connected":connected}),
                )?;
                if !result["report"].is_null() {
                    report = Some(result["report"].take());
                }
                result["state"].take()
            }
            _ => {
                let mut result = domain::run(
                    "edit",
                    &state,
                    &json!({"method":method,"p":p,"testing":testing,"session":session}),
                )?;
                active_edit = flag(&result["activeEdit"]);
                result["state"].take()
            }
        };
        let switch = method == "selectNode"
            && connected
            && (p != &state["selectedNodeId"] || p != &session["nodeId"]);
        let immediate = active_edit && next["settings"]["autoReconnect"] != false;
        let mode =
            connected && next["settings"]["outboundMode"] != state["settings"]["outboundMode"];
        // Core callbacks acquire the model mutex. Never hold it across a
        // controller operation, even when reverting a partly applied PATCH.
        let undo_mode = || {
            self.core
                .apply_mode(text(&state["settings"]["outboundMode"]))
                .map_err(|_| "模式切换失败，无法确认原模式，请重新连接")
        };
        if mode {
            self.network.cancel();
            if let Err(err) = self
                .core
                .apply_mode(text(&next["settings"]["outboundMode"]))
            {
                undo_mode()?;
                return Err(err);
            }
        }
        let mut model = self.lock();
        if state["nodeChecks"] != model.state["nodeChecks"] {
            // A concurrent probe may have finished during an import. Retain
            // measurements only for nodes whose effective identity survived.
            let retained: std::collections::HashSet<_> = items(&next["nodes"])
                .iter()
                .map(|n| text(&n["id"]).to_owned())
                .collect();
            if let Some(map) = model.state["nodeChecks"].as_object() {
                for (id, check) in map {
                    if retained.contains(id) && next["nodeChecks"][id] == state["nodeChecks"][id] {
                        next["nodeChecks"][id] = check.clone();
                    }
                }
            }
            if !self.testing.load(Acquire) {
                if let Some(checks) = next["nodeChecks"].as_object_mut() {
                    checks.retain(|_, v| v["status"] != "testing");
                }
            }
        }
        if next != state && !saved {
            let login = next["settings"]["autoStart"] != state["settings"]["autoStart"];
            if login {
                windows::set_autostart(flag(&next["settings"]["autoStart"]))?;
            }
            if let Err(error) = self.store.save(&next) {
                if login {
                    windows::set_autostart(flag(&state["settings"]["autoStart"]))?;
                }
                drop(model);
                if mode {
                    undo_mode()?;
                }
                return Err(error);
            }
        }
        if let Some(value) = report {
            model.log(
                &format!(
                    "已导入 {} 条线路，跳过 {} 条",
                    value["imported"], value["skipped"]
                ),
                "info",
            );
            model.report = value;
        }
        let schedule =
            !(switch || immediate || self.quitting.load(Acquire) || self.disconnect.load(Acquire));
        model.persisted(next, schedule);
        let still_connected = model.connected();
        drop(model);
        if still_connected && switch {
            self.connect("switch")?;
        } else if still_connected && immediate {
            self.connect("automatic")
                .map_err(|_| "节点参数已保存，但自动重连失败，请检查节点参数后重新连接")?;
        }
        Ok(())
    }
    fn settings(&self, s: &Value, p: &Value, connected: bool) -> Result<Value> {
        let values = p.as_object().ok_or("设置无效")?;
        if connected && values.contains_key("outboundMode") && values.len() != 1 {
            return Err("请单独切换出站模式".into());
        }
        let mut next = s.clone();
        for (k, v) in values {
            match k.as_str() {
                "autoReconnect" | "silentStart" | "closeToTray" | "bypassLan" if v.is_boolean() => {
                }
                "autoStart" if v.is_boolean() => {
                    if !self.store.installed {
                        return Err("开机自启需在安装后的客户端中设置".into());
                    }
                }
                "outboundMode" if matches!(text(v), "rule" | "global" | "direct") => {}
                "defaultAction" if matches!(text(v), "proxy" | "direct") => {}
                "mixedPort" => {
                    let port = v
                        .as_u64()
                        .and_then(|n| u16::try_from(n).ok())
                        .filter(|n| *n >= 1024 && *n != CONTROLLER_PORT)
                        .ok_or("端口须为 1024–65535，且不能为 19090")?;
                    if !s["terminalProxyBackup"].is_null() && s["settings"][k] != *v {
                        return Err("请先恢复终端代理，再修改本地端口".into());
                    }
                    if connected && self.core.port() != Some(port) {
                        port_available(port)?;
                    }
                }
                _ => return Err("设置项或参数无效".into()),
            }
            next["settings"][k] = v.clone();
        }
        Ok(next)
    }

    fn begin_test(self: &Arc<Self>, speed: bool, p: &Value) -> Result<()> {
        if self.testing.load(Acquire) {
            return Err("已有测试正在运行，请先停止".into());
        }
        if !self.exe.is_file() {
            return Err("未找到 sing-box 内核".into());
        }
        let mut m = self.lock();
        let ids = if speed {
            if !flag(&p["confirmed"]) {
                return Err("请先确认带宽测试会消耗订阅流量".into());
            }
            if p["nodeId"] != m.state["selectedNodeId"] {
                return Err("当前节点已改变，请重新开始测试".into());
            }
            json!([p["nodeId"]])
        } else {
            p.clone()
        };
        if items(&ids).len() > 2000 {
            return Err("一次最多测试 2000 个节点".into());
        }
        let plan = domain::run("probes", &m.state, &ids)?;
        let n = items(&plan["nodes"]).len();
        if speed {
            let node = &plan["nodes"][0];
            m.speed = json!({"running":true,"nodeId":node["id"],"nodeName":node["name"],"startedAt":now(),"phase":"starting"});
        } else {
            m.tests = json!({"running":true,"total":n,"completed":0,"concurrency":probes::concurrency(n)});
        }
        self.testing.store(true, Release);
        self.cancel.store(false, Release);
        let target = self.clone();
        *self
            .test_thread
            .lock()
            .unwrap_or_else(|err| err.into_inner()) = Some(thread::spawn(move || {
            let nodes = items(&plan["nodes"]);
            if speed {
                let result = probes::run_speed_test(
                    &nodes[0],
                    &plan["config"],
                    &target.exe,
                    &target.cancel,
                    |patch| {
                        let mut m = target.lock();
                        merge(&mut m.speed, patch);
                        m.dirty = true;
                    },
                );
                let mut m = target.lock();
                if target.cancel.load(Acquire) {
                    m.speed["phase"] = json!("cancelled");
                } else if result.is_err() {
                    merge(
                        &mut m.speed,
                        json!({"phase":"error","error":"测速未能完成，请检查节点或稍后重试"}),
                    );
                }
                merge(
                    &mut m.speed,
                    json!({"running":false,"live":null,"finishedAt":now()}),
                );
                m.dirty = true;
            } else {
                let result = probes::test_latency(
                    nodes,
                    &plan["config"],
                    &target.exe,
                    &target.cancel,
                    |id, check| {
                        let mut m = target.lock();
                        if check["status"] != "testing" {
                            m.tests["completed"] =
                                json!(m.tests["completed"].as_u64().unwrap_or(0) + 1);
                        }
                        if items(&m.state["nodes"]).iter().any(|n| n["id"] == id) {
                            m.state["nodeChecks"][id] = check;
                        }
                        m.dirty = true;
                    },
                );
                let mut m = target.lock();
                // Drop unfinished samples after a cancellation.
                if let Some(map) = m.state["nodeChecks"].as_object_mut() {
                    map.retain(|_, v| v["status"] != "testing");
                }
                if result.is_err() {
                    m.log("节点测试未能完成，请检查内核与网络", "error");
                }
                m.tests["running"] = json!(false);
                m.dirty = true;
                if let Ok(_guard) = target.action.try_lock() {
                    if target.store.save(&m.state).is_err() {
                        m.log("测速结果未能保存", "warn");
                    }
                }
            }
            target.testing.store(false, Release);
        }));
        Ok(())
    }
}
fn usage_state(s: &Value, id: &Value, result: &Value) -> Result<Value> {
    let mut next = s.clone();
    let sub = next["subscriptions"]
        .as_array_mut()
        .and_then(|subs| subs.iter_mut().find(|v| v["id"] == *id))
        .ok_or("订阅不存在")?;
    let info = items(&result["parsed"]["information"]);
    if info.is_empty() && result["usage"].is_null() {
        return Ok(next);
    }
    if !result["usage"].is_null() {
        sub["usage"] = result["usage"].clone();
    }
    sub["usageUpdatedAt"] = json!(now());
    if !info.is_empty() {
        let mut list = items(&s["informationNodes"])
            .iter()
            .filter(|n| n["subscriptionId"] != *id)
            .cloned()
            .collect::<Vec<_>>();
        for mut n in info.iter().cloned() {
            n["subscriptionId"] = id.clone();
            list.push(n);
        }
        next["informationNodes"] = json!(list);
    }
    Ok(next)
}
fn open_browser(target: &str) -> Result<()> {
    use windows_sys::Win32::UI::{Shell::ShellExecuteW, WindowsAndMessaging::SW_SHOWNORMAL};
    let uri = url::Url::parse(target).map_err(|_| "网站地址无效")?;
    if uri.scheme() != "https"
        || !uri.has_host()
        || !uri.username().is_empty()
        || uri.password().is_some()
        || uri.path() != "/"
        || uri.query().is_some()
        || uri.fragment().is_some()
    {
        return Err("网站地址无效".into());
    }
    let url: Vec<_> = uri.as_str().encode_utf16().chain([0]).collect();
    // Only the HTTPS URL reconstructed from a saved website-rule id can reach the shell.
    let null = std::ptr::null();
    let status = unsafe {
        ShellExecuteW(
            std::ptr::null_mut(),
            null,
            url.as_ptr(),
            null,
            null,
            SW_SHOWNORMAL,
        )
    };
    if status as isize <= 32 {
        return Err("无法打开默认浏览器，请检查系统浏览器设置".into());
    }
    Ok(())
}

#[cfg(all(test, feature = "qa"))]
mod tests {
    use super::*;
    fn isolated() -> (tempfile::TempDir, Arc<Backend>) {
        let tmp = tempfile::tempdir().unwrap();
        let app = Backend::new(
            Store {
                dir: tmp.path().to_owned(),
                installed: false,
            },
            None,
            tmp.path().join("missing.exe"),
        )
        .unwrap();
        (tmp, app)
    }
    #[test]
    fn desktop_commands_preserve_manual_edits_and_transaction_boundaries() {
        let (_dir, app) = isolated();
        let view = app
            .apply(
                "import",
                &json!({"content":"http://demo.invalid:8000#A\nsocks5://demo.invalid:8001#B"}),
            )
            .unwrap();
        assert_eq!(view["importReport"]["imported"], 2);
        let id = &view["nodes"][0]["id"];
        let other = &view["nodes"][1]["id"];
        assert!(app
            .apply("import", &json!("http://demo.invalid:8002\ninvalid"))
            .is_err());
        assert!(app.apply("settings", &json!({"mixedPort":19090})).is_err());
        assert!(app.apply("settings", &json!({"autoStart":true})).is_err());
        assert!(app.apply("settings", &json!({"admin":true})).is_err());
        assert_eq!(app.view()["nodes"], view["nodes"]);
        assert_eq!(app.view()["settings"], view["settings"]);
        assert_eq!(
            app.apply("selectNode", other).unwrap()["selectedNodeId"],
            *other
        );
        assert_eq!(
            app.apply("editNode", &json!({"id":id,"name":"中文节点","port":1234}))
                .unwrap()["nodes"][0]["name"],
            "中文节点"
        );
        let next = app.apply("deleteNode", other).unwrap();
        assert_eq!(items(&next["nodes"]).len(), 1);
        assert_eq!(
            app.store.load(None).unwrap()["state"]["nodes"][0]["port"],
            1234
        );
        assert!(!app.view()["busy"].as_bool().unwrap());
        app.stop_for_exit().unwrap();
        assert!(app.apply("clearLogs", &Value::Null).is_err());
    }
    #[test]
    fn scheduled_work_rejects_superseded_revisions_and_cancellation() {
        let (_dir, app) = isolated();
        app.apply("import", &json!("http://example.invalid:8111"))
            .unwrap();
        {
            let mut m = app.lock();
            let n = node(&m.state).unwrap().clone();
            let config = domain::run("config", &m.state, &Value::Null).unwrap();
            m.ready(&config, &n);
        }
        let a = app.apply("settings", &json!({"bypassLan":false})).unwrap();
        assert!(flag(&a["connection"]["pending"]));
        let rev = app.lock().revision;
        let b = app.apply("settings", &json!({"mixedPort":17777})).unwrap();
        assert!(flag(&b["connection"]["pending"]));
        assert!(flag(
            &app.apply("automatic", &json!(rev)).unwrap()["connection"]["pending"]
        ));
        let off = app
            .apply("settings", &json!({"autoReconnect":false}))
            .unwrap();
        assert!(!flag(&off["connection"]["pending"]) && flag(&off["reconnectRequired"]));
        assert!(flag(
            &app.apply("settings", &json!({"autoReconnect":true}))
                .unwrap()["connection"]["pending"]
        ));
        let rev = app.lock().revision;
        app.lock().stopped(false);
        let cancelled = app.apply("automatic", &json!(rev)).unwrap();
        assert!(
            !flag(&cancelled["session"]["connected"]) && !flag(&cancelled["connection"]["pending"])
        );
    }
    #[test]
    fn incomplete_usage_refresh_preserves_previous_quota_and_information() {
        let s = json!({"subscriptions":[{"id":"a","usage":{"total":20}}],"informationNodes":[{"subscriptionId":"a","name":"remaining"}]});
        assert_eq!(usage_state(&s, &json!("a"), &json!({})).unwrap(), s);
        let next = usage_state(&s, &json!("a"), &json!({"usage":{"total":40}})).unwrap();
        assert_eq!(next["informationNodes"], s["informationNodes"]);
        assert_eq!(next["subscriptions"][0]["usage"]["total"], 40);
        assert!(usage_state(&s, &json!("b"), &json!({})).is_err());
    }
}
