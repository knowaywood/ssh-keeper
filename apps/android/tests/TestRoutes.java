package io.sshkeeper.mobile;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

public class TestRoutes {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        CyclicBarrier bothReady = new CyclicBarrier(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        List<Future<?>> runs = new ArrayList<>();
        for (String user : Arrays.asList("direct", "inside")) {
            runs.add(pool.submit(() -> {
                boolean routed = user.equals("inside");
                Connection.Login gateway = new Connection.Login("127.0.0.1", port, "gateway", 30, 3,
                    args.length == 5 ? "test-gateway".getBytes(UTF_8) : "test-pass".getBytes(UTF_8),
                    args.length == 5 ? null : Files.readAllBytes(Paths.get(args[5])));
                Connection.Login target = new Connection.Login(routed ? "internal.test" : "127.0.0.1",
                    routed ? 2222 : port, user, routed && args.length == 7 ? 1 : 30, 3, "test-pass".getBytes(UTF_8),
                    Files.readAllBytes(Paths.get(routed ? args[4] : args[1])));
                if (routed && args.length == 7) target.certificate = Files.readAllBytes(Paths.get(args[6]));
                Connection c = new Connection();
                List<String> checks = new ArrayList<>();
                ByteArrayOutputStream reply = new ByteArrayOutputStream();
                c.run(target, routed ? gateway : null, new Connection.Events() {
                    public void verify(String endpoint, String key, String record) {
                        checks.add(endpoint);
                        assert key.equals(endpoint.equals("internal.test:2222") ? args[3] : args[2]);
                    }
                    public void ready() {
                        try {
                            bothReady.await(10, TimeUnit.SECONDS);
                            if (routed && args.length == 6) {
                                c.background(true);
                                Thread.sleep(16_500);
                                c.background(false);
                            }
                            if (routed && args.length == 7) Thread.sleep(2200);
                            try (RemoteFiles files = c.files()) {
                                String home = files.home();
                                String path = RemoteFiles.child(home, "测试 " + user + ".txt");
                                long[] transferred = {0, 0};
                                files.upload(path, new ByteArrayInputStream(user.getBytes(UTF_8)), n -> transferred[0] = n);
                                assert transferred[0] == user.getBytes(UTF_8).length;
                                assert files.list(home).size() == 1;
                                try {
                                    files.upload(path, new ByteArrayInputStream(new byte[0]), n -> {});
                                    throw new AssertionError("overwrote existing file");
                                } catch (IOException expected) {}
                                ByteArrayOutputStream data = new ByteArrayOutputStream();
                                files.download(path, data, n -> transferred[1] = n);
                                assert transferred[1] == data.size();
                                assert data.toString("UTF-8").equals(user);
                            }
                            c.send(user.getBytes(UTF_8));
                        } catch (Exception e) { throw new AssertionError(e); }
                    }
                    public void output(byte[] bytes) { reply.write(bytes, 0, bytes.length); }
                });
                assert checks.equals(routed ? Arrays.asList(gateway.endpoint(), target.endpoint())
                    : Collections.singletonList(target.endpoint()));
                assert reply.toString("UTF-8").equals(user + ":" + user);
                assert !c.passwordAttempted();
                assert Arrays.equals(target.key, new byte[target.key.length]);
                if (target.certificate != null) assert Arrays.equals(target.certificate, new byte[target.certificate.length]);
                return null;
            }));
        }
        pool.shutdown();
        for (Future<?> run : runs) run.get(30, TimeUnit.SECONDS);
    }
}
