package io.github.keksen64.pg9010;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

public final class AnalyticsTest {
    private static final long START = 1_700_000_000_000L;

    public static void main(String[] args) throws Exception {
        Path directory = Path.of(args[0]);
        Store store = new Store(directory);
        if (args.length > 1 && args[1].equals("benchmark")) benchmark(store, directory);
        else verify(store);
    }

    private static void verify(Store store) throws Exception {
        Store.Sample cpu = sample(1, "42", "CPU / Runnable", "CPU / Runnable", Store.ACTIVE);
        Store.Sample lock = sample(2, null, "Lock", "relation", Store.ACTIVE);
        Store.Sample idle = sample(3, null, "Client", "ClientRead", Store.IDLE_TRANSACTION);
        Map<String, Integer> dictionary = new HashMap<>();
        try (Connection c = store.connect()) {
            store.save(c, dictionary, "fixture", START, START, 1000, 2, List.of(cpu, lock, idle), null);
            store.save(c, dictionary, "fixture", START + 1000, START + 1000, 1000, 5, List.of(), "offline");
            store.save(c, dictionary, "fixture", START + 3000, START + 3000, 1000, 1, List.of(cpu), null);
            store.save(c, dictionary, "fixture", START + 4000, START + 4000, 1000, 1, List.of(), null);
        }
        Analytics analytics = new Analytics(store);
        try (Connection c = store.connect()) {
            equal(Analytics.hourCoverage(c, "fixture", START + 5000), 0.6, "new instance coverage since first attempt");
            equal(Analytics.hourCoverage(c, "fixture", START + 3600500), 2500.0 / 3600000, "last hour with clipped first slot");
            equal(Analytics.hourCoverage(c, "fixture", START + 7200000), 0.0, "no successful samples in last hour");
            equal(Analytics.hourCoverage(c, "never-sampled", START), null, "no monitoring history");
        }
        Analytics.Filter f = new Analytics.Filter();
        f.id = "fixture";
        f.from = START + 250;
        f.to = START + 4500;
        f.points = 10;
        Map<String, Object> all = analytics.report(f);
        equal(all.get("dbTimeMs"), 2500L, "estimated DB time");
        equal(all.get("coveredMs"), 2250L, "coverage length");
        equal(all.get("aas"), 2500.0 / 4250, "AAS");
        equal(all.get("failed"), 1L, "failed count");
        equal(all.get("idleTransactionsMs"), 750L, "separate idle transaction");
        equal(all.get("waitClasses"), Map.of("CPU / Runnable", 1750L, "Lock", 750L), "class totals");
        Map<?, ?> tables = (Map<?, ?>) all.get("tables");
        for (Object value : tables.values()) {
            long sum = ((List<?>) value).stream().mapToLong(row -> (Long) ((Map<?, ?>) row).get("dbTimeMs")).sum();
            equal(sum, 2500L, "table totals");
        }
        Map<?, ?> chart = (Map<?, ?>) all.get("chart");
        long[] starts = (long[]) chart.get("start"), ends = (long[]) chart.get("end");
        double area = 0;
        for (Object value : ((Map<?, ?>) chart.get("series")).values()) {
            Double[] series = (Double[]) value;
            if (series[1] != null) throw new AssertionError("Failed slot must have no AAS");
            for (int i = 0; i < starts.length; i++) if (series[i] != null) area += series[i] * (ends[i] - starts[i]);
        }
        equal(Math.round(area), 2500L, "chart integral with split slot");
        f.sqlKeys = Set.of();
        equal(analytics.report(f).get("dbTimeMs"), 0L, "no SQL selected");
        f.sqlKeys = Set.of("pg:42", "pg:777");
        equal(analytics.report(f).get("dbTimeMs"), 1750L, "included SQL keys");
        f.excludeSql = true;
        equal(analytics.report(f).get("dbTimeMs"), 750L, "excluded SQL keys");
        f.sqlKeys = null;
        f.sql = "pg:42";
        Map<String, Object> drill = analytics.report(f);
        equal(drill.get("dbTimeMs"), 1750L, "SQL filter");
        equal(((Map<?, ?>) drill.get("detail")).get("text"), "SELECT 1", "full SQL text");
        f.sql = null;
        f.session = "2@" + lock.backendStart;
        equal(analytics.report(f).get("dbTimeMs"), 750L, "session filter");
        f.session = null;
        f.event = "Lock / relation";
        equal(analytics.report(f).get("dbTimeMs"), 750L, "event filter");
        f.event = null;
        f.search = "select 1";
        equal(((List<?>) ((Map<?, ?>) analytics.report(f).get("tables")).get("sql")).size(), 1, "text search");
        f.search = "";
        f.from = START + 2000;
        f.to = START + 3000;
        equal(analytics.report(f).get("dbTimeMs"), null, "unknown activity in gap");
        f.from = START + 4000;
        f.to = START + 5000;
        equal(analytics.report(f).get("dbTimeMs"), 0L, "observed zero");
        highCardinality(store, analytics);
        verifyVariants(store, analytics);
        store.prune(1);
        equal(analytics.report(f).get("dbTimeMs"), null, "expired history");
        System.out.println("PASS analytics fixtures: clipping, missing/failed slots, empty slot, charts, tables,"
                + " drill-down, bounded high-cardinality ranking and retention");
    }

