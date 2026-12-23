package io.sshkeeper.mobile;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.webkit.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import org.json.*;

public final class MainActivity extends TauriActivity implements ShellService.Listener {
    private int BG = 0xff0b1220, PANEL = 0xff192539, WHITE = 0xffedf4ff,
        MUTED = 0xffaabbd2, MINT = 0xff5eead4;
    private SharedPreferences hosts, settings;
    private ShellService service;
    private LinearLayout root;
    private WebView terminal, dashboard;
    private boolean light;
    private FileBrowser browser;
    private ShellService.Tab displayed;
    private TextView state;
    private boolean loaded;
    private AlertDialog trust;
    private final ServiceConnection binding = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((ShellService.Local) binder).service();
            service.attach(MainActivity.this);
            changed();
        }
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            home();
        }
    };

    @Override public void onCreate(Bundle saved) {
        settings = getSharedPreferences("settings", MODE_PRIVATE);
        int theme = settings.getInt("theme", 0);
        light = theme == 1 || (theme == 2 && (getResources().getConfiguration().uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_NO);
        setTheme(light ? R.style.KeeperLight : R.style.KeeperDark);
        if (light) {
            BG = 0xffeef3f8; PANEL = 0xffffffff; WHITE = 0xff13243a;
            MUTED = 0xff495e76; MINT = 0xff007569;
        }
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setDecorFitsSystemWindows(false);
        hosts = getSharedPreferences("accounts", MODE_PRIVATE);
        root = column();
        root.setBackgroundColor(BG);
        findViewById(android.R.id.content).setOnApplyWindowInsetsListener((v, insets) -> {
            Insets pad = insets.getInsets(WindowInsets.Type.systemBars() |
                WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(pad.left, pad.top, pad.right, pad.bottom);
            return WindowInsets.CONSUMED;
        });
        root.setClickable(true);
        bindService(new Intent(this, ShellService.class), binding, BIND_AUTO_CREATE);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
    }

    @Override public void onWebViewCreate(WebView web) {
        dashboard = web;
        web.setBackgroundColor(BG);
        web.post(() -> {
            if (displayed != null && !isDestroyed()) attachTerminal();
        });
    }

    private void attachTerminal() {
        if (root.getParent() == null) addContentView(root, new ViewGroup.LayoutParams(-1, -1));
        root.bringToFront();
        if (dashboard != null) dashboard.setVisibility(View.GONE);
    }

    @Override public void onDestroy() {
        if (service != null) service.attach(null);
        unbindService(binding);
        closeView();
        super.onDestroy();
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private LinearLayout column() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }
    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }
    private void pad(View v, int x, int y) { v.setPadding(dp(x), dp(y), dp(x), dp(y)); }
    private GradientDrawable background(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(12));
        return d;
    }
    private TextView label(String text, int size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        pad(t, 4, 6);
        return t;
    }
    private Button button(String name, Runnable action) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(name);
        b.setTextColor(MINT);
        b.setBackground(background(PANEL));
        b.setMinWidth(dp(48));
        b.setMinimumWidth(dp(48));
        pad(b, 8, 8);
        if (action != null) b.setOnClickListener(v -> action.run());
        return b;
    }
    private void grow(LinearLayout parent, View v) {
        parent.addView(v, new LinearLayout.LayoutParams(0, -2, 1));
    }
    private EditText field(LinearLayout form, String hint, String value, int type) {
        EditText edit = new EditText(this);
        edit.setHint(hint);
        edit.setSingleLine(true);
        edit.setInputType(type);
        edit.setText(value);
        edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        form.addView(edit);
        return edit;
    }
    private static final int SECRET = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
    private String value(EditText field) { return field.getText().toString().trim(); }
    private void message(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }
    private void closeView() {
        if (trust != null) { trust.dismiss(); trust = null; }
        if (browser != null) { browser.close(); browser = null; }
        displayed = null;
        root.removeAllViews();
        if (terminal != null) { terminal.destroy(); terminal = null; }
        loaded = false;
    }

    private int interval(JSONObject h) {
        return settings.getBoolean("enabled", true)
            ? h.optInt("interval", settings.getInt("interval", 60)) : 0;
    }
    private int misses(JSONObject h) {
        return h.optInt("misses", settings.getInt("misses", 3));
    }
    private void preferences() {
        LinearLayout form = column();
        pad(form, 20, 8);
        CheckBox enabled = new CheckBox(this);
        enabled.setText("Enable SSH keepalive");
        enabled.setChecked(settings.getBoolean("enabled", true));
        form.addView(enabled);
        form.addView(label("Default interval (seconds)", 14, MUTED));
        EditText seconds = field(form, "60", String.valueOf(settings.getInt("interval", 60)), 2);
        form.addView(label("Maximum missed replies", 14, MUTED));
        EditText count = field(form, "3", String.valueOf(settings.getInt("misses", 3)), 2);
        form.addView(label("Turning this off disables keepalive for all hosts. Turning it back on restores custom intervals.", 13, MUTED));
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Global keepalive").setView(form)
            .setNegativeButton("Cancel", null).setPositiveButton("Save", null).show();
        dialog.getButton(-1).setOnClickListener(v -> {
            try {
                int s = Integer.parseInt(value(seconds)), n = Integer.parseInt(value(count));
                if (s < 1 || s > 86400 || n < 1 || n > 1000) throw new NumberFormatException();
                settings.edit().putBoolean("enabled", enabled.isChecked()).putInt("interval", s)
                    .putInt("misses", n).apply();
                dialog.dismiss();
                home();
            } catch (NumberFormatException e) { message("Use 1–86400 seconds and 1–1000 missed replies."); }
        });
    }

    private static final int OPEN_BACKUP = 13, SAVE_BACKUP = 14;
    private byte[] pendingBackup;
    private boolean backupBusy;

    private void backupMenu() {
        new AlertDialog.Builder(this).setTitle("Backup & transfer")
            .setMessage("Import a desktop .sshk.json file or an encrypted .sshk backup. Android exports are encrypted. Each saved password requires device verification.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Import", (d,w) -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), OPEN_BACKUP))
            .setPositiveButton("Export", (d,w) -> backupPassword(null)).show();
    }

    private void backupPassword(android.net.Uri source) {
        boolean exporting = source == null;
        if (exporting && hosts.getAll().isEmpty()) { message("No accounts to export"); return; }
        LinearLayout form = column();
        pad(form, 20, 8);
        form.addView(label(exporting ? "Choose a separate passphrase of at least 12 characters. It cannot be recovered."
            : "Only import backups you trust. Enter the passphrase used to export this file.", 14, MUTED));
        EditText phrase = field(form, "Backup passphrase", "", SECRET);
        EditText repeat = exporting ? field(form, "Confirm backup passphrase", "", SECRET) : null;
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(exporting ? "Export encrypted backup" : "Import encrypted backup")
            .setView(form).setNegativeButton("Cancel", null).setPositiveButton("Continue", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(-1).setOnClickListener(v -> {
            String pass = phrase.getText().toString();
            String trimmed = pass.trim();
            if (exporting && trimmed.codePointCount(0, trimmed.length()) < 12) {
                phrase.setError("Use at least 12 characters"); return;
            }
            if (exporting && !pass.contentEquals(repeat.getText())) { repeat.setError("Passphrases do not match"); return; }
            if (pass.isEmpty() || backupBusy) return;
            phrase.setText("");
            if (repeat != null) repeat.setText("");
            dialog.dismiss();
            new Transfer(pass.toCharArray(), source).prepare();
        });
    }

    private void writeBackup(android.net.Uri uri, byte[] data) {
        backupBusy = true;
        new Thread(() -> {
            boolean ok = false;
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                out.write(data);
                ok = true;
            } catch (Exception e) { ok = false; }
            String result = ok ? "Encrypted backup exported" : "Could not write backup. Export again.";
            runOnUiThread(() -> { backupBusy = false; if (!isDestroyed()) message(result); });
        }, "backup-write").start();
    }

    private final class Transfer {
        final char[] pass;
        final android.net.Uri source;
        final Map<String, ?> original = hosts.getAll(), prefs = settings.getAll();
        Backup plan;
        Iterator<String> pending;

        Transfer(char[] pass, android.net.Uri source) {
            this.pass = pass;
            this.source = source;
        }

        void stop(String reason) {
            backupBusy = false;
            Arrays.fill(pass, '\0');
            if (plan != null) for (JSONObject entry : plan.secrets.values()) entry.remove("password");
            if (reason != null && !isDestroyed()) message(reason);
        }

        void prepare() {
            backupBusy = true;
            new Thread(() -> {
                try {
                    if (source == null) plan = Backup.export(original, prefs);
                    else {
                        ByteArrayOutputStream file = new ByteArrayOutputStream();
                        try (InputStream in = getContentResolver().openInputStream(source)) {
                            byte[] buffer = new byte[8192];
                            int n;
                            while ((n = in.read(buffer)) != -1) {
                                if (file.size() + n > Backup.LIMIT) throw new IOException();
                                file.write(buffer, 0, n);
                            }
                        }
                        String text = file.toString("UTF-8");
                        if (Backup.encrypted(text) && pass.length == 0) {
                            runOnUiThread(() -> {
                                stop(null);
                                if (!isDestroyed() && !isFinishing()) backupPassword(source);
                            });
                            return;
                        }
                        plan = Backup.preview(Backup.open(text, pass), original);
                        Arrays.fill(pass, '\0');
                    }
                    runOnUiThread(this::confirm);
                } catch (Exception e) {
                    runOnUiThread(() -> stop(source == null ? "Export failed. Check accounts and jump hosts."
                        : "Import failed. Check the passphrase and file format (16 MiB limit)."));
                }
            }, "backup-read").start();
        }

        void confirm() {
            if (isDestroyed() || isFinishing()) { stop(null); return; }
            if (plan.accounts.isEmpty()) { stop("No new accounts or passwords. Skipped " + plan.skipped + " entries."); return; }
            pending = plan.secrets.keySet().iterator();
            String summary = source == null ? "Export " + plan.accounts.size() + " accounts"
                : "Add " + plan.added + " accounts, skip " + plan.skipped + " duplicate or unsupported entries. Existing settings and passwords will be kept. Check addresses and jump hosts.";
            StringBuilder list = new StringBuilder(summary).append("\nPasswords to verify: ").append(plan.secrets.size())
                .append(". Canceling verification stops the entire transfer.\n");
            plan.accounts.forEach((key, h) -> list.append("\n").append(key)
                .append(h.has("jump") ? " via " + h.optString("jump") : ""));
            if (source != null && pass.length == 0)
                list.insert(0, "This file contains readable passwords. Only import files you trust. Delete it after transfer.\n\n");
            new AlertDialog.Builder(MainActivity.this).setTitle(source == null ? "Confirm export" : "Confirm import")
                .setMessage(list).setOnCancelListener(d -> stop(null)).setNegativeButton("Cancel", (d,w) -> stop(null))
                .setPositiveButton("Continue", (d,w) -> {
                    if (source == null && !pending.hasNext()) Vault.verifyExport(MainActivity.this, this::next, this::stop);
                    else next();
                }).show();
        }

        void next() {
            if (isDestroyed() || isFinishing()) { stop(null); return; }
            if (!pending.hasNext()) {
                if (source == null) encrypt(); else commit();
                return;
            }
            String key = pending.next();
            JSONObject entry = plan.secrets.get(key), h = plan.accounts.get(key);
            try {
                byte[] input = source == null ? Base64.getDecoder().decode(h.getString("secret"))
                    : entry.remove("password").toString().getBytes(StandardCharsets.UTF_8);
                Vault.authenticate(MainActivity.this, key, input, source != null, bytes -> {
                    try {
                        if (source == null) entry.put("password", new String(bytes, StandardCharsets.UTF_8));
                        else h.put("secret", Base64.getEncoder().encodeToString(bytes));
                        new Handler(Looper.getMainLooper()).post(this::next);
                    } catch (JSONException error) { stop("Could not convert password"); }
                    finally { Arrays.fill(bytes, (byte) 0); }
                }, this::stop);
            } catch (Exception error) { stop("Could not read password"); }
        }

        void commit() {
            if (!original.equals(hosts.getAll()) || !prefs.equals(settings.getAll())) { stop("Accounts changed. Import again."); return; }
            SharedPreferences.Editor updates = hosts.edit(), flags = settings.edit();
            plan.accounts.forEach((key, h) -> updates.putString(key, h.toString()));
            plan.secrets.forEach((key, entry) -> flags.putBoolean("paused:" + key, entry.optBoolean("paused")));
            flags.apply();
            updates.apply();
            stop("Added " + plan.added + " accounts and restored " + plan.secrets.size() + " passwords");
            home();
        }

        void encrypt() {
            new Thread(() -> {
                try {
                    byte[] encrypted = Backup.seal(plan.entries, pass);
                    runOnUiThread(() -> {
                        stop(null);
                        if (isDestroyed() || isFinishing()) return;
                        pendingBackup = encrypted;
                        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                            .putExtra(Intent.EXTRA_TITLE, "ssh-keeper.sshk"), SAVE_BACKUP);
                    });
                } catch (Exception error) { runOnUiThread(() -> stop("Encryption failed. Check the backup size (16 MiB limit).")); }
            }, "backup-encrypt").start();
        }
    }

    private void files() {
        new AlertDialog.Builder(this).setTitle("OpenSSH config")
            .setMessage("Transfer aliases, addresses, users, ports, keepalive and single-hop ProxyJump aliases. This excludes passwords, notes, private keys and fingerprints. Import skips existing accounts, wildcards, unresolved proxies and entries without a username.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Import", (d,w) -> startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 10))
            .setPositiveButton("Export", (d,w) -> startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain").putExtra(Intent.EXTRA_TITLE, "ssh_config"), 11))
            .show();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == OPEN_BACKUP || request == SAVE_BACKUP) {
            byte[] bytes = pendingBackup;
            pendingBackup = null;
            if (result == RESULT_OK && data != null && data.getData() != null) {
                if (request == OPEN_BACKUP) new Transfer(new char[0], data.getData()).prepare();
                else if (bytes != null) writeBackup(data.getData(), bytes);
                else message("Backup interrupted. Export again.");
            }
            return;
        }
        if (request == FileBrowser.UPLOAD || request == FileBrowser.DOWNLOAD) {
            if (browser != null && result == RESULT_OK && data != null) browser.picked(request, data.getData());
            return;
        }
        if (request == 12) {
            JSONObject h = keyTarget;
            keyTarget = null;
            if (h != null && result == RESULT_OK && data != null && data.getData() != null) keyLogin(h, data.getData());
            return;
        }
        if ((request != 10 && request != 11) || result != RESULT_OK || data == null || data.getData() == null) return;
        new Thread(() -> {
            try {
                if (request == 10) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    try (InputStream in = getContentResolver().openInputStream(data.getData())) {
                        byte[] buffer = new byte[8192];
                        int n;
                        while ((n = in.read(buffer)) != -1) {
                            if (bytes.size() + n > 1024 * 1024) throw new IOException("File exceeds 1 MiB");
                            bytes.write(buffer, 0, n);
                        }
                    }
                    SshConfig config = new SshConfig(bytes.toString("UTF-8"));
                    runOnUiThread(() -> preview(config));
                } else {
                    List<SshConfig.Entry> entries = new ArrayList<>();
                    for (String id : new TreeSet<>(hosts.getAll().keySet())) {
                        JSONObject h = new JSONObject(hosts.getString(id, ""));
                        SshConfig.Entry e = new SshConfig.Entry();
                        e.alias = h.optString("name");
                        e.host = h.getString("host");
                        e.port = h.getInt("port");
                        e.user = h.getString("user");
                        e.interval = interval(h);
                        e.misses = misses(h);
                        if (h.has("jump")) e.jump = h.getString("jump");
                        entries.add(e);
                    }
                    String text = SshConfig.export(entries);
                    try (OutputStream out = getContentResolver().openOutputStream(data.getData(), "wt")) {
                        out.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                    runOnUiThread(() -> message("Exported " + entries.size() + " accounts"));
                }
            } catch (Exception e) { runOnUiThread(() -> message("Config file error · " + e.getMessage())); }
        }, "config-io").start();
    }

    private void preview(SshConfig config) {
        if (isDestroyed() || isFinishing() || service == null || service.active()) return;
        int total = config.entries.size() + config.skipped;
        config.entries.keySet().removeAll(hosts.getAll().keySet());
        if (config.entries.isEmpty()) { message("No new accounts. Skipped " + total + " entries."); return; }
        if (config.entries.size() > 500) { message("Split the file into batches of up to 500 accounts."); return; }
        List<String> preview = new ArrayList<>();
        for (SshConfig.Entry e : config.entries.values())
            preview.add(e.id() + (e.jump == null ? "" : " via " + e.jump));
        new AlertDialog.Builder(this).setTitle("Add " + config.entries.size() + " accounts")
            .setMessage("Existing accounts will be kept. Skipping " + (total - config.entries.size()) + " entries. Check addresses before connecting.\n\n"
                + String.join("\n", preview))
            .setNegativeButton("Cancel", null).setPositiveButton("Import", (d,w) -> {
                SharedPreferences.Editor editor = hosts.edit();
                try {
                    for (SshConfig.Entry e : config.entries.values()) {
                        if (hosts.contains(e.id())) continue;
                        JSONObject h = new JSONObject().put("name", e.alias).put("user", e.user)
                            .put("host", e.host).put("port", e.port);
                        if (e.jump != null) h.put("jump", e.jump);
                        if (e.interval >= 0) h.put("interval", e.interval);
                        if (e.misses >= 0) h.put("misses", e.misses);
                        editor.putString(e.id(), h.toString());
                    }
                    editor.apply();
                    home();
                } catch (JSONException ex) { message("Import failed"); }
            }).show();
    }

    private void more() {
        String version;
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; }
        catch (Exception e) { version = ""; }
        final String installed = version;
        String[] themes = {"Dark", "Light", "System"};
        int mode = settings.getInt("theme", 0);
        new AlertDialog.Builder(this).setTitle("SSH Keeper · " + version)
            .setItems(new String[]{"Appearance · " + themes[mode], "Check for updates", "Terminal font size"}, (d, choice) -> {
                if (choice == 0) {
                    new AlertDialog.Builder(this).setTitle("Appearance")
                        .setSingleChoiceItems(themes, mode, (dialog, index) -> {
                            settings.edit().putInt("theme", index).apply();
                            dialog.dismiss();
                            recreate();
                        }).show();
                } else if (choice == 1) checkUpdates(installed);
                else new AlertDialog.Builder(this).setTitle("Terminal font size")
                    .setSingleChoiceItems(new String[]{"Small · 11", "Default · 13", "Large · 15", "Extra large · 17"},
                        settings.getInt("font", 1), (dialog, index) -> {
                            settings.edit().putInt("font", index).apply();
                            dialog.dismiss();
                        }).show();
            }).show();
    }

    private void checkUpdates(String installed) {
        message("Checking GitHub releases…");
        new Thread(() -> {
            java.net.HttpURLConnection api = null;
            try {
                api = (java.net.HttpURLConnection) new java.net.URL(
                    "https://api.github.com/repos/knowaywood/ssh-keeper/releases/latest").openConnection();
                api.setConnectTimeout(10000);
                api.setReadTimeout(10000);
                api.setRequestProperty("User-Agent", "SSH-Keeper-Android");
                StringBuilder body = new StringBuilder();
                try (BufferedReader in = new BufferedReader(new InputStreamReader(api.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        body.append(line);
                        if (body.length() > 1024 * 1024) throw new IOException();
                    }
                }
                JSONObject release = new JSONObject(body.toString());
                String tag = release.getString("tag_name");
                if (!tag.matches("v[0-9]+[.][0-9]+[.][0-9]+")) throw new IOException();
                JSONArray assets = release.getJSONArray("assets");
                boolean apk = false;
                for (int i = 0; i < assets.length(); i++)
                    if ("ssh-keeper-android.apk".equals(assets.getJSONObject(i).optString("name"))) apk = true;
                if (!apk) throw new IOException("No APK available for this release");
                String[] local = installed.split("[-.]"), remote = tag.substring(1).split("[.]");
                int comparison = 0;
                for (int i = 0; i < 3 && comparison == 0; i++)
                    comparison = Integer.compare(Integer.parseInt(remote[i]), Integer.parseInt(local[i]));
                boolean newer = comparison > 0 || (comparison == 0 && installed.contains("-"));
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    if (!newer) { message("No newer stable version · Latest release " + tag); return; }
                    new AlertDialog.Builder(this).setTitle("New version available · " + tag)
                        .setMessage("Installed version " + installed + ". View release notes and download the Android APK on GitHub.")
                        .setNegativeButton("Cancel", null).setPositiveButton("View release", (d,w) -> {
                            try { startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(
                                "https://github.com/knowaywood/ssh-keeper/releases/tag/" + tag))); }
                            catch (ActivityNotFoundException e) { message("No browser available"); }
                        }).show();
                });
            } catch (Exception ex) { runOnUiThread(() -> message("Could not check for Android updates. Try again later.")); }
            finally { if (api != null) api.disconnect(); }
        }, "check-updates").start();
    }

    private void home() {
        closeView();
        if (root.getParent() != null) ((ViewGroup) root.getParent()).removeView(root);
        if (dashboard != null) {
            dashboard.setVisibility(View.VISIBLE);
            dashboard.evaluateJavascript("window.dispatchEvent(new Event('keeper-refresh'))", null);
        }
    }

    private JSONObject keepalive(JSONObject h) throws JSONException {
        int seconds = h.optInt("interval", settings.getInt("interval", 60));
        return new JSONObject().put("enabled", settings.getBoolean("enabled", true) && seconds > 0)
            .put("server_alive_interval", seconds).put("server_alive_count_max", misses(h))
            .put("tcp_keep_alive", true);
    }

    // Explicitly allow only public fields. Never serialize a stored record to the WebView.
    JSONObject snapshot() throws JSONException {
        JSONArray accounts = new JSONArray(), sessions = new JSONArray();
        for (String id : new TreeSet<>(hosts.getAll().keySet())) {
            try {
                JSONObject h = new JSONObject(hosts.getString(id, ""));
                if (!id.equals(identity(h))) continue;
                JSONObject profile = new JSONObject().put("alias", h.optString("name", id))
                    .put("hostname", h.getString("host")).put("user", h.getString("user"))
                    .put("port", h.getInt("port")).put("notes", h.optString("notes"));
                if (h.has("jump")) profile.put("proxy_jump", h.getString("jump"));
                if (h.has("interval") || h.has("misses")) profile.put("keepalive", keepalive(h));
                accounts.put(new JSONObject().put("profile", profile).put("saved", h.has("secret"))
                    .put("paused", settings.getBoolean("paused:" + id, false)));
            } catch (JSONException ignored) { /* Other accounts remain usable. */ }
        }
        if (service != null) {
            for (ShellService.Tab tab : service.tabs)
                sessions.put(new JSONObject().put("id", tab.id).put("address", tab.address).put("status", tab.status));
        }
        return new JSONObject().put("accounts", accounts).put("sessions", sessions)
            .put("defaults", keepalive(new JSONObject())).put("theme", light ? "light" : "dark")
            .put("ready", service != null).put("status", service == null ? null : service.status);
    }

    void perform(String action, String id) throws JSONException {
        if (service == null || service.active()) throw new IllegalStateException();
        if (backupBusy) { message("Backup in progress. Please wait."); return; }
        switch (action) {
            case "backup": backupMenu(); return;
            case "add": edit(null, new JSONObject()); return;
            case "settings": more(); return;
            case "keepalive": preferences(); return;
            case "config": files(); return;
            case "session":
                for (ShellService.Tab tab : service.tabs) {
                    if (tab.id.equals(id)) { service.select(tab); return; }
                }
                throw new IllegalArgumentException();
        }
        JSONObject h = new JSONObject(hosts.getString(id, ""));
        if (!id.equals(identity(h))) throw new IllegalArgumentException();
        switch (action) {
            case "edit": edit(id, h); break;
            case "connect": login(h); break;
            case "key": chooseKey(h); break;
            case "reveal":
                if (!h.has("secret")) throw new IllegalArgumentException();
                unlock(h, bytes -> {
                    TextView text = label(new String(bytes, StandardCharsets.UTF_8), 18, WHITE);
                    Arrays.fill(bytes, (byte) 0);
                    pad(text, 24, 16);
                    AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Saved password")
                        .setView(text).setPositiveButton("Close", null).create();
                    dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                    dialog.show();
                    text.postDelayed(() -> { text.setText(""); dialog.dismiss(); }, 15000);
                });
                break;
            default: throw new IllegalArgumentException();
        }
    }

    private String identity(JSONObject h) {
        return h.optString("user") + "@" + h.optString("host") + ":" + h.optInt("port");
    }
    private void edit(String id, JSONObject old) {
        LinearLayout form = column();
        pad(form, 20, 6);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        EditText name = field(form, "Name (optional)", old.optString("name"), 1);
        EditText host = field(form, "IP or hostname", old.optString("host"), 1);
        EditText port = field(form, "Port", old.optString("port", "22"), 2);
        EditText user = field(form, "Username", old.optString("user"), 1);
        ArrayList<String> gateways = new ArrayList<>();
        gateways.add("Direct connection");
        for (String candidate : new TreeSet<>(hosts.getAll().keySet())) {
            try {
                JSONObject gateway = new JSONObject(hosts.getString(candidate, ""));
                if (!candidate.equals(id) && gateway.has("secret") && !gateway.has("jump")) gateways.add(candidate);
            } catch (JSONException ignored) {}
        }
        String previous = old.optString("jump");
        if (!previous.isEmpty() && !gateways.contains(previous)) gateways.add(previous);
        form.addView(label("Jump host · Choose a direct account with a saved password", 13, MUTED));
        Spinner gateway = new Spinner(this);
        gateway.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, gateways));
        gateway.setSelection(Math.max(0, gateways.indexOf(previous)));
        form.addView(gateway);
        EditText password = field(form, old.has("secret") ? "Leave blank to keep password" : "Password (optional)", "", SECRET);
        CheckBox clear = new CheckBox(this);
        clear.setText("Remove saved password");
        if (old.has("secret")) form.addView(clear);
        EditText notes = field(form, "Notes (optional)", old.optString("notes"), 1);
        form.addView(label("Keepalive interval in seconds and missed replies. Leave blank for global defaults or set interval to 0 to disable.", 13, MUTED));
        EditText interval = field(form, "Interval (global default)", old.optString("interval"), 2);
        EditText count = field(form, "Missed replies (global default)", old.optString("misses"), 2);
        if (id != null) {
            SharedPreferences pins = getSharedPreferences("pins", MODE_PRIVATE);
            String endpoint = old.optString("host") + ":" + old.optInt("port");
            String fingerprint = pins.getString(endpoint, null);
            if (fingerprint != null) {
                form.addView(button("Host key fingerprint", () -> new AlertDialog.Builder(this)
                    .setTitle(endpoint).setMessage(fingerprint +
                        "\n\nOnly remove this key after confirming the change with your administrator. This affects every account on this host and port.")
                    .setNegativeButton("Close", null).setPositiveButton("Remove trust", (d, w) -> {
                        pins.edit().remove(endpoint).apply();
                        message("Verify the fingerprint next time you connect.");
                    }).show()));
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(id == null ? "Add Host" : "Edit Host")
            .setView(scroll).setNegativeButton("Cancel", null).setPositiveButton("Save", null);
        if (id != null) builder.setNeutralButton("Delete", (d, w) -> new AlertDialog.Builder(this)
            .setMessage("Delete " + identity(old) + " and its saved password?")
            .setNegativeButton("Cancel", null).setPositiveButton("Delete", (a, b) -> {
                hosts.edit().remove(id).apply();
                settings.edit().remove("paused:" + id).apply();
                home();
            }).show());
        AlertDialog dialog = builder.create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(-1).setOnClickListener(v -> {
            try {
                int p = Integer.parseInt(value(port)), seconds = value(interval).isEmpty() ? 0 : Integer.parseInt(value(interval));
                int n = value(count).isEmpty() ? 0 : Integer.parseInt(value(count));
                if (n < 0 || n > 1000) { message("Missed replies must be 0–1000."); return; }
                String address = value(host).toLowerCase(Locale.ROOT);
                if (p < 1 || p > 65535 || seconds < 0 || seconds > 86400 ||
                    !address.matches("[a-z0-9._:-]+") || !value(user).matches("[^@\\s]+")) {
                    message("Check the host, username, port and keepalive interval."); return;
                }
                JSONObject h = new JSONObject().put("user", value(user)).put("host", address)
                    .put("port", p).put("notes", value(notes));
                if (!value(interval).isEmpty()) h.put("interval", seconds);
                if (!value(count).isEmpty()) h.put("misses", n);
                h.put("name", value(name).isEmpty() ? identity(h) : value(name));
                String key = identity(h);
                if (gateway.getSelectedItemPosition() > 0) {
                    String via = gateway.getSelectedItem().toString();
                    if (via.equals(key)) { message("A host cannot be its own jump host."); return; }
                    h.put("jump", via);
                }
                if (!key.equals(id) && hosts.contains(key)) { message("Account already exists. Edit the existing entry."); return; }
                if (key.equals(id)) {
                    for (String field : new String[]{"identity_file", "remote_path"})
                        if (old.has(field)) h.put(field, old.getString(field));
                }
                Runnable save = () -> {
                    SharedPreferences.Editor editor = hosts.edit();
                    if (id != null) editor.remove(id);
                    editor.putString(key, h.toString()).apply();
                    if (clear.isChecked() || password.length() > 0 || !key.equals(id))
                        settings.edit().remove("paused:" + key).remove("paused:" + id).apply();
                    dialog.dismiss();
                    home();
                };
                if (password.length() > 0 && !clear.isChecked()) {
                    Vault.authenticate(this, key, password.getText().toString().getBytes(StandardCharsets.UTF_8),
                        true, blob -> {
                            try { h.put("secret", Base64.getEncoder().encodeToString(blob)); save.run(); }
                            catch (JSONException e) { message("Could not save account"); }
                        }, this::message);
                } else {
                    if (!clear.isChecked() && old.has("secret")) {
                        if (!key.equals(id)) { message("When changing targets, re-enter the password or select Remove saved password."); return; }
                        h.put("secret", old.getString("secret"));
                    }
                    save.run();
                }
            } catch (Exception e) { message("Check the port and keepalive interval."); }
        });
    }

    private void unlock(JSONObject h, Consumer<byte[]> action) {
        Vault.authenticate(this, identity(h), Base64.getDecoder().decode(h.optString("secret")),
            false, action, this::message);
    }
    private Connection.Login credentials(JSONObject h, byte[] password, byte[] key) {
        return new Connection.Login(h.optString("host"), h.optInt("port"), h.optString("user"),
            interval(h), misses(h), password, key);
    }

    private void connect(JSONObject h, byte[] password, String encrypted, boolean saved) {
        startLogin(h, credentials(h, password, null), encrypted, saved);
    }

    private void startLogin(JSONObject h, Connection.Login target, String encrypted, boolean saved) {
        if (isDestroyed() || service == null || service.active()) { target.clear(); return; }
        String via = h.optString("jump");
        if (via.isEmpty()) {
            service.connect(target, null, encrypted, saved);
            return;
        }
        try {
            JSONObject jump = new JSONObject(hosts.getString(via, ""));
            if (!jump.has("secret") || !jump.optString("jump").isEmpty() || via.equals(identity(h))
                || settings.getBoolean("paused:" + via, false)) {
                throw new IllegalStateException();
            }
            Vault.authenticate(this, via, Base64.getDecoder().decode(jump.optString("secret")), false,
                bytes -> {
                    if (isDestroyed() || service == null || service.active()) {
                        target.clear();
                        Arrays.fill(bytes, (byte) 0);
                        return;
                    }
                    service.connect(target, credentials(jump, bytes, null), encrypted, saved);
                }, error -> { target.clear(); message(error); });
        } catch (Exception e) {
            target.clear();
            message("Jump host unavailable. Check the password and direct connection for " + via + ".");
        }
    }

    private JSONObject keyTarget;
    private void chooseKey(JSONObject h) {
        keyTarget = h;
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 12);
    }

    private void keyLogin(JSONObject h, android.net.Uri uri) {
        LinearLayout form = column();
        pad(form, 20, 8);
        form.addView(label("The selected key and passphrase are used only for this login.", 14, MUTED));
        EditText pw = field(form, "Key passphrase (optional)", "", SECRET);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(identity(h)).setView(form)
            .setNegativeButton("Cancel", null).setPositiveButton("Private key login", (d, w) -> {
                byte[] pass = pw.getText().toString().getBytes(StandardCharsets.UTF_8);
                pw.setText("");
                new Thread(() -> {
                    byte[] buffer = new byte[256 * 1024 + 1];
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        int size = 0;
                        while (size < buffer.length) {
                            int n = in.read(buffer, size, buffer.length - size);
                            if (n < 0) break;
                            size += n;
                        }
                        if (size == 0 || size == buffer.length) throw new IOException();
                        Connection.Login target = credentials(h, pass, Arrays.copyOf(buffer, size));
                        runOnUiThread(() -> startLogin(h, target, null, false));
                    } catch (Exception e) {
                        Arrays.fill(pass, (byte) 0);
                        runOnUiThread(() -> message("Cannot read private key. Choose a file up to 256 KiB."));
                    } finally { Arrays.fill(buffer, (byte) 0); }
                }, "key-reader").start();
            }).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private void login(JSONObject h) {
        String key = identity(h);
        boolean paused = settings.getBoolean("paused:" + key, false);
        if (h.has("secret") && !paused) {
            unlock(h, password -> connect(h, password, null, true));
            return;
        }
        LinearLayout form = column();
        pad(form, 20, 6);
        if (paused) form.addView(label("Last password rejected. Autofill paused.", 14, MUTED));
        EditText pw = field(form, "SSH password", "", SECRET);
        CheckBox remember = new CheckBox(this);
        remember.setText(h.has("secret") ? "Replace password and resume autofill after login" : "Save password after successful login");
        form.addView(remember);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(key).setView(form)
            .setNegativeButton("Cancel", null).setPositiveButton("Connect", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(-1).setOnClickListener(v -> {
            if (pw.length() == 0) { pw.setError("Enter a password"); return; }
            byte[] password = pw.getText().toString().getBytes(StandardCharsets.UTF_8);
            pw.setText("");
            dialog.dismiss();
            if (!remember.isChecked()) { connect(h, password, null, false); return; }
            // Only the encrypted candidate crosses into the login result handler.
            Vault.authenticate(this, key, password.clone(), true,
                blob -> connect(h, password, Base64.getEncoder().encodeToString(blob), false),
                error -> { Arrays.fill(password, (byte) 0); message(error); });
        });
    }

    @Override public void changed() {
        if (!service.active()) { home(); return; }
        ShellService.Tab tab = service.selected;
        if (displayed != tab) showTerminal(tab);
        state.setText(tab.address + "\n" + tab.status);
        if (tab.pending != null && trust == null) {
            trust = new AlertDialog.Builder(this).setTitle("Verify host key")
                .setMessage(tab.verifying + "\n\n" + tab.pending +
                    "\n\nCheck this fingerprint with your administrator before connecting.")
                .setCancelable(false).setNegativeButton("Cancel", (d, w) -> tab.disconnect())
                .setPositiveButton("Trust and connect", (d, w) -> { trust = null; tab.approve(); }).show();
        }
    }

    @Override public void data(byte[] bytes) {
        if (terminal != null && loaded)
            terminal.evaluateJavascript("receive('" + Base64.getEncoder().encodeToString(bytes) + "')", null);
    }
    private void showTerminal(ShellService.Tab tab) {
        closeView();
        displayed = tab;
        attachTerminal();
        LinearLayout bar = row();
        pad(bar, 8, 4);
        state = label("", 14, MINT);
        state.setMaxLines(3);
        state.setEllipsize(android.text.TextUtils.TruncateAt.END);
        grow(bar, button("Hosts", () -> service.select(null)));
        root.addView(state);
        grow(bar, button("Files", () -> {
            if (!tab.ready) { message("Wait for the connection to finish"); return; }
            browser = new FileBrowser(this, tab);
            browser.browse(null);
        }));
        grow(bar, button("Disconnect", this::confirmClose));
        root.addView(bar);
        WebView web = new WebView(this);
        terminal = web;
        web.setBackgroundColor(0xff0b1220);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.getSettings().setBlockNetworkLoads(true);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest r) { return true; }
        });
        web.addJavascriptInterface(new Object() {
            @JavascriptInterface public void send(String text) {
                runOnUiThread(() -> { if (web == terminal) tab.send(text.getBytes(StandardCharsets.UTF_8)); });
            }
            @JavascriptInterface public void resize(int cols, int rows) {
                runOnUiThread(() -> { if (web == terminal) tab.resize(cols, rows); });
            }
            @JavascriptInterface public void loaded() {
                runOnUiThread(() -> {
                    if (web != terminal) return;
                    loaded = true;
                    web.evaluateJavascript("restore('" + Base64.getEncoder().encodeToString(tab.snapshot()) + "')", null);
                });
            }
        }, "Keeper");
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        web.loadUrl("file:///android_asset/terminal.html?size=" + (11 + 2 * settings.getInt("font", 1)));
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        LinearLayout keys = row();
        scroll.addView(keys);
        keys.addView(button("Keyboard", () -> {
            web.requestFocus();
            web.evaluateJavascript("keyboard()", v -> getSystemService(InputMethodManager.class)
                .showSoftInput(web, InputMethodManager.SHOW_IMPLICIT));
        }));
        String[] names = {"Esc", "Tab", "Ctrl+C", "Ctrl+D", "↑", "↓", "←", "→", "Enter"};
        String[] codes = {"\033", "\t", "\003", "\004", "\033[A", "\033[B", "\033[D", "\033[C", "\r"};
        for (int i = 0; i < codes.length; i++) {
            byte[] sequence = codes[i].getBytes(StandardCharsets.UTF_8);
            keys.addView(button(names[i], () -> tab.send(sequence)));
        }
        root.addView(scroll);
    }
    private void confirmClose() {
        ShellService.Tab tab = displayed;
        new AlertDialog.Builder(this).setMessage("Disconnect " + tab.address + "?").setNegativeButton("Cancel", null)
            .setPositiveButton("Disconnect", (d, w) -> tab.disconnect()).show();
    }
    @Override public void onBackPressed() {
        if (service != null && service.active()) service.select(null);
        else super.onBackPressed();
    }
}
