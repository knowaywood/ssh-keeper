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
    Retry retry;

    // Only routing information survives a lost connection. Login must acquire credentials again.
    static final class Retry {
        final String id, account, user, host, route;
        final int port;
        final boolean saved;
        Retry(String id, Connection.Login login, boolean saved) {
            this.id = id;
            this.saved = saved;
            account = login.account();
            user = login.user;
            host = login.host;
            port = login.port;
            route = login.route;
        }
    }

    @Override public IBinder onBind(Intent intent) { return new Local(); }
    boolean active() { return selected != null; }
    void attach(Listener ui) {
        if (listener == null) background(false);
        listener = ui;
    }
    void detach(Listener ui) {
        if (listener != ui) return;
        listener = null;
        background(true);
    }
    private void background(boolean hidden) {
        for (Tab tab : tabs) {
            Connection c = tab.current;
            if (tab.ready && c != null) c.background(hidden);
        }
    }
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
        for (Tab existing : tabs) {
            if (!login.account().equals(existing.address)) continue;
            if (existing.number == 0) existing.number = 1;
            tab.number = Math.max(tab.number, existing.number + 1);
        }
        tabs.add(tab);
        selected = tab;
        status = null;
        retry = null;
        updateNotification();
        tab.start(login, jump, encrypted, saved);
    }

    static org.json.JSONArray recent(Context context) {
        String saved = context.getSharedPreferences("connections", MODE_PRIVATE).getString("recent", "[]");
        try { return new org.json.JSONArray(saved); }
        catch (org.json.JSONException e) { return new org.json.JSONArray(); }
    }

    private void recordConnection(String account, boolean temporary) {
        org.json.JSONArray previous = recent(this), next = new org.json.JSONArray();
        try {
            next.put(new org.json.JSONObject().put("account", account).put("temporary", temporary));
            for (int i = 0; i < previous.length() && next.length() < 5; i++) {
                org.json.JSONObject item = previous.optJSONObject(i);
                if (item != null && !account.equals(item.optString("account"))) next.put(item);
            }
            getSharedPreferences("connections", MODE_PRIVATE).edit().putString("recent", next.toString()).apply();
        } catch (org.json.JSONException ignored) { /* History is optional. */ }
    }

    private void disconnectAll() {
        for (Tab tab : new java.util.ArrayList<>(tabs)) tab.disconnect();
    }

    @Override public void onDestroy() {
        disconnectAll();
        super.onDestroy();
    }

    private synchronized boolean remember(SharedPreferences pins, String endpoint, String key, String record) {
        String pinned = pins.getString(endpoint, null);
        if (pinned != null && !pinned.equals(key)) return false;
        return pins.edit().putString(endpoint, key).putString(HostTrust.RECORD + endpoint, record).commit();
    }

    static final class Challenge {
        final String account, instruction;
        final String[] fields;
        final boolean[] echo;
        final CompletableFuture<String[]> response = new CompletableFuture<>();
        Challenge(String account, String instruction, String[] fields, boolean[] echo) {
            this.account = account;
            this.instruction = instruction;
            this.fields = fields;
            this.echo = echo;
        }
    }

    final class Tab {
        final String id = java.util.UUID.randomUUID().toString();
        int number;
        private Retry destination;
        private final ExecutorService writer = Executors.newSingleThreadExecutor();
        private final ArrayDeque<byte[]> history = new ArrayDeque<>();
        private int size;
        long received;
        private volatile Connection current;
        private volatile CompletableFuture<Boolean> decision;
        String address, pending, verifying, status, preview;
        boolean ready;
        Challenge challenge;
        final java.util.Map<String, String> forwards = new java.util.LinkedHashMap<>();

        void forward(String mode, int port, String host, int destination, boolean remove,
                     java.util.function.Consumer<String> finished) {
            Connection c = current;
            if (!ready || c == null) { finished.accept("Session ended"); return; }
            String label = mode + " " + port;
            if (!remove && forwards.containsKey(label)) { finished.accept("Port already forwarded"); return; }
            writer.execute(() -> {
                try {
                    if (mode.equals("Dynamic")) c.dynamic(port, remove);
                    else c.forward(mode.equals("Remote"), port, host, destination, remove);
                    main.post(() -> {
                        if (current != c) return;
                        if (remove) forwards.remove(label);
                        else forwards.put(label, mode.equals("Dynamic") ? "SOCKS5" : host + ":" + destination);
                        finished.accept(null);
                    });
                } catch (Exception error) {
                    main.post(() -> { if (current == c) finished.accept("Could not change forwarding. Check port and server permissions."); });
                }
            });
        }

        RemoteFiles files() throws Exception {
            Connection c = current;
            if (c == null || !ready) throw new IOException("Connect to a host first");
            return c.files();
        }
        byte[] snapshot() { return since(received - size); }
        // null means the view fell behind the retained history and needs a fresh terminal.
        byte[] since(long position) {
            long missing = received - position;
            if (missing < 0 || missing > size) return null;
            byte[] bytes = new byte[(int) missing];
            int skip = size - bytes.length;
            int offset = 0;
            for (byte[] chunk : history) {
                if (skip >= chunk.length) { skip -= chunk.length; continue; }
                int length = chunk.length - skip;
                System.arraycopy(chunk, skip, bytes, offset, length);
                offset += length;
                skip = 0;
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
            destination = new Retry(id, login, original != null);
            java.util.Map<String, String> gateways = new java.util.HashMap<>();
            for (Connection.Login hop = jump; hop != null; hop = hop.upstream)
                if (hop.savedGatewayPassword) gateways.put(hop.account(), hosts.getString(hop.account(), null));
            Connection c = new Connection();
            current = c;
            status = "Connecting";
            changed();
            new Thread(() -> {
                // Bound pending UI work even if a command streams data continuously.
                Semaphore slots = new Semaphore(32);
                String result;
                try {
                    c.run(login, jump, new Connection.Events() {
                        public void verify(String endpoint, String key, String record) throws IOException {
                            SharedPreferences pins = getSharedPreferences("pins", MODE_PRIVATE);
                            String old = pins.getString(endpoint, null);
                            if (old != null) {
                                if (!old.equals(key)) {
                                    main.post(() -> finish(c, "Host key changed. Login blocked. Verify the new key with your administrator."));
                                    throw new IOException();
                                }
                                if (!pins.contains(HostTrust.RECORD + endpoint) && !remember(pins, endpoint, key, record))
                                    throw new IOException("Cannot save host key");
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
                                    !remember(pins, endpoint, key, record)) throw new IOException();
                            } catch (InterruptedException | ExecutionException | TimeoutException e) {
                                throw new IOException(e);
                            }
                        }
                        public void gatewayPassword(String via, boolean accepted) {
                            main.post(() -> {
                                String previous = gateways.get(via);
                                if (current != c || previous == null || !previous.equals(hosts.getString(via, null))) return;
                                if (!accepted) { settings.edit().putBoolean("paused:" + via, true).apply(); return; }
                                try {
                                    org.json.JSONObject updated = new org.json.JSONObject(previous).put("verified", true);
                                    hosts.edit().putString(via, updated.toString()).apply();
                                    settings.edit().remove("paused:" + via).apply();
                                } catch (org.json.JSONException ignored) {}
                            });
                        }
                        public String[] prompt(String account, String message, String[] fields, boolean[] echo) {
                            Challenge request = new Challenge(account, message, fields, echo);
                            main.post(() -> {
                                if (current != c) { request.response.complete(null); return; }
                                challenge = request;
                                status = "Authentication required";
                                if (selected == null || selected == Tab.this) select(Tab.this);
                            });
                            try { return request.response.get(120, TimeUnit.SECONDS); }
                            catch (Exception interrupted) { return null; }
                            finally { main.post(() -> { if (challenge == request) challenge = null; }); }
                        }
                        public void ready() {
                            main.post(() -> {
                                if (current != c) return;
                                ready = true;
                                if (listener == null) c.background(true);
                                recordConnection(account, original == null);
                                status = "Connected";
                                if ((usedSavedPassword || encrypted != null) && c.passwordAttempted() && original != null && original.equals(hosts.getString(account, null))) {
                                    try {
                                        org.json.JSONObject updated = new org.json.JSONObject(original).put("verified", true);
                                        if (encrypted != null) updated.put("secret", encrypted);
                                        hosts.edit().putString(account, updated.toString()).apply();
                                        settings.edit().remove("paused:" + account).apply();
                                        if (encrypted != null) status = "Connected · Password saved";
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
                                received += bytes.length;
                                size += bytes.length;
                                while (size > 128 * 1024) size -= history.remove().length;
                                if (listener != null && selected == Tab.this) listener.data(bytes);
                            });
                        }
                    });
                    result = c.endReason();
                } catch (Exception | LinkageError e) {
                    if (c.gatewayRejected()) {
                        result = "Jump host password rejected. Check the gateway credentials.";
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
        void disconnect() {
            destination = null;
            if (current != null) finish(current, "Disconnected");
        }
        private void finish(Connection c, String message) {
            if (current != c) return;
            boolean canRetry = ready && destination != null;
            current = null;
            ready = false;
            if (challenge != null) challenge.response.complete(null);
            challenge = null;
            forwards.clear();
            pending = null;
            if (decision != null) decision.complete(false);
            decision = null;
            new Thread(c::close).start();
            preview = null;
            history.clear();
            size = 0;
            status = message;
            writer.shutdownNow();
            tabs.remove(this);
            updateNotification();
            if (selected == this || canRetry) {
                ShellService.this.status = address + " · " + message;
                retry = canRetry ? destination : null;
            }
            if (selected == this) {
                select(null);
            } else if (listener != null) listener.changed();
        }
    }
}
