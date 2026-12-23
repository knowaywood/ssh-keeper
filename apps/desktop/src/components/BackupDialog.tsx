import { useState, type FormEvent } from "react";
import { api, isTauriRuntime, type TransferResult } from "../api";

interface Props {
  canImport: boolean;
  onClose: () => void;
  refresh: () => Promise<void>;
}

export function BackupDialog({ canImport, onClose, refresh }: Props) {
  const [mode, setMode] = useState<"menu" | "export" | "import">("menu");
  const exporting = mode === "export";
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
      if (exporting) {
        setResult(await api.exportBackup());
      } else {
        const values = new FormData(form);
        const file = values.get("backup") as File;
        if (file.size > 16 * 1024 * 1024) throw new Error("Backup exceeds 16 MiB.");
        setResult(await api.importBackup(await file.text(), String(values.get("passphrase") ?? "")));
      }
      form.reset();
    } catch (err) {
      setError(String(err));
    } finally {
      if (!exporting) await refresh();
      setBusy(false);
    }
  }

  return (
    <div className="modal-backdrop">
      <div className="modal modal-sm" role="dialog" aria-modal="true" aria-labelledby="backup-title">
        <div className="modal-header">
          <h3 id="backup-title">{mode === "menu" ? "Backup & Sync" : exporting ? "Export unencrypted backup" : "Import backup"}</h3>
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
                <>
                  <strong>Move hosts and passwords</strong>
                  <div className="muted">
                    Import and export automatically sync host aliases to ~/.ssh/config for VS Code and Terminal.
                    Passwords stay out of the SSH config.
                  </div>
                  <div className="header-actions">
                    <button type="button" className="btn primary" disabled={busy || !canImport}
                      onClick={() => { setError(""); setMode("import"); }}>Import Backup</button>
                    <button type="button" className="btn secondary" disabled={busy}
                      onClick={() => { setError(""); setMode("export"); }}>Export Backup</button>
                  </div>
                </>
              )}
              <strong>Local SSH config</strong>
              <div className="muted">Add hosts from ~/.ssh/config or refresh the entries managed by SSH Keeper.</div>
              <div className="header-actions">
                <button type="button" className="btn secondary" disabled={busy || !canImport}
                  onClick={() => runLocal("read")}>Import SSH Config</button>
                <button type="button" className="btn secondary" disabled={busy}
                  onClick={() => runLocal("sync")}>Sync Config</button>
              </div>
              {!canImport && <div className="muted">Save settings before importing.</div>}
            </>
          ) : (
            <>
              {exporting ? (
                <div role="alert" className="alert error">
                  Anyone with this file can read all saved SSH passwords. After system verification,
                  SSH Keeper will save a plain JSON file in Downloads. Transfer it privately and
                  delete it when you’re done. Private key files and app settings stay on this device.
                </div>
              ) : (
                <>
                  <div className="muted">
                    Only import backups you trust. Existing hosts and passwords are kept.
                    Host aliases will be synced to ~/.ssh/config immediately. Check key paths and jump hosts before connecting.
                  </div>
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
                </>
              )}
            </>
          )}
          {error && <div role="alert" className="alert error">{error}</div>}
          <div className="modal-footer">
            <button type="button" className="btn secondary" disabled={busy} onClick={onClose}>
              {result ? "Done" : "Cancel"}
            </button>
            {result?.sync_error && <button type="button" className="btn primary" disabled={busy}
              onClick={() => runLocal("sync")}>{busy ? "Syncing…" : "Retry Sync"}</button>}
            {!result && mode !== "menu" && <button type="submit" className="btn primary" disabled={busy}>
              {busy ? "Working…" : exporting ? "Verify & Export" : "Import & Sync"}
            </button>}
          </div>
        </form>
      </div>
    </div>
  );
}
