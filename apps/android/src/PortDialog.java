package io.sshkeeper.mobile;

import android.app.*;
import android.text.InputType;
import android.widget.*;
import java.util.*;

/** Session-scoped forwards, bound to the loopback address on the listening side. */
final class PortDialog {
    private final Activity activity;
    private final ShellService.Tab tab;

    PortDialog(Activity activity, ShellService.Tab tab) { this.activity = activity; this.tab = tab; }

    void show() {
        if (!tab.ready) { toast("Connect first"); return; }
        List<String> labels = new ArrayList<>(tab.forwards.keySet());
        String[] items = new String[labels.size()];
        for (int i = 0; i < items.length; i++) {
            String label = labels.get(i);
            items[i] = label + " → " + tab.forwards.get(label);
        }
        AlertDialog.Builder dialog = new AlertDialog.Builder(activity).setTitle("Port forwarding")
            .setNegativeButton("Close", null).setPositiveButton("Add", (d,w) -> add());
        if (items.length == 0) dialog.setMessage("No active forwards. Disconnecting closes all ports for this session.");
        else dialog.setItems(items, (d,i) -> {
            String label = labels.get(i), dest = tab.forwards.get(label);
            if (dest == null) return;
            String target = label.startsWith("Dynamic") ? "127.0.0.1:0" : dest;
            int colon = target.lastIndexOf(':');
            new AlertDialog.Builder(activity).setTitle("Stop forwarding?").setMessage(items[i])
                .setNegativeButton("Cancel", null).setPositiveButton("Stop", (confirm,w) ->
                    tab.forward(label.split(" ")[0], Integer.parseInt(label.split(" ")[1]),
                        target.substring(0, colon), Integer.parseInt(target.substring(colon + 1)), true, this::finish)).show();
        });
        dialog.show();
    }

    private void toast(String message) { Toast.makeText(activity, message, Toast.LENGTH_LONG).show(); }
    private void finish(String error) {
        if (activity.isDestroyed() || activity.isFinishing()) return;
        if (error != null) toast(error);
        if (tab.ready) show();
    }

    private EditText field(LinearLayout form, String hint, boolean numeric) {
        EditText input = new EditText(activity);
        input.setHint(hint);
        input.setSingleLine(true);
        if (numeric) input.setInputType(InputType.TYPE_CLASS_NUMBER);
        form.addView(input);
        return input;
    }

    private void add() {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * activity.getResources().getDisplayMetrics().density);
        form.setPadding(pad, pad / 2, pad, 0);
        Spinner type = new Spinner(activity);
        type.setAdapter(new ArrayAdapter<>(activity, android.R.layout.simple_spinner_dropdown_item,
            new String[]{"Local · phone → server", "Remote · server → phone", "Dynamic · SOCKS5"}));
        form.addView(type);
        TextView note = new TextView(activity);
        note.setText("Requests a listener on 127.0.0.1. The destination is reached from the opposite end. Server policy controls remote exposure.");
        form.addView(note);
        EditText from = field(form, "Listening port", true);
        EditText host = field(form, "Destination host", false);
        host.setText("127.0.0.1");
        EditText to = field(form, "Destination port", true);
        type.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onNothingSelected(AdapterView<?> parent) {}
            public void onItemSelected(AdapterView<?> parent, android.view.View row, int index, long id) {
                host.setVisibility(index == 2 ? android.view.View.GONE : android.view.View.VISIBLE);
                to.setVisibility(host.getVisibility());
                note.setText(index == 2 ? "Other apps on this phone can use this SOCKS5 port through your SSH session until stopped."
                    : "Requests a listener on 127.0.0.1. The destination is reached from the opposite end. Server policy controls remote exposure.");
            }
        });
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(form);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle("New port forward").setView(scroll)
            .setNegativeButton("Cancel", null).setPositiveButton("Start", null).show();
        dialog.getButton(-1).setOnClickListener(v -> {
            try {
                int index = type.getSelectedItemPosition();
                int listen = Integer.parseInt(from.getText().toString()), dest = index == 2 ? 1 : Integer.parseInt(to.getText().toString());
                String address = index == 2 ? "127.0.0.1" : host.getText().toString().trim();
                if (listen < 1 || listen > 65535 || dest < 1 || dest > 65535 ||
                        !address.matches("[a-zA-Z0-9._:][a-zA-Z0-9._:-]*")) throw new NumberFormatException();
                dialog.dismiss();
                tab.forward(new String[]{"Local", "Remote", "Dynamic"}[index], listen, address, dest, false, this::finish);
            } catch (NumberFormatException invalid) { toast("Enter a hostname or IP and ports from 1 to 65535"); }
        });
    }
}
