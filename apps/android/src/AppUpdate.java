package io.sshkeeper.mobile;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import androidx.core.content.FileProvider;
import java.io.*;
import java.net.*;
import java.security.MessageDigest;
import java.util.*;
import org.json.*;

final class AppUpdate {
    private static final String REPO = "knowaywood/ssh-keeper";
    private static String apkName(boolean x86) {
        return x86 ? "ssh-keeper-android-x86_64.apk" : "ssh-keeper-android.apk";
    }
    private static final int MAX_SIZE = 128 * 1024 * 1024;
    static final int SOURCE_PERMISSION = 51;
    private final Activity activity;
    private final Runnable refresh;
    private final PackageInfo installed;
    private String phase = "idle";
    private int progress;
    private Release release;
    private File ready;
    private volatile boolean cancelled;

    AppUpdate(Activity activity, Runnable refresh) {
        this.activity = activity;
        this.refresh = refresh;
        try {
            installed = activity.getPackageManager().getPackageInfo(activity.getPackageName(),
                PackageManager.GET_SIGNING_CERTIFICATES);
        } catch (PackageManager.NameNotFoundException e) { throw new IllegalStateException(e); }
    }

    JSONObject snapshot() throws JSONException {
        return new JSONObject().put("installed", installed.versionName == null ? "" : installed.versionName)
            .put("phase", phase).put("progress", progress).put("latest", release == null ? "" : release.version);
    }

    static final class Release {
        final String version, digest;
        final long size;
        Release(String version, JSONObject file) throws Exception {
            if (!version.matches("[0-9]+[.][0-9]+[.][0-9]+")) throw new IOException();
            this.version = version;
            size = file.getLong("size");
            digest = file.getString("digest");
            if (size < 1 || size > MAX_SIZE || !digest.matches("sha256:[a-f0-9]{64}")) throw new IOException();
        }
        static Release fromApi(JSONObject info, boolean x86) throws Exception {
            String tag = info.getString("tag_name");
            if (info.optBoolean("draft") || info.optBoolean("prerelease") || !tag.startsWith("v"))
                throw new IOException();
            JSONArray assets = info.getJSONArray("assets");
            for (int i = 0; i < assets.length(); i++) {
                JSONObject file = assets.getJSONObject(i);
                if (apkName(x86).equals(file.optString("name"))) return new Release(tag.substring(1), file);
            }
            if (x86) return null; // Optional build, not published for every release.
            throw new IOException("Missing Android package");
        }
        boolean newer(String local) {
            String[] from = local.split("[-.]"), to = version.split("[.]");
            for (int i = 0; i < 3; i++) {
                int order = Integer.compare(Integer.parseInt(to[i]), Integer.parseInt(from[i]));
                if (order != 0) return order > 0;
            }
            return local.contains("-");
        }
    }

    private void state(String next) {
        phase = next;
        refresh.run();
    }

