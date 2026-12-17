package io.github.keksen64.pg9010;

import java.sql.*;
import java.util.*;

final class Analytics {
    static final List<String> TABLES = List.of("sql", "sessions", "waits", "databases", "users", "applications");
    private final Store store;

    Analytics(Store store) { this.store = store; }

    static final class Filter {
        long from, to;
        int points = 300, limit = 25, kind = Store.ACTIVE;
        String id, sql, session, event, waitClass, worker = "all", breakdown = "class", search = "", sort = "time";
        String only, textHash;
        Set<String> sqlKeys;
        boolean excludeSql;
        long duration() { return to - from; }
    }

    static final class Query {
        final String sql;
        final List<Object> args;

        Query(String sql, Object... args) {
            this.sql = sql;
            this.args = new ArrayList<>(Arrays.asList(args));
        }

        Query(String sql, Query base) {
            this.sql = sql;
            this.args = new ArrayList<>(base.args);
        }

        PreparedStatement prepare(Connection c) throws SQLException {
            PreparedStatement p = c.prepareStatement(sql);
            try {
                p.setQueryTimeout(120);
                for (int i = 0; i < args.size(); i++) p.setObject(i + 1, args.get(i));
                return p;
            } catch (SQLException e) {
                p.close();
                throw e;
            }
        }
    }

