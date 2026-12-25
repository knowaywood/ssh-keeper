package io.sshkeeper.mobile;

import com.jcraft.jsch.HostKey;
import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Keep one pinned server key per endpoint, as for interactive trust. */
final class HostTrust {
    static final String RECORD = "record:";
    final Map<String, String> additions = new LinkedHashMap<>();
    int skipped;

    static String name(String endpoint) {
        int colon = endpoint.lastIndexOf(':');
        String host = endpoint.substring(0, colon), port = endpoint.substring(colon + 1);
        return port.equals("22") ? host : "[" + host + "]:" + port;
    }

    static String fingerprint(byte[] key) throws Exception {
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(key));
    }

    static String record(String endpoint, byte[] key) throws Exception {
        HostKey parsed = new HostKey(name(endpoint), key);
        return parsed.getHost() + " " + parsed.getType() + " " + parsed.getKey();
    }

    static String algorithms(String record) {
        if (record == null) return null;
        String type = record.split(" ")[1];
        return type.equals("ssh-rsa") ? "rsa-sha2-512,rsa-sha2-256" : type;
    }

    private static String match(String name, Map<String, String> endpoints) throws Exception {
        if (!name.startsWith("|1|")) return endpoints.get(name);
        String[] parts = name.split("\\|");
        if (parts.length != 4) return null;
        byte[] salt = Base64.getDecoder().decode(parts[2]), expected = Base64.getDecoder().decode(parts[3]);
        if (salt.length != 20 || expected.length != 20) return null;
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(salt, "HmacSHA1"));
        for (String candidate : endpoints.keySet())
            if (MessageDigest.isEqual(mac.doFinal(candidate.getBytes(UTF_8)), expected)) return endpoints.get(candidate);
        return null;
    }

    HostTrust(String text, Set<String> targets, Map<String, ?> pins) {
        if (text.isEmpty() || targets.isEmpty()) return;
        Map<String, String> endpoints = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (String target : targets) endpoints.put(name(target), target);
        Set<String> conflicts = new HashSet<>();
        int budget = 250000;
        for (String raw : text.split("\n")) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            // Do not partially interpret revocations or CA policies.
            if (line.startsWith("@")) { additions.clear(); skipped++; return; }
            if (line.length() > 32768) { skipped++; continue; }
            String[] parts = line.split("\\s+", 4);
            if (parts.length < 3 || !parts[1].matches("ssh-(rsa|ed25519)|ecdsa-sha2-nistp(256|384|521)")) {
                skipped++; continue;
            }
            try {
                byte[] bytes = Base64.getDecoder().decode(parts[2]);
                String fingerprint = fingerprint(bytes);
                for (String host : parts[0].split(",")) {
                    if (host.startsWith("|1|") && (budget -= targets.size()) < 0) { skipped++; continue; }
                    String target = match(host, endpoints);
                    if (target == null || conflicts.contains(target)) continue;
                    String record = record(target, bytes);
                    if (!record.equals(name(target) + " " + parts[1] + " " + parts[2])) { skipped++; continue; }
                    if (pins.containsKey(target)) {
                        if (!fingerprint.equals(pins.get(target))) { skipped++; continue; }
                        if (pins.containsKey(RECORD + target)) continue;
                    }
                    String previous = additions.get(RECORD + target);
                    if (previous != null && !previous.equals(record)) {
                        skipped++;
                        if (previous.split(" ")[1].equals(parts[1])) {
                            conflicts.add(target);
                            additions.remove(target);
                            additions.remove(RECORD + target);
                        }
                        continue;
                    }
                    additions.put(target, fingerprint);
                    additions.put(RECORD + target, record);
                }
            } catch (Exception invalid) { skipped++; }
        }
    }

    static String export(Set<String> endpoints, Map<String, ?> pins) {
        StringBuilder text = new StringBuilder();
        for (String target : endpoints) {
            Object line = pins.get(RECORD + target);
            if (line != null && pins.containsKey(target)) text.append(line).append('\n');
        }
        return text.toString();
    }
}
