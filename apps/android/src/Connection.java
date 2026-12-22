package io.sshkeeper.mobile;

import com.jcraft.jsch.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;

final class Connection {
    interface Events {
        void verify(String fingerprint) throws IOException;
        void ready();
        void output(byte[] bytes);
    }

    private volatile Session session;
    private volatile ChannelShell shell;
    private volatile OutputStream input;
    private volatile boolean cancelled;
    private volatile int cols = 80, rows = 24;

    void run(String host, int port, String user, byte[] password, int interval, Events events)
            throws Exception {
        try {
            Session s = new JSch().getSession(user, host, port);
            session = s;
            if (cancelled) return;
            s.setConfig("PreferredAuthentications", "password");
            s.setConfig("MaxAuthTries", "1");
            s.setConfig("StrictHostKeyChecking", "yes");
            s.setConfig("HashKnownHosts", "no");
            // Only use algorithms provided by Android's built-in JCA providers.
            s.setConfig("server_host_key", "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521,rsa-sha2-512,rsa-sha2-256");
            s.setConfig("kex", "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521,diffie-hellman-group14-sha256");
            s.setConfig("cipher.c2s", "aes128-ctr,aes256-ctr");
            s.setConfig("cipher.s2c", "aes128-ctr,aes256-ctr");
            s.setHostKeyRepository(new HostKeyRepository() {
                public int check(String ignored, byte[] key) {
                    try {
                        String fingerprint = Base64.getEncoder().withoutPadding()
                            .encodeToString(MessageDigest.getInstance("SHA-256").digest(key));
                        events.verify("SHA256:" + fingerprint);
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
            s.setPassword(password);
            s.setServerAliveCountMax(3);
            s.setServerAliveInterval(interval * 1000);
            s.connect(20000);
            Arrays.fill(password, (byte) 0);
            if (cancelled) return;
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
            Arrays.fill(password, (byte) 0);
            close();
        }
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
    }
}
