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
    org.robolectric.android.controller.ActivityController<MainActivity> controller;
    ShellService service;
    SharedPreferences accounts;

    @Before public void start() {
        Application app = RuntimeEnvironment.getApplication();
        accounts = app.getSharedPreferences("accounts", Context.MODE_PRIVATE);
        service = Robolectric.buildService(ShellService.class).create().get();
        shadowOf(app).setComponentNameAndServiceForBindService(
            new ComponentName(app, ShellService.class), service.onBind(new Intent()));
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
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
        for (ImageButton b : views(root(), ImageButton.class)) {
            if (title.equals(b.getContentDescription())) { b.performClick(); idle(); return; }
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
        AppUpdate.Release release = AppUpdate.Release.fromApi(data, false);
        assertNull(AppUpdate.Release.fromApi(data, true));
        JSONObject emulator = new JSONObject(file.toString())
            .put("name", "ssh-keeper-android-x86_64.apk").put("size", 4321);
        data.getJSONArray("assets").put(emulator);
        assertEquals(4321, AppUpdate.Release.fromApi(data, true).size);
        assertEquals(1234, AppUpdate.Release.fromApi(data, false).size);
        assertTrue(release.newer("0.1.9"));
        AppUpdate.Release manifest = new AppUpdate.Release("0.1.15", file);
        assertEquals(release.size, manifest.size);
        assertEquals(release.digest, manifest.digest);
        assertThrows(IOException.class, () -> new AppUpdate.Release("../file", file));
        assertFalse(release.newer("0.1.15"));
        assertFalse(release.newer("0.2.0"));
        assertTrue(release.newer("0.1.15-beta"));
        data.put("prerelease", true);
        assertThrows(IOException.class, () -> AppUpdate.Release.fromApi(data, false));
        data.put("prerelease", false);
        file.put("name", "other.apk");
        assertThrows(IOException.class, () -> AppUpdate.Release.fromApi(data, false));
        file.put("name", "ssh-keeper-android.apk").put("digest", "invalid");
        assertThrows(IOException.class, () -> AppUpdate.Release.fromApi(data, false));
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
    @Test public void quickKeepalivePreservesOverrides() throws Exception {
        JSONObject host = new JSONObject().put("host", "example.org").put("port", 22)
            .put("user", "user").put("interval", 20).put("misses", 10);
        accounts.edit().putString(Profiles.id(host), host.toString()).apply();
        activity.getSharedPreferences("settings", 0).edit().putInt("interval", 90).putInt("misses", 5).apply();
        action("set_keepalive", "off");
        assertFalse(activity.snapshot().getJSONObject("defaults").getBoolean("enabled"));
        JSONObject custom = activity.snapshot().getJSONArray("accounts").getJSONObject(0)
            .getJSONObject("profile").getJSONObject("keepalive");
        assertTrue(custom.getBoolean("enabled"));
        assertEquals(20, custom.getInt("server_alive_interval"));
        action("set_keepalive", "on");
        JSONObject defaults = activity.snapshot().getJSONObject("defaults");
        assertTrue(defaults.getBoolean("enabled"));
        assertEquals(90, defaults.getInt("server_alive_interval"));
        assertEquals(5, defaults.getInt("server_alive_count_max"));
        assertThrows(IllegalArgumentException.class, () -> activity.perform("set_keepalive", "invalid"));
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

    @Test public void terminalFontSetting() throws Exception {
        SharedPreferences prefs = activity.getSharedPreferences("settings", 0);
        assertEquals(12, activity.snapshot().getInt("font"));
        prefs.edit().putInt("font", 1).apply();
        assertEquals(13, activity.snapshot().getInt("font"));
        prefs.edit().putInt("font", 2).apply();
        action("font", "");
        SeekBar slider = views(dialog().getWindow().getDecorView(), SeekBar.class).get(0);
        assertEquals(4, slider.getMin());
        assertEquals(40, slider.getMax());
        assertEquals(1, slider.getKeyProgressIncrement());
        assertEquals(15, slider.getProgress());
        slider.setProgress(23);
        dialog().getButton(-1).performClick();
        idle();
        assertEquals(23, activity.snapshot().getInt("font"));
        action("font", "");
        slider = views(dialog().getWindow().getDecorView(), SeekBar.class).get(0);
        dialog().getButton(-3).performClick();
        assertEquals(12, slider.getProgress());
        dialog().getButton(-2).performClick();
        idle();
        assertEquals(23, activity.snapshot().getInt("font"));
    }

    @Test public void darkTerminalSharesOneSizeAcrossHostsOnLightDashboard() throws Exception {
        SharedPreferences prefs = activity.getSharedPreferences("settings", 0);
        prefs.edit().putInt("theme", 1).putString("terminalStyle", new JSONObject().put("size", 19).toString())
            .putString("terminalStyle:alice", new JSONObject().put("size", 24).toString()).apply();
        controller.recreate();
        activity = controller.get();
        idle();
        assertEquals(19, activity.snapshot().getInt("font"));
        ShellService.Tab tab = service.new Tab();
        tab.address = "alice";
        service.tabs.add(tab);
        service.select(tab);
        View content = activity.findViewById(android.R.id.content);
        assertEquals(TerminalControls.PANEL, ((android.graphics.drawable.ColorDrawable) content.getBackground()).getColor());
        android.webkit.WebView web = views(root(), android.webkit.WebView.class).get(0);
        assertTrue(shadowOf(web).getLastLoadedUrl().contains("size=19&"));
        click("A+");
        ShellService.Tab other = service.new Tab();
        other.address = "bob";
        service.tabs.add(other);
        service.select(other);
        web = views(root(), android.webkit.WebView.class).get(0);
        assertTrue(shadowOf(web).getLastLoadedUrl().contains("size=20&"));
        activity.onBackPressed();
        assertEquals("light", activity.snapshot().getString("theme"));
        assertEquals(0xfff4f6fb, ((android.graphics.drawable.ColorDrawable) content.getBackground()).getColor());
    }

    private static void touch(View view, int action, float... xs) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[xs.length];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[xs.length];
        for (int i = 0; i < xs.length; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = i;
            props[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = xs[i];
            coords[i].y = 100;
            coords[i].pressure = 1;
        }
        MotionEvent event = MotionEvent.obtain(1, android.os.SystemClock.uptimeMillis(), action,
            xs.length, props, coords, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try { view.dispatchTouchEvent(event); }
        finally { event.recycle(); }
    }

    @Test public void pinchChangesTerminalFontAndSurvivesReopen() throws Exception {
        ShellService.Tab tab = service.new Tab();
        tab.address = "alice";
        tab.status = "Connected";
        service.tabs.add(tab);
        service.select(tab);
        android.webkit.WebView web = views(root(), android.webkit.WebView.class).get(0);
        assertFalse(web.getSettings().supportZoom());
        assertTrue(shadowOf(web).getLastLoadedUrl().contains("size=12&"));
        assertEquals(4, web.getSettings().getMinimumFontSize());
        assertEquals(4, web.getSettings().getMinimumLogicalFontSize());
        int second = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        touch(web, MotionEvent.ACTION_DOWN, 100);
        touch(web, MotionEvent.ACTION_POINTER_DOWN | second, 100, 200);
        touch(web, MotionEvent.ACTION_MOVE, 50, 250);
        assertEquals("window.setTerminalFont?.(24)", shadowOf(web).getLastEvaluatedJavascript());
        // Small movements across the rounding boundary should not flicker between sizes.
        touch(web, MotionEvent.ACTION_MOVE, 50, 255);
        assertEquals("window.setTerminalFont?.(24)", shadowOf(web).getLastEvaluatedJavascript());
        touch(web, MotionEvent.ACTION_POINTER_UP | second, 50, 250);
        touch(web, MotionEvent.ACTION_MOVE, 60);
        touch(web, MotionEvent.ACTION_UP, 60);
        assertEquals(24, activity.snapshot().getInt("font"));
        click("A+");
        assertEquals(25, activity.snapshot().getInt("font"));
        click("A−");
        assertTrue(views(root(), SeekBar.class).isEmpty());
        assertEquals(24, activity.snapshot().getInt("font"));
        activity.onBackPressed();
        action("session", tab.id);
        web = views(root(), android.webkit.WebView.class).get(0);
        assertTrue(shadowOf(web).getLastLoadedUrl().contains("size=24&"));
        touch(web, MotionEvent.ACTION_DOWN, 40);
        touch(web, MotionEvent.ACTION_POINTER_DOWN | second, 40, 240);
        touch(web, MotionEvent.ACTION_MOVE, 130, 150);
        assertEquals("window.setTerminalFont?.(4)", shadowOf(web).getLastEvaluatedJavascript());
        touch(web, MotionEvent.ACTION_CANCEL, 130, 150);
        assertEquals(4, activity.snapshot().getInt("font"));
        click("A−");
        assertEquals(4, activity.snapshot().getInt("font"));
        touch(web, MotionEvent.ACTION_DOWN, 110);
        touch(web, MotionEvent.ACTION_POINTER_DOWN | second, 110, 140);
        touch(web, MotionEvent.ACTION_MOVE, 10, 310);
        assertEquals("window.setTerminalFont?.(40)", shadowOf(web).getLastEvaluatedJavascript());
        touch(web, MotionEvent.ACTION_MOVE, 10, 280);
        assertEquals("window.setTerminalFont?.(36)", shadowOf(web).getLastEvaluatedJavascript());
        touch(web, MotionEvent.ACTION_POINTER_UP, 10, 280);
        touch(web, MotionEvent.ACTION_UP, 280);
        idle();
        assertEquals(36, activity.snapshot().getInt("font"));
        assertSame(tab, service.selected);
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

    @Test @Config(shadows = TestVault.class)
    public void saveAndInsertCommandWithoutEnter() throws Exception {
        int verifications = TestVault.operations;
        android.webkit.WebView web = new android.webkit.WebView(activity);
        TerminalActions actions = new TerminalActions(activity, web);
        actions.commands();
        AlertDialog edit = dialog();
        String command = "echo 中文";
        views(edit.getWindow().getDecorView(), EditText.class).get(0).setText(command);
        edit.getButton(-1).performClick();
        AlertDialog saved = nextDialog(edit);
        saved.getButton(-2).performClick();
        idle();
        String encoded = activity.getSharedPreferences("terminal", 0).getString("terminal-commands-v1", "");
        assertTrue(Credentials.current(Base64.getDecoder().decode(encoded)));
        actions.commands();
        ListView list = nextDialog(saved).getListView();
        assertEquals(command, list.getItemAtPosition(0));
        list.performItemClick(list.getChildAt(0), 0, 0);
        idle();
        assertEquals("insertText('" + Base64.getEncoder().encodeToString(command.getBytes(UTF_8)) + "')",
            shadowOf(web).getLastEvaluatedJavascript());
        assertEquals(verifications, TestVault.operations);
        actions.close();
    }

    @Test public void terminalClipboard() {
        android.webkit.WebView web = new android.webkit.WebView(activity);
        TerminalActions actions = new TerminalActions(activity, web);
        actions.selection("你好");
        dialog().getButton(-3).performClick();
        idle();
        assertEquals("你好", activity.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText());
        actions.reviewPaste("pwd\r\n");
        String first = shadowOf(web).getLastEvaluatedJavascript();
        assertEquals("insertText('cHdk')", first);
        actions.reviewPaste("pwd\nls");
        dialog().getButton(-2).performClick();
        idle();
        actions.reviewPaste("\033[31m");
        assertEquals(first, shadowOf(web).getLastEvaluatedJavascript());
        actions.reviewPaste("pwd\nls");
        dialog().getButton(-1).performClick();
        idle();
        assertEquals("insertText('cHdkCmxz')", shadowOf(web).getLastEvaluatedJavascript());
        actions.close();
        actions.reviewPaste("stale");
        assertEquals("insertText('cHdkCmxz')", shadowOf(web).getLastEvaluatedJavascript());
    }

    @Test public void pinAndUnpin() throws Exception {
        add("alice", "");
        String id = "alice@192.0.2.10:22";
        action("pin", id);
        assertEquals(id, activity.snapshot().getJSONArray("pinned").getString(0));
        action("unpin", id);
        assertEquals(0, activity.snapshot().getJSONArray("pinned").length());
    }

    private String nextHeartbeat(BufferedReader lines) throws Exception {
        await(() -> { try { return lines.ready(); } catch (IOException e) { return false; } });
        return lines.readLine();
    }

    @Test public void switchAppsWithLiveShell() throws Exception {
        Process server = new ProcessBuilder("python3", System.getProperty("ssh.fixture"))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(server.getInputStream()))) {
            int port = Integer.parseInt(lines.readLine());
            String fingerprint = lines.readLine();
            service.connect(new Connection.Login("127.0.0.1", port, "alice", 60, 3,
                "test-alice".getBytes(UTF_8), null), null, null, false);
            ShellService.Tab tab = service.selected;
            await(() -> tab.pending != null);
            assertEquals(fingerprint, tab.pending);
            dialog().getButton(-1).performClick();
            await(() -> tab.ready && tab.snapshot().length > 0);
            android.webkit.WebView web = views(root(), android.webkit.WebView.class).get(0);
            Object bridge = shadowOf(web).getJavascriptInterface("Keeper");
            bridge.getClass().getMethod("loaded").invoke(bridge);
            idle();
            String initial = shadowOf(web).getLastEvaluatedJavascript();
            controller.pause().stop();
            tab.send("while-away".getBytes(UTF_8));
            await(() -> new String(tab.snapshot(), UTF_8).equals("alice$ while-away"));
            assertEquals("Stopped UI received terminal output", initial, shadowOf(web).getLastEvaluatedJavascript());
            assertEquals("heartbeat alice", nextHeartbeat(lines));
            controller.restart().start().resume().visible();
            idle();
            assertSame(tab, service.selected);
            assertSame(web, views(root(), android.webkit.WebView.class).get(0));
            String missed = Base64.getEncoder().encodeToString("while-away".getBytes(UTF_8));
            assertEquals("receive('" + missed + "')", shadowOf(web).getLastEvaluatedJavascript());
            tab.send("!".getBytes(UTF_8));
            await(() -> new String(tab.snapshot(), UTF_8).equals("alice$ while-away!"));
            controller.recreate();
            activity = controller.get();
            idle();
            assertSame(tab, service.selected);
            assertTrue(tab.ready);
            tab.send("again".getBytes(UTF_8));
            await(() -> new String(tab.snapshot(), UTF_8).equals("alice$ while-away!again"));
            tab.disconnect();
        } finally { server.destroy(); }
    }

    @Test public void reconnectAfterBackgroundLoss() throws Exception {
        Process server = new ProcessBuilder("python3", System.getProperty("ssh.fixture"))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(server.getInputStream()))) {
            int port = Integer.parseInt(lines.readLine());
            lines.readLine();
            service.connect(new Connection.Login("127.0.0.1", port, "alice", 0, 3,
                "test-alice".getBytes(UTF_8), null), null, null, false);
            ShellService.Tab tab = service.selected;
            await(() -> tab.pending != null);
            dialog().getButton(-1).performClick();
            await(() -> tab.ready);
            activity.onBackPressed();
            controller.pause().stop();
            tab.send("background".getBytes(UTF_8));
            await(() -> new String(tab.snapshot(), UTF_8).contains("background"));
            assertFalse("Keepalive was disabled", lines.ready());
            server.destroy();
            await(() -> service.tabs.isEmpty());
            controller.restart().start().resume().visible();
            idle();
            assertEquals(tab.id, activity.snapshot().getString("retry"));
            action("reconnect", tab.id);
            assertTrue(views(dialog().getWindow().getDecorView(), EditText.class).get(0).getText().toString().isEmpty());
            dialog().getButton(-2).performClick();
        } finally { server.destroy(); }
    }

    @Test public void disconnectOnlyRequestedSessionFromConnections() throws Exception {
        Process server = new ProcessBuilder("python3", System.getProperty("ssh.fixture"))
            .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(server.getInputStream()))) {
            int port = Integer.parseInt(lines.readLine());
            String fingerprint = lines.readLine();
            for (int i = 0; i < 2; i++) {
                Connection.Login login = new Connection.Login("127.0.0.1", port, "alice", 30, 3,
                    "test-alice".getBytes(UTF_8), null);
                service.connect(login, null, null, false);
                ShellService.Tab tab = service.selected;
                if (i == 0) {
                    await(() -> tab.pending != null);
                    assertEquals(fingerprint, tab.pending);
                    dialog().getButton(-1).performClick();
                }
                await(() -> tab.ready && tab.snapshot().length > 0);
                activity.onBackPressed();
            }
            ShellService.Tab first = service.tabs.get(0), second = service.tabs.get(1);
            assertEquals(first.address, second.address);
            assertEquals(1, first.number);
            assertEquals(2, second.number);
            assertEquals(2, activity.snapshot().getJSONArray("sessions").getJSONObject(1).getInt("number"));
            action("confirm_disconnect", first.id);
            assertTrue(shadowOf(dialog()).getMessage().toString().contains("#1"));
            assertNull(service.selected);
            dialog().getButton(-2).performClick();
            idle();
            assertTrue(first.ready && second.ready);
            action("confirm_disconnect", first.id);
            dialog().getButton(-1).performClick();
            idle();
            assertNull(service.selected);
            assertEquals(Collections.singletonList(second), service.tabs);
            assertEquals(2, second.number);
            assertFalse(activity.snapshot().has("retry"));
            assertEquals(second.id, activity.snapshot().getJSONArray("sessions").getJSONObject(0).getString("id"));
            action("confirm_disconnect", first.id);
            second.send("alive".getBytes(UTF_8));
            await(() -> new String(second.snapshot(), UTF_8).equals("alice$ alive"));
            action("confirm_disconnect", second.id);
            dialog().getButton(-1).performClick();
            idle();
            assertTrue(service.tabs.isEmpty());
            assertEquals(1, activity.snapshot().getJSONArray("recent").length());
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
            for (String key : Arrays.asList("←", "↑", "↓", "→", "Ctrl+C", "Ctrl+D", "Enter")) click(key);
            await(() -> new String(b.snapshot(), UTF_8).endsWith("\033[D\033[A\033[B\033[C\003\004\r"));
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

    @Test public void terminalControlsFollowSessionAndShortcuts() throws Exception {
        add("alice", "");
        activity.getSharedPreferences("settings", 0).edit().putStringSet("shortcuts", Collections.singleton("Tab")).apply();
        ShellService.Tab a = service.new Tab(), b = service.new Tab();
        a.address = "alice@192.0.2.10:22";
        a.status = "Connecting";
        service.tabs.add(a);
        service.select(a);
        assertTrue(views(root(), TextView.class).stream().anyMatch(t -> "server".contentEquals(t.getText())));
        assertTrue(views(root(), TextView.class).stream().anyMatch(t -> "Connecting".contentEquals(t.getText())));
        assertEquals(3, views(root(), Button.class).size());
        click("Tab");
        click("Quick commands");
        assertEquals("Quick command", shadowOf(dialog()).getTitle());
        dialog().getButton(-2).performClick();
        idle();
        a.ready = true;
        a.status = "Connected";
        b.address = "bob";
        service.tabs.add(b);
        activity.changed();
        assertTrue(views(root(), TextView.class).stream().anyMatch(t -> a.address.contentEquals(t.getText())));
        assertEquals(5, views(root(), Button.class).size());
        click("Ports");
        dialog().getButton(-2).performClick();
        idle();
        android.webkit.WebView web = views(root(), android.webkit.WebView.class).get(0);
        service.tabs.remove(b);
        activity.changed();
        assertEquals(3, views(root(), Button.class).size());
        assertSame(web, views(root(), android.webkit.WebView.class).get(0));
        click("Disconnect");
        dialog().getButton(-2).performClick();
        idle();
        assertSame(a, service.selected);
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
        public static javax.crypto.SecretKey localKey() {
            return new javax.crypto.spec.SecretKeySpec(new byte[32], "AES");
        }

        @org.robolectric.annotation.Implementation
        public static void verify(Activity activity, String title, Runnable done,
                                  java.util.function.Consumer<String> failed) {
            if (++operations == cancelAt) failed.accept("Cancelled");
            else done.run();
        }

        @org.robolectric.annotation.Implementation
        public static void unlockOld(Activity activity, String identity, byte[] input, String title,
                                     java.util.function.Consumer<byte[]> done, java.util.function.Consumer<String> failed) {
            verify(activity, title, () -> done.accept(data.get(identity).clone()), failed);
            Arrays.fill(input, (byte) 0);
        }
    }

    private AlertDialog nextDialog(AlertDialog previous) throws Exception {
        await(() -> ShadowAlertDialog.getLatestAlertDialog() != previous);
        return dialog();
    }

    private AlertDialog exportDialog() throws Exception {
        AlertDialog previous = ShadowAlertDialog.getLatestAlertDialog();
        action("backup_export", "");
        return nextDialog(previous);
    }

    @Test @Config(shadows = TestVault.class)
    public void onlyExportVerifiesDuringBackupRoundTrip() throws Exception {
        org.json.JSONArray entries = new org.json.JSONArray();
        for (int i = 0; i < 12; i++) {
            JSONObject host = new JSONObject().put("alias", "host" + i).put("hostname", "test.local")
                .put("port", 2200 + i).put("user", "test");
            entries.put(new JSONObject().put("host", host).put("password", "fixture-" + i));
        }
        entries.getJSONObject(0).put("desktop", new JSONObject().put("manual",
            new JSONObject().put("config", "Host test")));
        android.net.Uri input = android.net.Uri.parse("content://test/one-shot.sshk");
        File output = new File(activity.getCacheDir(), "batch-out.sshk");
        byte[] archive = Backup.seal(entries, "sample".toCharArray());
        int[] reads = {0};
        shadowOf(activity.getContentResolver()).registerInputStreamSupplier(input,
            () -> new ByteArrayInputStream(++reads[0] == 1 ? archive : new byte[0]));
        int before = TestVault.operations;
        AlertDialog previous = ShadowAlertDialog.getLatestAlertDialog();
        activity.onActivityResult(13, Activity.RESULT_OK, new Intent().setData(input));
        AlertDialog password = nextDialog(previous);
        views(password.getWindow().getDecorView(), EditText.class).get(0).setText("sample");
        password.getButton(-1).performClick();
        nextDialog(password).getButton(-1).performClick();
        await(() -> accounts.getAll().size() == 12);
        assertEquals(before, TestVault.operations);
        assertEquals(1, reads[0]);
        assertFalse(accounts.getAll().toString().contains("fixture-"));
        SharedPreferences flags = activity.getSharedPreferences("settings", 0);
        assertTrue(flags.contains(Backup.MANUAL));
        AlertDialog review = exportDialog();
        review.getButton(-1).performClick();
        AlertDialog save = nextDialog(review);
        save.getButton(-1).performClick();
        idle();
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
        android.net.Uri destination = android.net.Uri.parse("content://test/backup.sshk");
        shadowOf(activity.getContentResolver()).registerOutputStream(destination, new FileOutputStream(output));
        activity.onActivityResult(14, Activity.RESULT_OK, new Intent().setData(destination));
        await(() -> flags.getAll().keySet().stream().anyMatch(k -> k.startsWith("recovery:")));
        assertEquals(before + 1, TestVault.operations);
        assertTrue(output.length() > 0);
        Map<String, ?> saved = accounts.getAll();
        accounts.edit().clear().apply();
        activity.onActivityResult(13, Activity.RESULT_OK, new Intent().setData(android.net.Uri.fromFile(output)));
        nextDialog(save).getButton(-1).performClick();
        await(() -> accounts.getAll().size() == 12);
        assertEquals(before + 1, TestVault.operations);
        assertNotEquals(saved, accounts.getAll());
        // Restoring the exported theme recreates the activity.
        activity = Robolectric.buildActivity(MainActivity.class).setup().get();
        idle();
        String account = "test@test.local:2207";
        byte[] blob = Base64.getDecoder().decode(new JSONObject(accounts.getString(account, "")).getString("secret"));
        try (Credentials session = new Credentials()) {
            assertEquals("fixture-7", new String(session.convert(account, blob.clone(), false), UTF_8));
            assertThrows(java.security.GeneralSecurityException.class, () ->
                session.convert("other@test.local:2207", blob, false));
        }
        assertEquals(before + 1, TestVault.operations);
    }

    @Test @Config(shadows = TestVault.class)
    public void revealMatchesDesktopAndAllowsScreenshots() throws Exception {
        int before = TestVault.operations;
        assertEquals(0, activity.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE);
        add("alice", "");
        String id = "alice@192.0.2.10:22";
        action("edit", id);
        AlertDialog edit = dialog();
        assertEquals(0, edit.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE);
        views(edit.getWindow().getDecorView(), EditText.class).get(4).setText("fixture-password");
        edit.getButton(-1).performClick();
        await(() -> !edit.isShowing());
        assertFalse(accounts.getString(id, "").contains("fixture-password"));
        assertEquals(before, TestVault.operations);

        TestVault.cancelAt = before + 1;
        action("reveal", id);
        assertSame(edit, ShadowAlertDialog.getLatestAlertDialog());
        TestVault.cancelAt = -1;
        action("reveal", id);
        AlertDialog shown = nextDialog(edit);
        assertEquals(before + 2, TestVault.operations);
        assertEquals(0, shown.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE);
        List<TextView> text = views(shown.getWindow().getDecorView(), TextView.class);
        TextView secret = text.stream().filter(t -> t.getText().toString().equals("fixture-password")).findFirst().get();
        assertTrue(text.stream().anyMatch(t -> t.getText().toString().contains("30s")));
        shown.getButton(-3).performClick();
        assertEquals("fixture-password", activity.getSystemService(ClipboardManager.class)
            .getPrimaryClip().getItemAt(0).getText().toString());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(30));
        assertFalse(shown.isShowing());
        assertEquals("", secret.getText().toString());
        action("reveal", id);
        AlertDialog again = nextDialog(shown);
        activity.onPause();
        idle();
        assertFalse(again.isShowing());
        assertEquals(before + 3, TestVault.operations);
    }

    @Test @Config(shadows = TestVault.class)
    public void exportsFailClosedOnCancellation() throws Exception {
        while (shadowOf(activity).getNextStartedActivity() != null) { /* Drain startup permissions. */ }
        add("alice", "");
        int before = TestVault.operations;
        TestVault.cancelAt = before + 1;
        action("config_export", "");
        assertNull(shadowOf(activity).getNextStartedActivity());
        TestVault.cancelAt = before + 2;
        AlertDialog review = exportDialog();
        review.getButton(-1).performClick();
        idle();
        assertSame(review, ShadowAlertDialog.getLatestAlertDialog());
        assertNull(shadowOf(activity).getNextStartedActivity());
        TestVault.cancelAt = -1;
        action("config_export", "");
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
        assertEquals(before + 3, TestVault.operations);
    }

    @Test @Config(shadows = TestVault.class)
    public void oldRecordsRequireExplicitUpgradeAndCancelStopsTheChain() throws Exception {
        for (int i = 0; i < 2; i++) {
            JSONObject h = new JSONObject().put("host", "legacy.test").put("user", "test")
                .put("port", 22 + i).put("secret", "b2xk");
            TestVault.data.put(Backup.id(h), ("sample-" + i).getBytes(UTF_8));
            accounts.edit().putString(Backup.id(h), h.toString()).apply();
        }
        int before = TestVault.operations;
        Map<String, ?> original = accounts.getAll();
        AlertDialog review = exportDialog();
        review.getButton(-1).performClick();
        AlertDialog first = nextDialog(review);
        assertEquals(before, TestVault.operations);
        first.getButton(-1).performClick();
        nextDialog(first).getButton(-2).performClick();
        idle();
        assertEquals(before + 1, TestVault.operations);
        assertEquals(original, accounts.getAll());

        review = exportDialog();
        review.getButton(-1).performClick();
        first = nextDialog(review);
        first.getButton(-1).performClick();
        AlertDialog second = nextDialog(first);
        second.getButton(-1).performClick();
        AlertDialog save = nextDialog(second);
        save.getButton(-2).performClick();
        idle();
        assertEquals(before + 3, TestVault.operations);
        assertEquals(original, accounts.getAll());
    }

    private AlertDialog exportLegacy() throws Exception {
        AlertDialog review = exportDialog();
        review.getButton(-1).performClick();
        AlertDialog upgrade = nextDialog(review);
        upgrade.getButton(-1).performClick();
        AlertDialog save = nextDialog(upgrade);
        save.getButton(-1).performClick();
        idle();
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
        return save;
    }

    @Test @Config(shadows = TestVault.class)
    public void upgradeOnlyAfterSuccessfulFileCloseAndRetryWithoutAuthentication() throws Exception {
        String id = "test@old.test:22";
        String old = new JSONObject().put("host","old.test").put("user","test")
            .put("port",22).put("secret","b2xk").toString();
        accounts.edit().putString(id, old).apply();
        TestVault.data.put(id, "test-password".getBytes(UTF_8));
        SharedPreferences flags = activity.getSharedPreferences("settings", 0);
        exportLegacy();
        activity.onActivityResult(14, Activity.RESULT_CANCELED, null);
        assertEquals(old, accounts.getString(id,""));

        AlertDialog save = exportLegacy();
        int before = TestVault.operations;
        android.net.Uri bad = android.net.Uri.parse("content://test/full");
        shadowOf(activity.getContentResolver()).registerOutputStream(bad, new ByteArrayOutputStream() {
            @Override public void close() throws IOException { throw new IOException("no space"); }
        });
        activity.onActivityResult(14, Activity.RESULT_OK, new Intent().setData(bad));
        AlertDialog retry = nextDialog(save);
        assertEquals(old, accounts.getString(id, ""));
        assertTrue(flags.getAll().isEmpty());
        retry.getButton(-1).performClick();
        idle();
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(activity).getNextStartedActivity().getAction());
        android.net.Uri ok = android.net.Uri.parse("content://test/new");
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        shadowOf(activity.getContentResolver()).registerOutputStream(ok, data);
        activity.onActivityResult(14, Activity.RESULT_OK, new Intent().setData(ok));
        await(() -> flags.contains("recovery:" + SshKeys.digest(data.toByteArray())));
        assertTrue(Backup.encrypted(data.toString("UTF-8")));
        assertNotEquals(old, accounts.getString(id,""));
        assertEquals(before, TestVault.operations);
        AlertDialog review = exportDialog();
        review.getButton(-1).performClick();
        nextDialog(review).getButton(-2).performClick();
        idle();
        assertEquals(before + 1, TestVault.operations);
    }

    @Test @Config(shadows = TestVault.class)
    public void wrappedCredentialUpgradesWithOneExportCheck() throws Exception {
        String id = "test@wrapped.test:22";
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        TestVault.data.put(Credentials.WRAP_ID, key);
        activity.getSharedPreferences("credential-key", 0).edit().putString("wrapped", "b2xk").apply();
        byte[] prefix = "SSHK-AES2:".getBytes(UTF_8);
        javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"));
        cipher.updateAAD(prefix);
        cipher.updateAAD(id.getBytes(UTF_8));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write(prefix);
        bytes.write(cipher.getIV());
        bytes.write(cipher.doFinal("fixture".getBytes(UTF_8)));
        String old = new JSONObject().put("host","wrapped.test").put("user","test")
            .put("port",22).put("secret",Base64.getEncoder().encodeToString(bytes.toByteArray())).toString();
        accounts.edit().putString(id, old).apply();
        int before = TestVault.operations;
        action("connect", id);
        assertEquals(before, TestVault.operations);
        AlertDialog review = exportDialog();
        review.getButton(-1).performClick();
        AlertDialog save = nextDialog(review);
        save.getButton(-1).performClick();
        idle();
        android.net.Uri ok = android.net.Uri.parse("content://test/wrapped");
        shadowOf(activity.getContentResolver()).registerOutputStream(ok, new ByteArrayOutputStream());
        activity.onActivityResult(14, Activity.RESULT_OK, new Intent().setData(ok));
        await(() -> !old.equals(accounts.getString(id, "")));
        byte[] updated = Base64.getDecoder().decode(new JSONObject(accounts.getString(id, "")).getString("secret"));
        assertTrue(Credentials.current(updated));
        try (Credentials session = new Credentials()) {
            assertEquals("fixture", new String(session.convert(id, updated, false), UTF_8));
        }
        assertEquals(before + 1, TestVault.operations);
    }

    @Test @Config(shadows = TestVault.class)
    public void backgroundDuringUpgradeDoesNotContinuePrompting() throws Exception {
        String id = "test@old.test:22";
        String old = new JSONObject().put("host","old.test").put("user","test")
            .put("port",22).put("secret","b2xk").toString();
        accounts.edit().putString(id, old).apply();
        TestVault.data.put(id, "test-password".getBytes(UTF_8));
        accounts.edit().putString("other@old.test:22", new JSONObject(old).put("user", "other").toString()).apply();
        TestVault.data.put("other@old.test:22", "other-password".getBytes(UTF_8));
        int before = TestVault.operations;
        AlertDialog review = exportDialog();
        review.getButton(-1).performClick();
        AlertDialog upgrade = nextDialog(review);
        upgrade.getButton(-1).performClick();
        AlertDialog verify = nextDialog(upgrade);
        activity.onStop();
        idle();
        assertFalse(verify.isShowing());
        assertEquals(before + 1, TestVault.operations);
        assertEquals(old, accounts.getString(id, ""));
    }

    @Test @Config(shadows = TestVault.class)
    public void exportNeverOverwritesNewerLocalCredentials() throws Exception {
        String id = "test@old.test:22";
        JSONObject h = new JSONObject().put("host","old.test").put("user","test")
            .put("port",22).put("secret","b2xk");
        accounts.edit().putString(id, h.toString()).apply();
        TestVault.data.put(id, "test-password".getBytes(UTF_8));
        exportLegacy();
        String newer = h.put("secret","bmV3").toString();
        accounts.edit().putString(id, newer).apply();
        android.net.Uri ok = android.net.Uri.parse("content://test/changed");
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        shadowOf(activity.getContentResolver()).registerOutputStream(ok, data);
        activity.onActivityResult(14, Activity.RESULT_OK, new Intent().setData(ok));
        SharedPreferences flags = activity.getSharedPreferences("settings", 0);
        await(() -> flags.contains("recovery:" + SshKeys.digest(data.toByteArray())));
        assertEquals(newer, accounts.getString(id,""));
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

        int checks = TestVault.operations;
        importDesktop(dir);
        await(() -> accounts.getAll().size() == 2);
        assertEquals(checks, TestVault.operations);
        // Restoring the desktop appearance recreates the dashboard.
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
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
            relay.put("enabled", true).put("interval", 60);
            inside.put("enabled", true).put("interval", 60);
            accounts.edit().remove(original).putString(Backup.id(relay), relay.toString()).putString(dest, inside.toString()).apply();
            int before = TestVault.operations;
            action("connect", dest);
            await(() -> service.selected != null && service.selected.pending != null);
            assertEquals(before, TestVault.operations);
            assertEquals(lines.readLine(), service.selected.pending);
            dialog().getButton(-1).performClick();
            await(() -> service.selected.pending != null);
            dialog().getButton(-1).performClick();
            await(() -> service.selected.ready && service.selected.snapshot().length > 0);
            assertEquals("bob$ ", new String(service.selected.snapshot(), UTF_8));
            assertFalse(new JSONObject(accounts.getString(dest, "")).optBoolean("verified"));
            ShellService.Tab tab = service.selected;
            controller.pause().stop();
            assertEquals(Set.of("heartbeat alice", "heartbeat bob"),
                Set.of(nextHeartbeat(lines), nextHeartbeat(lines)));
            controller.restart().start().resume().visible();
            idle();
            assertSame(tab, service.selected);
            tab.send("still here".getBytes(UTF_8));
            await(() -> new String(tab.snapshot(), UTF_8).equals("bob$ still here"));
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
        old.put("certificate_file", "~/.ssh/local-cert.pub");
        legacy.put(relay, old.toString());
        Backup repair = Backup.preview(Backup.open(file, pass), legacy, prefs);
        assertEquals(1, repair.certificates);
        assertEquals(relayCert, repair.accounts.get(relay).getString("certificate"));
        assertEquals(shared, repair.accounts.get(relay).getString("key"));
        assertTrue(repair.keys.files.isEmpty());
        repair.omitKeys(legacy);
        assertFalse(repair.accounts.get(relay).has("certificate"));
        assertEquals("~/.ssh/local-cert.pub", repair.accounts.get(relay).getString("certificate_file"));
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
