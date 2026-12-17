package io.github.keksen64.pg9010;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.logging.*;

public final class Main {
    private static final Logger LOG = Logger.getLogger(Main.class.getName());
    private static final Gson JSON = new GsonBuilder().serializeNulls().create();
    private static final Map<String, String> ASSETS = Map.of(
            "/", "text/html; charset=utf-8", "/index.html", "text/html; charset=utf-8",
            "/app.js", "text/javascript; charset=utf-8", "/i18n.js", "text/javascript; charset=utf-8", "/styles.css", "text/css; charset=utf-8",
            "/vendor/echarts.min.js", "text/javascript; charset=utf-8");
    private final Config config;
    private final Store store;
    private final Analytics analytics;
    private final Map<String, Collector> collectors = new LinkedHashMap<>();
    private final Semaphore analysisSlots = new Semaphore(2, true);
    private final ExecutorService httpWorkers = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.CallerRunsPolicy());
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor();

    private final long demoEnd;

    private Main(Config config, boolean demo) throws Exception {
        this.config = config;
        store = demo ? Store.demo() : new Store(Path.of(config.storage.path));
        demoEnd = demo ? Demo.populate(store) : 0;
        analytics = new Analytics(store);
        for (Config.Target target : config.databases) if (target.enabled)
            collectors.put(target.id, new Collector(target, store));
    }

    public static void main(String[] args) {
        try {
            if (args.length > 1) throw new IllegalArgumentException("Usage: java -jar pg-9010.jar [config.json | --demo]");
            if (args.length == 1 && args[0].equals("--demo")) {
                new Main(Config.demo(), true).start();
                return;
            }
            if (args.length == 0 && !Files.exists(Path.of("config.json"))) {
                throw new IllegalArgumentException("Create config.json from config.example.json or try: java -jar pg-9010.jar --demo");
            }
            Config config = Config.load(Path.of(args.length == 0 ? "config.json" : args[0]));
            Path logDir = Path.of(config.logging.path);
            Files.createDirectories(logDir);
            Logger root = Logger.getLogger("");
            FileHandler file = new FileHandler(logDir.resolve("activity-%g.log").toString(), 2_000_000, 4, true);
            file.setEncoding("UTF-8");
            file.setFormatter(new SimpleFormatter());
            root.addHandler(file);
            root.setLevel(Level.parse(config.logging.level));
            new Main(config, false).start();
        } catch (Exception e) {
            System.err.println("Startup failed: " + (e instanceof IllegalArgumentException || e instanceof IOException
                    ? e.getMessage() : e.getClass().getSimpleName()));
            System.exit(1);
        }
    }

    private void start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(config.address, config.server.port), 64);
        server.createContext("/", this::handle);
        server.setExecutor(httpWorkers);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(1);
            httpWorkers.shutdownNow();
            maintenance.shutdownNow();
            collectors.values().forEach(Collector::close);
            try {
                for (Collector collector : collectors.values()) collector.await();
                maintenance.awaitTermination(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "shutdown"));
        server.start();
        if (config.address.isLoopbackAddress()) {
            String host = config.address.getHostAddress();
            if (host.contains(":")) host = "[" + host + "]";
            System.out.println("PG 9010" + (demoEnd > 0 ? " (demo)" : "") + "  http://" + host + ":" + config.server.port + "/");
        }
        if (demoEnd > 0) return;
        collectors.values().forEach(Collector::start);
        maintenance.scheduleWithFixedDelay(() -> {
            try { store.prune(config.storage.retentionDays); }
            catch (Exception e) { LOG.warning("History retention cleanup failed (" + e.getClass().getSimpleName() + ")"); }
        }, 0, 1, TimeUnit.HOURS);
        LOG.info("Listening on " + server.getAddress() + " (" + config.security.mode + ")");
    }

    private void handle(HttpExchange x) throws IOException {
        try {
            x.getResponseHeaders().set("Cache-Control", "no-store");
            x.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
            x.getResponseHeaders().set("X-Frame-Options", "DENY");
            x.getResponseHeaders().set("Referrer-Policy", "no-referrer");
            x.getResponseHeaders().set("Content-Security-Policy",
                    "default-src 'none'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:;"
                    + " connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'");
            if (!authorized(x)) { error(x, 403, "Forbidden"); return; }
            if (!x.getRequestMethod().equals("GET")) {
                x.getResponseHeaders().set("Allow", "GET");
                error(x, 405, "GET required");
                return;
            }
            String path = x.getRequestURI().getRawPath();
            if (ASSETS.containsKey(path)) {
                String resource = path.equals("/") ? "/index.html" : path;
                try (InputStream in = Main.class.getResourceAsStream("/web" + resource)) {
                    if (in == null) error(x, 404, "Asset not found");
                    else send(x, 200, ASSETS.get(path), in.readAllBytes());
                }
                return;
            }
            if (!Set.of("/api/instances", "/api/activity", "/api/export", "/api/sql-text", "/api/sql-variants").contains(path)) {
                error(x, 404, "Unknown route");
                return;
            }
            if (path.equals("/api/sql-text")) {
                Analytics.Filter filter = filter(parameters(x.getRequestURI().getRawQuery()), false);
                if (filter.textHash == null) throw new IllegalArgumentException("Invalid textHash");
                try (java.sql.Connection c = store.connect()) { json(x, 200, Analytics.text(c, filter.id, filter.textHash, false)); }
                return;
            }
            if (!analysisSlots.tryAcquire()) {
                x.getResponseHeaders().set("Retry-After", "2");
                error(x, 503, "Analytics busy, retry shortly");
                return;
            }
            try {
                if (path.equals("/api/instances")) json(x, 200, instances());
                else {
                    boolean export = path.equals("/api/export");
                    Map<String,String> params = parameters(x.getRequestURI().getRawQuery());
                    Analytics.Filter filter = filter(params, export);
                    if (path.equals("/api/sql-variants")) {
                        if (filter.sql == null) throw new IllegalArgumentException("Invalid sql");
                        json(x, 200, analytics.variants(filter, number(params, "offset", 0, 0, Integer.MAX_VALUE)));
                        return;
                    }
                    Map<String, Object> result = analytics.report(filter);
                    if (export) csv(x, result, filter);
                    else json(x, 200, result);
                }
            } finally {
                analysisSlots.release();
            }
        } catch (IllegalArgumentException e) {
            error(x, 400, e.getMessage());
        } catch (java.sql.SQLException e) {
            LOG.warning("Analytics storage failure (" + e.getSQLState() + ", " + e.getErrorCode() + ")");
            error(x, 500, "Local analytics failed");
        } catch (RuntimeException e) {
            LOG.warning("Request failed (" + e.getClass().getSimpleName() + ")");
            error(x, 500, "Request failed");
        } finally {
            x.close();
        }
    }

    private boolean authorized(HttpExchange x) {
        if (config.proxyToken != null) {
            String token = x.getRequestHeaders().getFirst("X-PGAV-Proxy-Token");
            return token != null && MessageDigest.isEqual(config.proxyToken.getBytes(StandardCharsets.UTF_8),
                    token.getBytes(StandardCharsets.UTF_8));
        }
        if ("network".equals(config.security.mode)) return true;
        if (!x.getRemoteAddress().getAddress().isLoopbackAddress()) return false;
        String host = x.getRequestHeaders().getFirst("Host");
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        for (String allowed : List.of("localhost", "127.0.0.1", "[::1]", config.server.host.toLowerCase(Locale.ROOT))) {
            if (host.equals(allowed) || host.equals(allowed + ":" + config.server.port)) return true;
        }
        return false;
    }

    private List<Map<String, Object>> instances() throws java.sql.SQLException {
        List<Map<String, Object>> instances = new ArrayList<>();
        for (Config.Target db : config.databases) {
            Collector collector = collectors.get(db.id);
            Map<String, Object> row = analytics.overview(db.id, demoEnd > 0 ? demoEnd : System.currentTimeMillis());
            row.put("id", db.id);
            row.put("name", db.name);
            row.put("status", collector == null ? "disabled" : collector.status);
            if (demoEnd > 0) {
                row.put("status", "Demo");
                row.put("demoEnd", demoEnd);
            }
            row.put("error", collector == null ? null : collector.error);
            row.put("version", collector == null ? null : collector.version);
            row.put("sampleIntervalMs", db.collector.sampleIntervalMs);
            instances.add(row);
        }
        return instances;
    }

    private static Map<String, String> parameters(String query) {
        Map<String, String> params = new HashMap<>();
        if (query == null) return params;
        if (query.length() > 8192) throw new IllegalArgumentException("Query string too long");
        Set<String> keys = Set.of("id", "from", "to", "kind", "worker", "breakdown", "sort", "search",
                "sql", "sqlSet", "textHash", "offset", "session", "event", "waitClass", "points", "limit", "table");
        for (String field : query.split("&", -1)) {
            String[] pair = field.split("=", 2);
            if (pair.length != 2 || !keys.contains(pair[0]) || params.putIfAbsent(pair[0],
                    URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) != null)
                throw new IllegalArgumentException("Invalid or repeated query parameter");
        }
        return params;
    }

    private Analytics.Filter filter(Map<String, String> params, boolean export) {
        Analytics.Filter f = new Analytics.Filter();
        f.id = params.get("id");
        if (f.id == null || config.databases.stream().noneMatch(db -> db.id.equals(f.id)))
            throw new IllegalArgumentException("Select a configured instance");
        long now = System.currentTimeMillis();
        f.from = number(params, "from", now - 300000, 0, now);
        f.to = Math.min(now, number(params, "to", now, 1, now + 60000));
        if (f.duration() <= 0 || f.duration() > TimeUnit.DAYS.toMillis(3650))
            throw new IllegalArgumentException("Invalid time interval");
        f.points = (int) number(params, "points", 300, 10, 600);
        f.limit = (int) number(params, "limit", export ? 1000 : 25, 1, export ? 5000 : 100);
        f.kind = choice(params, "kind", List.of("active", "idleTransaction", "background")) == null ? Store.ACTIVE
                : List.of("active", "idleTransaction", "background").indexOf(params.get("kind")) + 1;
        f.worker = params.getOrDefault("worker", "all");
        choice(params, "worker", List.of("all", "client", "parallel", "background"));
        f.breakdown = params.getOrDefault("breakdown", "class");
        choice(params, "breakdown", List.of("class", "event"));
        f.sort = params.getOrDefault("sort", "time");
        choice(params, "sort", List.of("time", "ascending", "label"));
        f.search = params.getOrDefault("search", "");
        if (f.search.length() > 200) throw new IllegalArgumentException("Search is too long");
        f.sql = pattern(params, "sql", "(pg:-?[0-9]{1,19}|text:[a-f0-9]{64}|unavailable)");
        String selection = params.get("sqlSet");
        f.textHash = pattern(params, "textHash", "[a-f0-9]{64}");
        if (f.textHash != null && f.sql == null) throw new IllegalArgumentException("SQL ID required for textHash");
        if (selection != null) {
            if (!selection.startsWith("only:") && !selection.startsWith("except:"))
                throw new IllegalArgumentException("Invalid sqlSet");
            f.excludeSql = selection.startsWith("except:");
            f.sqlKeys = new HashSet<>();
            String keys = selection.substring(selection.indexOf(':') + 1);
            if (!keys.isEmpty()) for (String key : keys.split(",", -1)) {
                if (!key.matches("pg:-?[0-9]{1,19}|text:[a-f0-9]{64}|unavailable"))
                    throw new IllegalArgumentException("Invalid sqlSet");
                f.sqlKeys.add(key);
            }
        }
        f.session = pattern(params, "session", "[0-9]{1,10}@-?[0-9]{1,19}");
        if (f.session != null) {
            String[] parts = f.session.split("@");
            try { Integer.parseInt(parts[0]); Long.parseLong(parts[1]); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("Invalid session"); }
        }
        f.event = pattern(params, "event", "[^\\p{Cntrl}]{1,256}");
        f.waitClass = pattern(params, "waitClass", "[^\\p{Cntrl}]{1,128}");
        if (export) {
            f.only = choice(params, "table", Analytics.TABLES);
            if (f.only == null) f.only = "sql";
        }
        return f;
    }

    private static String pattern(Map<String, String> p, String name, String regex) {
        String value = p.get(name);
        if (value != null && !value.matches(regex)) throw new IllegalArgumentException("Invalid " + name);
        return value;
    }

    private static String choice(Map<String, String> p, String name, List<String> allowed) {
        String value = p.get(name);
        if (value != null && !allowed.contains(value)) throw new IllegalArgumentException("Invalid " + name);
        return value;
    }

    private static long number(Map<String, String> p, String name, long fallback, long min, long max) {
        try {
            long value = p.containsKey(name) ? Long.parseLong(p.get(name)) : fallback;
            if (value >= min && value <= max) return value;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("Invalid " + name);
    }

    @SuppressWarnings("unchecked")
    private static void csv(HttpExchange x, Map<String, Object> result, Analytics.Filter f) throws IOException {
        Map<String, List<Map<String, Object>>> tables = (Map<String, List<Map<String, Object>>>) result.get("tables");
        StringBuilder csv = new StringBuilder("instance,from_utc,to_utc,coverage,key,label,sql_preview,activity_ms,average_sessions,percent\r\n");
        for (Map<String, Object> row : tables.get(f.only)) {
            for (Object value : List.of(f.id, Instant.ofEpochMilli(f.from), Instant.ofEpochMilli(f.to),
                    result.get("coverage"), row.get("key"), row.getOrDefault("label", ""), row.getOrDefault("text", ""))) {
                String field = value.toString();
                if (field.stripLeading().matches("(?s)^[=+@-].*") || field.startsWith("\t") || field.startsWith("\r") || field.startsWith("\n"))
                    field = "'" + field;
                csv.append('"').append(field.replace("\"", "\"\"")).append("\",");
            }
            csv.append(row.get("dbTimeMs")).append(',').append(row.get("aas")).append(',')
                    .append(row.get("percent")).append("\r\n");
        }
        x.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"pg-activity-" + f.only + ".csv\"");
        send(x, 200, "text/csv; charset=utf-8", csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void error(HttpExchange x, int status, String message) throws IOException {
        json(x, status, Map.of("error", message == null ? "Invalid request" : message));
    }

    private static void json(HttpExchange x, int status, Object value) throws IOException {
        send(x, status, "application/json; charset=utf-8", JSON.toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange x, int status, String type, byte[] bytes) throws IOException {
        x.getResponseHeaders().set("Content-Type", type);
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
    }
}