    private void post(Runnable action) {
        activity.runOnUiThread(() -> {
            if (!activity.isDestroyed() && !activity.isFinishing()) action.run();
        });
    }

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(20000);
        connection.setRequestProperty("User-Agent", "SSH-Keeper-Android");
        connection.setRequestProperty("Accept-Encoding", "identity");
        return connection;
    }

    private JSONObject metadata(String url) throws Exception {
        HttpURLConnection api = open(url);
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (InputStream in = api.getInputStream()) {
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) {
                if (data.size() + n > 1024 * 1024) throw new IOException();
                data.write(buffer, 0, n);
            }
        } finally { api.disconnect(); }
        return new JSONObject(data.toString("UTF-8"));
    }

    private Release latest() throws Exception {
        String api = "https://api.github.com/repos/" + REPO + "/releases/latest";
        // latest.json describes the default ARM64 download only.
        if (BuildConfig.IS_X86_64) return Release.fromApi(metadata(api), true);
        try {
            JSONObject manifest = metadata("https://github.com/" + REPO + "/releases/latest/download/latest.json");
            String version = manifest.getString("version");
            // Older desktop manifests had no APK metadata.
            if (!manifest.has("android") && version.equals(installed.versionName)) return null;
            return new Release(version, manifest.getJSONObject("android"));
        } catch (Exception unavailable) {
            return Release.fromApi(metadata(api), false);
        }
    }

    void check() {
        if (phase.equals("checking") || phase.equals("downloading") || phase.equals("ready")) return;
        state("checking");
        new Thread(() -> {
            try {
                Release next = latest();
                boolean newer = next != null && next.newer(installed.versionName);
                post(() -> { release = next; state(newer ? "available" : "current"); });
            } catch (Exception e) { post(() -> state("check_failed")); }
        }, "check-update").start();
    }

    void cancel() { cancelled = true; }

    void download() {
        if (activity.getPackageName().endsWith(".preview")) { state("preview"); return; }
        if (!phase.equals("available") && !phase.equals("download_failed")) return;
        cancelled = false;
        progress = 0;
        state("downloading");
        new Thread(() -> {
            File file = null;
            try {
                File dir = new File(activity.getCacheDir(), "updates");
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException();
                File[] stale = dir.listFiles((folder, name) -> name.startsWith("keeper-") && name.endsWith(".apk"));
                if (stale != null) for (File old : stale)
                    if (old.lastModified() < System.currentTimeMillis() - 86400000L) old.delete();
                file = File.createTempFile("keeper-", ".apk", dir);
                HttpURLConnection apk = open("https://github.com/" + REPO + "/releases/download/v" + release.version + "/" + apkName(BuildConfig.IS_X86_64));
                try (InputStream in = apk.getInputStream(); OutputStream out = new FileOutputStream(file)) {
                    MessageDigest hash = MessageDigest.getInstance("SHA-256");
                    byte[] buffer = new byte[65536];
                    int total = 0, n, last = 0;
                    while ((n = in.read(buffer)) != -1) {
                        total += n;
                        if (cancelled || total > release.size) throw new IOException();
                        hash.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                        int percent = (int)(100L * total / release.size);
                        if (percent >= last + 5) {
                            last = percent;
                            post(() -> { progress = percent; refresh.run(); });
                        }
                    }
                    String digest = String.format(Locale.ROOT, "sha256:%064x", new java.math.BigInteger(1, hash.digest()));
                    if (total != release.size || !digest.equals(release.digest)) throw new IOException();
                } finally { apk.disconnect(); }
                PackageInfo candidate = activity.getPackageManager().getPackageArchiveInfo(file.getPath(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
                if (!matches(installed, candidate, release.version)) throw new IOException();
                File verified = file;
                activity.runOnUiThread(() -> {
                    if (cancelled || activity.isDestroyed() || activity.isFinishing()) {
                        verified.delete();
                        post(() -> state("available"));
                    } else { ready = verified; state("ready"); }
                });
            } catch (Exception e) {
                if (file != null) file.delete();
                post(() -> state(cancelled ? "available" : "download_failed"));
            }
        }, "download-apk").start();
    }

    static boolean matches(PackageInfo local, PackageInfo candidate, String version) {
        return candidate != null && local.packageName.equals(candidate.packageName)
            && version.equals(candidate.versionName) && candidate.getLongVersionCode() > local.getLongVersionCode()
            && candidate.signingInfo != null && local.signingInfo != null
            && local.signingInfo.getApkContentsSigners() != null
            && local.signingInfo.getApkContentsSigners().length > 0
            && Arrays.equals(local.signingInfo.getApkContentsSigners(), candidate.signingInfo.getApkContentsSigners());
    }

    void install(boolean requestPermission) {
        if (!phase.equals("ready")) return;
        if (ready == null || !ready.isFile()) { state("download_failed"); return; }
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            if (requestPermission) activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + activity.getPackageName())), SOURCE_PERMISSION);
            return;
        }
        Uri uri = FileProvider.getUriForFile(activity, activity.getPackageName() + ".updates", ready);
        activity.startActivity(new Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
    }
}
