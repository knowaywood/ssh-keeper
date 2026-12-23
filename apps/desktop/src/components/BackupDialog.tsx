import { useState, type FormEvent } from "react";
import { api } from "../api";

interface Props {
  mode: "export" | "import";
  onClose: () => void;
  refresh: () => Promise<void>;
}

export function BackupDialog({ mode, onClose, refresh }: Props) {
  const exporting = mode === "export";
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [result, setResult] = useState("");

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    const form = event.currentTarget;
    const values = new FormData(form);
    const passphrase = String(values.get("passphrase"));
    setBusy(true);
    setError("");
    try {
      if (exporting) {
        if (passphrase !== values.get("confirm")) throw new Error("Passphrases do not match.");
        setResult(await api.exportBackup(passphrase));
      } else {
        const file = values.get("backup") as File;
        if (file.size > 16 * 1024 * 1024) throw new Error("Backup exceeds 16 MiB.");
        setResult(await api.importBackup(await file.text(), passphrase));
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
          <h3 id="backup-title">{exporting ? "Export encrypted backup" : "Import encrypted backup"}</h3>
        </div>
        <form className="modal-body" onSubmit={submit}>
          {result ? <div role="status" style={{ overflowWrap: "anywhere" }}>{result}</div> : (
            <>
              <div className="muted">
                {exporting
                  ? "After system verification, all hosts and saved passwords will be encrypted in Downloads. Use a separate passphrase of at least 12 characters. You’ll need it on the other computer. It cannot be recovered."
                  : "Only open backups you trust. Existing hosts and passwords are kept. Matching accounts can receive missing passwords. Review key paths and jump hosts before syncing."}
              </div>
              {!exporting && <label className="field">Backup file
                <input type="file" name="backup" accept=".sshk" required disabled={busy} />
              </label>}
              <label className="field">Backup passphrase
                <input type="password" name="passphrase" autoComplete={exporting ? "new-password" : "off"}
                  minLength={exporting ? 12 : undefined} required disabled={busy} />
              </label>
              {exporting && <label className="field">Confirm backup passphrase
                <input type="password" name="confirm" autoComplete="new-password" required disabled={busy} />
              </label>}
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
