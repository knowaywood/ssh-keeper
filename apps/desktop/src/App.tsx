import React, { useEffect, useMemo, useState } from "react";
import {
  Activity,
  ArrowUpCircle,
  CheckCircle2,
  Code2,
  Copy,
  Download,
  Eye,
  HeartPulse,
  KeyRound,
  Link2,
  Link2Off,
  Lock,
  Monitor,
  Moon,
  Pencil,
  Plus,
  RefreshCw,
  Search,
  Server,
  Settings,
  Sun,
  Terminal,
  Trash2,
  X,
} from "lucide-react";
import appIcon from "./assets/icon.png";
import { api, isTauriRuntime } from "./api";
import { HostModal } from "./components/HostModal";
import type {
  AppSettings,
  DashboardSnapshot,
  HostView,
  SaveHostRequest,
  ThemeMode,
  UpdateInfo,
  VaultBackendMode,
} from "./types";

type Tab = "hosts" | "settings";

interface Toast {
  type: "ok" | "err";
  text: string;
}

export const App: React.FC = () => {
  const [tab, setTab] = useState<Tab>("hosts");
  const [snapshot, setSnapshot] = useState<DashboardSnapshot | null>(null);
  const [startup, setStartup] = useState<boolean | null>(null);
  const [changingStartup, setChangingStartup] = useState(false);
  const [loading, setLoading] = useState(true);
  const [query, setQuery] = useState("");
  const [modalOpen, setModalOpen] = useState(false);
  const [editingHost, setEditingHost] = useState<HostView | null>(null);
  const [toast, setToast] = useState<Toast | null>(null);
  const [testingAlias, setTestingAlias] = useState<string | null>(null);
  const [revealingAlias, setRevealingAlias] = useState<string | null>(null);
  const [revealed, setRevealed] = useState<{
    alias: string;
    target: string;
    password: string;
    secondsLeft: number;
  } | null>(null);
  const [settingsDraft, setSettingsDraft] = useState<AppSettings | null>(null);
  const [savingSettings, setSavingSettings] = useState(false);
  const [updateInfo, setUpdateInfo] = useState<UpdateInfo | null>(null);
  const [checkingUpdate, setCheckingUpdate] = useState(true);
  const [installing, setInstalling] = useState(false);
  const [updateError, setUpdateError] = useState("");
  const [updateModalOpen, setUpdateModalOpen] = useState(false);

  const showToast = (type: "ok" | "err", text: string) => {
    setToast({ type, text });
    window.setTimeout(() => {
      setToast((curr) => (curr?.text === text ? null : curr));
    }, 3600);
  };

  const refresh = async () => {
    try {
      const data = await api.getDashboard();
      setSnapshot(data);
      setSettingsDraft(data.settings);
    } catch (err) {
      showToast("err", `Failed to load configuration: ${err}`);
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => {
    void refresh().then(() => {
      // Silent update check once on startup via GitHub CDN latest.json
      void api
        .checkForUpdates(true)
        .then((info) => {
          if (info.has_update) setUpdateInfo(info);
        })
        .catch(() => {})
        .finally(() => setCheckingUpdate(false));
    });
    if (isTauriRuntime()) {
      void api.trayStartup().then(setStartup).catch(() => setStartup(null));
    }
  }, []);

  const dirtySettings = useMemo(
    () => JSON.stringify(settingsDraft) !== JSON.stringify(snapshot?.settings ?? null),
    [settingsDraft, snapshot?.settings],
  );

  useEffect(() => {
    if (loading || dirtySettings || savingSettings || modalOpen || installing) return;
    let timer: number | undefined;
    const onReturn = () => {
      window.clearTimeout(timer);
      if (document.visibilityState === "visible") {
        // Restoring one window often delivers both visibilitychange and focus.
        timer = window.setTimeout(() => void refresh(), 150);
      }
    };
    const onLeave = () => {
      window.clearTimeout(timer);
      if (snapshot?.settings.tray_mode && isTauriRuntime()) {
        // The native command checks IsMinimized again after the transition.
        timer = window.setTimeout(() => {
          void api.releaseMinimized().catch((err) => showToast("err", String(err)));
        }, 200);
      }
    };
    const onVisibility = () => (document.hidden ? onLeave() : onReturn());
    window.addEventListener("focus", onReturn);
    window.addEventListener("blur", onLeave);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener("focus", onReturn);
      window.removeEventListener("blur", onLeave);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, [loading, dirtySettings, savingSettings, modalOpen, installing, snapshot?.settings.tray_mode]);

  useEffect(() => {
    const mode: ThemeMode = snapshot?.settings.theme ?? "system";
    const mql = window.matchMedia("(prefers-color-scheme: dark)");
    const apply = () => {
      const resolved =
        mode === "system" ? (mql.matches ? "dark" : "light") : mode;
      document.documentElement.setAttribute("data-theme", resolved);
    };
    apply();
    if (mode === "system") {
      mql.addEventListener("change", apply);
      return () => mql.removeEventListener("change", apply);
    }
  }, [snapshot?.settings.theme]);

  useEffect(() => {
    const hide = () => setRevealed(null);
    const onVisibility = () => { if (document.hidden) hide(); };
    window.addEventListener("blur", hide);
    document.addEventListener("visibilitychange", onVisibility);
    return () => {
      window.removeEventListener("blur", hide);
      document.removeEventListener("visibilitychange", onVisibility);
    };
  }, []);

  useEffect(() => {
    if (!revealed) return;
    if (revealed.secondsLeft <= 0) {
      setRevealed(null);
      return;
    }
    const timer = window.setTimeout(() => {
      setRevealed((curr) =>
        curr ? { ...curr, secondsLeft: curr.secondsLeft - 1 } : null
      );
    }, 1000);
    return () => window.clearTimeout(timer);
  }, [revealed]);

  const filteredHosts = useMemo(() => {
    if (!snapshot) return [];
    const q = query.trim().toLowerCase();
    if (!q) return snapshot.hosts;
    return snapshot.hosts.filter(
      (h) =>
        h.profile.alias.toLowerCase().includes(q) ||
        h.profile.hostname.toLowerCase().includes(q) ||
        h.profile.user.toLowerCase().includes(q) ||
        (h.profile.notes ?? "").toLowerCase().includes(q)
    );
  }, [snapshot, query]);

  const handleSaveHost = async (req: SaveHostRequest) => {
    if (!editingHost && snapshot?.hosts.some(
      ({ profile }) => profile.alias.toLowerCase() === req.alias.toLowerCase()
    )) {
      throw "This alias is already in use. Choose a different alias for the new account.";
    }
    const next = await api.saveHost(req);
    setSnapshot(next);
    setSettingsDraft(next.settings);
    showToast("ok", `Saved host "${req.alias}" and synced ~/.ssh/config`);
  };

  const handleDeleteHost = async (alias: string) => {
    if (!window.confirm(`Delete host "${alias}"? Its password is removed only if no other alias uses it.`)) return;
    try {
      const next = await api.deleteHost(alias);
      setSnapshot(next);
      showToast("ok", `Deleted host "${alias}"`);
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const handleToggleVscode = async () => {
    if (!snapshot) return;
    try {
      const nextVsc = await api.toggleVscodeBinding(!snapshot.vscode.is_bound);
      setSnapshot({ ...snapshot, vscode: nextVsc });
      showToast(
        "ok",
        nextVsc.is_bound
          ? "Bound to VS Code Remote-SSH. Future connections will auto-fill saved passwords."
          : "Restored original VS Code Remote-SSH settings."
      );
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const handleSync = async () => {
    try {
      const msg = await api.syncConfig();
      showToast("ok", msg);
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const handleImport = async () => {
    try {
      const count = await api.importSshConfig();
      await refresh();
      showToast(
        "ok",
        count > 0
          ? `Imported ${count} host(s) from ~/.ssh/config`
          : "No new hosts found in ~/.ssh/config"
      );
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const handleTest = async (alias: string) => {
    setTestingAlias(alias);
    try {
      const res = await api.testHostConnection(alias);
      showToast(res.reachable ? "ok" : "err", `${alias}: ${res.message}`);
    } catch (err) {
      showToast("err", String(err));
    } finally {
      setTestingAlias(null);
    }
  };

  const handleRevealPassword = async (item: HostView) => {
    setRevealingAlias(item.profile.alias);
    try {
      const pw = await api.revealHostPassword(item.profile.alias);
      setRevealed({
        alias: item.profile.alias,
        target: item.credential_key,
        password: pw,
        secondsLeft: 30,
      });
    } catch (err) {
      showToast("err", String(err));
    } finally {
      setRevealingAlias(null);
    }
  };

  const handleCopyRevealed = async () => {
    if (!revealed) return;
    try {
      await navigator.clipboard.writeText(revealed.password);
      showToast("ok", "Password copied to clipboard");
    } catch {
      showToast("err", "Unable to access clipboard; please copy manually");
    }
  };

  const handleOpenVscode = async (alias: string) => {
    try {
      await api.openInVscode(alias);
      showToast("ok", `Opening ${alias} in VS Code...`);
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const handleOpenTerminal = async (alias: string) => {
    try {
      await api.openInTerminal(alias);
      showToast("ok", `Opening terminal for ${alias}...`);
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const handleSaveSettings = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!settingsDraft) return;
    setSavingSettings(true);
    try {
      const next = await api.updateSettings(settingsDraft);
      setSnapshot(next);
      setSettingsDraft(next.settings);
      showToast("ok", "Settings saved and synced to ~/.ssh/config");
    } catch (err) {
      showToast("err", String(err));
    } finally {
      setSavingSettings(false);
    }
  };

  const applyKeepalivePreset = (interval: number, countMax: number) => {
    if (!settingsDraft) return;
    setSettingsDraft({
      ...settingsDraft,
      default_keepalive: {
        enabled: true,
        server_alive_interval: interval,
        server_alive_count_max: countMax,
        tcp_keep_alive: true,
      },
    });
  };

  const handleQuickToggleKeepalive = async () => {
    if (!snapshot) return;
    const nextEnabled = !snapshot.settings.default_keepalive.enabled;
    const nextSettings: AppSettings = {
      ...snapshot.settings,
      default_keepalive: {
        ...snapshot.settings.default_keepalive,
        enabled: nextEnabled,
      },
    };
    try {
      const next = await api.updateSettings(nextSettings);
      setSnapshot(next);
      setSettingsDraft(next.settings);
      showToast(
        "ok",
        nextEnabled
          ? `Global SSH keepalive enabled (${next.settings.default_keepalive.server_alive_interval}s × ${next.settings.default_keepalive.server_alive_count_max})`
          : "Global SSH keepalive disabled"
      );
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const handleChangeTheme = async (mode: ThemeMode) => {
    if (!snapshot) return;
    const nextSettings: AppSettings = {
      ...snapshot.settings,
      theme: mode,
    };
    // Optimistically apply immediately for zero-latency visual switch
    setSnapshot({ ...snapshot, settings: nextSettings });
    setSettingsDraft((curr) => (curr ? { ...curr, theme: mode } : nextSettings));
    try {
      const next = await api.updateSettings(nextSettings);
      setSnapshot(next);
      setSettingsDraft(next.settings);
    } catch (err) {
      showToast("err", String(err));
    }
  };

  const closeUpdate = () => {
    if (installing) return;
    setUpdateModalOpen(false);
    setUpdateError("");
    setUpdateInfo(null);
  };

  const handleInstallUpdate = async () => {
    if (!updateInfo?.has_update || installing) return;
    setInstalling(true);
    setUpdateError("");
    try {
      await api.installUpdate(updateInfo.latest_version);
    } catch (err) {
      setUpdateError(String(err));
      setInstalling(false);
    }
  };

  const handleCheckUpdate = async () => {
    if (!snapshot) return;
    setCheckingUpdate(true);
    try {
      const info = await api.checkForUpdates();
      setUpdateInfo(info);
      if (info.has_update) {
        setUpdateModalOpen(true);
      } else {
        showToast("ok", `You are on the latest version (v${snapshot.app_version})`);
      }
    } catch (err) {
      showToast("err", String(err));
    } finally {
      setCheckingUpdate(false);
    }
  };

  if (loading || !snapshot || !settingsDraft) {
    if (loading) return <div className="loading-screen">Loading SSH Keeper...</div>;
    return <div className="loading-screen" role="alert">
      {toast?.text ?? "Could not load the configuration."}
      <button className="btn secondary" onClick={refresh}>Retry</button>
    </div>;
  }

  return (
    <div className="app-shell">
      <aside className="sidebar">
        <div className="brand">
          <img className="brand-icon-img" src={appIcon} alt="SSH Keeper" />
          <div>
            <div className="brand-title">SSH Keeper</div>
            <div className="brand-sub">
              {isTauriRuntime() ? `v${snapshot.app_version}` : "Browser Preview"}
            </div>
          </div>
        </div>

        <nav className="nav">
          <button
            className={`nav-item ${tab === "hosts" ? "active" : ""}`}
            onClick={() => setTab("hosts")}
          >
            <Server size={17} />
            <span>Hosts</span>
            <span className="pill">{snapshot.hosts.length}</span>
          </button>
          <button
            className={`nav-item ${tab === "settings" ? "active" : ""}`}
            onClick={() => setTab("settings")}
          >
            <Settings size={17} />
            <span>Keepalive & Security</span>
          </button>
        </nav>

        <div className="vscode-card">
          <div className="vscode-card-head">
            <span className="vscode-dot-wrap">
              <span
                className={`dot ${snapshot.vscode.is_bound ? "on" : "off"}`}
              />
              VS Code Integration
            </span>
            <span className="badge-sm">
              {snapshot.vscode.is_bound ? "Active" : "Off"}
            </span>
          </div>
          <p className="vscode-desc">
            {snapshot.vscode.is_bound
              ? "VS Code Remote-SSH is connected via SSH Keeper for automatic password fill and keepalive."
              : "Enable to let VS Code Remote-SSH auto-fill saved passwords."}
          </p>
          <button
            className={`btn full ${
              snapshot.vscode.is_bound ? "secondary" : "primary"
            }`}
            onClick={handleToggleVscode}
          >
            {snapshot.vscode.is_bound ? (
              <>
                <Link2Off size={15} /> Restore Default
              </>
            ) : (
              <>
                <Link2 size={15} /> Bind VS Code
              </>
            )}
          </button>
        </div>

        <div className="theme-switcher" role="group" aria-label="Theme">
          <button
            type="button"
            className={`theme-btn ${
              snapshot.settings.theme === "light" ? "active" : ""
            }`}
            onClick={() => void handleChangeTheme("light")}
            title="Light theme"
          >
            <Sun size={14} /> Light
          </button>
          <button
            type="button"
            className={`theme-btn ${
              snapshot.settings.theme === "dark" ? "active" : ""
            }`}
            onClick={() => void handleChangeTheme("dark")}
            title="Dark theme"
          >
            <Moon size={14} /> Dark
          </button>
          <button
            type="button"
            className={`theme-btn ${
              snapshot.settings.theme === "system" ? "active" : ""
            }`}
            onClick={() => void handleChangeTheme("system")}
            title="Follow system appearance"
          >
            <Monitor size={14} /> Auto
          </button>
        </div>

        <button
          className={`btn full sm ${
            updateInfo?.has_update ? "primary" : "secondary"
          }`}
          disabled={checkingUpdate}
          onClick={
            updateInfo?.has_update
              ? () => setUpdateModalOpen(true)
              : handleCheckUpdate
          }
        >
          <ArrowUpCircle size={15} />
          {checkingUpdate
            ? "Checking..."
            : updateInfo?.has_update
            ? `Update Available (v${updateInfo.latest_version})`
            : `Check Updates (v${snapshot.app_version})`}
        </button>
      </aside>

      <main className="main">
        {toast && (
          <div className={`toast ${toast.type}`}>
            <CheckCircle2 size={16} />
            <span>{toast.text}</span>
          </div>
        )}

        {tab === "hosts" ? (
          <section className="page">
            <header className="page-header">
              <div>
                <h1>SSH Hosts</h1>
                <p className="muted">
                  {snapshot.settings.default_keepalive.enabled ? (
                    <>
                      Global keepalive active: every{" "}
                      <strong>
                        {snapshot.settings.default_keepalive.server_alive_interval}s
                      </strong>
                      , max{" "}
                      <strong>
                        {snapshot.settings.default_keepalive.server_alive_count_max}
                      </strong>{" "}
                      missed
                    </>
                  ) : (
                    <>Global keepalive is off (click "Enable Keepalive" to turn on)</>
                  )}
                </p>
              </div>
              <div className="header-actions">
                <button
                  className={`btn ${
                    snapshot.settings.default_keepalive.enabled
                      ? "secondary"
                      : "primary"
                  }`}
                  onClick={handleQuickToggleKeepalive}
                >
                  <HeartPulse size={15} />
                  {snapshot.settings.default_keepalive.enabled
                    ? "Disable Keepalive"
                    : "Enable Keepalive"}
                </button>
                <button className="btn secondary" onClick={handleImport}>
                  <Download size={15} /> Import ~/.ssh/config
                </button>
                <button className="btn secondary" onClick={handleSync}>
                  <RefreshCw size={15} /> Sync Config
                </button>
                <button
                  className="btn primary"
                  onClick={() => {
                    setEditingHost(null);
                    setModalOpen(true);
                  }}
                >
                  <Plus size={16} /> Add Host
                </button>
              </div>
            </header>

            <div className="search-bar">
              <Search size={16} className="muted" />
              <input
                placeholder="Search alias, IP, username, or notes..."
                value={query}
                onChange={(e) => setQuery(e.target.value)}
              />
            </div>

            {filteredHosts.length === 0 ? (
              <div className="empty-state">
                <Server size={36} className="muted" />
                <h3>No matching hosts</h3>
                <p className="muted">
                  Click "Add Host" to create a new entry, or click "Import
                  ~/.ssh/config" to load your existing SSH hosts.
                </p>
              </div>
            ) : (
              <div className="host-list">
                {filteredHosts.map((item) => {
                  const h = item.profile;
                  return (
                    <div key={h.alias} className="host-card">
                      <div className="host-info">
                        <div className="host-title-row">
                          <span className="host-alias">{h.alias}</span>
                          <span
                            className={`tag ${
                              item.credential_status === "saved" ? "tag-green" : item.credential_status === "missing" ? "tag-gray" : "tag-error"
                            }`}
                          >
                            <KeyRound size={12} />
                            {({
                              saved: "Saved · Unverified",
                              paused: "Autofill paused",
                              missing: "No Password",
                              vault_error: "Vault unavailable",
                              status_error: "Cannot read autofill status",
                            })[item.credential_status]}
                          </span>
                          <span
                            className={`tag ${
                              item.effective_keepalive.enabled
                                ? "tag-blue"
                                : "tag-gray"
                            }`}
                          >
                            <HeartPulse size={12} />
                            {item.effective_keepalive.enabled
                              ? `${item.effective_keepalive.server_alive_interval}s × ${item.effective_keepalive.server_alive_count_max}`
                              : "Keepalive Off"}
                          </span>
                          {h.proxy_jump && (
                            <span className="tag tag-gray">
                              Jump: {h.proxy_jump}
                            </span>
                          )}
                        </div>
                        <div className="host-target">{item.credential_key}</div>
                        {item.credential_status === "vault_error" && (
                          <p className="muted">Unlock the system keyring or restore the matching vault.key and vault.enc from backup, then refresh.</p>
                        )}
                        {(h.notes || h.remote_path) && (
                          <div className="host-meta">
                            {h.notes && <span>{h.notes}</span>}
                            {h.remote_path && (
                              <span className="code-pill">{h.remote_path}</span>
                            )}
                          </div>
                        )}
                      </div>

                      <div className="host-actions">
                        {item.credential_status === "paused" && (
                          <button className="btn secondary sm" onClick={() => {
                            setEditingHost(item);
                            setModalOpen(true);
                          }}>Update password</button>
                        )}
                        <button
                          className="btn primary sm"
                          onClick={() => handleOpenVscode(h.alias)}
                          title="Open in VS Code Remote-SSH"
                        >
                          <Code2 size={14} /> VS Code
                        </button>
                        <button
                          className="btn secondary sm"
                          onClick={() => handleOpenTerminal(h.alias)}
                          title="Open in system terminal"
                        >
                          <Terminal size={14} /> Terminal
                        </button>
                        <button
                          className="btn secondary sm"
                          disabled={testingAlias === h.alias}
                          onClick={() => handleTest(h.alias)}
                          title="Test TCP connectivity"
                        >
                          <Activity size={14} />
                          {testingAlias === h.alias ? "Testing" : "Ping"}
                        </button>
                        {item.has_password && (
                          <button
                            className="icon-btn"
                            disabled={revealingAlias === h.alias}
                            onClick={() => handleRevealPassword(item)}
                            title="Verify OS account to view password"
                          >
                            <Eye size={15} />
                          </button>
                        )}
                        <button
                          className="icon-btn"
                          onClick={() => {
                            setEditingHost(item);
                            setModalOpen(true);
                          }}
                          title="Edit host"
                        >
                          <Pencil size={15} />
                        </button>
                        <button
                          className="icon-btn danger"
                          onClick={() => handleDeleteHost(h.alias)}
                          title="Delete host"
                        >
                          <Trash2 size={15} />
                        </button>
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </section>
        ) : (
          <section className="page">
            <header className="page-header">
              <div>
                <h1>Keepalive & Security</h1>
                <p className="muted">Config directory: {snapshot.config_dir}</p>
              </div>
            </header>

            {isTauriRuntime() && (
              <div className="card">
                <h3>Startup</h3>
                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    checked={startup === true}
                    disabled={startup === null || changingStartup}
                    onChange={async (event) => {
                      setChangingStartup(true);
                      try {
                        setStartup(await api.trayStartup(event.target.checked));
                      } catch (err) {
                        showToast("err", String(err));
                      } finally {
                        setChangingStartup(false);
                      }
                    }}
                  />
                  Start in the system tray at login
                </label>
                <p className="muted">
                  {startup === null
                    ? "Startup settings unavailable."
                    : "Changes apply immediately. Use the tray menu to open SSH Keeper or quit."}
                </p>
              </div>
            )}

            <form className="settings-form" onSubmit={handleSaveSettings}>
              <div className="card">
                <h3>Appearance</h3>
                {isTauriRuntime() && (
                  <>
                    <label className="checkbox-row">
                      <input
                        type="checkbox"
                        checked={settingsDraft.tray_mode}
                        onChange={(e) => setSettingsDraft({
                          ...settingsDraft, tray_mode: e.target.checked,
                        })}
                      />
                      Minimize or close to the system tray
                    </label>
                    <p className="muted">
                      Releases the window to save memory. Minimized editors and
                      unsaved settings stay open. Reopen from the tray or launch
                      SSH Keeper again.
                    </p>
                  </>
                )}
                <div className="form-grid">
                  <label className="field">
                    <span>Theme</span>
                    <select
                      value={settingsDraft.theme}
                      onChange={(e) => {
                        const mode = e.target.value as ThemeMode;
                        setSettingsDraft({ ...settingsDraft, theme: mode });
                        void handleChangeTheme(mode);
                      }}
                    >
                      <option value="system">System (follow OS)</option>
                      <option value="light">Light</option>
                      <option value="dark">Dark</option>
                    </select>
                  </label>
                </div>
              </div>

              <div className="card">
                <h3>Global SSH Keepalive</h3>
                <p className="muted">
                  Disabled by default. When enabled, keepalive directives are
                  synced to ~/.ssh/config and injected automatically on
                  connection.
                </p>

                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    checked={settingsDraft.default_keepalive.enabled}
                    onChange={(e) =>
                      setSettingsDraft({
                        ...settingsDraft,
                        default_keepalive: {
                          ...settingsDraft.default_keepalive,
                          enabled: e.target.checked,
                        },
                      })
                    }
                  />
                  <span>
                    <strong>Enable global SSH keepalive</strong>
                  </span>
                </label>

                <div className="preset-row">
                  <button
                    type="button"
                    className="btn secondary sm"
                    onClick={() => applyKeepalivePreset(60, 3)}
                  >
                    Standard (60s × 3)
                  </button>
                  <button
                    type="button"
                    className="btn secondary sm"
                    onClick={() => applyKeepalivePreset(20, 10)}
                  >
                    Aggressive / NAT (20s × 10)
                  </button>
                  <button
                    type="button"
                    className="btn secondary sm"
                    onClick={() => applyKeepalivePreset(120, 3)}
                  >
                    Battery Saver (120s × 3)
                  </button>
                </div>

                <div className="form-grid">
                  <label className="field">
                    <span>ServerAliveInterval (seconds)</span>
                    <input
                      type="number"
                      min={5}
                      max={600}
                      disabled={!settingsDraft.default_keepalive.enabled}
                      value={
                        settingsDraft.default_keepalive.server_alive_interval
                      }
                      onChange={(e) =>
                        setSettingsDraft({
                          ...settingsDraft,
                          default_keepalive: {
                            ...settingsDraft.default_keepalive,
                            server_alive_interval: Number(e.target.value) || 60,
                          },
                        })
                      }
                    />
                  </label>

                  <label className="field">
                    <span>ServerAliveCountMax</span>
                    <input
                      type="number"
                      min={1}
                      max={60}
                      disabled={!settingsDraft.default_keepalive.enabled}
                      value={
                        settingsDraft.default_keepalive.server_alive_count_max
                      }
                      onChange={(e) =>
                        setSettingsDraft({
                          ...settingsDraft,
                          default_keepalive: {
                            ...settingsDraft.default_keepalive,
                            server_alive_count_max: Number(e.target.value) || 3,
                          },
                        })
                      }
                    />
                  </label>
                </div>

                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    disabled={!settingsDraft.default_keepalive.enabled}
                    checked={settingsDraft.default_keepalive.tcp_keep_alive}
                    onChange={(e) =>
                      setSettingsDraft({
                        ...settingsDraft,
                        default_keepalive: {
                          ...settingsDraft.default_keepalive,
                          tcp_keep_alive: e.target.checked,
                        },
                      })
                    }
                  />
                  <span>Enable OS-level TCPKeepAlive</span>
                </label>
              </div>

              <div className="card">
                <h3>Password Vault & Authentication</h3>

                <label className="checkbox-row">
                  <input type="checkbox" checked={settingsDraft.auto_record_passwords}
                    onChange={(e) => setSettingsDraft({
                      ...settingsDraft, auto_record_passwords: e.target.checked,
                    })} />
                  <span>Save new hosts and passwords after successful direct SSH password authentication</span>
                </label>
                <p className="muted">After a successful retry, SSH Keeper asks before updating an existing password. You can also update paused passwords in the host editor.</p>

                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    checked={settingsDraft.auto_accept_host_key}
                    onChange={(e) =>
                      setSettingsDraft({
                        ...settingsDraft,
                        auto_accept_host_key: e.target.checked,
                      })
                    }
                  />
                  <span>
                    Automatically accept unknown host keys (yes) on first
                    connect
                  </span>
                </label>

                <div className="form-grid">
                  <label className="field">
                    <span>Password Vault Backend</span>
                    <select
                      value={settingsDraft.vault_backend}
                      onChange={(e) =>
                        setSettingsDraft({
                          ...settingsDraft,
                          vault_backend: e.target.value as VaultBackendMode,
                        })
                      }
                    >
                      <option value="auto">
                        Auto (OS Keyring with AES-256-GCM encrypted file
                        fallback)
                      </option>
                      <option value="keyring">OS Keyring Only</option>
                      <option value="encrypted_file">
                        Local AES-256-GCM Encrypted File Only
                      </option>
                    </select>
                  </label>

                  <label className="field">
                    <span>Custom System ssh Path (optional)</span>
                    <input
                      placeholder="e.g. /usr/bin/ssh or C:\Windows\System32\OpenSSH\ssh.exe"
                      value={settingsDraft.system_ssh_path ?? ""}
                      onChange={(e) =>
                        setSettingsDraft({
                          ...settingsDraft,
                          system_ssh_path: e.target.value.trim() || null,
                        })
                      }
                    />
                  </label>
                </div>
              </div>

              <div className="card">
                <h3>VS Code Binding Details</h3>
                <div className="kv-list">
                  <div>
                    <span className="muted">settings.json: </span>
                    <code>{snapshot.vscode.settings_path || "Not detected"}</code>
                  </div>
                  <div>
                    <span className="muted">Bundled proxy: </span>
                    <code>
                      {snapshot.vscode.wrapper_path ||
                        "ssh-keeper-proxy not found"}
                    </code>
                  </div>
                  <div>
                    <span className="muted">Current remote.SSH.path: </span>
                    <code>
                      {snapshot.vscode.current_remote_ssh_path ||
                        "Not set (using system default ssh)"}
                    </code>
                  </div>
                </div>
              </div>

              <div className="form-actions">
                <button
                  type="submit"
                  className="btn primary"
                  disabled={savingSettings}
                >
                  {savingSettings ? "Saving..." : "Save & Sync Settings"}
                </button>
              </div>
            </form>
          </section>
        )}
      </main>

      {modalOpen && (
        <HostModal
          initial={editingHost}
          defaultKeepalive={snapshot.settings.default_keepalive}
          onClose={() => setModalOpen(false)}
          onSave={handleSaveHost}
        />
      )}

      {revealed && (
        <div className="modal-backdrop" onClick={() => setRevealed(null)}>
          <div className="modal modal-sm" onClick={(e) => e.stopPropagation()}>
            <div className="modal-header">
              <h3 className="reveal-title">
                <Lock size={16} /> {revealed.alias} · Saved Password
              </h3>
              <button
                className="icon-btn"
                onClick={() => setRevealed(null)}
                title="Hide now"
              >
                <X size={18} />
              </button>
            </div>
            <div className="modal-body">
              <div className="muted">{revealed.target}</div>
              <div className="reveal-box">
                <code>{revealed.password}</code>
                <button
                  type="button"
                  className="btn secondary sm"
                  onClick={handleCopyRevealed}
                >
                  <Copy size={14} /> Copy
                </button>
              </div>
              <div className="muted" style={{ fontSize: 12 }}>
                Verified with OS account · Auto-hiding in{" "}
                <strong>{revealed.secondsLeft}s</strong> (VS Code connections do
                not require this check)
              </div>
            </div>
          </div>
        </div>
      )}

      {updateModalOpen && updateInfo && (
        <div
          className="modal-backdrop"
          onClick={closeUpdate}
        >
          <div className="modal modal-sm" onClick={(e) => e.stopPropagation()}>
            <div className="modal-header">
              <h3 className="reveal-title">
                <ArrowUpCircle size={17} /> New Version v
                {updateInfo.latest_version}
              </h3>
              <button
                className="icon-btn"
                onClick={closeUpdate}
                disabled={installing}
                title="Close"
              >
                <X size={18} />
              </button>
            </div>
            <div className="modal-body">
              <div className="muted">
                Current: v{snapshot.app_version} → Latest: v
                {updateInfo.latest_version}
                <p>
                  SSH Keeper will verify the update, install it and restart.
                  Saved hosts and passwords will be preserved.
                </p>
              </div>
              {updateInfo.notes && (
                <pre className="release-notes">{updateInfo.notes}</pre>
              )}
              {updateError && (
                <div role="alert" className="alert error">{updateError}</div>
              )}
              <div className="modal-footer">
                <button
                  type="button"
                  className="btn secondary"
                  onClick={() =>
                    void api.openExternalUrl(updateInfo.release_url)
                      .catch((err) => setUpdateError(String(err)))
                  }
                >
                  Release Page
                </button>
                <button
                  type="button"
                  className="btn primary"
                  disabled={installing}
                  onClick={handleInstallUpdate}
                >
                  {installing ? "Updating…" : "Update & Restart"}
                </button>
              </div>
            </div>
          </div>
        </div>
      )}
    </div>
  );
};
