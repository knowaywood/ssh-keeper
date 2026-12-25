import { invoke } from "@tauri-apps/api/core";
import type { ConnectionTestResult, DashboardSnapshot, MobileDashboard } from "../types";

export const getDashboard = <T extends DashboardSnapshot | MobileDashboard>() =>
  invoke<T>("get_dashboard");

// Desktop identifies a profile by alias. Android passes its unique credential key.
export const testHostConnection = (alias: string) =>
  invoke<ConnectionTestResult>("test_host_connection", { alias });

type MobileAction =
  | "quick" | "clear_recent" | "buffer" | "term"
  | "shortcuts" | "previews" | "confirm_delete"
  | "appearance" | "font" | "keepalive"
  | "agent" | "interactive" | "manage_keys" | "password" | "backup_import" | "backup_export" | "config_folder" | "config_archive" | "config_import" | "config_export"
  | "check_update" | "download_update" | "cancel_update" | "install_update"
  | "add" | "edit" | "connect" | "key" | "reveal" | "session";
export const mobileAction = (action: MobileAction, id = "") =>
  invoke<void>("mobile_action", { action, id });
