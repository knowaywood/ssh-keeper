package io.sshkeeper.mobile;

import android.app.*;
import android.content.*;
import android.os.*;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.concurrent.*;

public final class ShellService extends Service {
    interface Listener {
        void changed();
        void data(byte[] bytes);
    }
    final class Local extends Binder {
        ShellService service() { return ShellService.this; }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;
    final java.util.List<Tab> tabs = new java.util.ArrayList<>();
    Tab selected;
    String status;

    @Override public IBinder onBind(Intent intent) { return new Local(); }
    boolean active() { return selected != null; }
    void attach(Listener ui) { listener = ui; }
    void select(Tab tab) {
        if (tab != null && !tabs.contains(tab)) return;
        selected = tab;
        if (listener != null) listener.changed();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && "disconnect".equals(intent.getAction())) disconnectAll();
        if (tabs.isEmpty()) stopSelf();
        return START_NOT_STICKY;
    }

    private void updateNotification() {
        if (tabs.isEmpty()) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("ssh", "SSH sessions", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ShellService.class)
            .setAction("disconnect"), PendingIntent.FLAG_IMMUTABLE);
        startForeground(1, new Notification.Builder(this, "ssh").setSmallIcon(R.drawable.icon)
            .setContentTitle("SSH Keeper").setContentText(tabs.size() + " SSH sessions · Tap to return")
            .setContentIntent(open).setOngoing(true).addAction(0, "Disconnect all", stop).build());
    }

    void connect(Connection.Login login, Connection.Login jump, String encrypted, boolean saved) {
        if (tabs.isEmpty()) startForegroundService(new Intent(this, ShellService.class));
        Tab tab = new Tab();
        tabs.add(tab);
        selected = tab;
        status = null;
        updateNotification();
        tab.start(login, jump, encrypted, saved);
    }

    private void disconnectAll() {
        for (Tab tab : new java.util.ArrayList<>(tabs)) tab.disconnect();
    }

    @Override public void onDestroy() {
        disconnectAll();
        super.onDestroy();
    }

    private synchronized boolean remember(SharedPreferences pins, String endpoint, String key) {
        String pinned = pins.getString(endpoint, null);
        return pinned == null ? pins.edit().putString(endpoint, key).commit() : pinned.equals(key);
    }

    final class Tab {
        final String id = java.util.UUID.randomUUID().toString();
        private final ExecutorService writer = Executors.newSingleThreadExecutor();
        private final ArrayDeque<byte[]> history = new ArrayDeque<>();
        private int size;
        private volatile Connection current;
        private volatile CompletableFuture<Boolean> decision;
        String address, pending, verifying, status;
        boolean ready;

        RemoteFiles files() throws Exception {
            Connection c = current;
            if (c == null || !ready) throw new IOException("Connect to a host first");
            return c.files();
        }
        byte[] snapshot() {
            byte[] bytes = new byte[size];
            int offset = 0;
            for (byte[] chunk : history) {
                System.arraycopy(chunk, 0, bytes, offset, chunk.length);
                offset += chunk.length;
            }
            return bytes;
        }
        void changed() { if (listener != null && (selected == this || selected == null)) listener.changed(); }

        void start(Connection.Login login, Connection.Login jump, String encrypted, boolean usedSavedPassword) {
            address = login.account();
            String account = address;
            SharedPreferences hosts = getSharedPreferences("accounts", MODE_PRIVATE);
            SharedPreferences settings = getSharedPreferences("settings", MODE_PRIVATE);
            String original = hosts.getString(account, null);
            String via = jump == null ? null : jump.account();
            String originalJump = via == null ? null : hosts.getString(via, null);
            Connection c = new Connection();
            current = c;
            status = "Connecting";
            changed();
            new Thread(() -> {
                // Bound pending UI work even if a command streams data continuously.
                Semaphore slots = new Semaphore(32);
                String result = "Session ended";
                try {
                    c.run(login, jump, new Connection.Events() {
                        public void verify(String endpoint, String key) throws IOException {
                            SharedPreferences pins = getSharedPreferences("pins", MODE_PRIVATE);
                            String old = pins.getString(endpoint, null);
                            if (old != null) {
                                if (!old.equals(key)) {
                                    main.post(() -> finish(c, "Host key changed. Login blocked. Verify the new key with your administrator."));
                                    throw new IOException();
                                }
                                return;
                            }
                            CompletableFuture<Boolean> answer = new CompletableFuture<>();
                            decision = answer;
                            main.post(() -> {
                                if (current != c) { answer.complete(false); return; }
                                verifying = endpoint;
                                pending = key;
                                status = "Verify fingerprint";
                                if (selected == null || selected == Tab.this) select(Tab.this);
                            });
                            try {
                                if (!answer.get(90, TimeUnit.SECONDS) || current != c ||
                                    !remember(pins, endpoint, key)) throw new IOException();
                            } catch (InterruptedException | ExecutionException | TimeoutException e) {
                                throw new IOException(e);
                            }
                        }
                        public void ready() {
                            main.post(() -> {
                                if (current != c) return;
                                ready = true;
                                status = "Connected";
                                if (encrypted != null && c.passwordAttempted() && original != null && original.equals(hosts.getString(account, null))) {
                                    try {
                                        org.json.JSONObject updated = new org.json.JSONObject(original).put("secret", encrypted);
                                        hosts.edit().putString(account, updated.toString()).apply();
                                        settings.edit().remove("paused:" + account).apply();
                                        status = "Connected · Password saved";
                                    } catch (org.json.JSONException e) { status = "Connected · Could not save password"; }
                                }
                                changed();
                            });
                        }
                        public void output(byte[] bytes) {
                            slots.acquireUninterruptibly();
                            main.post(() -> {
                                slots.release();
                                if (current != c) return;
                                history.add(bytes);
                                size += bytes.length;
                                while (size > 128 * 1024) size -= history.remove().length;
                                if (listener != null && selected == Tab.this) listener.data(bytes);
                            });
                        }
                    });
                } catch (Exception | LinkageError e) {
                    if (c.gatewayRejected()) {
                        main.post(() -> {
                            if (current == c && originalJump != null && originalJump.equals(hosts.getString(via, null)))
                                settings.edit().putBoolean("paused:" + via, true).apply();
                        });
                        result = "Jump host password rejected. Autofill paused. Update the password for " + via + ".";
                    } else if (usedSavedPassword && c.authenticationFailed(e)) {
                        main.post(() -> {
                            if (current == c && original != null && original.equals(hosts.getString(account, null)))
                                settings.edit().putBoolean("paused:" + account, true).apply();
                        });
                        result = "Password rejected. Autofill paused. Reconnect to update the password.";
                    } else result = "Connection failed · " + e.getMessage();
                }
                String end = result;
                main.post(() -> finish(c, end));
            }, "ssh-reader").start();
        }

        void approve() {
            if (pending != null) { pending = null; status = "Connecting"; changed(); decision.complete(true); }
        }
        void send(byte[] bytes) {
            Connection c = current;
            if (c != null && ready) writer.execute(() -> {
                try { c.send(bytes); }
                catch (IOException e) { main.post(() -> finish(c, "Write failed")); }
            });
        }
        void resize(int cols, int rows) {
            Connection c = current;
            if (c != null) writer.execute(() -> c.resize(cols, rows));
        }
        void disconnect() { if (current != null) finish(current, "Disconnected"); }
        private void finish(Connection c, String message) {
            if (current != c) return;
            current = null;
            ready = false;
            pending = null;
            if (decision != null) decision.complete(false);
            decision = null;
            new Thread(c::close).start();
            history.clear();
            size = 0;
            status = message;
            writer.shutdownNow();
            tabs.remove(this);
            updateNotification();
            if (selected == this) {
                ShellService.this.status = address + " · " + message;
                select(null);
            } else if (selected == null && listener != null) listener.changed();
        }
    }
}