    Map<String, Object> overview(String id, long now) throws SQLException {
        try (Connection c = store.connect()) {
            long first = 0, last = 0, duration = 0;
            try (PreparedStatement p = new Query("SELECT MIN(slot), MAX(slot), MAX(observed) FROM snapshots"
                    + " WHERE instance=? AND success", id).prepare(c); ResultSet r = p.executeQuery()) {
                if (r.next()) { first = r.getLong(1); last = r.getLong(3); }
            }
            try (PreparedStatement p = new Query("SELECT elapsed_ms FROM snapshots WHERE instance=? AND success ORDER BY slot DESC LIMIT 1",
                    id).prepare(c); ResultSet r = p.executeQuery()) {
                if (r.next()) duration = r.getLong(1);
            }
            Filter f = new Filter();
            f.id = id;
            f.from = now - 15000;
            f.to = now;
            Map<String, Long> waits = distribution(c, base(f), "wc");
            long covered = 0;
            try (PreparedStatement p = coverage(f).prepare(c); ResultSet r = p.executeQuery()) {
                while (r.next()) if (r.getBoolean(3)) covered += overlap(f.from, f.to, r.getLong(1), r.getLong(2));
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("firstSnapshot", first);
            response.put("lastSnapshot", last);
            response.put("lastCollectionMs", duration);
            response.put("aas", covered > 0 ? sum(waits) / (double) f.duration() : null);
            response.put("coverage", covered / (double) f.duration());
            response.put("hourCoverage", hourCoverage(c, id, now));
            response.put("waits", waits);
            return response;
        }
    }

    static Double hourCoverage(Connection c, String id, long now) throws SQLException {
        Filter window = new Filter();
        window.id = id;
        window.to = now;
        try (PreparedStatement p = new Query("SELECT MIN(slot) FROM snapshots WHERE instance=?", id).prepare(c);
             ResultSet r = p.executeQuery()) {
            r.next();
            long firstAttempt = r.getLong(1);
            if (r.wasNull() || firstAttempt >= now) return null;
            window.from = Math.max(firstAttempt, now - 3600000L);
        }
        long covered = 0, previousEnd = window.from;
        try (PreparedStatement p = coverage(window).prepare(c); ResultSet r = p.executeQuery()) {
            while (r.next()) {
                if (!r.getBoolean(3)) continue;
                long start = Math.max(previousEnd, r.getLong(1));
                long end = Math.min(now, r.getLong(2));
                covered += Math.max(0, end - start);
                previousEnd = Math.max(previousEnd, end);
            }
        }
        return covered / (double) window.duration();
    }

    Map<String, Object> report(Filter f) throws SQLException {
        try (Connection c = store.connect()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            long covered = 0, successful = 0, failed = 0, largestSlot = 0;
            long totalCollectionMs = 0;
            try (PreparedStatement p = coverage(f).prepare(c); ResultSet r = p.executeQuery()) {
                while (r.next()) {
                    long slot = r.getLong(1), end = r.getLong(2);
                    if (r.getBoolean(3)) {
                        largestSlot = Math.max(largestSlot, end - slot);
                        covered += overlap(f.from, f.to, slot, end);
                        totalCollectionMs += r.getLong(4);
                        successful++;
                    } else failed++;
                }
            }
            ReportScan scan = new ReportScan(f, Math.max(largestSlot, (f.duration() + f.points - 1) / f.points));
            scan.collect(c, coverage(f));
            long total = scan.total;
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("from", f.from);
            result.put("to", f.to);
            result.put("dbTimeMs", covered == 0 ? null : total);
            result.put("aas", covered == 0 ? null : total / (double) f.duration());
            result.put("coveredMs", covered);
            result.put("unobservedMs", f.duration() - covered);
            result.put("coverage", covered / (double) f.duration());
            result.put("successful", successful);
            result.put("failed", failed);
            result.put("meanCollectionMs", successful == 0 ? null : totalCollectionMs / (double) successful);
            result.put("waitClasses", ReportScan.sorted(scan.classes));
            result.put("waitEvents", ReportScan.sorted(scan.events));
            if (f.kind == Store.ACTIVE && f.sql == null && f.sqlKeys == null && f.session == null && f.event == null && f.waitClass == null) {
                result.put("idleTransactionsMs", scan.idle);
                result.put("backgroundMs", scan.background);
            }
            result.put("tables", scan.tables(c));
            if (f.only == null) {
                result.put("chart", scan.chart());
                if (f.sql != null || f.session != null || f.event != null || f.waitClass != null) {
                    result.put("detail", scan.hasDetail ? detail(c, f, scan) : Map.of());
                }
            }
            c.commit();
            return result;
        }
    }

    private static Query coverage(Filter f) {
        return new Query("SELECT slot,end_ms,success,elapsed_ms FROM snapshots"
                + " WHERE instance=? AND slot>=? AND slot<? AND end_ms>? ORDER BY slot", f.id, f.from - 60000, f.to, f.from);
    }

    static Query base(Filter f) {
        String sql = "SELECT a.instance, a.slot, a.pid, a.backend_start, a.query_start, a.transaction_start, a.leader,"
                + " a.query_key AS qk, a.text_hash, d.label db, u.label usr, ap.label app, addr.label client,"
                + " bt.label backend_type, st.label state, w.label wc, e.label we,"
                + " GREATEST(?,a.slot) lo, LEAST(?,s.end_ms) hi, LEAST(?,s.end_ms)-GREATEST(?,a.slot) weight"
                + " FROM activity a JOIN snapshots s ON s.instance=a.instance AND s.slot=a.slot"
                + " JOIN dimensions d ON d.id=a.db JOIN dimensions u ON u.id=a.usr JOIN dimensions ap ON ap.id=a.app"
                + " JOIN dimensions addr ON addr.id=a.client JOIN dimensions bt ON bt.id=a.backend_type"
                + " JOIN dimensions st ON st.id=a.state JOIN dimensions w ON w.id=a.wait_class JOIN dimensions e ON e.id=a.wait_event"
                + " WHERE a.instance=? AND a.slot>=? AND a.slot<? AND s.end_ms>? AND a.kind=?";
        List<Object> args = new ArrayList<>(List.of(f.from, f.to, f.to, f.from, f.id, f.from - 60000, f.to, f.from, f.kind));
        if (f.sql != null) { sql += " AND a.query_key=?"; args.add(f.sql); }
        if (f.textHash != null) { sql += " AND a.text_hash=?"; args.add(f.textHash); }
        if (f.sqlKeys != null) {
            if (f.sqlKeys.isEmpty()) {
                if (!f.excludeSql) sql += " AND 1=0";
            } else {
                sql += " AND a.query_key " + (f.excludeSql ? "NOT IN (" : "IN (")
                        + String.join(",", Collections.nCopies(f.sqlKeys.size(), "?")) + ")";
                args.addAll(f.sqlKeys);
            }
        }
        if (f.session != null) {
            sql += " AND a.pid=? AND a.backend_start=?";
            String[] parts = f.session.split("@", -1);
            args.add(Integer.parseInt(parts[0]));
            args.add(Long.parseLong(parts[1]));
        }
        if (f.event != null) {
            sql += " AND (CASE WHEN w.label=e.label THEN w.label ELSE w.label || ' / ' || e.label END)=?";
            args.add(f.event);
        }
        if (f.waitClass != null) { sql += " AND w.label=?"; args.add(f.waitClass); }
        switch (f.worker) {
            case "client": sql += " AND bt.label='client backend'"; break;
            case "parallel": sql += " AND bt.label='parallel worker'"; break;
            case "background": sql += " AND bt.label NOT IN ('client backend','parallel worker')"; break;
            default: break;
        }
        return new Query(sql, args.toArray());
    }

    private static Map<String, Long> distribution(Connection c, Query base, String category) throws SQLException {
        Map<String, Long> result = new LinkedHashMap<>();
        Query q = new Query("SELECT " + category + " AS category, SUM(weight) AS ms FROM (" + base.sql
                + ") b GROUP BY " + category + " ORDER BY ms DESC, category", base);
        try (PreparedStatement p = q.prepare(c); ResultSet r = p.executeQuery()) {
            while (r.next()) result.put(r.getString(1), r.getLong(2));
        }
        return result;
    }

    private static final class Rank {
        final String item;
        final Map<String, Long> waits = new HashMap<>();
        long ms;
        String metadata;
        boolean mixed;

        Rank(String item) { this.item = item; }
    }

    static List<Map<String, Object>> table(Connection c, Filter f, Query base, String table, long total) throws SQLException {
        String key;
        String metadata = "NULL AS metadata";
        switch (table) {
            case "sql":
                key = "qk";
                metadata = "text_hash AS metadata";
                break;
            case "sessions":
                key = "CAST(pid AS VARCHAR) || '@' || CAST(backend_start AS VARCHAR)";
                metadata = "usr || ' · ' || app || ' · ' || backend_type AS metadata";
                break;
            case "waits": key = "CASE WHEN wc=we THEN wc ELSE wc || ' / ' || we END"; break;
            case "databases": key = "db"; break;
            case "users": key = "usr"; break;
            default: key = "app"; break;
        }
        String where = "";
        List<Object> search = new ArrayList<>();
        if (!f.search.isEmpty()) {
            where = " WHERE LOCATE(LOWER(?), LOWER(" + key + ")) > 0";
            search.add(f.search);
            if (table.equals("sql")) {
                where += " OR EXISTS (SELECT 1 FROM sql_text t WHERE t.instance=b.instance AND t.hash=b.text_hash"
                        + " AND LOCATE(LOWER(?), LOWER(t.body)) > 0)";
                search.add(f.search);
            } else if (table.equals("sessions")) {
                where += " OR LOCATE(LOWER(?), LOWER(usr || ' ' || app || ' ' || backend_type)) > 0";
                search.add(f.search);
            }
        }
        // Sort in H2 so high-cardinality reports can spill to disk. Keep only one group and the top ranks here.
        Query q = new Query("SELECT " + key + " AS item, weight, " + metadata
                + ",wc FROM (" + base.sql + ") b" + where + " ORDER BY item", base);
        q.args.addAll(search);
        Comparator<Rank> nameOrder = Comparator.comparing(rank -> rank.item);
        Comparator<Rank> timeOrder = Comparator.comparingLong(rank -> rank.ms);
        Comparator<Rank> order = f.sort.equals("label") ? nameOrder
                : (f.sort.equals("ascending") ? timeOrder : timeOrder.reversed()).thenComparing(nameOrder);
        PriorityQueue<Rank> ranked = new PriorityQueue<>(order.reversed());
        try (PreparedStatement p = q.prepare(c); ResultSet r = p.executeQuery()) {
            Rank current = null;
            while (r.next()) {
                String item = r.getString(1);
                if (current == null || !item.equals(current.item)) {
                    if (current != null) retain(ranked, current, f.limit);
                    current = new Rank(item);
                }
                long weight = r.getLong(2);
                String meta = r.getString(3);
                if (current.ms != 0 && !Objects.equals(current.metadata, meta)) current.mixed = true;
                current.ms += weight;
                if (meta != null && (current.metadata == null || meta.compareTo(current.metadata) > 0)) current.metadata = meta;
                if (table.equals("sql")) current.waits.merge(r.getString(4), weight, Long::sum);
            }
            if (current != null) retain(ranked, current, f.limit);
        }
        List<Rank> top = new ArrayList<>(ranked);
        top.sort(order);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Rank rank : top) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("key", rank.item);
            row.put("dbTimeMs", rank.ms);
            row.put("aas", rank.ms / (double) f.duration());
            row.put("percent", 100.0 * rank.ms / total);
            if (table.equals("sql")) {
                sqlPreview(c, f, rank.metadata, rank.mixed, row);
                row.put("waitClasses", ReportScan.sorted(rank.waits));
            } else if (rank.metadata != null) row.put("label", rank.metadata);
            rows.add(row);
        }
        if (table.equals("sql")) completeSqlPreviews(c, f, rows);
        return rows;
    }

    static void sqlPreview(Connection c, Filter f, String hash, boolean mixed, Map<String,Object> row) throws SQLException {
        if (mixed) return;
        row.put("variantCount", hash == null ? 0 : 1);
        row.put("variantMs", row.get("dbTimeMs"));
        if (hash != null) row.putAll(text(c, f.id, hash, true));
    }

    private static Query variantsQuery(Filter f, Collection<String> keys) {
        Query base = base(f);
        String select = "SELECT qk,text_hash,SUM(weight) ms FROM (" + base.sql + ") b WHERE qk IN ("
                + String.join(",", Collections.nCopies(keys.size(), "?")) + ")";
        base.args.addAll(keys);
        if (!f.search.isEmpty()) {
            select += " AND (LOCATE(LOWER(?),LOWER(qk))>0 OR EXISTS (SELECT 1 FROM sql_text t"
                    + " WHERE t.instance=b.instance AND t.hash=b.text_hash AND LOCATE(LOWER(?),LOWER(t.body))>0))";
            base.args.add(f.search);
            base.args.add(f.search);
        }
        return new Query(select + " GROUP BY qk,text_hash ORDER BY qk,CASE WHEN text_hash IS NULL THEN 1 ELSE 0 END,ms DESC,text_hash", base);
    }

    static void completeSqlPreviews(Connection c, Filter f, List<Map<String,Object>> rows) throws SQLException {
        Map<String,Map<String,Object>> mixed = new HashMap<>();
        for (Map<String,Object> row : rows) if (!row.containsKey("variantCount")) mixed.put((String)row.get("key"), row);
        if (mixed.isEmpty()) return;
        try (PreparedStatement p = variantsQuery(f, mixed.keySet()).prepare(c); ResultSet r = p.executeQuery()) {
            while (r.next()) {
                Map<String,Object> row = mixed.get(r.getString(1));
                String hash = r.getString(2);
                if (hash == null) { row.put("unknownTextMs", r.getLong(3)); continue; }
                int count = (int)row.getOrDefault("variantCount", 0);
                if (count == 0) {
                    row.putAll(text(c, f.id, hash, true));
                    row.put("variantMs", r.getLong(3));
                }
                row.put("variantCount", count + 1);
            }
        }
    }

    List<Map<String,Object>> variants(Filter f, long offset) throws SQLException {
        Query grouped = variantsQuery(f, List.of(f.sql));
        Query page = new Query(grouped.sql + " LIMIT 50 OFFSET ?", grouped);
        page.args.add(offset);
        List<Map<String,Object>> result = new ArrayList<>();
        try (Connection c = store.connect(); PreparedStatement p = page.prepare(c); ResultSet r = p.executeQuery()) {
            while (r.next()) {
                Map<String,Object> row = new LinkedHashMap<>(text(c, f.id, r.getString(2), true));
                row.put("variantMs", r.getLong(3));
                result.add(row);
            }
        }
        return result;
    }

    private static void retain(PriorityQueue<Rank> ranked, Rank group, int limit) {
        ranked.offer(group);
        if (ranked.size() > limit) ranked.poll();
    }

    static Map<String, Object> text(Connection c, String id, String hash, boolean preview) throws SQLException {
        if (hash == null) return Map.of("textStatus", "unavailable");
        String body = preview ? "LEFT(body,220)" : "body";
        try (PreparedStatement p = new Query("SELECT " + body + ",truncated FROM sql_text WHERE instance=? AND hash=?", id, hash)
                .prepare(c); ResultSet r = p.executeQuery()) {
            if (r.next()) return Map.of("textHash", hash, "text", r.getString(1), "textStatus", r.getBoolean(2) ? "possibly truncated" : "available");
            return Map.of("textStatus", "unavailable");
        }
    }

    private static Map<String, Object> detail(Connection c, Filter f, ReportScan scan) throws SQLException {
        Map<String, Object> detail = new LinkedHashMap<>();
        Query base = base(f);
        Query q = new Query(base.sql + " AND a.slot=? AND a.pid=?", base);
        q.args.add(scan.detailSlot);
        q.args.add(scan.detailPid);
        try (PreparedStatement p = q.prepare(c); ResultSet r = p.executeQuery()) {
            if (r.next()) {
                for (String field : List.of("pid", "leader", "backend_start", "query_start", "transaction_start"))
                    detail.put(field, r.getLong(field));
                for (String field : List.of("qk", "db", "usr", "app", "client", "state", "backend_type", "wc", "we"))
                    detail.put(field, r.getString(field));
                detail.putAll(text(c, r.getString("instance"), r.getString("text_hash"), false));
            }
        }
        return detail;
    }

    static long overlap(long a, long b, long lo, long hi) { return Math.max(0, Math.min(b, hi) - Math.max(a, lo)); }

    private static long sum(Map<String, Long> values) { return values.values().stream().mapToLong(Long::longValue).sum(); }
}

