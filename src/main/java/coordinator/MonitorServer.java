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
    /**
     * Dedicated executor for the dashboard's HTTP threads. The JDK's
     * HttpServer does NOT shut down a custom executor when stop() is
     * called (unlike its auto-created default), so we own its shutdown
     * here - otherwise these non-daemon threads would keep the JVM alive
     * after the run finishes.
     */
    private final java.util.concurrent.ExecutorService httpExecutor;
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
        this.httpExecutor = Executors.newFixedThreadPool(2);
        server.createContext("/", this::handleIndex);
        server.createContext("/stats", this::handleStats);
        // A few threads are plenty: the dashboard issues one tiny GET/s.
        server.setExecutor(httpExecutor);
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
     * Stops the HTTP listener and its worker threads (idempotent enough
     * for close() to call). The executor is the JDK HttpServer's custom
     * pool, which stop() does not drain for us, so we shut it down
     * explicitly; otherwise its non-daemon threads keep the JVM alive
     * after the run finishes.
     */
    @Override
    public void close() {
        server.stop(0);
        httpExecutor.shutdown();
        try {
            if (!httpExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                httpExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            httpExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The dashboard page: dark glassmorphism theme with a keyspace gauge,
     * animated progress bar, KPI cards (incl. ETA), a live cluster map
     * (coordinator node + one node per worker with animated data-flow
     * lines), a throughput sparkline and a chunk-state donut, plus a
     * detailed workers table. Refreshed from /stats every second with
     * plain fetch - no framework, charts drawn as inline SVG.
     */
    private static final String DASHBOARD_HTML = """
            <!doctype html>
            <html lang="en">
            <head>
            <meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>Distributed Password Cracker - Monitor</title>
            <style>
              :root {
                color-scheme: dark;
                --bg: #0b0e17;
                --panel: rgba(23,29,45,.72);
                --border: rgba(255,255,255,.08);
                --text: #e8ecf4;
                --dim: #8b95ab;
                --accent: #4c9aff;
                --green: #33d17a;
                --red: #ff5d5d;
                --amber: #ffb347;
                --purple: #a78bfa;
                --mono: ui-monospace, 'SFMono-Regular', 'Cascadia Code', Consolas, monospace;
              }
              * { box-sizing: border-box; }
              body { font-family: system-ui, -apple-system, 'Segoe UI', Roboto, sans-serif;
                     background: radial-gradient(1200px 600px at 15% -10%, #1b2440 0%, transparent 55%),
                                 radial-gradient(1000px 500px at 100% 0%, #241a3d 0%, transparent 55%),
                                 var(--bg);
                     color: var(--text); margin: 0; padding: 1.4rem 1rem 3rem;
                     min-height: 100vh; }
              .wrap { max-width: 1240px; margin: 0 auto; }
              .glass { background: var(--panel); border: 1px solid var(--border);
                       border-radius: 14px; backdrop-filter: blur(10px);
                       -webkit-backdrop-filter: blur(10px);
                       box-shadow: 0 8px 30px rgba(0,0,0,.35); }
              header { display: flex; align-items: center; gap: .9rem; flex-wrap: wrap;
                       padding: 1rem 1.2rem; margin-bottom: 1rem; }
              header .logo { width: 38px; height: 38px; flex: 0 0 38px; border-radius: 10px;
                             display: grid; place-items: center; font-size: 1.15rem;
                             background: linear-gradient(135deg, var(--accent), var(--purple));
                             box-shadow: 0 0 18px rgba(76,154,255,.5); }
              header h1 { font-size: 1.15rem; margin: 0; font-weight: 650; letter-spacing: .2px; }
              header .sub { color: var(--dim); font-size: .8rem; }
              header .right { margin-left: auto; display: flex; align-items: center; gap: .7rem; }
              #clock { font-family: var(--mono); color: var(--dim); font-size: .85rem; }
              .conn { display: flex; align-items: center; gap: .4rem; font-size: .75rem;
                     color: var(--dim); }
              .conn .dot { width: 9px; height: 9px; border-radius: 50%; background: var(--green);
                           box-shadow: 0 0 8px var(--green); }
              .conn.reconnecting .dot { background: var(--red); box-shadow: 0 0 8px var(--red); }
              .conn.reconnecting { color: var(--red); }

              .hero { display: grid; grid-template-columns: 230px 1fr; gap: 1rem; margin-bottom: 1rem; }
              @media (max-width: 720px) { .hero { grid-template-columns: 1fr; } }
              .gauge-col { display: flex; flex-direction: column; align-items: center;
                           justify-content: center; padding: 1rem; }
              .gauge { position: relative; width: 190px; height: 190px; }
              .gauge svg { transform: rotate(-90deg); }
              .gauge .track { stroke: rgba(255,255,255,.08); }
              .gauge .fill { stroke: url(#gaugeGrad); stroke-linecap: round;
                             transition: stroke-dashoffset .6s ease;
                             filter: drop-shadow(0 0 6px rgba(76,154,255,.5)); }
              .gauge .center { position: absolute; inset: 0; display: grid; place-content: center;
                               text-align: center; }
              .gauge .pct { font-family: var(--mono); font-size: 2rem; font-weight: 700;
                            background: linear-gradient(135deg,#8fc7ff,var(--accent));
                            -webkit-background-clip: text; background-clip: text; color: transparent; }
              .gauge .cap { font-size: .7rem; color: var(--dim); text-transform: uppercase;
                            letter-spacing: 1px; margin-top: .2rem; }
              .side { display: flex; flex-direction: column; gap: .7rem; min-width: 0; }
              .pbar { height: 20px; border-radius: 10px; overflow: hidden; position: relative;
                      background: rgba(255,255,255,.06); border: 1px solid var(--border); }
              .pbar > div { height: 100%; width: 0; border-radius: 10px;
                            background: linear-gradient(90deg,var(--accent),var(--purple));
                            transition: width .6s ease; }
              .pbar .txt { position: absolute; inset: 0; display: flex; align-items: center;
                           justify-content: center; font-family: var(--mono); font-size: .75rem;
                           color: #fff; text-shadow: 0 1px 2px rgba(0,0,0,.6); }
              .kpis { display: grid; grid-template-columns: repeat(auto-fit, minmax(150px,1fr)); gap: .6rem; }
              .kpi { background: rgba(255,255,255,.03); border: 1px solid var(--border);
                     border-radius: 11px; padding: .7rem .85rem; }
              .kpi .label { font-size: .66rem; text-transform: uppercase; letter-spacing: .6px;
                            color: var(--dim); }
              .kpi .value { font-family: var(--mono); font-size: 1.25rem; font-weight: 650;
                            margin-top: .3rem; white-space: nowrap; overflow: hidden;
                            text-overflow: ellipsis; }
              .kpi.small .value { font-size: 1rem; }
              .found-banner { display: none; align-items: center; gap: .8rem; padding: .85rem 1rem;
                              border-radius: 12px; font-family: var(--mono);
                              background: linear-gradient(90deg, rgba(255,199,88,.18), rgba(255,199,88,.06));
                              border: 1px solid rgba(255,199,88,.6);
                              box-shadow: 0 0 24px rgba(255,199,88,.25); }
              .found-banner.show { display: flex; animation: pop .6s ease; }
              .found-banner .tag { background: #ffcf58; color: #1a1400; font-weight: 800;
                                   font-size: .72rem; padding: .25rem .6rem; border-radius: 7px; }
              .found-banner .pw { font-size: 1.2rem; font-weight: 700; color: #ffe08a; }
              @keyframes pop { from { transform: scale(.9); opacity: 0; } to { transform: scale(1); opacity: 1; } }

              section { margin-bottom: 1rem; }
              .sec-head { display: flex; align-items: baseline; gap: .6rem; padding: 0 .2rem .5rem; }
              .sec-head h2 { font-size: .95rem; margin: 0; font-weight: 650; }
              .sec-head .hint { color: var(--dim); font-size: .72rem; }

              .charts { display: grid; grid-template-columns: 1.6fr 1fr; gap: .8rem; }
              @media (max-width: 760px) { .charts { grid-template-columns: 1fr; } }
              .chart-card { padding: .85rem 1rem; }
              .chart-card .ct { font-size: .72rem; text-transform: uppercase; letter-spacing: .6px;
                                color: var(--dim); margin-bottom: .4rem; display: flex;
                                justify-content: space-between; }
              .chart-card .ct b { color: var(--text); font-family: var(--mono); text-transform: none; }
              #spark { width: 100%; height: 78px; display: block; }

              .donut-wrap { display: flex; align-items: center; gap: 1rem; }
              .donut { position: relative; width: 130px; height: 130px; flex: 0 0 130px; }
              .donut svg { transform: rotate(-90deg); }
              .donut .seg { transition: stroke-dashoffset .6s ease; }
              .donut .center { position: absolute; inset: 0; display: grid; place-content: center;
                               text-align: center; }
              .donut .num { font-family: var(--mono); font-size: 1.35rem; font-weight: 700; }
              .donut .cap { font-size: .64rem; color: var(--dim); text-transform: uppercase; }
              .legend { display: flex; flex-direction: column; gap: .45rem; font-size: .8rem; flex: 1; }
              .legend .row { display: flex; align-items: center; gap: .5rem; }
              .legend .sw { width: 11px; height: 11px; border-radius: 3px; }
              .legend .n { margin-left: auto; font-family: var(--mono); color: var(--dim); }

              .cluster { position: relative; padding: 1rem; overflow: hidden; }
              .cluster #wires { position: absolute; inset: 0; width: 100%; height: 100%; z-index: 0;
                                pointer-events: none; }
              .wire.on { animation: dashflow 1.2s linear infinite; }
              @keyframes dashflow { to { stroke-dashoffset: -24; } }
              .coordinator { position: relative; z-index: 1; display: flex; align-items: center;
                             gap: .9rem; margin: 0 auto 1.4rem; max-width: 520px; padding: .9rem 1.1rem;
                             background: linear-gradient(135deg, rgba(76,154,255,.16), rgba(167,139,250,.1));
                             border: 1px solid rgba(76,154,255,.4); border-radius: 14px;
                             box-shadow: 0 0 30px rgba(76,154,255,.22); animation: breathe 3.5s ease-in-out infinite; }
              @keyframes breathe { 0%,100% { box-shadow: 0 0 22px rgba(76,154,255,.2); }
                                   50% { box-shadow: 0 0 40px rgba(76,154,255,.4); } }
              .coordinator .cicon { width: 52px; height: 52px; flex: 0 0 52px; border-radius: 13px;
                                    display: grid; place-items: center; font-size: 1.7rem;
                                    background: linear-gradient(135deg, var(--accent), var(--purple));
                                    box-shadow: 0 0 18px rgba(76,154,255,.5); }
              .coordinator .meta .t { font-weight: 700; font-size: 1rem; }
              .coordinator .meta .d { color: var(--dim); font-size: .78rem; font-family: var(--mono); }
              .coordinator .badge { margin-left: auto; background: rgba(76,154,255,.2);
                                    border: 1px solid rgba(76,154,255,.4); color: #bcd9ff;
                                    border-radius: 20px; padding: .35rem .8rem; font-size: .78rem;
                                    font-family: var(--mono); white-space: nowrap; }
              .coordinator .badge b { color: #fff; }

              .nodes { display: grid; grid-template-columns: repeat(auto-fill, minmax(165px,1fr));
                       gap: .7rem; position: relative; z-index: 1; }
              .node { position: relative; padding: .8rem .9rem; border-radius: 13px; overflow: hidden;
                      border: 1px solid var(--border); background: rgba(255,255,255,.03);
                      animation: nodein .45s ease; }
              @keyframes nodein { from { transform: scale(.94); opacity: 0; } to { transform: scale(1); opacity: 1; } }
              .node.dead { opacity: .55; }
              .node .top { display: flex; align-items: center; gap: .6rem; }
              .node .dicon { width: 34px; height: 34px; flex: 0 0 34px; border-radius: 9px;
                             display: grid; place-items: center; font-size: 1.15rem;
                             background: rgba(76,154,255,.12); border: 1px solid var(--border); }
              .node .who { min-width: 0; }
              .node .host { font-weight: 600; font-size: .88rem; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
              .node .ip { font-family: var(--mono); color: var(--dim); font-size: .72rem; }
              .node .pill { margin-left: auto; font-size: .64rem; text-transform: uppercase;
                           letter-spacing: .5px; padding: .15rem .45rem; border-radius: 6px; }
              .node.alive .pill { background: rgba(51,209,122,.15); color: var(--green); }
              .node.dead .pill { background: rgba(255,93,93,.15); color: var(--red); }
              .node .stats { display: flex; gap: 1rem; margin-top: .6rem; }
              .node .stats .s .l { font-size: .62rem; color: var(--dim); text-transform: uppercase; letter-spacing: .5px; }
              .node .stats .s .v { font-family: var(--mono); font-size: .95rem; margin-top: .1rem; }
              .node .bar { height: 6px; border-radius: 3px; background: rgba(255,255,255,.07);
                           margin-top: .6rem; overflow: hidden; }
              .node .bar > div { height: 100%; border-radius: 3px;
                                 background: linear-gradient(90deg,var(--green),var(--accent));
                                 transition: width .5s; }
              .nope { color: var(--dim); font-size: .82rem; padding: 1rem; text-align: center; }

              table { width: 100%; border-collapse: collapse; }
              thead th { position: sticky; top: 0; background: rgba(23,29,45,.9); backdrop-filter: blur(8px); }
              th, td { text-align: left; padding: .55rem .7rem; border-bottom: 1px solid var(--border); font-size: .85rem; }
              th { color: var(--dim); font-size: .7rem; text-transform: uppercase; letter-spacing: .5px; }
              tbody tr { transition: background .15s; }
              tbody tr:hover { background: rgba(76,154,255,.07); }
              tbody tr:nth-child(even) { background: rgba(255,255,255,.015); }
              td.mono { font-family: var(--mono); }
              .tdot { display: inline-block; width: 8px; height: 8px; border-radius: 50%; margin-right: .4em;
                      vertical-align: middle; }
              tr.alive .tdot { background: var(--green); box-shadow: 0 0 7px var(--green); }
              tr.dead .tdot { background: var(--red); }
              .wbar { display: inline-flex; align-items: center; gap: .5rem; min-width: 150px; }
              .wbar .track { flex: 1; height: 7px; border-radius: 4px; background: rgba(255,255,255,.07); overflow: hidden; }
              .wbar .track > div { height: 100%; border-radius: 4px;
                                   background: linear-gradient(90deg,var(--green),var(--accent));
                                   transition: width .5s; }
              .dim { color: var(--dim); }
            </style>
            </head>
            <body>
            <div class="wrap">
            <header class="glass">
              <div class="logo"></div>
              <div>
                <h1>Distributed Password Cracker</h1>
                <div class="sub">coordinator live monitor</div>
              </div>
              <div class="right">
                <span id="clock"></span>
                <div class="conn" id="conn"><span class="dot"></span><span id="connTxt">live</span></div>
              </div>
            </header>

            <div class="found-banner" id="foundBanner">
              <span class="tag">SOLVED</span>
              <div>
                <div class="cap" style="font-size:.68rem;color:var(--dim);text-transform:uppercase;letter-spacing:.6px">found password</div>
                <div class="pw" id="foundPw"></div>
              </div>
            </div>

            <div class="hero" style="margin-top:1rem">
              <div class="glass gauge-col">
                <div class="gauge">
                  <svg width="190" height="190" viewBox="0 0 190 190">
                    <defs>
                      <linearGradient id="gaugeGrad" x1="0%" y1="0%" x2="100%" y2="100%">
                        <stop offset="0%" stop-color="#5ab0ff"/><stop offset="100%" stop-color="#a78bfa"/>
                      </linearGradient>
                    </defs>
                    <circle class="track" cx="95" cy="95" r="82" fill="none" stroke-width="13"/>
                    <circle class="fill" id="gaugeFill" cx="95" cy="95" r="82" fill="none" stroke-width="13"
                            stroke-dasharray="515.22" stroke-dashoffset="515.22"/>
                  </svg>
                  <div class="center"><div class="pct" id="pct">0.00%</div><div class="cap">keyspace</div></div>
                </div>
              </div>
              <div class="side">
                <div class="pbar"><div id="pfill"></div><div class="txt" id="ptxt"></div></div>
                <div class="kpis">
                  <div class="kpi"><div class="label">Elapsed</div><div class="value" id="kElapsed"></div><div style="font-family:var(--mono);font-size:.72rem;color:var(--dim);margin-top:.15rem" id="kEta"></div></div>
                  <div class="kpi"><div class="label">Aggregate speed</div><div class="value" id="kHps"></div></div>
                  <div class="kpi small"><div class="label">Target SHA-256</div><div class="value" id="kTarget"></div></div>
                  <div class="kpi small"><div class="label">KeySpace size</div><div class="value" id="kKeys"></div></div>
                </div>
                <div class="chart-card glass" style="padding:.7rem 1rem">
                  <div class="ct"><span>Last ~2 min</span><span>throughput <b id="sparkNow"></b></span></div>
                  <svg id="spark" viewBox="0 0 600 78" preserveAspectRatio="none"><defs>
                    <linearGradient id="sparkGrad" x1="0" y1="0" x2="0" y2="1">
                      <stop offset="0%" stop-color="rgba(76,154,255,.45)"/><stop offset="100%" stop-color="rgba(76,154,255,0)"/>
                    </linearGradient>
                  </defs>
                  <path id="sparkArea" fill="url(#sparkGrad)" d=""/>
                  <path id="sparkLine" fill="none" stroke="#5ab0ff" stroke-width="1.6" d=""/>
                  </svg>
                </div>
              </div>
            </div>

            <section>
              <div class="sec-head"><h2>Cluster</h2><span class="hint">coordinator + connected workers, live</span></div>
              <div class="glass cluster" id="cluster">
                <svg id="wires"></svg>
                <div class="coordinator" id="coordinator">
                  <div class="cicon"></div>
                  <div class="meta"><div class="t">Coordinator</div><div class="d" id="coordSub"></div></div>
                  <div class="badge"><b id="wcount">0</b> workers</div>
                </div>
                <div class="nodes" id="nodes"><div class="nope">waiting for workers to connect&hellip;</div></div>
              </div>
            </section>

            <section>
              <div class="sec-head"><h2>Chunks</h2><span class="hint" id="chunkHint"></span></div>
              <div class="charts" style="grid-template-columns:1fr">
                <div class="glass chart-card">
                  <div class="ct"><span>Throughput history</span><b id="h1"></b></div>
                  <div class="donut-wrap">
                    <div class="donut">
                      <svg width="130" height="130" viewBox="0 0 130 130">
                        <circle id="segPending" class="seg" cx="65" cy="65" r="52" fill="none" stroke="#414b61" stroke-width="14" stroke-dasharray="326.73" stroke-dashoffset="0"/>
                        <circle id="segAssigned" class="seg" cx="65" cy="65" r="52" fill="none" stroke="var(--accent)" stroke-width="14" stroke-dasharray="326.73" stroke-dashoffset="326.73"/>
                        <circle id="segDone" class="seg" cx="65" cy="65" r="52" fill="none" stroke="var(--green)" stroke-width="14" stroke-dasharray="326.73" stroke-dashoffset="326.73"/>
                      </svg>
                      <div class="center"><div class="num" id="donutNum">0</div><div class="cap">chunks done</div></div>
                    </div>
                    <div class="legend">
                      <div class="row"><span class="sw" style="background:var(--green)"></span>completed<span class="n" id="lgDone">0</span></div>
                      <div class="row"><span class="sw" style="background:var(--accent)"></span>in flight<span class="n" id="lgAssigned">0</span></div>
                      <div class="row"><span class="sw" style="background:#414b61"></span>pending<span class="n" id="lgPending">0</span></div>
                    </div>
                  </div>
                </div>
              </div>
            </section>

            <section>
              <div class="sec-head"><h2>Workers</h2><span class="hint" id="workerHint"></span></div>
              <div class="glass" style="overflow-x:auto; max-height: 440px; overflow-y:auto;">
            <table>
              <thead><tr>
                <th>Status</th><th>Device</th><th>IP</th><th>Hostname</th><th>Threads</th>
                <th>Active chunk</th><th>Candidates</th><th>Chunks</th><th>Throughput</th>
              </tr></thead>
              <tbody id="workers"><tr><td colspan="9" class="dim">connecting&hellip;</td></tr></tbody>
            </table>
              </div>
            </section>
            </div>
            
            <script>
            const $ = id => document.getElementById(id);
            const GAUGE_C = 515.22, DONUT_C = 326.73;
            const history = [];            // {t, hps} samples for the sparkline

            function fmt(n) { return Math.round(n).toLocaleString('en-US'); }
            function rate(n) {
              if (n >= 1e9) return (n / 1e9).toFixed(2) + ' G/s';
              if (n >= 1e6) return (n / 1e6).toFixed(2) + ' M/s';
              if (n >= 1e3) return (n / 1e3).toFixed(1) + ' k/s';
              return fmt(n) + '/s';
            }
            function clock(ms) {
              const s = Math.floor(ms / 1000);
              const h = Math.floor(s / 3600), m = Math.floor((s % 3600) / 60), x = s % 60;
              return (h ? h + 'h ' : '') + String(m).padStart(h ? 2 : 1, '0') + 'm '
                   + String(x).padStart(2, '0') + 's';
            }
            const IC = p => String.fromCodePoint(...p);   // build emoji from code points
            function deviceIcon(t) {
              t = (t || '').toUpperCase();
              if (t.includes('PHONE'))  return IC([0x1F4F1]);   // mobile phone
              if (t.includes('TABLET')) return IC([0x1F9CF]);   // tablet
              if (t.includes('LAPTOP')) return IC([0x1F4BB]);   // laptop
              if (t.includes('DESK'))   return IC([0x1F5A5, 0xFE0F]); // desktop
              if (t.includes('SERVER')) return IC([0x1F5A8]);   // server
              return IC([0x1F4BB]);
            }
            function escapeHtml(s) {
              return String(s ?? '').replace(/[&<>"']/g, c =>
                ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
            }
            function setConn(ok) {
              const el = $('conn');
              el.classList.toggle('reconnecting', !ok);
              $('connTxt').textContent = ok ? 'live' : 'reconnecting…';
            }
            async function tick() {
              try {
                const r = await fetch('/stats', {cache: 'no-store'});
                const s = await r.json();
                setConn(true);
                $('clock').textContent = new Date().toLocaleTimeString();
                renderRun(s.run);
                renderCluster(s.workers);
                renderTable(s.workers);
                renderDonut(s.run);
                drawSpark();
              } catch (e) { setConn(false); }
            }

            function renderRun(run) {
              const pct = Math.min(100, run.percent);
              // Gauge ring + progress bar
              const fill = $('gaugeFill');
              fill.setAttribute('stroke-dashoffset', GAUGE_C * (1 - pct / 100));
              const pctStr = pct === 0 ? '0.00' : (pct < 0.001 ? '<0.001' : pct < 1 ? pct.toFixed(3) : pct < 100 ? pct.toFixed(2) : '100.0');
              $('pct').textContent = pctStr + '%';
              $('pfill').style.width = pct + '%';
              $('ptxt').textContent = fmt(run.searched) + ' / ' + fmt(run.keyspace) + ' searched';
              // KPIs
              $('kElapsed').textContent = clock(run.elapsedMs);
              $('kEta').textContent = run.found ? 'completed'
                  : (run.searched >= run.keyspace) ? 'keyspace exhausted'
                  : (run.aggregateHps > 0) ? 'ETA ' + clock(((run.keyspace - run.searched) / run.aggregateHps) * 1000)
                  : '';
              $('kHps').textContent = rate(run.aggregateHps);
              $('kTarget').textContent = run.targetHash.slice(0, 14) + '…';
              $('kKeys').textContent = fmt(run.keyspace);
              // Found banner
              const fb = $('foundBanner');
              if (run.found) {
                fb.classList.add('show');
                $('foundPw').textContent = run.found;
              } else fb.classList.remove('show');
              // History sample (sparkline)
              history.push({t: Date.now(), hps: run.aggregateHps});
              const cutoff = Date.now() - 125000;
              while (history.length && history[0].t < cutoff) history.shift();
            }
            function renderCluster(workers) {
              $('wcount').textContent = String(workers.length);
              $('coordSub').textContent = workers.length + ' workers · live';
              const grid = $('nodes');
              if (!workers.length) {
                grid.innerHTML = '<div class="nope">waiting for workers to connect&hellip;</div>';
                drawWires([]);
                return;
              }
              const maxH = Math.max(1, ...workers.map(w => w.hps));
              grid.innerHTML = workers.map(w => `
                <div class="node ${w.status}" data-id="${escapeHtml(w.workerId)}">
                  <div class="top">
                    <div class="dicon">${deviceIcon(w.deviceType)}</div>
                    <div class="who">
                      <div class="host">${escapeHtml(w.hostname || w.deviceType || 'worker')}</div>
                      <div class="ip">${escapeHtml(w.ip)}</div>
                    </div>
                    <span class="pill">${w.status}</span>
                  </div>
                  <div class="stats">
                    <div class="s"><div class="l">Speed</div><div class="v">${rate(w.hps)}</div></div>
                    <div class="s"><div class="l">Chunk</div><div class="v">${w.activeChunkId >= 0 ? '#' + w.activeChunkId : 'idle'}</div></div>
                    <div class="s"><div class="l">Candidates</div><div class="v">${fmt(w.candidates)}</div></div>
                  </div>
                  <div class="bar"><div style="width:${Math.max(2, 100 * w.hps / maxH)}%"></div></div>
                </div>`).join('');
              requestAnimationFrame(() => drawWires(workers));
            }

            function drawWires(workers) {
              const svg = $('wires'), host = $('cluster');
              const W = host.clientWidth, H = host.clientHeight;
              svg.setAttribute('viewBox', `0 0 ${W} ${H}`);
              const cx = host.querySelector('.coordinator');
              const nodes = [...host.querySelectorAll('.node')];
              if (!cx || !nodes.length || W === 0) { svg.innerHTML = ''; return; }
              const cRect = cx.getBoundingClientRect(), hRect = host.getBoundingClientRect();
              const sx = cRect.left - hRect.left + cRect.width / 2;
              const sy = cRect.bottom - hRect.top;
              const lines = nodes.map(n => {
                const r = n.getBoundingClientRect();
                const alive = n.classList.contains('alive');
                const x = r.left - hRect.left + r.width / 2;
                const y = r.top - hRect.top;
                return `<path d="M ${sx} ${sy} C ${sx} ${sy + 30}, ${x} ${y - 30}, ${x} ${y}"
                        fill="none" stroke="${alive ? 'rgba(76,154,255,.45)' : 'rgba(255,93,93,.35)'}"
                        stroke-width="1.5" stroke-dasharray="5 7" class="wire ${alive ? 'on' : ''}"/>
                        <circle cx="${x}" cy="${y}" r="3" fill="${alive ? '#5ab0ff' : '#ff5d5d'}"/>`;
              }).join('');
              svg.innerHTML = lines;
            }

            function renderTable(workers) {
              $('workerHint').textContent = workers.length ? (workers.filter(w => w.status === 'alive').length + ' of ' + workers.length + ' alive') : '';
              const maxH = workers.length ? Math.max(1, ...workers.map(w => w.hps)) : 1;
              const rows = workers.map(w => `
                <tr class="${w.status}">
                  <td><span class="tdot"></span>${w.status}</td>
                  <td>${deviceIcon(w.deviceType)} ${escapeHtml(w.deviceType)}</td>
                  <td class="mono">${escapeHtml(w.ip)}</td>
                  <td>${escapeHtml(w.hostname)}</td>
                  <td class="mono">${w.threads}</td>
                  <td class="mono">${w.activeChunkId >= 0 ? '#' + w.activeChunkId : '<span class="dim">idle</span>'}</td>
                  <td class="mono">${fmt(w.candidates)}</td>
                  <td class="mono">${w.chunks}</td>
                  <td><span class="wbar"><span class="track"><div style="width:${Math.max(2, 100 * w.hps / maxH)}%"></div></span><span class="mono">${rate(w.hps)}</span></span></td>
                </tr>`).join('');
              $('workers').innerHTML = rows || '<tr><td colspan="9" class="dim">no workers connected</td></tr>';
            }

            function renderDonut(run) {
              const total = Math.max(1, run.chunksTotal);
              const done = run.chunksCompleted / total, assigned = run.chunksAssigned / total;
              $('segDone').setAttribute('stroke-dashoffset', DONUT_C * (1 - done));
              $('segAssigned').setAttribute('stroke-dashoffset', DONUT_C * (1 - assigned));
              $('segPending').setAttribute('stroke-dashoffset', DONUT_C * Math.max(0, 1 - done - assigned));
              $('donutNum').textContent = run.chunksCompleted;
              $('lgDone').textContent = run.chunksCompleted;
              $('lgAssigned').textContent = run.chunksAssigned;
              $('lgPending').textContent = run.chunksPending;
              $('chunkHint').textContent = run.chunksCompleted + ' / ' + run.chunksTotal + ' completed';
            }

            function drawSpark() {
              if (history.length < 2) return;
              const W = 600, H = 78;
              const t0 = history[0].t, t1 = history[history.length - 1].t;
              const span = Math.max(1, t1 - t0);
              const maxV = Math.max(1, ...history.map(p => p.hps)) * 1.15;
              const pts = history.map(p =>
                [ (p.t - t0) / span * W, H - (p.hps / maxV) * (H - 6) ]);
              const d = pts.map((p, i) => (i ? 'L' : 'M') + p[0].toFixed(1) + ' ' + p[1].toFixed(1)).join(' ');
              $('sparkLine').setAttribute('d', d);
              $('sparkArea').setAttribute('d', d + ` L ${W} ${H} L 0 ${H} Z`);
              $('sparkNow').textContent = rate(history[history.length - 1].hps);
            }

            window.addEventListener('resize', () => drawWires([]) /* redraw on next tick */);
            tick();
            setInterval(tick, 1000);
            </script>
            </body>
            </html>
            """;
}
