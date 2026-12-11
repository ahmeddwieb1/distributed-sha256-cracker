package coordinator;

import common.Config;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * Bonus A: read-only live monitoring dashboard for the coordinator.
 * <p>
 * A tiny embedded HTTP server (the JDK's {@code com.sun.net.httpserver}
 * with zero extra dependencies) on its own port, so the browser can
 * watch the cluster while the TCP protocol on port 5000 runs untouched:
 *
 * <ul>
 *   <li>{@code GET /}      - one static HTML page (auto-refreshes below)</li>
 *   <li>{@code GET /stats} - a JSON snapshot of the current run state</li>
 * </ul>
 * <p>
 * The snapshot combines three existing sources of truth:
 * <ul>
 *   <li>{@link WorkerRegistry} - who is connected (IP, host, label, cores)
 *       plus heartbeat liveness (health),</li>
 *   <li>{@link RunStats} - accepted candidates/chunks per worker</li>
 *   <li>{@link ChunkManager} - keyspace progress (unique work searched).</li>
 * </ul>
 * <p>
 * It is intentionally an observer: it holds no locks of its own and
 * never mutates run state, so it cannot influence the protocol.
 */
public class MonitorServer implements AutoCloseable {

    private final HttpServer server;
    private final WorkerRegistry workerRegistry;
    private final ChunkManager chunkManager;
    private final RunStats runStats;
    private final CoordinatorState coordinatorState;
    private final long startWallTimeNs;
    private final Config config;
    private final long totalCandidates;

    /**
     * A worker is shown as alive while its heartbeat is younger than
     * this; it must match HEARTBEAT_DEAD_AFTER_MS in CoordinatorServer.
     */
    static final long HEARTBEAT_DEAD_AFTER_MS = 7_000;

