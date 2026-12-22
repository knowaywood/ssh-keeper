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
    private final ExecutorService writer = Executors.newSingleThreadExecutor();
    private final ArrayDeque<byte[]> history = new ArrayDeque<>();
    private int size;
    private Listener listener;
    private volatile Connection current;
    private volatile CompletableFuture<Boolean> decision;
    String address, pending, status;
    boolean ready;

    @Override public IBinder onBind(Intent intent) { return new Local(); }
    boolean active() { return current != null; }
    void attach(Listener ui) { listener = ui; }
    private void changed() { if (listener != null) listener.changed(); }
    void replay() { for (byte[] chunk : history) listener.data(chunk); }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && "disconnect".equals(intent.getAction())) disconnect();
        if (!active()) stopSelf();
        return START_NOT_STICKY;
    }

    void connect(String host, int port, String user, byte[] password, int interval) {
        if (active()) throw new IllegalStateException("请先断开当前会话");
        address = user + "@" + host + ":" + port;
        String endpoint = host.toLowerCase(java.util.Locale.ROOT) + ":" + port;
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel("ssh", "SSH 会话", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, ShellService.class)
            .setAction("disconnect"), PendingIntent.FLAG_IMMUTABLE);
        startForegroundService(new Intent(this, ShellService.class));
        startForeground(1, new Notification.Builder(this, "ssh").setSmallIcon(R.drawable.icon)
            .setContentTitle("SSH Keeper").setContentText("SSH 会话运行中，点按返回")
            .setContentIntent(open).setOngoing(true).addAction(0, "断开", stop).build());
        Connection c = new Connection();
        current = c;
        status = "正在连接";
        changed();
        new Thread(() -> {
            // Bound pending UI work even if a command streams data continuously.
            Semaphore slots = new Semaphore(32);
            String result = "会话已结束";
            try {
                c.run(host, port, user, password, interval, new Connection.Events() {
                    public void verify(String key) throws IOException {
                        SharedPreferences pins = getSharedPreferences("pins", MODE_PRIVATE);
                        String old = pins.getString(endpoint, null);
                        if (old != null) {
                            if (!old.equals(key)) {
                                main.post(() -> finish(c, "主机密钥已变更，已阻止登录。请联系服务器管理员核实。"));
                                throw new IOException();
                            }
                            return;
                        }
                        CompletableFuture<Boolean> answer = new CompletableFuture<>();
                        decision = answer;
                        main.post(() -> {
                            if (current != c) { answer.complete(false); return; }
                            pending = key;
                            changed();
                        });
                        try {
                            if (!answer.get(90, TimeUnit.SECONDS) || current != c ||
                                !pins.edit().putString(endpoint, key).commit()) throw new IOException();
                        } catch (InterruptedException | ExecutionException | TimeoutException e) {
                            throw new IOException(e);
                        }
                    }
                    public void ready() {
                        main.post(() -> {
                            if (current == c) { ready = true; status = "已连接"; changed(); }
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
                            if (listener != null) listener.data(bytes);
                        });
                    }
                });
            } catch (Exception | LinkageError e) {
                result = "连接失败 · " + e.getMessage();
            }
            String end = result;
            main.post(() -> finish(c, end));
        }, "ssh-reader").start();
    }

    void approve() {
        if (pending != null) { pending = null; decision.complete(true); }
    }
    void send(byte[] bytes) {
        Connection c = current;
        if (c != null && ready) writer.execute(() -> {
            try { c.send(bytes); }
            catch (IOException e) { main.post(() -> finish(c, "写入失败")); }
        });
    }
    void resize(int cols, int rows) {
        Connection c = current;
        if (c != null) writer.execute(() -> c.resize(cols, rows));
    }
    void disconnect() { if (active()) finish(current, "已断开"); }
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
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        changed();
    }
    @Override public void onDestroy() {
        disconnect();
        writer.shutdownNow();
        super.onDestroy();
    }
}
