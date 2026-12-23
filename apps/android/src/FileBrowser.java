package io.sshkeeper.mobile;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

final class FileBrowser {
    static final int UPLOAD = 21, DOWNLOAD = 22;
    private final Activity activity;
    private final ShellService.Tab tab;
    private String folder, download;
    private boolean closed;

    FileBrowser(Activity activity, ShellService.Tab tab) {
        this.activity = activity;
        this.tab = tab;
    }

    void close() { closed = true; }
    private <T> void work(String label, Callable<T> task, Consumer<T> done) {
        AlertDialog progress = new AlertDialog.Builder(activity).setMessage(label)
            .setCancelable(false).show();
        new Thread(() -> {
            try {
                T result = task.call();
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    progress.dismiss();
                    if (!closed) done.accept(result);
                });
            } catch (Exception e) {
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    progress.dismiss();
                    if (!closed) toast("SFTP · " + e.getMessage());
                });
            }
        }, "sftp").start();
    }
    private void toast(String text) { Toast.makeText(activity, text, Toast.LENGTH_LONG).show(); }

    void browse(String path) {
        work("Loading directory…", () -> {
            try (RemoteFiles files = tab.files()) {
                folder = path == null ? files.home() : path;
                return files.list(folder);
            }
        }, this::show);
    }
    private void show(List<RemoteFiles.Item> items) {
        String[] rows = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            RemoteFiles.Item item = items.get(i);
            rows[i] = item.directory ? "▸  " + item.name + "/" : item.name + "  ·  " + item.size + " B";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle("SFTP · " + folder)
            .setItems(rows, (dialog, index) -> {
                if (closed) return;
                RemoteFiles.Item item = items.get(index);
                String full = RemoteFiles.child(folder, item.name);
                if (item.directory) browse(full);
                else {
                    download = full;
                    activity.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                        .putExtra(Intent.EXTRA_TITLE, item.name), DOWNLOAD);
                }
            }).setNegativeButton("Close", null)
            .setPositiveButton("Upload", (d, w) -> {
                if (!closed) activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), UPLOAD);
            });
        if (!folder.equals("/")) builder.setNeutralButton("Parent folder", (d, w) -> {
            if (!closed) browse(folder.substring(0, Math.max(1, folder.lastIndexOf('/'))));
        });
        builder.show();
    }

    void picked(int request, Uri uri) {
        if (closed || uri == null) return;
        ContentResolver resolver = activity.getContentResolver();
        if (request == DOWNLOAD && download != null) {
            String source = download;
            work("Downloading…", () -> {
                try (RemoteFiles files = tab.files(); OutputStream out = resolver.openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException("Could not write file");
                    files.download(source, out);
                }
                return "Download complete";
            }, this::toast);
        } else if (request == UPLOAD) {
            work("Reading file name…", () -> {
                try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    return c != null && c.moveToFirst() ? c.getString(0) : "";
                }
            }, name -> {
                EditText input = new EditText(activity);
                input.setSingleLine();
                input.setText(name);
                new AlertDialog.Builder(activity).setTitle("Upload to " + folder).setView(input)
                    .setNegativeButton("Cancel", null).setPositiveButton("Upload", (d, w) -> {
                        if (closed) return;
                        String filename = input.getText().toString();
                        work("Uploading…", () -> {
                            String path = RemoteFiles.child(folder, filename);
                            try (RemoteFiles files = tab.files(); InputStream in = resolver.openInputStream(uri)) {
                                if (in == null) throw new IOException("Could not read file");
                                files.upload(path, in);
                            }
                            return "Upload complete";
                        }, result -> { toast(result); browse(folder); });
                    }).show();
            });
        }
    }
}
