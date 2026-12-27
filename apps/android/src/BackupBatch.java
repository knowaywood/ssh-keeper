package io.sshkeeper.mobile;

import java.util.*;
import org.json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Convert only the selected credentials. No preference writes until the whole batch succeeds. */
final class BackupBatch {
    private final Backup plan;
    private final Map<String, ?> prefs;
    private final boolean manual;
    boolean needsOldKey;
    final Map<String, byte[]> legacy = new LinkedHashMap<>();
    final Map<String, String> upgraded = new LinkedHashMap<>();

    BackupBatch(Backup plan, Map<String, ?> prefs, boolean manual) {
        this.plan = plan;
        this.prefs = prefs;
        this.manual = manual;
    }

    boolean empty() { return !manual && plan.secrets.isEmpty() && plan.keys.files.isEmpty(); }

    private byte[] stored(String id) throws JSONException {
        String encoded = plan.secrets.containsKey(id)
            ? plan.accounts.get(id).getString("secret") : (String) prefs.get(id);
        if (encoded == null) throw new JSONException("Missing credential");
        return Base64.getDecoder().decode(encoded);
    }

    void findLegacy() throws JSONException {
        List<String> ids = new ArrayList<>(plan.secrets.keySet());
        ids.addAll(plan.keys.files.keySet());
        if (manual) ids.add(Backup.MANUAL);
        for (String id : ids) {
            byte[] blob = stored(id);
            if (Credentials.wrapped(blob)) needsOldKey = true;
            else if (!Credentials.current(blob)) legacy.put(id, blob);
        }
    }

    void clear() {
        legacy.values().forEach(data -> Arrays.fill(data, (byte) 0));
        legacy.clear();
    }

    private static String seal(Credentials session, String id, String value) throws Exception {
        return Base64.getEncoder().encodeToString(session.convert(id, value.getBytes(UTF_8), true));
    }

    private String read(Credentials session, String id) throws Exception {
        byte[] blob = legacy.containsKey(id) ? null : stored(id);
        boolean upgrade = blob == null || Credentials.wrapped(blob);
        byte[] data = blob == null ? legacy.get(id) : session.convert(id, blob, false);
        try {
            if (upgrade)
                upgraded.put(id, Base64.getEncoder().encodeToString(session.convert(id, data.clone(), true)));
            return new String(data, UTF_8);
        } finally { Arrays.fill(data, (byte) 0); }
    }

    void exportToArchive(Credentials session) throws Exception {
        if (manual) plan.entries.getJSONObject(0).getJSONObject("desktop")
            .put("manual", new JSONObject(read(session, Backup.MANUAL)));
        for (String id : plan.keys.files.keySet()) plan.keys.files.get(id).put("private", read(session, id));
        for (String id : plan.secrets.keySet()) plan.secrets.get(id).put("password", read(session, id));
    }

    void importFromArchive(Credentials session) throws Exception {
        if (manual) plan.keys.metadata.put(Backup.MANUAL, seal(session, Backup.MANUAL, plan.manual.toString()));
        plan.manual = null;
        for (String id : plan.keys.files.keySet())
            plan.keys.metadata.put(id, seal(session, id, plan.keys.files.get(id).remove("private").toString()));
        for (String id : plan.secrets.keySet())
            plan.accounts.get(id).put("secret", seal(session, id, plan.secrets.get(id).remove("password").toString()));
    }
}
