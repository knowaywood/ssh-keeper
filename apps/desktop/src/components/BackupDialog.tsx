import { Archive, Check, FolderDown, KeyRound, LockKeyhole, Server, Settings2, ShieldCheck, SlidersHorizontal } from "lucide-react";
import { useEffect, useState, type FormEvent } from "react";
import { api, isTauriRuntime, type BackupPreview, type TransferResult } from "../api";

const categories = [
  ["passwords", "Saved passwords"],
  ["keys", "Linked SSH keys and user certificates"],
  ["defaults", "Default SSH keys and certificates, including unused keys"],
  ["known_hosts", "Trusted hosts (known_hosts)"],
  ["manual", "Manual SSH config and supported Include files"],
  ["keepalive", "Global keepalive"],
  ["preferences", "Theme, tray and startup preferences"],
] as const;

type Category = typeof categories[number][0];
const allCategories = categories.map(([id]) => id);

interface Props {
  canImport: boolean;
  onClose: () => void;
  refresh: () => Promise<void>;
}

export function BackupDialog({ canImport, onClose, refresh }: Props) {
  const [mode, setMode] = useState<"menu" | "export" | "import">("menu");
  const exporting = mode === "export";
  const [included, setIncluded] = useState<Category[]>(allCategories);
  const [customizing, setCustomizing] = useState(false);
  const [preview, setPreview] = useState<BackupPreview | null>(null);
  const [archive, setArchive] = useState("");
  const [encrypted, setEncrypted] = useState(false);
  const [manualUnlock, setManualUnlock] = useState(false);
  const [unlockCode, setUnlockCode] = useState("");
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
        setResult({ ...result, message: [result?.message, summary].filter(Boolean).join(" "), sync_error: null });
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
      if (exporting) {
        setResult(await api.exportBackup({
          keys: included.includes("keys"), defaults: included.includes("defaults"),
          known_hosts: included.includes("known_hosts"), manual: included.includes("manual"),
          keepalive: included.includes("keepalive"), preferences: included.includes("preferences"),
          omit_passwords: !included.includes("passwords"),
        }));
      } else if (!preview) {
        const file = values.get("backup") as File;
        if (file.size > 16 * 1024 * 1024) throw new Error("Backup exceeds 16 MiB.");
        const text = await file.text();
        let passphrase = String(values.get("passphrase") ?? "");
        if (text.startsWith("SSH-KEEPER-1:") && !manualUnlock) {
          const local = await api.unlockBackup(text);
          if (!local) {
            setManualUnlock(true);
            setError("No local code found. Enter the recovery code or the original backup password.");
            return;
          }
          passphrase = local;
        }
        setPreview(await api.previewBackup(text, passphrase));
        setUnlockCode(passphrase);
        setArchive(text);
        return;
      } else {
        const selected = (choice: string) => preview.duplicates
          .filter((_, i) => values.get(`duplicate-${i}`) === choice)
          .map(pair => pair.incoming);
        setResult(await api.importBackup(archive, unlockCode, preview, {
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
      if (preview) {
        setUnlockCode("");
        await refresh();
      }
      setBusy(false);
    }
  }

  return (
    <div className="modal-backdrop">
      <div className={`modal modal-sm${exporting ? " export-modal" : ""}`} role="dialog" aria-modal="true" aria-labelledby="backup-title">
        <div className="modal-header">
          <h3 id="backup-title">{mode === "menu" ? "Backup & Restore" : exporting ? (result ? "Backup saved" : "Export backup") : preview ? "Review import" : "Import backup"}</h3>
          {exporting && <span className="export-badge"><LockKeyhole size={13} />Encrypted</span>}
        </div>
        <form className="modal-body" onSubmit={submit}>
          {result ? (
            <>
              <div role="status" style={{ overflowWrap: "anywhere" }}>{result.message}</div>
              {result.recovery_code && <>
                <div className="muted">Save the recovery code separately for another computer or a reinstall. Anyone with both the file and code can read the backup.</div>
                <RecoveryCode code={result.recovery_code} />
              </>}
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
                <div className="export-plan">
                  {!customizing && <div className="export-file">
                    <span className="export-icon"><Archive size={23} /></span>
                    <div>
                      <strong>{included.length === categories.length ? "Full backup" : "Custom backup"}</strong>
                      <div><FolderDown size={14} /> Downloads · .sshk file</div>
                    </div>
                  </div>}
                  <div className="export-heading">
                    <strong>Backup contents</strong>
                    <button type="button" disabled={busy} aria-expanded={customizing} aria-controls="export-items"
                      onClick={() => setCustomizing(!customizing)}>
                      {customizing ? <Check size={15} /> : <SlidersHorizontal size={15} />}
                      {customizing ? "Done editing" : "Customize"}
                    </button>
                  </div>
                  <div id="export-items">
                    {customizing ? (
                      <>
                        <div className="export-heading">
                          <span>Host profiles are always included.</span>
                          <button type="button" disabled={busy || included.length === categories.length}
                            onClick={() => setIncluded(allCategories)}>Reset all</button>
                        </div>
                        {categories.map(([id, label]) => (
                          <label className="export-toggle" key={id}>
                            {label}
                            <input type="checkbox" role="switch" name={id} disabled={busy}
                              checked={included.includes(id)}
                              onChange={() => setIncluded(prev => prev.includes(id)
                                ? prev.filter(item => item !== id) : [...prev, id])} />
                          </label>
                        ))}
                      </>
                    ) : (
                      <>
                        <ExportRow icon={Server} title="SSH hosts" items={["Host profiles", included.includes("passwords") && "saved passwords"]} />
                        <ExportRow icon={KeyRound} title="SSH keys and certificates" items={[
                          included.includes("keys") && "Linked keys",
                          included.includes("defaults") && "Default keys, including unused ones",
                        ]} />
                        <ExportRow icon={ShieldCheck} title="SSH configuration" items={[
                          included.includes("known_hosts") && "Trusted hosts",
                          included.includes("manual") && "Manual config and Include files",
                        ]} />
                        <ExportRow icon={Settings2} title="App settings" items={[
                          included.includes("keepalive") && "Keepalive",
                          included.includes("preferences") && "Theme, tray and startup",
                        ]} />
                      </>
                    )}
                  </div>
                  <p>Verify with your system account to export. A recovery code lets you restore on other devices.</p>
                </div>
              ) : (
                <>
                  <div hidden={!!preview}>
                    <p className="muted">Only import backups you trust. Review changes before writing files.</p>
                    <label className="field">Backup file
                      <input type="file" name="backup" accept=".json,.sshk" required disabled={busy}
                        onChange={async event => {
                          const file = event.currentTarget.files?.[0];
                          setEncrypted(false);
                          setManualUnlock(false);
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
                    {encrypted && <>
                      <label className="checkbox-row">
                        <input type="checkbox" checked={manualUnlock} disabled={busy}
                          onChange={event => { setManualUnlock(event.target.checked); setError(""); }} />
                        Use a recovery code or an older backup password
                      </label>
                      {manualUnlock ? <label className="field">Recovery code or original backup password
                        <input type="password" name="passphrase" autoComplete="off" required disabled={busy} />
                      </label> : <p className="muted">Preview with your system account on the computer that created this backup.</p>}
                    </>}
                  </div>
                  {preview && encrypted && !manualUnlock && <RecoveryCode code={unlockCode} />}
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

function ExportRow({ icon: Icon, title, items }: {
  icon: typeof Server; title: string; items: (string | false)[];
}) {
  const summary = items.filter(Boolean).join(" · ");
  if (!summary) return null;
  return <div className="export-row">
    <Icon size={18} />
    <div><strong>{title}</strong><div>{summary}</div></div>
  </div>;
}

function RecoveryCode({ code }: { code: string }) {
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    if (!visible) return;
    const hide = () => setVisible(false);
    const timer = window.setTimeout(hide, 30000);
    window.addEventListener("blur", hide);
    return () => {
      window.clearTimeout(timer);
      window.removeEventListener("blur", hide);
    };
  }, [visible]);
  return <div className="field">
    <button type="button" className="btn secondary" onClick={() => setVisible(!visible)}>
      {visible ? "Hide recovery code" : "Show recovery code"}
    </button>
    {visible && <input aria-label="Recovery code" readOnly value={code} onFocus={e => e.target.select()} />}
  </div>;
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
        {!!plan.certificates.length && <p className="muted">Includes SSH certificates for {plan.certificates.join(", ")}.</p>}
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
        {!!repairs.length && <label><input type="checkbox" name="repairs" defaultChecked />Repair missing keys or certificates for {repairs.join(", ")}</label>}
        {!!existingKeys.length && <details>
          <summary>Keep existing key paths or switch to restored copies</summary>
          {existingKeys.map(alias => <label key={alias}><input type="checkbox" name="switch_keys" value={alias} />Switch {alias} to the backup key or certificate</label>)}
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
