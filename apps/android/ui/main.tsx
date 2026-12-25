import { useEffect, useRef, useState } from "react";
import { createRoot } from "react-dom/client";
import { Activity, ArrowDownToLine, ArrowLeft, ArrowUpFromLine, ArrowDownAZ, ArrowUpZA,
  CheckCircle2, ChevronRight, CirclePause, EllipsisVertical, Eye, FolderClosed, KeyRound, Pencil,
  Plus, Search, Server, Settings, SquareTerminal, Terminal, Trash2, X } from "lucide-react";
import { getDashboard, mobileAction, testHostConnection } from "../../../packages/api";
import type { HostView, MobileDashboard } from "../../../packages/types";

import "../../../packages/ui/shared.css";
import "./mobile.css";

function Probe({ id }: { id: string }) {
  const [label, setLabel] = useState("TCP Test");
  const test = async () => {
    setLabel("Testing…");
    try {
      const result = await testHostConnection(id);
      setLabel(result.reachable ? `${result.latency_ms} ms` : "Unreachable");
    } catch {
      setLabel("Test failed");
    }
  };
  return <button className="probe" disabled={label === "Testing…"} onClick={test}>
    <Activity size={16} />{label}
  </button>;
}

type Page = "hosts" | "connections" | "settings";
type Run = (...args: Parameters<typeof mobileAction>) => void;
const address = (id: string) => id.replace(/#\d+$/, "");
const alias = (h: HostView) => h.profile.alias || h.profile.hostname;
const matches = (h: HostView, text: string) =>
  [alias(h), h.credential_key, h.profile.notes, h.profile.proxy_jump]
    .some(value => value?.toLowerCase().includes(text.trim().toLowerCase()));

function HostMenu({ host, run, close }: { host: HostView; run: Run; close: () => void }) {
  const ref = useRef<HTMLDialogElement>(null);
  useEffect(() => { ref.current?.showModal(); }, []);
  const action = (name: "edit" | "key" | "password" | "agent" | "interactive" | "confirm_delete" | "reveal") => {
    close();
    run(name, host.credential_key);
  };
  const keep = host.effective_keepalive;
  return <dialog ref={ref} aria-label="Host actions" onCancel={close}
    onClick={e => { if (e.target === ref.current) close(); }}>
    <section>
      <div className="line"><h2>{alias(host)}</h2><button aria-label="Close" onClick={close}><X /></button></div>
      <p>{address(host.credential_key)}</p>
      <p>{host.has_password ? "Password · " + (host.credential_status === "saved" ? "unverified" : host.credential_status) : "No saved password"}
        {" · "}{keep.enabled ? `Keepalive ${keep.server_alive_interval}s × ${keep.server_alive_count_max}` : "Keepalive off"}</p>
      {host.profile.proxy_jump && <p>Jump via {host.profile.proxy_jump}</p>}
      {host.profile.identity_file && <p>SSH key · {host.profile.identity_file}</p>}
      {host.profile.certificate_file && <p>SSH user certificate attached</p>}
      {host.profile.notes && <p>{host.profile.notes}</p>}
      {host.profile.remote_path && <p>{host.profile.remote_path}</p>}
      <button onClick={() => action("edit")}><Pencil />Edit Host</button>
      {!host.profile.proxy_jump && <Probe id={host.credential_key} />}
      {host.profile.identity_file && <button onClick={() => action("password")}><KeyRound />Connect with password</button>}
      <button onClick={() => action("key")}><KeyRound />Connect with key</button>
      <button onClick={() => action("interactive")}><Terminal />Interactive login</button>
      <button onClick={() => action("agent")}><KeyRound />Forward SSH agent once</button>
      {host.has_password && <button onClick={() => action("reveal")}><Eye />View password</button>}
      <button className="danger" onClick={() => action("confirm_delete")}><Trash2 />Delete Host</button>
    </section>
  </dialog>;
}

function HostIcon({ jump = false }: {jump?: boolean}) {
  return <span className={"machine" + (jump ? " jump" : "")}><Terminal size={21} strokeWidth={2.6} /></span>;
}

function AppUpdates({ dashboard, run }: {dashboard: MobileDashboard; run: Run}) {
  const { update, sessions } = dashboard;
  const { phase } = update;
  const available = phase === "available" || phase === "download_failed";
  const downloading = phase === "downloading";
  const ready = phase === "ready";
  return <section className="setting-group updates" id="updates">
    <h2>About</h2>
    <div className="setting"><span>SSH Keeper<small>Version {update.installed}</small></span></div>
    <button className="setting" disabled={phase === "checking" || phase === "preview" || (ready && sessions.length > 0)}
      onClick={() => run(ready ? "install_update" : downloading ? "cancel_update" : available ? "download_update" : "check_update")}>
      <span><span>{ready ? "Install Update" : downloading ? "Cancel Download" : available ? "Download v" + update.latest : "Check for Updates"}</span>
      <small role="status">{{
        idle: "Latest stable release", checking: "Checking…", current: "Up to date",
        available: "New version available", check_failed: "Could not check for updates. Tap to retry.",
        downloading: "Downloading " + update.progress + "%", ready: sessions.length ? "Disconnect active sessions first" : "Verified v" + update.latest + " · Confirm in Android",
        download_failed: "Download or verification failed. Tap to retry.", preview: "Install the stable app separately from this preview."
      }[phase]}</small></span><ChevronRight />
    </button>
    {downloading && <progress value={update.progress} max="100" />}
  </section>;
}

function Mobile() {
  const [page, setPage] = useState<Page>("hosts");
  const [dashboard, setDashboard] = useState<MobileDashboard>();
  const [menu, setMenu] = useState<string>();
  const [filter, setFilter] = useState("");
  const [descending, setDescending] = useState(() => localStorage.getItem("sort") === "desc");
  const [searching, setSearching] = useState(false);
  const [quick, setQuick] = useState("");
  const [error, setError] = useState("");
  const [query, setQuery] = useState("");
  useEffect(() => {
    let revision = 0;
    const refresh = async () => {
      const request = ++revision;
      try {
        const next = await getDashboard<MobileDashboard>();
        if (request !== revision) return;
        document.documentElement.dataset.theme = next.theme;
        setDashboard(next);
        setError("");
      } catch {
        if (request === revision) setError("Could not load hosts");
      }
    };
    const showHosts = () => setPage("hosts");
    window.addEventListener("keeper-hosts", showHosts);
    window.addEventListener("keeper-refresh", refresh);
    refresh();
    return () => {
      revision++;
      window.removeEventListener("keeper-hosts", showHosts);
      window.removeEventListener("keeper-refresh", refresh);
    };
  }, []);

  useEffect(() => {
    if (dashboard?.ready && dashboard.update.phase === "idle") {
      mobileAction("check_update").catch(() => setError("Could not start update check."));
    }
  }, [dashboard?.ready, dashboard?.update.phase]);

  useEffect(() => {
    const back = (event: Event) => {
      if (menu) setMenu(undefined);
      else if (page === "settings" && document.querySelector("details[open]"))
        document.querySelectorAll("details[open]").forEach(d => d.removeAttribute("open"));
      else if (page === "connections" && quick) setQuick("");
      else if (page !== "hosts") setPage("hosts");
      else if (searching) { setSearching(false); setQuery(""); }
      else if (filter) setFilter("");
      else return;
      event.preventDefault();
    };
    window.addEventListener("keeper-back", back);
    return () => window.removeEventListener("keeper-back", back);
  }, [page, menu, filter, searching, quick]);

  const run = (...args: Parameters<typeof mobileAction>) => {
    setError("");
    mobileAction(...args).catch(() => setError("Action failed. Refresh and try again."));
  };
  const navigate = (next: Page) => {
    setPage(next);
    setError("");
    window.scrollTo(0, 0);
  };
  if (!dashboard?.ready) return <div className="loading-screen">{error || "Loading hosts…"}
    <button onClick={() => window.dispatchEvent(new Event("keeper-refresh"))}>Refresh</button></div>;

  const { defaults, sessions, groups, hosts, update } = dashboard;
  const updateBadge = ["available", "downloading", "ready", "download_failed"].includes(update.phase);
  const keep = defaults.enabled ? defaults.server_alive_interval + "s × " + defaults.server_alive_count_max : "Off";
  const selected = hosts.find(h => h.credential_key === menu);
  const counts = new Map<string, number>();
  for (const group of Object.values(groups)) counts.set(group, (counts.get(group) || 0) + 1);
  const group = counts.has(filter) ? filter : "";
  const sorted = hosts.filter(h => (!group || groups[h.credential_key] === group) &&
    (matches(h, query) || groups[h.credential_key]?.toLowerCase().includes(query.trim().toLowerCase())))
    .sort((a,b) => (descending ? -1 : 1) * alias(a).localeCompare(alias(b), undefined, {numeric:true}));
  const byId = new Map(hosts.map(host => [host.credential_key, host]));
  const recent = dashboard.recent.filter(item => item.temporary || byId.has(item.account));
  const destination = quick.trim().replace(/^ssh\s+/, "");
  const results = hosts.filter(h => matches(h, destination));
  const connect = () => {
    const target = quick.trim();
    if (!target) return;
    const exact = results.filter(h => [alias(h), address(h.credential_key)].includes(destination));
    if (exact.length === 1) run("connect", exact[0].credential_key);
    else if (exact.length > 1) setError("Several hosts match. Choose an account below.");
    else if (target.includes("@") || destination.startsWith("-J ")) run("quick", target);
    else if (results.length === 1) run("connect", results[0].credential_key);
    else setError("Choose a host or enter ssh user@host -p 22.");
  };
  const setting = (label: string, value: string, action: Parameters<Run>[0]) =>
    <button className="setting" onClick={() => run(action)}><span>{label}<small>{value}</small></span><ChevronRight /></button>;
  const showHosts = () => { setFilter(""); setSearching(false); setQuery(""); navigate("hosts"); };
  return <main className={page}>
    {error && <div role="alert">{error}<button aria-label="Dismiss" onClick={() => setError("")}><X /></button></div>}
    {page === "hosts" && <>
      <header className="host-header">
        {group && <button className="back" aria-label="All hosts" onClick={showHosts}><ArrowLeft /><span>Hosts</span></button>}
        <h1>{group || "Hosts"}</h1>
        <div>
          <button aria-label="Search hosts" onClick={() => { setSearching(!searching); setQuery(""); }}>{searching ? <X /> : <Search />}</button>
          <button aria-label="Reverse sort" onClick={() => { localStorage.setItem("sort", descending ? "asc" : "desc"); setDescending(!descending); }}>{descending ? <ArrowUpZA /> : <ArrowDownAZ />}</button>
        </div>
      </header>
      {searching && <input autoFocus className="search" type="search" aria-label="Search hosts" placeholder="Alias, address, user or notes" value={query}
        onChange={e => setQuery(e.target.value)} />}
      {dashboard.status && <p className="notice" role="status">{dashboard.status}</p>}
      {!group && counts.size > 0 && !query && <section>
        <div className="section-title">Groups</div>
        {[...counts].sort(([a],[b]) => a.localeCompare(b)).map(([name,count]) =>
          <button className="group tile" key={name} onClick={() => setFilter(name)}>
            <span className="machine folder"><FolderClosed /></span><span className="copy">{name}<small>{count} {count === 1 ? "host" : "hosts"}</small></span><ChevronRight />
          </button>)}
      </section>}
      <div className="section-title"><span>{query ? "Results" : group ? "Hosts" : "All hosts"}</span><span className="count">{sorted.length}</span></div>
      {sorted.map(h => {
        const id = h.credential_key;
        return <div className="host-card tile" key={id}>
          <button className="connect" onClick={() => run("connect", id)}>
            <HostIcon jump={!!h.profile.proxy_jump} />
            <span className="copy"><span className="alias">{alias(h)}</span><small>{address(id)}</small></span>
            {h.profile.identity_file && <span aria-label="Saved SSH key" className="status verified"><KeyRound /></span>}
            {h.has_password && <span aria-label={"Password " + h.credential_status} className={"status " + h.credential_status}>
              {h.credential_status === "verified" ? <CheckCircle2 /> : h.credential_status === "paused" ? <CirclePause /> : <KeyRound />}
            </span>}
          </button>
          <button className="more" aria-label={"Actions for " + alias(h)} onClick={() => setMenu(id)}><EllipsisVertical /></button>
        </div>;
      })}
      {!sorted.length && <p className="notice">{hosts.length ? "No matching hosts" : "Tap + to add a host, or import a backup in Settings."}</p>}
      <button className="fab" aria-label="Add Host" onClick={() => run("add", group)}><Plus /></button>
      {selected && <HostMenu host={selected} run={run} close={() => setMenu(undefined)} />}
    </>}
    {page === "connections" && <>
      <header><h1>Connections</h1></header>
      <form className="quick" onSubmit={e => { e.preventDefault(); connect(); }}>
        <input type="search" aria-label="Quick connection" autoCapitalize="none" autoCorrect="off" spellCheck={false}
          placeholder="Search or ssh user@host -p 22" value={quick} onChange={e => { setQuick(e.target.value); setError(""); }} />
        <button disabled={!quick.trim()}>Connect</button>
      </form>
      {dashboard.status && <p role="status" className="notice">{dashboard.status}</p>}
      {quick.trim() && results.length > 0 && <section className="block">
        <h2>Matching hosts</h2>
        {results.map(h => <button className="tile" key={h.credential_key} onClick={() => run("connect", h.credential_key)}>
          <HostIcon /><span className="copy">{alias(h)}<small>{address(h.credential_key)}</small></span></button>)}
      </section>}
      {sessions.length > 0 && <section className="block">
        <h2>Active sessions</h2>
        {sessions.map(tab => <button key={tab.id} className="session tile" onClick={() => run("session", tab.id)}>
          {dashboard.previews && tab.preview ? <img alt="" src={"data:image/jpeg;base64," + tab.preview} /> : <span className="machine live"><SquareTerminal /></span>}
          <span className="copy">{byId.get(tab.address)?.profile.alias || tab.address}<small>{byId.has(tab.address) && address(tab.address) + " · "}{tab.status}</small></span><ChevronRight />
        </button>)}
      </section>}
      {!quick.trim() && <section className="block">
        <div className="line"><h2>Recent connections</h2>
          {!!recent.length && <button onClick={() => run("clear_recent")}>Clear</button>}</div>
        <p>{recent.length ? "Tap a host to reconnect." : "Your last five successful connections will appear here."}</p>
        {recent.map(({account}) => {
          const host = byId.get(account);
          const endpoint = address(account);
          const port = endpoint.lastIndexOf(":");
          const command = "ssh " + endpoint.slice(0,port) + " -p " + endpoint.slice(port+1);
          return <button className="tile recent" key={account}
            onClick={() => host ? run("connect", account) : run("quick", command)}>
            <HostIcon jump={!!host?.profile.proxy_jump} />
            <span className="copy">{host ? alias(host) : endpoint.slice(0,port)}<small>{command}</small></span>
          </button>;
        })}
      </section>}
      <section className="block">
        <h2>Ways to connect</h2>
        <p>Enter an SSH address above, choose a saved host or add a new one.</p>
        <button className="setting" onClick={showHosts}><span>Browse hosts</span><ChevronRight /></button>
        <button className="setting" onClick={() => run("add")}><span>New SSH host</span><Plus /></button>
      </section>
    </>}
    {page === "settings" && <>
      <section className="setting-group">
        <h2>General</h2>
        {updateBadge && <button className="setting accent" onClick={() => document.getElementById("updates")?.scrollIntoView()}>
          <span>App update<small>Version {update.latest}</small></span><ChevronRight /></button>}
        {setting("Appearance", ["Dark","Light","System"][dashboard.appearance], "appearance")}
        {setting("Global keepalive", keep, "keepalive")}
      </section>
      <section className="setting-group preferences">
        <h2>Backup &amp; configuration</h2>
        <details><summary>Backup &amp; Restore<ChevronRight /></summary>
          <p>Import a desktop .sshk or back up hosts, passwords, SSH keys and settings. Keep the recovery code separately.</p>
          <button onClick={() => run("backup_import")}><ArrowDownToLine />Import Backup</button>
          <button disabled={!hosts.length} onClick={() => run("backup_export")}><ArrowUpFromLine />Export Backup</button>
        </details>
        {setting("Saved SSH keys", "View linked hosts or remove unused keys", "manage_keys")}
        <details><summary>SSH Config<ChevronRight /></summary>
          <p>Transfer OpenSSH aliases, jump routes and key paths. Use a backup for passwords and private keys.</p>
          <button onClick={() => run("config_import")}><ArrowDownToLine />Import Config</button>
          <button onClick={() => run("config_folder")}><FolderClosed />Import folder with Includes</button>
          <button onClick={() => run("config_archive")}><ArrowDownToLine />Read archived desktop config</button>
          <button onClick={() => run("config_export")}><ArrowUpFromLine />Export Config</button>
        </details>
      </section>
      <section className="setting-group">
        <h2>Terminal</h2>
        {setting("Font size", [11,13,15,17][dashboard.font] + " px · Monospace", "font")}
        {setting("Terminal type", dashboard.terminal_type, "term")}
        {setting("Customize keyboard", dashboard.shortcuts + " shortcuts", "shortcuts")}
        {setting("Terminal scrollback", dashboard.buffer + " lines", "buffer")}
        {setting("Session previews", dashboard.previews ? "On · In memory only" : "Off", "previews")}
      </section>
      <AppUpdates dashboard={dashboard} run={run} />
    </>}
    <nav aria-label="Main">
      <button aria-pressed={page === "hosts"} onClick={() => navigate("hosts")}><span><Server /></span>Hosts</button>
      <button aria-pressed={page === "connections"} onClick={() => navigate("connections")}>
        <span><SquareTerminal />{!!sessions.length && <i aria-label={sessions.length + " active"} data-count={sessions.length} />}</span>Connections
      </button>
      <button aria-pressed={page === "settings"} onClick={() => navigate("settings")}>
        <span><Settings />{updateBadge && <i aria-label="Update available" />}</span>Settings
      </button>
    </nav>
  </main>;
}

createRoot(document.getElementById("root")!).render(<Mobile />);
