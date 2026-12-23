import { useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import { Activity, ArrowLeftRight, Lock, Eye, HeartPulse, KeyRound, Pencil, Plus, Settings, Terminal } from "lucide-react";
import { getDashboard, mobileAction, testHostConnection } from "../../../packages/api";
import type { HostView, MobileDashboard } from "../../../packages/types";
import { HostList } from "../../../packages/ui/HostList";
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
  return <button className="btn secondary" disabled={label === "Testing…"} onClick={test}>
    <Activity size={16} />{label}
  </button>;
}

function Mobile() {
  const [dashboard, setDashboard] = useState<MobileDashboard>();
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
    window.addEventListener("keeper-refresh", refresh);
    refresh();
    return () => {
      revision++;
      window.removeEventListener("keeper-refresh", refresh);
    };
  }, []);

  const run = (...args: Parameters<typeof mobileAction>) => {
    setError("");
    mobileAction(...args).catch(() => setError("Action failed. Refresh and try again."));
  };
  const actions = (host: HostView) => {
    const id = host.credential_key;
    return <div className="host-actions">
      <button className="icon-btn" aria-label="Edit" onClick={() => run("edit", id)}><Pencil size={18} /></button>
      {host.has_password &&
        <button className="icon-btn" aria-label="View password" onClick={() => run("reveal", id)}><Eye size={18} /></button>}
      {!host.profile.proxy_jump && <Probe id={id} />}
      <button className="btn secondary" onClick={() => run("key", id)}><KeyRound size={16} />Key</button>
      <button className="btn primary" onClick={() => run("connect", id)}><Terminal size={16} />Connect</button>
    </div>;
  };
  const retry = <button className="btn secondary" onClick={() => window.dispatchEvent(new Event("keeper-refresh"))}>Refresh</button>;
  if (!dashboard?.ready) return <div className="loading-screen">{error || "Loading hosts…"}{retry}</div>;
  return <main>
    <header>
      <div><strong>SSH Keeper</strong><h1>My Hosts</h1></div>
      <button className="icon-btn" aria-label="Settings" onClick={() => run("settings")}><Settings size={22} /></button>
      <button className="btn primary" onClick={() => run("add")}><Plus size={18} />Add Host</button>
    </header>
    <nav>
      <button className="btn secondary" onClick={() => run("keepalive")}>
        <HeartPulse size={17} />Keepalive · {dashboard.defaults.enabled ? `${dashboard.defaults.server_alive_interval}s` : "Off"}
      </button>
      <button className="btn secondary" onClick={() => run("config")}><ArrowLeftRight size={17} />SSH Config</button>
      <button className="btn secondary" onClick={() => run("backup")}><Lock size={16} />Backup</button>
    </nav>
    {error && <div role="alert">{error} {retry}</div>}
    {dashboard.sessions.length > 0 && <section>
      <h2>Active sessions · {dashboard.sessions.length}</h2>
      {dashboard.sessions.map((tab, index) =>
        <button key={tab.id} className="session btn secondary" onClick={() => run("session", tab.id)}>
          <Terminal size={16} />{index + 1} {tab.address}<span>{tab.status}</span>
        </button>)}
    </section>}
    {dashboard.status && <div className="muted" role="status">{dashboard.status}</div>}
    <HostList hosts={dashboard.hosts} locale="en" savedLabel="Saved · Device lock" onQuery={setQuery} query={query}
      hostId={h => h.credential_key} actions={actions} />
  </main>;
}

createRoot(document.getElementById("root")!).render(<Mobile />);
