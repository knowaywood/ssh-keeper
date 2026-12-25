package io.sshkeeper.mobile;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class TestAdvanced {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        Connection.Login first = new Connection.Login("127.0.0.1", port, "outer", 30, 3, "test-outer".getBytes(UTF_8), null);
        Connection.Login second = new Connection.Login("relay.test", 2222, "middle", 30, 3, "test-middle".getBytes(UTF_8), null);
        second.upstream = first;
        Connection.Login target = new Connection.Login("target.test", 2200, "inner", 30, 3,
            "test-pass".getBytes(UTF_8), Files.readAllBytes(Paths.get(args[1])));
        target.forwardAgent = true;
        List<String> pins = new ArrayList<>();
        List<String> questions = new ArrayList<>();
        Connection connection = new Connection();
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        connection.run(target, second, new Connection.Events() {
            public void verify(String endpoint, String key, String record) { pins.add(endpoint); }
            public String[] prompt(String account, String message, String[] fields, boolean[] echo) {
                assert account.equals("inner@target.test:2200");
                assert !echo[0];
                questions.add(fields[0]);
                return new String[]{"test-code"};
            }
            public void ready() {
                try (ServerSocket local = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
                    int listener;
                    try (ServerSocket reserve = new ServerSocket(0)) { listener = reserve.getLocalPort(); }
                    connection.forward(false, listener, "inside.test", 8080, false);
                    try (Socket client = new Socket("127.0.0.1", listener)) {
                        client.setSoTimeout(5000);
                        client.getOutputStream().write(9);
                        assert client.getInputStream().read() == 10;
                    }
                    connection.forward(false, listener, "inside.test", 8080, true);
                    local.setSoTimeout(5000);
                    connection.forward(true, 9234, "127.0.0.1", local.getLocalPort(), false);
                    connection.send(new byte[]{1});
                    try (Socket response = local.accept()) {
                        response.setSoTimeout(5000);
                        assert response.getInputStream().read() == 11;
                        response.getOutputStream().write(12);
                    }
                    connection.forward(true, 9234, "127.0.0.1", local.getLocalPort(), true);
                    connection.send(new byte[]{2});
                    connection.dynamic(listener, false);
                    try (Socket socks = new Socket(new Proxy(Proxy.Type.SOCKS, new InetSocketAddress("127.0.0.1", listener)))) {
                        socks.connect(InetSocketAddress.createUnresolved("inside.test", 8080), 5000);
                        socks.setSoTimeout(5000);
                        socks.getOutputStream().write(13);
                        assert socks.getInputStream().read() == 14;
                    }
                    connection.dynamic(listener, true);
                    connection.send(new byte[]{3});
                } catch (Exception e) { throw new AssertionError(e); }
            }
            public void output(byte[] bytes) { result.write(bytes, 0, bytes.length); }
        });
        assert pins.equals(Arrays.asList("127.0.0.1:" + port, "relay.test:2222", "target.test:2200"));
        assert questions.equals(Collections.singletonList("Verification code: "));
        assert result.toString("UTF-8").equals("complete");
        assert Arrays.equals(first.password, new byte[first.password.length]);
        assert Arrays.equals(second.password, new byte[second.password.length]);
        assert Arrays.equals(target.key, new byte[target.key.length]);
    }
}
