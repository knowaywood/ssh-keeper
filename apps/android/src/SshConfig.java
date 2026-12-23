package io.sshkeeper.mobile;

import java.util.*;

// A deliberately small, declarative subset. Never execute commands from a file.
final class SshConfig {
    static final class Entry {
        String alias, host, user, jump;
        int port = 22, interval = -1, misses = -1;
        boolean unsupported;
        String id() { return user + "@" + host + ":" + port; }
        boolean valid() {
            return !unsupported && host.matches("[A-Za-z0-9._:][A-Za-z0-9._:-]*")
                && user != null && user.matches("[A-Za-z0-9_][A-Za-z0-9._$-]*")
                && port > 0 && port <= 65535 && interval >= -1 && interval <= 86400
                && misses >= -1 && misses <= 1000;
        }
        String render(Set<String> names, Map<String, String> aliases) {
            if (!valid() || interval < 0 || misses < 0) throw new IllegalArgumentException("Cannot safely export " + id());
            String base = alias.matches("[A-Za-z0-9_][A-Za-z0-9._:-]*") ? alias : "ssh-" + user;
            String name = base;
            for (int n = 2; !names.add(name.toLowerCase(Locale.ROOT)); n++) name = base + "-" + n;
            aliases.put(id(), name);
            if (jump != null && (!aliases.containsKey(jump) || jump.equals(id())))
                throw new IllegalArgumentException("Jump host is missing or requires another hop");
            return "Host " + name + "\n    HostName " + host + "\n    User " + user
                + "\n    Port " + port + "\n    ServerAliveInterval " + interval
                + "\n    ServerAliveCountMax " + misses + "\n"
                + (jump == null ? "" : "    ProxyJump " + aliases.get(jump) + "\n") + "\n";
        }
    }
    static String export(List<Entry> hosts) {
        StringBuilder text = new StringBuilder();
        Set<String> names = new HashSet<>();
        Map<String, String> aliases = new HashMap<>();
        for (Entry e : hosts) if (e.jump == null) text.append(e.render(names, aliases));
        Set<String> direct = new HashSet<>(aliases.keySet());
        for (Entry e : hosts) if (e.jump != null) {
            if (!direct.contains(e.jump)) throw new IllegalArgumentException("Check jump host " + e.jump);
            text.append(e.render(names, aliases));
        }
        return text.toString();
    }

    final Map<String, Entry> entries = new LinkedHashMap<>();
    int skipped;
    SshConfig(String text) {
        List<Entry> block = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<String, Entry> direct = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> ambiguous = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        boolean indirect = false;
        for (String raw : (text + "\nHost").split("\n")) {
            String line = raw.split("#", 2)[0].trim();
            if (line.isEmpty()) continue;
            String[] pair = line.split("[\\s=]+", 2);
            String key = pair[0].toLowerCase(Locale.ROOT);
            String value = pair.length == 2 ? pair[1].trim() : "";
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
                value = value.substring(1, value.length() - 1);
            if (key.equals("include") || key.equals("match"))
                throw new IllegalArgumentException("Expand Include and Match before importing individual Host blocks");
            if (key.equals("host")) {
                for (Entry e : block) {
                    if (!e.valid() || entries.putIfAbsent(e.id(), e) != null) skipped++;
                    if (!e.valid() || e.jump != null || direct.putIfAbsent(e.alias, e) != null)
                        ambiguous.add(e.alias);
                }
                block.clear();
                seen.clear();
                if (value.isEmpty()) continue;
                for (String name : value.split("\\s+")) {
                    if (!name.matches("[A-Za-z0-9_][A-Za-z0-9._:-]*")) { skipped++; continue; }
                    Entry e = new Entry();
                    e.alias = name;
                    e.host = name.toLowerCase(Locale.ROOT);
                    block.add(e);
                }
                continue;
            }
            if (!seen.add(key)) continue;
            if ((key.equals("proxyjump") || key.equals("proxycommand")) && !value.equalsIgnoreCase("none")) {
                if (block.isEmpty()) indirect = true;
                for (Entry e : block) {
                    if (key.equals("proxyjump")) e.jump = value;
                    else e.unsupported = true;
                }
            }
            for (Entry e : block) {
                try {
                    if (key.startsWith("serveralive") && !value.matches("[0-9]+")) e.unsupported = true;
                    switch (key) {
                        case "hostname": e.host = value.toLowerCase(Locale.ROOT); break;
                        case "user": e.user = value; break;
                        case "port": e.port = Integer.parseInt(value); break;
                        case "serveraliveinterval": e.interval = Integer.parseInt(value); break;
                        case "serveralivecountmax": e.misses = Integer.parseInt(value); break;
                    }
                } catch (NumberFormatException ex) { e.unsupported = true; }
            }
        }
        // Resolve only explicit, unambiguous, single-hop aliases after parsing
        // the whole file. Never turn an unsupported jump into a direct login.
        for (Iterator<Entry> it = entries.values().iterator(); it.hasNext();) {
            Entry e = it.next();
            if (e.jump == null) continue;
            Entry gateway = direct.get(e.jump);
            if (gateway == null || ambiguous.contains(e.jump) || entries.get(gateway.id()) != gateway) {
                it.remove();
                skipped++;
            } else e.jump = gateway.id();
        }
        if (indirect) throw new IllegalArgumentException("Separate global proxy settings from direct hosts");
    }
}