    private static void verifyVariants(Store store, Analytics analytics) throws Exception {
        Store.Sample create = sample(1, "77", "IO", "DataFileRead", Store.ACTIVE);
        create.sql = "CREATE TABLE example AS SELECT 1";
        Store.Sample call = sample(2, "77", "Lock", "relation", Store.ACTIVE);
        call.sql = "SELECT example_function()";
        try (Connection c = store.connect()) {
            Map<String,Integer> dictionary = new HashMap<>();
            store.save(c, dictionary, "variants", START, START, 1000, 1, List.of(create,call), null);
            store.save(c, dictionary, "variants", START+1000, START+1000, 1000, 1, List.of(create), null);
            Analytics.Filter f = new Analytics.Filter();
            f.id = "variants"; f.from = START; f.to = START+2000; f.sql = "pg:77";
            Map<String,Object> group = analytics.report(f);
            equal(group.get("dbTimeMs"), 3000L, "ID total across captured texts");
            Map<?,?> first = (Map<?,?>)((List<?>)((Map<?,?>)group.get("tables")).get("sql")).get(0);
            equal(first.get("text"), create.sql, "largest variant preview");
            equal(first.get("variantCount"), 2, "distinct texts");
            Map<String,Object> fallback = Analytics.table(c, f, Analytics.base(f), "sql", 3000).get(0);
            equal(fallback.get("textHash"), first.get("textHash"), "consistent fallback preview");
            List<Map<String,Object>> options = analytics.variants(f, 0);
            f.textHash = (String)options.get(1).get("textHash");
            Map<String,Object> selected = analytics.report(f);
            equal(selected.get("dbTimeMs"), 1000L, "one text inside ID");
            equal(selected.get("waitClasses"), Map.of("Lock",1000L), "text-specific waits");
            equal(((Map<?,?>)selected.get("detail")).get("text"), call.sql, "exact selected text");
        }
    }

    private static void highCardinality(Store store, Analytics analytics) throws Exception {
        try (Connection c = store.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO snapshots VALUES('many'," + START + "," + START + ","
                    + (START + 1000) + ",1,TRUE,NULL)");
            s.executeUpdate("INSERT INTO activity SELECT 'many'," + START + ",X,X,1,1,1,1,1,1,"
                    + "'pg:' || CAST(X AS VARCHAR),NULL,0,0,1,1,0,1 FROM SYSTEM_RANGE(1,20001)");
        }
        Analytics.Filter f = new Analytics.Filter();
        f.id = "many"; f.from = START; f.to = START + 1000; f.limit = 2;
        Map<String, Object> result = analytics.report(f);
        equal(result.get("dbTimeMs"), 20_001_000L, "high-cardinality profile");
        List<?> top = (List<?>) ((Map<?, ?>) result.get("tables")).get("sql");
        equal(top.size(), 2, "limited ranks");
        equal(((Map<?, ?>) top.get(0)).get("key"), "pg:1", "stable tie ordering");
        equal(((Map<?, ?>) top.get(0)).get("dbTimeMs"), 1000L, "high-cardinality rank time");
    }

