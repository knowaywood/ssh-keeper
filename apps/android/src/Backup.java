package io.sshkeeper.mobile;

import java.io.*;
import java.security.SecureRandom;
import java.util.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** SSH-KEEPER-1, shared on disk with ssh-keeper-core/src/backup.rs. */
final class Backup {
    static final int LIMIT = 16 * 1024 * 1024;
    private static final String PREFIX = "SSH-KEEPER-1:";

    private static Cipher cipher(int mode, char[] pass, byte[] header) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pass, Arrays.copyOf(header, 16), 600000, 256);
        try {
            byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            try {
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, header, 16, 12));
                return cipher;
            } finally { Arrays.fill(key, (byte) 0); }
        } finally { spec.clearPassword(); }
    }

    static byte[] seal(JSONArray entries, char[] pass) throws Exception {
        byte[] header = new byte[28];
        new SecureRandom().nextBytes(header);
        byte[] plain = entries.toString().getBytes(UTF_8);
        try {
            byte[] encrypted = cipher(Cipher.ENCRYPT_MODE, pass, header).doFinal(plain);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(PREFIX.getBytes(UTF_8));
            try (OutputStream b64 = Base64.getEncoder().wrap(out)) {
                b64.write(header);
                b64.write(encrypted);
            }
            if (out.size() > LIMIT) throw new IOException("Backup exceeds 16 MiB");
            return out.toByteArray();
        } finally { Arrays.fill(plain, (byte) 0); }
    }

    static boolean encrypted(String text) { return text.startsWith(PREFIX); }

    static JSONArray open(String text, char[] pass) throws Exception {
        if (text.length() > LIMIT) throw new IOException();
        if (!encrypted(text)) {
            JSONObject backup = new JSONObject(text);
            if (!"SSH-KEEPER-PLAIN-1".equals(backup.getString("format"))) throw new IOException();
            JSONArray entries = backup.getJSONArray("entries");
            if (entries.length() == 0) throw new IOException();
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.getJSONObject(i);
                if (!item.isNull("identity") || !item.isNull("certificate") || !item.isNull("desktop"))
                    throw new IOException("Encrypted backup required");
            }
            return entries;
        }
        byte[] data = Base64.getDecoder().decode(text.substring(PREFIX.length()));
        if (data.length < 44) throw new IOException();
        byte[] plain = cipher(Cipher.DECRYPT_MODE, pass, data).doFinal(data, 28, data.length - 28);
        try {
            JSONArray entries = new JSONArray(new String(plain, UTF_8));
            if (entries.length() == 0) throw new IOException();
            return entries;
        } finally { Arrays.fill(plain, (byte) 0); }
    }

    // Keep Android preference objects separate from the portable JSON, including during import.
    final Map<String, JSONObject> accounts = new LinkedHashMap<>();
    final Map<String, JSONObject> secrets = new LinkedHashMap<>();
    final JSONArray entries = new JSONArray();
    final SshKeys keys = new SshKeys();
    final Map<String, Object> preferences = new LinkedHashMap<>();
    final Set<String> endpoints = new LinkedHashSet<>();
    static final String MANUAL = "desktop-manual-v1";
    JSONObject manual;
    String knownHosts = "";
    int skipped, added, conflicts;
    int certificates;

    private static JSONObject keepalive(JSONObject h, Map<String, ?> prefs) throws JSONException {
        int seconds = h.optInt("interval", prefs.containsKey("interval") ? (int) prefs.get("interval") : 60);
        int misses = h.optInt("misses", prefs.containsKey("misses") ? (int) prefs.get("misses") : 3);
        return new JSONObject().put("enabled", h.optBoolean("enabled", h.has("interval") || !Boolean.FALSE.equals(prefs.get("enabled"))) && seconds > 0)
            .put("server_alive_interval", seconds).put("server_alive_count_max", misses)
            .put("tcp_keep_alive", h.optBoolean("tcp", !Boolean.FALSE.equals(prefs.get("tcp"))));
    }

    private void readSettings(JSONObject extra) throws JSONException {
        knownHosts = extra.isNull("known_hosts") ? "" : extra.getString("known_hosts");
        JSONObject ka = extra.optJSONObject("keepalive");
        if (ka != null) {
            int seconds = ka.getInt("server_alive_interval"), count = ka.getInt("server_alive_count_max");
            if (seconds >= 0 && seconds <= 86400 && count >= 0 && count <= 1000) {
                preferences.put("enabled", ka.getBoolean("enabled"));
                preferences.put("interval", seconds);
                preferences.put("misses", count);
                preferences.put("tcp", ka.getBoolean("tcp_keep_alive"));
            }
        }
        JSONObject pref = extra.optJSONObject("preferences");
        if (pref != null) {
            int theme = Arrays.asList("dark", "light", "system").indexOf(pref.optString("theme"));
            if (theme >= 0) preferences.put("theme", theme);
            for (String name : new String[]{"tray_mode", "auto_record_passwords", "auto_accept_host_key"})
                if (pref.has(name)) preferences.put("desktop:" + name, pref.getBoolean(name));
        }
    }

    static String id(JSONObject h) throws JSONException {
        return Profiles.id(h);
    }

    private static void validate(JSONObject h) throws JSONException {
        int port = h.getInt("port"), seconds = h.optInt("interval", 0), misses = h.optInt("misses", 0);
        if (!h.getString("host").matches("[a-zA-Z0-9._:][a-zA-Z0-9._:-]*")
            || !h.getString("user").matches("(?!-)[^@,\\s\\p{Cntrl}*?!#\"'`$;&|<>]+") || port < 1 || port > 65535
            || seconds < 0 || seconds > 86400 || misses < 0 || misses > 1000)
            throw new JSONException("Invalid host profile");
    }

    static Backup export(Map<String, ?> local, Map<String, ?> settings) throws JSONException {
        Backup plan = new Backup();
        Map<String, String> names = new LinkedHashMap<>();
        Set<String> used = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (String key : new TreeSet<>(local.keySet())) {
            JSONObject h = new JSONObject((String) local.get(key));
            validate(h);
            if (!key.equals(id(h))) throw new JSONException("Account mismatch");
            String name = h.optString("name");
            String base = name.matches("[\\p{L}\\p{N}_][\\p{L}\\p{N}_.:@-]*") ? name : "ssh-" + h.getString("host");
            String alias = base;
            for (int n = 2; !used.add(alias); n++) alias = base + "-" + n;
            names.put(key, alias);
            plan.accounts.put(key, h);
        }
        Map<String, String> links = new Profiles(local).links();
        for (String key : names.keySet()) {
            JSONObject h = plan.accounts.get(key);
            JSONObject profile = new JSONObject().put("alias", names.get(key)).put("hostname", h.getString("host"))
                .put("user", h.getString("user")).put("port", h.getInt("port")).put("notes", h.optString("notes"));
            if (h.has("group")) profile.put("android_group", h.getString("group"));
            if (!names.get(key).equals(h.optString("name"))) profile.put("android_name", h.optString("name"));
            for (String field : new String[]{"identity_file", "certificate_file", "remote_path"})
                if (h.has(field)) profile.put(field, h.getString(field));
            if (h.has("jump")) {
                SshConfig.chain(key, links);
                profile.put("proxy_jump", SshConfig.translate(h.getString("jump"), names));
            }
            if (h.has("interval") || h.has("misses") || h.has("tcp"))
                profile.put("keepalive", keepalive(h, settings));
            plan.endpoints.add(h.getString("host") + ":" + h.getInt("port"));
            JSONObject entry = new JSONObject().put("host", profile).put("password", JSONObject.NULL)
                .put("paused", Boolean.TRUE.equals(settings.get("paused:" + key)));
            if (h.has("key")) {
                entry.put("identity", plan.keys.emit(h.getString("key"), plan.entries.length(), settings));
                if (!profile.has("identity_file")) profile.put("identity_file", "~/.ssh/id_mobile");
            }
            if (h.has("certificate")) {
                entry.put("certificate", SshKeys.certificate(h.getString("certificate")));
                plan.certificates++;
            }
            plan.entries.put(entry);
            if (h.has("secret")) plan.secrets.put(key, entry);
        }
        if (plan.entries.length() > 0) {
            int theme = settings.containsKey("theme") ? (int) settings.get("theme") : 2;
            JSONObject preferences = new JSONObject().put("theme", new String[]{"dark", "light", "system"}[theme])
                .put("tray_mode", !Boolean.FALSE.equals(settings.get("desktop:tray_mode")))
                .put("auto_record_passwords", !Boolean.FALSE.equals(settings.get("desktop:auto_record_passwords")))
                .put("auto_accept_host_key", Boolean.TRUE.equals(settings.get("desktop:auto_accept_host_key")));
            plan.entries.getJSONObject(0).put("desktop", new JSONObject().put("defaults", plan.keys.emitDefaults(settings))
                .put("default_certificates", new JSONObject(plan.keys.defaultCertificates))
                .put("keepalive", keepalive(new JSONObject(), settings)).put("preferences", preferences));
        }
        return plan;
    }

    void omitKeys(Map<String, ?> original) {
        certificates = 0;
        if (entries.length() > 0) {
            for (int i = 0; i < entries.length(); i++) {
                entries.optJSONObject(i).remove("identity");
                entries.optJSONObject(i).remove("certificate");
            }
            entries.optJSONObject(0).optJSONObject("desktop").remove("defaults");
            entries.optJSONObject(0).optJSONObject("desktop").remove("default_certificates");
        } else {
            accounts.forEach((id, host) -> {
                try {
                    if (original.containsKey(id)) {
                        // Preview may already have staged a new path for a repaired
                        // credential. Excluding keys must preserve local paths too.
                        JSONObject previous = new JSONObject((String) original.get(id));
                        for (String field : new String[]{"key", "certificate", "identity_file", "certificate_file"})
                            host.put(field, previous.opt(field));
                    } else {
                        host.remove("key");
                        host.remove("certificate");
                    }
                } catch (JSONException invalid) { host.remove("key"); host.remove("certificate"); }
            });
        }
        keys.clear();
        keys.files.clear();
        keys.metadata.clear();
        keys.defaultCertificates.clear();
    }

    void omitPasswords() {
        if (entries.length() == 0) for (JSONObject item : secrets.values()) item.remove("password");
        secrets.clear();
    }

    static Backup preview(JSONArray entries, Map<String, ?> local) throws JSONException {
        return preview(entries, local, Collections.emptyMap());
    }

    static Backup preview(JSONArray entries, Map<String, ?> local, Map<String, ?> prefs) throws JSONException {
        Backup plan = new Backup();
        JSONObject extra = entries.getJSONObject(0).optJSONObject("desktop");
        if (extra == null) extra = new JSONObject();
        plan.readSettings(extra);
        JSONObject manual = extra.optJSONObject("manual");
        if (manual != null && manual.length() > 0 && !prefs.containsKey(MANUAL)) {
            if (manual.length() > 256) throw new JSONException("Too many config files");
            for (Iterator<String> it = manual.keys(); it.hasNext();) {
                String path = it.next();
                if (path.startsWith("/") || path.contains(":") || path.contains("\\") || path.indexOf(0) >= 0
                        || Arrays.asList(path.split("/")).contains("..") || !(manual.get(path) instanceof String))
                    throw new JSONException("Invalid manual config");
            }
            plan.manual = manual;
        }
        plan.keys.load(entries, extra, prefs);
        Profiles profiles = new Profiles(local);
        Map<String, String> names = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Map<String, String> links = profiles.links();
        Map<String, Integer> source = new LinkedHashMap<>();
        Map<String, JSONObject> incoming = new LinkedHashMap<>();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject p = entries.getJSONObject(i).getJSONObject("host");
            String alias = p.getString("alias");
            if (names.containsKey(alias)) { names.put(alias, ""); plan.skipped++; continue; }
            JSONObject h = new JSONObject().put("name", p.optString("android_name", alias)).put("user", p.getString("user"))
                .put("host", p.getString("hostname").toLowerCase(Locale.ROOT)).put("port", p.getInt("port"))
                .put("notes", p.optString("notes", ""));
            for (String field : new String[]{"identity_file", "certificate_file", "remote_path"})
                if (!p.isNull(field)) h.put(field, p.getString(field));
            if (h.has("certificate_file") && !SshConfig.safePath(h.getString("certificate_file")))
                throw new JSONException("Invalid CertificateFile path");
            String group = p.optString("android_group", "").trim();
            if (!group.isEmpty()) h.put("group", group);
            JSONObject ka = p.optJSONObject("keepalive");
            if (ka != null) h.put("interval", ka.getInt("server_alive_interval")).put("enabled", ka.getBoolean("enabled"))
                .put("tcp", ka.optBoolean("tcp_keep_alive", true)).put("misses", ka.getInt("server_alive_count_max"));
            try { validate(h); } catch (JSONException invalid) { plan.skipped++; continue; }
            String key = profiles.assign(h, null);
            if (source.containsKey(key)) { plan.skipped++; continue; }
            names.put(alias, key);
            source.put(key, i);
            incoming.put(key, h);
        }
        // Resolve the complete graph before accepting any credentials. Missing and
        // conflicting gateways invalidate all dependent routes, in any file order.
        for (String key : source.keySet()) {
            JSONObject p = entries.getJSONObject(source.get(key)).getJSONObject("host");
            String route = "";
            try {
                if (!p.isNull("proxy_jump") && !"none".equalsIgnoreCase(p.getString("proxy_jump")))
                    route = SshConfig.resolveRoute(p.getString("proxy_jump"), names);
                if (links.containsKey(key) && !links.get(key).equals(route)) {
                    plan.conflicts++;
                    links.remove(key);
                } else links.put(key, route);
            } catch (IllegalArgumentException missing) { links.remove(key); }
        }
        for (String key : source.keySet()) {
            try { SshConfig.chain(key, links); }
            catch (IllegalArgumentException invalid) { plan.skipped++; continue; }
            int i = source.get(key);
            JSONObject entry = entries.getJSONObject(i), h = incoming.get(key);
            if (!links.get(key).isEmpty()) h.put("jump", links.get(key));
            plan.endpoints.add(h.getString("host") + ":" + h.getInt("port"));
            boolean password = !entry.isNull("password") && !entry.getString("password").isEmpty();
            String binding = plan.keys.binding(i, h);
            String cert = plan.keys.certificateFor(entry, h, binding);
            if (local.containsKey(key)) {
                JSONObject existing = new JSONObject((String) local.get(key));
                password &= !existing.has("secret");
                if (existing.has("key")) {
                    // Older imports can be repaired only for the same private key.
                    if (!existing.getString("key").equals(binding)) cert = null;
                    binding = null;
                } else if (existing.has("identity_file") &&
                        !existing.optString("identity_file").equals(h.optString("identity_file"))) {
                    binding = null;
                    cert = null;
                }
                if (existing.has("certificate")) cert = null;
                if (!password && binding == null && cert == null) { plan.skipped++; continue; }
                if (binding != null && h.has("identity_file")) existing.put("identity_file", h.getString("identity_file"));
                if (cert != null && h.has("certificate_file")) existing.put("certificate_file", h.getString("certificate_file"));
                h = existing;
            } else plan.added++;
            if (binding != null) h.put("key", binding);
            if (cert != null) {
                h.put("certificate", cert);
                plan.certificates++;
            }
            plan.accounts.put(key, h);
            if (password) plan.secrets.put(key, entry);
        }
        Set<String> used = new HashSet<>();
        plan.accounts.values().forEach(h -> used.add(h.optString("key")));
        plan.keys.metadata.forEach((name, value) -> { if (name.startsWith(SshKeys.DEFAULT)) used.add(value); });
        plan.keys.files.keySet().retainAll(used);
        plan.keys.metadata.keySet().removeIf(k -> !k.startsWith(SshKeys.DEFAULT) && !k.startsWith(SshKeys.DEFAULT_CERT)
            && !used.contains(k.substring(k.indexOf(':') + 1)));
        return plan;
    }
}
