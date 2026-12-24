import { useMemo, type ReactNode } from "react";
import { HeartPulse, KeyRound, Search, Server } from "lucide-react";
import type { HostView } from "../types";

interface Props {
  hosts: HostView[];
  query: string;
  onQuery: (value: string) => void;
  locale: "zh" | "en";
  savedLabel?: string;
  hostId: (item: HostView) => string;
  actions: (item: HostView) => ReactNode;
}

const labels = {
  zh: {
    search: "搜索名称、地址、用户名或备注", empty: "没有匹配的主机",
    start: "添加第一台服务器", hint: "输入地址和用户名，或从 SSH 配置文件导入。支持同一台服务器的多个账号。",
    saved: "已保存 · 未验证", verified: "已保存 · 已验证", missing: "连接时输入密码", paused: "自动填充已暂停",
    vault_error: "凭据库不可用", status_error: "无法读取自动填充状态",
    off: "保活关闭", jump: "经",
  },
  en: {
    search: "Search alias, IP, username, or notes...", empty: "No matching hosts",
    start: "Add your first host", hint: 'Click "Add Host" to create a new entry, or import your existing SSH hosts.',
    saved: "Saved · Unverified", verified: "Saved · Verified", missing: "No Password", paused: "Autofill paused",
    vault_error: "Vault unavailable", status_error: "Cannot read autofill status",
    off: "Keepalive Off", jump: "Jump",
  },
};

export function HostList({ hosts, query, onQuery, locale, savedLabel, hostId, actions }: Props) {
  const text = labels[locale];
  const filtered = useMemo(() => {
    const q = query.trim().toLowerCase();
    return q ? hosts.filter(({ profile, credential_key }) =>
      [profile.alias, credential_key, profile.notes].some(v => v?.toLowerCase().includes(q))
    ) : hosts;
  }, [hosts, query]);

  return <>
    <div className="search-bar">
      <Search size={16} className="muted" />
      <input type="search" placeholder={text.search} aria-label={text.search} value={query}
        onChange={e => onQuery(e.target.value)} />
    </div>
    {!filtered.length ? (
      <div className="empty-state">
        <Server size={36} className="muted" />
        <h3>{hosts.length ? text.empty : text.start}</h3>
        {!hosts.length && <p className="muted">{text.hint}</p>}
      </div>
    ) : (
      <div className="host-list">
        {filtered.map(item => {
          const { profile: h, credential_status: status, effective_keepalive: keep } = item;
          const tone = status === "saved" || status === "verified" ? "green" : status === "missing" ? "gray" : "error";
          return <div key={hostId(item)} className="host-card">
            <div className="host-info">
              <div className="host-title-row">
                <span className="host-alias">{h.alias}</span>
                <span className={`tag tag-${tone}`} title={locale === "en" && !savedLabel && status === "saved"
                  ? "Connect through SSH Keeper using this saved password. TCP checks and SSH key logins do not verify passwords."
                  : undefined}><KeyRound size={12} />{status === "saved" && savedLabel ? savedLabel : text[status]}</span>
                <span className={`tag tag-${keep.enabled ? "blue" : "gray"}`}>
                  <HeartPulse size={12} />
                  {keep.enabled ? `${keep.server_alive_interval}s × ${keep.server_alive_count_max}` : text.off}
                </span>
                {h.proxy_jump && <span className="tag tag-gray">{text.jump} {h.proxy_jump}</span>}
              </div>
              <div className="host-target">{item.credential_key}</div>
              {status === "vault_error" && locale === "en" &&
                <p className="muted">Unlock the system keyring or restore the matching vault.key and vault.enc from backup, then refresh.</p>}
              {(h.notes || h.remote_path) && <div className="host-meta">
                {h.notes && <span>{h.notes}</span>}
                {h.remote_path && <span className="code-pill">{h.remote_path}</span>}
              </div>}
            </div>
            {actions(item)}
          </div>;
        })}
      </div>
    )}
  </>;
}
