package io.sshkeeper.mobile;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.function.LongConsumer;

final class FileBrowser {
    static final int UPLOAD = 21, DOWNLOAD = 22;
    private final Activity activity;
    private final ShellService.Tab tab;
    private String folder, download;
    private long downloadSize, uploadSize;
    private AlertDialog pending;
    private boolean closed;

    FileBrowser(Activity activity, ShellService.Tab tab) {
        this.activity = activity;
        this.tab = tab;
    }

    void close() {
        closed = true;
        if (pending != null) pending.dismiss();
    }
    private String size(long bytes) { return Formatter.formatShortFileSize(activity, bytes); }
    private final class Transfer implements LongConsumer {
        final long total;
        final ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        final AlertDialog dialog;
        private long next;
        Transfer(String label, long total) {
            this.total = total;
            bar.setIndeterminate(total <= 0);
            dialog = new AlertDialog.Builder(activity).setTitle(label).setMessage(size(0)).setView(bar)
                .setCancelable(false).create();
        }
        @Override public void accept(long bytes) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now < next && bytes != total) return;
            next = now + 150;
            activity.runOnUiThread(() -> {
                if (closed || !dialog.isShowing()) return;
                int percent = total > 0 ? (int) Math.min(100, 100.0 * bytes / total) : 0;
                bar.setProgress(percent);
                dialog.setMessage(total > 0 ? size(bytes) + " / " + size(total) + " · " + percent + "%" : size(bytes));
            });
        }
    }
    private <T> void work(String label, Callable<T> task, Consumer<T> done) {
        work(new AlertDialog.Builder(activity).setMessage(label).setCancelable(false).create(), task, done);
    }
    private <T> void work(AlertDialog progress, Callable<T> task, Consumer<T> done) {
        pending = progress;
        progress.show();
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
            rows[i] = item.directory ? "▸  " + item.name + "/" : item.name + "  ·  " + size(item.size);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity).setTitle("SFTP · " + folder)
            .setItems(rows, (dialog, index) -> {
                if (closed) return;
                RemoteFiles.Item item = items.get(index);
                String full = RemoteFiles.child(folder, item.name);
                if (item.directory) browse(full);
                else {
                    download = full;
                    downloadSize = item.size;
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
        pending = builder.show();
    }

    void picked(int request, Uri uri) {
        if (closed || uri == null) return;
        ContentResolver resolver = activity.getContentResolver();
        if (request == DOWNLOAD && download != null) {
            String source = download;
            Transfer transfer = new Transfer("Downloading…", downloadSize);
            work(transfer.dialog, () -> {
                try (RemoteFiles files = tab.files(); OutputStream out = resolver.openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException("Could not write file");
                    files.download(source, out, transfer);
                }
                return "Download complete";
            }, this::toast);
        } else if (request == UPLOAD) {
            work("Reading file name…", () -> {
                uploadSize = -1;
                try (Cursor c = resolver.query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                    if (c == null || !c.moveToFirst()) return "";
                    int size = c.getColumnIndex(OpenableColumns.SIZE);
                    if (size >= 0 && !c.isNull(size)) uploadSize = c.getLong(size);
                    int name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    return name < 0 ? "" : c.getString(name);
                }
            }, name -> {
                EditText input = new EditText(activity);
                input.setSingleLine();
                input.setText(name);
                pending = new AlertDialog.Builder(activity).setTitle("Upload to " + folder).setView(input)
                    .setNegativeButton("Cancel", null).setPositiveButton("Upload", (d, w) -> {
                        if (closed) return;
                        String filename = input.getText().toString();
                        Transfer transfer = new Transfer("Uploading…", uploadSize);
                        work(transfer.dialog, () -> {
                            String path = RemoteFiles.child(folder, filename);
                            try (RemoteFiles files = tab.files(); InputStream in = resolver.openInputStream(uri)) {
                                if (in == null) throw new IOException("Could not read file");
                                files.upload(path, in, transfer);
                            }
                            return "Upload complete";
                        }, result -> { toast(result); browse(folder); });
                    }).show();
            });
        }
    }
}
