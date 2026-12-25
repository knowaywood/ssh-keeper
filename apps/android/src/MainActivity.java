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
    private int BG = 0xff0b1120, PANEL = 0xff111827, WHITE = 0xfff1f5f9,
        MUTED = 0xff94a3b8, ACCENT = 0xff93c5fd;
    private SharedPreferences hosts, settings;
    private AppUpdate update;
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
        int theme = settings.getInt("theme", 2);
        light = theme == 1 || (theme == 2 && (getResources().getConfiguration().uiMode
            & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_NO);
        setTheme(light ? R.style.KeeperLight : R.style.KeeperDark);
        if (light) {
            BG = 0xfff4f6fb; PANEL = 0xffffffff; WHITE = 0xff0f172a;
            MUTED = 0xff64748b; ACCENT = 0xff1d4ed8;
        }
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setDecorFitsSystemWindows(false);
        hosts = getSharedPreferences("accounts", MODE_PRIVATE);
        update = new AppUpdate(this, this::refreshDashboard);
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
        certificateResult = null;
        if (update != null) update.cancel();
        cancelKey();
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
        b.setTextColor(ACCENT);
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
    // Only keep a small, in-memory snapshot of a terminal the user has left.
    private void capturePreview() {
        if (displayed == null || !displayed.ready || terminal == null || !loaded || isDestroyed()
                || !settings.getBoolean("previews", false)) return;
        int width = terminal.getWidth(), height = terminal.getHeight();
        if (width < 1 || height < 1) return;
        float scale = Math.min(480f / width, 900f / height);
        Bitmap image = Bitmap.createBitmap(Math.max(1, Math.round(width * scale)),
            Math.max(1, Math.round(height * scale)), Bitmap.Config.RGB_565);
        try {
            Canvas canvas = new Canvas(image);
            canvas.scale(scale, scale);
            terminal.draw(canvas);
            ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
            if (image.compress(Bitmap.CompressFormat.JPEG, 75, jpeg))
                displayed.preview = Base64.getEncoder().encodeToString(jpeg.toByteArray());
        } catch (RuntimeException ignored) { displayed.preview = null; }
        finally { image.recycle(); }
    }

    private void closeView() {
        capturePreview();
        if (trust != null) { trust.dismiss(); trust = null; }
        if (browser != null) { browser.close(); browser = null; }
        displayed = null;
        root.removeAllViews();
        if (terminal != null) { terminal.destroy(); terminal = null; }
        loaded = false;
    }

    private int interval(JSONObject h) {
        return h.optBoolean("enabled", h.has("interval") || settings.getBoolean("enabled", true))
            ? h.optInt("interval", settings.getInt("interval", 60)) : 0;
    }
    private int misses(JSONObject h) {
        return h.optInt("misses", settings.getInt("misses", 3));
    }
    private static final String[] SHORTCUTS = {"Esc", "Tab", "Ctrl+C", "Ctrl+D", "↑", "↓", "←", "→", "Enter",
        "Ctrl+A", "Ctrl+E", "Ctrl+L", "Ctrl+R", "Ctrl+Z", "Home", "End", "PgUp", "PgDn", "/", "|", "~"};
    private static final String[] SEQUENCES = {"\033", "\t", "\003", "\004", "\033[A", "\033[B", "\033[D", "\033[C", "\r",
        "\001", "\005", "\014", "\022", "\032", "\033[H", "\033[F", "\033[5~", "\033[6~", "/", "|", "~"};

    private Set<String> shortcuts() {
        return settings.getStringSet("shortcuts", new HashSet<>(Arrays.asList(SHORTCUTS).subList(0, 9)));
    }

    private void editShortcuts() {
        Set<String> chosen = new HashSet<>(shortcuts());
        boolean[] selected = new boolean[SHORTCUTS.length];
        for (int i = 0; i < selected.length; i++) selected[i] = chosen.contains(SHORTCUTS[i]);
        new AlertDialog.Builder(this).setTitle("Keyboard shortcuts")
            .setMultiChoiceItems(SHORTCUTS, selected, (d, i, checked) -> {
                if (checked) chosen.add(SHORTCUTS[i]); else chosen.remove(SHORTCUTS[i]);
            }).setNegativeButton("Cancel", null).setPositiveButton("Save", (d, w) -> {
                settings.edit().putStringSet("shortcuts", chosen).apply();
                refreshDashboard();
            }).show();
    }

    private void togglePreviews() {
        if (settings.getBoolean("previews", false)) {
            settings.edit().putBoolean("previews", false).apply();
            for (ShellService.Tab tab : service.tabs) tab.preview = null;
            refreshDashboard();
            return;
        }
        new AlertDialog.Builder(this).setTitle("Show terminal previews?")
            .setMessage("Previews may show sensitive output on the Sessions tab. They stay in memory until you disconnect or turn previews off.")
            .setNegativeButton("Cancel", null).setPositiveButton("Enable", (d, w) -> {
                settings.edit().putBoolean("previews", true).apply();
                refreshDashboard();
            }).show();
    }

    private void preferences() {
        LinearLayout form = column();
        pad(form, 20, 8);
        CheckBox enabled = new CheckBox(this);
        enabled.setText("Enable SSH keepalive");
        enabled.setChecked(settings.getBoolean("enabled", true));
        form.addView(enabled);
        CheckBox tcp = new CheckBox(this);
        tcp.setText("TCP keepalive");
        tcp.setChecked(settings.getBoolean("tcp", true));
        form.addView(tcp);
        form.addView(label("Default interval (seconds)", 14, MUTED));
        EditText seconds = field(form, "60", String.valueOf(settings.getInt("interval", 60)), 2);
        form.addView(label("Maximum missed replies", 14, MUTED));
        EditText count = field(form, "3", String.valueOf(settings.getInt("misses", 3)), 2);
        LinearLayout presets = row();
        for (int[] preset : new int[][]{{60, 3}, {20, 10}, {120, 3}}) {
            grow(presets, button(preset[0] + "s × " + preset[1], () -> {
                enabled.setChecked(true);
                seconds.setText(String.valueOf(preset[0]));
                count.setText(String.valueOf(preset[1]));
            }));
        }
        form.addView(presets);
        form.addView(label("Hosts with custom intervals keep their own settings.", 13, MUTED));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Global keepalive").setView(scroll)
            .setNegativeButton("Cancel", null).setPositiveButton("Save", null).show();
        dialog.getButton(-1).setOnClickListener(v -> {
            try {
                int s = Integer.parseInt(value(seconds)), n = Integer.parseInt(value(count));
                if (s < 1 || s > 86400 || n < 1 || n > 1000) throw new NumberFormatException();
                settings.edit().putBoolean("enabled", enabled.isChecked()).putBoolean("tcp", tcp.isChecked()).putInt("interval", s)
                    .putInt("misses", n).apply();
                dialog.dismiss();
                home();
            } catch (NumberFormatException e) { message("Use 1–86400 seconds and 1–1000 missed replies."); }
        });
    }

    private static final int OPEN_BACKUP = 13, SAVE_BACKUP = 14;
    private byte[] pendingBackup;
    private boolean backupBusy;
    private String pendingRecovery;

    private void unlockBackup(android.net.Uri source, String id) {
        String recovery = settings.getString(id, null);
        if (recovery == null) { backupPassword(source); return; }
        new AlertDialog.Builder(this).setTitle("Unlock encrypted backup")
            .setMessage("Use your screen lock or fingerprint to unlock this backup on this phone.")
            .setNeutralButton("Enter code", (d,w) -> backupPassword(source))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unlock", (d,w) -> Vault.authenticate(this, id, Base64.getDecoder().decode(recovery), false,
                bytes -> {
                    char[] code = new String(bytes, StandardCharsets.UTF_8).toCharArray();
                    Arrays.fill(bytes, (byte) 0);
                    if (isDestroyed() || isFinishing()) { Arrays.fill(code, '\0'); return; }
                    new Transfer(code, source).prepare();
                }, this::message)).show();
    }

    private void exportBackup() {
        if (hosts.getAll().isEmpty()) { message("No accounts to export"); return; }
        byte[] random = new byte[24];
        new java.security.SecureRandom().nextBytes(random);
        char[] code = Base64.getUrlEncoder().withoutPadding().encodeToString(random).toCharArray();
        Arrays.fill(random, (byte) 0);
        new Transfer(code, null).prepare();
    }

    private void backupPassword(android.net.Uri source) {
        LinearLayout form = column();
        pad(form, 20, 8);
        form.addView(label("Enter the recovery code or the original password for an older backup.", 14, MUTED));
        EditText phrase = field(form, "Recovery code or password", "", SECRET);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Import encrypted backup")
            .setView(form).setNegativeButton("Cancel", null).setPositiveButton("Continue", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(-1).setOnClickListener(v -> {
            String pass = phrase.getText().toString();
            if (pass.isEmpty() || backupBusy) return;
            phrase.setText("");
            dialog.dismiss();
            new Transfer(pass.toCharArray(), source).prepare();
        });
    }

    private void saveEncrypted(byte[] encrypted, char[] code) {
        LinearLayout form = column();
        pad(form, 20, 8);
        form.addView(label("Save this code separately for other devices or if you reinstall the app.", 15, MUTED));
        TextView text = label(new String(code), 17, WHITE);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextIsSelectable(true);
        text.setSaveEnabled(false);
        form.addView(text);
        CheckBox remember = new CheckBox(this);
        remember.setText("Remember with device lock on this phone");
        remember.setChecked(true);
        form.addView(remember);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("Save recovery code")
            .setView(form).setNegativeButton("Cancel", null)
            .setPositiveButton("Code saved · Export", (d,w) -> {
                if (!remember.isChecked()) { chooseBackupFile(encrypted, null); return; }
                Vault.authenticate(this, "recovery:" + SshKeys.digest(encrypted),
                    text.getText().toString().getBytes(StandardCharsets.UTF_8), true,
                    blob -> chooseBackupFile(encrypted, Base64.getEncoder().encodeToString(blob)), this::message);
            }).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d -> text.setText(""));
        dialog.show();
    }

    private void chooseBackupFile(byte[] encrypted, String recovery) {
        if (isDestroyed() || isFinishing()) return;
        pendingBackup = encrypted;
        pendingRecovery = recovery;
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
            .putExtra(Intent.EXTRA_TITLE, "ssh-keeper.sshk"), SAVE_BACKUP);
    }

    private void writeBackup(android.net.Uri uri, byte[] data, String recovery) {
        backupBusy = true;
        new Thread(() -> {
            boolean ok = false;
            try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                out.write(data);
                ok = true;
            } catch (Exception e) { ok = false; }
            if (ok && recovery != null) settings.edit().putString("recovery:" + SshKeys.digest(data), recovery).apply();
            String result = ok ? "Encrypted backup exported" : "Could not write backup. Export again.";
            runOnUiThread(() -> { backupBusy = false; if (!isDestroyed()) message(result); });
        }, "backup-write").start();
    }

    private final class Transfer {
        final char[] pass;
        final android.net.Uri source;
        final Map<String, ?> original = hosts.getAll(), prefs = settings.getAll();
        Backup plan;
        Iterator<String> pending, pendingKeys;
        final SharedPreferences pins = getSharedPreferences("pins", MODE_PRIVATE);
        final Map<String, ?> trusted = pins.getAll();
        HostTrust trustPlan;
        boolean restoreSettings, restoreTrust, transferManual;

        Transfer(char[] pass, android.net.Uri source) {
            this.pass = pass;
            this.source = source;
        }

        void stop(String reason) {
            backupBusy = false;
            Arrays.fill(pass, '\0');
            if (plan != null) {
                plan.keys.clear();
                plan.manual = null;
                if (plan.entries.length() > 0) plan.entries.optJSONObject(0).optJSONObject("desktop").remove("manual");
            }
            if (plan != null) for (JSONObject entry : plan.secrets.values()) entry.remove("password");
            if (reason != null && !isDestroyed()) message(reason);
        }

        void prepare() {
            backupBusy = true;
            new Thread(() -> {
                try {
                    if (source == null) {
                        plan = Backup.export(original, prefs);
                        String known = HostTrust.export(plan.endpoints, trusted);
                        if (!known.isEmpty()) plan.entries.getJSONObject(0).getJSONObject("desktop").put("known_hosts", known);
                    }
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
                            String id = "recovery:" + SshKeys.digest(text.getBytes(StandardCharsets.UTF_8));
                            runOnUiThread(() -> {
                                stop(null);
                                if (!isDestroyed() && !isFinishing()) unlockBackup(source, id);
                            });
                            return;
                        }
                        plan = Backup.preview(Backup.open(text, pass), original, prefs);
                        trustPlan = new HostTrust(plan.knownHosts, plan.endpoints, trusted);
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
            boolean importing = source != null;
            if (importing && plan.accounts.isEmpty() && plan.keys.metadata.isEmpty() && plan.preferences.isEmpty()
                    && plan.manual == null && trustPlan.additions.isEmpty()) {
                stop("No changes. Skipped " + plan.skipped + " entries including " + plan.conflicts + " route conflicts.");
                return;
            }
            LinearLayout form = column();
            pad(form, 20, 8);
            String summary = importing ? "Add " + plan.added + " hosts · Skip " + plan.skipped
                + " entries (" + plan.conflicts + " route conflicts). Keep existing credentials."
                : "Export " + plan.accounts.size() + " hosts, trusted server keys and settings.";
            if (importing && pass.length == 0) summary = "Plain JSON can contain readable passwords. Only import files you trust.\n\n" + summary;
            form.addView(label(summary, 15, WHITE));
            form.addView(label(plan.secrets.size() + " passwords · " + plan.keys.files.size()
                + " private keys · " + plan.certificates + " user certificates. Canceling verification stops the entire transfer.", 14, MUTED));
            CheckBox options = new CheckBox(MainActivity.this), trust = new CheckBox(MainActivity.this);
            if (importing && !plan.preferences.isEmpty()) {
                options.setText(plan.preferences.containsKey("theme")
                    ? (plan.preferences.containsKey("enabled") ? "Restore appearance and global keepalive" : "Restore appearance")
                    : "Restore global keepalive");
                options.setChecked(original.isEmpty());
                form.addView(options);
            }
            if (importing && !plan.knownHosts.isEmpty()) {
                trust.setText("Trust " + (trustPlan.additions.size() / 2) + " server keys from this backup");
                if (!trustPlan.additions.isEmpty()) form.addView(trust);
                if (trustPlan.skipped > 0) form.addView(label("Skipped conflicting or unsupported known_hosts records.", 13, MUTED));
            }
            CheckBox includeKeys = new CheckBox(MainActivity.this);
            CheckBox includePasswords = new CheckBox(MainActivity.this);
            CheckBox includeManual = new CheckBox(MainActivity.this);
            if (!plan.secrets.isEmpty()) {
                includePasswords.setText("Include saved passwords");
                includePasswords.setChecked(true);
                form.addView(includePasswords);
            }
            if (!plan.keys.files.isEmpty() || !plan.keys.bindings.isEmpty() || !plan.keys.metadata.isEmpty() || plan.certificates > 0) {
                includeKeys.setText("Include SSH keys and user certificates");
                includeKeys.setChecked(true);
                form.addView(includeKeys);
            }
            if (importing ? plan.manual != null : prefs.containsKey(Backup.MANUAL)) {
                includeManual.setText("Keep desktop config files encrypted for transfer only");
                includeManual.setChecked(true);
                form.addView(includeManual);
            }
            StringBuilder list = new StringBuilder();
            plan.accounts.forEach((key, h) -> list.append("\n").append(key)
                .append(h.has("jump") ? " via " + h.optString("jump") : "")
                .append(h.has("key") ? " · SSH key" : "")
                .append(h.has("certificate") ? " · Certificate" : ""));
            if (importing && !trustPlan.additions.isEmpty()) {
                list.append("\n\nServer fingerprints");
                trustPlan.additions.forEach((endpoint, pin) -> {
                    if (!endpoint.startsWith(HostTrust.RECORD)) list.append("\n").append(endpoint).append("\n").append(pin);
                });
            }
            form.addView(label(list.toString(), 14, MUTED));
            ScrollView scroll = new ScrollView(MainActivity.this);
            scroll.addView(form);
            new AlertDialog.Builder(MainActivity.this).setTitle(importing ? "Confirm import" : "Confirm export")
                .setView(scroll).setOnCancelListener(d -> stop(null)).setNegativeButton("Cancel", (d,w) -> stop(null))
                .setPositiveButton("Continue", (d,w) -> {
                    restoreSettings = options.isChecked();
                    restoreTrust = trust.isChecked();
                    transferManual = includeManual.isChecked();
                    if (!includeKeys.isChecked()) plan.omitKeys(original);
                    if (!includePasswords.isChecked()) plan.omitPasswords();
                    pending = plan.secrets.keySet().iterator();
                    pendingKeys = plan.keys.files.keySet().iterator();
                    if (!importing && !transferManual && !pending.hasNext() && !pendingKeys.hasNext()) Vault.verifyExport(MainActivity.this, this::next, this::stop);
                    else next();
                }).show();
        }

        void nextKey(String id) {
            JSONObject pair = plan.keys.files.get(id);
            try {
                byte[] data = source == null ? Base64.getDecoder().decode((String) prefs.get(id))
                    : pair.remove("private").toString().getBytes(StandardCharsets.UTF_8);
                Vault.authenticate(MainActivity.this, id, data, source != null, bytes -> {
                    try {
                        if (source == null) pair.put("private", new String(bytes, StandardCharsets.UTF_8));
                        else plan.keys.metadata.put(id, Base64.getEncoder().encodeToString(bytes));
                        new Handler(Looper.getMainLooper()).post(this::next);
                    } catch (JSONException e) { stop("Could not convert SSH key"); }
                    finally { Arrays.fill(bytes, (byte) 0); }
                }, this::stop);
            } catch (Exception error) { stop("Could not read SSH key"); }
        }

        void next() {
            if (isDestroyed() || isFinishing()) { stop(null); return; }
            if (transferManual) {
                transferManual = false;
                byte[] data = source == null ? Base64.getDecoder().decode((String) prefs.get(Backup.MANUAL))
                    : plan.manual.toString().getBytes(StandardCharsets.UTF_8);
                plan.manual = null;
                Vault.authenticate(MainActivity.this, Backup.MANUAL, data, source != null, bytes -> {
                    try {
                        if (source == null) plan.entries.getJSONObject(0).getJSONObject("desktop")
                            .put("manual", new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
                        else plan.keys.metadata.put(Backup.MANUAL, Base64.getEncoder().encodeToString(bytes));
                        new Handler(Looper.getMainLooper()).post(this::next);
                    } catch (JSONException error) { stop("Cannot restore desktop configuration"); }
                    finally { Arrays.fill(bytes, (byte) 0); }
                }, this::stop);
                return;
            }
            if (pendingKeys.hasNext()) { nextKey(pendingKeys.next()); return; }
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
            if (service == null || !original.equals(hosts.getAll()) || !prefs.equals(settings.getAll())) { stop("Accounts changed. Import again."); return; }
            SharedPreferences.Editor updates = hosts.edit(), flags = settings.edit();
            plan.accounts.forEach((key, h) -> updates.putString(key, h.toString()));
            plan.secrets.forEach((key, entry) -> flags.putBoolean("paused:" + key, entry.optBoolean("paused")));
            plan.keys.metadata.forEach(flags::putString);
            if (restoreSettings) plan.preferences.forEach((name, value) -> {
                if (value instanceof Boolean) flags.putBoolean(name, (boolean) value);
                else flags.putInt(name, (int) value);
            });
            if (restoreTrust) {
                synchronized (service) {
                    if (!trusted.equals(pins.getAll())) { stop("Host keys changed. Import again."); return; }
                    SharedPreferences.Editor keys = pins.edit();
                    trustPlan.additions.forEach(keys::putString);
                    keys.apply();
                }
            }
            flags.apply();
            updates.apply();
            stop("Added " + plan.added + " accounts and restored " + plan.secrets.size() + " passwords, "
                + plan.keys.files.size() + " private keys and " + plan.certificates + " user certificates");
            if (restoreSettings && plan.preferences.containsKey("theme")) recreate(); else home();
        }

        void encrypt() {
            new Thread(() -> {
                try {
                    byte[] encrypted = Backup.seal(plan.entries, pass);
                    runOnUiThread(() -> {
                        if (!isDestroyed() && !isFinishing()) saveEncrypted(encrypted, pass);
                        stop(null);
                    });
                } catch (Exception error) { runOnUiThread(() -> stop("Encryption failed. Check the backup size (16 MiB limit).")); }
            }, "backup-encrypt").start();
        }
    }

    private static final int PICK_CERTIFICATE = 16;
    private Consumer<String> certificateResult;

    private void openDocument(int request) {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), request);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == AppUpdate.SOURCE_PERMISSION) {
            try { update.install(false); }
            catch (ActivityNotFoundException e) { message("No system installer available."); }
            return;
        }
        if (request == OPEN_BACKUP || request == SAVE_BACKUP) {
            byte[] bytes = pendingBackup;
            pendingBackup = null;
            String recovery = pendingRecovery;
            pendingRecovery = null;
            if (result == RESULT_OK && data != null && data.getData() != null) {
                if (request == OPEN_BACKUP) new Transfer(new char[0], data.getData()).prepare();
                else if (bytes != null) writeBackup(data.getData(), bytes, recovery);
                else message("Backup interrupted. Export again.");
            }
            return;
        }
        if (request == FileBrowser.UPLOAD || request == FileBrowser.DOWNLOAD) {
            if (browser != null && result == RESULT_OK && data != null) browser.picked(request, data.getData());
            return;
        }
        if (request == 12) {
            if (keyRequest != null && result == RESULT_OK && data != null && data.getData() != null)
                keyLogin(keyRequest, data.getData());
            else cancelKey();
            return;
        }
        if (request == PICK_CERTIFICATE) {
            Consumer<String> callback = certificateResult;
            certificateResult = null;
            if (callback == null || result != RESULT_OK || data == null || data.getData() == null) return;
            new Thread(() -> {
                byte[] buffer = new byte[SshKeys.LIMIT + 1];
                try (InputStream in = getContentResolver().openInputStream(data.getData())) {
                    int n = 0, read;
                    while (n < buffer.length && (read = in.read(buffer, n, buffer.length - n)) > 0) n += read;
                    if (n == buffer.length) throw new IOException();
                    String cert = SshKeys.certificate(new String(buffer, 0, n, StandardCharsets.UTF_8));
                    runOnUiThread(() -> { if (!isDestroyed()) callback.accept(cert); });
                } catch (Exception error) {
                    runOnUiThread(() -> message("Choose an OpenSSH user certificate (-cert.pub) up to 256 KiB."));
                } finally { Arrays.fill(buffer, (byte) 0); }
            }, "certificate-reader").start();
            return;
        }
        if ((request != 10 && request != 11 && request != 15) || result != RESULT_OK || data == null || data.getData() == null) return;
        new Thread(() -> {
            try {
                if (request == 15) {
                    SshConfig config = new ConfigFolder(getContentResolver(), data.getData()).parse();
                    runOnUiThread(() -> preview(config));
                } else if (request == 10) {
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
                        e.profile = id;
                        e.alias = h.optString("name");
                        e.host = h.getString("host");
                        e.port = h.getInt("port");
                        e.user = h.getString("user");
                        if (h.has("identity_file")) e.identity = h.getString("identity_file");
                        if (h.has("certificate_file")) e.certificate = h.getString("certificate_file");
                        e.tcp = h.optBoolean("tcp", settings.getBoolean("tcp", true));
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
        Map<String, ?> original = hosts.getAll();
        Map<String, JSONObject> additions;
        try { additions = new Profiles(original).additions(config); }
        catch (Exception e) { message("Cannot resolve config entries"); return; }
        if (additions.isEmpty()) { message("No new accounts. Skipped " + total + " entries."); return; }
        if (additions.size() > 500) { message("Split the file into batches of up to 500 accounts."); return; }
        List<String> preview = new ArrayList<>();
        additions.forEach((key, h) -> preview.add(h.optString("name") + " · " + Profiles.address(h)
            + (h.has("jump") ? " via " + h.optString("jump") : "")));
        new AlertDialog.Builder(this).setTitle("Add " + additions.size() + " accounts")
            .setMessage("Keeping existing hosts. Skipping " + (total - additions.size())
                + " entries. Config paths do not include keys or certificates.\n\n" + String.join("\n", preview))
            .setNegativeButton("Cancel", null).setPositiveButton("Import", (d,w) -> {
                if (!original.equals(hosts.getAll())) { message("Accounts changed. Import again."); return; }
                SharedPreferences.Editor editor = hosts.edit();
                additions.forEach((id, h) -> editor.putString(id, h.toString()));
                editor.apply();
                home();
            }).show();
    }

    private void archivedConfig() {
        String blob = settings.getString(Backup.MANUAL, null);
        if (blob == null) { message("Import a desktop backup with manual config files first."); return; }
        Vault.authenticate(this, Backup.MANUAL, Base64.getDecoder().decode(blob), false, bytes -> {
            new Thread(() -> {
                try {
                    JSONObject archive = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
                    Map<String,String> files = new HashMap<>();
                    for (Iterator<String> it = archive.keys(); it.hasNext();) {
                        String file = it.next();
                        files.put(file, archive.getString(file));
                    }
                    SshConfig config = new SshConfig(archive.getString("config"), files);
                    runOnUiThread(() -> preview(config));
                } catch (Exception e) { runOnUiThread(() -> message("Cannot import archived config · " + e.getMessage())); }
                finally { Arrays.fill(bytes, (byte) 0); }
            }, "archived-config").start();
        }, this::message);
    }

    private void choosePreference(boolean appearance) {
        String[] options = appearance ? new String[]{"Dark", "Light", "System"}
            : new String[]{"Small · 11", "Default · 13", "Large · 15", "Extra large · 17"};
        String key = appearance ? "theme" : "font";
        new AlertDialog.Builder(this).setTitle(appearance ? "Appearance" : "Terminal font size")
            .setSingleChoiceItems(options, settings.getInt(key, appearance ? 2 : 1), (dialog, index) -> {
                settings.edit().putInt(key, index).apply();
                dialog.dismiss();
                if (appearance) recreate(); else refreshDashboard();
            }).show();
    }

    private static final String[] TERMINALS = {"xterm-256color", "xterm", "linux", "vt100"};
    private static final String[] BUFFERS = {"500", "1000", "2000", "5000", "10000"};

    private void terminalSetting(String key, String title, String[] values, int fallback) {
        new AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(values, settings.getInt(key, fallback), (dialog, index) -> {
                settings.edit().putInt(key, index).apply();
                dialog.dismiss();
                refreshDashboard();
            }).show();
    }

    private void quickConnect(String command) throws JSONException {
        // Parse a destination, never execute user input as a shell command.
        String[] args = command.trim().split("\\s+");
        String via = null, destination = null;
        int port = 0;
        try {
            for (int i = args[0].equals("ssh") ? 1 : 0; i < args.length; i++) {
                if (args[i].equals("-J") && via == null && i + 1 < args.length) via = args[++i];
                else if (args[i].equals("-p") && port == 0 && i + 1 < args.length) {
                    port = Integer.parseInt(args[++i]);
                    if (port < 1 || port > 65535) throw new NumberFormatException();
                } else if (destination == null && !args[i].startsWith("-")) destination = args[i];
                else throw new NumberFormatException();
            }
            if (destination == null) throw new NumberFormatException();
            Map<String, ?> original = hosts.getAll();
            Profiles profiles = new Profiles(original);
            String route = via == null ? null : profiles.resolve(via);
            String address = null;
            JSONObject temporary = null;
            if (destination.matches("[a-zA-Z0-9._-]+@[a-zA-Z0-9._:-]+")) {
                String[] parts = destination.split("@", 2);
                temporary = new JSONObject().put("user", parts[0]).put("host", parts[1].toLowerCase(Locale.ROOT))
                    .put("port", port == 0 ? 22 : port);
                address = Profiles.address(temporary);
            }
            JSONObject selected = null;
            for (Map.Entry<String, ?> item : original.entrySet()) {
                JSONObject record = new JSONObject((String) item.getValue());
                if (!identity(record).equals(item.getKey())) continue;
                if (!destination.equals(record.optString("name")) && !Profiles.address(record).equals(address)) continue;
                if (port != 0 && port != record.getInt("port")) continue;
                if (selected != null) { message("Several hosts match. Choose a saved alias."); return; }
                selected = record;
            }
            if (selected != null) {
                if (route != null && !route.equals(selected.optString("jump"))) {
                    message("This route differs from the saved host. Add a separate alias first."); return;
                }
                login(selected);
            } else if (temporary != null) {
                if (route != null) temporary.put("jump", route);
                login(temporary);
            } else throw new NumberFormatException();
        } catch (NumberFormatException invalid) { message("Use ssh [-J gateway,relay] user@host [-p 22]"); }
        catch (IllegalArgumentException invalid) { message(invalid.getMessage()); }
    }

    private void refreshDashboard() {
        if (dashboard != null && !isDestroyed())
            dashboard.evaluateJavascript("window.dispatchEvent(new Event('keeper-refresh'))", null);
    }

    private void home() {
        closeView();
        if (root.getParent() != null) ((ViewGroup) root.getParent()).removeView(root);
        if (dashboard != null) {
            dashboard.setVisibility(View.VISIBLE);
            refreshDashboard();
        }
    }

    private JSONObject keepalive(JSONObject h) throws JSONException {
        int seconds = h.optInt("interval", settings.getInt("interval", 60));
        return new JSONObject().put("enabled", interval(h) > 0)
            .put("server_alive_interval", seconds).put("server_alive_count_max", misses(h))
            .put("tcp_keep_alive", h.optBoolean("tcp", settings.getBoolean("tcp", true)));
    }

    // Never serialize stored account records. Only attach terminal thumbnails with explicit opt-in.
    JSONObject snapshot() throws JSONException {
        JSONArray accounts = new JSONArray(), sessions = new JSONArray();
        Map<String, String> labels = new HashMap<>();
        for (String id : hosts.getAll().keySet()) {
            try {
                JSONObject record = new JSONObject(hosts.getString(id, ""));
                labels.put(id, record.optString("name", id));
            } catch (JSONException ignored) {}
        }
        JSONObject groups = new JSONObject();
        for (String id : new TreeSet<>(hosts.getAll().keySet())) {
            try {
                JSONObject h = new JSONObject(hosts.getString(id, ""));
                if (!id.equals(identity(h))) continue;
                if (h.has("group")) groups.put(id, h.getString("group"));
                JSONObject profile = new JSONObject().put("alias", h.optString("name", id))
                    .put("hostname", h.getString("host")).put("user", h.getString("user"))
                    .put("port", h.getInt("port")).put("notes", h.optString("notes"));
                if (h.has("key")) profile.put("identity_file", settings.getString(SshKeys.LABEL + h.optString("key"), "Saved SSH key"));
                if (h.has("certificate")) profile.put("certificate_file", "SSH user certificate");
                if (h.has("remote_path")) profile.put("remote_path", h.getString("remote_path"));
                if (h.has("jump")) {
                    String route = h.getString("jump");
                    try { profile.put("proxy_jump", SshConfig.translate(route, labels)); }
                    catch (IllegalArgumentException missing) { profile.put("proxy_jump", route); }
                }
                if (h.has("interval") || h.has("misses")) profile.put("keepalive", keepalive(h));
                accounts.put(new JSONObject().put("id", id).put("profile", profile).put("saved", h.has("secret"))
                    .put("verified", h.optBoolean("verified"))
                    .put("paused", settings.getBoolean("paused:" + id, false)));
            } catch (JSONException ignored) { /* Other accounts remain usable. */ }
        }
        if (service != null) {
            for (ShellService.Tab tab : service.tabs)
                sessions.put(new JSONObject().put("id", tab.id).put("address", tab.address)
                    .put("preview", settings.getBoolean("previews", false) ? tab.preview : null).put("status", tab.status));
        }
        return new JSONObject().put("accounts", accounts).put("sessions", sessions)
            .put("update", update.snapshot()).put("appearance", settings.getInt("theme", 2))
            .put("recent", ShellService.recent(this))
            .put("terminal_type", TERMINALS[settings.getInt("term", 0)])
            .put("buffer", Integer.parseInt(BUFFERS[settings.getInt("buffer", 2)]))
            .put("groups", groups).put("previews", settings.getBoolean("previews", false))
            .put("shortcuts", shortcuts().size()).put("font", settings.getInt("font", 1))
            .put("defaults", keepalive(new JSONObject())).put("theme", light ? "light" : "dark")
            .put("ready", service != null).put("status", service == null ? null : service.status);
    }

    void perform(String action, String id) throws JSONException {
        if (service == null || service.active()) throw new IllegalStateException();
        if (keyRequest != null) { message("Finish key selection first."); return; }
        if (backupBusy) { message("Backup in progress. Please wait."); return; }
        switch (action) {
            case "manage_keys": manageKeys(); return;
            case "backup_import": openDocument(OPEN_BACKUP); return;
            case "backup_export": exportBackup(); return;
            case "check_update": update.check(); return;
            case "download_update": update.download(); return;
            case "cancel_update": update.cancel(); return;
            case "install_update":
                if (!service.tabs.isEmpty()) { message("Disconnect active sessions before installing."); return; }
                update.install(true); return;
            case "add": edit(null, new JSONObject().put("group", id)); return;
            case "quick": quickConnect(id); return;
            case "clear_recent":
                getSharedPreferences("connections", MODE_PRIVATE).edit().remove("recent").apply();
                refreshDashboard(); return;
            case "term": terminalSetting("term", "Terminal type · new connections", TERMINALS, 0); return;
            case "buffer": terminalSetting("buffer", "Terminal scrollback lines", BUFFERS, 2); return;
            case "shortcuts": editShortcuts(); return;
            case "previews": togglePreviews(); return;
            case "appearance": choosePreference(true); return;
            case "font": choosePreference(false); return;
            case "keepalive": preferences(); return;
            case "config_import": openDocument(10); return;
            case "config_folder": startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), 15); return;
            case "config_archive": archivedConfig(); return;
            case "config_export":
                startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain").putExtra(Intent.EXTRA_TITLE, "ssh_config"), 11);
                return;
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
            case "confirm_delete": confirmDelete(id); break;
            case "connect": login(h); break;
            case "interactive": {
                Connection.Login target = credentials(h, new byte[0], null);
                target.interactiveOnly = true;
                startLogin(h, target, null, false);
                break;
            }
            case "agent":
                new AlertDialog.Builder(this).setTitle("Forward SSH agent?")
                    .setMessage("While connected, " + identity(h) + " can request signatures with the selected key. Only allow this on a trusted host.")
                    .setNegativeButton("Cancel", null).setPositiveButton("Allow once", (d,w) -> {
                        KeyRequest request = new KeyRequest(h, null, null, false);
                        request.forwardAgent = true;
                        if (h.has("key")) savedKey(request); else chooseKey(request);
                    }).show();
                break;
            case "password": passwordLogin(h); break;
            case "key": chooseKey(new KeyRequest(h, null, null, false)); break;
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
        return Profiles.id(h);
    }
    private ArrayList<String> keyIds() {
        ArrayList<String> ids = new ArrayList<>();
        for (String name : settings.getAll().keySet()) if (name.startsWith(SshKeys.PREFIX)) ids.add(name);
        Collections.sort(ids);
        return ids;
    }

    private void manageKeys() {
        ArrayList<String> ids = keyIds();
        if (ids.isEmpty()) { message("Import a backup or choose Connect with key and save the key."); return; }
        String[] labels = new String[ids.size()];
        for (int i = 0; i < ids.size(); i++) labels[i] = settings.getString(SshKeys.LABEL + ids.get(i), "Saved SSH key");
        new AlertDialog.Builder(this).setTitle("Saved SSH keys").setItems(labels, (d, i) -> {
            String id = ids.get(i);
            List<String> linked = new ArrayList<>();
            hosts.getAll().forEach((account, record) -> {
                try { if (id.equals(new JSONObject((String) record).optString("key"))) linked.add(account); }
                catch (JSONException ignored) {}
            });
            AlertDialog.Builder review = new AlertDialog.Builder(this).setTitle(labels[i]).setNegativeButton("Close", null);
            if (linked.isEmpty()) review.setMessage("Remove this key from the phone? Keep a backup before deleting it.")
                .setPositiveButton("Remove key", (dialog, index) -> {
                    SharedPreferences.Editor editor = settings.edit().remove(id).remove(SshKeys.LABEL + id).remove(SshKeys.PUBLIC + id);
                    settings.getAll().forEach((key, value) -> {
                        if (key.startsWith(SshKeys.DEFAULT) && id.equals(value))
                            editor.remove(key).remove(SshKeys.DEFAULT_CERT + key.substring(SshKeys.DEFAULT.length()));
                    });
                    editor.apply();
                    refreshDashboard();
                });
            else review.setMessage("To remove this key, unlink it in Edit Host first.\n\n" + String.join("\n", linked));
            review.show();
        }).setNegativeButton("Close", null).show();
    }

    private boolean isGateway(String id) {
        if (id == null) return false;
        for (Object item : hosts.getAll().values()) {
            try { if (Arrays.asList(new JSONObject((String) item).optString("jump").split(",")).contains(id)) return true; }
            catch (JSONException ignored) {}
        }
        return false;
    }

    private void confirmDelete(String id) {
        if (isGateway(id)) { message("Change the hosts that use this gateway before deleting it."); return; }
        new AlertDialog.Builder(this).setTitle("Delete Host")
            .setMessage("Delete " + id + " and its saved password?")
            .setNegativeButton("Cancel", null).setPositiveButton("Delete", (a, b) -> {
                hosts.edit().remove(id).apply();
                settings.edit().remove("paused:" + id).apply();
                home();
            }).show();
    }

    private void edit(String id, JSONObject old) {
        LinearLayout form = column();
        pad(form, 20, 6);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        EditText name = field(form, "Host alias (optional)", old.optString("name"), 1);
        EditText host = field(form, "IP or hostname", old.optString("host"), 1);
        EditText port = field(form, "Port", old.optString("port", "22"), 2);
        EditText user = field(form, "Username", old.optString("user"), 1);
        ArrayList<String> gateways = new ArrayList<>();
        Set<String> groups = new TreeSet<>();
        gateways.add("Direct connection");
        for (String candidate : new TreeSet<>(hosts.getAll().keySet())) {
            try {
                JSONObject gateway = new JSONObject(hosts.getString(candidate, ""));
                if (gateway.has("group")) groups.add(gateway.getString("group"));
                if (!candidate.equals(id) && candidate.equals(identity(gateway))) gateways.add(candidate);
            } catch (JSONException ignored) {}
        }
        String previous = old.optString("jump");
        if (!previous.isEmpty() && !gateways.contains(previous)) gateways.add(previous);
        form.addView(label("Jump host · Saved key or password", 13, MUTED));
        Spinner gateway = new Spinner(this);
        List<String> gatewayLabels = new ArrayList<>();
        for (String candidate : gateways) {
            try {
                JSONObject profile = new JSONObject(hosts.getString(candidate, ""));
                String nameOfHop = profile.optString("name");
                gatewayLabels.add(nameOfHop.isEmpty() ? candidate : nameOfHop + " · " + Profiles.address(profile));
            } catch (JSONException ignored) { gatewayLabels.add(candidate); }
        }
        gateway.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, gatewayLabels));
        gateway.setSelection(Math.max(0, gateways.indexOf(previous)));
        form.addView(gateway);
        EditText chain = new EditText(this);
        chain.setHint("Optional jump aliases, e.g. edge,relay");
        chain.setSingleLine(true);
        ArrayList<String> ids = keyIds();
        ArrayList<String> keyLabels = new ArrayList<>();
        keyLabels.add("Password or one-time key");
        for (String key : ids) keyLabels.add(settings.getString(SshKeys.LABEL + key, "Saved SSH key"));
        Spinner keys = new Spinner(this);
        keys.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, keyLabels));
        keys.setSelection(ids.indexOf(old.optString("key")) + 1);
        if (!ids.isEmpty()) {
            form.addView(label("SSH identity · used for direct and jump connections", 13, MUTED));
            form.addView(keys);
        }
        if (old.has("identity_file") && !old.has("key"))
            form.addView(label("Key path only · " + old.optString("identity_file"), 13, MUTED));
        String[] certificate = {old.optString("certificate", null)};
        boolean[] certificateEdited = {false};
        TextView certStatus = label(certificate[0] != null ? "SSH user certificate attached"
            : old.has("certificate_file") ? "Certificate path only · " + old.optString("certificate_file")
            : "Optional SSH user certificate", 13, MUTED);
        Button unlink = button("Remove certificate", null);
        unlink.setOnClickListener(v -> {
            certificate[0] = null;
            certificateEdited[0] = true;
            certStatus.setText("No SSH user certificate");
            v.setVisibility(View.GONE);
        });
        unlink.setVisibility(certificate[0] != null || old.has("certificate_file") ? View.VISIBLE : View.GONE);
        form.addView(certStatus);
        form.addView(button("Choose certificate (-cert.pub)", () -> {
            certificateResult = text -> {
                certificate[0] = text;
                certificateEdited[0] = true;
                certStatus.setText("SSH user certificate selected");
                unlink.setVisibility(View.VISIBLE);
            };
            try { openDocument(PICK_CERTIFICATE); }
            catch (ActivityNotFoundException e) { certificateResult = null; message("No file picker available."); }
        }));
        form.addView(unlink);
        EditText password = field(form, old.has("secret") ? "Leave blank to keep password" : "Password (optional)", "", SECRET);
        CheckBox clear = new CheckBox(this);
        clear.setText("Remove saved password");
        if (old.has("secret")) form.addView(clear);
        EditText notes = field(form, "Notes (optional)", old.optString("notes"), 1);
        AutoCompleteTextView group = new AutoCompleteTextView(this);
        group.setHint("Group (optional)");
        group.setSingleLine(true);
        group.setText(old.optString("group"));
        group.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, new ArrayList<>(groups)));
        group.setOnClickListener(v -> group.showDropDown());
        form.addView(group);
        form.addView(label("Multiple hops · comma-separated aliases override the jump selector", 13, MUTED));
        form.addView(chain);
        form.addView(label("Keepalive interval in seconds and missed replies. Leave blank for global defaults or set interval to 0 to disable.", 13, MUTED));
        EditText interval = field(form, "Interval (global default)", old.optBoolean("enabled", true) ? old.optString("interval") : "0", 2);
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
                        pins.edit().remove(endpoint).remove(HostTrust.RECORD + endpoint).apply();
                        message("Verify the fingerprint next time you connect.");
                    }).show()));
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(id == null ? "Add Host" : "Edit Host")
            .setView(scroll).setNegativeButton("Cancel", null).setPositiveButton("Save", null);
        if (id != null) builder.setNeutralButton("Delete", (d, w) -> confirmDelete(id));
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
                    !address.matches("[a-z0-9._:-]+") || !value(user).matches("[^@,#\\s]+")) {
                    message("Check the host, username, port and keepalive interval."); return;
                }
                JSONObject h = new JSONObject().put("user", value(user)).put("host", address)
                    .put("port", p).put("notes", value(notes));
                if (!value(group).isEmpty()) h.put("group", value(group));
                if (!value(interval).isEmpty()) h.put("interval", seconds);
                if (!value(count).isEmpty()) h.put("misses", n);
                h.put("name", value(name).isEmpty() ? identity(h) : value(name));
                Profiles profiles = new Profiles(hosts.getAll());
                String key = profiles.assign(h, id);
                if (!key.equals(id) && hosts.contains(key)) { message("Choose another alias for this account."); return; }
                if (!key.equals(id) && isGateway(id)) {
                    message("Change the hosts that use this gateway first."); return;
                }
                try {
                    if (!value(chain).isEmpty()) h.put("jump", profiles.resolve(value(chain)));
                    else if (gateway.getSelectedItemPosition() > 0) h.put("jump", gateways.get(gateway.getSelectedItemPosition()));
                    Map<String, String> links = profiles.links();
                    links.put(key, h.optString("jump"));
                    for (String profile : links.keySet()) SshConfig.chain(profile, links);
                } catch (IllegalArgumentException invalid) { message(invalid.getMessage()); return; }
                int selection = keys.getSelectedItemPosition();
                if (selection > 0) {
                    String selected = ids.get(selection - 1);
                    if (!key.equals(id) && selected.equals(old.optString("key"))) {
                        message("Unlink the SSH key before changing targets."); return;
                    }
                    h.put("key", selected);
                    if (!selected.equals(old.optString("key"))) h.put("identity_file", "~/.ssh/id_mobile");
                }
                if (key.equals(id)) {
                    if (old.has("identity_file") && h.optString("key").equals(old.optString("key")))
                        h.put("identity_file", old.getString("identity_file"));
                    if (old.has("remote_path")) h.put("remote_path", old.getString("remote_path"));
                    if (old.has("tcp")) h.put("tcp", old.getBoolean("tcp"));
                    if (seconds == 0 && !value(interval).isEmpty() && !old.optBoolean("enabled", true))
                        h.put("enabled", false).put("interval", old.optInt("interval", 0));
                }
                // A certificate belongs to this alias. Do not retain it when a
                // previously linked identity or the destination changes.
                if (certificateEdited[0] || (key.equals(id) && (!old.has("key")
                        || h.optString("key").equals(old.optString("key"))))) {
                    if (certificate[0] != null) {
                        h.put("certificate", certificate[0]);
                        if (old.has("certificate_file") && !"none".equalsIgnoreCase(old.optString("certificate_file")))
                            h.put("certificate_file", old.getString("certificate_file"));
                        else if (certificateEdited[0])
                            h.put("certificate_file", h.optString("identity_file", "~/.ssh/id_mobile") + "-cert.pub");
                    } else if (!certificateEdited[0] && old.has("certificate_file"))
                        h.put("certificate_file", old.getString("certificate_file"));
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
                        h.put("secret", old.getString("secret")).put("verified", old.optBoolean("verified"));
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
        Connection.Login login = new Connection.Login(h.optString("host"), h.optInt("port"), h.optString("user"),
            interval(h), misses(h), password, key);
        login.profile = identity(h);
        if (key != null && h.has("certificate") && (!h.has("key") ||
                h.optString("key").equals(SshKeys.PREFIX + SshKeys.digest(key))))
            login.certificate = h.optString("certificate").getBytes(StandardCharsets.UTF_8);
        login.tcp = h.optBoolean("tcp", settings.getBoolean("tcp", true));
        login.hostAlgorithms = HostTrust.algorithms(getSharedPreferences("pins", MODE_PRIVATE)
            .getString(HostTrust.RECORD + login.endpoint(), null));
        login.terminalType = TERMINALS[settings.getInt("term", 0)];
        return login;
    }

    private void connect(JSONObject h, byte[] password, String encrypted, boolean saved) {
        startLogin(h, credentials(h, password, null), encrypted, saved);
    }

    private void startLogin(JSONObject h, Connection.Login target, String encrypted, boolean saved) {
        if (isDestroyed() || service == null || service.active()) { target.clear(); return; }
        try {
            List<JSONObject> hops = new Profiles(hosts.getAll()).route(h);
            Collections.reverse(hops);
            nextHop(target, encrypted, saved, hops.iterator());
        } catch (Exception invalid) {
            target.clear();
            message("Check the jump hosts. A gateway is missing or the route is circular.");
        }
    }

    private void nextHop(Connection.Login target, String encrypted, boolean saved, Iterator<JSONObject> hops) {
        if (isDestroyed() || isFinishing() || service == null || service.active()) { target.clear(); return; }
        if (!hops.hasNext()) {
            Connection.Login jump = target.upstream;
            target.upstream = null;
            service.connect(target, jump, encrypted, saved);
            return;
        }
        JSONObject gateway = hops.next();
        String via = identity(gateway);
        KeyRequest request = new KeyRequest(gateway, target, encrypted, saved);
        request.remaining = hops;
        keyRequest = request;
        if (gateway.has("key")) { savedKey(request); return; }
        if (gateway.has("secret") && !settings.getBoolean("paused:" + via, false)) {
            Vault.authenticate(this, via, Base64.getDecoder().decode(gateway.optString("secret")), false,
                bytes -> {
                    Connection.Login login = credentials(gateway, bytes, null);
                    login.savedGatewayPassword = true;
                    appendHop(request, login);
                }, error -> { cancelKey(); message(error); });
            return;
        }
        new AlertDialog.Builder(this).setTitle("Jump host login")
            .setMessage("Authenticate to " + via + " to reach " + target.account() + ".")
            .setNeutralButton("Password", (d,w) -> keySecret(request, null))
            .setOnCancelListener(d -> cancelKey()).setNegativeButton("Cancel", (d,w) -> cancelKey())
            .setPositiveButton("Choose Key", (d,w) -> chooseKey(request)).show();
    }

    private void appendHop(KeyRequest request, Connection.Login login) {
        if (keyRequest != request) { login.clear(); return; }
        keyRequest = null;
        Connection.Login child = request.target;
        while (child.upstream != null) child = child.upstream;
        child.upstream = login;
        nextHop(request.target, request.encrypted, request.saved, request.remaining);
    }

    private static final class KeyRequest {
        final JSONObject host;
        final Connection.Login target;
        final String encrypted;
        final boolean saved;
        boolean forwardAgent;
        Iterator<JSONObject> remaining;
        byte[] pendingKey;
        KeyRequest(JSONObject host, Connection.Login target, String encrypted, boolean saved) {
            this.host = host;
            this.target = target;
            this.encrypted = encrypted;
            this.saved = saved;
        }
    }
    private KeyRequest keyRequest;
    private void cancelKey() {
        if (keyRequest != null) {
            if (keyRequest.target != null) keyRequest.target.clear();
            if (keyRequest.pendingKey != null) Arrays.fill(keyRequest.pendingKey, (byte) 0);
        }
        keyRequest = null;
    }

    private void chooseKey(KeyRequest request) {
        keyRequest = request;
        try { openDocument(12); }
        catch (ActivityNotFoundException e) { cancelKey(); message("No file picker available."); }
    }

    private void savedKey(KeyRequest request) {
        keyRequest = request;
        String id = request.host.optString("key");
        String blob = settings.getString(id, null);
        if (blob == null || !id.startsWith(SshKeys.PREFIX)) { cancelKey(); message("Restore the missing SSH key or edit this host."); return; }
        Vault.authenticate(this, id, Base64.getDecoder().decode(blob), false,
            key -> inspectKey(request, key, false), error -> { cancelKey(); message(error); });
    }

    private void keyLogin(KeyRequest request, android.net.Uri uri) {
        new Thread(() -> {
            byte[] buffer = new byte[SshKeys.LIMIT + 1];
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                int size = 0;
                while (size < buffer.length) {
                    int n = in.read(buffer, size, buffer.length - size);
                    if (n < 0) break;
                    size += n;
                }
                if (size == 0 || size == buffer.length) throw new IOException();
                inspectKey(request, Arrays.copyOf(buffer, size), true);
            } catch (Exception e) {
                runOnUiThread(() -> { cancelKey(); message("Choose a private key up to 256 KiB."); });
            } finally { Arrays.fill(buffer, (byte) 0); }
        }, "key-reader").start();
    }

    private void inspectKey(KeyRequest request, byte[] key, boolean selected) {
        new Thread(() -> {
            try {
                boolean encrypted = SshKeys.encrypted(key);
                runOnUiThread(() -> {
                    if (keyRequest != request || isDestroyed() || isFinishing()) { Arrays.fill(key, (byte) 0); cancelKey(); return; }
                    if (selected || encrypted) keySecret(request, key);
                    else useKey(request, key, new byte[0]);
                });
            } catch (Exception | LinkageError error) {
                Arrays.fill(key, (byte) 0);
                runOnUiThread(() -> { cancelKey(); message("Unsupported private key. Check the format or choose another key."); });
            }
        }, "key-format").start();
    }

    private void keySecret(KeyRequest request, byte[] key) {
        JSONObject h = request.host;
        LinearLayout form = column();
        pad(form, 20, 8);
        request.pendingKey = key;
        boolean password = key == null;
        EditText pw = field(form, password ? "Password or blank for interactive login" : "Key passphrase (if encrypted)", "", SECRET);
        CheckBox save = new CheckBox(this);
        save.setText("Save this private key with device lock");
        if (!password && !h.has("key")) form.addView(save);
        Runnable cancel = () -> { if (key != null) Arrays.fill(key, (byte) 0); cancelKey(); };
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(identity(h)).setView(form)
            .setOnCancelListener(d -> cancel.run()).setNegativeButton("Cancel", (d,w) -> cancel.run())
            .setPositiveButton("Connect", (d,w) -> {
                byte[] pass = pw.getText().toString().getBytes(StandardCharsets.UTF_8);
                pw.setText("");
                if (!save.isChecked()) { useKey(request, key, pass); return; }
                try {
                    String id = SshKeys.identify(key);
                    Vault.authenticate(this, id, key.clone(), true, blob -> {
                        try {
                            if (keyRequest != request || !h.toString().equals(hosts.getString(identity(h), null))) throw new JSONException("Changed");
                            String path = h.optString("identity_file", "~/.ssh/id_mobile");
                            settings.edit().putString(id, Base64.getEncoder().encodeToString(blob))
                                .putString(SshKeys.LABEL + id, SshKeys.label(path, id)).apply();
                            h.put("key", id).put("identity_file", path);
                            hosts.edit().putString(identity(h), h.toString()).apply();
                            useKey(request, key, pass);
                        } catch (JSONException error) { Arrays.fill(pass, (byte) 0); cancel.run(); message("Host changed. Try again."); }
                    }, error -> { Arrays.fill(pass, (byte) 0); cancel.run(); message(error); });
                } catch (JSONException error) { Arrays.fill(pass, (byte) 0); cancel.run(); message("Choose an OpenSSH or PEM key."); }
            }).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    private void useKey(KeyRequest request, byte[] key, byte[] pass) {
        request.pendingKey = null;
        Connection.Login login = credentials(request.host, pass, key);
        if (keyRequest != request || isDestroyed() || service == null || service.active()) {
            login.clear();
            cancelKey();
            return;
        }
        if (request.target == null) {
            keyRequest = null;
            login.forwardAgent = request.forwardAgent;
            startLogin(request.host, login, null, false);
        } else {
            login.interactiveOnly = key == null && pass.length == 0;
            appendHop(request, login);
        }
    }

    private void login(JSONObject h) {
        if (h.has("key")) savedKey(new KeyRequest(h, null, null, false));
        else passwordLogin(h);
    }

    private void passwordLogin(JSONObject h) {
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
        if (hosts.contains(key)) form.addView(remember);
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
        if (tab.challenge != null && trust == null) {
            ShellService.Challenge challenge = tab.challenge;
            LinearLayout form = column();
            pad(form, 20, 8);
            form.addView(label(challenge.account, 16, WHITE));
            form.addView(label(challenge.instruction.trim(), 14, MUTED));
            List<EditText> fields = new ArrayList<>();
            for (int i = 0; i < challenge.fields.length; i++) {
                form.addView(label(challenge.fields[i], 14, WHITE));
                EditText answer = field(form, "", "", challenge.echo[i] ? 1 : SECRET);
                answer.setSaveEnabled(false);
                fields.add(answer);
            }
            ScrollView scroll = new ScrollView(this);
            scroll.addView(form);
            trust = new AlertDialog.Builder(this).setTitle("SSH authentication").setView(scroll)
                .setCancelable(false).setNegativeButton("Cancel", (d,w) -> tab.disconnect())
                .setPositiveButton("Continue", (d,w) -> {
                    String[] answers = new String[fields.size()];
                    for (int i = 0; i < answers.length; i++) {
                        answers[i] = fields.get(i).getText().toString();
                        fields.get(i).setText("");
                    }
                    trust = null;
                    tab.challenge = null;
                    challenge.response.complete(answers);
                }).create();
            trust.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            trust.show();
        }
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
        state = label("", 14, ACCENT);
        state.setMaxLines(3);
        state.setEllipsize(android.text.TextUtils.TruncateAt.END);
        grow(bar, button("Hosts", () -> {
            service.select(null);
            if (dashboard != null) dashboard.evaluateJavascript("window.dispatchEvent(new Event('keeper-hosts'))", null);
        }));
        root.addView(state);
        if (service.tabs.size() > 1) {
            HorizontalScrollView tabs = new HorizontalScrollView(this);
            LinearLayout strip = row();
            tabs.addView(strip);
            for (ShellService.Tab other : service.tabs) {
                Button choice = button(other.address, () -> service.select(other));
                choice.setEnabled(other != tab);
                if (other == tab) {
                    choice.setTextColor(WHITE);
                    choice.post(() -> tabs.scrollTo(choice.getLeft(), 0));
                }
                strip.addView(choice);
            }
            root.addView(tabs);
        }
        grow(bar, button("Files", () -> {
            if (!tab.ready) { message("Wait for the connection to finish"); return; }
            browser = new FileBrowser(this, tab);
            browser.browse(null);
        }));
        grow(bar, button("Disconnect", this::confirmClose));
        root.addView(bar);
        WebView web = new WebView(this);
        terminal = web;
        web.setBackgroundColor(BG);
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
        web.loadUrl("file:///android_asset/terminal.html?size=" + (11 + 2 * settings.getInt("font", 1))
            + "&theme=" + (light ? "light" : "dark") + "&buffer=" + BUFFERS[settings.getInt("buffer", 2)]);
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        LinearLayout keys = row();
        scroll.addView(keys);
        keys.addView(button("Ports", () -> new PortDialog(this, tab).show()));
        keys.addView(button("Keyboard", () -> {
            web.requestFocus();
            web.evaluateJavascript("keyboard()", v -> getSystemService(InputMethodManager.class)
                .showSoftInput(web, InputMethodManager.SHOW_IMPLICIT));
        }));
        Set<String> enabled = shortcuts();
        for (int i = 0; i < SHORTCUTS.length; i++) {
            if (!enabled.contains(SHORTCUTS[i])) continue;
            byte[] sequence = SEQUENCES[i].getBytes(StandardCharsets.UTF_8);
            keys.addView(button(SHORTCUTS[i], () -> tab.send(sequence)));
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
        else if (dashboard == null) super.onBackPressed();
        else dashboard.evaluateJavascript("window.dispatchEvent(new Event('keeper-back',{cancelable:true}))", result -> {
            if ("true".equals(result) && !isDestroyed() && (service == null || !service.active()))
                moveTaskToBack(true);
        });
    }
}
