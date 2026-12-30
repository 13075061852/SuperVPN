#![cfg_attr(not(feature = "qa"), windows_subsystem = "windows")]

mod backend;
mod core;
mod domain;
mod model;
mod probes;
mod store;
mod subscriptions;
mod update;
mod windows;

use backend::Backend;
use serde_json::Value;
use std::{
    path::PathBuf,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
};
use tauri::{
    menu::{Menu, MenuItem, PredefinedMenuItem},
    tray::{TrayIconBuilder, TrayIconEvent},
    AppHandle, Manager, RunEvent, WebviewUrl, WebviewWindowBuilder, WindowEvent,
};

static CLOSING: AtomicBool = AtomicBool::new(false);
static EXIT_READY: AtomicBool = AtomicBool::new(false);
const INSTALLED: bool = cfg!(all(feature = "installed", not(feature = "qa")));

fn alert(message: &str) {
    if cfg!(feature = "qa") {
        eprintln!("{message}");
        return;
    }
    let wide = |s: &str| s.encode_utf16().chain(Some(0)).collect::<Vec<_>>();
    unsafe {
        windows_sys::Win32::UI::WindowsAndMessaging::MessageBoxW(
            std::ptr::null_mut(),
            wide(message).as_ptr(),
            wide("SuperVPN").as_ptr(),
            0x10,
        );
    }
}
fn quit(app: &AppHandle) {
    if CLOSING.swap(true, Ordering::SeqCst) {
        return;
    }
    let app = app.clone();
    std::thread::spawn(move || {
        let mut code = 0;
        if let Some(backend) = app.try_state::<Arc<Backend>>() {
            if let Err(e) = backend.stop_for_exit() {
                alert(&format!(
                    "退出时无法完成清理，请检查 Windows 代理设置。恢复记录已保留。\n{e}"
                ));
                code = 1;
            }
        }
        EXIT_READY.store(true, Ordering::SeqCst);
        app.exit(code);
    });
}
fn show(app: &AppHandle) {
    if let Some(window) = app.get_webview_window("main") {
        let _ = window.unminimize();
        let _ = window.show();
        let _ = window.set_focus();
    }
}
fn local(url: &url::Url) -> bool {
    matches!(
        (url.scheme(), url.host_str(), url.port()),
        ("http" | "https", Some("tauri.localhost"), None) | ("tauri", Some("localhost"), None)
    ) || (cfg!(all(
        debug_assertions,
        not(feature = "custom-protocol"),
        not(feature = "installed")
    )) && url.as_str().starts_with("http://127.0.0.1:5188/"))
}
#[tauri::command]
async fn client(
    window: tauri::WebviewWindow,
    app: AppHandle,
    state: tauri::State<'_, Arc<Backend>>,
    method: String,
    payload: Option<Value>,
) -> Result<Value, String> {
    if window.label() != "main" || !window.url().is_ok_and(|u| local(&u)) {
        return Err("无效的窗口来源".into());
    }
    let backend = state.inner().clone();
    tauri::async_runtime::spawn_blocking(move || {
        backend.call(&app, &method, &payload.unwrap_or(Value::Null))
    })
    .await
    .map_err(|_| "后台任务执行失败".to_string())?
}
fn tray(app: &AppHandle) -> tauri::Result<()> {
    let open = MenuItem::with_id(app, "open", "打开 SuperVPN", true, None::<&str>)?;
    let disconnect = MenuItem::with_id(app, "disconnect", "断开连接", true, None::<&str>)?;
    let exit = MenuItem::with_id(app, "exit", "退出", true, None::<&str>)?;
    let separator = PredefinedMenuItem::separator(app)?;
    let menu = Menu::with_items(app, &[&open, &disconnect, &separator, &exit])?;
    TrayIconBuilder::with_id("main")
        .icon(tauri::image::Image::from_bytes(include_bytes!(
            "../../electron/tray.png"
        ))?)
        .tooltip("SuperVPN")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_tray_icon_event(|tray, event| {
            if matches!(event, TrayIconEvent::DoubleClick { .. }) {
                show(tray.app_handle())
            }
        })
        .on_menu_event(|app, event| match event.id.as_ref() {
            "open" => show(app),
            "exit" => quit(app),
            "disconnect" if !cfg!(feature = "qa") => {
                let backend = app.state::<Arc<Backend>>().inner().clone();
                std::thread::spawn(move || {
                    if let Err(err) = backend.apply("disconnect", &Value::Null) {
                        backend.lock().log(&err, "error");
                        alert(&format!(
                            "断开时未能完成清理，请检查 Windows 代理设置。\n{err}"
                        ));
                    }
                });
            }
            _ => {}
        })
        .build(app)?;
    Ok(())
}
#[cfg(feature = "qa")]
fn qa_profile(app: &tauri::App) -> Result<PathBuf, Box<dyn std::error::Error>> {
    if let Some(value) = std::env::var_os("SUPERVPN_BENCH_TEMP") {
        let root = std::env::temp_dir().canonicalize()?;
        let dir = PathBuf::from(value).canonicalize()?;
        if dir.parent() != Some(root.as_path())
            || !dir
                .file_name()
                .unwrap_or_default()
                .to_string_lossy()
                .starts_with("svpn-bench-")
            || !dir.join("isolated-profile").is_file()
        {
            return Err("测试配置目录无效".into());
        }
        return Ok(dir);
    }
    let temp = tempfile::Builder::new().prefix("supervpn-qa-").tempdir()?;
    let path = temp.path().to_owned();
    app.manage(temp);
    Ok(path)
}

