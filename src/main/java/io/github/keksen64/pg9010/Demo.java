package io.github.keksen64.pg9010;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A five-minute example using the same storage and analytics as live collection. */
final class Demo {
    static long populate(Store store) throws SQLException {
        long end = System.currentTimeMillis() / 1000 * 1000;
        long start = end - 300_000;
        Map<String, Integer> dictionary = new HashMap<>();
        try (Connection connection = store.connect()) {
            for (int second = 0; second < 300; second++) {
                long slot = start + second * 1000L;
                List<Store.Sample> rows = new ArrayList<>();
                if (second % 5 < 3) {
                    rows.add(sample(1, start, slot, "catalog", "101", "SELECT price FROM products WHERE id = 17",
                            "CPU / Runnable", "CPU / Runnable"));
                }
                if (second >= 28 && second < 100) {
                    for (int i = 0; i < 1 + second % 3; i++) {
                        rows.add(sample(10 + i, start, start + 28_000, "reports", "202",
                                "SELECT region, sum(total) FROM orders GROUP BY region", "IO", "DataFileRead"));
                    }
                }
                if (second >= 142 && second < 224) {
                    int sessions = Math.min(9, 1 + Math.min(second - 142, 223 - second) / 4);
                    for (int i = 0; i < sessions; i++) {
                        String sql = "UPDATE inventory SET available = available - " + (i % 2 + 1) + " WHERE sku = 42";
                        rows.add(sample(20 + i, start, start + (142 + i * 4) * 1000L, "checkout", "303",
                                sql, "Lock", "transactionid"));
                    }
                }
                store.save(connection, dictionary, "demo", slot, slot, 1000, 1, rows, null);
            }
        }
        return end;
    }

    private static Store.Sample sample(int pid, long start, long queryStart, String app, String id,
                                       String sql, String waitClass, String event) {
        Store.Sample row = new Store.Sample();
        row.activity = Store.ACTIVE;
        row.pid = pid;
        row.backendStart = start * 1000;
        row.queryStart = row.transactionStart = queryStart * 1000;
        row.backendType = "client backend";
        row.database = "orders";
        row.username = app + "_user";
        row.application = app;
        row.state = "active";
        row.queryId = id;
        row.sql = sql;
        row.waitClass = waitClass;
        row.waitEvent = event;
        return row;
    }
}
