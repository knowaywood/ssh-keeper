package io.sshkeeper.mobile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class TestShell {
    public static void main(String[] args) throws Exception {
        for (String user : new String[]{"alice", "bob", "reject"}) {
            Connection connection = new Connection();
            StringBuilder reply = new StringBuilder();
            boolean[] verified = {false};
            try {
                connection.run("127.0.0.1", Integer.parseInt(args[0]), user,
                    ("test-" + user).getBytes(StandardCharsets.UTF_8), 30, new Connection.Events() {
                        public void verify(String key) throws IOException {
                            if (!key.equals(args[1])) throw new AssertionError(key);
                            verified[0] = true;
                            if (user.equals("reject")) throw new IOException();
                        }
                        public void ready() {
                            try { connection.send("hello\r".getBytes(StandardCharsets.UTF_8)); }
                            catch (IOException e) { throw new AssertionError(e); }
                        }
                        public void output(byte[] bytes) { reply.append(new String(bytes, StandardCharsets.UTF_8)); }
                    });
                if (!reply.toString().equals(user + ":hello\r")) throw new AssertionError(reply);
            } catch (com.jcraft.jsch.JSchException e) {
                if (!user.equals("reject") || !verified[0]) throw e;
            }
        }
    }
}
