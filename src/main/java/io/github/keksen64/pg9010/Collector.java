package io.github.keksen64.pg9010;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

final class Collector implements Runnable, AutoCloseable {
    private static final Logger LOG = Logger.getLogger(Collector.class.getName());
    private static final String ACTIVITY = "SELECT pid, backend_start, datname, usename, application_name,"
            + " host(client_addr) AS client, backend_type, state, query_id::text AS query_id,"
            + " left(query, ?) AS sql_text, (length(query) > ? OR octet_length(query) >= ?) AS truncated,"
            + " query_start, xact_start, wait_event_type, wait_event, leader_pid"
            + " FROM pg_catalog.pg_stat_activity WHERE pid <> pg_backend_pid()"
            + " AND (state IN ('active','fastpath function call','idle in transaction','idle in transaction (aborted)')"
            + " OR (state IS NULL AND backend_type NOT IN ('client backend','parallel worker')))";

    final Config.Target target;
    private final Store store;
    private final Thread thread;
    private final Map<String, Integer> dictionary = new HashMap<>();
    private volatile Connection postgres;
    volatile String version;
    volatile String status = "starting";
    volatile String error;
    private int serverTextBytes;
    private long reconnectAt;
    private String lastPgError;

    Collector(Config.Target target, Store store) {
        this.target = target;
        this.store = store;
        thread = new Thread(this, "collector-" + target.id);
    }

    void start() { thread.start(); }

