package io.github.keksen64.pg9010;

import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

final class ReportScan {
    private static final int MAX_GROUPS = 20000;
    private final Analytics.Filter filter;
    private final Map<Integer, String> labels = new HashMap<>();
    private final Map<String, Boolean> textMatches = new HashMap<>();
    private final Map<String, Map<String, Group>> groups = new LinkedHashMap<>();
    final Map<String, Long> classes = new HashMap<>(), events = new HashMap<>();
    final Map<String, long[]> series = new TreeMap<>();
    final long step;
    final long[] covered;
    long total, idle, background;
    long detailSlot;
    int detailPid;
    boolean hasDetail, detailHasText;

    private static final class Group {
        long ms;
        String metadata;
        boolean mixed;
        Map<String, Long> waits;
    }

    ReportScan(Analytics.Filter filter, long step) {
        this.filter = filter;
        this.step = step;
        covered = new long[(int) ((filter.duration() + step - 1) / step)];
        for (String table : Analytics.TABLES) if (filter.only == null || filter.only.equals(table))
            groups.put(table, new HashMap<>());
    }

    void collect(Connection c, Analytics.Query coverage) throws SQLException {
        try (Statement statement = c.createStatement()) { statement.execute("SET LAZY_QUERY_EXECUTION 1"); }
        String sql = "SELECT a.slot,s.end_ms,a.kind,a.pid,a.backend_start,a.db,a.usr,a.app,a.backend_type,"
                + " a.query_key,a.text_hash,a.wait_class,a.wait_event FROM activity a"
                + " JOIN snapshots s ON s.instance=a.instance AND s.slot=a.slot"
                + " WHERE a.instance=? AND a.slot>=? AND a.slot<? AND s.end_ms>?";
        try (PreparedStatement snapshot = coverage.prepare(c); ResultSet times = snapshot.executeQuery()) {
            while (times.next()) {
                if (times.getBoolean(3)) addInterval(covered, Math.max(filter.from, times.getLong(1)), Math.min(filter.to, times.getLong(2)));
            }
        }
        String needle = filter.search.toLowerCase(Locale.ROOT);
        boolean general = filter.kind == Store.ACTIVE && filter.sql == null && filter.sqlKeys == null && filter.session == null
                && filter.event == null && filter.waitClass == null;
        int selectedPid = 0;
        long selectedStart = 0;
        if (filter.session != null) {
            String[] parts = filter.session.split("@");
            selectedPid = Integer.parseInt(parts[0]);
            selectedStart = Long.parseLong(parts[1]);
        }
        try (PreparedStatement scan = new Analytics.Query(sql, filter.id, filter.from - 60000,
                    filter.to, filter.from).prepare(c);
             PreparedStatement dictionary = c.prepareStatement("SELECT label FROM dimensions WHERE id=?");
             PreparedStatement searchText = c.prepareStatement(
                     "SELECT LOCATE(LOWER(?),LOWER(body)) > 0 FROM sql_text WHERE instance=? AND hash=?");
             ResultSet rows = scan.executeQuery()) {
            while (rows.next()) {
                int kind = rows.getInt(3);
                if (kind != filter.kind && !general) continue;
                String backend = label(dictionary, rows.getInt(9));
                if (!worker(backend)) continue;
                long slot = rows.getLong(1);
                long lo = Math.max(filter.from, slot), hi = Math.min(filter.to, rows.getLong(2));
                long weight = hi - lo;
                if (kind != filter.kind) {
                    if (kind == Store.IDLE_TRANSACTION) idle += weight;
                    else if (kind == Store.BACKGROUND) background += weight;
                    continue;
                }
                int pid = rows.getInt(4);
                long start = rows.getLong(5);
                if (filter.session != null && (selectedPid != pid || selectedStart != start)) continue;
                String key = rows.getString(10);
                if (filter.textHash != null && !filter.textHash.equals(rows.getString(11))) continue;
                if (filter.sql != null && !filter.sql.equals(key)) continue;
                if (filter.sqlKeys != null && filter.sqlKeys.contains(key) == filter.excludeSql) continue;
                String waitClass = label(dictionary, rows.getInt(12));
                if (filter.waitClass != null && !filter.waitClass.equals(waitClass)) continue;
                String waitName = label(dictionary, rows.getInt(13));
                String event = waitClass.equals(waitName) ? waitClass : waitClass + " / " + waitName;
                if (filter.event != null && !filter.event.equals(event)) continue;
                total += weight;
                classes.merge(waitClass, weight, Long::sum);
                events.merge(event, weight, Long::sum);
                if (filter.only == null) {
                    String bucket = filter.breakdown.equals("event") ? event : waitClass;
                    addInterval(series.computeIfAbsent(bucket, name -> new long[covered.length]), lo, hi);
                }
                String textHash = rows.getString(11);
                if (!hasDetail || (textHash != null && !detailHasText)
                        || (textHash != null) == detailHasText && slot > detailSlot) {
                    hasDetail = true;
                    detailSlot = slot;
                    detailPid = pid;
                    detailHasText = textHash != null;
                }
                if (groups.get("sql") != null && (matches(key, needle) || matchesText(searchText, textHash))) {
                    add("sql", key, textHash, waitClass, weight);
                }
                String user = label(dictionary, rows.getInt(7)), app = label(dictionary, rows.getInt(8));
                if (groups.get("sessions") != null) {
                    String session = pid + "@" + start;
                    String metadata = user + " · " + app + " · " + backend;
                    if (matches(session, needle) || matches(user + " " + app + " " + backend, needle))
                        add("sessions", session, metadata, null, weight);
                }
                addLabel("databases", label(dictionary, rows.getInt(6)), needle, weight);
                addLabel("users", user, needle, weight);
                addLabel("applications", app, needle, weight);
                addLabel("waits", event, needle, weight);
            }
        }
    }

