package br.dev.pedro.lab;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Two real application processes, no shared JVM state and no externally supplied destinations. */
final class LocalPair implements AutoCloseable {
    static final String USER = "payments_lab";
    private static final Pattern READY = Pattern.compile("Tomcat started on port (\\d+)");
    private static final Set<String> OS = Set.of("SYSTEMROOT", "WINDIR", "PATH", "TEMP", "TMP", "LANG", "HOME");
    private static final Path WORK = Path.of("target", "comparison").toAbsolutePath();
    private static final Path JAVA = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java");

    private final String password = setting("LAB_PASSWORD", "[a-fA-F0-9]{64}");
    private final String database = setting("LAB_DATABASE", "bench_[a-f0-9]{32}");
    private final int dbPort = Integer.parseInt(setting("LAB_DB_PORT", "[0-9]{4,5}"));
    private final Map<String, String> keys = Map.of("alpha", secret(), "beta", secret());
    private final Node[] nodes = new Node[2];

    private record Node(char version, Process process, int port) {}

    private static String setting(String name, String format) {
        String value = System.getenv(name);
        if (value == null || !value.matches(format)) throw new IllegalArgumentException("Expected local " + name);
        return value;
    }

    private static String secret() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    String url(String label) {
        if (dbPort < 1024 || dbPort > 65535) throw new IllegalArgumentException("Invalid port");
        return "jdbc:postgresql://127.0.0.1:" + dbPort + "/" + database +
                "?connectTimeout=5&socketTimeout=25&ApplicationName=" + label;
    }

    String password() { return password; }
    String key(String tenant) { return keys.get(tenant); }

    int port(int i) {
        if (!nodes[i].process().isAlive()) throw new IllegalStateException("Application exited");
        return nodes[i].port();
    }

    void switchTo(String versions) throws Exception {
        if (!versions.matches("[AB]{2}")) throw new IllegalArgumentException("Unknown build");
        for (int i = 0; i < nodes.length; i++) {
            char wanted = versions.charAt(i);
            if (nodes[i] != null && nodes[i].version() == wanted) continue;
            stop(i);
            nodes[i] = start(i, wanted);
        }
        if (port(0) == port(1)) throw new IllegalStateException("Expected separate processes");
    }

    private Node start(int slot, char version) throws Exception {
        Path log = Files.createTempFile(WORK, "node-" + slot + "-", ".log");
        var builder = new ProcessBuilder(JAVA.toString(), "-XX:ActiveProcessorCount=2", "-Xms128m", "-Xmx256m",
                "-jar", WORK.resolve(version + ".jar").toString(),
                "--spring.config.location=classpath:/application.properties",
                "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.hikari.maximum-pool-size=8",
                "--spring.datasource.hikari.minimum-idle=2",
                "--spring.datasource.hikari.connection-timeout=6000");
        var env = builder.environment();
        env.keySet().removeIf(k -> !OS.contains(k.toUpperCase(Locale.ROOT)));
        env.put("SPRING_DATASOURCE_URL", url("payments_node_" + slot));
        env.put("SPRING_DATASOURCE_USERNAME", USER);
        env.put("SPRING_DATASOURCE_PASSWORD", password);
        env.put("ALPHA_WEBHOOK_SECRET", keys.get("alpha"));
        env.put("BETA_WEBHOOK_SECRET", keys.get("beta"));
        Process child = builder.directory(WORK.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        long start = System.nanoTime();
        try {
            while (child.isAlive() && System.nanoTime() - start < Duration.ofSeconds(75).toNanos()) {
                var match = READY.matcher(Files.readString(log));
                if (match.find()) return new Node(version, child, Integer.parseInt(match.group(1)));
                Thread.sleep(100);
            }
            throw new IllegalStateException("Cannot start " + version + " in slot " + slot + ". See " + log.getFileName());
        } catch (Throwable failure) {
            child.destroyForcibly();
            throw failure;
        }
    }

    private void stop(int slot) {
        if (nodes[slot] == null) return;
        Process child = nodes[slot].process();
        try {
            child.destroy();
            if (!child.waitFor(10, TimeUnit.SECONDS)) child.destroyForcibly().onExit().join();
        } catch (InterruptedException interrupted) {
            child.destroyForcibly();
            Thread.currentThread().interrupt();
        } finally {
            nodes[slot] = null;
        }
    }

    @Override
    public void close() {
        try {
            stop(0);
        } finally {
            stop(1);
        }
    }
}