    private static Store.Sample sample(int pid, String queryId, String waitClass, String waitEvent, int kind) {
        Store.Sample sample = new Store.Sample();
        sample.pid = pid;
        sample.backendStart = START * 1000 + pid;
        sample.sql = "SELECT " + pid;
        sample.queryId = queryId;
        sample.waitClass = waitClass;
        sample.waitEvent = waitEvent;
        sample.activity = kind;
        sample.username = "benchmark-user";
        sample.backendType = "client backend";
        return sample;
    }

    private static void benchmark(Store store, Path directory) throws Exception {
        final int slots = 100_000;
        long begin = System.nanoTime();
        try (Connection c = store.connect(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO dimensions(id,label) VALUES(1,'(none)'),(2,'client backend'),"
                    + "(3,'CPU / Runnable'),(4,'Lock'),(5,'relation'),(6,'postgres')");
            s.executeUpdate("INSERT INTO snapshots SELECT 'bench', " + START + "+x*1000," + START + "+x*1000,"
                    + START + "+x*1000+1000, 2, TRUE, NULL FROM SYSTEM_RANGE(0," + (slots - 1) + ")");
            for (int offset = 0; offset < slots; offset += 2500) {
                s.executeUpdate("INSERT INTO activity SELECT 'bench'," + START + "+t.x*1000,j.x, j.x*1000000,"
                        + "6,1,1,1,2,1,'pg:' || CAST(MOD(t.x+j.x,80) AS VARCHAR),NULL,0,0,"
                        + "CASE WHEN MOD(j.x,7)=0 THEN 4 ELSE 3 END,CASE WHEN MOD(j.x,7)=0 THEN 5 ELSE 3 END,0,1"
                        + " FROM SYSTEM_RANGE(" + offset + "," + (offset + 2499) + ") t CROSS JOIN SYSTEM_RANGE(1,20) j");
            }
        }
        System.out.printf(Locale.ROOT, "Fixture: %,d records, %.2f s insert, %,d bytes after close%n",
                slots * 20, (System.nanoTime() - begin) / 1e9, Files.size(directory.resolve("activity.mv.db")));
        Analytics analytics = new Analytics(store);
        try (Connection anchor = store.connect()) {
            for (int minutes : new int[] {5, 60, 1440, 1667}) {
                Analytics.Filter filter = new Analytics.Filter();
                filter.id = "bench";
                filter.to = START + slots * 1000L;
                filter.from = Math.max(START, filter.to - 60_000L * minutes);
                long time = System.nanoTime();
                Map<String, Object> result = analytics.report(filter);
                equal(result.get("aas"), 20.0, "benchmark AAS");
                equal(result.get("coverage"), 1.0, "benchmark coverage");
                System.out.printf(Locale.ROOT, "%d min: %.3f s, heap in use %.1f MiB%n",
                        minutes, (System.nanoTime() - time) / 1e9,
                        (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / 1048576.0);
            }
            ExecutorService workers = Executors.newFixedThreadPool(2);
            try {
                List<Callable<Object>> queries = new ArrayList<>();
                for (String query : List.of("pg:1", "pg:19")) queries.add(() -> {
                    Analytics.Filter f = new Analytics.Filter();
                    f.id = "bench"; f.from = START; f.to = START + 600_000; f.sql = query;
                    return ((Map<?, ?>) analytics.report(f).get("detail")).get("qk");
                });
                List<Future<Object>> results = workers.invokeAll(queries);
                equal(results.get(0).get(), "pg:1", "parallel filter 1");
                equal(results.get(1).get(), "pg:19", "parallel filter 2");
                System.out.println("PASS concurrent analytics filter isolation");
            } finally { workers.shutdownNow(); }
        }
    }

    private static void equal(Object actual, Object expected, String description) {
        if (!Objects.equals(actual, expected)) throw new AssertionError(description + ": expected " + expected + ", got " + actual);
    }
}