    /**
     * Maps a request to a JSON stats snapshot.
     */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public MonitorServer(int port, WorkerRegistry workerRegistry, ChunkManager chunkManager, RunStats runStats,
                         CoordinatorState coordinatorState, long startWallTimeNs, Config config, long totalCandidates
    ) throws IOException {
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("Invalid monitor port: " + port);
        }
        this.workerRegistry = workerRegistry;
        this.chunkManager = chunkManager;
        this.runStats = runStats;
        this.coordinatorState = coordinatorState;
        this.startWallTimeNs = startWallTimeNs;
        this.config = config;
        this.totalCandidates = totalCandidates;

        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", this::handleIndex);
        server.createContext("/stats", this::handleStats);
        // A few threads are plenty: the dashboard issues one tiny GET/s.
        server.setExecutor(Executors.newFixedThreadPool(2));
    }

    /**
     * Starts the HTTP listener (daemon threads, so the JVM exits
     * without waiting on the monitor).
     */
    public void start() {
        server.start();
        System.out.printf("[Coordinator] Monitoring dashboard: http://0.0.0.0:%d%n", server.getAddress().getPort());
    }

    /**
     * Serves the static dashboard page.
     */
    private void handleIndex(HttpExchange exchange) throws IOException {
        byte[] body = DASHBOARD_HTML.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /**
     * Builds and serves the JSON stats snapshot.
     */
    private void handleStats(HttpExchange exchange) throws IOException {
        byte[] body;
        try {
            body = MAPPER.writeValueAsBytes(buildStatsJson());
        } catch (Exception e) {
            // Never take the dashboard down because of a stats glitch.
            body = "{}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(500, -1);
            } catch (IOException ignored) {
                // client may already be gone
            }
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    /**
     * The /stats payload: run info, progress, and one entry per device.
     */
    private synchronized ObjectNode buildStatsJson() {
        long elapsedMs = Math.max(1, (System.nanoTime() - startWallTimeNs) / 1_000_000);
        long accepted = runStats.totalCandidates();
        long searched = chunkManager.getCompletedCandidates();

        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode run = root.putObject("run");
        run.put("targetHash", config.getTargetHash());
        run.put("length", config.getLength());
        run.put("charset", config.getCharset());
        run.put("keyspace", totalCandidates);
        run.put("elapsedMs", elapsedMs);
        run.put("searched", searched);
        run.put("percent", totalCandidates == 0
                ? 0 : 100.0 * searched / totalCandidates);
        run.put("aggregateHps", 1000.0 * accepted / elapsedMs);
        run.put("chunksTotal", chunkManager.getTotalChunks());
        run.put("chunksCompleted", chunkManager.getCompletedChunks());
        run.put("chunksAssigned", chunkManager.getLeasedChunks());
        run.put("chunksPending", chunkManager.getPendingChunks());
        run.put("found", coordinatorState.isPasswordFound()
                ? coordinatorState.getFoundPassword() : null);

        ArrayNode devices = root.putArray("workers");
        long nowMs = System.currentTimeMillis();
        List<WorkerInfo> infos = workerRegistry.snapshot();
        var statsByWorker = runStats.snapshot();
        for (WorkerInfo info : infos) {
            long sinceMs = nowMs - info.getRegisteredAtMs();
            if (sinceMs < 0) {
                sinceMs = 1;
            }
            RunStats.WorkerStats ws = statsByWorker.get(info.getWorkerId());
            long candidates = ws != null ? ws.candidates() : 0;
            int chunks = ws != null ? ws.chunks() : 0;

            ObjectNode w = devices.addObject();
            w.put("workerId", info.getWorkerId());
            String remote = info.getRemoteAddress() == null ? "?" : info.getRemoteAddress();
            // The registry stores " /host:port"; split for display.
            int colon = remote.lastIndexOf(':');
            String host = colon > 0 ? remote.substring(0, colon) : remote;
            w.put("ip", host.substring(1)); // strip leading '/' from InetSocketAddress.toString()
            w.put("hostname", info.getHostname());
            w.put("deviceType", info.getDeviceType());
            w.put("threads", info.getThreadCount());
            w.put("status", nowMs - info.getLastHeartbeatMs() < HEARTBEAT_DEAD_AFTER_MS
                    ? "alive" : "dead");
            w.put("activeChunkId", info.getActiveChunkId());
            w.put("candidates", candidates);
            w.put("chunks", chunks);
            w.put("hps", 1000.0 * candidates / sinceMs);
        }
        return root;
    }

    /**
     * Stops the HTTP listener (idempotent enough for close() to call).
     */
    @Override
    public void close() {
        server.stop(0);
    }

    /**
     * The dashboard page: a dark table of devices and a run-status strip,
     * refreshed from /stats every second with plain fetch - no framework.
     */
    private static final String DASHBOARD_HTML = """
            <!doctype html>
            <html lang="en">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Distributed Password Cracker - Monitor</title>
            <style>
              :root { color-scheme: dark; }
              body { font-family: system-ui, sans-serif; background: #0f1115;
                     color: #e6e6e6; margin: 2rem auto; max-width: 1100px; padding: 0 1rem; }
              h1 { font-size: 1.3rem; } h2 { font-size: 1rem; margin: 1.5rem 0 .5rem; }
              .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(170px, 1fr)); gap: .75rem; }
              .card { background: #181c24; border-radius: 8px; padding: .8rem 1rem; }
              .card .label { font-size: .72rem; text-transform: uppercase; color: #9aa4b2; }
              .card .value { font-size: 1.35rem; font-weight: 600; margin-top: .25rem; }
              table { width: 100%; border-collapse: collapse; margin-top: .5rem; }
              th, td { text-align: left; padding: .45rem .6rem; border-bottom: 1px solid #262c38; }
              th { color: #9aa4b2; font-size: .78rem; text-transform: uppercase; }
              .bar { background: #262c38; border-radius: 4px; height: 14px; overflow: hidden; }
              .bar > div { background: #3fb950; height: 100%; transition: width .5s; }
              .dot { display: inline-block; width: .6em; height: .6em; border-radius: 50%; margin-right: .35em; }
              .alive .dot { background: #3fb950; } .dead .dot { background: #f85149; }
              .found { color: #ffd33d; font-weight: 700; }
              .dim { color: #9aa4b2; }
            </style>
            </head>
            <body>
            <h1>Distributed Password Cracker &mdash; live monitor <span class="dim" id="clock"></span></h1>
            
            <div class="grid" id="run"></div>
            
            <h2>Devices</h2>
            <table>
              <thead><tr>
                <th>Status</th><th>Device</th><th>IP</th><th>Hostname</th><th>Cores</th>
                <th>Active chunk</th><th>Candidates</th><th>Chunks</th><th>Throughput (H/s)</th>
              </tr></thead>
              <tbody id="workers"><tr><td colspan="9" class="dim">connecting&hellip;</td></tr></tbody>
            </table>
            
            <script>
            function fmt(n) { return n.toLocaleString('en-US', {maximumFractionDigits: 0}); }
            function rate(n) {
              if (n >= 1e6) return (n / 1e6).toFixed(2) + ' M/s';
              if (n >= 1e3) return (n / 1e3).toFixed(1) + ' k/s';
              return fmt(n) + '/s';
            }
            async function tick() {
              try {
                const r = await fetch('/stats', {cache: 'no-store'});
                const s = await r.json();
                const runCards = [
                  ['Target',      s.run.targetHash.slice(0, 12) + '&hellip;'],
                  ['Elapsed',     (s.run.elapsedMs / 1000).toFixed(1) + ' s'],
                  ['KeySpace %',  s.run.percent.toFixed(2) + ' %'],
                  ['Agg. speed',  rate(s.run.aggregateHps)],
                  ['Chunks',      s.run.chunksCompleted + ' / ' + s.run.chunksTotal + ' done'],
                  ['Found',       s.run.found ? '<span class="found">' + s.run.found + '</span>' : '&mdash;']
                ];
                document.getElementById('run').innerHTML = runCards.map(c =>
                  `<div class="card"><div class="label">${c[0]}</div><div class="value">${c[1]}</div></div>`
                ).join('');
                document.getElementById('clock').textContent =
                  new Date().toLocaleTimeString();
                const rows = s.workers.map(w => `<tr class="${w.status}">
                  <td><span class="dot"></span>${w.status}</td>
                  <td>${w.deviceType}</td><td>${w.ip}</td><td>${w.hostname}</td>
                  <td>${w.threads}</td>
                  <td>${w.activeChunkId >= 0 ? ('#' + w.activeChunkId) : '<span class="dim">idle</span>'}</td>
                  <td>${fmt(w.candidates)}</td><td>${w.chunks}</td><td>${rate(w.hps)}</td>
                </tr>`).join('');
                document.getElementById('workers').innerHTML =
                  rows || '<tr><td colspan="9" class="dim">no workers connected</td></tr>';
              } catch (e) { /* coordinator restarting? retry next second */ }
            }
            tick();
            setInterval(tick, 1000);
            </script>
            </body>
            </html>
            """;
}
