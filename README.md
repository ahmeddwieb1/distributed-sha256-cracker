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
- [Protocol](#protocol)
- [Chunk lifecycle and leases](#chunk-lifecycle-and-leases)
- [Verification checklist](#verification-checklist)
- [Code review findings](#code-review-findings)
- [Troubleshooting](#troubleshooting)

## How it works

1. The coordinator builds the keyspace from `PasswordGenerator`:
   - charset `abcdefghijklmnopqrstuvwxyz0123456789`
   - password length `5`
   - total combinations `60,466,176`
2. `ChunkManager` splits the keyspace into chunks. With the current settings
   this produces exactly **30 chunks** of 2,015,540 candidates each.
3. A worker connects, sends `REGISTER`, and receives a `workerId`.
4. The worker repeatedly sends `REQUEST_CHUNK`.
5. The coordinator assigns a `PENDING` chunk with a lease and a generation
   number, or replies `WAIT`, `DONE`, or `ABORT`.
6. The worker searches the range using a fixed thread pool and sends
   `CHUNK_RESULT`.
7. The coordinator validates the worker, chunk, generation, and password hash,
   marks the chunk `COMPLETED`, records the password if found, and sends
   `RESULT_ACK`.
8. If a worker disappears, its lease expires and the chunk is requeued.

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
│   ├── Config.java               # shared constants (target hash)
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

### Prebuilt self-contained jar

`dist/ds-cracker.jar` contains the compiled classes and Jackson, so it needs
only Java 21:

```bash
java -cp dist/ds-cracker.jar Main
java -cp dist/ds-cracker.jar worker.WorkerClient 127.0.0.1 5000
```

`dist/` is gitignored. If the jar is missing, rebuild it from `target/classes`
and the Jackson jars, or use the Maven classpath above.

To rebuild the self-contained jar after `mvn compile`:

```bash
PROJECT="$PWD"
rm -rf /tmp/ds-fatjar && mkdir -p /tmp/ds-fatjar
cp -r target/classes/* /tmp/ds-fatjar/
cd /tmp/ds-fatjar
unzip -qo ~/.m2/repository/com/fasterxml/jackson/core/jackson-databind/2.17.2/jackson-databind-2.17.2.jar
unzip -qo ~/.m2/repository/com/fasterxml/jackson/core/jackson-core/2.17.2/jackson-core-2.17.2.jar
unzip -qo ~/.m2/repository/com/fasterxml/jackson/core/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar
rm -f META-INF/MANIFEST.MF
jar --create --file "$PROJECT/dist/ds-cracker.jar" -C /tmp/ds-fatjar .
```

`Main` is in the default package, so run the jar with `-cp`; `java -jar` cannot
select it.

### IntelliJ IDEA

Open the project, make sure the project SDK is Java 21, then run:

- `Main` for the coordinator
- `worker.WorkerClient` for the worker, with program arguments
  `<coordinator-ip> 5000`

## Run locally

Terminal 1 — coordinator:

```bash
java -cp dist/ds-cracker.jar Main
```

Expected startup:

```text
Total combinations: 60466176
Chunk size: 2015540
Total chunks: 30
Coordinator listening on port 5000
```

Terminal 2 — worker:

```bash
java -cp dist/ds-cracker.jar worker.WorkerClient 127.0.0.1 5000
```

Expected worker flow:

```text
Using <N> hashing thread(s)
Connected to Coordinator: 127.0.0.1:5000
Registered worker: <uuid>
Worker <uuid> initialized with <N> threads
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

On Laptop A (coordinator):

```bash
hostname -I                 # use the Wi-Fi/LAN IPv4 address
sudo ufw allow 5000/tcp     # if ufw is active
java -cp dist/ds-cracker.jar Main
```

On Laptop B (worker):

```bash
java -version               # must be Java 21
nc -vz <laptop-A-ip> 5000   # or Test-NetConnection on Windows
java -cp ds-cracker.jar worker.WorkerClient <laptop-A-ip> 5000
```

Use the real Wi-Fi/LAN IP, not `127.0.0.1`, a Docker bridge IP (`172.x`), or a
minikube IP (`192.168.49.x`).

## Configuration

Most settings are compile-time constants.

| Setting | Location | Default | Notes |
|---|---|---|---|
| `PORT` | `src/main/java/Main.java` | `5000` | Coordinator listen port |
| `TARGET_HEX` | `common/Config.java` | `fd5f...6145` (`99999`) | Single shared constant used by coordinator and worker |
| `LEASE_DURATION` | `Main.java` | `10_000` ms | Lease before a chunk is requeued if the worker is unresponsive |
| `TARGET_CHUNK_COUNT` | `Main.java` | `30` | Chunk size is rounded up (ceiling), producing exactly 30 chunks |
| `threadCount` | `WorkerClient` 3rd argument | all cores (`availableProcessors()`) | Hashing threads, e.g. `worker.WorkerClient <ip> <port> 4` |
| `host`, `port` | `WorkerClient` arguments | `127.0.0.1`, `5000` | Pass coordinator IP/port |
| `LEASE_CHECK_INTERVAL_MS` | `CoordinatorServer.java` | `20` ms | Lease scheduler period |
| `CONNECT_TIMEOUT_MS` | `worker/WorkerClient.java` | `5_000` ms | TCP connect timeout for the worker |
| `READ_TIMEOUT_MS` | `worker/WorkerClient.java` | `120_000` ms | Socket read timeout for the worker |
| `CHARSET` | `PasswordGenerator.java` | `a-z0-9` | 36 characters |
| `PASSWORD_LENGTH` | `PasswordGenerator.java` | `5` | Keyspace size `36^5` |

To change the target password, compute its SHA-256 hex digest and update
`Config.TARGET_HEX`. The coordinator rejects a reported password that does not
match its own target hash.

## Protocol

Messages are newline-delimited JSON objects:

```json
{"type":"REQUEST_CHUNK","requestId":"<uuid>","payload":{"workerId":"<uuid>"}}
```

| Type | Direction | Purpose | Payload fields |
|---|---|---|---|
| `REGISTER` | worker → coordinator | Join the cluster | `hostname`, `threadCount`, optional `deviceType` |
| `REGISTER_ACK` | coordinator → worker | Registration accepted | `workerId` |
| `REQUEST_CHUNK` | worker → coordinator | Ask for work | `workerId` |
| `CHUNK_ASSIGNMENT` | coordinator → worker | Assign a chunk | `workerId`, `chunkId`, `start`, `end`, `generation`, `expiresAt` |
| `WAIT` | coordinator → worker | No chunk currently available | `message`, `completedChunks`, `totalChunks` |
| `CHUNK_RESULT` | worker → coordinator | Submit a result | `workerId`, `chunkId`, `generation`, `found`, optional `password` |
| `RESULT_ACK` | coordinator → worker | Result accepted | `accepted`, `workerId`, `chunkId`, `found`, `passwordRecorded` |
| `ABORT` | coordinator → worker | Stop; password already found | `message` |
| `DONE` | coordinator → worker | All chunks completed | `message`, `completedChunks`, `totalChunks` |
| `ERROR` | coordinator → worker | Request rejected | `message` |
| `HEARTBEAT` | — | Declared but not implemented | — |

Every message must have a non-blank `requestId` and an object payload. The
coordinator echoes the request ID in its response, but the current worker does
not verify that the response ID matches its request.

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

## Code review findings

A full code review was performed. The issues below were found and **fixed in
this codebase**:

| Severity | Location | Finding | Fix applied |
|---|---|---|---|
| High (liveness) | `Main.java`, `Chunk.java` | `LEASE_DURATION` had been changed to `30_00L` (3 s) by mistake, and a chunk (~2M candidates) easily takes longer than that. The scheduler requeued chunks while workers were still hashing, and the late results were rejected, killing the single-worker run. | Lease set to `10_000L` (10 s). `Chunk.complete()` no longer rejects a result merely because the lease deadline has passed; status/worker/generation checks still reject genuinely stale (requeued/reassigned) results. |
| Medium | `ClientHandler.handleChunkRequest()` | Chunk-assignment responses were written to the socket while holding the global `coordinatorState` monitor; a stalled client could block all other workers. | The response is built under the lock and sent after it is released. |
| Medium | `Main.java` + `WorkerClient.java` | The target hash was duplicated in two files; changing only one side silently caused `Reported password does not match`. | Moved to `common/Config.TARGET_HEX`, used by both sides. |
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
- The worker does not renew the lease while hashing; for larger keyspaces add
  heartbeats/lease renewal.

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

The coordinator and worker are running different builds or different
`TARGET_HEX` values. Use the same jar on both sides.

### `Invalid chunk lease`

The chunk was requeued while the worker was still hashing (slow worker, or an
outdated build with a 3-second lease). Make sure both laptops run the current
build (lease is now 10 s per chunk). If a chunk still takes longer, increase
`LEASE_DURATION` in `Main.java` (for example `30_000L`), rebuild the jar, and
restart both sides.

### Coordinator disconnects after a worker exits

This is expected when a worker closes its socket. The coordinator removes the
worker and requeues any uncompleted chunks after their leases expire.
