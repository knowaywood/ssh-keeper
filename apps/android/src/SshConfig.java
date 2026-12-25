package io.sshkeeper.mobile;

import java.util.*;
import java.util.regex.Pattern;

// Declarative configuration only. Never run a command or resolve a path on the phone.
final class SshConfig {
    private static final String ALIAS = "[\\p{L}\\p{N}_][\\p{L}\\p{N}._:@-]*";
    static boolean safePath(String path) {
        return !path.isEmpty() && !path.matches("(?s).*[\\p{Cntrl}\"].*");
    }

    static String translate(String route, Map<String, String> names) {
        List<String> out = new ArrayList<>();
        for (String hop : route.split(",", -1)) {
            String mapped = names.get(hop.trim());
            if (mapped == null || mapped.isEmpty()) throw new IllegalArgumentException("Missing or ambiguous jump host");
            out.add(mapped);
        }
        return String.join(",", out);
    }

    // OpenSSH accepts [user@]alias[:port]. Never apply a saved identity to a
    // different username or port supplied in an imported route.
    static String resolveRoute(String route, Map<String, String> names) {
        List<String> hops = new ArrayList<>();
        for (String raw : route.split(",", -1)) {
            String hop = raw.trim();
            if (hop.startsWith("ssh://")) hop = hop.substring(6);
            String id = names.get(hop);
            if (id == null) {
                java.util.regex.Matcher parts = Pattern.compile("(?:([^@,\\s]+)@)?([^@:,\\s]+)(?::([0-9]{1,5}))?").matcher(hop);
                if (!parts.matches()) throw new IllegalArgumentException("Invalid jump host");
                id = names.get(parts.group(2));
                if (id != null && ((parts.group(1) != null && !id.startsWith(parts.group(1) + "@"))
                        || (parts.group(3) != null && !id.replaceFirst("#[0-9]+$", "").endsWith(":" + parts.group(3)))))
                    throw new IllegalArgumentException("Jump username or port differs from the saved host");
            }
            if (id == null || id.isEmpty()) throw new IllegalArgumentException("Missing or ambiguous jump host");
            hops.add(id);
        }
        return String.join(",", hops);
    }

    // Return first gateway first. Nested routes and explicit comma lists can
    // share a prefix. A loop, a missing hop or a conflicting prefix is fatal.
    static List<String> chain(String target, Map<String, String> links) {
        return expand(target, links, new HashSet<>(), new HashMap<>());
    }
    private static List<String> expand(String id, Map<String, String> links, Set<String> visiting,
                                       Map<String, List<String>> cache) {
        if (cache.containsKey(id)) return cache.get(id);
        String route = links.get(id);
        if (route == null || visiting.size() > 32 || !visiting.add(id))
            throw new IllegalArgumentException("Missing, circular or excessive jump route");
        List<String> result = new ArrayList<>();
        if (!route.isEmpty()) for (String hop : route.split(",", -1)) {
            List<String> prefix = expand(hop, links, visiting, cache);
            if (result.isEmpty()) result.addAll(prefix);
            else if (!prefix.isEmpty() && !result.equals(prefix))
                throw new IllegalArgumentException("Conflicting jump routes");
            if (result.size() >= 32 || result.contains(hop)) throw new IllegalArgumentException("Repeated or excessive jump route");
            result.add(hop);
        }
        visiting.remove(id);
        cache.put(id, result);
        return result;
    }

    static final class Entry {
        String alias, host, user, jump, identity, certificate, profile;
        Boolean tcp;
        int port = 22, interval = -1, misses = -1;
        boolean unsupported;
        String address() { return user + "@" + host + ":" + port; }
        String id() { return profile == null ? address() : profile; }
        boolean valid() {
            return !unsupported && (identity == null || safePath(identity)) && (certificate == null || safePath(certificate))
                && host.matches("[A-Za-z0-9._:][A-Za-z0-9._:-]*")
                && user != null && user.matches("[A-Za-z0-9_][A-Za-z0-9._$-]*")
                && port > 0 && port <= 65535 && interval >= -1 && interval <= 86400
                && misses >= -1 && misses <= 1000;
        }
    }

