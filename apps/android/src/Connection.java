package io.sshkeeper.mobile;

import com.jcraft.jsch.*;
import com.jcraft.jsch.Logger;
import java.io.*;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

final class Connection {
    interface Events {
        void verify(String endpoint, String fingerprint) throws IOException;
        void ready();
        void output(byte[] bytes);
    }

    static final class Login {
        final String host, user;
        final int port, interval, misses;
        final byte[] password, key;

        Login(String host, int port, String user, int interval, int misses, byte[] password, byte[] key) {
            this.host = host;
            this.port = port;
            this.user = user;
            this.interval = interval;
            this.misses = misses;
            this.password = password;
            this.key = key;
        }
        String endpoint() { return host.toLowerCase(java.util.Locale.ROOT) + ":" + port; }
        String account() { return user + "@" + endpoint(); }
        void clear() {
            Arrays.fill(password, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
        }
    }

    private volatile Connection gateway;
    private volatile Session session;
    private volatile ChannelShell shell;
    private volatile OutputStream input;
    private volatile boolean cancelled;
    private volatile int cols = 80, rows = 24;

    private volatile boolean gatewayRejected;
    boolean gatewayRejected() { return gatewayRejected; }
    private volatile boolean passwordAttempted;
    boolean passwordAttempted() { return passwordAttempted; }

    boolean authenticationFailed(Throwable error) {
        return passwordAttempted && error instanceof JSchException && error.getMessage() != null
            && error.getMessage().startsWith("Auth fail");
    }

    private Session open(Login login, Proxy proxy, Events events) throws Exception {
        JSch client = new JSch();
        try {
            if (login.key != null) {
                client.addIdentity("selected-key", login.key, null, login.password.length == 0 ? null : login.password);
                if (client.getIdentityRepository().getIdentities().firstElement().isEncrypted())
                    throw new JSchException("Enter the correct private key passphrase");
            }
            Session s = client.getSession(login.user, login.host, login.port);
            if (proxy != null) s.setProxy(proxy);
            session = s;
            if (cancelled) throw new IOException("Session canceled");
            s.setConfig("PreferredAuthentications", login.key == null ? "password" : "publickey");
            s.setConfig("MaxAuthTries", "1");
            s.setConfig("StrictHostKeyChecking", "yes");
            s.setConfig("HashKnownHosts", "no");
            // Keep previous algorithms first to preserve pins on multi-key hosts.
            s.setConfig("server_host_key", "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256,ssh-ed25519");
            s.setConfig("kex", "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group14-sha256");
            s.setConfig("cipher.c2s", "aes128-ctr,aes256-ctr");
            s.setConfig("cipher.s2c", "aes128-ctr,aes256-ctr");
            s.setHostKeyRepository(new HostKeyRepository() {
                public int check(String ignored, byte[] key) {
                    try {
                        String fingerprint = Base64.getEncoder().withoutPadding()
                            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key));
                        events.verify(login.endpoint(), "SHA256:" + fingerprint);
                        return cancelled ? NOT_INCLUDED : OK;
                    } catch (Exception e) {
                        return NOT_INCLUDED;
                    }
                }
                public void add(HostKey key, UserInfo info) {}
                public void remove(String host, String type) {}
                public void remove(String host, String type, byte[] key) {}
                public String getKnownHostsRepositoryID() { return "SSH Keeper"; }
                public HostKey[] getHostKey() { return new HostKey[0]; }
                public HostKey[] getHostKey(String host, String type) { return getHostKey(); }
            });
            // A server may allow "none". A shell alone is not evidence that
            // the password was used. Ignore all other diagnostics.
            s.setLogger(new Logger() {
                public boolean isEnabled(int level) { return level == Logger.INFO; }
                public void log(int level, String line) {
                    if ("Next authentication method: password".equals(line)) passwordAttempted = true;
                }
            });
            if (login.key == null) s.setPassword(login.password);
            s.setServerAliveCountMax(login.misses);
            s.setServerAliveInterval(login.interval * 1000);
            s.connect(20000);

            if (cancelled) throw new IOException("Session canceled");
            return s;
        } finally {
            login.clear();
            client.removeAllIdentity();
        }
    }

    // Forward the target SSH transport inside the verified gateway session.
    // There is no listening port and no fallback to a direct connection.
    private static final class Forward implements Proxy {
        private final Session gateway;
        private Channel channel;
        private InputStream in;
        private OutputStream out;
        Forward(Session gateway) { this.gateway = gateway; }
        public void connect(SocketFactory factory, String host, int port, int timeout) throws Exception {
            channel = gateway.getStreamForwarder(host, port);
            in = channel.getInputStream();
            out = channel.getOutputStream();
            channel.connect(timeout);
        }
        public InputStream getInputStream() { return in; }
        public OutputStream getOutputStream() { return out; }
        public java.net.Socket getSocket() { return null; }
        public void close() { if (channel != null) channel.disconnect(); }
    }

    void run(Login login, Login jump, Events events) throws Exception {
        try {
            Proxy proxy = null;
            if (jump != null) {
                gateway = new Connection();
                if (cancelled) return;
                try {
                    proxy = new Forward(gateway.open(jump, null, events));
                } catch (JSchException e) {
                    gatewayRejected = gateway.authenticationFailed(e);
                    throw e;
                }
            }
            if (cancelled) return;
            Session s = open(login, proxy, events);
            ChannelShell ch = (ChannelShell) s.openChannel("shell");
            shell = ch;
            ch.setPtyType("xterm-256color", cols, rows, 0, 0);
            InputStream stream = ch.getInputStream();
            input = ch.getOutputStream();
            ch.connect(15000);
            if (cancelled) return;
            events.ready();
            byte[] buf = new byte[8192];
            int n;
            while (!cancelled && (n = stream.read(buf)) != -1) {
                events.output(Arrays.copyOf(buf, n));
            }
        } finally {
            login.clear();
            if (jump != null) jump.clear();
            close();
        }
    }

    RemoteFiles files() throws JSchException {
        Session s = session;
        if (cancelled || s == null || !s.isConnected()) throw new JSchException("Session ended");
        return new RemoteFiles(s);
    }

    void resize(int width, int height) {
        cols = width;
        rows = height;
        ChannelShell ch = shell;
        if (ch != null && ch.isConnected()) ch.setPtySize(cols, rows, 0, 0);
    }

    void send(byte[] data) throws IOException {
        OutputStream out = input;
        if (out != null && !cancelled) {
            out.write(data);
            out.flush();
        }
    }

    void close() {
        cancelled = true;
        Session s = session;
        if (s != null) s.disconnect();
        if (gateway != null) gateway.close();
    }
}
