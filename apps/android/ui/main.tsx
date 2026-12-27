import { useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import { ArrowDownToLine, ArrowUpFromLine, ArrowDownAZ, ArrowUpZA, Archive, Check, ChevronRight,
  FolderClosed, LayoutList, List, Plus, Search, Server, Settings, SlidersHorizontal, SquareTerminal,
  X } from "lucide-react";
import { getDashboard, mobileAction } from "../../../packages/api";
import { address, alias, BackupActions, ConnectionCard, GlobalKeepalive, HostCard, HostMenu, SessionCard, Sheet, type Run } from "./Hosts";
import type { HostView, MobileDashboard } from "../../../packages/types";

import "../../../packages/ui/shared.css";
import "./mobile.css";

type Page = "hosts" | "connections" | "settings";
const matches = (h: HostView, text: string) =>
  [alias(h), h.credential_key, h.profile.notes, h.profile.proxy_jump, h.profile.remote_path, h.profile.identity_file]
    .some(value => value?.toLowerCase().includes(text.trim().toLowerCase()));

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
  const [compact, setCompact] = useState(() => localStorage.getItem("host-layout") === "compact");
  const [sheet, setSheet] = useState<"backup" | "options">();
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
      if (sheet) setSheet(undefined);
      else if (menu) setMenu(undefined);
      else if (page === "settings" && document.querySelector("details[open]"))
        document.querySelectorAll("details[open]").forEach(d => d.removeAttribute("open"));
      else if (page === "connections" && quick) setQuick("");
      else if (page !== "hosts") setPage("hosts");
      else if (query) setQuery("");
      else if (filter) setFilter("");
      else return;
      event.preventDefault();
    };
    window.addEventListener("keeper-back", back);
    return () => window.removeEventListener("keeper-back", back);
  }, [page, menu, filter, query, quick, sheet]);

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

  const { defaults, sessions, groups, hosts, update, retry } = dashboard;
  const updateBadge = ["available", "downloading", "ready", "download_failed"].includes(update.phase);
  const keep = defaults.enabled ? defaults.server_alive_interval + "s × " + defaults.server_alive_count_max : "Off";
  const selected = hosts.find(h => h.credential_key === menu);
  const counts = new Map<string, number>();
  for (const group of Object.values(groups)) counts.set(group, (counts.get(group) || 0) + 1);
  const group = counts.has(filter) ? filter : "";
  const pinned = new Set(dashboard.pinned);
  const notice = dashboard.status && <div className="notice" role="status">
    <span>{dashboard.status}</span>
    {retry && <button onClick={() => run("reconnect", retry)}>Reconnect</button>}
  </div>;
  const sorted = hosts.filter(h => (!group || groups[h.credential_key] === group) &&
    (matches(h, query) || groups[h.credential_key]?.toLowerCase().includes(query.trim().toLowerCase())))
    .sort((a,b) => Number(pinned.has(b.credential_key)) - Number(pinned.has(a.credential_key)) ||
      (descending ? -1 : 1) * alias(a).localeCompare(alias(b), undefined, {numeric:true}));
  const sessionByHost = new Map(sessions.map(tab => [tab.address, tab]));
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
  const showHosts = () => { setFilter(""); setQuery(""); navigate("hosts"); };
  return <main className={page}>
    {error && <div role="alert">{error}<button aria-label="Dismiss" onClick={() => setError("")}><X /></button></div>}
    {page === "hosts" && <>
      <header className="host-header">
        <h1>Hosts</h1>
        <button className="backup" aria-label="Backup & Restore" onClick={() => setSheet("backup")}><Archive />Backup</button>
        <button className="add-host" aria-label="Add Host" onClick={() => run("add", group)}><Plus />Add Host</button>
      </header>
      <GlobalKeepalive defaults={defaults} run={run} />
      <div className="host-search">
        <label><Search />
          <input type="search" aria-label="Search hosts" placeholder={group ? "Search in " + group : "Search hosts or notes"}
            autoCapitalize="none" autoCorrect="off" spellCheck={false} value={query} onChange={e => setQuery(e.target.value)} />
        </label>
        <button className={group ? "filtered" : ""} aria-label="Host list options" aria-haspopup="dialog"
          onClick={() => setSheet("options")}><SlidersHorizontal /></button>
      </div>
      {sheet === "options" && <Sheet title="Host list options" close={() => setSheet(undefined)}>
        <button aria-label="Reverse sort" onClick={() => {
          localStorage.setItem("sort", descending ? "asc" : "desc");
          setDescending(!descending);
          setSheet(undefined);
        }}>
          {descending ? <ArrowDownAZ /> : <ArrowUpZA />}
          {descending ? "Sort A to Z" : "Sort Z to A"}
        </button>
        <button className="layout-toggle" onClick={() => {
          localStorage.setItem("host-layout", compact ? "full" : "compact");
          setCompact(!compact);
          setSheet(undefined);
        }}>
          {compact ? <LayoutList /> : <List />}
          {compact ? "Show detailed cards" : "Show compact list"}
        </button>
        {counts.size > 0 && <div className="group-options" role="group" aria-label="Filter by group">
          <p>Filter by group</p>
          <button aria-pressed={!group} onClick={() => { setFilter(""); setSheet(undefined); }}>
            <Server />All hosts {!group && <Check />}
          </button>
          {[...counts].sort(([a],[b]) => a.localeCompare(b)).map(([name,count]) =>
            <button className="group" key={name} aria-pressed={group === name}
              onClick={() => { setFilter(name); setSheet(undefined); }}>
              <FolderClosed /><span>{name}</span><small>{count}</small>{group === name && <Check />}
            </button>)}
        </div>}
      </Sheet>}
      {notice}
      {query && !!sorted.length && <p className="result-count">{sorted.length} of {hosts.length} hosts{group && " · " + group}</p>}
      {sorted.map(h => <HostCard key={h.credential_key} host={h} compact={compact} run={run} session={sessionByHost.get(h.credential_key)}
        pinned={pinned.has(h.credential_key)} more={() => setMenu(h.credential_key)} />)}
      {!sorted.length && <div className="empty-hosts">
        <Server /><h2>{hosts.length ? "No matching hosts" : "Add your first host"}</h2>
        {hosts.length ? <button onClick={showHosts}>Clear filters</button> :
          <><p>Add a host above or bring your connections over from another device.</p>
            <button onClick={() => run("backup_import")}><ArrowDownToLine />Import Backup</button>
            <button onClick={() => run("config_import")}><FolderClosed />Import SSH Config</button></>}
      </div>}
      {sheet === "backup" && <Sheet title="Backup & Restore" close={() => setSheet(undefined)}>
        <BackupActions empty={!hosts.length} run={action => { setSheet(undefined); run(action); }} />
      </Sheet>}
      {selected && <HostMenu host={selected} run={run} pinned={pinned.has(selected.credential_key)} close={() => setMenu(undefined)} />}
    </>}
    {page === "connections" && <>
      <header className="host-header"><h1>Connections</h1></header>
      <form className="quick host-search" onSubmit={e => { e.preventDefault(); connect(); }}>
        <label><Search />
          <input type="search" aria-label="Quick connection" autoCapitalize="none" autoCorrect="off" spellCheck={false}
            placeholder="Search or ssh user@host" value={quick} onChange={e => { setQuick(e.target.value); setError(""); }} />
        </label>
        <button disabled={!quick.trim()}>Connect</button>
      </form>
      {notice}
      {quick.trim() && results.length > 0 && <section className="block">
        <h2>Matching hosts</h2>
        {results.map(h => <ConnectionCard key={h.credential_key} id={h.credential_key} host={h}
          onClick={() => run("connect", h.credential_key)} />)}
      </section>}
      {sessions.length > 0 && <section className="block">
        <h2>Active sessions</h2>
        {sessions.map(tab => <SessionCard key={tab.id} host={byId.get(tab.address)}
          session={tab} previews={dashboard.previews} run={run} />)}
      </section>}
      {!quick.trim() && <section className="block">
        <div className="line"><h2>Recent connections</h2>
          {!!recent.length && <button onClick={() => run("clear_recent")}>Clear</button>}</div>
        {!recent.length && <p>Your last five successful connections will appear here.</p>}
        {recent.map(({account}) => {
          const host = byId.get(account);
          const endpoint = address(account);
          const port = endpoint.lastIndexOf(":");
          const command = "ssh " + endpoint.slice(0,port) + " -p " + endpoint.slice(port+1);
          return <ConnectionCard key={account} id={account} host={host} recent
            onClick={() => host ? run("connect", account) : run("quick", command)} />;
        })}
      </section>}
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
          <BackupActions run={run} empty={!hosts.length} />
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
        {setting("Font size", dashboard.font + " px", "font")}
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
