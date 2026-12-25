package io.sshkeeper.mobile;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.os.Looper;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.io.*;
import java.util.function.BooleanSupplier;
import static java.nio.charset.StandardCharsets.UTF_8;
import org.json.JSONObject;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, manifest = Config.NONE)
public class MobileTest {
    MainActivity activity;
    ShellService service;
    SharedPreferences accounts;

    @Before public void start() {
        Application app = RuntimeEnvironment.getApplication();
        accounts = app.getSharedPreferences("accounts", Context.MODE_PRIVATE);
        service = Robolectric.buildService(ShellService.class).create().get();
        shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, ShellService.class), service.onBind(new Intent()));
        activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        idle();
    }
    static void idle() { shadowOf(Looper.getMainLooper()).idle(); }

    static <T extends View> List<T> views(View root, Class<T> type) {
        List<T> matches = new ArrayList<>();
        if (root.getVisibility() != View.VISIBLE) return matches;
        if (type.isInstance(root)) matches.add(type.cast(root));
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) matches.addAll(views(group.getChildAt(i), type));
        }
        return matches;
    }
    View root() { return activity.getWindow().getDecorView(); }
    void action(String name, String id) {
        try { activity.perform(name, id); } catch (Exception e) { throw new AssertionError(e); }
        idle();
    }
    void click(String title) {
        for (Button b : views(root(), Button.class)) {
            if (b.getText().toString().equals(title)) { b.performClick(); idle(); return; }
        }
        fail("Missing button " + title);
    }
    AlertDialog dialog() {
        AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(d.isShowing());
        return d;
    }
    void add(String user, String notes) {
        action("add", "");
        AlertDialog d = dialog();
        List<EditText> fields = views(d.getWindow().getDecorView(), EditText.class);
        fields.get(0).setText("server");
        fields.get(1).setText("192.0.2.10");
        fields.get(3).setText(user);
        fields.get(5).setText(notes);
        d.getButton(-1).performClick();
        idle();
        assertFalse(d.isShowing());
    }
    @Test public void stableAndroidRelease() throws Exception {
        JSONObject file = new JSONObject().put("name", "ssh-keeper-android.apk")
            .put("digest", "sha256:" + "a".repeat(64)).put("size", 1234);
        JSONObject data = new JSONObject().put("tag_name", "v0.1.15")
            .put("assets", new org.json.JSONArray().put(file));
        AppUpdate.Release release = AppUpdate.Release.fromApi(data);
        assertTrue(release.newer("0.1.9"));
        AppUpdate.Release manifest = new AppUpdate.Release("0.1.15", file);
        assertEquals(release.size, manifest.size);
        assertEquals(release.digest, manifest.digest);
        assertThrows(IOException.class, () -> new AppUpdate.Release("../file", file));
        assertFalse(release.newer("0.1.15"));
        assertFalse(release.newer("0.2.0"));
        assertTrue(release.newer("0.1.15-beta"));
        data.put("prerelease", true);
        assertThrows(IOException.class, () -> AppUpdate.Release.fromApi(data));
        data.put("prerelease", false);
        file.put("name", "other.apk");
        assertThrows(IOException.class, () -> AppUpdate.Release.fromApi(data));
        file.put("name", "ssh-keeper-android.apk").put("digest", "invalid");
        assertThrows(IOException.class, () -> AppUpdate.Release.fromApi(data));
        assertEquals("idle", activity.snapshot().getJSONObject("update").getString("phase"));
        while (shadowOf(activity).getNextStartedActivity() != null) { /* Drain startup permissions. */ }
        action("install_update", "");
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    private PackageInfo apk(int version, String signature) {
        PackageInfo info = new PackageInfo();
        info.packageName = "io.sshkeeper.mobile";
        info.setLongVersionCode(version);
        info.versionName = "0.1." + version;
        info.signingInfo = new SigningInfo();
        shadowOf(info.signingInfo).setSignatures(new Signature[]{new Signature(signature)});
        return info;
    }

    @Test public void requireSameSignerAndHigherApkVersion() {
        PackageInfo local = apk(15, "1122");
        PackageInfo candidate = apk(16, "1122");
        assertTrue(AppUpdate.matches(local, candidate, "0.1.16"));
        assertFalse(AppUpdate.matches(local, candidate, "0.1.17"));
        assertFalse(AppUpdate.matches(local, apk(15, "1122"), "0.1.15"));
        assertFalse(AppUpdate.matches(local, apk(16, "3344"), "0.1.16"));
        PackageInfo unsigned = apk(16, "1122");
        unsigned.signingInfo = new SigningInfo();
        assertFalse(AppUpdate.matches(local, unsigned, "0.1.16"));
        candidate.packageName = "another.app";
        assertFalse(AppUpdate.matches(local, candidate, "0.1.16"));
    }

    @Test public void jumpWithoutPasswordPromptsForKeyAndRespectsCancel() throws Exception {
        String via = "relay@jump.test:22", id = "alice@internal.test:22";
        JSONObject gateway = new JSONObject().put("user","relay").put("host","jump.test").put("port",22);
        JSONObject target = new JSONObject().put("user","alice").put("host","internal.test").put("port",22).put("jump",via);
        accounts.edit().putString(via,gateway.toString()).putString(id,target.toString()).apply();
        action("connect", id);
        AlertDialog login = dialog();
        views(login.getWindow().getDecorView(), EditText.class).get(0).setText("temporary");
        login.getButton(-1).performClick();
        idle();
        dialog().getButton(-1).performClick();
        idle();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
        activity.onActivityResult(12, Activity.RESULT_CANCELED, null);
        assertTrue(service.tabs.isEmpty());
        action("edit", id);
        assertTrue(dialog().isShowing());
        assertFalse(accounts.getString(id, "").contains("temporary"));
    }

    @Test public void manageTwoAccounts() throws Exception {
        add("alice", "work");
        add("bob", "home");
        assertEquals(2, accounts.getAll().size());
        JSONObject bob = new JSONObject(accounts.getString("bob@192.0.2.10:22", ""));
        assertEquals("home", bob.getString("notes"));
        assertFalse(bob.has("interval"));
        assertEquals(2, activity.snapshot().getJSONArray("accounts").length());
        action("key", "alice@192.0.2.10:22");
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
    }
    @Test public void keepaliveAndFilePicker() {
        action("keepalive", "");
        AlertDialog d = dialog();
        views(d.getWindow().getDecorView(), CheckBox.class).get(0).setChecked(false);
        d.getButton(-1).performClick();
        idle();
        action("keepalive", "");
        dialog().dismiss();
        action("config_import", "");
        idle();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
    }
    @Test public void editGatewayAndKeepSecretsSeparate() throws Exception {
        String id = "relay@192.0.2.5:22";
        JSONObject relay = new JSONObject().put("user", "relay").put("host", "192.0.2.5")
            .put("port", 22).put("secret", "TEST");
        accounts.edit().putString(id, relay.toString()).apply();
        assertFalse(activity.snapshot().toString().contains("TEST"));
        assertTrue(activity.snapshot().getJSONArray("accounts").getJSONObject(0).getBoolean("saved"));
        add("alice", "private");
        action("edit", "alice@192.0.2.10:22");
        AlertDialog d = dialog();
        Spinner spinner = views(d.getWindow().getDecorView(), Spinner.class).get(0);
        assertEquals(id, spinner.getItemAtPosition(1));
        spinner.setSelection(1);
        idle();
        d.getButton(-1).performClick();
        idle();
        JSONObject dest = new JSONObject(accounts.getString("alice@192.0.2.10:22", ""));
        assertEquals(id, dest.getString("jump"));
        assertFalse(dest.has("secret"));
        assertEquals(relay.toString(), accounts.getString(id, ""));
    }

    @Test public void lightThemeSurvivesRecreation() throws Exception {
        action("appearance", "");
        ListView themes = dialog().getListView();
        themes.performItemClick(themes.getChildAt(1), 1, 1);
        idle();
        assertEquals(1, activity.getSharedPreferences("settings", 0).getInt("theme", -1));
        MainActivity reopened = Robolectric.buildActivity(MainActivity.class).setup().get();
        idle();
        assertEquals("light", reopened.snapshot().getString("theme"));
    }

    @Test public void terminalFontSetting() {
        action("font", "");
        ListView fonts = dialog().getListView();
        fonts.performItemClick(fonts.getChildAt(2), 2, 2);
        idle();
        assertEquals(2, activity.getSharedPreferences("settings", 0).getInt("font", -1));
    }

    private void await(BooleanSupplier condition) throws Exception {
        for (int i = 0; i < 250; i++) {
            idle();
            if (condition.getAsBoolean()) return;
            Thread.sleep(20);
        }
        fail("Timed out. Service status " + service.status);
    }

    @Test public void rejectedGatewayPausesOnlyGateway() throws Exception {
        Process server = new ProcessBuilder("python3", System.getProperty("ssh.fixture"))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(server.getInputStream()))) {
            int port = Integer.parseInt(lines.readLine());
            String fingerprint = lines.readLine();
            Connection.Login via = new Connection.Login("127.0.0.1", port, "alice", 30, 3,
                "rejected".getBytes(UTF_8), null);
            via.savedGatewayPassword = true;
            Connection.Login target = new Connection.Login("internal.test", 22, "bob", 30, 3,
                "test-bob".getBytes(UTF_8), null);
            accounts.edit().putString(via.account(), "{}").putString(target.account(), "{}").apply();
            SharedPreferences flags = activity.getSharedPreferences("settings", Context.MODE_PRIVATE);
            service.connect(target, via, null, true);
            ShellService.Tab tab = service.selected;
            await(() -> tab.pending != null);
            assertEquals(fingerprint, tab.pending);
            dialog().getButton(-1).performClick();
            await(() -> flags.getBoolean("paused:" + via.account(), false));
            assertFalse(flags.getBoolean("paused:" + target.account(), false));
        } finally { server.destroy(); }
    }

    @Test public void concurrentServiceSessions() throws Exception {
        Process server = new ProcessBuilder("python3", System.getProperty("ssh.fixture"))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(server.getInputStream()))) {
            int port = Integer.parseInt(lines.readLine());
            String fingerprint = lines.readLine();
            for (String user : Arrays.asList("alice", "bob")) {
                Connection.Login login = new Connection.Login("127.0.0.1", port, user, 30, 3,
                    ("test-" + user).getBytes(UTF_8), null);
                boolean saved = user.equals("alice");
                accounts.edit().putString(login.account(), new JSONObject().put("secret", "device-only").toString()).apply();
                service.connect(login, null, null, saved);
                ShellService.Tab tab = service.selected;
                if (user.equals("alice")) {
                    await(() -> tab.pending != null);
                    assertEquals(fingerprint, tab.pending);
                    dialog().getButton(-1).performClick();
                }
                await(() -> tab.ready && tab.snapshot().length > 0);
                assertEquals(saved, new JSONObject(accounts.getString(login.account(), "")).optBoolean("verified"));
                click("Hosts");
            }
            assertEquals(2, activity.snapshot().getJSONArray("recent").length());
            action("clear_recent", "");
            assertEquals(0, activity.snapshot().getJSONArray("recent").length());
            ShellService.Tab a = service.tabs.get(0), b = service.tabs.get(1);
            service.select(a);
            a.send("first".getBytes(UTF_8));
            service.select(b);
            b.send("second".getBytes(UTF_8));
            await(() -> new String(a.snapshot(), UTF_8).equals("alice$ first")
                && new String(b.snapshot(), UTF_8).equals("bob$ second"));
            click("Disconnect");
            dialog().getButton(-1).performClick();
            idle();
            assertEquals(Collections.singletonList(a), service.tabs);
            a.send("!".getBytes(UTF_8));
            await(() -> new String(a.snapshot(), UTF_8).equals("alice$ first!"));
            service.onStartCommand(new Intent("disconnect"), 0, 1);
            assertTrue(service.tabs.isEmpty());
        } finally {
            server.destroy();
        }
    }

    @Test public void rejectMismatchedAccountAndUnknownAction() throws Exception {
        String key = "bob@lab:22";
        JSONObject stored = new JSONObject().put("user", "alice").put("host", "lab").put("port", 22);
        accounts.edit().putString(key, stored.toString()).apply();
        assertEquals(0, activity.snapshot().getJSONArray("accounts").length());
        assertThrows(IllegalArgumentException.class, () -> activity.perform("connect", key));
        add("alice", "private");
        assertThrows(IllegalArgumentException.class, () -> activity.perform("delete", "alice@192.0.2.10:22"));
    }

    @Test public void switchSessions() {
        ShellService.Tab a = service.new Tab(), b = service.new Tab();
        a.address = "alice"; b.address = "bob";
        a.status = b.status = "Connected";
        service.tabs.add(a);
        service.tabs.add(b);
        service.select(a);
        click("bob");
        assertSame(b, service.selected);
        click("Hosts");
        action("session", b.id);
        assertSame(b, service.selected);
        activity.onBackPressed();
        assertNull(service.selected);
        assertEquals(2, service.tabs.size());
    }

    @Test public void quickConnectAndTerminalSettings() throws Exception {
        action("quick", "ssh temp@lab.test -p 6022");
        AlertDialog login = dialog();
        assertTrue(views(login.getWindow().getDecorView(), CheckBox.class).isEmpty());
        login.dismiss();
        action("quick", "ssh temp@lab.test -p 6022 extra");
        assertFalse(login.isShowing());
        assertTrue(accounts.getAll().isEmpty());
        for (String action : Arrays.asList("term", "buffer")) {
            action(action, "");
            ListView options = dialog().getListView();
            options.performItemClick(options.getChildAt(1), 1, 1);
            idle();
        }
        assertEquals("xterm", activity.snapshot().getString("terminal_type"));
        assertEquals(1000, activity.snapshot().getInt("buffer"));
        assertFalse(activity.snapshot().has("palette"));
    }

    @Test public void mobilePreferencesAndGroups() throws Exception {
        add("alice", "work");
        String id = "alice@192.0.2.10:22";
        action("edit", id);
        AlertDialog form = dialog();
        views(form.getWindow().getDecorView(), AutoCompleteTextView.class).get(0).setText("Lab");
        form.getButton(-1).performClick();
        idle();
        assertEquals("Lab", activity.snapshot().getJSONObject("groups").getString(id));
        action("confirm_delete", id);
        dialog().getButton(-2).performClick();
        idle();
        assertTrue(accounts.contains(id));
        assertFalse(activity.snapshot().getBoolean("previews"));
        action("previews", "");
        dialog().getButton(-1).performClick();
        idle();
        assertTrue(activity.snapshot().getBoolean("previews"));
        ShellService.Tab tab = service.new Tab();
        tab.preview = "temporary";
        service.tabs.add(tab);
        action("previews", "");
        assertNull(tab.preview);
        action("shortcuts", "");
        AlertDialog keyboard = dialog();
        ListView choices = keyboard.getListView();
        choices.performItemClick(choices.getChildAt(0), 0, 0);
        keyboard.getButton(-1).performClick();
        idle();
        assertEquals(8, activity.snapshot().getInt("shortcuts"));
        action("confirm_delete", id);
        dialog().getButton(-1).performClick();
        idle();
        assertFalse(accounts.contains(id));
    }

    @Test public void backupPickerAndConflicts() throws Exception {
        action("backup_import", "");
        idle();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
        JSONObject h = new JSONObject().put("name", "lab").put("host", "example.org").put("port", 22)
            .put("user", "bob").put("group", "Lab").put("secret", "device-only");
        String key = Backup.id(h);
        Map<String, String> local = Collections.singletonMap(key, h.toString());
        Backup plan = Backup.export(local, Collections.emptyMap());
        assertFalse(plan.entries.toString().contains("device-only"));
        assertEquals("Lab", Backup.preview(plan.entries, Collections.emptyMap()).accounts.get(key).getString("group"));
        plan.secrets.get(key).put("password", "temporary");
        Backup kept = Backup.preview(plan.entries, local);
        assertTrue(kept.accounts.isEmpty());
        assertEquals(1, kept.skipped);
        h.remove("secret");
        h.put("notes", "local");
        Backup fill = Backup.preview(plan.entries, Collections.singletonMap(key, h.toString()));
        assertEquals(0, fill.added);
        assertEquals(1, fill.secrets.size());
        assertEquals("local", fill.accounts.get(key).getString("notes"));
        plan.entries.getJSONObject(0).getJSONObject("host").put("proxy_jump", "unknown");
        assertTrue(Backup.preview(plan.entries, Collections.emptyMap()).accounts.isEmpty());
    }

    // Replace only the hardware-bound biometric operation in this UI test.
    @org.robolectric.annotation.Implements(value = Vault.class, isInAndroidSdk = false)
    public static class TestVault {
        static final Map<String,byte[]> data = new HashMap<>();
        static int operations, cancelAt;
        @org.robolectric.annotation.Implementation
        public static void authenticate(Activity activity, String identity, byte[] input, boolean save,
                                        java.util.function.Consumer<byte[]> done, java.util.function.Consumer<String> failed) {
            if (++operations == cancelAt) { failed.accept("Cancelled"); return; }
            if (save) data.put(identity, input.clone());
            done.accept(save ? "opaque".getBytes(UTF_8) : data.get(identity).clone());
            Arrays.fill(input, (byte) 0);
        }
    }

    private void importDesktop(java.nio.file.Path dir) throws Exception {
        AlertDialog previous = ShadowAlertDialog.getLatestAlertDialog();
        activity.onActivityResult(13, Activity.RESULT_OK, new Intent().setData(android.net.Uri.fromFile(dir.resolve("full.sshk").toFile())));
        await(() -> ShadowAlertDialog.getLatestAlertDialog() != previous);
        AlertDialog prompt = dialog();
        views(prompt.getWindow().getDecorView(), EditText.class).get(0).setText(java.nio.file.Files.readString(dir.resolve("recovery")));
        prompt.getButton(-1).performClick();
        await(() -> ShadowAlertDialog.getLatestAlertDialog() != prompt);
        dialog().getButton(-1).performClick();
        idle();
    }

    @Test @Config(shadows = TestVault.class)
    public void importedKeyOpensJumpShell() throws Exception {
        String root = System.getenv("KEEPER_EXCHANGE");
        org.junit.Assume.assumeNotNull(root);
        java.nio.file.Path dir = java.nio.file.Paths.get(root);
        TestVault.cancelAt = 2;
        importDesktop(dir);
        assertTrue(accounts.getAll().isEmpty());
        assertTrue(activity.getSharedPreferences("settings", 0).getAll().isEmpty());
        TestVault.cancelAt = -1;
        importDesktop(dir);
        // Restoring the desktop appearance recreates the dashboard.
        activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        idle();
        assertEquals("light", activity.snapshot().getString("theme"));
        assertEquals(2, accounts.getAll().size());
        SharedPreferences prefs = activity.getSharedPreferences("settings", 0);
        assertFalse(prefs.getAll().toString().contains("PRIVATE KEY"));
        assertFalse(activity.snapshot().toString().contains("opaque"));
        assertFalse(activity.snapshot().toString().contains("ssh-ed25519-cert-v01"));
        assertTrue(activity.snapshot().toString().contains("SSH user certificate"));
        assertTrue(activity.snapshot().toString().contains("id_ed25519"));
        Process server = new ProcessBuilder("python3", System.getProperty("ssh.fixture"),
            dir.resolve(".ssh/id_ed25519.pub").toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(server.getInputStream()))) {
            int port = Integer.parseInt(lines.readLine());
            String original = "alice@relay.example.org:22", dest = "bob@example.org:2222";
            JSONObject relay = new JSONObject(accounts.getString(original, "")).put("host", "127.0.0.1").put("port", port);
            JSONObject inside = new JSONObject(accounts.getString(dest, "")).put("jump", Backup.id(relay));
            accounts.edit().remove(original).putString(Backup.id(relay), relay.toString()).putString(dest, inside.toString()).apply();
            int before = TestVault.operations;
            action("connect", dest);
            await(() -> service.selected != null && service.selected.pending != null);
            assertEquals(before + 2, TestVault.operations);
            assertEquals(lines.readLine(), service.selected.pending);
            dialog().getButton(-1).performClick();
            await(() -> service.selected.pending != null);
            dialog().getButton(-1).performClick();
            await(() -> service.selected.ready && service.selected.snapshot().length > 0);
            assertEquals("bob$ ", new String(service.selected.snapshot(), UTF_8));
            assertFalse(new JSONObject(accounts.getString(dest, "")).optBoolean("verified"));
            service.onStartCommand(new Intent("disconnect"), 0, 1);
        } finally { server.destroy(); }
    }

    @Test public void fullDesktopExchange() throws Exception {
        String root = System.getenv("KEEPER_EXCHANGE");
        org.junit.Assume.assumeNotNull(root);
        java.nio.file.Path dir = java.nio.file.Paths.get(root);
        String file = java.nio.file.Files.readString(dir.resolve("full.sshk"));
        char[] pass = java.nio.file.Files.readString(dir.resolve("recovery")).toCharArray();
        Backup imported = Backup.preview(Backup.open(file, pass), Collections.emptyMap());
        assertEquals(2, imported.keys.files.size());
        assertEquals(35, imported.preferences.get("interval"));
        assertEquals(1, imported.preferences.get("theme"));
        String relay = "alice@relay.example.org:22", destination = "bob@example.org:2222";
        String shared = imported.accounts.get(relay).getString("key");
        assertEquals(shared, imported.accounts.get(destination).getString("key"));
        assertEquals(shared, imported.keys.defaults.get("id_ed25519"));
        String relayCert = java.nio.file.Files.readString(dir.resolve(".ssh/relay-cert.pub"));
        String targetCert = java.nio.file.Files.readString(dir.resolve(".ssh/id_ed25519-cert.pub"));
        assertNotEquals(relayCert, targetCert);
        assertEquals(relayCert, imported.accounts.get(relay).getString("certificate"));
        assertEquals(targetCert, imported.accounts.get(destination).getString("certificate"));
        assertEquals(targetCert, imported.keys.metadata.get(SshKeys.DEFAULT_CERT + "id_ed25519"));
        assertEquals(relay, imported.accounts.get(destination).getString("jump"));
        Map<String, Object> prefs = new HashMap<>(imported.preferences);
        prefs.putAll(imported.keys.metadata);
        for (String id : imported.keys.files.keySet()) {
            byte[] raw = imported.keys.files.get(id).getString("private").getBytes(UTF_8);
            assertEquals(id, SshKeys.identify(raw));
            assertEquals(!id.equals(shared), SshKeys.encrypted(raw));
            assertTrue(java.util.Arrays.equals(raw, imported.keys.files.get(id).getString("private").getBytes(UTF_8)));
            prefs.put(id, "opaque");
        }
        Map<String,String> hosts = new HashMap<>();
        imported.accounts.forEach((id, h) -> hosts.put(id, h.toString()));
        assertFalse(hosts.toString().contains("PRIVATE KEY"));
        assertFalse(prefs.toString().contains("PRIVATE KEY"));
        Backup twice = Backup.preview(Backup.open(file, pass), hosts, prefs);
        assertEquals(0, twice.added);
        assertTrue(twice.keys.files.isEmpty());
        assertEquals(0, twice.certificates);
        Map<String,String> legacy = new HashMap<>(hosts);
        JSONObject old = new JSONObject(legacy.get(relay));
        old.remove("certificate");
        old.remove("certificate_file");
        legacy.put(relay, old.toString());
        Backup repair = Backup.preview(Backup.open(file, pass), legacy, prefs);
        assertEquals(1, repair.certificates);
        assertEquals(relayCert, repair.accounts.get(relay).getString("certificate"));
        assertEquals(shared, repair.accounts.get(relay).getString("key"));
        assertTrue(repair.keys.files.isEmpty());
        repair.omitKeys(legacy);
        assertFalse(repair.accounts.get(relay).has("certificate"));
        assertEquals(shared, repair.accounts.get(relay).getString("key"));
        legacy.put(relay, old.put("key", "ssh-key:different").toString());
        Backup unrelated = Backup.preview(Backup.open(file, pass), legacy, prefs);
        assertEquals(0, unrelated.certificates);
        HostTrust pins = new HostTrust(imported.knownHosts, imported.endpoints, Collections.emptyMap());
        assertEquals(2, pins.additions.size());
        assertEquals("ssh-ed25519", HostTrust.algorithms(pins.additions.get(HostTrust.RECORD + "relay.example.org:22")));
        HostTrust conflict = new HostTrust(imported.knownHosts, imported.endpoints, Collections.singletonMap("relay.example.org:22", "old"));
        assertTrue(conflict.additions.isEmpty());
        Backup result = Backup.export(hosts, prefs);
        assertFalse(result.entries.toString().contains("opaque"));
        assertEquals(2, result.keys.files.size());
        for (String id : result.keys.files.keySet())
            result.keys.files.get(id).put("private", imported.keys.files.get(id).getString("private"));
        result.entries.getJSONObject(0).getJSONObject("desktop").put("known_hosts", HostTrust.export(imported.endpoints, pins.additions));
        java.nio.file.Files.write(dir.resolve("mobile-full.sshk"), Backup.seal(result.entries, "迁移口令-测试-123456".toCharArray()));
        result.keys.clear();
        assertFalse(result.entries.toString().contains("PRIVATE KEY"));
        result.omitKeys(hosts);
        assertFalse(result.entries.toString().contains("ssh-ed25519-cert-v01"));
        assertFalse(result.entries.getJSONObject(0).getJSONObject("desktop").has("default_certificates"));
    }

    @Test public void editUserCertificate() throws Exception {
        String root = System.getenv("KEEPER_EXCHANGE");
        org.junit.Assume.assumeNotNull(root);
        java.nio.file.Path file = java.nio.file.Paths.get(root, ".ssh", "relay-cert.pub");
        String cert = java.nio.file.Files.readString(file);
        String id = "alice@relay:22";
        accounts.edit().putString(id, new JSONObject().put("name","relay").put("user","alice")
            .put("host","relay").put("port",22).put("certificate_file","~/.ssh/custom.pub").toString()).commit();
        action("edit", id);
        AlertDialog edit = dialog();
        View form = edit.getWindow().getDecorView();
        views(form, Button.class).stream().filter(b -> b.getText().toString().startsWith("Choose certificate"))
            .findFirst().get().performClick();
        activity.onActivityResult(16, Activity.RESULT_OK, new Intent().setData(android.net.Uri.fromFile(file.toFile())));
        await(() -> views(form, TextView.class).stream().anyMatch(t -> t.getText().toString().equals("SSH user certificate selected")));
        edit.getButton(-1).performClick();
        idle();
        JSONObject saved = new JSONObject(accounts.getString(id, ""));
        assertEquals(cert, saved.getString("certificate"));
        assertEquals("~/.ssh/custom.pub", saved.getString("certificate_file"));
        action("edit", id);
        AlertDialog clear = dialog();
        views(clear.getWindow().getDecorView(), Button.class).stream()
            .filter(b -> b.getText().toString().equals("Remove certificate")).findFirst().get().performClick();
        clear.getButton(-1).performClick();
        idle();
        JSONObject removed = new JSONObject(accounts.getString(id, ""));
        assertFalse(removed.has("certificate"));
        assertFalse(removed.has("certificate_file"));
        assertThrows(org.json.JSONException.class, () -> SshKeys.certificate("ssh-ed25519 AAAA"));
        assertThrows(org.json.JSONException.class, () -> SshKeys.certificate(cert + "\nextra line"));
        assertThrows(org.json.JSONException.class, () -> SshKeys.certificate("ssh-ed25519-cert-v01@openssh.com AAAA"));
        JSONObject entry = new JSONObject().put("certificate", cert);
        String plain = new JSONObject().put("format", "SSH-KEEPER-PLAIN-1")
            .put("entries", new org.json.JSONArray().put(entry)).toString();
        assertThrows(IOException.class, () -> Backup.open(plain, new char[0]));
    }

    @Test public void routeConflictsAndKeyChoices() throws Exception {
        JSONObject target = new JSONObject().put("user","bob").put("host","127.0.0.1").put("port",6001)
            .put("name","一号机").put("jump","alice@relay:22");
        JSONObject gateway = new JSONObject().put("user","alice").put("host","relay").put("port",22).put("name","自变量");
        Map<String,String> hosts = new HashMap<>();
        hosts.put(Backup.id(target), target.toString());
        hosts.put(Backup.id(gateway), gateway.toString());
        Backup file = Backup.export(hosts, Collections.emptyMap());
        JSONObject first = file.entries.getJSONObject(0);
        first.put("identity", new JSONObject().put("Files", new JSONObject().put("private",
            "-----BEGIN OPENSSH PRIVATE KEY-----\ntest\n-----END OPENSSH PRIVATE KEY-----\n")));
        file.entries.getJSONObject(1).put("password","test-only");
        target.remove("jump");
        Backup result = Backup.preview(file.entries, Collections.singletonMap(Backup.id(target), target.toString()));
        assertEquals(1, result.conflicts);
        assertTrue(result.secrets.isEmpty());
        assertTrue(result.accounts.get(Backup.id(gateway)).has("key"));
        String plain = new JSONObject().put("format", "SSH-KEEPER-PLAIN-1").put("entries", file.entries).toString();
        assertThrows(IOException.class, () -> Backup.open(plain, new char[0]));
        result.omitKeys(Collections.emptyMap());
        assertFalse(result.accounts.get(Backup.id(gateway)).has("key"));
        assertTrue(result.keys.files.isEmpty());
        assertTrue(result.keys.metadata.isEmpty());
        first.put("identity", new JSONObject().put("Shared", 1));
        assertThrows(org.json.JSONException.class, () -> Backup.preview(file.entries, Collections.emptyMap()));
    }

    @Test public void interactivePromptAndPortMenu() throws Exception {
        ShellService.Tab tab = service.new Tab();
        tab.address = "bob@lab:22";
        tab.status = "Authentication required";
        tab.challenge = new ShellService.Challenge(tab.address, "Second factor", new String[]{"Code"}, new boolean[]{false});
        ShellService.Challenge challenge = tab.challenge;
        service.tabs.add(tab);
        service.select(tab);
        idle();
        AlertDialog prompt = dialog();
        EditText input = views(prompt.getWindow().getDecorView(), EditText.class).get(0);
        assertFalse(input.isSaveEnabled());
        input.setText("temporary-only");
        prompt.getButton(-1).performClick();
        idle();
        assertEquals("temporary-only", challenge.response.getNow(null)[0]);
        assertEquals("", input.getText().toString());
        assertFalse(activity.snapshot().toString().contains("temporary-only"));
        tab.ready = true;
        click("Ports");
        dialog().getButton(-1).performClick();
        idle();
        AlertDialog add = dialog();
        Spinner mode = views(add.getWindow().getDecorView(), Spinner.class).get(0);
        assertEquals(3, mode.getCount());
        mode.setSelection(2);
        idle();
        assertEquals(1, views(add.getWindow().getDecorView(), EditText.class).size());
        add.dismiss();
        service.select(null);
        action("config_folder", "");
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, shadowOf(activity).getNextStartedActivity().getAction());
    }

    @Test public void aliasesAndNestedRoutesSurviveMigration() throws Exception {
        SshConfig config = new SshConfig("Host 一号机 lab\n HostName internal\n User bob\n ProxyJump edge,relay\n"
            + "Host relay\n User v\n ProxyJump edge\nHost edge\n User u\n");
        Map<String,JSONObject> parsed = new Profiles(Collections.emptyMap()).additions(config);
        assertEquals(4, parsed.size());
        Map<String,String> records = new HashMap<>();
        parsed.forEach((id,h) -> records.put(id,h.toString()));
        assertTrue(new Profiles(records).additions(config).isEmpty());
        Backup exported = Backup.export(records, Collections.emptyMap());
        Backup imported = Backup.preview(exported.entries, Collections.emptyMap());
        assertEquals(4, imported.added);
        Map<String,String> restored = new HashMap<>();
        imported.accounts.forEach((id,h) -> restored.put(id, h.toString()));
        Profiles profiles = new Profiles(restored);
        List<JSONObject> hops = profiles.route(imported.accounts.get("bob@internal:22#2"));
        assertEquals("edge", hops.get(0).getString("name"));
        assertEquals("relay", hops.get(1).getString("name"));
        assertTrue(Backup.preview(exported.entries, restored).accounts.isEmpty());
        assertTrue(Backup.preview(exported.entries, Collections.singletonMap("bob@internal:22", records.get("bob@internal:22"))).accounts.containsKey("bob@internal:22#2"));
    }

    @Test public void distinctAliasDoesNotInheritPassword() throws Exception {
        add("alice", "first");
        String id = "alice@192.0.2.10:22";
        JSONObject old = new JSONObject(accounts.getString(id, "")).put("secret", "test-only");
        accounts.edit().putString(id, old.toString()).apply();
        action("add", "");
        AlertDialog form = dialog();
        List<EditText> fields = views(form.getWindow().getDecorView(), EditText.class);
        fields.get(0).setText("alternate");
        fields.get(1).setText("192.0.2.10");
        fields.get(3).setText("alice");
        form.getButton(-1).performClick();
        idle();
        assertEquals(2, accounts.getAll().size());
        assertFalse(new JSONObject(accounts.getString(id + "#2", "")).has("secret"));
        assertEquals(2, activity.snapshot().getJSONArray("accounts").length());
        action("agent", id);
        dialog().getButton(-2).performClick();
        idle();
        assertTrue(service.tabs.isEmpty());
    }

    @Test public void portableBackup() throws Exception {
        String dir = System.getenv("KEEPER_EXCHANGE");
        char[] pass = "迁移口令-测试-123456".toCharArray();
        String key = "bob@example.org:2222";
        String encoded;
        if (dir == null) {
            JSONObject h = new JSONObject().put("alias", "lab").put("hostname", "example.org")
                .put("user", "bob").put("port", 2222);
            encoded = new String(Backup.seal(new org.json.JSONArray().put(new JSONObject()
                .put("host", h).put("password", "假密码🔑").put("paused", true)), pass), UTF_8);
        } else encoded = java.nio.file.Files.readString(java.nio.file.Paths.get(dir, "desktop.sshk"));
        assertFalse(encoded.contains("假密码"));
        assertThrows(java.security.GeneralSecurityException.class, () -> Backup.open(encoded, "bad".toCharArray()));
        String changed = encoded.substring(0, 64) + (encoded.charAt(64) == 'A' ? 'B' : 'A') + encoded.substring(65);
        assertThrows(java.security.GeneralSecurityException.class, () -> Backup.open(changed, pass));
        Backup plan = Backup.preview(Backup.open(encoded, pass), Collections.emptyMap());
        assertEquals("假密码🔑", plan.secrets.get(key).getString("password"));
        assertTrue(plan.secrets.get(key).getBoolean("paused"));
        if (dir != null) {
            String plain = java.nio.file.Files.readString(java.nio.file.Paths.get(dir, "desktop.sshk.json"));
            assertFalse(Backup.encrypted(plain));
            Backup direct = Backup.preview(Backup.open(plain, new char[0]), Collections.emptyMap());
            assertEquals("假密码🔑", direct.secrets.get(key).getString("password"));
            assertTrue(direct.secrets.get(key).getBoolean("paused"));
            assertEquals("alice@relay.example.org:22", direct.accounts.get(key).getString("jump"));
            assertEquals("alice@relay.example.org:22", plan.accounts.get(key).getString("jump"));
            Map<String, String> records = new HashMap<>();
            plan.accounts.forEach((id, h) -> records.put(id, h.toString()));
            Backup result = Backup.export(records, Collections.singletonMap("paused:" + key, true));
            for (int i = 0; i < result.entries.length(); i++) {
                JSONObject item = result.entries.getJSONObject(i);
                if ("lab".equals(item.getJSONObject("host").getString("alias")))
                    item.put("password", plan.secrets.get(key).getString("password"));
            }
            java.nio.file.Files.write(java.nio.file.Paths.get(dir, "android.sshk"), Backup.seal(result.entries, pass));
        }
    }
}
