import { useEffect, useRef, useState, type ReactNode } from "react";
import {
  Activity, ArrowDownToLine, ArrowUpFromLine, CheckCircle2, ChevronRight, CirclePause,
  EllipsisVertical, Eye, FileKey2, FolderClosed, HeartPulse, KeyRound, Network,
  Pencil, Pin, PinOff, Power, SquareTerminal, Terminal, Trash2, X,
} from "lucide-react";
import { mobileAction, testHostConnection } from "../../../packages/api";
import type { HostView, MobileDashboard } from "../../../packages/types";

export type Run = (...args: Parameters<typeof mobileAction>) => void;
export const address = (id: string) => id.replace(/#\d+$/, "");
export const alias = (h: HostView) => h.profile.alias || h.profile.hostname;

export function Sheet({ title, close, children }: { title: string; close: () => void; children: ReactNode }) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => { ref.current?.showModal(); }, []);
  return <dialog ref={ref} aria-label={title} onCancel={close}
    onClick={e => { if (e.target === ref.current) close(); }}>
    <section>
      <div className="line"><h2>{title}</h2><button aria-label="Close" onClick={close}><X /></button></div>
      {children}
    </section>
  </dialog>;
}

export function BackupActions({ run, empty }: { run: Run; empty: boolean }) {
  return <>
    <p>Transfer hosts, passwords, SSH keys and settings in an encrypted backup. Keep the recovery code separately.</p>
    <button onClick={() => run("backup_import")}><ArrowDownToLine />Import Backup</button>
    <button disabled={empty} onClick={() => run("backup_export")}><ArrowUpFromLine />Export Backup</button>
  </>;
}

function Probe({ id }: { id: string }) {
  const [label, setLabel] = useState("Ping");
  const test = async () => {
    setLabel("Testing…");
    try {
      const result = await testHostConnection(id);
      setLabel(!result.reachable ? "No reply" : result.latency_ms == null ? "Reached" : result.latency_ms + " ms");
    } catch {
      setLabel("Failed");
    }
  };
  return <button className="probe" title="Test TCP connectivity" disabled={label === "Testing…"} onClick={test}>
    <Activity /><span aria-live="polite">{label}</span>
  </button>;
}

const passwordLabels = {
  missing: "No password", saved: "Saved · Unverified", verified: "Password verified",
  paused: "Autofill paused", vault_error: "Vault unavailable", status_error: "Check password",
};

type Session = MobileDashboard["sessions"][number];

