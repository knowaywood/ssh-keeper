package io.sshkeeper.mobile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class TestShell {
    public static void main(String[] args) throws Exception {
        for (String user : new String[]{"gateway", "alice", "bob", "wrong", "guest", "reject"}) {
            Connection connection = new Connection();
            StringBuilder reply = new StringBuilder();
            boolean[] verified = {false};
            try {
                boolean routed = user.equals("gateway");
                Connection.Login jump = routed ? new Connection.Login("127.0.0.1", Integer.parseInt(args[0]),
                    "gateway", 30, 3, "bad".getBytes(StandardCharsets.UTF_8), null) : null;
                connection.run(new Connection.Login("127.0.0.1", Integer.parseInt(args[0]), user, 30, 3,
                    (user.equals("wrong") ? "bad" : "test-" + user).getBytes(StandardCharsets.UTF_8), null), jump, new Connection.Events() {
                        public void verify(String endpoint, String key, String record) throws IOException {
                            if (!key.equals(args[1])) throw new AssertionError(key);
                            verified[0] = true;
                            if (user.equals("reject")) throw new IOException();
                        }
                        public void ready() {
                            if (connection.passwordAttempted() == user.equals("guest")) throw new AssertionError(user);
                            try { connection.send("hello\r".getBytes(StandardCharsets.UTF_8)); }
                            catch (IOException e) { throw new AssertionError(e); }
                        }
                        public void output(byte[] bytes) { reply.append(new String(bytes, StandardCharsets.UTF_8)); }
                    });
                if (!reply.toString().equals(user + ":hello\r")) throw new AssertionError(reply);
            } catch (com.jcraft.jsch.JSchException e) {
                if (user.equals("gateway")) {
                    if (!verified[0] || !connection.gatewayRejected() || connection.authenticationFailed(e)) throw e;
                    continue;
                }
                if (connection.gatewayRejected()) throw e;
                if (!verified[0] || !(user.equals("reject") || user.equals("wrong"))
                    || user.equals("wrong") != connection.authenticationFailed(e)) throw e;
            }
        }
    }
}
