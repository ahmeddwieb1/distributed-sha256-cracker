# Distributed Password Cracker

A small Java 21 distributed system that brute-forces a five-character
lowercase-alphanumeric password by splitting the keyspace into chunks. A
coordinator hands chunks to one or more workers over TCP, workers search their
assigned ranges in parallel, and the coordinator verifies and records the
result.

The default target is the password `99999`, whose SHA-256 digest is:

```text
fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145
```

> This is an educational project. The protocol has no authentication or TLS.
> Run it only on a trusted local network.

## Contents

- [How it works](#how-it-works)
- [Project layout](#project-layout)
- [Requirements](#requirements)
- [Build](#build)
- [Run locally](#run-locally)
- [Run on two laptops over LAN](#run-on-two-laptops-over-lan)
- [Configuration](#configuration)
- [Live monitoring dashboard (bonus A)](#live-monitoring-dashboard-bonus-a)
- [Mobile device integration (bonus B)](#mobile-device-integration-bonus-b)
- [Protocol](#protocol)
- [Global cancellation (≤ 1 s)](#global-cancellation--1-s)
- [Chunk lifecycle and leases](#chunk-lifecycle-and-leases)
- [Fault tolerance (heartbeats + leases)](#fault-tolerance-heartbeats--leases)
- [Verification checklist](#verification-checklist)
- [Code review findings](#code-review-findings)
- [Troubleshooting](#troubleshooting)

## How it works

1. The coordinator reads the run definition from its `Config` constants
   (target hash, charset a-z0-9, length L=5 — edit the constants at the
   top of `Main.java`) → keyspace `N^L`, e.g. `36^5 = 60,466,176` candidates.
2. `ChunkManager` splits the keyspace into chunks. With the current
   defaults this produces exactly **30 chunks** of 2,015,540 candidates
   each.
3. A worker connects, sends `REGISTER` (hostname, threads, device label),
   and receives a `workerId` **plus the run definition** (target hash,
   charset, length) — the coordinator is the single source of truth, so a
   worker binary is identical for every test vector.
4. The worker repeatedly sends `REQUEST_CHUNK`.
5. The coordinator assigns a `PENDING` chunk with a lease and a generation
   number, or replies `WAIT`, `DONE`, or `ABORT`.
6. The worker searches the range using a fixed thread pool and sends
   `CHUNK_RESULT`.
7. The coordinator validates the worker, chunk, generation, and password hash,
   marks the chunk `COMPLETED`, records the password if found, and sends
   `RESULT_ACK`.
8. If a worker disappears, its heartbeats stop (or its lease expires) and the
   chunk is requeued (see [Fault tolerance](#fault-tolerance-heartbeats--leases)).

The password `99999` is the last candidate in the keyspace, so a single worker
processes all 30 chunks before finding it.

## Project layout

```text
src/main/java/
├── Main.java                     # coordinator entry point
├── common/
│   ├── Chunk.java                # chunk state, lease, generation fencing
│   ├── ChunkAssignment.java      # chunk + lease sent to a worker
│   ├── ChunkLease.java           # worker, generation, expiry
│   ├── ChunkStatus.java          # PENDING / ASSIGNED / COMPLETED / CANCELLED
│   ├── Config.java               # run definition (target, charset, length) + test vectors
│   ├── Message.java              # JSON protocol envelope
│   └── MessageType.java          # protocol message types
├── coordinator/
│   ├── ChunkManager.java         # chunk list, assignment, requeue, completion
│   ├── ClientHandler.java        # one TCP connection / one worker
│   ├── CoordinatorServer.java    # ServerSocket, client pool, lease scheduler
│   ├── CoordinatorState.java     # global found-password state
│   ├── WorkerInfo.java           # worker metadata
│   └── WorkerRegistry.java       # registered workers
├── hashing/
│   ├── HashingService.java       # SHA-256 helpers
│   └── PasswordGenerator.java    # keyspace / index-to-password conversion
└── worker/
    ├── HashCracker.java          # searches one index range
    ├── Worker.java               # fixed thread pool for chunk processing
    └── WorkerClient.java         # worker entry point / TCP client
```

Additional files:

- `pom.xml` — Maven build, Java 21, Jackson 2.17.2
- `dist/ds-cracker.jar` — self-contained jar (gitignored build artifact)
- `dist/README-LAN-TEST.md` — two-laptop LAN test runbook
- `build.ps1` — Windows (PowerShell) twin of `./build.sh`
- `dist/usb/run-worker.ps1` — Windows worker launcher (twin of `run-worker.sh`)

## Requirements

- Java 21 (the compiled classes use class-file version 65)
- Maven 3.9+ if building from `pom.xml`
- Jackson 2.17.2 (`jackson-databind`, `jackson-core`,
  `jackson-annotations`)
- TCP port `5000` reachable between coordinator and workers

No database is used. All coordinator state is in memory.

## Build

### Maven

If Maven is installed:

```bash
mvn -q clean compile
mvn -q dependency:copy-dependencies -DoutputDirectory=target/dependency
```

Run with the compiled classes and dependency directory:

```bash
# Linux / macOS
java -cp "target/classes:target/dependency/*" Main
java -cp "target/classes:target/dependency/*" worker.WorkerClient 127.0.0.1 5000
```

```powershell
# Windows PowerShell
java -cp "target\classes;target\dependency\*" Main
java -cp "target\classes;target\dependency\*" worker.WorkerClient 127.0.0.1 5000
```

### Self-contained jar (`./build.sh` — recommended)

One command after any source change: compiles `src/main/java`, rebuilds
`dist/ds-cracker.jar` (classes + Jackson), and — when the Ventoy USB is
mounted — re-copies the jar into `/media/dwieb/Ventoy/ds-worker/` with an
md5 check, so the USB worker bundle can never silently hold a stale build.

```bash
./build.sh
```

Then run:

```bash
java -cp dist/ds-cracker.jar Main [target]
java -cp dist/ds-cracker.jar worker.WorkerClient 127.0.0.1 5000
```

`dist/` is gitignored. If the jar is missing, just run `./build.sh`
(needs the three Jackson 2.17.2 jars under
`~/.m2/repository/com/fasterxml/jackson/core`, fetched once via Maven/IntelliJ).

`Main` is in the default package, so run the jar with `-cp`; `java -jar` cannot
select it.

### Windows build (`build.ps1`)

`build.sh` is POSIX/bash; `build.ps1` is its Windows twin — same steps
(compile with `javac`, stage classes + the three Jackson jars, `jar --create`,
optional md5-verified bundle sync via `$UsbDir`). On a Windows machine with the
project source and a JDK 21 on PATH:

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

Requirements (one-time): the three Jackson 2.17.2 jars under
`%USERPROFILE%\.m2\repository\com\fasterxml\jackson\core` (let Maven or
IntelliJ resolve the dependencies once). To enable the same md5 bundle sync
`build.sh` does for the USB stick, set `$UsbDir = "D:\Ventoy\ds-worker"`
near the top of the script.

> In practice you usually **build once on Linux** with `./build.sh` and copy
> the jar to every worker (USB stick, `scp`, share). The build tooling is
> platform-specific, but the jar is a plain classpath artifact: identical
> `java -cp` commands on Linux, Windows, macOS, and Termux.

### Windows worker (`dist/usb/run-worker.ps1`)

Twin of `dist/usb/run-worker.sh` — the **bundled-JDK trick works on Windows
too**. A "bundled JDK" is just a folder containing `bin\java(.exe)`; on Linux
`run-worker.sh` extracts one from a `.tar.gz`, on Windows `run-worker.ps1`
extracts the portable **`.zip`** (e.g. `corretto-21.0.7-windows-x64.zip`) next
to the script on first run. No installer, no admin, no PATH change. Copy the
USB `ds-worker` folder to the machine, then (PowerShell, from that folder):

```powershell
.\run-worker.ps1 <coordinator-ip> 5000                 # all cores
.\run-worker.ps1 <coordinator-ip> 5000 8 LAPTOP-B      # 8 threads, label
```

Lookup order: bundled JDK next to the script → auto-extract the bundled zip →
fall back to any `java` on PATH. It TCP-probes the coordinator first (the `nc`
check), then runs `java -cp ds-cracker.jar worker.WorkerClient …`. If you want
to add the Windows JDK to the USB, drop an Amazon Corretto *portable zip*
(`corretto-21.0.7-windows-x64.zip`) into the `ds-worker` folder (Linux uses the
`.tar.gz`; both come from the same Corretto download page).

### IntelliJ IDEA

Open the project, make sure the project SDK is Java 21, then run:

- `Main` for the coordinator; optional program argument = the target
  (a vector name like `99999`, or a 64-char SHA-256 hex). With no argument
  the `TARGET_HEX` constant in `Main.java` is used.
- `worker.WorkerClient` for the worker, with program arguments
  `<coordinator-ip> 5000 [<threads>] [<device-label>]`

## Run locally

Terminal 1 — coordinator:

```bash
java -cp dist/ds-cracker.jar Main
# or override the compiled default target without rebuilding:
java -cp dist/ds-cracker.jar Main aaaaa
java -cp dist/ds-cracker.jar Main fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145
```

Expected startup:

```text
Target hash: fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145
Total combinations: 60466176
Chunk size: 2015540
Total chunks: 30
Coordinator listening on port 5000
[Coordinator] Monitoring dashboard: http://0.0.0.0:5001
```

Terminal 2 — worker:

```bash
java -cp dist/ds-cracker.jar worker.WorkerClient 127.0.0.1 5000 4 LAPTOP
```

Expected worker flow:

```text
Using 4 hashing thread(s)
Connected to Coordinator: 127.0.0.1:5000
Registered worker: <uuid>
Run: target=<64-hex> charset=<alphabet> length=5 keyspace=60466176
Worker <uuid> initialized with 4 threads
Assigned chunk 0 | range [0, 2015540) | generation=1
Chunk 0 processed in ... ms | found=false
Chunk 0 accepted. Total processed: 1
...
Password found: 99999
```

Expected coordinator flow:

```text
New connection: /127.0.0.1:<port>
[...] Received: REGISTER | Request ID: ...
[Coordinator] Registered worker: <uuid> (<local-hostname>), threads: <N>
[...] Received: REQUEST_CHUNK | Request ID: ...
[Coordinator] Assigned chunk 0 to worker <uuid> | generation=1
[...] Received: CHUNK_RESULT | Request ID: ...
[Coordinator] Completed chunk 0 from worker <uuid> | found=false
...
[Coordinator] Target password found: 99999
```

`Main` also prints `Final password: ...`, but only after `server.start()`
returns during shutdown. The immediate result is the
`[Coordinator] Target password found: 99999` line from `ClientHandler`.

## Run on two laptops over LAN

Full commands, firewall rules, expected logs, and a troubleshooting order are
in [`dist/README-LAN-TEST.md`](dist/README-LAN-TEST.md).

Short version:

On Laptop A (coordinator) — pass the target here; the worker picks it up:

```bash
hostname -I                 # use the Wi-Fi/LAN IPv4 address
sudo ufw allow 5000/tcp     # if ufw is active
java -cp dist/ds-cracker.jar Main 99999
```

On Laptop B (worker) — if it has no Java, the USB bundle
(`/media/<user>/Ventoy/ds-worker/` on the Ventoy stick; see
`dist/usb/README-USB.md`) bundles a JDK and a run script:

```bash
cd /media/<user>/Ventoy/ds-worker
./run-worker.sh <laptop-A-ip> 5000            # bundled JDK, no install
# or, if Java 21 is installed:
java -cp ds-cracker.jar worker.WorkerClient <laptop-A-ip> 5000 4 LAPTOP
# Windows worker laptop (PowerShell, Java 21 installed):
java -cp ds-cracker.jar worker.WorkerClient <laptop-A-ip> 5000 8 LAPTOP-B
# or use the bundled launcher script (dist/usb/run-worker.ps1):
.\run-worker.ps1 <laptop-A-ip> 5000 8 LAPTOP-B
```

Use the real Wi-Fi/LAN IP, not `127.0.0.1`, a Docker bridge IP (`172.x`), or a
minikube IP (`192.168.49.x`).

#### Scaling to many workers

The coordinator is client–server by design: it accepts unlimited connections
(CoordinatorServer:172-194), one handler thread per connection, and hands out
pull-based `REQUEST_CHUNK` work. **Adding workers changes nothing in the code
or the build** — just start another worker on every extra machine, all
pointing at the coordinator's IP:

```bash
# worker 1
java -cp ds-cracker.jar worker.WorkerClient 192.168.1.17 5000 4 "LAPTOP-B"
# worker 2 (any other machine, same jar, any time — even mid-run)
java -cp ds-cracker.jar worker.WorkerClient 192.168.1.17 5000 8 "LAPTOP-C"
```

Notes:

- With the default 30 chunks, up to 30 workers work in parallel; extras
  alternate between work and `WAIT`+sleep(500) (WorkerClient:450-455).
- Watch the whole cluster live at `http://<coordinator-ip>:5001` (bonus A).
- Only one `Main` may run (port 5000): `ss -ltnp | grep :5000` + `kill <pid>`
  if you hit `BindException`.
- `kill -9` any worker mid-run to demo fault tolerance: within ~7 s it is
  declared dead and its exact chunk is requeued to a surviving worker.

## Configuration

The run definition (target hash, charset, length L — PDF: "the coordinator
accepts a target hash, char set, and a password length L as inputs") lives in
the constants at the top of `Main.java`, backed by `common/Config.java` which
holds the standard test vectors. The coordinator sends the config to every
worker in `REGISTER_ACK`; **workers carry no target of their own** — they are
stateless and take the target from the coordinator at registration.

**Switching targets needs no rebuild at all.** The target is an optional
first argument to `Main`:

```bash
java -cp dist/ds-cracker.jar Main aaaaa      # named vector
java -cp dist/ds-cracker.jar Main 99999      # named vector (the last keyspace index)
java -cp dist/ds-cracker.jar Main fd5f56...  # any 64-char SHA-256 hex
# compute one for a new secret with:  echo -n <password> | sha256sum
```

With no argument, the compiled `TARGET_HEX` default is used (and any
overridden target is printed with a `(from command line)` marker at startup,
so a mismatched/stale run is visible at a glance). The worker on the other
laptop always runs exactly what the coordinator currently has — nothing on the
worker side ever needs to change.

| Setting | Location | Default | Notes |
|---|---|---|---|
| target hash | `Main` arg 1, else `TARGET_HEX` constant | `fd5f...6145` (`99999`) | Vector name (`aaaaa`, `z9x2a`, `99999`, `imcq6`, `not-found`) or raw 64-char hex; forwarded to workers in `REGISTER_ACK` |
| password length L | `Main.java` `PASSWORD_LENGTH` | `5` | keyspace = N^L; the live stress test uses L=6 |
| charset | `Main.java` `CHARSET` | `a-z0-9` | 36 characters by default |
| `PORT` | `src/main/java/Main.java` | `5000` | Coordinator listen port |
| `MONITOR_PORT` | `coordinator/CoordinatorServer.java` | `5001` | Live web dashboard (bonus A); a busy port disables the dashboard, not the run |
| `LEASE_DURATION` | `Main.java` | `10_000` ms | Lease before a chunk is requeued if the worker is unresponsive |
| `TARGET_CHUNK_COUNT` | `Main.java` | `30` | Chunk size is rounded up (ceiling), producing exactly 30 chunks |
| `host`, `port` | `WorkerClient` args 1–2 | `127.0.0.1`, `5000` | Pass coordinator IP/port (same flags on every OS) |
| `threadCount` | `WorkerClient` arg 3 | all cores (`availableProcessors()`) | Hashing threads, e.g. `worker.WorkerClient <ip> <port> 4` |
| `deviceType` | `WorkerClient` arg 4 | `LAPTOP` | Free-form label shown in coordinator logs + run summary (e.g. `DESKTOP`, `PHONE`); `PHONE`/`TABLET`/`MOBILE` ⇒ treated as a mobile worker (bonus B) |
| `mobile` | `WorkerClient` arg 5 | `false` | `true` ⇒ register as low-capability; the coordinator gives 1/5-size chunks (bonus B, dynamic chunk sizing) |
| `MOBILE_SHRINK_FACTOR` | `coordinator/ChunkManager.java` | `5` | Mobile chunk size = normal chunk size ÷ this |
| `LEASE_CHECK_INTERVAL_MS` | `CoordinatorServer.java` | `20` ms | Lease scheduler period |
| `CONNECT_TIMEOUT_MS` | `worker/WorkerClient.java` | `5_000` ms | TCP connect timeout for the worker |
| `READ_TIMEOUT_MS` | `worker/WorkerClient.java` | `15_000` ms | Cap on how long the worker waits for one coordinator reply; with the dedicated reader thread this is only a last-resort timeout (a dead coordinator also surfaces as EOF) |

To change the target password, edit `TARGET_HEX` in `Main.java`. The standard
test vectors from the project sheet (L=5, charset a-z0-9) are ready to paste
in `Config.java`:

| Vector | Target SHA-256 | Expected |
|---|---|---|
| `aaaaa` | `ed968e840d10d2d313a870bc131a4e2c311d7ad09bdf32b3418147221f51a6e2` | index 0, found immediately |
| `z9x2a` | `4bb69746315810346f5e4262a0c4e3bc5ee6e609625c9afee2b32b9e06fbd75f` | medium run |
| `99999` | `fd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb4819186145` | last index N^L-1 |
| exhaust | 64 zeros | NOT FOUND, clean shutdown |

The coordinator rejects a reported password that does not re-hash to its own
target, so a wrong candidate can never "win".

The only reason to run `./build.sh` is that you changed *code* (not the
target) — it re-compiles, rebuilds the jar, and syncs the USB bundle.

## Live monitoring dashboard (bonus A)

The coordinator also runs a **read-only web dashboard** on port
`5001` (`MonitorServer`, JDK's own `com.sun.net.httpserver` — no extra
dependency). Start `Main` and open:

```text
http://127.0.0.1:5001          (same machine)
http://<coordinator-ip>:5001   (other devices on the LAN)
```

The page refreshes itself every second from `GET /stats` (plain JSON +
fetch, no framework) and shows:

- **Run strip** — target, elapsed time, aggregate throughput (H/s of
  *accepted* work), keyspace % searched, chunks done/total, the found
  password once it appears.
- **Device table** — per worker: health (green `alive` / red `dead`,
  from the same heartbeat window as the dead-worker sweep), device
  label, IP, hostname, thread count, active chunk id (from the last
  HEARTBEAT), candidates + chunks accepted, and live H/s since join.

It is a pure observer: no state is mutated, so opening or closing the
browser (and the coordinator) never influences the run. If port 5001
is already taken, the coordinator logs it and runs without the
dashboard.

## Mobile device integration (bonus B)

A smartphone or tablet can join the cluster as a normal worker — it just
runs the same jar (Termux) or reports that it is low-capability when it
registers, and the coordinator **sizes its chunks to match**:

```bash
# on the phone (Termux) or any slow box:
java -cp ds-cracker.jar worker.WorkerClient <coordinator-ip> 5000 2 PHONE
java -cp ds-cracker.jar worker.WorkerClient <coordinator-ip> 5000 2 LAPTOP true   # explicit mobile flag
```

How it works:

- **Detection** — a worker is treated as mobile/low-capability if its
  REGISTER carries `"mobile": true` *or* its device label is
  `PHONE` / `TABLET` / `MOBILE` (so the bare `PHONE` label above is
  enough). No new message types are needed.
- **Dynamic chunk sizing** — regular chunks are ≈ `keyspace / 100`. For a
  mobile worker, `ChunkManager` carves the first pending chunk: the
  mobile worker gets a slice of only 1/5 of the normal chunk size (≈2%
  of the keyspace), while the remainder stays queued as a full-size
  chunk for the fast workers. The phone finishes its slice quickly, asks
  for the next one, and — because its chunks are small — it never holds
  up the cluster as a straggler. Only never-yet-leased (PENDING) chunks
  are resliced, so leases, generations, and fencing are untouched.
- **Straggler safety nets already in place** — the 10 s lease and the
  7 s heartbeat sweep still protect the run: if the phone drops Wi-Fi
  or the OS suspends it, its slice is requeued and a laptop takes over
  the exact same range, and a fresh REGISTER on reconnect simply gives
  the phone a new workerId and it rejoins.
- **Visible in the dashboard** — mobile workers show up in the bonus-A
  table like any other device, with their own (lower) H/s.

Try it: start the coordinator + one laptop worker + one `PHONE` worker on
`aaaaa`/`z9x2a`; the coordinator log shows `Registered worker: … [mobile -
small chunks]` and `split chunk N -> slice […] for worker + tail […] stays
queued`, and the run still ends `FOUND` exactly once.

## Protocol

Messages are newline-delimited JSON objects:

```json
{"type":"REQUEST_CHUNK","requestId":"<uuid>","payload":{"workerId":"<uuid>"}}
```

| Type | Direction | Purpose | Payload fields |
|---|---|---|---|
| `REGISTER` | worker → coordinator | Join the cluster | `hostname`, `threadCount`, `deviceType`, optional `mobile` (`true` ⇒ small chunks, bonus B; also implied by a `PHONE`/`TABLET` label) |
| `REGISTER_ACK` | coordinator → worker | Registration accepted + run definition | `workerId`, `targetHashHex`, `charset`, `passwordLength` |
| `REQUEST_CHUNK` | worker → coordinator | Ask for work | `workerId` |
| `CHUNK_ASSIGNMENT` | coordinator → worker | Assign a chunk | `workerId`, `chunkId`, `start`, `end`, `generation`, `expiresAt` |
| `WAIT` | coordinator → worker | No chunk currently available | `message`, `completedChunks`, `totalChunks` |
| `CHUNK_RESULT` | worker → coordinator | Submit a result | `workerId`, `chunkId`, `generation`, `found`, optional `password` |
| `RESULT_ACK` | coordinator → worker | Result accepted | `accepted`, `workerId`, `chunkId`, `found`, `passwordRecorded` |
| `ABORT` | coordinator → worker | Stop; password already found. Sent both **as a reply to `REQUEST_CHUNK`** and **as an unsolicited push** (broadcast to all workers when any of them finds the target) | `message` |
| `DONE` | coordinator → worker | All chunks completed | `message`, `completedChunks`, `totalChunks` |
| `ERROR` | coordinator → worker | Request rejected | `message` |
| `HEARTBEAT` | worker → coordinator | Liveness ping every 2 s (one-way, no response) | `workerId`, `chunkId` (-1 when idle), `generation` |

Every message must have a non-blank `requestId` and an object payload. The
coordinator echoes the request ID in its response, but the current worker does
not verify that the response ID matches its request.

## Global cancellation (≤ 1 s)

The project requires that when one device finds the target, every other device
**stops computing and exits cleanly within 1 second**. The mechanism:

1. **The worker never blocks on "work" while its transport is blind.**
   `WorkerClient` runs a dedicated socket-reader thread. While a chunk is
   being hashed, the main thread is inside its thread pool, not on the socket —
   so only this reader can learn the run is over.
2. **The coordinator actively tells everyone, not just the next asker.**
   As soon as the found result is verified, `finishRun()` calls
   `CoordinatorServer.broadcastAbort()`, which pushes an `ABORT` to every
   connected worker (writes are serialized per connection, so pushes never
   interleave with normal responses). The subsequent server `close()` severs
   the sockets — a worker that misses the push still sees an EOF, which the
   reader thread treats the same as `ABORT`.
3. **Cancellation is cooperative and per-iteration.** On `ABORT`/EOF the
   reader thread sets the flag consumed by the hash loop
   (`HashCracker.searchRange` checks it every candidate). All thread-pool
   tasks stop after their current hash (microseconds), `processChunk`
   returns, the now-pointless `CHUNK_RESULT` is skipped, and the worker
   exits with its normal summary.
4. **Timing evidence** is logged by both sides: the coordinator prints
   `Target password found: …` and each worker prints
   `Global cancellation signal (ABORT) at t+… ms` plus
   `Total execution time: … ms`, so the gap between the two is measurable
   directly from the logs (it is well under 1 s; see the verification numbers
   below).

Verified (single machine, 3 workers × 1 thread, `z9x2a` found mid-run on
worker W2 while the other workers were hashing the middle of a ~1.8 s
chunk; all times relative to the coordinator's `Target password found`):

| Moment | W1 (cancelled) | W2 (found) | W3 (cancelled) |
|---|---|---|---|
| Cancellation signal received | +44 ms | +35 ms | +60 ms |
| In-flight chunk stopped | +49 ms | — | +64 ms |
| Worker finished (exit 0) | +57 ms | +97 ms | +70 ms |

## Chunk lifecycle and leases

```text
PENDING --assign(worker, lease)--> ASSIGNED --complete(worker, generation)--> COMPLETED
   ^                                  |
   +---------- lease expires ---------+
```

- `assign()` increments the chunk generation and sets an expiry time.
- A result is accepted only if the chunk is still `ASSIGNED`, the worker ID
  matches, and the generation matches.
- When a lease expires, `requeueExpiredChunks()` moves the chunk back to
  `PENDING`; a later assignment gets a higher generation.
- Generation fencing prevents a slow worker's stale result from overwriting a
  newer assignment.
- A result submitted after the lease has expired but before the chunk is
  requeued is still accepted; once the chunk is requeued or reassigned, the
  status/worker/generation checks reject the stale result.

## Fault tolerance (heartbeats + leases)

The cluster must survive a worker that crashes, closes its lid, or loses Wi-Fi
mid-run (PDF Requirement 2). Two independent mechanisms reclaim the dead
worker's work:

- **Heartbeats (fast, explicit liveness).** Each worker sends a one-way
  `HEARTBEAT` every 2 s on its own daemon thread (it keeps sending while the
  main thread is inside `processChunk`). The ping carries the chunk the worker
  is hashing, and the coordinator answers with nothing. The coordinator's
  lease scheduler also sweeps liveness on the same 20 ms tick: a worker with
  no heartbeat for 7 s (3+ missed pings) is logged as
  `Worker … declared dead: no heartbeat for … ms` and its exact chunk is
  requeued to `PENDING` immediately via `ChunkManager.requeueWorkerChunks()`,
  so a surviving device picks up the same range within ~7 s.
- **Leases (backstop).** Every assignment carries a 10 s lease; the same
  scheduler requeues chunks whose lease expired, covering the window before
  the first heartbeat arrives and any case heartbeats miss.

Both paths go through the same chunk state machine, and re-assignment bumps the
generation, so a zombie worker that resurfaces with a late result is still
fenced out (`Invalid chunk lease` rejection).

## Verification checklist

Use this for local or two-laptop testing:

- [ ] Coordinator prints `Total chunks: 30` and listens on port 5000.
- [ ] Worker prints `Connected to Coordinator`.
- [ ] Worker prints `Registered worker: <uuid>`.
- [ ] Coordinator logs `Registered worker: <uuid> (...)`.
- [ ] Coordinator logs `Assigned chunk ... generation=1`.
- [ ] Worker logs the matching chunk range and generation.
- [ ] Worker logs `Chunk ... accepted. Total processed: ...` only after
      `RESULT_ACK`.
- [ ] Coordinator logs `Completed chunk ...`.
- [ ] Final chunk reports `found=true`.
- [ ] Coordinator logs `Target password found: 99999`.
- [ ] Worker logs `Password found: 99999`.
- [ ] Non-finding workers log `Global cancellation signal (ABORT) at t+… ms`
      and `Cancelled chunk … dropped (run ended); exiting`.
- [ ] Every worker's `Worker finished.` appears within 1 s of the
      coordinator's `Target password found` line (timestamps in the logs).
- [ ] Coordinator keeps receiving `Received: HEARTBEAT` from healthy workers
      (every ~2 s).
- [ ] Crash test: `kill -9` a worker mid-run → coordinator logs
      `Worker … declared dead: no heartbeat for … ms` and
      `Requeued chunk … from dead worker …` within ~7 s, and the surviving
      worker completes the reclaimed chunk; the run still ends `FOUND`.
- [ ] Dashboard (bonus A): `http://127.0.0.1:5001` shows the connected
      devices with their status, per-device and aggregate H/s, and the
      keyspace %; it updates live while the run is in flight.
- [ ] Mobile worker (bonus B): `worker.WorkerClient <ip> 5000 2 PHONE`
      logs `Registered worker: … [mobile - small chunks]`; the coordinator
      logs `split chunk N -> slice […] + tail […]` and the phone receives
      a range ≈ 1/5 of a normal chunk; the run still ends `FOUND`.

## Code review findings

A full code review was performed. The issues below were found and **fixed in
this codebase**:

| Severity | Location | Finding | Fix applied |
|---|---|---|---|
| High (liveness) | `Main.java`, `Chunk.java` | `LEASE_DURATION` had been changed to `30_00L` (3 s) by mistake, and a chunk (~2M candidates) easily takes longer than that. The scheduler requeued chunks while workers were still hashing, and the late results were rejected, killing the single-worker run. | Lease set to `10_000L` (10 s). `Chunk.complete()` no longer rejects a result merely because the lease deadline has passed; status/worker/generation checks still reject genuinely stale (requeued/reassigned) results. |
| Medium | `ClientHandler.handleChunkRequest()` | Chunk-assignment responses were written to the socket while holding the global `coordinatorState` monitor; a stalled client could block all other workers. | The response is built under the lock and sent after it is released. |
| Medium | `Main.java` + `WorkerClient.java` | The target hash was duplicated in two files; changing only one side silently caused `Reported password does not match`. | The target, charset and length are now defined once in `Main.java`/`common/Config.java`, and the coordinator sends the config to every worker in `REGISTER_ACK` — the worker carries no per-run data, so a mismatch is impossible by construction. |
| Medium | `WorkerClient` | `new Socket(host, port)` had no connect timeout; a wrong IP or dropped packets hung for minutes. | Connect with a 5 s timeout (`CONNECT_TIMEOUT_MS`). |
| Low | `Main.computeChunkSize` (floor division) | `totalCombinations / 30` produced 31 chunks, not 30. | `Math.ceilDiv(...)` now produces exactly 30 chunks of 2,015,540. |
| Low | `CoordinatorServer` | `LEASE_CHECK_INTERVAL` had no unit in its name, easy to misread as seconds. | Renamed to `LEASE_CHECK_INTERVAL_MS` (20 ms, unchanged behavior). |
| Low | `WorkerClient` registration | Every worker registered as `"worker-01"`, making multi-laptop logs ambiguous. | Workers now register with their local hostname. |
| Low | `ClientHandler` DONE check | `cancel()` is unused, but if a chunk ever became `CANCELLED`, the DONE condition could never be met and workers would receive `WAIT` forever. | Added `getFinishedChunks()` counting `COMPLETED` + `CANCELLED`; the DONE check uses it. |
| Low | `WorkerClient` | No socket read timeout; a half-open connection could hang indefinitely. | `socket.setSoTimeout(READ_TIMEOUT_MS)` (120 s) so a dead coordinator surfaces as an error. |
| Low | `ClientHandler` run loop | Malformed JSON was logged but no `ERROR` response was sent; a well-behaved client would wait forever. | The coordinator now replies with `ERROR` for invalid messages. |
| Info/Cosmetic | Various | Typo `gereration` in `ChunkManager`, typo `encypt` in `HashingService`, static method called via an instance in `PasswordGenerator`, unused imports in `HashCracker`/`ChunkAssignment`, stale TODO comments. | All cleaned up. |

Known limitations (intentionally not changed):

- No authentication or TLS: any host that can reach port 5000 can register and
  submit results. Keep it on a trusted LAN.
- No automated tests; verification is the manual checklist above.
- The worker does not renew the lease while hashing (the heartbeat is
  liveness detection, not a lease renewal). A chunk must therefore finish
  inside one lease (default 10 s); for much larger keyspaces use smaller
  chunks or a longer `LEASE_DURATION`.

## Troubleshooting

### `BindException: Address already in use`

Another coordinator is already using port 5000. Stop it:

```bash
ss -ltnp | grep :5000
kill <pid>
```

On macOS, AirPlay Receiver also uses port 5000; disable it or use another port.

### Worker cannot connect

Check in this order:

1. Both laptops are on the same subnet and can `ping` each other.
2. The coordinator listens on all interfaces: `ss -ltn | grep :5000` should show
   `*:5000`, not `127.0.0.1:5000`.
3. The coordinator firewall allows TCP 5000:
   - ufw: `sudo ufw allow 5000/tcp`
   - firewalld: `sudo firewall-cmd --add-port=5000/tcp --permanent && sudo firewall-cmd --reload`
4. VPNs are disconnected.
5. The Wi-Fi router is not using client/AP isolation. Guest networks often
   isolate clients; use a phone hotspot or a normal home router.
6. The worker uses the coordinator's real LAN IP, not `127.0.0.1` or a
   Docker/minikube address.

### `UnsupportedClassVersionError`

The worker is running an older JDK. Install Java 21, or rebuild the project for
the worker's Java version.

### `ClassNotFoundException: com.fasterxml.jackson...`

Use the self-contained `dist/ds-cracker.jar`, or include the Jackson jars on the
classpath. A bare `target/classes` directory is not enough.

### `Reported password does not match`

The worker's SHA-256 of the reported candidate does not equal the
coordinator's target. Since the target now travels in `REGISTER_ACK`, this
should be impossible with a current build on both sides; if it still appears,
rebuild the jar and make sure the worker prints the `Run: target=...` line in
its startup log that matches the coordinator's `Target hash:` line.

### `Invalid chunk lease`

The chunk was requeued while the worker was still hashing (slow worker, or an
outdated build with a 3-second lease). Make sure both laptops run the current
build (lease is now 10 s per chunk). If a chunk still takes longer, increase
`LEASE_DURATION` in `Main.java` (for example `30_000L`), rebuild the jar, and
restart both sides.

### Coordinator disconnects after a worker exits

This is expected when a worker closes its socket. The coordinator removes the
worker and requeues any uncompleted chunks after their leases expire.