function HostIdentity({ host, id, preview, number, pinned }: {
  host?: HostView; id: string; preview?: string | null; number?: number; pinned?: boolean;
}) {
  const routed = !!host?.profile.proxy_jump;
  const endpoint = address(id);
  const port = endpoint.lastIndexOf(":");
  const name = host ? alias(host) : port > 0 ? endpoint.slice(0, port) : endpoint;
  return <>
    {preview ? <img alt="" src={"data:image/jpeg;base64," + preview} /> :
      <span className={"machine" + (routed ? " routed" : "")}>
        {routed ? <Network /> : <SquareTerminal />}
      </span>}
    <span className="copy"><span className="identity-name">
      {pinned && <Pin aria-label="Pinned" />}
      <span className="alias">{name}</span>
      {!!number && <strong>#{number}</strong>}
    </span><small>{endpoint}</small></span>
  </>;
}

function ResumeBadge({ status }: { status: string }) {
  return <span className={"tag " + (status.startsWith("Connected") ? "tag-green" : "tag-blue")}><i />Resume</span>;
}

function HostTags({ host }: { host: HostView }) {
  const { credential_status: status, profile, effective_keepalive: keep } = host;
  const tone = status === "verified" ? "green" : status === "saved" || status === "missing" ? "gray" : "error";
  return <span className="host-tags">
    {profile.identity_file && <span className="tag tag-gray" aria-label="Saved SSH key">
      <FileKey2 />{profile.certificate_file ? "Key + cert" : "SSH key"}
    </span>}
    {(host.has_password || !profile.identity_file) && <span className={"tag tag-" + tone}
      aria-label={"Password status " + status}>
      {status === "verified" ? <CheckCircle2 /> : status === "paused" ? <CirclePause /> : <KeyRound />}
      {passwordLabels[status]}
    </span>}
    <span className={"tag " + (keep.enabled ? "tag-blue" : "tag-gray")} aria-label="Keepalive">
      <HeartPulse />{keep.enabled ? `${keep.server_alive_interval}s × ${keep.server_alive_count_max}` : "Keepalive off"}
    </span>
  </span>;
}

export function SessionCard({ host, session, previews, run }: {
  host?: HostView; session: Session; previews: boolean; run: Run;
}) {
  const name = (host ? alias(host) : address(session.address)) + (session.number ? " #" + session.number : "");
  const connected = session.status.startsWith("Connected");
  const detail = ["Connected", "Connecting"].includes(session.status) ? "" : session.status.replace(/^Connected · /, "");
  return <article className="host-card compact connection-card session">
    <div className="host-line">
      <button className="connect" aria-label={`Resume ${name} · ${session.status}`} onClick={() => run("session", session.id)}>
        <HostIdentity host={host} id={session.address} number={session.number} preview={previews ? session.preview : null} />
        <span className="resume"><span className={"tag " + (connected ? "tag-green" : "tag-blue")}>
          <i />{connected ? "Connected" : "Connecting"}
        </span></span>
      </button>
      <button className="disconnect" aria-label={"Disconnect " + name} title="Disconnect"
        onClick={() => run("confirm_disconnect", session.id)}><Power /></button>
    </div>
    {(host?.profile.proxy_jump || detail) && <div className="host-tags">
      {detail && <span className="tag tag-gray">{detail}</span>}
      {host?.profile.proxy_jump && <span className="tag tag-gray"><Network />Via {host.profile.proxy_jump}</span>}
    </div>}
  </article>;
}

export function ConnectionCard({ host, id, recent, onClick }: {
  host?: HostView; id: string; recent?: boolean; onClick: () => void;
}) {
  return <button className={"host-card compact connection-card " + (recent ? "recent" : "match")} onClick={onClick}>
    <span className="host-line">
      <span className="connect"><HostIdentity host={host} id={id} /></span>
      <ChevronRight aria-hidden="true" />
    </span>
    {host && <HostTags host={host} />}
  </button>;
}

export function HostCard({ host, session, run, more, compact, pinned }: {
  host: HostView; compact: boolean; session?: Session; run: Run; more: () => void; pinned: boolean;
}) {
  const { credential_key: id, profile } = host;
  const name = alias(host);
  const connect = () => run("connect", id);
  return <article className={compact ? "host-card compact" : "host-card"} aria-label={name}>
    <div className="host-line">
      <button className="connect" onClick={connect} aria-label={"Connect to " + name}>
        <HostIdentity host={host} id={id} pinned={pinned} />
      </button>
      {session && <button className="resume" onClick={() => run("session", session.id)}
        aria-label={`Resume ${name} · ${session.status}`}>
        <ResumeBadge status={session.status} />
      </button>}
      <button className="more" aria-label={"Actions for " + name} onClick={more}><EllipsisVertical /></button>
    </div>
    <HostTags host={host} />
    {!compact && <>
      {profile.proxy_jump && <p className="host-route">Via {profile.proxy_jump}</p>}
      {(profile.notes || profile.remote_path) && <div className="host-detail">
        {profile.notes && <span>{profile.notes}</span>}
        {profile.remote_path && <code><FolderClosed />{profile.remote_path}</code>}
      </div>}
      <div className="host-tools">
        <button className="open-shell" onClick={connect}><SquareTerminal />Terminal</button>
        {!profile.proxy_jump && <Probe id={id} />}
        {host.has_password && <button aria-label={"View password for " + name} onClick={() => run("reveal", id)}><Eye /></button>}
        <button aria-label={"Edit " + name} onClick={() => run("edit", id)}><Pencil /></button>
      </div>
    </>}
  </article>;
}

export function GlobalKeepalive({ defaults, run }: { defaults: MobileDashboard["defaults"]; run: Run }) {
  const { enabled, server_alive_interval, server_alive_count_max } = defaults;
  return <div className="global-keep">
    <button onClick={() => run("keepalive")} aria-label="Global keepalive settings">
      <HeartPulse />Global keepalive
      <span>{enabled ? `${server_alive_interval}s × ${server_alive_count_max}` : "Off"}</span><ChevronRight />
    </button>
    <button role="switch" aria-label="Global keepalive" aria-checked={enabled}
      onClick={() => run("set_keepalive", enabled ? "off" : "on")}><span /></button>
  </div>;
}

export function HostMenu({ host, run, close, pinned }: { host: HostView; run: Run; close: () => void; pinned: boolean }) {
  const action = (name: "edit" | "key" | "password" | "agent" | "interactive" | "confirm_delete" | "reveal" | "pin" | "unpin") => {
    close();
    run(name, host.credential_key);
  };
  const keep = host.effective_keepalive;
  return <Sheet title={alias(host)} close={close}>
    <p>{address(host.credential_key)}</p>
    <p>{host.has_password ? "Password · " + (host.credential_status === "saved" ? "unverified" : host.credential_status) : "No saved password"}
      {" · "}{keep.enabled ? `Keepalive ${keep.server_alive_interval}s × ${keep.server_alive_count_max}` : "Keepalive off"}</p>
    {host.profile.proxy_jump && <p>Jump via {host.profile.proxy_jump}</p>}
    {host.profile.identity_file && <p>SSH key · {host.profile.identity_file}</p>}
    {host.profile.certificate_file && <p>SSH user certificate attached</p>}
    {host.profile.notes && <p>{host.profile.notes}</p>}
    {host.profile.remote_path && <p>{host.profile.remote_path}</p>}
    {!host.profile.proxy_jump && <Probe id={host.credential_key} />}
    <button onClick={() => action("edit")}><Pencil />Edit Host</button>
    <button onClick={() => action(pinned ? "unpin" : "pin")}>
      {pinned ? <PinOff /> : <Pin />}{pinned ? "Unpin Host" : "Pin to Top"}
    </button>
    {host.profile.identity_file && <button onClick={() => action("password")}><KeyRound />Connect with password</button>}
    <button onClick={() => action("key")}><KeyRound />Connect with key</button>
    <button onClick={() => action("interactive")}><Terminal />Interactive login</button>
    <button onClick={() => action("agent")}><KeyRound />Forward SSH agent once</button>
    {host.has_password && <button onClick={() => action("reveal")}><Eye />View password</button>}
    <button className="danger" onClick={() => action("confirm_delete")}><Trash2 />Delete Host</button>
  </Sheet>;
}
