package io.sshkeeper.mobile;

import com.jcraft.jsch.*;
import com.jcraft.jsch.Logger;
import java.io.*;
import java.util.Arrays;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

final class Connection {
    interface Events {
        void verify(String endpoint, String fingerprint, String record) throws IOException;
        default String[] prompt(String account, String instruction, String[] fields, boolean[] echo) { return null; }
        default void gatewayPassword(String account, boolean accepted) {}
        void ready();
        void output(byte[] bytes);
    }

    static final class Login {
        final String host, user;
        String terminalType = "xterm-256color";
        String hostAlgorithms;
        boolean tcp = true;
        boolean savedGatewayPassword, forwardAgent, interactiveOnly;
        String profile, route;
        Login upstream;
        final int port, interval, misses;
        final byte[] password, key;
        byte[] certificate;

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
        String account() { return profile == null ? user + "@" + endpoint() : profile; }
        void clear() {
            Arrays.fill(password, (byte) 0);
            if (key != null) Arrays.fill(key, (byte) 0);
            if (certificate != null) Arrays.fill(certificate, (byte) 0);
            if (upstream != null) upstream.clear();
        }
    }

    private volatile Connection gateway;
    private volatile Session session;
    private volatile ChannelShell shell;
    private volatile OutputStream input;
    private volatile boolean cancelled;
    private volatile int cols = 80, rows = 24;

    private final Object heartbeatLock = new Object();
    private ScheduledThreadPoolExecutor timer;
    private ScheduledFuture<?> heartbeat;
    private boolean forwarded;

    void background(boolean hidden) {
        Connection via = gateway;
        if (via != null) via.background(hidden);
        scheduleHeartbeat(hidden);
    }

    // JSch drives its own heartbeat from socket read timeouts. Forwarded sessions
    // have no socket, so each inner transport needs an independent timer.
    private void scheduleHeartbeat(boolean hidden) {
        synchronized (heartbeatLock) {
            if (heartbeat != null) {
                heartbeat.cancel(false);
                heartbeat = null;
            }
            Session s = session;
            if (cancelled || s == null || !s.isConnected() || (!hidden && !forwarded)) return;
            int interval = s.getServerAliveInterval();
            if (interval <= 0) return;
            if (timer == null) {
                timer = new ScheduledThreadPoolExecutor(1, task -> {
                    Thread thread = new Thread(task, "ssh-heartbeat");
                    thread.setDaemon(true);
                    return thread;
                });
                timer.setRemoveOnCancelPolicy(true);
            }
            // Send once on leaving the app, then cap the interval on idle mobile links.
            int delay = hidden ? Math.min(interval, 15_000) : interval;
            heartbeat = timer.scheduleWithFixedDelay(() -> {
                if (cancelled || !s.isConnected()) return;
                try { s.sendKeepAliveMsg(); }
                catch (Exception ignored) { /* The SSH reader owns disconnect handling. */ }
            }, hidden ? 0 : delay, delay, TimeUnit.MILLISECONDS);
        }
    }

    private volatile boolean rejected;
    private volatile String transportLoss;

    String endReason() {
        for (Connection via = gateway; via != null; via = via.gateway) {
            if (via.transportLoss != null) return "Jump host " + via.transportLoss;
        }
        if (transportLoss != null) return "SSH " + transportLoss;
        int status = shell == null ? -1 : shell.getExitStatus();
        return status >= 0 ? "Shell exited (" + status + ")" : "Shell channel closed";
    }

