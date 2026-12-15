use std::sync::atomic::{AtomicBool, Ordering};

use ssh_keeper_core::ConfigStore;
use tauri::{
    menu::{Menu, MenuItem},
    tray::{MouseButton, TrayIconBuilder, TrayIconEvent},
    AppHandle, Manager, WebviewWindowBuilder,
};
use tauri_plugin_autostart::ManagerExt;

const ID: &str = "keeper";

#[derive(Default)]
pub struct Installing(AtomicBool);

impl Installing {
    pub fn begin(&self) -> Result<InstallGuard<'_>, String> {
        if self.0.swap(true, Ordering::AcqRel) {
            return Err("An update is already running".into());
        }
        Ok(InstallGuard(&self.0))
    }

    fn active(&self) -> bool {
        self.0.load(Ordering::Acquire)
    }
}

pub struct InstallGuard<'a>(&'a AtomicBool);

impl Drop for InstallGuard<'_> {
    fn drop(&mut self) {
        self.0.store(false, Ordering::Release);
    }
}

fn open(app: &AppHandle) -> tauri::Result<()> {
    if let Some(window) = app.get_webview_window("main") {
        window.unminimize()?;
        window.show()?;
        window.set_focus()
    } else {
        WebviewWindowBuilder::from_config(app, &app.config().app.windows[0])?.build()?;
        Ok(())
    }
}

pub fn restore(app: &AppHandle) {
    // On Windows creating WebView2 synchronously in a tray event can deadlock.
    // Serialize simultaneous double-click and second-instance requests.
    static OPENING: std::sync::Mutex<()> = std::sync::Mutex::new(());
    let handle = app.clone();
    tauri::async_runtime::spawn_blocking(move || {
        let Ok(_lock) = OPENING.try_lock() else {
            return;
        };
        if let Err(err) = open(&handle) {
            eprintln!("Could not restore SSH Keeper: {err}");
        }
    });
}

fn create(app: &AppHandle) -> Result<(), Box<dyn std::error::Error>> {
    let show = MenuItem::with_id(app, "show", "Open SSH Keeper", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "Quit", true, None::<&str>)?;
    let menu = Menu::with_items(app, &[&show, &quit])?;
    TrayIconBuilder::with_id(ID)
        .icon(app.default_window_icon().ok_or("missing app icon")?.clone())
        .tooltip("SSH Keeper")
        .menu(&menu)
        .show_menu_on_left_click(!cfg!(windows))
        .on_menu_event(|app, event| match event.id.as_ref() {
            "show" => restore(app),
            "quit" if !app.state::<Installing>().active() => app.exit(0),
            "quit" => restore(app),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if matches!(
                event,
                TrayIconEvent::DoubleClick {
                    button: MouseButton::Left,
                    ..
                }
            ) {
                restore(tray.app_handle());
            }
        })
        .build(app)?;
    Ok(())
}

pub fn setup(app: &mut tauri::App) -> Result<(), Box<dyn std::error::Error>> {
    #[cfg(windows)]
    app.manage(crate::windows_tray::Foreground::claim().unwrap_or_default());
    let silent = std::env::args_os().any(|arg| arg == "--tray");
    match create(app.handle()) {
        Ok(()) if silent => return Ok(()),
        Err(err) => eprintln!("Tray unavailable: {err}"),
        _ => {}
    }
    open(app.handle())?;
    Ok(())
}

pub fn keep_running(app: &AppHandle) -> bool {
    app.tray_by_id(ID).is_some()
        && ConfigStore::default_store()
            .and_then(|store| store.load())
            .is_ok_and(|state| state.settings.tray_mode)
}

pub fn installing(app: &AppHandle) -> bool {
    app.state::<Installing>().active()
}

#[tauri::command]
pub async fn release_minimized(window: tauri::WebviewWindow) -> Result<(), String> {
    let app = window.app_handle();
    if !installing(app) && window.is_minimized().map_err(|e| e.to_string())? && keep_running(app) {
        window.destroy().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
pub fn tray_startup(app: AppHandle, enabled: Option<bool>) -> Result<bool, String> {
    let startup = app.autolaunch();
    match enabled {
        Some(true) if app.tray_by_id(ID).is_none() => return Err("Tray unavailable".into()),
        Some(true) => startup.enable(),
        Some(false) => startup.disable(),
        None => return startup.is_enabled().map_err(|err| err.to_string()),
    }
    .map_err(|err| err.to_string())?;
    startup.is_enabled().map_err(|err| err.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn installation_blocks_duplicate_requests_and_releases_on_failure() {
        let state = Installing::default();
        let guard = state.begin().unwrap();
        assert!(state.active());
        assert!(state.begin().is_err());
        drop(guard);
        assert!(!state.active());
        assert!(state.begin().is_ok());
    }
}
