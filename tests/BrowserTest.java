import com.google.gson.*;
import java.net.*;
import java.net.http.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class BrowserTest implements WebSocket.Listener {
    private static final Gson JSON = new Gson();
    private final HttpClient client = HttpClient.newHttpClient();
    private final Map<Integer, CompletableFuture<JsonObject>> replies = new ConcurrentHashMap<>();
    private final Collection<String> errors = new ConcurrentLinkedQueue<>();
    private final Collection<String> urls = new ConcurrentLinkedQueue<>();
    private final AtomicInteger sequence = new AtomicInteger();
    private final StringBuilder buffer = new StringBuilder();
    private WebSocket socket;

    public static void main(String[] args) throws Exception {
        String root = args.length > 0 ? args[0] : "http://127.0.0.1:9010";
        String cdp = args.length > 1 ? args[1] : "http://127.0.0.1:19222";
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> workload = executor.submit(() -> {
                String endpoint = Objects.requireNonNull(System.getenv("PGAV_TEST_PG_ENDPOINT"), "PGAV_TEST_PG_ENDPOINT");
                String database = URLEncoder.encode(Objects.requireNonNull(System.getenv("PGAV_TEST_PG_DATABASE")),
                        java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
                try (Connection pg = DriverManager.getConnection("jdbc:postgresql://" + endpoint + "/" + database,
                        Objects.requireNonNull(System.getenv("PGAV_TEST_PG_USER")), System.getenv("PGAV_POSTGRES_PASSWORD"));
                     Statement query = pg.createStatement()) {
                    query.execute("SELECT pg_sleep(6) /* pgav_browser_sample */");
                } catch (SQLException e) { throw new CompletionException(e); }
            });
            workload.get(15, TimeUnit.SECONDS);
            BrowserTest test = new BrowserTest();
            test.run(root, cdp);
        } finally { executor.shutdownNow(); }
    }

    private void run(String root, String cdp) throws Exception {
        JsonArray tabs = JsonParser.parseString(client.send(HttpRequest.newBuilder(URI.create(cdp + "/json/list")).build(),
                HttpResponse.BodyHandlers.ofString()).body()).getAsJsonArray();
        for (JsonElement item : tabs) {
            JsonObject tab = item.getAsJsonObject();
            if (!tab.get("type").getAsString().equals("page")) continue;
            socket = client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                    .buildAsync(URI.create(tab.get("webSocketDebuggerUrl").getAsString()), this).join();
            break;
        }
        if (socket == null) throw new AssertionError("No Chromium tab with remote debugging");
        try {
            command("Network.enable", Map.of());
            command("Runtime.enable", Map.of());
            command("Log.enable", Map.of());
            command("Page.enable", Map.of());
            command("Page.addScriptToEvaluateOnNewDocument", Map.of("source", "localStorage.setItem('pgav-language', 'ru')"));
            command("Emulation.setDeviceMetricsOverride", Map.of("width", 1440, "height", 1000, "deviceScaleFactor", 1, "mobile", false));
            command("Page.navigate", Map.of("url", root));
            await("document.querySelector('.instance-card .status.online') && document.documentElement.lang === 'ru'");
            eval("document.querySelector('.instance-card button').click()");
            await("state.response?.tables.sql.some(x => x.text?.includes('pgav_browser_sample')) && !!chart");
            await("$('auto').value === '0' && !$('custom').hidden && !!$('from').value && !!$('to').value"
                    + " && document.querySelectorAll('.metric-help').length === $('metrics').childElementCount");
            JsonObject helpPoint = eval("(() => {const r=document.querySelector('.metric-help').getBoundingClientRect();"
                    + "return {x:Math.round(r.x+r.width/2),y:Math.round(r.y+r.height/2)}})()").getAsJsonObject();
            mouse("mouseMoved", helpPoint.get("x").getAsInt(), helpPoint.get("y").getAsInt(), false);
            await("getComputedStyle(document.querySelector('.metric-popup')).display === 'block'");
            mouse("mouseMoved", 5, 5, false);
            eval("window.chartTopBeforeRefresh = chartElement.getBoundingClientRect().top; refresh(true)");
            await("!state.loading && $('loading').hidden && chartElement.getBoundingClientRect().top === window.chartTopBeforeRefresh");
            eval("document.getElementById('live').click()");
            await("!state.live && !state.loading");
            JsonObject initial = eval("({from:state.response.from,to:state.response.to})").getAsJsonObject();
            JsonObject bounds = eval("(() => {const r=chartElement.getBoundingClientRect();"
                    + "return {start:r.left+70,end:r.right-26,y:r.top+125}})()").getAsJsonObject();
            int start = bounds.get("start").getAsInt(), end = bounds.get("end").getAsInt(), y = bounds.get("y").getAsInt();
            // The generated statement is in the newest six seconds. Keep it inside the drag range.
            mouse("mousePressed", start + 140, y, true);
            mouse("mouseMoved", end, y, true);
            mouse("mouseReleased", end, y, false);
            await("!state.loading && state.response?.from > " + initial.get("from").getAsLong());
            await("state.response?.tables.sql.some(x => x.text?.includes('pgav_browser_sample'))");
            await("!$('rangePicker').open && $('rangeLabel').textContent.includes('–')");
            eval("$('rangeSummary').click()");
            await("$('rangePicker').open && $('from').getBoundingClientRect().top > $('rangeLabel').getBoundingClientRect().bottom");
            eval("$('rangeSummary').click()");
            JsonObject selected = eval("({from:state.response.from,to:state.response.to})").getAsJsonObject();
            await("getComputedStyle(document.querySelector('.row-action .preview')).cursor === 'pointer'"
                    + " && getComputedStyle($('export')).cursor === 'pointer' && getComputedStyle($('preset')).cursor === 'pointer'");
            eval("[...document.querySelectorAll('tr')].find(r=>r.textContent.includes('pgav_browser_sample')).querySelector('button').click()");
            await("state.tab === 'sql' && document.querySelector('.sql-reader pre')?.textContent.includes('pgav_browser_sample')");
            eval("[...document.querySelectorAll('.sql-reader button')].find(b=>b.textContent===t('Sessions for ID')).click()");
            await("!state.loading && state.response?.detail?.text?.includes('pgav_browser_sample') && state.tab === 'sessions'");
            await("state.response.from === " + selected.get("from").getAsLong() + " && state.response.to === " + selected.get("to").getAsLong()
                    + " && document.querySelector('#tables tbody tr') !== null");
            await("!$('activeFilters').hidden && getComputedStyle($('clearFilters')).cursor === 'pointer'"
                    + " && getComputedStyle($('activeFilters')).position === 'sticky'");
            eval("document.querySelector('.settings summary').click(); $('language').value='en'; $('language').dispatchEvent(new Event('change'))");
            await("document.documentElement.lang === 'en' && $('clearFilters').textContent.includes('Clear filters')"
                    + " && $('detail').textContent.includes('Selected activity') && !!state.filters.sql");
            eval("$('language').value='ru'; $('language').dispatchEvent(new Event('change')); document.querySelector('.settings summary').click()");
            await("document.documentElement.lang === 'ru' && $('clearFilters').textContent.includes('\u0421\u0431\u0440\u043e\u0441\u0438\u0442\u044c')");
            eval("$('clearFilters').click()");
            await("!state.loading && !state.response?.detail && $('activeFilters').hidden && state.tab === 'sql'"
                    + " && state.response.from === " + selected.get("from").getAsLong()
                    + " && state.response.to === " + selected.get("to").getAsLong());
            eval("document.getElementById('theme').click()");
            await("document.documentElement.dataset.theme === 'light'");
            eval("document.getElementById('theme').click()");
            await("document.documentElement.dataset.theme === 'dark'");
            eval("window.scrollTo(0, 0)");
            int chartY = eval("Math.round(chartElement.getBoundingClientRect().top + 125)").getAsInt();
            command("Input.dispatchMouseEvent", Map.of("type", "mouseWheel", "x", end - 40, "y", chartY, "deltaX", 0, "deltaY", 240));
            await("scrollY > 0");
            Thread.sleep(800);
            await("!state.loading && chart.getOption().dataZoom.length === 1 && chart.getOption().dataZoom[0].type === 'slider'"
                    + " && state.response.from === " + selected.get("from").getAsLong()
                    + " && state.response.to === " + selected.get("to").getAsLong());
            eval("chart.dispatchAction({type:'dataZoom',start:15,end:90})");
            await("!state.loading && state.response?.to - state.response?.from < "
                    + (selected.get("to").getAsLong() - selected.get("from").getAsLong()));
            eval("document.getElementById('worker').value='parallel';document.getElementById('worker').dispatchEvent(new Event('change'))");
            await("!state.loading && state.response?.tables.sessions.length === 0");
            eval("document.getElementById('breakdown').value='event';document.getElementById('breakdown').dispatchEvent(new Event('change'))");
            await("!state.loading && state.params?.get('breakdown') === 'event'");
            eval("$('preset').value='14400000'; $('preset').dispatchEvent(new Event('change'))");
            await("!state.loading && state.response?.to - state.response?.from === 14400000"
                    + " && !/Invalid Date/.test(chart.getOption().xAxis[0].axisLabel.formatter(String(state.response.from)))"
                    + " && chart.getOption().yAxis[0].nameLocation === 'middle'");
            long inputFrom = eval("Math.floor((Date.now() - 240000) / 60000) * 60000").getAsLong();
            long inputTo = inputFrom + 60000;
            eval("$('from').value=timeInput(" + inputFrom + "); $('from').dispatchEvent(new Event('input'));"
                    + " $('to').value=timeInput(" + inputTo + "); $('to').dispatchEvent(new Event('input')); $('reload').click()");
            await("!state.loading && Date.parse($('from').value) === " + inputFrom + " && Date.parse($('to').value) === " + inputTo);
            eval("$('apply').click()");
            await("!state.loading && state.response.from === " + inputFrom + " && state.response.to === " + (inputTo + 60000));
            if (!errors.isEmpty()) throw new AssertionError("Browser errors: " + errors);
            for (String url : urls) {
                if (url.equals(root) || url.startsWith(root + "/") || url.startsWith("data:")) continue;
                throw new AssertionError("External browser request");
            }
            try (java.util.jar.JarFile jar = new java.util.jar.JarFile("pg-9010.jar")) {
                for (String path : List.of("/index.html", "/i18n.js", "/app.js", "/styles.css", "/vendor/echarts.min.js")) {
                    byte[] response = client.send(HttpRequest.newBuilder(URI.create(root + path)).build(),
                            HttpResponse.BodyHandlers.ofByteArray()).body();
                    try (var in = jar.getInputStream(jar.getJarEntry("web" + path))) {
                        if (!Arrays.equals(response, in.readAllBytes())) throw new AssertionError("Served page asset differs: " + path);
                    }
                }
            }
            System.out.println("PASS Chromium: overview, chart, drag range via real mouse, SQL drill-down, linked tables,"
                    + " right-aligned date controls, filter reset, RU/EN, cursors, themes, page scroll over chart,"
                    + " slider zoom, worker filter, wait breakdown; "
                    + urls.size() + " local requests");
        } finally { socket.sendClose(WebSocket.NORMAL_CLOSURE, "").join(); }
    }

    private void mouse(String type, int x, int y, boolean down) throws Exception {
        command("Input.dispatchMouseEvent", Map.of("type", type, "x", x, "y", y, "button",
                type.equals("mouseMoved") ? "none" : "left", "buttons", down ? 1 : 0, "clickCount", 1));
    }

    private void await(String expression) throws Exception {
        for (int i = 0; i < 80; i++) {
            JsonElement result = eval("Boolean(" + expression + ")");
            if (result.getAsBoolean()) return;
            Thread.sleep(175);
        }
        throw new AssertionError("Browser condition failed: " + expression + "; " + errors);
    }

    private JsonElement eval(String expression) throws Exception {
        JsonObject result = command("Runtime.evaluate", Map.of("expression", expression, "returnByValue", true, "awaitPromise", true));
        if (result.has("exceptionDetails")) {
            String description = result.getAsJsonObject("result").get("description").getAsString();
            if (description.contains("is not defined") || description.contains("is not initialized")) return new JsonPrimitive(false);
            throw new AssertionError(description);
        }
        return result.getAsJsonObject("result").get("value");
    }

    private JsonObject command(String method, Map<String, Object> params) throws Exception {
        int id = sequence.incrementAndGet();
        CompletableFuture<JsonObject> reply = new CompletableFuture<>();
        replies.put(id, reply);
        socket.sendText(JSON.toJson(Map.of("id", id, "method", method, "params", params)), true).join();
        JsonObject result = reply.get(10, TimeUnit.SECONDS);
        if (result.has("error")) throw new AssertionError(method + ": " + result.get("error"));
        return result.getAsJsonObject("result");
    }

    @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
        buffer.append(data);
        if (last) {
            JsonObject msg = JsonParser.parseString(buffer.toString()).getAsJsonObject();
            buffer.setLength(0);
            if (msg.has("id")) {
                CompletableFuture<JsonObject> receiver = replies.remove(msg.get("id").getAsInt());
                if (receiver != null) receiver.complete(msg);
            } else if (msg.has("method")) {
                String method = msg.get("method").getAsString();
                JsonObject params = msg.getAsJsonObject("params");
                if (method.equals("Network.requestWillBeSent")) urls.add(params.getAsJsonObject("request").get("url").getAsString());
                if (method.equals("Runtime.exceptionThrown")) errors.add(params.toString());
                if (method.equals("Log.entryAdded")) {
                    JsonObject entry = params.getAsJsonObject("entry");
                    String url = entry.has("url") ? entry.get("url").getAsString() : "";
                    if (entry.get("level").getAsString().equals("error") && !url.endsWith("/favicon.ico"))
                        errors.add(entry.get("text").getAsString());
                }
            }
        }
        ws.request(1);
        return CompletableFuture.completedFuture(null);
    }
}