    @Override public void run() {
        int interval = target.collector.sampleIntervalMs;
        try {
            long lastEnd = store.lastEnd(target.id);
            try (Connection local = store.connect()) {
                while (!Thread.currentThread().isInterrupted()) {
                    long now = System.currentTimeMillis();
                    long slot = Math.floorDiv(now, interval) * interval;
                    if (slot < lastEnd) {
                        Thread.sleep(Math.max(1, Math.min(interval, lastEnd - now)));
                        continue;
                    }
                    long started = System.nanoTime();
                    List<Store.Sample> rows = List.of();
                    String failure = null;
                    try {
                        if (postgres == null) {
                            if (now < reconnectAt) {
                                failure = lastPgError;
                            } else {
                                open();
                            }
                        }
                        if (failure == null) rows = read();
                    } catch (SQLException e) {
                        disconnect();
                        reconnectAt = System.currentTimeMillis() + 1000L * target.collector.reconnectIntervalSec;
                        failure = lastPgError = failure(e);
                    }
                    if (Thread.currentThread().isInterrupted()) break;
                    long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                    try {
                        store.save(local, dictionary, target.id, slot, now, interval, elapsed, rows, failure);
                        report(failure == null ? "online" : "retrying", failure);
                    } catch (SQLException e) {
                        report("storage error", "Snapshot could not be saved (" + state(e) + ")");
                    }
                    lastEnd = slot + interval;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (SQLException e) {
            report("storage error", "Collector storage unavailable (" + state(e) + ")");
        } finally {
            disconnect();
        }
    }

    private void open() throws SQLException {
        Properties props = new Properties();
        props.setProperty("user", target.username);
        if (target.secret != null) props.setProperty("password", target.secret);
        props.setProperty("sslmode", target.sslMode);
        props.setProperty("connectTimeout", target.collector.connectTimeoutSec.toString());
        props.setProperty("socketTimeout", Integer.toString(target.collector.queryTimeoutSec + 2));
        props.setProperty("cancelSignalTimeout", target.collector.connectTimeoutSec.toString());
        props.setProperty("ApplicationName", "PG 9010");
        String host = target.host.contains(":") && !target.host.startsWith("[") ? "[" + target.host + "]" : target.host;
        String database = URLEncoder.encode(target.database, StandardCharsets.UTF_8).replace("+", "%20");
        Connection connection = DriverManager.getConnection("jdbc:postgresql://" + host + ":" + target.port + "/" + database, props);
        postgres = connection;
        int major = connection.getMetaData().getDatabaseMajorVersion();
        if (major < 14 || major > 18) throw new SQLException("Unsupported PostgreSQL major version", "0A000");
        try (Statement s = connection.createStatement()) {
            s.setQueryTimeout(target.collector.queryTimeoutSec);
            try (ResultSet r = s.executeQuery("SELECT current_setting('server_version'), "
                    + "pg_size_bytes(current_setting('track_activity_query_size'))")) {
                r.next();
                version = r.getString(1);
                serverTextBytes = r.getInt(2) - 1;
            }
        }
    }

    private List<Store.Sample> read() throws SQLException {
        List<Store.Sample> result = new ArrayList<>();
        Connection connection = postgres;
        if (connection == null) throw new SQLException("Collector closed", "08003");
        try (PreparedStatement p = connection.prepareStatement(ACTIVITY)) {
            p.setQueryTimeout(target.collector.queryTimeoutSec);
            p.setInt(1, target.collector.maxQueryTextLength);
            p.setInt(2, target.collector.maxQueryTextLength);
            p.setInt(3, serverTextBytes);
            try (ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    Store.Sample a = new Store.Sample();
                    a.pid = r.getInt("pid");
                    a.leader = r.getInt("leader_pid");
                    a.backendStart = timestamp(r, "backend_start");
                    a.queryStart = timestamp(r, "query_start");
                    a.transactionStart = timestamp(r, "xact_start");
                    a.database = r.getString("datname");
                    a.username = r.getString("usename");
                    a.application = r.getString("application_name");
                    a.client = r.getString("client");
                    a.backendType = r.getString("backend_type");
                    a.state = r.getString("state");
                    a.queryId = r.getString("query_id");
                    a.sql = r.getString("sql_text");
                    if ("<insufficient privilege>".equals(a.sql) || "<command string not enabled>".equals(a.sql)) a.sql = null;
                    a.truncated = a.sql != null && r.getBoolean("truncated");
                    a.waitClass = r.getString("wait_event_type");
                    a.waitEvent = r.getString("wait_event");
                    if (a.state == null) {
                        a.activity = Store.BACKGROUND;
                        if (a.waitClass == null) a.waitClass = "Background / Unknown";
                    } else if (a.state.startsWith("idle in transaction")) {
                        a.activity = Store.IDLE_TRANSACTION;
                        if (a.waitClass == null) a.waitClass = "Idle in transaction";
                    } else {
                        a.activity = Store.ACTIVE;
                        if (a.waitClass == null) a.waitClass = "CPU / Runnable";
                    }
                    if (a.waitEvent == null) a.waitEvent = a.waitClass;
                    result.add(a);
                }
            }
        }
        return result;
    }

    private static long timestamp(ResultSet r, String name) throws SQLException {
        Timestamp time = r.getTimestamp(name);
        if (time == null) return 0;
        return time.toInstant().getEpochSecond() * 1_000_000L + time.getNanos() / 1000L;
    }

    private static String state(SQLException e) {
        String value = e.getSQLState();
        return value != null && value.matches("[A-Z0-9]{5}") ? value : "unknown";
    }

    private static String failure(SQLException e) {
        switch (state(e)) {
            case "28P01": case "28000": return "PostgreSQL authentication failed";
            case "3D000": return "PostgreSQL database does not exist";
            case "0A000": return "Unsupported PostgreSQL version (expected 14–18)";
            case "42501": return "Insufficient PostgreSQL privileges";
            case "57014": return "PostgreSQL sampling query timed out or was cancelled";
            default: return "PostgreSQL connection or sampling failed (" + state(e) + ")";
        }
    }

    private void report(String nextStatus, String failure) {
        if (!Objects.equals(error, failure)) {
            if (failure == null) LOG.info(target.id + ": sampling recovered");
            else LOG.warning(target.id + ": " + failure);
        }
        error = failure;
        status = nextStatus;
    }

    private void disconnect() {
        Connection connection = postgres;
        postgres = null;
        if (connection != null) {
            try { connection.close(); } catch (SQLException ignored) { }
        }
    }

    @Override public void close() {
        thread.interrupt();
        if (thread.isAlive()) disconnect();
    }

    void await() throws InterruptedException { thread.join(6000); }
}