    boolean gatewayRejected() { return gateway != null && (gateway.rejected || gateway.gatewayRejected()); }
    private volatile JSch agent;
    private volatile boolean challenged;
    private final class Prompts implements UserInfo, UIKeyboardInteractive {
        private final Events events;
        private final String account;
        private String response;
        Prompts(Events events, String account) { this.events = events; this.account = account; }
        public String[] promptKeyboardInteractive(String destination, String name, String instructions,
                                                   String[] prompts, boolean[] echo) {
            if (cancelled || prompts.length > 12 || prompts.length != echo.length) return null;
            if (prompts.length == 0) return new String[0];
            challenged = true;
            String[] answers = events.prompt(account, name + "\n" + instructions, prompts, echo);
            if (answers == null) cancelled = true;
            return answers;
        }
        public boolean promptPassword(String message) {
            String[] answers = promptKeyboardInteractive("", "", "", new String[]{"SSH password"}, new boolean[]{false});
            if (answers == null) return false;
            response = answers[0];
            return true;
        }
        public String getPassword() { String value = response; response = null; return value; }
        public String getPassphrase() { return null; }
        public boolean promptPassphrase(String message) { return false; }
        public boolean promptYesNo(String message) { return false; }
        public void showMessage(String message) {}
    }

    // Agent operations are limited to the identity unlocked for this session.
    private static final class ReadOnlyAgent implements IdentityRepository {
        private final IdentityRepository identities;
        ReadOnlyAgent(IdentityRepository identities) { this.identities = identities; }
        public String getName() { return "SSH Keeper session"; }
        public int getStatus() { return RUNNING; }
        public java.util.Vector<Identity> getIdentities() { return identities.getIdentities(); }
        public boolean add(byte[] data) { return false; }
        public boolean remove(byte[] key) { return false; }
        public void removeAll() {}
    }

    private volatile boolean passwordAttempted;
    boolean passwordAttempted() { return passwordAttempted; }

    boolean authenticationFailed(Throwable error) {
        return passwordAttempted && !challenged && error instanceof JSchException && error.getMessage() != null
            && error.getMessage().startsWith("Auth fail");
    }

