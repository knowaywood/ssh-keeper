package io.sshkeeper.mobile;

import java.util.*;
import org.json.*;

/** Existing profiles retain their credential IDs. Additional aliases get independent vault slots. */
final class Profiles {
    private final Map<String, JSONObject> records = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> byAddress = new HashMap<>();

    Profiles(Map<String, ?> local) throws JSONException {
        for (Map.Entry<String, ?> item : local.entrySet()) {
            try {
                JSONObject h = new JSONObject((String) item.getValue());
                if (item.getKey().equals(Backup.id(h))) index(h);
            } catch (JSONException invalid) { /* Unrelated profiles remain usable. */ }
        }
    }

    private void index(JSONObject h) throws JSONException {
        String id = Backup.id(h);
        records.put(id, h);
        byAddress.computeIfAbsent(address(h), k -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER))
            .put(h.optString("name"), id);
    }

    static String address(JSONObject h) {
        return h.optString("user") + "@" + h.optString("host") + ":" + h.optInt("port");
    }

    static String id(JSONObject h) {
        int slot = h.optInt("slot", 1);
        return address(h) + (slot > 1 ? "#" + slot : "");
    }

    String assign(JSONObject h, String edited) throws JSONException {
        String base = address(h);
        Map<String, String> same = byAddress.get(base);
        String match = same == null ? null : same.get(h.optString("name"));
        if (match == null && same != null) match = same.get("");
        if (match != null && !match.equals(edited)) return match;
        if (edited != null && records.containsKey(edited) && base.equals(address(records.get(edited)))) {
            if (records.get(edited).has("slot")) h.put("slot", records.get(edited).getInt("slot"));
        } else {
            for (int slot = 2; records.containsKey(id(h)); slot++) h.put("slot", slot);
        }
        index(h);
        return id(h);
    }

    Map<String, String> links() {
        Map<String, String> map = new HashMap<>();
        records.forEach((id, h) -> map.put(id, h.optString("jump")));
        return map;
    }

    List<JSONObject> route(JSONObject target) {
        Map<String, String> map = links();
        map.put(id(target), target.optString("jump"));
        List<JSONObject> result = new ArrayList<>();
        for (String via : SshConfig.chain(id(target), map)) result.add(records.get(via));
        return result;
    }

    Map<String, JSONObject> additions(SshConfig config) throws JSONException {
        Map<String, String> remap = new HashMap<>(), links = links();
        Map<String, JSONObject> additions = new LinkedHashMap<>();
        for (SshConfig.Entry e : config.entries.values()) {
            JSONObject h = new JSONObject().put("name", e.alias).put("user", e.user)
                .put("host", e.host).put("port", e.port);
            if (e.identity != null) h.put("identity_file", e.identity);
            if (e.certificate != null) h.put("certificate_file", e.certificate);
            if (e.tcp != null) h.put("tcp", e.tcp);
            if (e.interval >= 0) h.put("interval", e.interval);
            if (e.misses >= 0) h.put("misses", e.misses);
            String id = assign(h, null);
            remap.put(e.id(), id);
            if (!links.containsKey(id)) additions.put(id, h);
        }
        for (SshConfig.Entry e : config.entries.values()) {
            String id = remap.get(e.id());
            String route = e.jump == null ? "" : SshConfig.translate(e.jump, remap);
            if (links.containsKey(id) && !links.get(id).equals(route)) links.remove(id);
            else links.put(id, route);
            if (additions.containsKey(id) && !route.isEmpty()) additions.get(id).put("jump", route);
        }
        additions.keySet().removeIf(id -> {
            try { SshConfig.chain(id, links); return false; }
            catch (IllegalArgumentException invalid) { return true; }
        });
        return additions;
    }

    String resolve(String route) {
        Map<String, String> names = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        records.forEach((id, h) -> {
            String alias = h.optString("name");
            if (!alias.isEmpty()) names.put(alias, names.containsKey(alias) ? "" : id);
        });
        return SshConfig.resolveRoute(route, names);
    }
}
