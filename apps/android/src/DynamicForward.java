package io.sshkeeper.mobile;

import com.jcraft.jsch.Channel;
import com.jcraft.jsch.Session;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.US_ASCII;

/** A loopback-only SOCKS5 CONNECT listener scoped to one authenticated session. */
final class DynamicForward implements Closeable {
    private final Session session;
    private final ServerSocket listener;
    private final Map<Socket, Channel> clients = new HashMap<>();
    private final ExecutorService workers = Executors.newCachedThreadPool();

    DynamicForward(Session session, int port) throws IOException {
        this.session = session;
        listener = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
        workers.execute(this::accept);
    }

    private void accept() {
        try {
            while (!listener.isClosed()) {
                Socket socket = listener.accept();
                synchronized (this) {
                    if (listener.isClosed() || clients.size() >= 16) { socket.close(); continue; }
                    clients.put(socket, null);
                    workers.execute(() -> connect(socket));
                }
            }
        } catch (IOException stopped) { close(); }
    }

    private static void reply(OutputStream out, int result) throws IOException {
        out.write(new byte[]{5, (byte) result, 0, 1, 0, 0, 0, 0, 0, 0});
    }

    private void connect(Socket socket) {
        Channel channel = null;
        try {
            socket.setSoTimeout(10000);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            if (in.readUnsignedByte() != 5) return;
            boolean supported = false;
            for (int n = in.readUnsignedByte(); n > 0; n--) supported |= in.readUnsignedByte() == 0;
            out.write(new byte[]{5, supported ? 0 : (byte) 255});
            if (!supported || in.readUnsignedByte() != 5) return;
            if (in.readUnsignedByte() != 1 || in.readUnsignedByte() != 0) { reply(out, 7); return; }
            int type = in.readUnsignedByte();
            if (type != 1 && type != 3 && type != 4) { reply(out, 8); return; }
            byte[] bytes = new byte[type == 3 ? in.readUnsignedByte() : type == 4 ? 16 : 4];
            in.readFully(bytes);
            String host = type == 3 ? new String(bytes, US_ASCII) : InetAddress.getByAddress(bytes).getHostAddress();
            int port = in.readUnsignedShort();
            if (port == 0 || !host.matches("[A-Za-z0-9._:-]+")) { reply(out, 4); return; }
            channel = session.getStreamForwarder(host, port);
            synchronized (this) {
                if (listener.isClosed()) return;
                clients.put(socket, channel);
            }
            InputStream fromServer = channel.getInputStream();
            OutputStream toServer = channel.getOutputStream();
            try { channel.connect(15000); }
            catch (Exception failed) { reply(out, 5); return; }
            socket.setSoTimeout(0);
            reply(out, 0);
            workers.execute(() -> {
                try (OutputStream output = toServer) { copy(in, output); }
                catch (IOException ignored) {}
            });
            copy(fromServer, out);
        } catch (Exception ignored) {
            // A failed request must not terminate the listener or other streams.
        } finally {
            if (channel != null) channel.disconnect();
            try { socket.close(); } catch (IOException ignored) {}
            synchronized (this) { clients.remove(socket); }
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[16384];
        int n;
        while ((n = in.read(buffer)) != -1) { out.write(buffer, 0, n); out.flush(); }
    }

    @Override public synchronized void close() {
        try { listener.close(); } catch (IOException ignored) {}
        clients.forEach((socket, channel) -> {
            try { socket.close(); } catch (IOException ignored) {}
            if (channel != null) channel.disconnect();
        });
        workers.shutdownNow();
    }
}
