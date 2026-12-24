import { useState, type FormEvent } from "react";
import { api, isTauriRuntime, type BackupPreview, type TransferResult } from "../api";

interface Props {
  canImport: boolean;
  onClose: () => void;
  refresh: () => Promise<void>;
}

export function BackupDialog({ canImport, onClose, refresh }: Props) {
  const [mode, setMode] = useState<"menu" | "export" | "import">("menu");
  const exporting = mode === "export";
  const [protect, setProtect] = useState(false);
  const [preview, setPreview] = useState<BackupPreview | null>(null);
  const [archive, setArchive] = useState("");
  const [encrypted, setEncrypted] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState<TransferResult | null>(null);

  async function runLocal(action: "read" | "sync") {
    if (busy) return;
    setBusy(true);
    setError("");
    try {
      if (action === "sync") {
        const summary = await api.syncConfig();
        setResult({ message: [result?.message, summary].filter(Boolean).join(" "), sync_error: null });
      } else {
        const count = await api.importSshConfig();
        setResult({ message: count ? `Added ${count} hosts from ~/.ssh/config.` : "No new hosts found in ~/.ssh/config.", sync_error: null });
        await refresh();
      }
    } catch (err) {
      if (result) setResult({ ...result, sync_error: String(err) });
      else setError(String(err));
    } finally {
      setBusy(false);
    }
  }


  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy || result || mode === "menu") return;
    const form = event.currentTarget;

    setBusy(true);
    setError("");
    try {
      const values = new FormData(form);
      const passphrase = String(values.get("passphrase") ?? "");
      if (exporting) {
        if (protect && passphrase !== values.get("confirm")) {
          throw new Error("Backup passphrases do not match.");
        }
        setResult(await api.exportBackup(protect ? {
          keys: values.has("keys"), defaults: values.has("defaults"),
          known_hosts: values.has("known_hosts"), manual: values.has("manual"),
          keepalive: values.has("keepalive"), preferences: values.has("preferences"),
          omit_passwords: !values.has("passwords"),
        } : null, passphrase));
      } else if (!preview) {
        const file = values.get("backup") as File;
        if (file.size > 16 * 1024 * 1024) throw new Error("Backup exceeds 16 MiB.");
        const text = await file.text();
        setPreview(await api.previewBackup(text, passphrase));
        setArchive(text);
        return;
      } else {
        const selected = (choice: string) => preview.duplicates
          .filter((_, i) => values.get(`duplicate-${i}`) === choice)
          .map(pair => pair.incoming);
        setResult(await api.importBackup(archive, passphrase, preview, {
          use_backup_alias: selected("rename"), keep_both: selected("both"),
          defaults: values.has("defaults"), known_hosts: values.has("known_hosts"),
          keepalive: values.has("keepalive"), preferences: values.has("preferences"),
          manual: values.has("manual"), skip_repairs: !values.has("repairs"),
          skip_passwords: !values.has("passwords"), switch_keys: values.getAll("switch_keys"),
        }));
        setArchive("");
      }
      form.reset();
    } catch (err) {
      if (preview) {
        setPreview(null);
        setArchive("");
      }
      setError(String(err));
    } finally {
      if (preview) await refresh();
      setBusy(false);
    }
  }

  return (
    <div className="modal-backdrop">
      <div className="modal modal-sm" role="dialog" aria-modal="true" aria-labelledby="backup-title">
        <div className="modal-header">
          <h3 id="backup-title">{mode === "menu" ? "Backup & Restore" : exporting ? "Export backup" : preview ? "Review import" : "Import backup"}</h3>
        </div>
        <form className="modal-body" onSubmit={submit}>
          {result ? (
            <>
              <div role="status" style={{ overflowWrap: "anywhere" }}>{result.message}</div>
              {result.sync_error && (
                <div role="alert" className="alert error">
                  The backup operation finished, but SSH config sync failed. {result.sync_error}
                </div>
              )}
            </>
          ) : mode === "menu" ? (
            <>
              {isTauriRuntime() && (
                <div className="header-actions">
                  <button type="button" className="btn primary" disabled={busy || !canImport}
                    onClick={() => { setError(""); setMode("import"); }}>Import Backup</button>
                  <button type="button" className="btn secondary" disabled={busy}
                    onClick={() => { setError(""); setMode("export"); }}>Export Backup</button>
                </div>
              )}
              <details className="advanced-ssh-config">
                <summary>Advanced SSH Config</summary>
                <div className="header-actions">
                  <button type="button" className="btn secondary" disabled={busy || !canImport}
                    title="Add new hosts from ~/.ssh/config"
                    onClick={() => runLocal("read")}>Import SSH Config</button>
                  <button type="button" className="btn secondary" disabled={busy}
                    title="Update managed entries in ~/.ssh/config"
                    onClick={() => runLocal("sync")}>Sync Config</button>
                </div>
              </details>
              {!canImport && <div className="muted">Save settings before importing.</div>}
            </>
          ) : (
            <>
              {exporting ? (
                <>
                  <label className="checkbox-row">
                    <input type="checkbox" checked={protect} disabled={busy}
                      onChange={event => { setProtect(event.target.checked); setError(""); }} />
                    Use encrypted migration (.sshk) for keys and settings
                  </label>
                  {protect ? (
                    <>
                      <div className="muted">
                        Choose what to include with your hosts. Use a separate passphrase to unlock this file on another device.
                      </div>
                      <fieldset className="backup-options" disabled={busy}>
                        <button type="button" className="btn secondary" onClick={event => {
                          event.currentTarget.parentElement?.querySelectorAll<HTMLInputElement>("input[type=checkbox]")
                            .forEach(input => { input.checked = true; });
                        }}>Select all for migration</button>
                        <label><input type="checkbox" name="passwords" defaultChecked />Saved passwords</label>
                        <label><input type="checkbox" name="keys" />IdentityFile keys and public keys</label>
                        <label><input type="checkbox" name="defaults" />Default SSH keys in ~/.ssh, including unused keys</label>
                        <label><input type="checkbox" name="known_hosts" defaultChecked />Trusted host keys (known_hosts)</label>
                        <label><input type="checkbox" name="keepalive" defaultChecked />Global keepalive</label>
                        <label><input type="checkbox" name="preferences" defaultChecked />Theme, tray and sign-in preferences</label>
                        <label><input type="checkbox" name="manual" />Manual config and supported Include files</label>
                      </fieldset>
                      <div className="muted">Selecting all includes private keys and manual config. Keep the backup passphrase safe. It cannot be recovered.</div>
                      <label className="field">Backup passphrase (at least 12 characters)
                        <input type="password" name="passphrase" autoComplete="new-password"
                          required minLength={12} disabled={busy} />
                      </label>
                      <label className="field">Confirm backup passphrase
                        <input type="password" name="confirm" autoComplete="new-password" required disabled={busy} />
                      </label>
                    </>
                  ) : (
                    <div role="alert" className="alert error">
                      Verify with your system account to save hosts and passwords as plain JSON in Downloads.
                      Anyone with this file can read the saved passwords. Private key files stay on this device.
                    </div>
                  )}
                </>
              ) : (
                <>
                  <div hidden={!!preview}>
                    <p className="muted">Only import backups you trust. Review changes before writing files.</p>
                    <label className="field">Backup file
                      <input type="file" name="backup" accept=".json,.sshk" required disabled={busy}
                        onChange={async event => {
                          const file = event.currentTarget.files?.[0];
                          setEncrypted(false);
                          setError("");
                          if (!file) return;
                          setBusy(true);
                          try {
                            setEncrypted(await file.slice(0, 13).text() === "SSH-KEEPER-1:");
                          } catch {
                            setError("Could not read the backup file.");
                          } finally {
                            setBusy(false);
                          }
                        }} />
                    </label>
                    {encrypted && <label className="field">Backup passphrase
                      <input type="password" name="passphrase" autoComplete="off" required disabled={busy} />
                    </label>}
                  </div>
                  {preview && <ImportReview plan={preview} busy={busy} />}
                </>
              )}
            </>
          )}
          {error && <div role="alert" className="alert error">{error}</div>}
          <div className="modal-footer">
            <button type="button" className="btn secondary" disabled={busy} onClick={onClose}>
              {result ? "Done" : mode === "menu" ? "Close" : "Cancel"}
            </button>
            {result?.sync_error && <button type="button" className="btn primary" disabled={busy}
              onClick={() => runLocal("sync")}>{busy ? "Syncing…" : "Retry Sync"}</button>}
            {!result && mode !== "menu" && <button type="submit" className="btn primary" disabled={busy}>
              {busy ? "Working…" : exporting ? "Verify & Export" : preview ? "Import & Sync" : "Preview Import"}
            </button>}
          </div>
        </form>
      </div>
    </div>
  );
}