    static String export(List<Entry> hosts) {
        StringBuilder text = new StringBuilder();
        Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, String> aliases = new HashMap<>(), links = new HashMap<>();
        for (Entry e : hosts) {
            if (!e.valid() || e.interval < 0 || e.misses < 0) throw new IllegalArgumentException("Cannot safely export " + e.id());
            String base = e.alias.matches(ALIAS) ? e.alias : "ssh-" + e.user;
            String name = base;
            for (int n = 2; !names.add(name); n++) name = base + "-" + n;
            aliases.put(e.id(), name);
            links.put(e.id(), e.jump == null ? "" : e.jump);
        }
        for (Entry e : hosts) {
            chain(e.id(), links);
            text.append("Host ").append(aliases.get(e.id())).append("\n    HostName ").append(e.host)
                .append("\n    User ").append(e.user).append("\n    Port ").append(e.port)
                .append("\n    ServerAliveInterval ").append(e.interval)
                .append("\n    ServerAliveCountMax ").append(e.misses).append("\n");
            if (e.tcp != null) text.append("    TCPKeepAlive ").append(e.tcp ? "yes" : "no").append("\n");
            if (e.identity != null) text.append("    IdentityFile \"").append(e.identity).append("\"\n");
            if (e.certificate != null) text.append("    CertificateFile \"").append(e.certificate).append("\"\n");
            if (e.jump != null) text.append("    ProxyJump ").append(translate(e.jump, aliases)).append("\n");
            text.append("\n");
        }
        return text.toString();
    }

    private static boolean glob(String value, String mask) {
        if (value == null) return false;
        StringBuilder pattern = new StringBuilder();
        for (char ch : mask.toCharArray())
            pattern.append(ch == '*' ? "[^/]*" : ch == '?' ? "[^/]" : Pattern.quote(String.valueOf(ch)));
        return Pattern.compile(pattern.toString(), Pattern.CASE_INSENSITIVE).matcher(value).matches();
    }
    private static boolean matches(String value, String patterns) {
        boolean yes = false;
        for (String part : patterns.split("[,\\s]+")) {
            boolean negate = part.startsWith("!");
            if (glob(value, negate ? part.substring(1) : part)) {
                if (negate) return false;
                yes = true;
            }
        }
        return yes;
    }

    private static boolean match(Entry e, String rule, boolean last) {
        String[] fields = rule.split("\\s+");
        boolean active = true;
        for (int i = 0; i < fields.length; i++) {
            String kind = fields[i].toLowerCase(Locale.ROOT);
            boolean negate = kind.startsWith("!");
            if (negate) kind = kind.substring(1);
            boolean ok;
            if (kind.equals("all")) ok = true;
            else if (kind.equals("final")) ok = last;
            else {
                if (++i == fields.length) throw new IllegalArgumentException("Incomplete Match condition");
                String pattern = fields[i];
                switch (kind) {
                    case "host": ok = matches(e.host, pattern); break;
                    case "originalhost": ok = matches(e.alias, pattern); break;
                    case "user": ok = matches(e.user, pattern); break;
                    case "localuser": ok = matches(System.getProperty("user.name"), pattern); break;
                    default: throw new IllegalArgumentException("Unsupported Match condition: " + kind);
                }
            }
            active &= negate != ok;
        }
        return active;
    }

    final Map<String, Entry> entries = new LinkedHashMap<>();
    int skipped;
    private int size;
    private boolean finalPass;
    private final Map<String, List<String[]>> sections = new HashMap<>();
    private final Set<String> names = new LinkedHashSet<>();