    private Session open(Login login, Proxy proxy, Events events) throws Exception {
        JSch client = new JSch();
        try {
            if (login.key != null) {
                client.addIdentity("selected-key", login.key, login.certificate,
                    login.password.length == 0 ? null : login.password);
                Identity identity = client.getIdentityRepository().getIdentities().firstElement();
                if (identity.isEncrypted())
                    throw new JSchException("Enter the correct private key passphrase");
                if (login.certificate != null && !identity.getAlgName().endsWith("-cert-v01@openssh.com"))
                    throw new JSchException("Unsupported SSH user certificate");
            }
            Session s = client.getSession(login.user, login.host, login.port);
            if (proxy != null) s.setProxy(proxy);
            else s.setSocketFactory(new SocketFactory() {
                public java.net.Socket createSocket(String host, int port) throws IOException {
                    java.net.Socket socket = new java.net.Socket();
                    try {
                        socket.setKeepAlive(login.tcp);
                        socket.connect(new java.net.InetSocketAddress(host, port), 20000);
                        return socket;
                    } catch (IOException e) { socket.close(); throw e; }
                }
                public InputStream getInputStream(java.net.Socket socket) throws IOException { return socket.getInputStream(); }
                public OutputStream getOutputStream(java.net.Socket socket) throws IOException { return socket.getOutputStream(); }
            });
            session = s;
            if (cancelled) throw new IOException("Session canceled");
            s.setUserInfo(new Prompts(events, login.account()));
            s.setConfig("PreferredAuthentications", login.interactiveOnly ? "keyboard-interactive"
                : login.key == null ? "password,keyboard-interactive" : "publickey,keyboard-interactive,password");
            if (login.forwardAgent && login.key != null) s.setIdentityRepository(new ReadOnlyAgent(client.getIdentityRepository()));
            s.setConfig("MaxAuthTries", "1");
            s.setConfig("StrictHostKeyChecking", "yes");
            s.setConfig("HashKnownHosts", "no");
            // Keep previous algorithms first to preserve pins on multi-key hosts.
            s.setConfig("server_host_key", login.hostAlgorithms != null ? login.hostAlgorithms : "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256,ssh-ed25519");
            s.setConfig("kex", "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group14-sha256");
            s.setConfig("cipher.c2s", "aes128-ctr,aes256-ctr");
            s.setConfig("cipher.s2c", "aes128-ctr,aes256-ctr");
            s.setHostKeyRepository(new HostKeyRepository() {
                public int check(String ignored, byte[] key) {
                    try {
                        events.verify(login.endpoint(), HostTrust.fingerprint(key), HostTrust.record(login.endpoint(), key));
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
            // the password was used. Never expose raw transport diagnostics.
            s.setLogger(new Logger() {
                public boolean isEnabled(int level) { return level == Logger.INFO; }
                public void log(int level, String line) {
                    if ("Next authentication method: password".equals(line)) passwordAttempted = true;
                }
                public void log(int level, String line, Throwable cause) {
                    if (!cancelled && line.startsWith("Caught an exception, leaving main loop"))
                        transportLoss = cause instanceof java.net.SocketTimeoutException
                            ? "connection timed out" : "connection lost";
                }
            });
            if (login.key == null && !login.interactiveOnly) s.setPassword(login.password);
            s.setServerAliveCountMax(login.misses);
            s.setServerAliveInterval(login.interval * 1000);
            s.connect(20000);
            forwarded = proxy != null;
            if (forwarded) scheduleHeartbeat(false);
            if (login.forwardAgent && login.key != null) agent = client;

            if (cancelled) throw new IOException("Session canceled");
            return s;
        } finally {
            login.clear();
            if (agent != client) client.removeAllIdentity();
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

    private Session openRoute(Login login, Login jump, Events events) throws Exception {
        Proxy proxy = null;
        if (jump != null) {
            gateway = new Connection();
            if (cancelled) throw new IOException("Session canceled");
            proxy = new Forward(gateway.openRoute(jump, jump.upstream, events));
        }
        try {
            Session connected = open(login, proxy, events);
            if (login.savedGatewayPassword && passwordAttempted) events.gatewayPassword(login.account(), true);
            return connected;
        } catch (JSchException e) {
            rejected = authenticationFailed(e);
            if (login.savedGatewayPassword && rejected) events.gatewayPassword(login.account(), false);
            throw e;
        }
    }

    void run(Login login, Login jump, Events events) throws Exception {
        try {
            Session s = openRoute(login, jump, events);
            ChannelShell ch = (ChannelShell) s.openChannel("shell");
            shell = ch;
            ch.setAgentForwarding(agent != null);
            ch.setPtyType(login.terminalType, cols, rows, 0, 0);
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

    private final java.util.Map<Integer, DynamicForward> dynamic = new java.util.HashMap<>();

    synchronized void dynamic(int port, boolean remove) throws IOException {
        if (remove) {
            DynamicForward forward = dynamic.remove(port);
            if (forward != null) forward.close();
        } else {
            if (port < 1 || port > 65535 || cancelled || session == null || !session.isConnected() || dynamic.containsKey(port))
                throw new IOException("Invalid port or closed session");
            dynamic.put(port, new DynamicForward(session, port));
        }
    }

    void forward(boolean remote, int port, String host, int destination, boolean remove) throws JSchException {
        Session s = session;
        if (cancelled || s == null || !s.isConnected()) throw new JSchException("Session ended");
        if (port < 1 || port > 65535 || destination < 1 || destination > 65535
                || !host.matches("[a-zA-Z0-9._:][a-zA-Z0-9._:-]*")) throw new JSchException("Invalid forward");
        String bind = "127.0.0.1";
        if (remote) {
            if (remove) s.delPortForwardingR(bind, port);
            else s.setPortForwardingR(bind, port, host, destination);
        } else {
            if (remove) s.delPortForwardingL(bind, port);
            else s.setPortForwardingL(bind, port, host, destination);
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
        synchronized (heartbeatLock) {
            if (timer != null) timer.shutdown();
        }
        synchronized (this) {
            dynamic.values().forEach(DynamicForward::close);
            dynamic.clear();
        }
        Session s = session;
        if (s != null) s.disconnect();
        JSch retained = agent;
        agent = null;
        if (retained != null) try { retained.removeAllIdentity(); } catch (JSchException ignored) {}
        if (gateway != null) gateway.close();
    }
}
