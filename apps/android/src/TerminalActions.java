package io.sshkeeper.mobile;

import android.app.*;
import android.content.*;
import android.os.*;
import android.text.InputType;
import android.webkit.WebView;
import android.widget.*;
import java.util.*;
import org.json.JSONArray;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Terminal text actions are bound to one WebView, even across asynchronous dialogs. */
final class TerminalActions {
    private static final String COMMANDS = "terminal-commands-v1";
    private final Activity activity;
    private final WebView web;
    private final SharedPreferences prefs;
    private AlertDialog dialog;
    private boolean closed, busy;

    TerminalActions(Activity activity, WebView web) {
        this.activity = activity;
        this.web = web;
        prefs = activity.getSharedPreferences("terminal", Context.MODE_PRIVATE);
    }

    void close() {
        closed = true;
        if (dialog != null) dialog.dismiss();
    }

    private void message(String text) {
        if (!closed) Toast.makeText(activity, text, Toast.LENGTH_SHORT).show();
    }

    void selection(String text) {
        if (closed) return;
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle("Terminal")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Paste", (d, w) -> paste());
        if (!text.trim().isEmpty()) {
            builder.setMessage(text.length() > 180 ? text.substring(0, 180) + "…" : text)
                .setNeutralButton("Copy", (d, w) -> {
                    if (closed) return;
                    ClipData clip = ClipData.newPlainText("Terminal", text);
                    PersistableBundle extras = new PersistableBundle();
                    extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
                    clip.getDescription().setExtras(extras);
                    activity.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
                    if (Build.VERSION.SDK_INT < 33) message("Copied");
                });
        }
        dialog = builder.show();
        dialog.setOnDismissListener(d -> {
            if (!closed) web.evaluateJavascript("clearSelection()", null);
        });
    }

    private void paste() {
        if (closed) return;
        ClipData clip = activity.getSystemService(ClipboardManager.class).getPrimaryClip();
        CharSequence text = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
        if (text == null || text.length() == 0) { message("No text to paste"); return; }
        reviewPaste(text.toString());
    }

    void reviewPaste(String input) {
        if (closed) return;
        if (input.length() > 65536) { message("Paste up to 64K characters"); return; }
        int end = input.length();
        while (end > 0 && (input.charAt(end - 1) == '\n' || input.charAt(end - 1) == '\r')) end--;
        String text = input.substring(0, end).replace("\r\n", "\n").replace('\r','\n');
        if (text.isEmpty()) return;
        if (text.codePoints().anyMatch(c -> Character.isISOControl(c) && c != '\n' && c != '\t')) {
            message("Cannot paste terminal control codes"); return;
        }
        if (!text.contains("\n") && !text.contains("\t")) { insert(text); return; }
        dialog = new AlertDialog.Builder(activity).setTitle("Paste into terminal?")
            .setMessage("Line breaks or tabs may run commands.\n\n" + text)
            .setNegativeButton("Cancel", null).setPositiveButton("Paste", (d,w) -> insert(text)).show();
    }

    private void insert(String text) {
        if (closed) return;
        String encoded = Base64.getEncoder().encodeToString(text.getBytes(UTF_8));
        web.evaluateJavascript("insertText('" + encoded + "')", null);
    }

    void commands() {
        if (closed || busy) return;
        String data = prefs.getString(COMMANDS, null);
        if (data == null) { edit(new ArrayList<>(), -1); return; }
        busy = true;
        try {
            Credentials.use(activity, COMMANDS, Base64.getDecoder().decode(data), false, bytes -> {
                busy = false;
                try {
                    JSONArray list = new JSONArray(new String(bytes, UTF_8));
                    List<String> items = new ArrayList<>();
                    for (int i = 0; i < list.length(); i++) items.add(list.getString(i));
                    if (!closed) show(items);
                } catch (Exception e) { message("Could not read commands"); }
                finally { Arrays.fill(bytes, (byte) 0); }
            }, this::failed);
        } catch (IllegalArgumentException e) { failed("Could not read commands"); }
    }

    private void failed(String error) { busy = false; message(error); }

    private void show(List<String> items) {
        dialog = new AlertDialog.Builder(activity).setTitle("Tap to insert · Hold to edit")
            .setItems(items.toArray(new String[0]), (d, i) -> insert(items.get(i)))
            .setNegativeButton("Close", null)
            .setPositiveButton("Add command", (d,w) -> edit(items, -1)).show();
        dialog.getListView().setOnItemLongClickListener((parent, view, index, id) -> {
            dialog.dismiss();
            edit(items, index);
            return true;
        });
    }

    private void edit(List<String> items, int index) {
        if (closed) return;
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSaveEnabled(false);
        input.setHint("e.g. pwd");
        if (index >= 0) input.setText(items.get(index));
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle("Quick command")
            .setMessage("Saved on this device. Press Enter in the terminal to run it.")
            .setView(input).setNegativeButton("Cancel", null).setPositiveButton("Save", null);
        if (index >= 0) builder.setNeutralButton("Delete", (d,w) -> { items.remove(index); save(items); });
        dialog = builder.show();
        dialog.getButton(-1).setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty() || text.length() > 4096 || text.codePoints().anyMatch(Character::isISOControl)) {
                input.setError("Enter a single line up to 4096 characters"); return;
            }
            if (index >= 0) items.set(index, text); else items.add(text);
            dialog.dismiss();
            save(items);
        });
    }

    private void save(List<String> items) {
        if (items.isEmpty()) { prefs.edit().remove(COMMANDS).apply(); return; }
        busy = true;
        Credentials.use(activity, COMMANDS, new JSONArray(items).toString().getBytes(UTF_8), true, bytes -> {
            busy = false;
            prefs.edit().putString(COMMANDS, Base64.getEncoder().encodeToString(bytes)).apply();
            if (!closed) show(items);
        }, this::failed);
    }
}