    SshConfig(String text) { this(text, Collections.emptyMap()); }
    SshConfig(String text, Map<String, String> files) { this(text, files.keySet(), files::get); }
    SshConfig(String text, Set<String> files, java.util.function.Function<String,String> reader) {
        load("config", text, files, reader, new HashSet<>());
        if ((long) size * names.size() > 200_000_000L) throw new IllegalArgumentException("Split large config into smaller files");
        Map<String, String> aliases = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String name : names) {
            Entry e = new Entry();
            e.alias = name;
            e.host = name.toLowerCase(Locale.ROOT);
            Set<String> seen = new HashSet<>();
            apply("config", e, seen, false);
            if (finalPass) apply("config", e, seen, true);
            if (!e.valid() || !seen.contains("host")) { skipped++; continue; }
            for (int n = 2; entries.containsKey(e.id()); n++) e.profile = e.address() + "#" + n;
            entries.put(e.id(), e);
            aliases.put(name, aliases.containsKey(name) ? "" : e.id());
        }
        Map<String, String> links = new HashMap<>();
        for (Entry e : entries.values()) {
            try {
                if (e.jump != null) e.jump = resolveRoute(e.jump, aliases);
                links.put(e.id(), e.jump == null ? "" : e.jump);
            } catch (IllegalArgumentException missing) { /* removed below with any dependents */ }
        }
        entries.values().removeIf(e -> {
            try { chain(e.id(), links); return false; }
            catch (IllegalArgumentException invalid) { skipped++; return true; }
        });
    }

    private void load(String path, String text, Set<String> files, java.util.function.Function<String,String> reader, Set<String> visiting) {
        if (!visiting.add(path) || visiting.size() > 16 || (size += text.length()) > 1024 * 1024)
            throw new IllegalArgumentException("Recursive or oversized Include");
        List<String[]> lines = new ArrayList<>();
        sections.put(path, lines);
        for (String raw : text.split("\n")) {
            boolean quoted = false;
            int end = 0;
            for (; end < raw.length(); end++) {
                char c = raw.charAt(end);
                if (c == '"') quoted = !quoted;
                if (c == '#' && !quoted) break;
            }
            String line = raw.substring(0, end).trim();
            if (line.isEmpty()) continue;
            String[] pair = line.split("[\\s=]+", 2);
            if (pair.length < 2) throw new IllegalArgumentException("Missing value for " + pair[0]);
            String key = pair[0].toLowerCase(Locale.ROOT), value = pair[1].trim();
            if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
                value = value.substring(1, value.length() - 1);
            if (key.equals("include")) {
                for (String mask : value.split("\\s+")) {
                    if (mask.startsWith("~/.ssh/")) mask = mask.substring(7);
                    if (mask.startsWith("/") || mask.contains("\\") || Arrays.asList(mask.split("/")).contains(".."))
                        throw new IllegalArgumentException("Include must stay inside the selected SSH directory");
                    boolean found = false;
                    for (String file : new TreeSet<>(files)) {
                        if (!glob(file, mask)) continue;
                        found = true;
                        load(file, reader.apply(file), files, reader, visiting);
                        lines.add(new String[]{key, file});
                    }
                    if (!found) throw new IllegalArgumentException("Missing Include " + mask + ". Select the SSH config directory.");
                }
                continue;
            }
            if (key.equals("host")) for (String name : value.split("\\s+")) {
                if (name.matches(ALIAS)) names.add(name);
                else skipped++;
            }
            if (key.equals("match")) finalPass = true;
            lines.add(new String[]{key, value});
        }
        visiting.remove(path);
    }

    private void apply(String path, Entry e, Set<String> seen, boolean last) {
        boolean active = true;
        for (String[] pair : sections.get(path)) {
            String key = pair[0], value = pair[1];
            if (key.equals("host")) {
                active = matches(e.alias, value);
                if (active && Arrays.asList(value.split("\\s+")).contains(e.alias)) seen.add("host");
                continue;
            }
            if (key.equals("match")) { active = match(e, value, last); continue; }
            if (!active) continue;
            if (key.equals("include")) { apply(value, e, seen, last); continue; }
            if (!seen.add(key)) continue;
            try {
                switch (key) {
                    case "proxyjump": if (!value.equalsIgnoreCase("none")) e.jump = value; break;
                    case "proxycommand": if (!value.equalsIgnoreCase("none")) e.unsupported = true; break;
                    case "identityfile": e.identity = value; break;
                    case "certificatefile": e.certificate = value; break;
                    case "tcpkeepalive":
                        if (value.equalsIgnoreCase("yes")) e.tcp = true;
                        else if (value.equalsIgnoreCase("no")) e.tcp = false;
                        else e.unsupported = true;
                        break;
                    case "hostname": e.host = value.replace("%h", e.alias).toLowerCase(Locale.ROOT); break;
                    case "user": e.user = value; break;
                    case "port": e.port = Integer.parseInt(value); break;
                    case "serveraliveinterval": e.interval = Integer.parseInt(value); break;
                    case "serveralivecountmax": e.misses = Integer.parseInt(value); break;
                }
            } catch (NumberFormatException invalid) { e.unsupported = true; }
        }
    }
}
