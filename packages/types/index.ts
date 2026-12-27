export interface KeepaliveConfig {
  enabled: boolean;
  server_alive_interval: number;
  server_alive_count_max: number;
  tcp_keep_alive: boolean;
}

export type VaultBackendMode = "auto" | "keyring" | "encrypted_file";

export type ThemeMode = "system" | "light" | "dark";

export interface AppSettings {
  default_keepalive: KeepaliveConfig;
  auto_accept_host_key: boolean;
  auto_record_passwords: boolean;
  vault_backend: VaultBackendMode;
  theme: ThemeMode;
  tray_mode: boolean;
  previous_vscode_ssh_path?: string | null;
  system_ssh_path?: string | null;
  initial_ssh_config_imported?: boolean;
}

export interface HostProfile {
  alias: string;
  hostname: string;
  port: number;
  user: string;
  identity_file?: string | null;
  certificate_file?: string | null;
  proxy_jump?: string | null;
  remote_path?: string | null;
  notes?: string | null;
  keepalive?: KeepaliveConfig | null;
  created_at: string;
  updated_at: string;
}

export interface HostView {
  profile: HostProfile;
  has_password: boolean;
  credential_status: "paused" | "saved" | "verified" | "missing" | "vault_error" | "status_error";
  credential_key: string;
  effective_keepalive: KeepaliveConfig;
}

export interface VscodeStatusView {
  settings_path: string;
  wrapper_path?: string | null;
  wrapper_exists: boolean;
  current_remote_ssh_path?: string | null;
  is_bound: boolean;
}

export interface DashboardSnapshot {
  app_version: string;
  update_verified?: boolean;
  installation_warning?: string | null;
  config_dir: string;
  settings: AppSettings;
  hosts: HostView[];
  vscode: VscodeStatusView;
}

export interface UpdateInfo {
  latest_version: string;
  release_url: string;
  notes: string;
  has_update: boolean;
}

export interface SaveHostRequest {
  original_alias?: string;
  alias: string;
  hostname: string;
  port: number;
  user: string;
  password?: string | null;
  clear_password: boolean;
  identity_file?: string | null;
  certificate_file?: string | null;
  proxy_jump?: string | null;
  remote_path?: string | null;
  notes?: string | null;
  keepalive?: KeepaliveConfig | null;
  auto_sync: boolean;
}

export interface ConnectionTestResult {
  reachable: boolean;
  latency_ms?: number | null;
  message: string;
}

export interface MobileDashboard {
  appearance: number;
  terminal_type: string;
  buffer: number;
  recent: { account: string; temporary: boolean }[];
  shortcuts: number;
  previews: boolean;
  groups: Record<string, string>;
  font: number;
  update: {
    installed: string;
    latest: string;
    phase: "idle" | "checking" | "available" | "current" | "downloading" | "ready" | "download_failed" | "check_failed" | "preview";
    progress: number;
  };
  hosts: HostView[];
  defaults: KeepaliveConfig;
  theme: "light" | "dark";
  pinned: string[];
  retry: string | null;
  sessions: { id: string; number: number; address: string; status: string; preview?: string | null }[];
  status: string | null;
  ready: boolean;
}
