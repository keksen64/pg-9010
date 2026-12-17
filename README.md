# PG 9010

**English** · [По-русски](README.ru.md) · [Download JAR](https://github.com/keksen64/pg-9010/releases/latest/download/pg-9010.jar) · [Example config](https://github.com/keksen64/pg-9010/releases/latest/download/config.example.json)

**What was keeping PostgreSQL busy?** Select a spike and see which queries, applications and users accounted for the load. Follow a query down to the sessions waiting on locks or disk reads, even after the spike has passed.

The 90/10 idea is simple. Aim to answer 90% of everyday monitoring questions with 10% of the setup. One Java process samples `pg_stat_activity`, keeps history locally and serves the dashboard. No PostgreSQL extension, separate monitoring database, Node.js or cloud account required.

![PG 9010 demo showing a blue spike in reads and a larger red spike in lock waits, with the SQL responsible for the waits listed below](docs/activity-en.png)

## Try it in one command

Download [pg-9010.jar](https://github.com/keksen64/pg-9010/releases/latest/download/pg-9010.jar). With Java 11 or newer installed, open a terminal in the download directory and run

```sh
java -jar pg-9010.jar --demo
```

Open **[http://127.0.0.1:9010](http://127.0.0.1:9010)**. The demo uses five minutes of synthetic data in memory. It works offline and makes no database connections.

1. Drag across the red spike. In **Top SQL**, open the `UPDATE inventory` row.
2. Click **SQL texts (2)**. Both variants share one query ID. Compare the time spent on each, then choose **Activity for this text only**.
3. Open **Top Wait Events** to see `Lock / transactionid`. **Top Applications** points to `checkout`. These sessions waited for another transaction. Identifying the blocking session requires additional evidence.
4. Use **?** beside a metric or control for an explanation. Switch languages in **Settings → Language**. English and Russian are built in.

Press **Ctrl+C** to stop the demo before starting live monitoring.

## Connect your PostgreSQL

1. Save [config.example.json](https://github.com/keksen64/pg-9010/releases/latest/download/config.example.json) beside the JAR as **`config.json`**. Check that the filename ends in `.json`.
2. In `databases[0]`, set `host`, `port`, `database`, `username` and `password`. Replace `REPLACE_ME`. The example targets a local server. For remote connections configure certificate trust and set `sslMode` to `verify-full`.
3. From that directory run

```sh
java -jar pg-9010.jar
```

Open [Instances](http://127.0.0.1:9010/) and choose **Open Top Activity**. Collection starts when PG 9010 connects. To try it on a test database, execute `SELECT pg_sleep(10);` in a separate connection. Refresh and look for `Timeout / PgSleep`.

| Setting | How to use it |
| --- | --- |
| `server.port` | Browser port, default 9010. PostgreSQL usually listens on 5432. |
| `databases` | One entry per monitored PostgreSQL instance. Use any accessible database on that instance. Give each entry a unique, stable `id` and a readable `name`. If a pooler routes connections to different servers, use direct endpoints for per-server history. |
| `passwordEnv` | To keep the password outside the file, replace `"password": "REPLACE_ME"` with `"passwordEnv": "PG9010_PASSWORD"` and set that variable in the launch environment. |
| `collector.sampleIntervalMs` | 1000 by default. Short queries can fall between samples. |
| `storage.retentionDays` | 14 by default. Cleanup runs at startup and then hourly. Monitor free disk space. There is no hard size limit in this release. |

Restart after editing the configuration. An explicit path also works, for example `java -jar pg-9010.jar /etc/pg9010/config.json`. Relative paths for `data/` and `logs/` use the working directory. Use one process per history directory.

**Access.** The collector accepts PostgreSQL 14–18. Use a dedicated login with permission to connect. To see other users' full session details the role typically needs `pg_read_all_stats`. Restricted privileges can hide query text or state. [PostgreSQL monitoring statistics](https://www.postgresql.org/docs/18/monitoring-stats.html)

**Privacy.** The default UI listens on loopback. Keep it local unless you have configured access controls. The optional `network` mode exposes the UI and API without authentication. Protect the configuration, H2 history and CSV exports. They may contain passwords, SQL literals, client addresses or usernames. Remove sensitive data before sharing diagnostics.

## Reading the chart

- **Average active sessions (AAS)** counts sessions executing SQL, including those waiting during execution. Two sessions active for ten seconds contribute 20 seconds of estimated DB time and an AAS of 2 over that window. Parallel workers count individually.
- **CPU / Runnable** means PostgreSQL reported no wait for an active sample. Use OS metrics to confirm CPU consumption.
- **Coverage** is the observed fraction of the interval. A successful sample with no active queries counts toward coverage. Missing intervals contribute no estimated DB time, so low coverage can make AAS look low.
- **Top SQL** groups by PostgreSQL query ID when available, otherwise by the hash of the captured text. PostgreSQL can truncate text. Check the text selector before drawing conclusions about a specific statement.

## Build from source

The ready-to-run JAR is also in the repository root. To rebuild, use JDK 11+ and Python 3.9+ with the standard library.

```sh
python3 build.py --test
```

On Windows use `py -3 build.py --test`. The first build downloads pinned dependencies from Maven Central and the npm registry, checks SHA-256 and caches them in `.deps/`. The command compiles the tests and runs the analytics suite against a temporary database.

## Feedback and license

[Open an issue](https://github.com/keksen64/pg-9010/issues) in English or Russian. Which question were you trying to answer? Include your PostgreSQL version, Java version and a sanitized example.

[Apache License 2.0](LICENSE) · [Third-party notices](NOTICE)
