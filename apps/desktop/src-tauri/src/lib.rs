mod commands;

use tauri::Manager;

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .plugin(tauri_plugin_single_instance::init(|app, _args, _cwd| {
            if let Some(win) = app.get_webview_window("main") {
                let _ = win.unminimize();
                let _ = win.show();
                let _ = win.set_focus();
            }
        }))
        .plugin(tauri_plugin_updater::Builder::new().build())
        .invoke_handler(tauri::generate_handler![
            commands::get_dashboard,
            commands::save_host,
            commands::delete_host,
            commands::update_settings,
            commands::sync_config,
            commands::import_ssh_config,
            commands::toggle_vscode_binding,
            commands::open_in_vscode,
            commands::open_in_terminal,
            commands::test_host_connection,
            commands::reveal_host_password,
            commands::check_for_updates,
            commands::install_update,
            commands::open_external_url,
        ])
        .run(tauri::generate_context!())
        .expect("error while running SSH Keeper desktop application");
}
