use serde::{Deserialize, Serialize};
use ssh_keeper_core::{
    launcher::test_tcp_connection, ConnectionTestResult, CredentialStatus, HostProfile, HostView,
    KeepaliveConfig, ThemeMode,
};
use tauri::{plugin::PluginHandle, Manager, State, Wry};

type Native<'a> = State<'a, PluginHandle<Wry>>;

#[derive(Deserialize)]
struct Account {
    id: String,
    profile: HostProfile,
    saved: bool,
    paused: bool,
    verified: bool,
}

#[derive(Deserialize, Serialize)]
struct Session {
    id: String,
    address: String,
    number: u32,
    preview: Option<String>,
    status: String,
}

#[derive(Deserialize, Serialize)]
struct Recent {
    account: String,
    temporary: bool,
}

#[derive(Deserialize, Serialize)]
struct Update {
    installed: String,
    latest: String,
    phase: String,
    progress: u8,
}

#[derive(Deserialize)]
struct Snapshot {
    accounts: Vec<Account>,
    defaults: KeepaliveConfig,
    theme: ThemeMode,
    appearance: u8,
    font: u8,
    terminal_type: String,
    buffer: u16,
    recent: Vec<Recent>,
    shortcuts: u8,
    previews: bool,
    groups: std::collections::HashMap<String, String>,
    update: Update,
    sessions: Vec<Session>,
    pinned: Vec<String>,
    retry: Option<String>,
    status: Option<String>,
    ready: bool,
}

#[derive(Serialize)]
struct Dashboard {
    hosts: Vec<HostView>,
    defaults: KeepaliveConfig,
    theme: ThemeMode,
    appearance: u8,
    font: u8,
    terminal_type: String,
    buffer: u16,
    recent: Vec<Recent>,
    shortcuts: u8,
    previews: bool,
    groups: std::collections::HashMap<String, String>,
    update: Update,
    sessions: Vec<Session>,
    pinned: Vec<String>,
    retry: Option<String>,
    status: Option<String>,
    ready: bool,
}

#[tauri::command]
async fn get_dashboard(native: Native<'_>) -> Result<Dashboard, String> {
    let snapshot: Snapshot = native
        .run_mobile_plugin_async("snapshot", ())
        .await
        .map_err(|e| e.to_string())?;
    let defaults = snapshot.defaults;
    let hosts = snapshot
        .accounts
        .into_iter()
        .map(|account| {
            let status = if account.saved && account.verified && !account.paused {
                CredentialStatus::Verified
            } else {
                CredentialStatus::from_saved(account.saved, || Some(account.paused))
            };
            let mut view = HostView::new(account.profile, status, &defaults);
            view.credential_key = account.id;
            view
        })
        .collect();
    Ok(Dashboard {
        hosts,
        defaults,
        theme: snapshot.theme,
        appearance: snapshot.appearance,
        font: snapshot.font,
        terminal_type: snapshot.terminal_type,
        buffer: snapshot.buffer,
        recent: snapshot.recent,
        shortcuts: snapshot.shortcuts,
        previews: snapshot.previews,
        groups: snapshot.groups,
        update: snapshot.update,
        sessions: snapshot.sessions,
        pinned: snapshot.pinned,
        retry: snapshot.retry,
        status: snapshot.status,
        ready: snapshot.ready,
    })
}

#[tauri::command]
async fn test_host_connection(
    native: Native<'_>,
    alias: String,
) -> Result<ConnectionTestResult, String> {
    // Android display names are optional and may repeat. Use the account key for lookups.
    let host = get_dashboard(native)
        .await?
        .hosts
        .into_iter()
        .find(|h| h.credential_key == alias && h.profile.proxy_jump.is_none())
        .ok_or("Direct host not found")?
        .profile;
    tauri::async_runtime::spawn_blocking(move || test_tcp_connection(&host.hostname, host.port, 5))
        .await
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn mobile_action(native: Native<'_>, action: String, id: String) -> Result<(), String> {
    native
        .run_mobile_plugin_async("perform", serde_json::json!({ "action": action, "id": id }))
        .await
        .map_err(|e| e.to_string())
}

#[tauri::mobile_entry_point]
pub fn run() {
    let plugin = tauri::plugin::Builder::<Wry>::new("keeper")
        .setup(|app, api| {
            app.manage(api.register_android_plugin("io.sshkeeper.mobile", "KeeperPlugin")?);
            Ok(())
        })
        .build();
    tauri::Builder::default()
        .plugin(plugin)
        .invoke_handler(tauri::generate_handler![
            get_dashboard,
            test_host_connection,
            mobile_action
        ])
        .run(tauri::generate_context!())
        .expect("Cannot start SSH Keeper");
}
