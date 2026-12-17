package io.github.keksen64.pg9010;

import com.google.gson.GsonBuilder;
import com.google.gson.Strictness;
import java.io.Reader;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Level;

final class Config {
    Server server = new Server();
    Security security = new Security();
    Storage storage = new Storage();
    Logging logging = new Logging();
    Options collector = new Options();
    List<Target> databases = List.of();

    static final class Server { String host = "127.0.0.1"; int port = 9010; }
    static final class Security { String mode = "local"; String proxyTokenEnv; }
    static final class Storage { String path = "./data"; int retentionDays = 14; }
    static final class Logging { String level = "INFO"; String path = "./logs"; }

    static final class Options {
        Integer sampleIntervalMs, connectTimeoutSec, queryTimeoutSec, reconnectIntervalSec, maxQueryTextLength;

        Options resolve(Options defaults) {
            Options result = new Options();
            result.sampleIntervalMs = option(sampleIntervalMs, defaults.sampleIntervalMs, 1000, 100, 60000, "sampleIntervalMs");
            result.connectTimeoutSec = option(connectTimeoutSec, defaults.connectTimeoutSec, 5, 1, 300, "connectTimeoutSec");
            result.queryTimeoutSec = option(queryTimeoutSec, defaults.queryTimeoutSec, 5, 1, 300, "queryTimeoutSec");
            result.reconnectIntervalSec = option(reconnectIntervalSec, defaults.reconnectIntervalSec, 10, 1, 3600, "reconnectIntervalSec");
            result.maxQueryTextLength = option(maxQueryTextLength, defaults.maxQueryTextLength, 8192, 32, 1048576, "maxQueryTextLength");
            return result;
        }

        private static int option(Integer override, Integer inherited, int fallback, int min, int max, String name) {
            return bounds(override == null ? (inherited == null ? fallback : inherited) : override, min, max, name);
        }
    }

    static final class Target {
        String id, name, host, database, username, password, passwordEnv;
        String type = "postgresql";
        String sslMode = "prefer";
        int port = 5432;
        boolean enabled = true;
        Options collector = new Options();
        transient String secret;
    }

    transient InetAddress address;
    transient String proxyToken;

    static Config load(Path file) throws Exception {
        Config config;
        try (Reader reader = Files.newBufferedReader(file)) {
            config = new GsonBuilder().setStrictness(Strictness.STRICT).create().fromJson(reader, Config.class);
        } catch (RuntimeException failure) {
            throw new IllegalArgumentException("config.json: malformed JSON or invalid field type");
        }
        require(config != null && config.server != null && config.security != null && config.storage != null
                && config.logging != null && config.collector != null && config.databases != null, "missing configuration section");
        config.validate();
        return config;
    }

    static Config demo() throws Exception {
        Config config = new Config();
        Target db = new Target();
        db.enabled = false;
        db.id = "demo";
        db.name = "Demo · Orders";
        db.host = "localhost";
        db.database = "orders";
        db.username = "demo";
        config.databases = List.of(db);
        config.validate();
        return config;
    }

    private void validate() throws Exception {
        require(nonblank(server.host), "server.host is required");
        address = InetAddress.getByName(server.host);
        bounds(server.port, 1, 65535, "server.port");
        require("local".equals(security.mode) || "network".equals(security.mode) || "proxy".equals(security.mode), "security.mode must be local, network or proxy");
        if ("local".equals(security.mode)) {
            require(address.isLoopbackAddress(), "local mode requires a loopback server.host");
        } else if ("proxy".equals(security.mode)) {
            proxyToken = environment(security.proxyTokenEnv, "security.proxyTokenEnv");
            require(proxyToken.matches("[A-Za-z0-9_-]{32,256}"), "proxy token must contain 32–256 URL-safe characters");
        }
        require(nonblank(storage.path) && !storage.path.contains(";"), "invalid storage.path");
        require(nonblank(logging.path), "logging.path is required");
        try { Level.parse(logging.level); } catch (RuntimeException e) { require(false, "invalid logging.level"); }
        bounds(storage.retentionDays, 1, 3650, "storage.retentionDays");
        collector = collector.resolve(new Options());
        Set<String> ids = new HashSet<>();
        for (Target db : databases) {
            require(db != null && db.id != null && db.id.matches("[A-Za-z0-9_.-]{1,64}"), "invalid database id");
            require(ids.add(db.id), db.id + ": duplicate database id");
            require("postgresql".equals(db.type), db.id + ": unsupported database type");
            require(nonblank(db.name) && nonblank(db.username), db.id + ": name and username are required");
            require(db.host != null && db.host.matches("[A-Za-z0-9_.:\\[\\]-]+"), db.id + ": invalid host");
            require(nonblank(db.database), db.id + ": database is required");
            bounds(db.port, 1, 65535, db.id + ".port");
            require(db.sslMode != null && Set.of("disable", "allow", "prefer", "require", "verify-ca", "verify-full")
                    .contains(db.sslMode), db.id + ": invalid sslMode");
            require(db.password == null || db.passwordEnv == null, db.id + ": use only one password source");
            db.secret = db.enabled && db.passwordEnv != null ? environment(db.passwordEnv, db.id + ".passwordEnv") : db.password;
            require(db.collector != null, db.id + ": collector cannot be null");
            db.collector = db.collector.resolve(collector);
        }
    }

    private static String environment(String name, String field) {
        require(name != null && name.matches("[A-Za-z_][A-Za-z0-9_]*"), field + ": invalid environment variable name");
        String value = System.getenv(name);
        require(nonblank(value), field + ": environment variable " + name + " is unset or empty");
        return value;
    }

    private static int bounds(int value, int min, int max, String name) {
        require(value >= min && value <= max, name + " must be between " + min + " and " + max);
        return value;
    }

    private static boolean nonblank(String value) { return value != null && !value.isBlank(); }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}

