mod commands;
mod tray;
#[cfg(any(windows, test))]
mod update_status;
#[cfg(windows)]
mod windows_proxy;
#[cfg(windows)]
mod windows_tray;

use tauri::Manager;

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    #[cfg(windows)]
    let _ = windows_proxy::path();
    #[cfg(windows)]
    if std::env::args_os().any(|arg| arg == "--tray") {
        match windows_tray::run() {
            Ok(()) => return,
            Err(err) => eprintln!("Native tray unavailable, using Tauri: {err}"),
        }
    }
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, args, _cwd| {
            if !args.iter().any(|arg| arg == "--tray") {
                tray::restore(app);
            }
        }))
        .manage(tray::Installing::default())
        .plugin(tauri_plugin_autostart::Builder::new().arg("--tray").build())
        .setup(tray::setup)
        .on_window_event(|window, event| {
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                if tray::installing(window.app_handle()) {
                    api.prevent_close();
                }
            }
        })
        .plugin(tauri_plugin_updater::Builder::new().build())
        .invoke_handler(tauri::generate_handler![
            tray::release_minimized,
            tray::tray_startup,
            commands::get_dashboard,
            commands::save_host,
            commands::delete_host,
            commands::update_settings,
            commands::sync_config,
            commands::import_ssh_config,
            commands::export_backup,
            commands::unlock_backup,
            commands::preview_backup,
            commands::import_backup,
            commands::toggle_vscode_binding,
            commands::open_in_vscode,
            commands::open_in_terminal,
            commands::test_host_connection,
            commands::reveal_host_password,
            commands::check_for_updates,
            commands::install_update,
            commands::open_external_url,
        ])
        .build(tauri::generate_context!())
        .expect("error while building SSH Keeper desktop application")
        .run(|app, event| match event {
            // Closing the last window drops the WebView. Explicit Quit and
            // updater restarts have an exit code and must always go through.
            tauri::RunEvent::ExitRequested {
                code: None, api, ..
            } if tray::keep_running(app) => {
                #[cfg(windows)]
                if app.state::<windows_tray::Foreground>().handoff().is_ok() {
                    return;
                }
                api.prevent_exit();
            }
            #[cfg(target_os = "macos")]
            tauri::RunEvent::Reopen { .. } => tray::restore(app),
            _ => {}
        });
}
