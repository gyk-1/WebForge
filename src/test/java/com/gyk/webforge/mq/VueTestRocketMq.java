package com.gyk.webforge.mq;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** A test-owned Apache distribution. Only child Process handles created here may be stopped. */
final class VueTestRocketMq implements AutoCloseable {
    private final Path home;
    private final Path work;
    private final int namesrvPort;
    private final int brokerPort;
    private final int haPort;
    private Process namesrv;
    private Process broker;

    VueTestRocketMq(Path home, Path work) throws IOException {
        this.home = home.toRealPath();
        this.work = Files.createDirectories(work);
        if (!Files.isRegularFile(this.home.resolve("lib/rocketmq-broker-5.3.3.jar"))) {
            throw new IOException("Expected an extracted Apache RocketMQ 5.3.3 distribution in " + home);
        }
        // Reserve every listener together. BrokerStartup rewrites haListenPort=0 to brokerPort+1.
        int[] ports = availablePorts();
        namesrvPort = ports[0];
        brokerPort = ports[1];
        haPort = ports[2];
        var nsConfig = new Properties();
        nsConfig.setProperty("bindAddress", "127.0.0.1");
        nsConfig.setProperty("listenPort", Integer.toString(namesrvPort));
        writeConfig("namesrv", nsConfig);
        var config = new Properties();
        try (Reader template = Files.newBufferedReader(Path.of("docker/rocketmq/broker.conf"))) {
            config.load(template);
        }
        config.setProperty("bindAddress", "127.0.0.1");
        config.setProperty("listenPort", Integer.toString(brokerPort));
        config.setProperty("haListenPort", Integer.toString(haPort));
        config.setProperty("namesrvAddr", address());
        config.setProperty("storePathRootDir", work.resolve("store").toString());
        config.setProperty("storePathCommitLog", work.resolve("store/commitlog").toString());
        writeConfig("broker", config);
    }

    private static int[] availablePorts() throws IOException {
        java.net.BindException lastCollision = null;
        for (int attempt = 0; attempt < 32; attempt++) {
            try (var primary = reserve(0)) {
                int vipPort = primary.getLocalPort() - 2;
                if (vipPort < 1) continue;
                try (var vip = reserve(vipPort); var ha = reserve(0); var ns = reserve(0)) {
                    return new int[] { ns.getLocalPort(), primary.getLocalPort(), ha.getLocalPort() };
                }
            } catch (java.net.BindException occupied) {
                lastCollision = occupied;
            }
        }
        throw new IOException("Could not reserve isolated Broker/VIP ports", lastCollision);
    }
    private static ServerSocket reserve(int port) throws IOException {
        return new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
    }

    String address() { return "127.0.0.1:" + namesrvPort; }

    private void writeConfig(String name, Properties config) throws IOException {
        try (Writer writer = Files.newBufferedWriter(work.resolve(name + ".properties"))) {
            config.store(writer, null);
        }
    }

    void start(String suffix) throws Exception {
        namesrv = launch("namesrv", "org.apache.rocketmq.namesrv.NamesrvStartup", "-c", "namesrv.properties");
        awaitPort(namesrv, namesrvPort, "namesrv");
        startBroker();
        for (String prefix : List.of("VueItGeneration_", "VueItBuild_")) {
            String topic = prefix + suffix;
            String logName = "admin-" + prefix;
            var admin = launch(logName, "org.apache.rocketmq.tools.command.MQAdminStartup", "updateTopic",
                    "-n", address(), "-b", "127.0.0.1:" + brokerPort, "-t", topic, "-r", "1", "-w", "1");
            try {
                if (!admin.waitFor(30, TimeUnit.SECONDS) || admin.exitValue() != 0
                        || !Files.readString(work.resolve(logName + ".log"), java.nio.charset.StandardCharsets.ISO_8859_1)
                        .contains("create topic to 127.0.0.1:" + brokerPort + " success")) {
                    throw failure(logName);
                }
            } finally {
                stop(admin);
            }
        }
    }

    void startBroker() throws Exception {
        if (broker != null && broker.isAlive()) throw new IllegalStateException("Test broker already running");
        broker = launch("broker", "org.apache.rocketmq.broker.BrokerStartup", "-c", "broker.properties");
        awaitPort(broker, brokerPort, "broker");
    }

    void stopBroker() throws InterruptedException { stop(broker); }

    private Process launch(String name, String main, String... arguments) throws IOException {
        var args = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xms96m", "-Xmx384m", "-XX:ActiveProcessorCount=4", "-XX:MaxDirectMemorySize=256m",
                "--add-opens=java.base/java.nio=ALL-UNNAMED", "--add-opens=java.base/sun.nio.ch=ALL-UNNAMED",
                "--add-opens=java.base/jdk.internal.ref=ALL-UNNAMED", "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "-Djava.net.preferIPv4Stack=true", "-Duser.home=" + work, "-Drocketmq.home.dir=" + home,
                "-Djava.security.manager", "-Djava.security.policy==" +
                        Path.of("verification/vue-task/rocketmq-loopback.policy").toAbsolutePath().toUri(),
                "-cp", home.resolve("lib") + java.io.File.separator + "*", main));
        args.addAll(List.of(arguments));
        var builder = new ProcessBuilder(args).directory(work.toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(work.resolve(name + ".log").toFile()));
        builder.environment().put("ROCKETMQ_HOME", home.toString());
        builder.environment().put("NAMESRV_ADDR", address());
        return builder.start();
    }

    private void awaitPort(Process process, int port, String name) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while (process.isAlive() && System.nanoTime() < deadline) {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", port), 200);
                return;
            } catch (IOException unavailable) {
                Thread.sleep(100);
            }
        }
        throw failure(name);
    }

    private IOException failure(String name) throws IOException {
        var path = work.resolve(name + ".log");
        var output = new String(Files.readAllBytes(path), java.nio.charset.StandardCharsets.UTF_8);
        return new IOException(name + " failed to become ready: " + output.substring(Math.max(0, output.length() - 5000)));
    }

    private static void stop(Process child) throws InterruptedException {
        if (child == null || !child.isAlive()) return;
        child.destroyForcibly();
        if (!child.waitFor(15, TimeUnit.SECONDS)) throw new IllegalStateException("Test child failed to exit");
    }

    @Override public void close() throws InterruptedException {
        try { stopBroker(); } finally { stop(namesrv); }
    }
}
