import React, { useState } from "react";
import { Eye, EyeOff, X } from "lucide-react";
import type { HostView, KeepaliveConfig, SaveHostRequest } from "../types";

interface HostModalProps {
  initial?: HostView | null;
  defaultKeepalive: KeepaliveConfig;
  onClose: () => void;
  onSave: (req: SaveHostRequest) => Promise<void>;
}

export const HostModal: React.FC<HostModalProps> = ({
  initial,
  defaultKeepalive,
  onClose,
  onSave,
}) => {
  const isEdit = Boolean(initial);
  const [alias, setAlias] = useState(initial?.profile.alias ?? "");
  const [hostname, setHostname] = useState(initial?.profile.hostname ?? "");
  const [port, setPort] = useState(String(initial?.profile.port ?? 22));
  const [user, setUser] = useState(initial?.profile.user ?? "root");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  React.useEffect(() => {
    const hide = () => setShowPassword(false);
    window.addEventListener("blur", hide);
    return () => window.removeEventListener("blur", hide);
  }, []);
  const [clearPassword, setClearPassword] = useState(false);
  const [remotePath, setRemotePath] = useState(initial?.profile.remote_path ?? "");
  const [proxyJump, setProxyJump] = useState(initial?.profile.proxy_jump ?? "");
  const [identityFile, setIdentityFile] = useState(initial?.profile.identity_file ?? "");
  const [certificateFile, setCertificateFile] = useState(initial?.profile.certificate_file ?? "");
  const [notes, setNotes] = useState(initial?.profile.notes ?? "");

  const [customKeepalive, setCustomKeepalive] = useState(
    Boolean(initial?.profile.keepalive)
  );
  const [keepaliveEnabled, setKeepaliveEnabled] = useState(
    initial?.profile.keepalive?.enabled ?? true
  );
  const [interval, setIntervalVal] = useState(
    String(
      initial?.profile.keepalive?.server_alive_interval ??
        defaultKeepalive.server_alive_interval
    )
  );
  const [countMax, setCountMax] = useState(
    String(
      initial?.profile.keepalive?.server_alive_count_max ??
        defaultKeepalive.server_alive_count_max
    )
  );
  const [tcpKeepAlive, setTcpKeepAlive] = useState(
    initial?.profile.keepalive?.tcp_keep_alive ?? defaultKeepalive.tcp_keep_alive
  );

  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setSaving(true);
    try {
      await onSave({
        original_alias: initial?.profile.alias,
        alias: alias.trim(),
        hostname: hostname.trim(),
        port: Number(port) || 22,
        user: user.trim(),
        password: password.length > 0 ? password : null,
        clear_password: clearPassword,
        identity_file: identityFile.trim() || null,
        certificate_file: certificateFile.trim() || null,
        proxy_jump: proxyJump.trim() || null,
        remote_path: remotePath.trim() || null,
        notes: notes.trim() || null,
        keepalive: customKeepalive
          ? {
              enabled: keepaliveEnabled,
              server_alive_interval: Math.max(5, Number(interval) || 60),
              server_alive_count_max: Math.max(1, Number(countMax) || 3),
              tcp_keep_alive: tcpKeepAlive,
            }
          : null,
        auto_sync: true,
      });
      onClose();
    } catch (err) {
      setError(String(err));
    } finally {
      setSaving(false);
    }
  };

  return (
    <div className="modal-backdrop" onClick={onClose}>
      <div className="modal" onClick={(e) => e.stopPropagation()}>
        <div className="modal-header">
          <h3>{isEdit ? `Edit Host · ${initial?.profile.alias}` : "Add SSH Host"}</h3>
          <button className="icon-btn" onClick={onClose} title="Close">
            <X size={18} />
          </button>
        </div>

        <form onSubmit={handleSubmit} className="modal-body">
          {error && <div className="alert error">{error}</div>}

          <div className="form-grid">
            <label className="field">
              <span>Host Alias *</span>
              <input
                required
                placeholder="e.g. gpu-server"
                value={alias}
                onChange={(e) => setAlias(e.target.value)}
              />
            </label>

            <label className="field">
              <span>Hostname / IP *</span>
              <input
                required
                placeholder="e.g. 192.168.1.100"
                value={hostname}
                onChange={(e) => setHostname(e.target.value)}
              />
            </label>

            <label className="field">
              <span>Username *</span>
              <input
                required
                placeholder="e.g. alice"
                value={user}
                onChange={(e) => setUser(e.target.value)}
              />
            </label>

            <label className="field">
              <span>Port</span>
              <input
                type="number"
                min={1}
                max={65535}
                value={port}
                onChange={(e) => setPort(e.target.value)}
              />
            </label>
          </div>

          {initial?.credential_status === "paused" && (
            <p role="alert">SSH denied authentication or asked again. Check the user, host and port. Save a password to resume autofill. Leaving it empty keeps autofill paused.</p>
          )}
          <p className="muted">Password changes apply to all aliases with the same user, host and port.</p>
          <label className="field">
            <span>
              SSH Password{" "}
              {initial?.has_password && (
                <small className="muted">(Saved — leave empty to keep unchanged)</small>
              )}
            </span>
            <div className="password-input">
              <input
                type={showPassword ? "text" : "password"}
                autoFocus={initial?.credential_status === "paused"}
                disabled={clearPassword}
                placeholder={
                  initial?.has_password
                    ? "Enter a new password to overwrite, or leave empty"
                    : "Enter password (stored encrypted in credential vault)"
                }
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
              <button
                type="button"
                className="icon-btn"
                onClick={() => setShowPassword((v) => !v)}
                title={showPassword ? "Hide password" : "Show password"}
              >
                {showPassword ? <EyeOff size={16} /> : <Eye size={16} />}
              </button>
            </div>
          </label>

          {initial?.has_password && (
            <label className="checkbox-row">
              <input
                type="checkbox"
                checked={clearPassword}
                onChange={(e) => setClearPassword(e.target.checked)}
              />
              <span>Remove saved password</span>
            </label>
          )}

          <div className="form-grid">
            <label className="field">
              <span>Default VS Code Remote Folder</span>
              <input
                placeholder="e.g. /home/alice/projects"
                value={remotePath}
                onChange={(e) => setRemotePath(e.target.value)}
              />
            </label>

            <label className="field">
              <span>ProxyJump (optional)</span>
              <input
                placeholder="e.g. bastion-host"
                value={proxyJump}
                onChange={(e) => setProxyJump(e.target.value)}
              />
            </label>

            <label className="field">
              <span>IdentityFile (optional)</span>
              <input
                placeholder="e.g. ~/.ssh/id_ed25519"
                value={identityFile}
                onChange={(e) => setIdentityFile(e.target.value)}
              />
            </label>

            <label className="field">
              <span>CertificateFile (optional)</span>
              <input
                placeholder="e.g. ~/.ssh/id_ed25519-cert.pub"
                value={certificateFile}
                onChange={(e) => setCertificateFile(e.target.value)}
              />
            </label>

            <label className="field">
              <span>Notes</span>
              <input
                placeholder="e.g. Primary GPU server"
                value={notes}
                onChange={(e) => setNotes(e.target.value)}
              />
            </label>
          </div>

          <div className="subpanel">
            <label className="checkbox-row">
              <input
                type="checkbox"
                checked={customKeepalive}
                onChange={(e) => setCustomKeepalive(e.target.checked)}
              />
              <span>Override keepalive settings for this host</span>
            </label>

            {customKeepalive && (
              <div className="form-grid compact">
                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    checked={keepaliveEnabled}
                    onChange={(e) => setKeepaliveEnabled(e.target.checked)}
                  />
                  <span>Enable keepalive for this host</span>
                </label>
                <div />
                <label className="field">
                  <span>Interval (seconds)</span>
                  <input
                    type="number"
                    min={5}
                    max={600}
                    disabled={!keepaliveEnabled}
                    value={interval}
                    onChange={(e) => setIntervalVal(e.target.value)}
                  />
                </label>
                <label className="field">
                  <span>Max Missed Count</span>
                  <input
                    type="number"
                    min={1}
                    max={60}
                    disabled={!keepaliveEnabled}
                    value={countMax}
                    onChange={(e) => setCountMax(e.target.value)}
                  />
                </label>
                <label className="checkbox-row">
                  <input
                    type="checkbox"
                    disabled={!keepaliveEnabled}
                    checked={tcpKeepAlive}
                    onChange={(e) => setTcpKeepAlive(e.target.checked)}
                  />
                  <span>Enable TCPKeepAlive</span>
                </label>
              </div>
            )}
          </div>

          <div className="modal-footer">
            <button type="button" className="btn secondary" onClick={onClose}>
              Cancel
            </button>
            <button type="submit" className="btn primary" disabled={saving}>
              {saving ? "Saving..." : "Save & Sync ~/.ssh/config"}
            </button>
          </div>
        </form>
      </div>
    </div>
  );
};
