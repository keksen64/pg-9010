import com.google.gson.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;
import java.nio.charset.StandardCharsets;

public final class PostgresTest {
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String TOKEN = UUID.randomUUID().toString();
    private static String root;

    public static void main(String[] args) throws Exception {
        String postgres = Objects.requireNonNull(System.getenv("PGAV_TEST_PG_ENDPOINT"), "PGAV_TEST_PG_ENDPOINT");
        Path temp = Files.createTempDirectory("pgav-integration-");
        int port;
        try (ServerSocket socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
        root = "http://127.0.0.1:" + port;
        try (Forwarder proxy = new Forwarder(postgres)) {
            String header = "{'server':{'port':" + port + "},'security':{'mode':'proxy','proxyTokenEnv':'PGAV_TEST_TOKEN'},"
                    + "'collector':{'sampleIntervalMs':1000,'connectTimeoutSec':2,'queryTimeoutSec':2,'reconnectIntervalSec':2},"
                    + "'databases':[";
            String config = header.replace('\'', '"') + target("one", postgres)
                    + "," + target("two", "127.0.0.1:" + proxy.port()) + "]}";
            Files.write(temp.resolve("config.json"), config.getBytes(StandardCharsets.UTF_8));
            Process app = start(temp);
            try {
                await(() -> instancesMatch("online", "online"));
                int denied = HTTP.send(HttpRequest.newBuilder(URI.create(root + "/")).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                if (denied != 403) throw new AssertionError("Unauthenticated static route: " + denied);
                int apiDenied = HTTP.send(HttpRequest.newBuilder(URI.create(root + "/api/instances")).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                if (apiDenied != 403) throw new AssertionError("Unauthenticated API: " + apiDenied);
                int badRequest = send("/api/activity?id=one&worker=unexpected").statusCode();
                if (badRequest != 400) throw new AssertionError("Invalid filter accepted");
                long from = System.currentTimeMillis();
                runQueries(postgres);
                long to = System.currentTimeMillis();
                JsonObject one = report("one", from, to, ""), two = report("two", from, to, "");
                checkWaits(one);
                checkWaits(two);
                JsonArray top = one.getAsJsonObject("tables").getAsJsonArray("sql");
                String key = matching(top, row -> row.has("text") && row.get("text").getAsString().contains("pgav_integration_sleep"))
                        .get("key").getAsString();
                JsonObject sql = report("one", from, to, "&sql=" + encode(key));
                if (!sql.getAsJsonObject("detail").get("text").getAsString().contains("pgav_integration_sleep"))
                    throw new AssertionError("SQL drill-down lost text");
                String session = sql.getAsJsonObject("tables").getAsJsonArray("sessions").get(0).getAsJsonObject().get("key").getAsString();
                CompletableFuture<JsonObject> isolated = CompletableFuture.supplyAsync(() -> uncheckedReport("one", from, to, "&session=" + encode(session)));
                CompletableFuture<JsonObject> wait = CompletableFuture.supplyAsync(() -> uncheckedReport("one", from, to, "&event=" + encode("Lock / advisory")));
                if (isolated.get().getAsJsonObject("tables").getAsJsonArray("sessions").size() != 1
                        || !wait.get().getAsJsonObject("waitEvents").has("Lock / advisory"))
                    throw new AssertionError("Concurrent filters lost isolation");
                HttpResponse<String> csv = send("/api/export?id=one&from=" + from + "&to=" + to + "&table=sql");
                if (csv.statusCode() != 200 || !csv.body().contains("pgav_integration_sleep"))
                    throw new AssertionError("Missing SQL in CSV");
                proxy.setEnabled(false);
                long outage = System.currentTimeMillis();
                await(() -> instancesMatch("online", "retrying"));
                Thread.sleep(2500);
                long endOutage = System.currentTimeMillis();
                JsonObject missed = report("two", outage, endOutage, "");
                if (missed.get("failed").getAsLong() < 2 || missed.get("coverage").getAsDouble() >= 0.9)
                    throw new AssertionError("Outage coverage not recorded: " + missed.get("coverage"));
                JsonObject healthy = report("one", outage, endOutage, "");
                if (healthy.get("coverage").getAsDouble() < 0.7) throw new AssertionError("Healthy collector lost coverage");
                proxy.setEnabled(true);
                await(() -> instancesMatch("online", "online"));
                stop(app);
                app = start(temp);
                await(() -> instancesMatch("online", "online"));
                JsonObject history = report("two", from, to, "");
                if (history.get("dbTimeMs").getAsLong() < two.get("dbTimeMs").getAsLong())
                    throw new AssertionError("History lost after restart");
                System.out.println("PASS PostgreSQL: two collectors, long and concurrent SQL, Timeout/PgSleep, Lock/advisory,"
                        + " drill-down, CSV, outage isolation/reconnect, concurrent users, access control, restart history");
                System.out.println("PostgreSQL " + instances().get(0).getAsJsonObject().get("version").getAsString()
                        + " | collector mean successful query ms: " + one.get("meanCollectionMs"));
            } finally { stop(app); }
        }
    }

    private static String target(String id, String endpoint) {
        String[] parts = endpoint.split(":");
        JsonObject config = new JsonObject();
        config.addProperty("id", id);
        config.addProperty("name", "Test " + id);
        config.addProperty("host", parts[0]);
        config.addProperty("port", Integer.parseInt(parts[1]));
        config.addProperty("database", System.getenv("PGAV_TEST_PG_DATABASE"));
        config.addProperty("username", System.getenv("PGAV_TEST_PG_USER"));
        config.addProperty("passwordEnv", "PGAV_POSTGRES_PASSWORD");
        config.addProperty("sslMode", "disable");
        return config.toString();
    }

    private static void runQueries(String endpoint) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(3);
        long lock = Math.abs(new Random().nextLong() >>> 1);
        try (Connection c = connect(endpoint); Statement s = c.createStatement()) {
            c.setAutoCommit(false);
            s.execute("SELECT pg_advisory_xact_lock(" + lock + ")");
            List<Future<?>> calls = new ArrayList<>();
            calls.add(workers.submit(() -> execute(endpoint, "SELECT pg_advisory_xact_lock(" + lock + ") /* pgav_integration_lock */")));
            calls.add(workers.submit(() -> execute(endpoint, "SELECT pg_sleep(6) /* pgav_integration_sleep */")));
            calls.add(workers.submit(() -> execute(endpoint, "SELECT pg_sleep(5) /* pgav_integration_parallel_clients */")));
            Thread.sleep(5500);
            c.rollback();
            for (Future<?> call : calls) call.get(10, TimeUnit.SECONDS);
        } finally { workers.shutdownNow(); }
    }

    private static Connection connect(String endpoint) throws SQLException {
        Properties credentials = new Properties();
        credentials.setProperty("user", Objects.requireNonNull(System.getenv("PGAV_TEST_PG_USER")));
        credentials.setProperty("password", Objects.requireNonNull(System.getenv("PGAV_POSTGRES_PASSWORD")));
        credentials.setProperty("ApplicationName", "PGAV integration test");
        String database = URLEncoder.encode(Objects.requireNonNull(System.getenv("PGAV_TEST_PG_DATABASE")), StandardCharsets.UTF_8)
                .replace("+", "%20");
        return DriverManager.getConnection("jdbc:postgresql://" + endpoint + "/" + database, credentials);
    }

    private static void execute(String endpoint, String sql) {
        try (Connection c = connect(endpoint); Statement s = c.createStatement()) {
            s.setQueryTimeout(12);
            s.execute(sql);
        } catch (SQLException e) { throw new CompletionException(e); }
    }

    private static void checkWaits(JsonObject result) {
        JsonObject events = result.getAsJsonObject("waitEvents");
        if (!events.has("Timeout / PgSleep") || !events.has("Lock / advisory") || result.get("aas").getAsDouble() < 1.5)
            throw new AssertionError("Expected concurrent SQL with both waits: " + events);
    }

    private static JsonObject matching(JsonArray rows, Predicate<JsonObject> condition) {
        for (JsonElement row : rows) if (condition.test(row.getAsJsonObject())) return row.getAsJsonObject();
        throw new AssertionError("Expected activity row absent: " + rows);
    }

    private static JsonArray instances() throws Exception { return json("/api/instances").getAsJsonArray(); }

    private static JsonObject report(String id, long from, long to, String filters) throws Exception {
        return json("/api/activity?id=" + id + "&from=" + from + "&to=" + to + filters).getAsJsonObject();
    }

    private static JsonObject uncheckedReport(String id, long from, long to, String filters) {
        try { return report(id, from, to, filters); }
        catch (Exception e) { throw new CompletionException(e); }
    }

    private static JsonElement json(String path) throws Exception {
        HttpResponse<String> reply = send(path);
        if (reply.statusCode() != 200) throw new AssertionError(path + ": " + reply.statusCode() + " " + reply.body());
        return JsonParser.parseString(reply.body());
    }

    private static HttpResponse<String> send(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(root + path)).header("X-PGAV-Proxy-Token", TOKEN)
                .timeout(java.time.Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String encode(String value) { return URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8); }

    private static boolean instancesMatch(String first, String second) throws Exception {
        JsonArray rows = instances();
        return rows.get(0).getAsJsonObject().get("status").getAsString().equals(first)
                && rows.get(1).getAsJsonObject().get("status").getAsString().equals(second);
    }

    private static void await(Callable<Boolean> condition) throws Exception {
        Exception latest = null;
        for (int i = 0; i < 60; i++) {
            try { if (condition.call()) return; }
            catch (Exception e) { latest = e; }
            Thread.sleep(300);
        }
        throw new AssertionError("Timed out waiting for collector status", latest);
    }

    private static Process start(Path temp) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", Path.of("pg-9010.jar").toAbsolutePath().toString()).directory(temp.toFile()).inheritIO();
        builder.environment().put("PGAV_TEST_TOKEN", TOKEN);
        return builder.start();
    }

    private static void stop(Process app) throws InterruptedException {
        app.destroy();
        if (!app.waitFor(10, TimeUnit.SECONDS)) app.destroyForcibly().waitFor();
    }

    private static final class Forwarder implements AutoCloseable {
        private final ServerSocket listener;
        private final ExecutorService threads = Executors.newCachedThreadPool();
        private final Set<Socket> sockets = new HashSet<>();
        private boolean enabled = true;

        Forwarder(String endpoint) throws IOException {
            listener = new ServerSocket(0, 20, InetAddress.getLoopbackAddress());
            String[] parts = endpoint.split(":");
            threads.execute(() -> {
                while (!listener.isClosed()) {
                    try {
                        Socket input = listener.accept();
                        synchronized (this) {
                            if (!enabled) { input.close(); continue; }
                            Socket output = new Socket(parts[0], Integer.parseInt(parts[1]));
                            sockets.add(input);
                            sockets.add(output);
                            threads.execute(() -> copy(input, output));
                            threads.execute(() -> copy(output, input));
                        }
                    } catch (IOException ignored) { }
                }
            });
        }

        int port() { return listener.getLocalPort(); }

        synchronized void setEnabled(boolean value) {
            enabled = value;
            if (!value) {
                for (Socket s : sockets) try { s.close(); } catch (IOException ignored) { }
                sockets.clear();
            }
        }

        private void copy(Socket source, Socket destination) {
            try (Socket left = source; Socket right = destination) {
                left.getInputStream().transferTo(right.getOutputStream());
            } catch (IOException ignored) {
            } finally {
                synchronized (this) { sockets.remove(source); sockets.remove(destination); }
            }
        }

        @Override public void close() throws IOException {
            setEnabled(false);
            listener.close();
            threads.shutdownNow();
        }
    }
}