    private boolean worker(String backend) {
        boolean client = backend.equals("client backend"), parallel = backend.equals("parallel worker");
        switch (filter.worker) {
            case "client": return client;
            case "parallel": return parallel;
            case "background": return !client && !parallel;
            default: return true;
        }
    }

    private void addInterval(long[] values, long lo, long hi) {
        int index = (int) ((lo - filter.from) / step);
        long split = Math.min(hi, filter.from + (index + 1L) * step);
        values[index] += split - lo;
        if (hi > split) values[index + 1] += hi - split;
    }

    private String label(PreparedStatement statement, int id) throws SQLException {
        String known = labels.get(id);
        if (known != null) return known;
        statement.setInt(1, id);
        try (ResultSet row = statement.executeQuery()) {
            String value = row.next() ? row.getString(1) : "(none)";
            if (labels.size() >= 8192) labels.clear();
            labels.put(id, value);
            return value;
        }
    }

    private static boolean matches(String value, String needle) {
        return needle.isEmpty() || value.toLowerCase(Locale.ROOT).contains(needle);
    }

    private boolean matchesText(PreparedStatement statement, String hash) throws SQLException {
        if (hash == null) return false;
        Boolean known = textMatches.get(hash);
        if (known != null) return known;
        statement.setString(1, filter.search);
        statement.setString(2, filter.id);
        statement.setString(3, hash);
        try (ResultSet row = statement.executeQuery()) {
            boolean found = row.next() && row.getBoolean(1);
            if (textMatches.size() >= 8192) textMatches.clear();
            textMatches.put(hash, found);
            return found;
        }
    }

    private void addLabel(String table, String key, String needle, long weight) {
        if (groups.get(table) != null && matches(key, needle)) add(table, key, null, null, weight);
    }

    private void add(String table, String key, String metadata, String waitClass, long weight) {
        Map<String, Group> entries = groups.get(table);
        Group group = entries.get(key);
        if (group == null) {
            if (entries.size() == MAX_GROUPS) {
                groups.put(table, null); // Very high cardinality: use H2 grouping for this table only.
                return;
            }
            group = new Group();
            if (waitClass != null) group.waits = new HashMap<>();
            entries.put(key, group);
        }
        if (waitClass != null && group.ms != 0 && !Objects.equals(group.metadata, metadata)) group.mixed = true;
        group.ms += weight;
        if (metadata != null && (group.metadata == null || metadata.compareTo(group.metadata) > 0)) group.metadata = metadata;
        if (waitClass != null) group.waits.merge(waitClass, weight, Long::sum);
    }

    Map<String, Object> tables(Connection c) throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Group>> entry : groups.entrySet()) {
            String table = entry.getKey();
            Map<String, Group> records = entry.getValue();
            if (records == null) {
                result.put(table, Analytics.table(c, filter, Analytics.base(filter), table, total));
                continue;
            }
            Comparator<Map.Entry<String, Group>> byTime = Comparator.comparingLong(group -> group.getValue().ms);
            Comparator<Map.Entry<String, Group>> byKey = Map.Entry.comparingByKey();
            Comparator<Map.Entry<String, Group>> order = filter.sort.equals("label") ? byKey
                    : (filter.sort.equals("ascending") ? byTime : byTime.reversed()).thenComparing(byKey);
            List<Map<String, Object>> rows = new ArrayList<>();
            List<Map.Entry<String, Group>> ranked = records.entrySet().stream().sorted(order)
                    .limit(filter.limit).collect(Collectors.toList());
            for (Map.Entry<String, Group> item : ranked) {
                Group group = item.getValue();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("key", item.getKey());
                row.put("dbTimeMs", group.ms);
                row.put("aas", group.ms / (double) filter.duration());
                row.put("percent", 100.0 * group.ms / total);
                if (table.equals("sql")) {
                    Analytics.sqlPreview(c, filter, group.metadata, group.mixed, row);
                    row.put("waitClasses", sorted(group.waits));
                } else if (group.metadata != null) row.put("label", group.metadata);
                rows.add(row);
            }
            if (table.equals("sql")) Analytics.completeSqlPreviews(c, filter, rows);
            result.put(table, rows);
        }
        return result;
    }

    Map<String, Object> chart() {
        int size = covered.length;
        long[] start = new long[size], end = new long[size];
        double[] coverage = new double[size];
        Map<String, Double[]> aas = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            start[i] = filter.from + i * step;
            end[i] = Math.min(filter.to, start[i] + step);
            coverage[i] = covered[i] / (double) (end[i] - start[i]);
        }
        for (Map.Entry<String, long[]> entry : series.entrySet()) {
            Double[] values = new Double[size];
            for (int i = 0; i < size; i++) {
                if (covered[i] > 0) values[i] = entry.getValue()[i] / (double) (end[i] - start[i]);
            }
            aas.put(entry.getKey(), values);
        }
        return Map.of("start", start, "end", end, "series", aas, "coverage", coverage);
    }

    static Map<String, Long> sorted(Map<String, Long> values) {
        Map<String, Long> result = new LinkedHashMap<>();
        values.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey())).forEach(entry -> result.put(entry.getKey(), entry.getValue()));
        return result;
    }
}

