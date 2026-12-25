import { getDashboard, testHostConnection } from "../../../packages/api";
import { invoke } from "@tauri-apps/api/core";
import type {
  AppSettings,
  ConnectionTestResult,
  DashboardSnapshot,
  SaveHostRequest,
  UpdateInfo,
  VscodeStatusView,
} from "./types";

declare global {
  interface Window {
    __TAURI_INTERNALS__?: unknown;
  }
}

export const isTauriRuntime = (): boolean =>
  typeof window !== "undefined" && Boolean(window.__TAURI_INTERNALS__);

// In-memory demo state for browser preview (`npm run dev` outside Tauri).
let mockState: DashboardSnapshot = {
  app_version: "0.1.5",
  config_dir: "~/.config/ssh-keeper (Preview Mode)",
  settings: {
    default_keepalive: {
      enabled: false,
      server_alive_interval: 60,
      server_alive_count_max: 3,
      tcp_keep_alive: true,
    },
    auto_accept_host_key: false,
    auto_record_passwords: true,
    vault_backend: "auto",
    theme: "system",
    tray_mode: false,
  },
  hosts: [
    {
      profile: {
        alias: "gpu-server",
        hostname: "10.0.0.8",
        port: 22,
        user: "alice",
        remote_path: "/home/alice/projects",
        notes: "Primary GPU workstation",
        created_at: new Date().toISOString(),
        updated_at: new Date().toISOString(),
      },
      has_password: true,
      credential_status: "saved",
      credential_key: "alice@10.0.0.8:22",
      effective_keepalive: {
        enabled: false,
        server_alive_interval: 60,
        server_alive_count_max: 3,
        tcp_keep_alive: true,
      },
    },
  ],
  vscode: {
    settings_path: "~/.config/Code/User/settings.json",
    wrapper_path: "/usr/local/bin/ssh-keeper-wrap",
    wrapper_exists: true,
    current_remote_ssh_path: null,
    is_bound: false,
  },
};

export interface TransferResult {
  recovery_code?: string;
  message: string;
  sync_error: string | null;
}

export interface BackupPreview {
  duplicates: { incoming: string; local: string; account: string; jump: string | null }[];
  new_hosts: string[];
  matching: string[];
  conflicts: string[];
  repairs: string[];
  existing_keys: string[];
  keys: number;
  certificates: string[];
  passwords: number;
  kept_passwords: number;
  defaults: string[];
  kept_defaults: string[];
  known_add: number;
  known_skip: number;
  manual: string[];
  keepalive: AppSettings["default_keepalive"] | null;
  preferences: boolean;
  auto_accept: boolean;
}

