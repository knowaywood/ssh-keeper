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
    int skipped, added;

    static String id(JSONObject h) throws JSONException {
        return h.getString("user") + "@" + h.getString("host") + ":" + h.getInt("port");
    }

    private static void validate(JSONObject h) throws JSONException {
        int port = h.getInt("port"), seconds = h.optInt("interval", 0), misses = h.optInt("misses", 0);
        if (!h.getString("host").matches("[a-zA-Z0-9._:][a-zA-Z0-9._:-]*")
            || !h.getString("user").matches("(?!-)[^@\\s\\p{Cntrl}*?!#\"'`$;&|<>]+") || port < 1 || port > 65535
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
        for (String key : names.keySet()) {
            JSONObject h = plan.accounts.get(key);
            JSONObject profile = new JSONObject().put("alias", names.get(key)).put("hostname", h.getString("host"))
                .put("user", h.getString("user")).put("port", h.getInt("port")).put("notes", h.optString("notes"));
            if (!names.get(key).equals(h.optString("name"))) profile.put("android_name", h.optString("name"));
            for (String field : new String[]{"identity_file", "remote_path"})
                if (h.has(field)) profile.put(field, h.getString(field));
            if (h.has("jump")) {
                String via = h.getString("jump");
                if (!names.containsKey(via) || plan.accounts.get(via).has("jump")) throw new JSONException("Jump host unavailable");
                profile.put("proxy_jump", names.get(via));
            }
            int interval = h.optInt("interval", settings.containsKey("interval") ? (int) settings.get("interval") : 60);
            int misses = h.optInt("misses", settings.containsKey("misses") ? (int) settings.get("misses") : 3);
            profile.put("keepalive", new JSONObject().put("enabled", !Boolean.FALSE.equals(settings.get("enabled")) && interval > 0)
                .put("server_alive_interval", interval).put("server_alive_count_max", misses).put("tcp_keep_alive", true));
            JSONObject entry = new JSONObject().put("host", profile).put("password", JSONObject.NULL)
                .put("paused", Boolean.TRUE.equals(settings.get("paused:" + key)));
            plan.entries.put(entry);
            if (h.has("secret")) plan.secrets.put(key, entry);
        }
        return plan;
    }

    static Backup preview(JSONArray entries, Map<String, ?> local) throws JSONException {
        Backup plan = new Backup();
        Map<String, String> direct = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> aliases = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        Set<String> ambiguous = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject p = entries.getJSONObject(i).getJSONObject("host");
            String name = p.getString("alias");
            if (!aliases.add(name)) ambiguous.add(name);
            if (p.isNull("proxy_jump")) direct.put(name, p.getString("user") + "@"
                + p.getString("hostname").toLowerCase(Locale.ROOT) + ":" + p.getInt("port"));
        }
        // Direct accounts first so that a jump can never silently become a direct login.
        for (boolean routed : new boolean[]{false, true}) {
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i), p = entry.getJSONObject("host");
                if (routed == p.isNull("proxy_jump")) continue;
                JSONObject h = new JSONObject().put("name", p.optString("android_name", p.getString("alias"))).put("user", p.getString("user"))
                    .put("host", p.getString("hostname").toLowerCase(Locale.ROOT)).put("port", p.getInt("port"))
                    .put("notes", p.optString("notes", ""));
                for (String field : new String[]{"identity_file", "remote_path"})
                    if (!p.isNull(field)) h.put(field, p.getString(field));
                JSONObject ka = p.optJSONObject("keepalive");
                if (ka != null) h.put("interval", ka.getBoolean("enabled") ? ka.getInt("server_alive_interval") : 0)
                    .put("misses", ka.getInt("server_alive_count_max"));
                String key = id(h);
                try { validate(h); } catch (JSONException invalid) { plan.skipped++; continue; }
                if (routed) {
                    String alias = p.getString("proxy_jump"), via = direct.get(alias);
                    if (via == null || ambiguous.contains(alias) || via.equals(key)
                        || (!local.containsKey(via) && !plan.accounts.containsKey(via))
                        || (local.containsKey(via) && new JSONObject((String) local.get(via)).has("jump"))) {
                        plan.skipped++;
                        continue;
                    }
                    h.put("jump", via);
                }
                if (plan.accounts.containsKey(key)) { plan.skipped++; continue; }
                boolean password = !entry.isNull("password") && !entry.getString("password").isEmpty();
                if (local.containsKey(key)) {
                    h = new JSONObject((String) local.get(key));
                    if (!password || h.has("secret")) { plan.skipped++; continue; }
                } else plan.added++;
                plan.accounts.put(key, h);
                if (password) plan.secrets.put(key, entry);
            }
        }
        return plan;
    }
}
