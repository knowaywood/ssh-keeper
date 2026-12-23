import { useState, type FormEvent } from "react";
import { api } from "../api";

interface Props {
  mode: "export" | "import";
  onClose: () => void;
  refresh: () => Promise<void>;
}

export function BackupDialog({ mode, onClose, refresh }: Props) {
  const exporting = mode === "export";
  const [encrypted, setEncrypted] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState("");

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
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
          <h3 id="backup-title">{exporting ? "Export unencrypted backup" : "Import backup"}</h3>
        </div>
        <form className="modal-body" onSubmit={submit}>
          {result ? <div role="status" style={{ overflowWrap: "anywhere" }}>{result}</div> : (
            <>
              {exporting ? (
                <div role="alert" className="alert error">
                  Anyone with this file can read all saved SSH passwords. After system verification,
                  SSH Keeper will save a plain JSON file in Downloads. Transfer it privately and
                  delete it when you’re done.
                </div>
              ) : (
                <>
                  <div className="muted">
                    Only import backups you trust. Existing hosts and passwords are kept.
                    Review key paths and jump hosts before syncing.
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
              {error && <div role="alert" className="alert error">{error}</div>}
            </>
          )}
          <div className="modal-footer">
            <button type="button" className="btn secondary" disabled={busy} onClick={onClose}>
              {result ? "Done" : "Cancel"}
            </button>
            {!result && <button className="btn primary" disabled={busy}>
              {busy ? "Working…" : exporting ? "Verify & Export" : "Import"}
            </button>}
          </div>
        </form>
      </div>
    </div>
  );
}