function ImportReview({ plan, busy }: { plan: BackupPreview; busy: boolean }) {
  const ka = plan.keepalive;
  const [choices, setChoices] = useState(() => plan.duplicates.map(() => "local"));
  const both = new Set(plan.duplicates.filter((_, i) => choices[i] === "both").map(d => d.incoming));
  const newHosts = [...plan.new_hosts, ...both];
  const matching = plan.matching.filter(alias => !both.has(alias));
  const repairs = plan.repairs.filter(alias => !both.has(alias));
  const existingKeys = plan.existing_keys.filter(alias => !both.has(alias));
  const renamed = new Set(plan.duplicates.filter((_, i) => choices[i] === "rename").map(d => d.local));
  return (
    <>
      <div role="status">
        <strong>{newHosts.length} new · {matching.length} existing · {plan.conflicts.length} skipped</strong>
        <p className="muted">{plan.keys} hosts have bundled keys. {plan.kept_passwords} existing passwords will be kept.</p>
      </div>
      {!!plan.duplicates.length && (
        <fieldset className="backup-options" disabled={busy}>
          <legend>Same connection, different aliases</legend>
          <div className="muted">Choose an alias for each connection. Renaming keeps local settings and updates managed jump routes.</div>
          {plan.duplicates.map(({ incoming, local, account, jump }, i) => (
            <div className="field" key={incoming}>
              <label htmlFor={`duplicate-${i}`}>{account}{jump && ` via ${jump}`}</label>
              <div className="muted">Local <b>{local}</b> · Backup <b>{incoming}</b></div>
              <select id={`duplicate-${i}`} name={`duplicate-${i}`} value={choices[i]}
                onChange={event => {
                  const choice = event.target.value;
                  setChoices(current => current.map((v, index) => index === i ? choice : v));
                }}>
                <option value="local">Keep local alias</option>
                <option value="rename" disabled={renamed.has(local) && choices[i] !== "rename"}>Use backup alias</option>
                <option value="both">Keep both</option>
              </select>
            </div>
          ))}
        </fieldset>
      )}
      {!!newHosts.length && <details><summary>New hosts</summary>{newHosts.join(", ")}</details>}
      {!!matching.length && <details><summary>Matching hosts</summary>{matching.join(", ")}</details>}
      {!!plan.conflicts.length && <div className="alert error">
        Skipping conflicting accounts or jump routes. {plan.conflicts.join(", ")}
      </div>}
      <fieldset className="backup-options" disabled={busy}>
        {plan.passwords > 0 && <label><input type="checkbox" name="passwords" defaultChecked />Restore {plan.passwords} missing passwords</label>}
        {!!repairs.length && <label><input type="checkbox" name="repairs" defaultChecked />Repair missing keys for {repairs.join(", ")}</label>}
        {!!existingKeys.length && <details>
          <summary>Keep existing key paths or switch to restored copies</summary>
          {existingKeys.map(alias => <label key={alias}><input type="checkbox" name="switch_keys" value={alias} />Switch {alias} to the backup key</label>)}
        </details>}
        {!!plan.defaults.length && <label><input type="checkbox" name="defaults" defaultChecked />Install default keys in ~/.ssh ({plan.defaults.join(", ")})</label>}
        {!!plan.kept_defaults.length && <div>Keeping local key files for {plan.kept_defaults.join(", ")}</div>}
        {plan.known_add > 0 && <label><input type="checkbox" name="known_hosts" defaultChecked />Trust {plan.known_add} additional known_hosts records</label>}
        {plan.known_skip > 0 && <div>Skipping {plan.known_skip} conflicting or unverifiable host keys.</div>}
        {ka && <label><input type="checkbox" name="keepalive" defaultChecked />Apply global keepalive ({ka.enabled ? ka.server_alive_interval + "s, " + ka.server_alive_count_max + " misses" : "off"})</label>}
        {plan.preferences && <label><input type="checkbox" name="preferences" defaultChecked={!plan.auto_accept} />Apply theme, tray and sign-in preferences. Auto-accept unknown hosts will be {plan.auto_accept ? "on" : "off"}.</label>}
        {!!plan.manual.length && <label><input type="checkbox" name="manual" defaultChecked />Save inactive copies for review ({plan.manual.join(", ")})</label>}
      </fieldset>
      <div className="muted">New hosts use bundled keys when available. SSH Keeper syncs ~/.ssh/config after import. Existing key files stay in place.</div>
    </>
  );
}
