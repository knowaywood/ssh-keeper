package io.sshkeeper.mobile;

import java.security.MessageDigest;
import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Only encrypted blobs and display metadata may leave a transfer for storage. */
final class SshKeys {
    static final String PREFIX = "ssh-key:", DEFAULT = "default-key:", LABEL = "label:", PUBLIC = "public:";
    static final String DEFAULT_CERT = "default-cert:";
    static final int LIMIT = 256 * 1024;
    final Map<String, JSONObject> files = new LinkedHashMap<>();
    final Map<String, String> metadata = new LinkedHashMap<>();
    private final Map<String, Integer> indices = new HashMap<>();
    private final Map<Integer, String> references = new HashMap<>();

    static String digest(byte[] bytes) {
        try {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    static String label(String path, String id) {
        String name = path.replace('\\', '/').replace("\"", "");
        name = name.substring(name.lastIndexOf('/') + 1);
        if (!name.matches("[\\p{L}\\p{N}._-]{1,80}")) name = "SSH key";
        return name + " · " + id.substring(PREFIX.length(), PREFIX.length() + 8);
    }

    static boolean encrypted(byte[] data) throws Exception {
        com.jcraft.jsch.KeyPair pair = com.jcraft.jsch.KeyPair.load(new com.jcraft.jsch.JSch(), data, null);
        try { return pair.isEncrypted(); }
        finally { pair.dispose(); }
    }

    static String identify(byte[] bytes) throws JSONException {
        if (bytes.length > LIMIT) throw new JSONException("Private key exceeds 256 KiB");
        String text = new String(bytes, UTF_8);
        int end = text.indexOf('\n');
        String header = end < 0 ? "" : text.substring(0, end).trim();
        if (!header.matches("-----BEGIN ((OPENSSH|RSA|EC|DSA|ENCRYPTED) )?PRIVATE KEY-----")
                || !text.trim().endsWith(header.replace("BEGIN", "END")))
            throw new JSONException("Invalid private key");
        return PREFIX + digest(bytes);
    }

    // Only public OpenSSH certificate text may be stored with a profile.
    // JSch parses the full certificate when the user unlocks the private key.
    static String certificate(String text) throws JSONException {
        if (text.getBytes(UTF_8).length > LIMIT || !text.matches(
                "(ssh-|ecdsa-|sk-)[a-zA-Z0-9.-]+-cert-v01@openssh\\.com [a-zA-Z0-9+/]+=*( [^\\r\\n]*)?(\\r?\\n)?"))
            throw new JSONException("Expected an OpenSSH user certificate up to 256 KiB");
        String[] fields = text.trim().split(" ", 3);
        try {
            byte[] body = Base64.getDecoder().decode(fields[1]);
            byte[] type = fields[0].getBytes(UTF_8);
            if (body.length <= 4 + type.length || java.nio.ByteBuffer.wrap(body).getInt() != type.length
                    || !Arrays.equals(type, Arrays.copyOfRange(body, 4, 4 + type.length)))
                throw new JSONException("Invalid SSH certificate header");
        } catch (IllegalArgumentException bad) { throw new JSONException("Invalid SSH certificate data"); }
        return text;
    }

    private String read(JSONObject identity, int index, String path, Map<String, ?> prefs) throws JSONException {
        if (identity.has("Shared")) {
            String id = references.get(identity.getInt("Shared"));
            if (id == null || identity.length() != 1) throw new JSONException("Missing shared key");
            return id;
        }
        JSONObject pair = identity.getJSONObject("Files");
        byte[] bytes = pair.getString("private").getBytes(UTF_8);
        String id;
        try { id = identify(bytes); } finally { Arrays.fill(bytes, (byte) 0); }
        if (index >= 0) references.put(index, id);
        if (!prefs.containsKey(id)) {
            files.putIfAbsent(id, pair);
            metadata.putIfAbsent(LABEL + id, label(path, id));
        }
        if (!pair.isNull("public") && !prefs.containsKey(PUBLIC + id)) {
            String pub = pair.getString("public");
            if (pub.getBytes(UTF_8).length > LIMIT || !pub.matches("(ssh-|ecdsa-|sk-)[^\\s]+[ \\t]+[^\\r\\n]+(?:\\r?\\n)?"))
                throw new JSONException("Invalid public key");
            metadata.putIfAbsent(PUBLIC + id, pub);
        }
        return id;
    }

    final Map<Integer, String> bindings = new HashMap<>();
    final Map<String, String> defaults = new LinkedHashMap<>();
    final Map<String, String> defaultCertificates = new LinkedHashMap<>();

    void load(JSONArray entries, JSONObject extra, Map<String, ?> prefs) throws JSONException {
        for (int i = 0; i < entries.length(); i++) {
            JSONObject entry = entries.getJSONObject(i);
            if (!entry.isNull("certificate")) certificate(entry.getString("certificate"));
            if (!entry.isNull("identity")) bindings.put(i, read(entry.getJSONObject("identity"), i,
                entry.getJSONObject("host").optString("identity_file"), prefs));
        }
        JSONObject keys = extra.optJSONObject("defaults");
        JSONObject certs = extra.optJSONObject("default_certificates");
        if (certs != null) for (Iterator<String> it = certs.keys(); it.hasNext();) {
            String name = it.next();
            if (keys == null || !keys.has(name)) throw new JSONException("Missing default key for certificate");
            defaultCertificates.put(name, certificate(certs.getString(name)));
        }
        if (keys == null) return;
        for (Iterator<String> it = keys.keys(); it.hasNext();) {
            String name = it.next();
            if (!name.matches("id_(ed25519|ed25519_sk|rsa|ecdsa|ecdsa_sk|dsa|xmss)"))
                throw new JSONException("Invalid default key");
            String id = read(keys.getJSONObject(name), -1, name, prefs);
            defaults.put(name, id);
            if (!prefs.containsKey(DEFAULT + name)) metadata.put(DEFAULT + name, id);
            if (defaultCertificates.containsKey(name) && !prefs.containsKey(DEFAULT_CERT + name)
                    && (!prefs.containsKey(DEFAULT + name) || id.equals(prefs.get(DEFAULT + name))))
                metadata.put(DEFAULT_CERT + name, defaultCertificates.get(name));
        }
    }

    String binding(int i, JSONObject h) {
        if (bindings.containsKey(i)) return bindings.get(i);
        String path = h.optString("identity_file").replace('\\', '/').replace("\"", "");
        return path.startsWith("~/.ssh/") ? defaults.get(path.substring(7)) : null;
    }

    String certificateFor(JSONObject entry, JSONObject h, String binding) throws JSONException {
        if (!entry.isNull("certificate")) return entry.getString("certificate");
        String path = h.optString("identity_file").replace('\\', '/').replace("\"", "");
        if (binding == null || !path.startsWith("~/.ssh/") || !binding.equals(defaults.get(path.substring(7)))) return null;
        if (h.has("certificate_file") && !(path + "-cert.pub").equals(h.optString("certificate_file"))) return null;
        return defaultCertificates.get(path.substring(7));
    }

    JSONObject emit(String id, int index, Map<String, ?> prefs) throws JSONException {
        if (!id.startsWith(PREFIX) || !prefs.containsKey(id)) throw new JSONException("Missing saved key");
        if (indices.containsKey(id)) return new JSONObject().put("Shared", indices.get(id));
        if (index >= 0) indices.put(id, index);
        JSONObject pair = files.computeIfAbsent(id, k -> new JSONObject());
        pair.put("public", prefs.get(PUBLIC + id));
        return new JSONObject().put("Files", pair);
    }

    JSONObject emitDefaults(Map<String, ?> prefs) throws JSONException {
        JSONObject keys = new JSONObject();
        for (String key : prefs.keySet()) if (key.startsWith(DEFAULT)) {
            String id = (String) prefs.get(key);
            String name = key.substring(DEFAULT.length());
            keys.put(name, emit(id, -1, prefs));
            if (prefs.containsKey(DEFAULT_CERT + name))
                defaultCertificates.put(name, certificate((String) prefs.get(DEFAULT_CERT + name)));
        }
        return keys;
    }

    void clear() {
        for (JSONObject pair : files.values()) pair.remove("private");
    }
}