fn setup(app: &mut tauri::App) -> Result<(), Box<dyn std::error::Error>> {
    #[cfg(feature = "qa")]
    let dir = qa_profile(app)?;
    #[cfg(not(feature = "qa"))]
    let dir = app.path().app_data_dir()?;
    let legacy = if cfg!(feature = "qa") {
        None
    } else {
        Some(app.path().data_dir()?.join(if INSTALLED {
            "SuperVPN"
        } else {
            "SuperVPN Development"
        }))
    };
    let exe = if INSTALLED {
        std::env::current_exe()?.with_file_name("core")
    } else {
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../resources/core")
    }
    .join("sing-box.exe");
    let backend = match Backend::new(
        store::Store {
            dir: dir.clone(),
            installed: INSTALLED,
        },
        legacy.as_deref(),
        exe,
    ) {
        Ok(value) => value,
        Err(message) => {
            alert(&format!("无法启动客户端。\n{message}"));
            std::process::exit(1);
        }
    };
    let (silent, prefs) = {
        let model = backend.lock();
        (
            std::env::args().any(|v| v == "--autostart")
                && model.state["settings"]["silentStart"] == true,
            model.state["migratedPreferences"].clone(),
        )
    };
    app.manage(backend.clone());
    tray(app.handle())?;
    let (w, h) = app
        .primary_monitor()?
        .map(|m| {
            let area = m.work_area().size.to_logical::<f64>(m.scale_factor());
            (area.width, area.height)
        })
        .unwrap_or((1000., 900.));
    let (width, height, min_h) =
        if cfg!(feature = "qa") && std::env::var_os("SUPERVPN_QA_SHORT").is_some() {
            (800., 600., 600.)
        } else {
            (860., 700., 640.)
        };
    let mut builder = WebviewWindowBuilder::new(app, "main", WebviewUrl::default())
        .title("SuperVPN")
        .decorations(false)
        .maximizable(false)
        .visible(!silent)
        .background_color(tauri::window::Color(246, 245, 251, 255))
        .inner_size(w.min(width), h.min(height))
        .min_inner_size(w.min(800.), h.min(min_h))
        .max_inner_size(w.min(1000.), h.min(900.))
        .center()
        .data_directory(dir.join("webview"))
        .on_navigation(local)
        .on_new_window(|_, _| tauri::webview::NewWindowResponse::Deny);
    if prefs.is_object() {
        builder=builder.initialization_script(format!(r#"
        try {{
          if (!localStorage.getItem('supervpn.legacyImported')) {{
            for(const [key,value] of Object.entries({prefs})) if(key.startsWith('supervpn.') && localStorage.getItem(key)===null) localStorage.setItem(key,value);
            localStorage.setItem('supervpn.legacyImported','1');
          }}
        }} catch {{}}"#));
    }
    #[cfg(feature = "qa")]
    if std::env::var_os("SUPERVPN_QA_BENCH").is_some() {
        builder = builder.initialization_script(include_str!("../qa-ready.js"));
    }
    let window = builder.build()?;
    let handle = app.handle().clone();
    let owner = backend.clone();
    window.on_window_event(move |event| {
        if let WindowEvent::CloseRequested { api, .. } = event {
            api.prevent_close();
            if owner.lock().state["settings"]["closeToTray"] == true {
                if let Some(window) = handle.get_webview_window("main") {
                    let _ = window.hide();
                }
            } else {
                quit(&handle);
            }
        }
    });
    backend.start(app.handle().clone());
    Ok(())
}
fn main() {
    #[cfg(feature = "qa")]
    if std::env::var_os("SUPERVPN_QA_BENCH").is_some() {
        std::thread::spawn(|| {
            std::thread::sleep(std::time::Duration::from_secs(60));
            std::process::exit(2);
        });
    }
    let mut builder = tauri::Builder::default();
    if !cfg!(feature = "qa") {
        builder = builder.plugin(tauri_plugin_single_instance::init(|app, _, _| show(app)));
    }
    let mut context = tauri::generate_context!();
    if !INSTALLED {
        context.config_mut().identifier.push_str(".dev");
    }
    let app = builder
        .setup(setup)
        .invoke_handler(tauri::generate_handler![client])
        .build(context);
    match app {
        Ok(app) => app.run(|handle, event| {
            if let RunEvent::ExitRequested { api, .. } = event {
                if !EXIT_READY.load(Ordering::SeqCst) {
                    api.prevent_exit();
                    quit(handle);
                }
            }
        }),
        Err(error) => {
            alert(&format!("无法启动客户端。\n{error}"));
            std::process::exit(1);
        }
    }
}
