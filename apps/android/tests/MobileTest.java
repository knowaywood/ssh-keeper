package io.sshkeeper.mobile;

import android.app.*;
import android.content.*;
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
        action("config", "");
        dialog().getButton(-3).performClick();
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
        action("settings", "");
        ListView menu = dialog().getListView();
        menu.performItemClick(menu.getChildAt(0), 0, 0);
        idle();
        ListView themes = dialog().getListView();
        themes.performItemClick(themes.getChildAt(1), 1, 1);
        idle();
        assertEquals(1, activity.getSharedPreferences("settings", 0).getInt("theme", -1));
        MainActivity reopened = Robolectric.buildActivity(MainActivity.class).setup().get();
        idle();
        assertEquals("light", reopened.snapshot().getString("theme"));
    }

    @Test public void terminalFontSetting() {
        action("settings", "");
        ListView menu = dialog().getListView();
        menu.performItemClick(menu.getChildAt(2), 2, 2);
        idle();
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
                service.connect(login, null, null, false);
                ShellService.Tab tab = service.selected;
                if (user.equals("alice")) {
                    await(() -> tab.pending != null);
                    assertEquals(fingerprint, tab.pending);
                    dialog().getButton(-1).performClick();
                }
                await(() -> tab.ready && tab.snapshot().length > 0);
                click("Hosts");
            }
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
        click("Hosts");
        action("session", b.id);
        assertSame(b, service.selected);
        activity.onBackPressed();
        assertNull(service.selected);
        assertEquals(2, service.tabs.size());
    }

    @Test public void backupPickerAndConflicts() throws Exception {
        action("backup", "");
        dialog().getButton(-3).performClick();
        idle();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
        JSONObject h = new JSONObject().put("name", "lab").put("host", "example.org").put("port", 22)
            .put("user", "bob").put("secret", "device-only");
        String key = Backup.id(h);
        Map<String, String> local = Collections.singletonMap(key, h.toString());
        Backup plan = Backup.export(local, Collections.emptyMap());
        assertFalse(plan.entries.toString().contains("device-only"));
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
