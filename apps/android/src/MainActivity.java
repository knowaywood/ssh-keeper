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
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import org.json.*;

public final class MainActivity extends Activity implements ShellService.Listener {
    private static final int BG = 0xff0b1220, PANEL = 0xff192539, WHITE = 0xffedf4ff,
        MUTED = 0xffaabbd2, MINT = 0xff5eead4;
    private SharedPreferences hosts;
    private ShellService service;
    private LinearLayout root;
    private WebView terminal;
    private TextView state;
    private boolean loaded;
    private AlertDialog trust;
    private final ServiceConnection binding = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((ShellService.Local) binder).service();
            service.attach(MainActivity.this);
            changed();
        }
        public void onServiceDisconnected(ComponentName name) { service = null; }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        getWindow().setDecorFitsSystemWindows(false);
        hosts = getSharedPreferences("accounts", MODE_PRIVATE);
        root = column();
        root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets pad = insets.getInsets(WindowInsets.Type.systemBars() |
                WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
            v.setPadding(pad.left, pad.top, pad.right, pad.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(root);
        bindService(new Intent(this, ShellService.class), binding, BIND_AUTO_CREATE);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
    }

    @Override protected void onDestroy() {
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
        pad(b, 12, 8);
        b.setOnClickListener(v -> action.run());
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
        root.removeAllViews();
        if (terminal != null) { terminal.destroy(); terminal = null; }
        loaded = false;
    }

    private void home() {
        closeView();
        LinearLayout list = column();
        pad(list, 18, 18);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        root.addView(scroll, -1, -1);
        list.addView(label("SSH  /  KEEPER", 13, MINT));
        LinearLayout top = row();
        grow(top, label("我的主机", 29, WHITE));
        top.addView(button("＋ 添加", () -> edit(null, new JSONObject())));
        list.addView(top);
        if (service.status != null) list.addView(label(service.status, 14, MUTED));
        if (hosts.getAll().isEmpty()) {
            list.addView(label("\n添加第一台服务器", 21, WHITE));
            list.addView(label("输入地址和用户名即可开始。可以为同一台服务器添加多个账号。", 15, MUTED));
        }
        for (String id : new TreeSet<>(hosts.getAll().keySet())) {
            JSONObject h;
            try { h = new JSONObject(hosts.getString(id, "")); }
            catch (JSONException e) { continue; }
            LinearLayout card = column();
            card.setBackground(background(PANEL));
            pad(card, 12, 10);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
            params.topMargin = dp(14);
            list.addView(card, params);
            card.addView(label(h.optString("name"), 20, WHITE));
            card.addView(label(identity(h), 15, MUTED));
            card.addView(label((h.has("secret") ? "系统验证" : "连接时输入密码")
                + (h.optInt("interval") > 0 ? "   ·   心跳 " + h.optInt("interval") + " 秒" : ""), 13, MUTED));
            LinearLayout actions = row();
            grow(actions, button("编辑", () -> edit(id, h)));
            if (h.has("secret")) grow(actions, button("查看密码", () -> unlock(h, bytes -> {
                TextView text = label(new String(bytes, StandardCharsets.UTF_8), 18, WHITE);
                Arrays.fill(bytes, (byte) 0);
                pad(text, 24, 16);
                AlertDialog dialog = new AlertDialog.Builder(this).setTitle("已保存的密码")
                    .setView(text).setPositiveButton("关闭", null).create();
                dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                dialog.show();
                text.postDelayed(dialog::dismiss, 15000);
            })));
            Button connect = button("连接", () -> login(h));
            connect.setTextColor(BG);
            connect.setBackground(background(MINT));
            grow(actions, connect);
            card.addView(actions);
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
        EditText name = field(form, "名称（选填）", old.optString("name"), 1);
        EditText host = field(form, "IP 或主机名", old.optString("host"), 1);
        EditText port = field(form, "端口", old.optString("port", "22"), 2);
        EditText user = field(form, "用户名", old.optString("user"), 1);
        EditText password = field(form, old.has("secret") ? "留空保留密码" : "密码（选填）", "", SECRET);
        CheckBox clear = new CheckBox(this);
        clear.setText("删除已保存的密码");
        if (old.has("secret")) form.addView(clear);
        form.addView(label("心跳间隔（秒），填 0 关闭", 13, MUTED));
        EditText interval = field(form, "秒", old.optString("interval", "60"), 2);
        if (id != null) {
            SharedPreferences pins = getSharedPreferences("pins", MODE_PRIVATE);
            String endpoint = old.optString("host") + ":" + old.optInt("port");
            String fingerprint = pins.getString(endpoint, null);
            if (fingerprint != null) {
                form.addView(button("主机密钥指纹", () -> new AlertDialog.Builder(this)
                    .setTitle(endpoint).setMessage(fingerprint +
                        "\n\n仅在与管理员核实密钥已更换后移除。此操作影响该地址和端口的所有账号。")
                    .setNegativeButton("关闭", null).setPositiveButton("移除信任", (d, w) -> {
                        pins.edit().remove(endpoint).apply();
                        message("下次连接请重新核对指纹");
                    }).show()));
            }
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this).setTitle(id == null ? "添加主机" : "编辑主机")
            .setView(scroll).setNegativeButton("取消", null).setPositiveButton("保存", null);
        if (id != null) builder.setNeutralButton("删除", (d, w) -> new AlertDialog.Builder(this)
            .setMessage("删除 " + identity(old) + " 及其保存的密码？")
            .setNegativeButton("取消", null).setPositiveButton("删除", (a, b) -> {
                hosts.edit().remove(id).apply(); home();
            }).show());
        AlertDialog dialog = builder.create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        dialog.getButton(-1).setOnClickListener(v -> {
            try {
                int p = Integer.parseInt(value(port)), seconds = Integer.parseInt(value(interval));
                String address = value(host).toLowerCase(Locale.ROOT);
                if (p < 1 || p > 65535 || seconds < 0 || seconds > 86400 ||
                    !address.matches("[a-z0-9._:-]+") || !value(user).matches("[^@\\s]+")) {
                    message("请检查主机、用户名、端口和心跳间隔"); return;
                }
                JSONObject h = new JSONObject().put("user", value(user)).put("host", address)
                    .put("port", p).put("interval", seconds);
                h.put("name", value(name).isEmpty() ? identity(h) : value(name));
                String key = identity(h);
                if (!key.equals(id) && hosts.contains(key)) { message("此账号已存在，请编辑原记录"); return; }
                Runnable save = () -> {
                    SharedPreferences.Editor editor = hosts.edit();
                    if (id != null) editor.remove(id);
                    editor.putString(key, h.toString()).apply();
                    dialog.dismiss();
                    home();
                };
                if (password.length() > 0 && !clear.isChecked()) {
                    Vault.authenticate(this, key, password.getText().toString().getBytes(StandardCharsets.UTF_8),
                        true, blob -> {
                            try { h.put("secret", Base64.getEncoder().encodeToString(blob)); save.run(); }
                            catch (JSONException e) { message("保存失败"); }
                        }, this::message);
                } else {
                    if (!clear.isChecked() && old.has("secret")) {
                        if (!key.equals(id)) { message("修改连接目标时请重新输入密码，或勾选删除密码"); return; }
                        h.put("secret", old.getString("secret"));
                    }
                    save.run();
                }
            } catch (Exception e) { message("请检查端口和心跳间隔"); }
        });
    }

    private void unlock(JSONObject h, Consumer<byte[]> action) {
        Vault.authenticate(this, identity(h), Base64.getDecoder().decode(h.optString("secret")),
            false, action, this::message);
    }
    private void login(JSONObject h) {
        Consumer<byte[]> connect = password -> service.connect(h.optString("host"), h.optInt("port"),
            h.optString("user"), password, h.optInt("interval"));
        if (h.has("secret")) { unlock(h, connect); return; }
        LinearLayout form = column();
        pad(form, 20, 6);
        EditText pw = field(form, "仅本次使用", "", SECRET);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle(identity(h)).setView(form)
            .setNegativeButton("取消", null).setPositiveButton("连接", (d, w) ->
                connect.accept(pw.getText().toString().getBytes(StandardCharsets.UTF_8))).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }

    @Override public void changed() {
        if (!service.active()) { home(); return; }
        if (terminal == null) showTerminal();
        state.setText(service.address + "\n" + service.status);
        if (service.pending != null && trust == null) {
            trust = new AlertDialog.Builder(this).setTitle("首次连接 · 核对主机密钥")
                .setMessage(service.address + "\n\n" + service.pending +
                    "\n\n请与管理员提供的指纹核对，确认一致后才会发送密码。")
                .setCancelable(false).setNegativeButton("取消", (d, w) -> service.disconnect())
                .setPositiveButton("信任并连接", (d, w) -> service.approve()).show();
        }
    }

    @Override public void data(byte[] bytes) {
        if (terminal != null && loaded)
            terminal.evaluateJavascript("receive('" + Base64.getEncoder().encodeToString(bytes) + "')", null);
    }
    private void showTerminal() {
        closeView();
        LinearLayout bar = row();
        pad(bar, 8, 4);
        state = label("", 14, MINT);
        grow(bar, state);
        bar.addView(button("断开", this::confirmClose));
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
                runOnUiThread(() -> { if (web == terminal) service.send(text.getBytes(StandardCharsets.UTF_8)); });
            }
            @JavascriptInterface public void resize(int cols, int rows) {
                runOnUiThread(() -> { if (web == terminal) service.resize(cols, rows); });
            }
            @JavascriptInterface public void loaded() {
                runOnUiThread(() -> {
                    if (web != terminal) return;
                    loaded = true;
                    service.replay();
                });
            }
        }, "Keeper");
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        web.loadUrl("file:///android_asset/terminal.html");
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        LinearLayout keys = row();
        scroll.addView(keys);
        keys.addView(button("键盘", () -> {
            web.requestFocus();
            web.evaluateJavascript("keyboard()", v -> getSystemService(InputMethodManager.class)
                .showSoftInput(web, InputMethodManager.SHOW_IMPLICIT));
        }));
        String[] names = {"Esc", "Tab", "Ctrl+C", "Ctrl+D", "↑", "↓", "←", "→", "Enter"};
        String[] codes = {"\033", "\t", "\003", "\004", "\033[A", "\033[B", "\033[D", "\033[C", "\r"};
        for (int i = 0; i < codes.length; i++) {
            byte[] sequence = codes[i].getBytes(StandardCharsets.UTF_8);
            keys.addView(button(names[i], () -> service.send(sequence)));
        }
        root.addView(scroll);
    }
    private void confirmClose() {
        new AlertDialog.Builder(this).setMessage("断开当前 SSH 会话？").setNegativeButton("取消", null)
            .setPositiveButton("断开", (d, w) -> service.disconnect()).show();
    }
    @Override public void onBackPressed() {
        if (service != null && service.active()) moveTaskToBack(true);
        else super.onBackPressed();
    }
}