export const api = {
  exportBackup: (options: Record<string, boolean>) =>
    invoke<TransferResult>("export_backup", { options }),
  unlockBackup: (data: string) => invoke<string | null>("unlock_backup", { data }),
  previewBackup: (data: string, passphrase: string) =>
    invoke<BackupPreview>("preview_backup", { data, passphrase }),
  importBackup: (data: string, passphrase: string, reviewed: BackupPreview, options: Record<string, boolean | FormDataEntryValue[]>) =>
    invoke<TransferResult>("import_backup", { data, passphrase, reviewed, options }),
  async trayStartup(enabled?: boolean): Promise<boolean> {
    return invoke<boolean>("tray_startup", { enabled });
  },

  async releaseMinimized(): Promise<void> {
    return invoke<void>("release_minimized");
  },

  async getDashboard(): Promise<DashboardSnapshot> {
    if (isTauriRuntime()) {
      return getDashboard<DashboardSnapshot>();
    }
    return structuredClone(mockState);
  },

  async saveHost(req: SaveHostRequest): Promise<DashboardSnapshot & { warning?: string | null }> {
    if (isTauriRuntime()) {
      return invoke<DashboardSnapshot>("save_host", { req });
    }
    const now = new Date().toISOString();
    const idx = mockState.hosts.findIndex((h) => h.profile.alias === req.original_alias);
    if (req.original_alias !== undefined && idx < 0) {
      throw new Error("Host no longer exists. Refresh the host list.");
    }
    const existingPw = idx >= 0 ? mockState.hosts[idx].has_password : false;
    const hasPw = req.clear_password
      ? false
      : Boolean(req.password && req.password.length > 0) || existingPw;
    const item: DashboardSnapshot["hosts"][number] = {
      profile: {
        alias: req.alias,
        hostname: req.hostname,
        port: req.port || 22,
        user: req.user,
        identity_file: req.identity_file ?? null,
        certificate_file: req.certificate_file ?? null,
        proxy_jump: req.proxy_jump ?? null,
        remote_path: req.remote_path ?? null,
        notes: req.notes ?? null,
        keepalive: req.keepalive ?? null,
        created_at: idx >= 0 ? mockState.hosts[idx].profile.created_at : now,
        updated_at: now,
      },
      has_password: hasPw,
      credential_status: hasPw ? "saved" : "missing",
      credential_key: `${req.user}@${req.hostname}:${req.port || 22}`,
      effective_keepalive: req.keepalive ?? mockState.settings.default_keepalive,
    };
    if (idx >= 0) {
      mockState.hosts[idx] = item;
    } else {
      mockState.hosts.push(item);
    }
    return structuredClone(mockState);
  },

  async deleteHost(alias: string): Promise<DashboardSnapshot> {
    if (isTauriRuntime()) {
      return invoke<DashboardSnapshot>("delete_host", { alias });
    }
    mockState.hosts = mockState.hosts.filter((h) => h.profile.alias !== alias);
    return structuredClone(mockState);
  },

  async updateSettings(settings: AppSettings): Promise<DashboardSnapshot> {
    if (isTauriRuntime()) {
      return invoke<DashboardSnapshot>("update_settings", { settings });
    }
    mockState.settings = settings;
    mockState.hosts = mockState.hosts.map((h) => ({
      ...h,
      effective_keepalive: h.profile.keepalive ?? settings.default_keepalive,
    }));
    return structuredClone(mockState);
  },

  async syncConfig(): Promise<string> {
    if (isTauriRuntime()) {
      return invoke<string>("sync_config");
    }
    return `Preview mode: synced ${mockState.hosts.length} host(s) to ~/.ssh/config`;
  },

  async importSshConfig(): Promise<number> {
    if (isTauriRuntime()) {
      return invoke<number>("import_ssh_config");
    }
    return 0;
  },

  async toggleVscodeBinding(enable: boolean): Promise<VscodeStatusView> {
    if (isTauriRuntime()) {
      return invoke<VscodeStatusView>("toggle_vscode_binding", { enable });
    }
    mockState.vscode = {
      ...mockState.vscode,
      is_bound: enable,
      current_remote_ssh_path: enable ? mockState.vscode.wrapper_path : null,
    };
    return structuredClone(mockState.vscode);
  },

  async openInVscode(alias: string): Promise<void> {
    if (isTauriRuntime()) {
      return invoke<void>("open_in_vscode", { alias });
    }
    throw new Error(`Cannot launch local VS Code in browser preview (target: ${alias})`);
  },

  async openInTerminal(alias: string): Promise<void> {
    if (isTauriRuntime()) {
      return invoke<void>("open_in_terminal", { alias });
    }
    throw new Error(`Cannot launch system terminal in browser preview (target: ${alias})`);
  },

  async testHostConnection(alias: string): Promise<ConnectionTestResult> {
    if (isTauriRuntime()) {
      return testHostConnection(alias);
    }
    return {
      reachable: true,
      latency_ms: 14,
      message: `Preview mode: ${alias} TCP reachable (14 ms)`,
    };
  },

  async revealHostPassword(alias: string): Promise<string> {
    if (isTauriRuntime()) {
      return invoke<string>("reveal_host_password", { alias });
    }
    return "demo-preview-password-123";
  },

  async openExternalUrl(url: string): Promise<void> {
    if (isTauriRuntime()) {
      return invoke<void>("open_external_url", { url });
    }
    window.open(url, "_blank", "noopener,noreferrer");
  },

  async installUpdate(version: string): Promise<void> {
    return invoke<void>("install_update", { version });
  },

  async checkForUpdates(silent = false): Promise<UpdateInfo> {
    if (isTauriRuntime()) {
      return invoke<UpdateInfo>("check_for_updates", { silent });
    }
    return {
      latest_version: mockState.app_version,
      release_url: "https://github.com/knowaywood/ssh-keeper/releases",
      notes: "",
      has_update: false,
    };
  },
};
