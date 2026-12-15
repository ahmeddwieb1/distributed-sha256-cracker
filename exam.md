# Advanced Java Exam Preparation — Distributed SHA-256 Password Cracker

> Prepared from the **actual source code** in this repository. Every claim below cites an exact file, class, field, or method. If the professor points to a line, you can answer from what is written here.

---

# PHASE 1 — Complete Project Inventory & Architecture Map

## 1.1 The 22 Java Source Files (complete, verified by inspection)

```
src/main/java/
├── Main.java                     (default package — coordinator entry point)
├── common/
│   ├── Message.java              (JSON wire-protocol envelope, Jackson)
│   ├── MessageType.java          (enum — 11 protocol message types)
│   ├── Chunk.java                (mutable stateful work unit [start,end))
│   ├── ChunkStatus.java          (enum — PENDING/ASSIGNED/COMPLETED/CANCELLED)
│   ├── ChunkAssignment.java      (immutable work unit handed to a worker)
│   ├── ChunkLease.java           (immutable fencing token: workerId+generation+expiresAt)
│   └── Config.java               (final, immutable run definition; test vectors)
├── coordinator/
│   ├── CoordinatorServer.java    (TCP master node, accept loop, pools, shutdown)
│   ├── ClientHandler.java        (Runnable — one thread per worker connection)
│   ├── ChunkManager.java         (synchronized chunk queue: assign/complete/requeue/cancel)
│   ├── WorkerRegistry.java       (ConcurrentHashMap of connected workers)
│   ├── WorkerInfo.java           (worker metadata + volatile heartbeat state)
│   ├── CoordinatorState.java     (lock-free one-shot outcome: AtomicReference CAS)
│   ├── RunOutcome.java           (record — terminal result of a run)
│   ├── RunStats.java             (per-worker stats: ConcurrentHashMap + atomics)
│   └── MonitorServer.java        (bonus: com.sun.net.httpserver dashboard)
├── worker/
│   ├── Worker.java               (fixed thread pool + CompletionService fan-out)
│   ├── HashCracker.java          (static, final, stateless hash loop)
│   └── WorkerClient.java         (TCP client + reader/heartbeat threads + main loop)
└── hashing/
    ├── HashingService.java       (static SHA-256 helpers, ThreadLocal<MessageDigest>)
    └── PasswordGenerator.java    (index ↔ password, base-N odometer; immutable)
```

## 1.2 Architecture in 60 seconds (what to say first)

- **Coordinator** = `Main` → `CoordinatorServer` (TCP server on port 5000). It splits the keyspace `N^L` into chunks (`ChunkManager`) and hands chunks out when workers ask.
- **Workers** = `WorkerClient.main()` → connects over TCP, registers, requests chunks, hashes them with a **local fixed thread pool** (`Worker`), and reports results.
- **Protocol** = one JSON object per line, sent over `BufferedReader`/`BufferWriter`; the envelope is `Message` (type + requestId + payload), types from the `MessageType` enum.
- **Parallelism** is at **two levels**: (1) many worker processes over the network; (2) inside each worker, `threadCount` hashing threads from `Executors.newFixedThreadPool` in `Worker.processChunk`.
- **Only external dependency: Jackson `jackson-databind`** (JSON). Everything else is Java Standard Library / Concurrency APIs.

## 1.3 Build & Language Level

From `pom.xml` (Maven):
- `<maven.compiler.source>21</maven.compiler.source>` / `target 21` → **Java 21**, so records, sealed types, pattern matching, `var` (Java 10+), `HexFormat` (Java 17), `Math.ceilDiv` (Java 18), text blocks are all legal — and the project actually uses them.
- Single dependency:
```xml
<groupId>com.fasterxml.jackson.core</groupId>
<artifactId>jackson-databind</artifactId>
<version>2.17.2</version>
```
  Jackson-databind transitively pulls `jackson-core` (tokenizer, `JsonProcessingException`) and `jackson-annotations`.

## 1.4 Object-creation map (who creates what)

| Object | Created in | Used by |
|---|---|---|
| `Config` | `Main.main` (`new Config(...)` line 45) | `CoordinatorServer`, forwarded to workers in REGISTER_ACK |
| `ChunkManager` | `Main.main` line 54 | `CoordinatorServer`, `ClientHandler`, `MonitorServer` |
| `WorkerRegistry` | `Main.main` line 55 | `CoordinatorServer`, `ClientHandler`, `MonitorServer` |
| `CoordinatorState` | `Main.main` line 56 | `ClientHandler` (lock + outcome), `MonitorServer` |
| `CoordinatorServer` | `Main.main` line 60-68 | `Main` (start/close), hands back-reference to each `ClientHandler` |
| `MonitorServer` | `CoordinatorServer` constructor line 126 (may stay null if port busy) | dashboard only; never mutates state |
| `ClientHandler` | `CoordinatorServer.start()` line 178, once per accepted socket | one per worker connection, runs as `Runnable` in `clientPool` |
| `Chunk` | `ChunkManager` constructor loop (line 51) and `assignMobileWorker` (line 130) | assigned/completed by `ChunkManager` |
| `ChunkLease` | `Chunk.assign()` line 65 | stored in `Chunk`, copied into `ChunkAssignment` |
| `ChunkAssignment` | `ChunkManager.assignNextAssignment` / `assignMobileWorker` | returned to `ClientHandler.handleChunkRequest` |
| `RunOutcome` | `RunOutcome.NOT_FOUND` constant or `RunOutcome.found(pw)` in `ClientHandler` line 580/412 | stored in `CoordinatorState.outcome` |
| `RunStats` | `CoordinatorServer` constructor line 114 | shared by all handlers, read by `MonitorServer` |
| `Worker` | `WorkerClient.main` line 413 | hashing engine on this device |
| `PasswordGenerator` | `WorkerClient.main` line 407 (from REGISTER_ACK charset/length) | `Worker.processChunk` → `HashCracker.searchRange` |
| `WorkerClient` | `WorkerClient.main` line 364 in `try ( ... )` | the whole worker side |
| `Message` | `Message.fromJson` (receive) / `new Message(type, reqId, payload)` (send) | both sides of every protocol exchange |
| `Worker`-side `Chunk` | `WorkerClient.main` line 479, rebuilt from the assignment payload | local hashing only |

## 1.5 Threads created anywhere in the project (complete list — high exam value)

| # | Thread | Where | Kind |
|---|---|---|---|
| 1 | main thread | `Main.main` / `WorkerClient.main` | JVM main |
| 2 | accept-loop thread | the thread that called `CoordinatorServer.start()` (the `main` thread — it blocks in `serverSocket.accept()`) | blocking I/O |
| 3..n | **client-pool threads** | `clientPool = Executors.newCachedThreadPool()` executed `clientPool.execute(handler)` in `CoordinatorServer.start()` line 185 — one `ClientHandler` per worker | cached pool: created on demand, reusable, max unbounded |
| n+1 | **lease scheduler thread** | `leaseScheduler = Executors.newSingleThreadScheduledExecutor()` line 71; task scheduled in `startLeaseScheduler()` line 308 | single scheduled thread, 20 ms period |
| n+2 | monitor HTTP threads | `httpExecutor = Executors.newFixedThreadPool(2)` in `MonitorServer` constructor line 86; used via `server.setExecutor(httpExecutor)` line 90 | fixed pool of 2 |
| n+3 | **coordinator-shutdown** one-shot thread | `new Thread(() -> server.close(), "coordinator-shutdown").start()` in `ClientHandler.finishRun` line 666 | plain Thread, deliberate deadlock avoidance |
| n+4 | JVM **shutdown hook** thread | `Runtime.getRuntime().addShutdownHook(new Thread(server::close))` in `Main` line 71 | fires on Ctrl+C / kill -TERM |
| n+5 | worker **hashing pool threads** | `executor = Executors.newFixedThreadPool(threadCount)` in `Worker` constructor line 48; tasks submitted in `Worker.processChunk` | fixed pool, reused across chunks |
| n+6 | worker **socket-reader** thread | `new Thread(this::readLoop, "worker-socket-reader")`, daemon, `WorkerClient.start()` line 132 | daemon manual Thread |
| n+7 | worker **heartbeat** thread | `new Thread(() -> {...}, "worker-heartbeat")`, daemon, `WorkerClient.startHeartbeats` line 162 | daemon manual Thread, `Thread.sleep` loop |

## 1.6 Class relationships (inheritance / interfaces / enums / records)

- There is **no class extends another class** in this project — the design is **composition everywhere**.
- Interfaces directly implemented:
  - `ClientHandler implements Runnable` → runnable by a pool thread.
  - `Worker implements AutoCloseable` → `try`/`finally` resource cleanup (`worker.close()`).
  - `WorkerClient implements AutoCloseable` → used in try-with-resources in `main`.
  - `CoordinatorServer implements AutoCloseable` → `close()` idempotent via `AtomicBoolean`.
  - `MonitorServer implements AutoCloseable` → `close()` stops HTTP + executor.
- Enums: `MessageType` (11 constants), `ChunkStatus` (4 constants) — plain constant lists, no fields/methods, used in `switch` statements.
- Records: `RunOutcome(boolean found, String password)` — compact canonical form; components auto-generate accessors `found()`, `password()`, plus `equals/hashCode/toString`; **inherently final fields, implicitly final class**.
- `HashCracker` and `HashingService` are **utility classes**: `final` class + `private` no-arg constructor → cannot be instantiated or extended; all members `static`.
- `Config`, `PasswordGenerator`, `ChunkLease`, `ChunkAssignment` are **immutable** (all instance fields `final`, no setters, defensive validation in constructor).

---

# PHASE 2 — Imports, Packages & External Dependencies

## 2.1 Every import, classified per file

### `Main.java` (default package)
```java
import common.Config;                 // project package — run definition
import coordinator.ChunkManager;      // project package — chunk queue
import coordinator.CoordinatorServer; // project package — TCP master
import coordinator.CoordinatorState;  // project package — one-shot outcome
import coordinator.RunOutcome;        // project package — record
import coordinator.WorkerRegistry;    // project package — worker directory
import hashing.HashingService;        // project package — SHA-256 helpers
import static common.Config.*;        // STATIC wildcard import
```
- All project-defined imports (3 project packages: `common`, `coordinator`, `hashing`). `Main` itself sits in the **default package** (file directly under `src/main/java/`), so it imports everything.
- **`import static common.Config.*;`** — a *static* wildcard import: brings `Config`'s static final fields (`TARGET_99999`, `TARGET_AAAAA`, `CHARSET_DEFAULT`, ...) into `Main`'s name space. That is why line 25 can read `private static final String TARGET_HEX = TARGET_99999;` without `Config.`.
  - **static import vs normal import**: normal imports pull in *types* (so you can write `new Config(...)`); static imports pull in *static members* (constants/methods) by bare name. Both exist here — `Config.CHARSET_DEFAULT` (qualified, line 28) and `TARGET_99999` (statically imported) coexist legally.
  - **wildcard vs explicit**: `import common.*` or `import static common.Config.*` pulls everything; explicit imports pull single members and document intent but are verbose. Wildcard risk = accidental name shadowing (not an issue here).
  - **`java.lang` classes** (`String`, `System`, `Object`, `Math`, `RuntimeException`, `Thread`, `Runnable`, `Boolean`, `Integer`, `Long`, etc.) are **auto-imported** into every file — that is why `Main` uses `Math.ceilDiv`, `Runtime`, `Thread`, `System.out.println` with no imports at all.

### `common/Message.java`
```java
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
```
- All three are **third-party (Jackson)**, *not* JDK:
  - `JsonProcessingException` — `com.fasterxml.jackson.core` (jackson-core, transitive): checked base of all Jackson I/O errors; thrown by `writeValueAsString` / `readValue`.
  - `JsonNode` — `com.fasterxml.jackson.databind`: the **tree-model** node interface; every parsed JSON value is a node. Used as `Message`'s `payload` field type so the payload can be *any* object.
  - `ObjectMapper` — `com.fasterxml.jackson.databind`: the main API class; `writeValueAsString(Object)→String`, `readValue(String, Class)`, `createObjectNode()`.
- **Why Jackson instead of Java serialization?** The data crosses **network boundaries to other machines/processes**. Java's `Serializable` is (a) not cross-language friendly, (b) binary, (c) security-sensitive (deserialization gadgets), (d) tightly versioned to class shape. JSON lines are human-readable, easy to debug with Wireshark/netcat, and work from any language.
- **Why keep `payload` as `JsonNode` instead of typed POJOs per message type?** One envelope class handles all 11 protocol types — no per-type DTO, no classloader coupling. Each handler extracts exactly the fields it needs via `payload.path("field").asLong()/asText()/asBoolean()` — the *path* accessor never throws on missing fields (returns a MissingNode), `get("field")` would return null.

### `common/Chunk.java`, `ChunkAssignment.java`, `ChunkLease.java`, `ChunkStatus.java`, `Config.java`, `MessageType.java`
- **No imports at all.** They use only `java.lang` types (auto-imported): `String`, `long`/`int` primitives, `IllegalArgumentException`, `IllegalStateException`, `StringBuilder` (not used — actually `Config.toString()` uses string concatenation). This is a feature worth stating: the domain model has **zero external dependencies** — it could compile on any JVM.
- `ChunkStatus` and `MessageType` are plain enums — no annotations, no methods, just constants.

### `coordinator/ChunkManager.java`
```java
import common.Chunk;            // project
import common.ChunkAssignment;  // project
import common.ChunkLease;       // project
import common.ChunkStatus;      // project (enum)
import java.util.ArrayList;     // JDK collections framework
import java.util.List;          // JDK collections framework (interface)
import java.util.concurrent.atomic.AtomicLong;  // JDK Concurrency API
```
- `ArrayList` + `List`: classic **declare-with-interface, instantiate-with-implementation** pair (`private final List<Chunk> chunks = new ArrayList<>();`).
- `AtomicLong`: needed for `completedCandidates` because *multiple handler threads* finish chunks concurrently and each adds `end-start`; a plain `long +=` would lose updates (race on read-modify-write). `addAndGet` is a single hardware CAS loop.

### `coordinator/WorkerRegistry.java`
```java
import java.util.UUID;                          // JDK (java.util) — random worker ids
import java.util.concurrent.ConcurrentHashMap;  // JDK Concurrency API
import java.util.concurrent.ConcurrentMap;      // JDK Concurrency API (interface)
```
- `ConcurrentMap<String, WorkerInfo>` declared as the **interface** type, implemented by `ConcurrentHashMap`. `remove(key)` returns the previous value (or null) — hence `return workers.remove(workerId) != null;` gives a boolean "was it there".
- `snapshot()` uses fully-qualified `java.util.List`/`java.util.ArrayList` inline instead of imports — same effect, just a style choice; a professor may ask "why no import?" Answer: either style compiles identically; inline qualification avoids touching the import block.
- **Why not a plain `HashMap` here?** `register()` is called from a `ClientHandler` thread, `remove()` from a different handler's `finally`, and `snapshot()`/`getWorker()` from the lease-scheduler thread. A `HashMap` under concurrent put/remove can corrupt its internal table (infinite-loop risk pre-Java 8, lost entries after). `ConcurrentHashMap` gives lock-free-ish reads and striped writes.

### `coordinator/WorkerInfo.java` and `coordinator/RunOutcome.java` and `coordinator/CoordinatorState.java`
- `WorkerInfo` & `RunOutcome`: **no imports** (only `java.lang` types + record syntax).
- `CoordinatorState`:
```java
import java.util.concurrent.atomic.AtomicReference;  // JDK Concurrency API
```
  `AtomicReference<T>` = atomic load/store/CAS for object references — the `T` here is `String` and `RunOutcome`.

### `coordinator/RunStats.java`
```java
import java.util.concurrent.ConcurrentHashMap;  // JDK Concurrency API
import java.util.concurrent.ConcurrentMap;      // JDK Concurrency API
import java.util.concurrent.atomic.AtomicInteger; // JDK Concurrency API
import java.util.concurrent.atomic.AtomicLong;   // JDK Concurrency API
```
- Note the **nested class** `RunStats.WorkerStats` (`public static final class`) — it has no file of its own; that is a legitimate Java feature (member class, `static` so it does not capture an outer instance).

### `coordinator/CoordinatorServer.java`
```java
import common.Config;                            // project
import common.Message;                           // project
import common.MessageType;                       // project (enum)
import com.fasterxml.jackson.databind.ObjectMapper; // third-party
import java.io.IOException;                      // JDK I/O
import java.net.ServerSocket;                    // JDK Networking (TCP)
import java.net.Socket;                          // JDK Networking
import java.net.SocketException;                 // JDK Networking (extends SocketException→IOException)
import java.util.List;                           // JDK collections
import java.util.Objects;                        // JDK (requireNonNull guard)
import java.util.Set;                            // JDK collections
import java.util.UUID;                           // JDK — request ids for ABORT broadcast
import java.util.concurrent.ConcurrentHashMap;   // JDK Concurrency
import java.util.concurrent.ExecutorService;     // JDK Concurrency (interface)
import java.util.concurrent.Executors;           // JDK Concurrency (factory class)
import java.util.concurrent.RejectedExecutionException; // JDK Concurrency
import java.util.concurrent.atomic.AtomicBoolean;// JDK Concurrency
import java.util.concurrent.ScheduledExecutorService;   // JDK Concurrency (interface)
import java.util.concurrent.TimeUnit;            // JDK Concurrency
```
- `SocketException` specifically: thrown by `serverSocket.accept()` when the socket is closed from another thread (the shutdown path). It is a *subclass of* `IOException`, so catching it **before** the `finally` close distinguishes "we closed it ourselves" (expected, `running==false`) from "real network error while running" (rethrow).
- `Objects.requireNonNull(x, msg)` (from `java.util.Objects`): fails fast in the constructor with a clear message when a collaborator is null — a defensive-programming idiom, lighter than manual `if (x == null) throw new NullPointerException(...)`.

### `coordinator/ClientHandler.java`
```java
import com.fasterxml.jackson.databind.JsonNode;     // third-party (tree node)
import com.fasterxml.jackson.databind.ObjectMapper; // third-party (mapper)
import com.fasterxml.jackson.databind.node.ObjectNode; // third-party (mutable node)
import common.ChunkAssignment;                       // project
import common.Message;                               // project
import common.MessageType;                           // project
import hashing.HashingService;                       // project (verify reported password)
import java.io.BufferedReader;      // JDK I/O — line-based reading
import java.io.BufferedWriter;       // JDK I/O — line-based writing
import java.io.IOException;          // JDK I/O
import java.io.InputStreamReader;    // JDK I/O — byte→char bridge
import java.io.OutputStreamWriter;   // JDK I/O — char→byte bridge
import java.net.Socket;              // JDK Networking
import java.nio.charset.StandardCharsets; // JDK NIO — UTF_8 constant
import java.util.Set;                // JDK collections
```
Key points for exam:
- **`ObjectNode` vs `JsonNode`**: `JsonNode` is the (nearly read-only) abstract tree node; `ObjectNode` is the interface for JSON *object* nodes that supports `put(...)` and `putObject/putArray`. Handlers *build* responses, so they need `ObjectNode`; the incoming `Message.payload` stays `JsonNode` because it is only read.
- **Why `BufferedReader` over a raw `InputStream`?** The protocol is *newline-delimited JSON*. `reader.readLine()` gives us message framing for free. A raw `InputStream` reads bytes with no notion of lines — you'd have to buffer and split manually.
- **Why `InputStreamReader`/`OutputStreamWriter` between stream and buffer?** TCP sockets give **byte streams** (`socket.getInputStream()`); JSON is **text (chars)**. `InputStreamReader(InputStream, Charset)` performs the byte→char decoding with an explicit charset — `StandardCharsets.UTF_8` (`java.nio.charset`) instead of the platform default, so coordinator and worker agree on encoding regardless of OS. `Buffered*` adds an 8 KB buffer to avoid one syscall per character.
- **The 4-layer pipe** (both sides, read path): `Socket.getInputStream()` → `InputStreamReader(UTF-8)` → `BufferedReader` → `readLine()`. Write path mirrors it: `BufferedWriter` → `OutputStreamWriter(UTF-8)` → `socket.getOutputStream()`.

### `coordinator/MonitorServer.java`
```java
import common.Config;                                // project
import com.fasterxml.jackson.databind.ObjectMapper;  // third-party
import com.fasterxml.jackson.databind.node.ArrayNode; // third-party
import com.fasterxml.jackson.databind.node.ObjectNode;// third-party
import com.sun.net.httpserver.HttpExchange;           // JDK (JDK-bundled HTTP API)
import com.sun.net.httpserver.HttpServer;             // JDK (JDK-bundled HTTP API)
import java.io.IOException;                           // JDK I/O
import java.io.OutputStream;                          // JDK I/O
import java.net.InetSocketAddress;                   // JDK Networking
import java.nio.charset.StandardCharsets;             // JDK NIO
import java.util.List;                                // JDK collections
import java.util.concurrent.Executors;                // JDK Concurrency
```
- **`com.sun.net.httpserver`** is *in the JDK* but in the `com.sun.*` namespace — a JDK-bundled API, officially since the JEP that put it in `jdk.httpserver`. It is **not** a third-party library, but it *is* technically a sun-prefixed package. Also note: `java.util.concurrent.ExecutorService`, `TimeUnit` are used fully-qualified inline (lines 51, 209) rather than imported.
- **How the HTTP server is wired** (exact lines): `HttpServer.create(new InetSocketAddress(port), 0)` line 85 (backlog 0 = default); `server.createContext("/stats", this::handleStats)` line 88 — a **method reference** to an instance method implementing the `HttpHandler` functional interface (one abstract method, `handle(HttpExchange)`); `server.setExecutor(httpExecutor)` line 90 — without this, `HttpServer` handles requests synchronously on the caller thread; with a 2-thread fixed pool, two browser requests can be served concurrently.
- The dashboard HTML on line 226 is a **Java text block** (`""" ... """`, Java 15+): multi-line string literal, leading-whitespace stripped by the leftmost common indent, `%`/`$` interpolation is *not* used — the file mixes embedded raw JavaScript, so there is nothing to interpolate server-side.

### `worker/Worker.java`
```java
import common.Chunk;                       // project
import hashing.PasswordGenerator;          // project
import java.util.ArrayList;                // JDK collections
import java.util.List;                     // JDK collections
import java.util.concurrent.*;              // JDK Concurrency — WILDCARD import
import java.util.concurrent.atomic.AtomicBoolean;  // JDK Concurrency
```
- **`import java.util.concurrent.*;`** is the *only wildcard normal import* in the project. It pulls in `ExecutorService`, `Executors`, `TimeUnit`, `CompletionService`, `ExecutorCompletionService`, `Future`. A professor may ask why wildcard here: it is a legitimate convenience; the code style rule (explicit imports) is not enforced project-wide. Everything used resolves correctly, but `import ...atomic.AtomicBoolean` is explicit because `java.util.concurrent.*` does **not** cover sub-packages (`concurrent.atomic` is a separate package level — wildcards never recurse into subpackages).
- `CompletionService`/`ExecutorCompletionService` live in `java.util.concurrent` — the "reap results in completion order" API.

### `worker/HashCracker.java`
```java
import hashing.HashingService;                // project
import hashing.PasswordGenerator;             // project
import java.util.concurrent.atomic.AtomicBoolean; // JDK Concurrency
```

### `worker/WorkerClient.java`
```java
import com.fasterxml.jackson.databind.node.JsonNodeFactory; // third-party
import common.Chunk;                                  // project
import common.Message;                                // project
import common.MessageType;                            // project
import hashing.HashingService;                        // project
import hashing.PasswordGenerator;                     // project
import java.io.BufferedReader;      // JDK I/O
import java.io.BufferedWriter;       // JDK I/O
import java.io.IOException;          // JDK I/O
import java.io.InputStreamReader;    // JDK I/O
import java.io.OutputStreamWriter;   // JDK I/O
import java.net.InetAddress;          // JDK Networking (localhost name)
import java.net.InetSocketAddress;   // JDK Networking (connect target)
import java.net.Socket;              // JDK Networking (TCP)
import java.net.UnknownHostException;// JDK Networking
import java.nio.charset.StandardCharsets;   // JDK NIO
import java.util.UUID;               // JDK — request ids
import java.util.concurrent.BlockingQueue;   // JDK Concurrency (interface)
import java.util.concurrent.LinkedBlockingQueue; // JDK Concurrency (unbounded impl)
import java.util.concurrent.TimeUnit;          // JDK Concurrency
import java.util.concurrent.TimeoutException;  // JDK Concurrency
```
- **`JsonNodeFactory.instance`**: the global singleton factory of Jackson nodes; `factory.objectNode()` creates an empty mutable `ObjectNode` whose `put` calls are *chained* (each `put` returns the same node) — that is why `factory.objectNode().put("hostname", ...).put("threadCount", ...)` is one expression.
- **`InetAddress.getLocalHost().getHostName()`** (line 315): resolves the machine's own host name for the REGISTER payload; `UnknownHostException` can only occur on weird containers, so it is caught and downgraded to `"worker"` — a *best-effort* identification, deliberately non-fatal.
- **`BlockingQueue`/`LinkedBlockingQueue`**: the worker's *inbox*. `LinkedBlockingQueue` is implemented with two lock objects (put-take), so producer (reader thread) and consumer (main thread) rarely contend; unbounded → `offer()` never blocks (line 239).
- **`TimeoutException`**: thrown by `LinkedBlockingQueue.poll(timeout, unit)` only when *the wait timed out*; `InterruptedException` is a separate checked exception, handled separately to restore the interrupt flag.

### `hashing/HashingService.java`
```java
import java.nio.charset.StandardCharsets;        // JDK NIO
import java.security.MessageDigest;               // JDK Security (crypto)
import java.security.NoSuchAlgorithmException;   // JDK Security
import java.util.HexFormat;                       // JDK (Java 17+)
```
- `MessageDigest` (`java.security`): the pluggable crypto API; `MessageDigest.getInstance("SHA-256")` asks `java.security.Security` providers for an implementation. `NoSuchAlgorithmException` is checked *only* on `getInstance`; in practice SHA-256 is always present, so the ThreadLocal initializer wraps it in a **runtime** `IllegalStateException` (fail-fast on a guaranteed-supported algorithm).
- `HexFormat.of().parseHex(...)` (Java 17): replaces the old manual hex-parsing; `parseHex` throws `IllegalArgumentException` on bad input.

### `hashing/PasswordGenerator.java`
- **No imports** — pure `java.lang` code.

## 2.2 Import mechanics — the professor's meta-questions

**Q: `import` vs `static import`?**
- `import a.b.C;` — imports a *type*: you can then refer to `C` unqualified.
- `import static a.b.C.FIELD;` — imports a *static member*: you can write `FIELD` directly. A static import of a class name does nothing for instantiation.
- This project uses *both* in `Main.java`: normal imports for the 7 types, one `import static common.Config.*` for the constants.

**Q: Explicit vs wildcard import?**
- `import java.util.concurrent.*;` = every type directly in that package: `ExecutorService`, `Executors`, `TimeUnit`... but **not** `java.util.concurrent.atomic.AtomicBoolean` (subpackage).
- Wildcard resolves ambiguity last: an explicit import always wins over a wildcard; two wildcards + ambiguous type → compile error.

**Q: Which classes need no import?**
- `java.lang.*`: `String`, `Object`, `System`, `Math`, `Thread`, `Runnable`, `Boolean`, etc.
- Types in the *same package* (e.g., `Message` in `common` sees `MessageType`, `Chunk` without imports).
- Types in the *same file* (e.g., `ClientHandler` sees `WorkerInfo` without import inside `coordinator`).

**Q: Standard library vs third-party vs project?**
- Standard (JDK) = `java.*` and `com.sun.net.httpserver` (JDK-bundled).
- Third-party = `com.fasterxml.jackson.*` (only external dependency, declared in `pom.xml`).
- Project = `common.*`, `coordinator.*`, `worker.*`, `hashing.*`.

---

# PHASE 3 — Class-by-Class, Line-by-Line Analysis

## 3.1 `common.Message` — the wire-protocol envelope

```java
private static final ObjectMapper MAPPER = new ObjectMapper();
```
Word by word:
- **`private`** — access limited to inside the `Message` class; no other class can touch the mapper directly (they use `toJson()/fromJson` instead).
- **`static`** — one mapper per *class*, not per *instance*. `ObjectMapper` is (once configured) thread-safe for reads, so **one shared instance** is the canonical Jackson usage.
- **`final`** — the reference never changes after initialization; `MAPPER = ...` cannot be reassigned. (Does NOT make the mapper immutable as code, but ObjectMapper has no setters in normal use, so it *is* de facto immutable/thread-safe.)
- **`ObjectMapper`** — `com.fasterxml.jackson.databind`, the central Jackson API: object↔JSON.
- **`MAPPER`** — CONSTANT naming convention (all-caps) for a static final.
- **`new ObjectMapper()`** — constructor invocation; default config (no custom `ObjectCodec`, no `SerializationFeature` tweaks — the defaults are sufficient because payloads are just nodes).

```java
private MessageType type;        // enum, serialized by Jackson as its NAME
private String requestId;        // correlation id, echoed back
private JsonNode payload;        // tree node, serialized as raw JSON object
```
- **Why a no-arg constructor?** Jackson's `readValue` deserializes into a plain object via reflection: it needs a no-arg constructor (or `@JsonCreator`). `fromJson` (line 71-79) does `MAPPER.readValue(json, Message.class)` — Jackson builds an empty `Message`, then calls the three **setters**. That is why `setType/setRequestId/setPayload` exist even though the "real" code never calls them.
- **Why does `toJson()` re-run `validate()`?** Defense-in-depth: a setter allows building an invalid state from Java code (setters are public); re-validating at the serialization boundary makes *any* malformed message fail before it touches the wire, and `fromJson` re-validates after deserialization — so both sides fail fast.

```java
public static Message fromJson(String json)
```
- **Static factory method** pattern: reads + validates in one step; the alternative `new Message(...)` never sees the raw wire bytes. Catches `JsonProcessingException` (checked) and **wraps it in `IllegalArgumentException` (unchecked)** — the call sites in `ClientHandler`/`WorkerClient` answer with a protocol ERROR instead of being forced to handle a Jackson checked exception. *Exam point: converting checked→unchecked at API boundaries to keep caller code clean is a deliberate design choice; name it.*

**Alternatives to this whole message class:**
| Choice | Why not |
|---|---|
| Java `Serializable` over the socket (`ObjectOutputStream`) | binary, version-fragile, cross-language-hostile, security gadgets |
| One POJO per message type (11 classes) + a `@JsonTypeInfo` polymorphic discriminator | more type-safe, but 11 DTOs + annotations; the JSON tree model gives the same flexibility with 1 class |
| Protobuf/Avro | binary + codegen + another dependency; overkill for this scale |
| `ObjectNode` everywhere with no envelope | no requestId correlation, no validation; the envelope centralizes both |

## 3.2 `common.MessageType` — enum

```java
public enum MessageType { REGISTER, REGISTER_ACK, REQUEST_CHUNK, CHUNK_ASSIGNMENT,
    CHUNK_RESULT, RESULT_ACK, HEARTBEAT, ABORT, WAIT, DONE, ERROR }
```
- **`enum`** (Java 5+): each constant is a static final instance; the enum type is a `final` class extending `java.lang.Enum`.
- Jackson serializes enums as their **name string** by default (`"REGISTER"` on the wire) and rejects unknown names — a natural protocol validation.
- Used in two **`switch` statements**: `ClientHandler.handleMessage` (server dispatch, has `default:` → ERROR reply) and `WorkerClient.main` (client dispatch, `default:` → `IllegalStateException` because there is no sensible reply). In `handleMessage` the enum `default` branch catches anything *legal but unsupported from a client*; `WAIT`, `DONE`, `ABORT`, `RESULT_ACK`, `REGISTER_ACK`, `CHUNK_ASSIGNMENT` are server→client only, so if a worker ever sends one, the default answers the ERROR.
- **Why enum vs `String` type fields?** Compile-time safety: a typo'd `message.setType("REgister")` is impossible; adding a message type becomes one constant.

## 3.3 `common.ChunkStatus` — enum
```java
public enum ChunkStatus { PENDING, ASSIGNED, COMPLETED, CANCELLED }
```
- The state machine: `PENDING -> (assign) ASSIGNED -> (complete) COMPLETED`; `ASSIGNED -> (lease expiry or dead worker) PENDING`; `* -> (run end) CANCELLED` (except already COMPLETED — `cancel()` refuses that).
- `synchronized` methods in `ChunkManager` + `synchronized (coordinatorState)` blocks in `ClientHandler` guarantee **only legal transitions happen**; the enum itself is just the vocabulary.

## 3.4 `common.Chunk` — the mutable stateful work unit

Field-by-field modifiers:
```java
private final long chunkId;      // identity: never changes
private long start;              // NOT final: reslice() changes it (only while PENDING)
private long end;                // NOT final: same reason
private ChunkStatus status;      // lifecycle state, changes under coordinator lock
private long generation;         // fencing counter, bumped on every assign
private ChunkLease lease;        // null when not ASSIGNED
```

**Q: Why are `start`/`end` not `final`?** Because `reslice(newStart, newEnd)` (line 115) redefines the range of a PENDING chunk for the mobile-worker bonus — the original chunk keeps the *tail* and a fresh small chunk takes the *front*. The invariant "only PENDING chunks are resliced" is enforced by the `status != PENDING` check, so a live lease can never observe the mutated range. If `start` were `final`, reslicing would require discarding the object and inserting a new one — more churn, no semantic gain.

```java
public Chunk(long chunkId, long start, long end)
```
- Constructor **validates invariants immediately** (chunkId ≥ 0, start ≥ 0, end > start) and sets `status = PENDING`, `generation = 0` — objects are *always born* in a legal state (defensive design, fail-fast).

```java
public ChunkLease assign(String workerId, long leaseDuration)
```
- The PENDING→ASSIGNED transition. **`generation++` before creating the lease** — a long-running stale lease always holds an *older* generation, so the `validateLease(workerId, generation)` check in `complete()` rejects a late result after reassignment. `expiresAt = System.currentTimeMillis() + leaseDuration` — **wall-clock** deadline (System.currentTimeMillis, not nanoTime), because it must be comparable to the heartbeat deadlines and is serialized to the worker.
- **Returns the lease** so the caller (`ChunkManager`) can copy its fields into the `ChunkAssignment` DTO without reaching into `Chunk` again.

```java
public boolean requeueIfExpired()
```
- Returns **boolean**, not void: lets the caller (`ChunkManager.requeueExpiredChunks`) *count* how many chunks were requeued (it logs the count). `boolean`-returning state-change methods are cheaper to aggregate than throwing on "nothing to do".

```java
public boolean requeueIfHeldBy(String workerId)
```
- `workerId.equals(lease.getWorkerId())` — calling `equals` **on the parameter** (which is guaranteed non-null by the caller path) is the null-safe idiom; the reverse `lease.getWorkerId().equals(workerId)` would NPE if the field were null (it can't be here, but the idiom is worth knowing).

```java
public void cancel() { if (status == COMPLETED) throw ...; ... }
```
- **Why guard against cancelling a COMPLETED chunk?** `cancelAll()` runs at run end; a chunk that completed in the *same instant* must not be counted as "cancelled" in the summary. Throwing would be caught nowhere — in practice `cancelAll` iterates under the chunk-manager lock so a COMPLETED chunk is just *skipped* by the caller's own `!= COMPLETED` test; the throw is a second safety net against a future misuse.

`private void validateLease(...)` — **private** because only `complete()` needs it; it is the single place where status+worker+generation are jointly checked. Throwing `IllegalStateException` (state is wrong), `IllegalArgumentException` (params wrong) — the right exception *family* for each: *state* vs *argument*.

## 3.5 `common.ChunkLease` — immutable fencing token
```java
public class ChunkLease {
    private final String workerId;
    private final long generation;
    private final long expiresAt;
```
- All `final` + no setters = **immutable value object**. It is safe to pass to workers over the wire and to keep in `Chunk` simultaneously.
- Naming: `Lease` is the distributed-systems concept: bounded ownership; **fencing token** (workerId+generation) = the standard pattern that lets a *slow but alive* worker be recognized as stale by a newer lease, even without a network round-trip.
- **Q: Why a separate class instead of three fields in `Chunk`?** (a) `ChunkAssignment` reuses the same triple on the wire; (b) `isExpired(now)` keeps the expiry policy in one place; (c) immutability — after a requeue, a stale worker's *old* lease object lives on in its local copy, and its fields cannot drift.

## 3.6 `common.ChunkAssignment` — immutable DTO
- Four `final` fields, one constructor, four getters, **no setters**. Distinct from `Chunk`: `Chunk` is the *server-side stateful* entity; `ChunkAssignment` is the *frozen value* handed to the worker (chunkId, start, end, lease snapshot). This separation is why a worker's local `new Chunk(chunkId, start, end)` in `WorkerClient.main` line 479 is fine — the worker never owns the authoritative `Chunk`.

## 3.7 `common.Config` — final immutable run definition
```java
public final class Config
```
- **`final class`** = cannot be subclassed (the contract is "immutable value object"; a subclass could not inherit immutability semantics safely, and there is no extension point to protect).
- `public static final String CHARSET_DEFAULT = "abcdefghijklmnopqrstuvwxyz0123456789";` — a **constant** (static final String): one copy, inlined by `javac` at use sites (static finals of *compile-time constants* are inlined into referencing bytecode!). Note the consequence: if you edit the constant and recompile only `Config`, other classes still use the inlined copy — always rebuild everything.
- Five test-vector constants (`TARGET_AAAAA` … `TARGET_NOT_FOUND`) are the known SHA-256 digests from the project sheet; `TARGET_NOT_FOUND` = 64 zeros, guaranteed to never collide.
- Constructor validation: `targetHash.matches("[0-9a-f]{64}")` — a **regex** (java.lang.String#matches) that enforces exactly 64 lowercase hex chars; `matches` = full-string match (implicitly anchored), *not* `find()`.
- ```java
  public long totalCombinations() {
      long total = 1;
      for (int i = 0; i < length; i++) total *= charset.length();
      return total;
  }
  ```
  Computed, **not stored**: N^L with L=5, N=36 → `36^5 = 60,466,176`. Loop-multiply instead of `Math.pow` (which returns `double` and is a *lossy* path for exact integer math at this size) — a good exam answer: *use integer arithmetic when the answer fits in a long; `Math.pow` introduces floating-point rounding risk*.
- No `equals`/`hashCode` override: identity comparison is sufficient because there is exactly one shared `Config` per coordinator run.

## 3.8 `coordinator.ChunkManager` — the synchronized chunk queue

```java
public class ChunkManager {
    private final List<Chunk> chunks = new ArrayList<>();
    private final AtomicLong completedCandidates = new AtomicLong();
    private long nextChunkId = 0;
    private final long baseChunkSize;
    private static final int MOBILE_SHRINK_FACTOR = 5;
```
- **The synchronization story (the #1 likely exam question for this class):** *every public method is `public synchronized`* — i.e. each method locks **`this`** (the ChunkManager instance). That lock serializes `assignNextAssignment`, `completeChunk`, `requeueExpiredChunks`, `requeueWorkerChunks`, `cancelAll`, `getTotalChunks`, `getCompletedChunks`, `getFinishedChunks`, `getPendingChunks`, `getLeasedChunks`, `getCompletedCandidates`, `getChunkCandidates`.
- But there is a *second* lock in the system: `synchronized (coordinatorState)` blocks inside `ClientHandler`. **Ordering rule:** handlers acquire `coordinatorState` first, *then* (inside the block) call `ChunkManager` methods which take the `ChunkManager` lock. The lease scheduler calls `ChunkManager` methods *directly* without the state lock. Since nobody ever takes the state lock *while holding* the ChunkManager lock (the `synchronized(this)` methods never call back into `synchronized(coordinatorState)`), **lock order is consistent → no deadlock**. This is the "consistent lock ordering" argument the professor can ask for.
- **Why `synchronized` methods instead of a `ReentrantLock`?** The critical sections are short (list scan + one field update) and the code is simpler and clearer; `synchronized` is intrinsic, JIT-optimized (biased/lightweight locking), and cannot be "forgot to unlock" — the compiler guarantees monitor release. A `Lock` would only be justified if you needed tryLock, interruptible lock acquisition, or fairness — none needed here.
- **Why `AtomicLong completedCandidates` *and* a synchronized method reading it?** `completedCandidates` is updated *inside* the lock (`completeChunk`), and `getCompletedCandidates()` is also synchronized — strictly, a plain `long` would be safe under the lock. The `AtomicLong` is there so the counter is correct even if a future refactor reads it outside the lock, and it is *harmless inside* the lock. Worth stating both: "with the current lock it would work as a plain field; the atomic makes the invariant robust to lock changes."
- `nextChunkId` (plain field, not final, not atomic): mutated only inside `synchronized` methods (`assignMobileWorker` line 130, constructor loop) → safe; `final` impossible (assigned in loop).

```java
for (long start = 0; start < totalCombinations;) {
    long end = start + Math.min(chunkSize, totalCombinations - start);
    chunks.add(new Chunk(nextChunkId++, start, end));
    start = end;
}
```
- Chunk-splitting loop: last chunk gets a **short tail** (`Math.min`). `Math.min` here prevents `end` overshooting the keyspace. Post-increment `nextChunkId++` assigns ids 0,1,2,...
- `MOBILE_SHRINK_FACTOR` (static final int): the *policy constant* for bonus B — mobile workers get `baseChunkSize / 5` slices. Static because it is run-independent; final because it must not drift between threads.

```java
public synchronized ChunkAssignment assignNextAssignment(String workerId, long leaseDuration, boolean mobile)
```
- **First-fit scan** of `ArrayList` (O(n) over chunks). With `TARGET_CHUNK_COUNT = 100` (Main line 36) that is fine. Alternative a professor may raise: a `Queue<Chunk>` of pending chunks → O(1) pop. The scan was chosen so `reslice` can *insert in the middle of the list* (`chunks.add(i, mobileChunk)`) — a queue API cannot keep position-order insertion cheaply.
- **Enhanced-for loop** `for (Chunk chunk : chunks)` — syntactic sugar for an `Iterator`; compiles to index-based loop for `ArrayList`. *Why not `LinkedList`?* Random access + index insertion (`add(i, ...)`) needed by the mobile path → `ArrayList` (O(1) get, amortized insertion at middle = O(n) move — acceptable at n≤~100; `LinkedList` would be O(1) insert but O(n) traversal with horrible cache locality).
- `assignMobileWorker` (private, called only from within the synchronized method — **intra-lock call, safe**): it reads `chunk.getStatus()`, computes `size = end - start`, and either assigns the whole chunk (if already small) or: `chunk.reslice(sliceEnd, end)` keeps the tail on the *original* object, then `new Chunk(nextChunkId++, start, sliceEnd)` + `chunks.add(i, mobileChunk)` inserts the small chunk *before* it, and the small chunk is immediately leased. **Result: the keyspace is still fully and exactly covered** — a key property to state: *no candidate index is lost or duplicated by carving*.

```java
public synchronized void completeChunk(long chunkId, String workerId, long generation)
```
- Delegates the *validation* to `Chunk.complete` (which throws `IllegalStateException` on stale lease) — separation: **Chunk knows its own invariants, ChunkManager knows orchestration**.
- `completedCandidates.addAndGet(chunk.getEnd() - chunk.getStart())` — counts *only accepted* work, so requeued-and-redone ranges are not double-counted.

```java
public synchronized long getCompletedChunks() {
    return chunks.stream().filter(c -> c.getStatus() == ChunkStatus.COMPLETED).count();
}
```
- **Java Stream API** (`java.util.stream`, via the `List` default method — no import needed because `stream()` returns `Stream` and the lambda type is inferred). `filter` = predicate lambda, `count()` = terminal operation returning `long`. Four near-identical counter methods (`getCompletedChunks/getFinishedChunks/getPendingChunks/getLeasedChunks`) differ only in the predicate. *Alternative:* maintain integer counters incremented on each transition — zero allocation per read; the streams were chosen for clarity at small n.
- `findChunkByChunkId` is a **linear search** (no `Map<Long, Chunk>`). Justified in the javadoc: ids are dense and n≈100. A `HashMap<Long,Chunk>` would make it O(1) — but then `reslice`/insertion would have to update two structures; at this scale the O(n) scan inside an already-locked method is not a hotspot.

## 3.9 `coordinator.WorkerInfo` — metadata + volatile liveness
```java
public class WorkerInfo {
    String workerId;            // package-private (no modifier = default access)
    String hostname;
    String deviceType;
    int threadCount;
    String remoteAddress;
    final long registeredAtMs;
    volatile long lastHeartbeatMs;
    volatile long activeChunkId;
    volatile boolean deadFlagged;
```
- **The package-private fields** (`workerId` etc., no modifier): visible only within `coordinator.*` — a deliberate *middle ground*: `WorkerRegistry` (same package) constructs them; outside classes use the public getters. *Why not private?* Slightly looser encapsulation accepted in this bounded package; the getters exist anyway, so callers *should* use them.
- **`volatile long lastHeartbeatMs`** — written by a handler thread (`handleHeartbeat` → `touch`), read by the single lease-scheduler thread (`detectDeadWorkers`). `volatile` gives **happens-before**: the scheduler is guaranteed to see the latest write. A *plain* field would be legal-ish under JLS only if some other synchronization ordered the accesses (none does here) — so `volatile` is the *minimal correct* annotation. **Why not `AtomicLong`?** nobody does read-modify-write on it — only "set then read" — so atomicity of *update* is not needed; only *visibility* is. Same for `activeChunkId`.
- **`volatile boolean deadFlagged`** + `isWorkerDead()`:
```java
public boolean isWorkerDead() {
    if (deadFlagged) return false;
    deadFlagged = true;
    return true;
}
```
  **Q: Why is this NOT a correct compare-and-set, and is it a bug?** It is a *non-atomic* check-then-act on a plain volatile. The method's *contract* is "return true only on the transition, so the log line prints once." Under the real design this method is called from **one thread only** — the lease scheduler's single thread (`detectDeadWorkers` is called inside `scheduleWithFixedDelay` on the single scheduler thread). So the race cannot occur in practice, and `volatile` only guarantees `touch()` (handler thread) clearing the flag is visible to the scheduler. If the professor says "two threads could see true simultaneously," the honest answer is: "correct — it would be racy — but the call graph guarantees single-threaded invocation; a stricter version would use `AtomicBoolean.compareAndSet(false,true)`." **This is a great line to bring up proactively.**
- `registeredAtMs` initialized in the constructor **and** `lastHeartbeatMs = System.currentTimeMillis()` at registration: gives a fresh worker a full 7 s dead-window before its first expected heartbeat — otherwise a worker that registers but whose first ping is delayed 2 s would be declared dead at 7 s after *registration*, which is exactly on the border.

## 3.10 `coordinator.WorkerRegistry`
- `private final ConcurrentMap<String, WorkerInfo> workers = new ConcurrentHashMap<>();` — interface-typed field (see Phase 2).
- `register(...)` validation: `hostname` not blank, `1 <= threadCount <= 256` (256 = sanity cap on one worker's local pool). `workerId = UUID.randomUUID().toString()` — **UUID v4**, 122 random bits from `java.util.UUID`; collision probability negligible, and it needs no central counter.
- **`UUID.randomUUID()` vs an incrementing long id?** Random = stateless, works across restarts, unique across devices; a counter would require a coordinator-persisted sequence and risk reuse after restart → old leases with the same id.
- `snapshot()`: `new ArrayList<>(workers.values())` — a **copy**, not a view: the scheduler iterates the list free of map locks (ConcurrentHashMap iteration is weakly consistent anyway, but the copy freezes the set for the loop duration).

## 3.11 `coordinator.CoordinatorState` — lock-free one-shot facts
```java
public class CoordinatorState {
    private final AtomicReference<String> foundPassword = new AtomicReference<>();
    private final AtomicReference<RunOutcome> outcome = new AtomicReference<>();
```
- **Why `AtomicReference` (and not a plain field, not `volatile`, not synchronized)?**
  1. Plain field: no visibility → a thread that found the password might never be seen by another thread.
  2. `volatile` alone: gives visibility, but the "record and tell me *I* am the recoder" transition ("**exactly-one winner**") needs an **atomic read-modify-write** — a CAS. `volatile` cannot do CAS.
  3. `synchronized`: correct but heavier; and this object is *also used as the monitor* for `ClientHandler` blocks (see below) — keeping its own fields lock-free means **reads** (`getFoundPassword()`, `isPasswordFound()`, `getOutcome()`) never take the lock.
- **The diamond `new AtomicReference<>()`** — target-type inference (Java 8+): the field type supplies the generic parameter.
- `reportPassword` line 29-34: `return foundPassword.compareAndSet(null, password);` — **the whole "at most one worker wins" guarantee is this one line.** N handler threads racing a found chunk: exactly one CAS succeeds; the others get `false` and simply observe the winner. No lock held during the transition decision.
- `setOutcome` line 51-53: same pattern for the terminal outcome → `finishRunIfFirst` (ClientHandler) runs its cleanup **exactly once** even if several workers detect "run over" in the same instant.
- **Double duty of the object (the Javadoc line 14-16):** `ClientHandler` does `synchronized (coordinatorState) { ... }` — the class *instance* is the lock target (it is a unique shared object, the natural "global lock" for run state). Its own fields are still safe to read *without* the lock (atomic/volatile semantics) — that is why `handleChunkResult` can first check `coordinatorState.getOutcome() != null` (lock-free fast path, line 449) before doing the full synchronized state update. *Exam-ready phrasing: "the class doubles as a monitor; its fields use atomic references so the fast paths stay lock-free."*

## 3.12 `coordinator.RunOutcome` — record
```java
public record RunOutcome(boolean found, String password) {
    public static final RunOutcome NOT_FOUND = new RunOutcome(false, null);
    public static RunOutcome found(String password) { return new RunOutcome(true, password); }
}
```
- **`record`** (Java 16+ preview, final 17+): compiler generates the canonical constructor, the accessors `found()`/`password()`, a *value-based* `equals`/`hashCode`/`toString`, and the class is **final with final fields** — immutability by language, ~1 line of source.
- **Q: record vs a final class with final fields?** The record *is* that class minus the boilerplate, plus the semantic marker "this is a value type." Here it also carries a static factory `found(...)` and a shared constant `NOT_FOUND` — records allow static members and factory methods without becoming "non-record".
- **Why a record for *this*?** It is an immutable *result value* passed between threads and stored in an `AtomicReference` — no identity semantics needed (two equal outcomes are interchangeable), so value equality is exactly right. Note `password` may be null for NOT_FOUND — records explicitly allow null components (unlike, say, `Optional`).
- *Where it is created:* `RunOutcome.found(password)` at `ClientHandler.handleChunkResult` line 580; `RunOutcome.NOT_FOUND` at `handleChunkRequest` → `finishRunIfFirst(RunOutcome.NOT_FOUND)` line 412. *Read:* `Main.main` line 81 (`coordinatorState.getOutcome()`).

## 3.13 `coordinator.RunStats` — per-worker accumulators
```java
private final ConcurrentMap<String, WorkerStats> perWorker = new ConcurrentHashMap<>();

public void recordResult(String workerId, long candidates) {
    if (candidates > 0) {
        perWorker.computeIfAbsent(workerId, k -> new WorkerStats()).add(candidates);
    }
}
```
- **`computeIfAbsent(key, mappingFunction)`** — the classic concurrent idiom: *atomically* "get-or-create" the `WorkerStats` for a worker, and **the mapping function runs at most once per key even under concurrent calls**. Without it you would write the racy `if (get==null) put(new WorkerStats())` (two threads can both see null → both create → one put clobbers the other, losing the new worker's first stats). **This is a classic professor question — know it cold.**
- The lambda `k -> new WorkerStats()` is a `Function<String, WorkerStats>`.
- `WorkerStats` is a `public static final class` **nested inside** `RunStats`: `static` → no capture of an outer `RunStats` instance (a non-static inner class would implicitly hold one — waste + coupling); `final` → no subclassing of a value class; package-private `add(long)` → encapsulated mutation (only `RunStats`'s methods can mutate).
- **Why atomics *inside* `WorkerStats` (`AtomicLong candidates`, `AtomicInteger chunks`)?** Multiple handler threads (two different... well, one handler per worker — but `recordResult` is called from the handler of that worker, and *other* threads read via `snapshot()`/`totalCandidates()` concurrently). The *writes* come from several handler threads over time (one per worker → distinct keys → actually one writer per key!), but the **reads** (monitor server, final summary) happen concurrently on other threads — so the fields must be `AtomicLong`/`AtomicInteger` at minimum for *visibility*; the `addAndGet`/`incrementAndGet` also future-proof a design where one worker's results could be recorded from two threads.
- `totalCandidates()`: a **stream with `mapToLong(...).sum()`** over `perWorker.values()` (`LongStream`. `mapToLong(WorkerStats::candidates)` is a **method reference** to... wait — `candidates` is a method named `candidates()`; `WorkerStats::candidates` references that no-arg method). Weakly-consistent snapshot: a concurrent `addAndGet` may or may not be included — acceptable for a stats display.
- `snapshot()`: `new ConcurrentHashMap<>(perWorker)` — copy. Note it shares the *same `WorkerStats` instances* (shallow copy) — so the monitor reading `ws.candidates()` still sees live-updated numbers. Worth mentioning.

## 3.14 `coordinator.CoordinatorServer` — the master node

**Class declaration:** `public class CoordinatorServer implements AutoCloseable`
- **`AutoCloseable`** (`java.lang`): the interface try-with-resources uses; implementing it with a `close()` that does not throw checked exceptions lets it also be used in `try ( ... )` (and here it is closed explicitly and via a shutdown hook). *Difference vs `Closeable`:* `Closeable extends AutoCloseable` and its `close()` throws `IOException`; `AutoCloseable.close()` throws plain `Exception`. The project chose `AutoCloseable` and *overrode* `close()` without `throws` → callers never need to catch anything on close.

```java
private final ServerSocket serverSocket;
```
- `java.net.ServerSocket` — the *listening* socket of the TCP server. `new ServerSocket(port)` (line 119) binds + listens **in the constructor** (fails fast: if the port is taken, the constructor throws `IOException` before any handler exists). Contrast `Socket` = one end of a *connection*; `ServerSocket` = the door that produces `Socket`s via `accept()`.

```java
private final ExecutorService clientPool;
...
this.clientPool = Executors.newCachedThreadPool();
```
- **`ExecutorService`** (`java.util.concurrent`) is the *interface* of the pooling framework; **`Executors`** is the *factory class* of ready-made implementations; **`newCachedThreadPool()`** returns a `ThreadPoolExecutor` with core pool size 0, **unbounded max pool**, 60 s keep-alive, `SynchronousQueue` — i.e. *one new thread per task while tasks arrive, reuse after 60 s*. Perfect fit: number of simultaneous workers is small and bursty (they connect on demand); a fixed pool of N would either idle threads or *reject* the (N+1)-th worker.
- **Why not `newFixedThreadPool`?** You would have to guess "max workers" in advance. **Why not manual `new Thread(...)` per accept?** You would pay thread-creation cost every connection and have no way to `shutdownNow()`/`awaitTermination()` on the fleet — the pool gives you a fleet handle, which `close()` uses (steps 4 + `awaitTermination`).

```java
private final Set<Socket> activeConnections = ConcurrentHashMap.newKeySet();
```
- **`newKeySet()`** (Java 8+, `java.util.concurrent`) returns a **`Set` view backed by a `ConcurrentHashMap`** — the standard "thread-safe set" idiom, because `ConcurrentHashMap` has no `newHashSet()` factory. *Why Set, not List?* Sockets are identified (duplicates meaningless), and `close()` iterates it once. *Why concurrent?* `activeConnections.add(clientSocket)` happens on the **accept-loop thread**, `remove(socket)` on the **handler thread** (finally block), and the whole-set iteration + clear in `close()` may run from a **third** thread. A `HashSet` there = concurrent-iteration corruption. *Why not `Collections.synchronizedSet(new HashSet<>())`?* That wrapper needs *external* synchronization around *multi-step* operations (iteration here is single-step so it would mostly work), but `ConcurrentHashMap.newKeySet()` is lock-free per operation and iteration is weakly consistent (never throws `ConcurrentModificationException`) — strictly better, and a one-liner.
- **`final` on the reference ≠ immutable contents:** the set object is fixed; elements are added/removed by other threads — that is exactly what `final` + a concurrent collection gives: *stable reference, safe mutation*.

```java
private final Set<ClientHandler> activeHandlers = ConcurrentHashMap.newKeySet();
```
Same rationale; used by `broadcastAbort` to fan the ABORT to every live connection, and `unregisterHandler` (called from the handler's `finally`) to prune. **Why a second set in addition to `activeConnections`?** Because the ABORT write needs the *writer*, which only the `ClientHandler` owns; the bare `Socket` cannot serialize a JSON message with its requestId semantics.

```java
private final AtomicBoolean closed = new AtomicBoolean(false);
```
- `close()` may be called from **three different threads**: a client-pool handler thread (via the one-shot shutdown thread), the JVM shutdown-hook thread (Ctrl+C), and the accept loop's own `finally` block. The **first** caller must do the shutdown, the rest must be no-ops:
```java
if (!closed.compareAndSet(false, true)) return;
```
  **This single CAS is the idempotency.** `volatile boolean` would give visibility but no *mutual exclusion of the transition* — two threads could both read `false` and both close. `synchronized` would also work but is heavier and couples `close()` to a monitor. *This is also why the class javadoc warns:* never call `close()` from a client-pool thread (step 4 awaits that pool's termination → self-deadlock) — hence the dedicated one-shot thread in `ClientHandler.finishRun` line 666.

```java
public void start() throws IOException {
```
- Guards: `closed.get()` → `IllegalStateException("already closed")`; `if (running)` → `"already running"`. **`running` is `private volatile boolean`** (line 69): written by `start()` (main thread, before blocking) and by `close()` (any thread). The accept loop `while (running) { serverSocket.accept(); }` — when `close()` sets `running=false` **and** closes the `serverSocket`, the *blocking* `accept()` on another thread throws **`SocketException`** (line 195, caught and swallowed when `!running`), and even if it did not, the loop condition re-checks `volatile running` and exits. Two independent stop mechanisms → the loop always ends.
- **`clientPool.execute(handler)`** (line 185) with the *try-catch of `RejectedExecutionException`* (line 186-193): a cached pool rejects only *after* `shutdown` — i.e. a worker connects during the shutdown race. The catch un-does the bookkeeping (removes handler + socket, closes socket) and **rethrows only if still running** — otherwise the rejection is part of a clean shutdown and must not crash the accept loop. This is a subtly-correct shutdown-tolerance pattern.

```java
public void close()
```
- Order matters (javadoc + code): 1) stop accepting (`serverSocket.close()`); 2) close every client socket (unblocks handlers **stuck in `reader.readLine()`** — a closed socket makes the blocking read throw EOF/IOException, that is the *unblock*); 3) `leaseScheduler.shutdown()` (no new scheduled runs; in-flight run finishes); 4) `clientPool.shutdown()` (accepted tasks run to completion, no new ones); then `awaitTermination` 5 s each, escalating to `shutdownNow()`.
- **`shutdown()` vs `shutdownNow()`** (the classic question): `shutdown()` = *graceful* — no new tasks accepted, already-submitted/completed-in-progress run to completion. `shutdownNow()` = *abrupt* — attempts to stop actively-executing tasks (interrupts them), returns the not-started tasks. The code's pattern — `shutdown()` then *wait*, then `shutdownNow()` on timeout — is the **standard "graceful first, force second" idiom**.

```java
private void awaitTermination(ExecutorService executor, String name) {
```
- `executor.awaitTermination(5, TimeUnit.SECONDS)` **blocks the `close()`-calling thread** until the pool is done or the deadline passes. `InterruptedException` path: `shutdownNow()` **and then** `Thread.currentThread().interrupt()` — the interrupt flag is *re-set* after handling, because clearing it silently would lose the interrupt for whoever interrupted us (cooperative cancellation contract).

**The lease scheduler block (the periodic "heartbeat scan"):**
```java
private final ScheduledExecutorService leaseScheduler = Executors.newSingleThreadScheduledExecutor();
...
leaseScheduler.scheduleWithFixedDelay(() -> { ... },
        LEASE_CHECK_INTERVAL, LEASE_CHECK_INTERVAL, TimeUnit.MILLISECONDS);
```
- **`ScheduledExecutorService`** extends `ExecutorService` with *time-based* scheduling. **Why a scheduler instead of a plain `Thread` with `while(true){ scan(); Thread.sleep(20); }`?** (a) you get a real *thread of the concurrency framework* you can `shutdown()`/`awaitTermination()` in `close()`; (b) `scheduleWithFixedDelay` measures the delay from *completion* of each run, so a slow scan cannot cause overlapping executions (whereas `scheduleAtFixedRate` fires on a fixed grid and can pile up or overlap if a run is slow; and a manual sleep loop has no fleet lifecycle). The single thread also makes `detectDeadWorkers` single-threaded — recall that `isWorkerDead()` relies on that.
- `scheduleWithFixedDelay(runnable, initialDelay, delay, unit)`: initialDelay = 20 ms (first scan ~immediately — "start detecting dead workers immediately"), then every 20 ms a **fixed delay after the previous run finished**. The lambda is a `Runnable` (no result needed — `scheduleWithFixedDelay` returns a `ScheduledFuture<?>` that is discarded here).
- **Why 20 ms?** The lease is 10 000 ms; a 20 ms scan means an expired lease is reclaimed within ~20 ms of expiry — the fault-tolerance granularity. `HEARTBEAT_DEAD_AFTER_MS = 7_000` (3+ missed 2 s pings) — the constant's comment says it **must stay above the worker's heartbeat interval** (2 s) — a *tuned invariant*, good to mention.

**`broadcastAbort` (line 274-280):**
```java
void broadcastAbort(String reason) {
    Message abort = new Message(MessageType.ABORT, UUID.randomUUID().toString(),
            MAPPER.createObjectNode().put("message", reason));
    for (ClientHandler handler : activeHandlers) handler.pushAbort(abort);
}
```
- Package-private (no modifier) — used only by `ClientHandler` in the same package.
- `MAPPER.createObjectNode()` builds an empty `ObjectNode`; `.put("message", reason)` **returns the same node** (Jackson `put` is fluent) → the expression is the payload itself.
- Iterating `activeHandlers` (a `ConcurrentHashMap` key-set): weakly consistent — a handler removed during iteration is either seen or not; `pushAbort` is safe on either state (null-writer check). **The *same* `Message` object is sent on up to N sockets** — safe because `toJson()`/write is side-effect-free on the node, and each `sendMessage` is synchronized on its *own* handler.

**Constructor validation (lines 93-105):** `Objects.requireNonNull` ×4; `leaseDuration > 0`; `targetHash.length == 32` (32 bytes = 256 bits — the *definition* of SHA-256 output size — a nice detail); then **`this.targetHash = targetHash.clone();`** — a **defensive copy**: the caller passed a `byte[]` (arrays are mutable); copying means a later `targetHash[0] = 0` in `Main` cannot corrupt the server. Same idiom in `ClientHandler` constructor line 120.

## 3.15 `coordinator.ClientHandler` — one Runnable per worker connection

**Declaration:** `public class ClientHandler implements Runnable`
- **Why `implements Runnable` and not `new Thread(...)`?** The handler *is* a task; the *pool* supplies the thread. This is the core of the Thread vs Runnable question: `Thread` couples task + execution; `Runnable` (a **functional interface** — one abstract method `run()`) is just the *work description*; `executor.execute(runnable)` lets a pool thread (which exists independently of the task) run it. A pool thread can run handler #1, then after 60 s idle, handler #2.
- **13-argument constructor** — dependency injection by plain constructor parameters: every collaborator is *passed in* (chunkManager, registry, state, stats, server back-reference...). The class never `new`s a collaborator itself → **testable** (you can inject fakes) and **explicit**. *The alternative the project rejected:* a static/global server object the handler queries — hidden coupling.

**`run()`** (line 142-212) — the whole connection lifecycle:
- **Reader/writer as *fields*, not locals** (line 63-67, 145-147): the terminal ABORT broadcast (`pushAbort`) may write on `writer` **from another handler thread** while `run()` is blocked in `reader.readLine()` on *this* thread — so the writer must be reachable as a field. They are plain fields (not volatile) because the *publication* happens via the pool's `execute` (happens-before of task submission) and the *use* in `pushAbort` is guarded by the method being `synchronized` (see below).
- **`while ((line = reader.readLine()) != null)`** — the read loop of the whole protocol; `null` = EOF = peer closed.
- **Inner try/catch around `Message.fromJson`:** a *malformed line* must **not** kill the connection — the handler answers `sendError(...)` and keeps reading (line 167-175); only an `IOException` (line 177) ends the connection. *This is a deliberate robustness choice: one garbage line ≠ dead worker.*
- **The `finally` (line 179-211)** executes *always*: close reader, writer, socket (each in its own try — closing one failing must not skip the others); **`workerRegistry.remove(workerId)`** — *self-cleaning* registry: even if the worker vanishes abruptly, its registration is removed, and its chunks will be recycled by the **lease sweep** (that is the fault-tolerance loop: remove from registry → leases expire → chunks requeue). Then `activeConnections.remove(socket)` + `server.unregisterHandler(this)` — the handler prunes *itself* from the server's sets.

**`handleMessage`** — a `switch` on `message.getType()` (enum switch). **Q: why a switch dispatcher and not polymorphism?** Because the *type* is on the wire as a string-enum inside a **single** `Message` class (one envelope for everything) — the `Message` type is the same for all 11 kinds, so runtime type dispatch (virtual call) is impossible; a dispatch on the *type field* is the natural pattern. (Polymorphism would require 11 subclasses of `Message` + Jackson `@JsonTypeInfo`.)

**`handleRegister`** (line 271-327) — exact flow:
1. `if (workerId != null) sendError(...)` — *one worker per connection* (handler-local `workerId` field acts as the state).
2. Payload validation with the **Jackson tree API**: `payload.hasNonNull("hostname")`, `payload.get("threadCount")`, then `threadCountNode.isIntegralNumber() && threadCountNode.canConvertToInt()` — two-stage check: is it a *number without fraction*? and is it in `int` range? `asInt()` only then. **Why this care?** A lying/buggy worker sending `"threadCount": "many"` or `1e9` must get a clean ERROR, not an `IllegalStateException` deep in pooling code.
3. `String deviceType = payload.hasNonNull("deviceType") ? payload.get("deviceType").asText() : "UNKNOWN";` — a **ternary (Elvis-style)** with a default.
4. Mobile detection: `payload.path("mobile").asBoolean(false)` — note **`path` not `get`**: `path` never throws/returns null (missing → `MissingNode`, `asBoolean(default)` → default). `||` short-circuits over the device label.
5. `workerRegistry.register(hostname, deviceType, threadCount, socket.getRemoteSocketAddress().toString())` — the `toString()` of an `InetSocketAddress` is the `/host:port` form; that string is also what `MonitorServer` later splits on `lastIndexOf(':')`.
6. Reply: `MAPPER.createObjectNode()` + `put` ×4 (workerId, **targetHashHex** — the *run definition pushed down*, charset, passwordLength) → `sendMessage(REGISTER_ACK, message.getRequestId(), responsePayload)`.
7. **`try/catch IllegalArgumentException`** around the registry call: validation failures become ERROR *messages*, not exceptions escaping `run()`.

`String.format(...)` for the assignment log (line 399-404): `String.format` (static, `java.lang.String`) builds the string *before* print; contrast plain string concatenation — `format` is used where the same line is logged in a uniform style with `%d` conversions.

**`handleChunkRequest`** (line 342-420) — **the heart of the concurrency design; dissect it:**
```java
synchronized (coordinatorState) { ... build response ... }      // ① lock
if (runDone) finishRunIfFirst(RunOutcome.NOT_FOUND);            // ② no lock, after
sendMessage(responseType, ...);                                 // ③ socket I/O outside lock
if (assignmentLog != null) System.out.println(assignmentLog);   // ④ even logging outside
```
- **Why build the response *under* the lock but *write* outside?** Under the lock the decision reads consistent state (is password found? which chunk to assign?). If the *socket write* happened under the lock, one slow/lost worker would hold the global coordination lock the entire time it blocks on TCP — every other worker's REQUEST_CHUNK would queue. So: **decide under the lock, communicate outside it.** That is the "do not do blocking I/O under a lock" rule, stated as an invariant in the Javadoc (line 338-340, 355-356).
- Decision order (javadoc lines 332-336): 1. found → `ABORT`; 2. PENDING exists → `CHUNK_ASSIGNMENT`; 3. no pending *and* finished==total → `DONE` (plus a local flag `runDone = true` that, **after** the lock, triggers the exactly-once terminal cleanup); 4. otherwise → `WAIT`.
- **A subtle correctness point:** between releasing the lock and `sendMessage`, another worker may have completed the last chunk. No harm possible in either order because the terminal state is idempotent (`finishRunIfFirst` CAS), and `WAIT`/`DONE` to a worker whose last chunk finished in the meantime is still a *valid* protocol reply — it just loops.
- The payload building uses `assignment.getLease().getGeneration()` / `getExpiresAt()` — the **fencing fields cross the wire** so the worker can echo them back in the result.

**`handleChunkResult`** (line 439-582) — the longest method; the validation ladder:
1. `if (coordinatorState.getOutcome() != null)` — **lock-free fast path** (atomic get): a late result after a terminal outcome is acknowledged (`RESULT_ACK{accepted=false}`) and *dropped* — politeness + clean worker shutdown.
2. Four **`hasNonNull`** payload checks → one `sendError`.
3. `!workerId.equals(payload.get("workerId").asText())` → a connection may report **only for its own registered id**.
4. **Explicit type checks**: `chunkIdNode.isIntegralNumber() && canConvertToLong()`, same for `generation`, `foundNode.isBoolean()`. `canConvertToLong()` = "value fits `long` without loss" (a 9223372036854775808 would fail, `asLong()` would silently wrap). `isBoolean()` rejects `"true"` as a string. **These guards exist because an unchecked `asLong()` on a too-big number silently wraps in Jackson.**
5. `hash` re-verification (line 518): `if (found && !HashingService.matches(password, targetHash)) sendError(...)` — **trust nothing the worker says**: the coordinator independently computes SHA-256 of the claimed password. A *buggy or malicious* worker cannot win the run. (This is the "server-side re-verification" exam point.)
6. **The atomic state update:**
```java
synchronized (coordinatorState) {
    chunkManager.completeChunk(chunkId, workerId, generation);  // -> Chunk.complete -> validateLease
    if (found) passwordRecorded = coordinatorState.reportPassword(password); // CAS
}
```
   `completeChunk` throws `IllegalStateException` (caught at line 563) if the lease is stale (reassigned after a requeue) — that is the **fencing payoff**: a slow worker's *delayed* result is rejected even though the worker is alive and honest.
7. `runStats.recordResult(workerId, candidates)` **after** the lock, using only *accepted* work (`completedCandidates`-style accounting, via `chunkManager.getChunkCandidates`).
8. `RESULT_ACK` is sent **after** the atomic update — the worker only proceeds on a state the coordinator actually committed.
9. **`if (passwordRecorded) finishRunIfFirst(RunOutcome.found(password));`** — the CAS-winner (exactly one cluster-wide) triggers the terminal cleanup outside the lock.

**`finishRunIfFirst`** (line 592-597): the name says it — `if (!coordinatorState.setOutcome(outcome)) return;` — the `compareAndSet(null, outcome)` gate makes the body **exactly-once** under any race (two workers both "notice the end" in the same instant: both call, one wins).

**`finishRun`** (line 616-673): order documented in the Javadoc:
1. `chunkManager.cancelAll()` — **freezes** the queue (no more assignments/requeues while summary prints); returns the cancel count for the summary line.
2. `if (outcome.found()) server.broadcastAbort(...)` — pushes ABORT to all live workers *now* (low-latency stop, PDF requirement) — the `close()` that follows is the safety net.
3. The summary: `System.out.printf` per line — `printf` (formatted) vs `println`; wall-time via `System.nanoTime() - startWallTimeNs` **divided by `1_000_000_000.0`** — **nanoTime is monotonic** (unaffected by wall-clock adjustments — the *right* clock for durations), and the numeric literal with underscores `1_000_000_000` (Java 7+ digit separators) + `.0` makes it a **double** constant so the division is floating-point (`/` on two longs would truncate).
4. `for (var entry : runStats.snapshot().entrySet())` — the `var` (Java 10) local type inference on a **`Map.Entry<String, WorkerStats>`**; the `runStats.snapshot()` is the copied map (iterate the copy, not the live one). `entry.getKey()`/`entry.getValue()` accessors.
5. **The deadlock-avoidance shutdown thread** (line 666-672):
```java
new Thread(() -> { try { server.close(); } catch (Exception e) {...} }, "coordinator-shutdown").start();
```
   `finishRun` runs on a **client-pool thread**. `close()` step 4 = `clientPool.shutdown()` + `awaitTermination` — a pool thread calling close would wait for *its own pool* to drain, and its *own task never finishes* → deadlock. So a *foreign* one-shot `Thread` does it. `new Thread(lambda, name)` — a `Thread(Runnable, String)` constructor with a **lambda** (Runnable is a functional interface). *Named* thread = appears in thread dumps as `coordinator-shutdown` — operational hygiene worth mentioning.

**`pushAbort`** (line 687-703): null-check on `writer` (handler that never started / already finished — nothing to push), then `sendMessage(...)` — and note the **cast**: `(ObjectNode) abort.getPayload()` — downcast from the `JsonNode` field type to `ObjectNode` because `sendMessage`'s parameter is `ObjectNode`. Safe: the ABORT *was built* with `createObjectNode()`. A cast a professor may ask about: "why not change `getPayload()`'s return type?" — because the *inbound* payload (JSON tree) is genuinely any node type; only the *outbound* builder path needs `ObjectNode`.

**`sendMessage`** (line 721-726):
```java
private synchronized void sendMessage(MessageType type, String requestId, ObjectNode payload) throws IOException {
```
- **`synchronized` *on the method* = locked on `this` (the handler instance).** Writer contention: this handler's own reply thread **and** another handler thread (via `broadcastAbort` → `pushAbort`) may write the same `BufferedWriter` simultaneously. Locking per-handler (not a global lock) means worker A's abort never blocks worker B's reply. **This is "synchronize on the finest correct object"** — a classic exam point.
- **One JSON line = `write(json); newLine(); flush()`** — flush per message: TCP is a byte stream; without `flush()`, the worker might wait for buffer-full before seeing its reply. `BufferedWriter` default buffer is 8 KB (`java.io.BufferedWriter()` no-arg constructor).
- `Message response = new Message(...)` → constructor *validates*; `toJson()` *validates again* — cheap, and the invariant "nothing invalid ever leaves this class" holds by construction.

## 3.16 `coordinator.MonitorServer` — the HTTP dashboard (bonus A)

```java
public class MonitorServer implements AutoCloseable {
    private final HttpServer server;
    private final java.util.concurrent.ExecutorService httpExecutor;
```
- **`com.sun.net.httpserver.HttpServer`** — a *minimal* HTTP server shipped in the JDK (module `jdk.httpserver`). Key API:
  - `HttpServer.create(new InetSocketAddress(port), 0)` — bind + listen; second arg = backlog (0 = default).
  - `server.createContext("/stats", this::handleStats)` — a **method reference** to `handleStats(HttpExchange)`; `HttpHandler` is a **functional interface** (`void handle(HttpExchange)`), so the method reference is a valid `HttpHandler`.
  - `server.setExecutor(httpExecutor)` — a fixed 2-thread pool (why 2? page + `/stats` are the only two request types; one thread would serialize them). **JDK quirk worth knowing:** `HttpServer.stop()` does *not* shut down a *custom* executor, which is why `close()` calls `httpExecutor.shutdown()` explicitly (Javadoc lines 44-50) — otherwise its non-daemon threads keep the JVM alive after the run.
- **The `synchronized` on `buildStatsJson()`** (line 141): not for protocol safety (the monitor takes *no other* locks) but so that a *single* `/stats` request is internally consistent (one snapshot of stats/chunks/state taken together). Cheap, since it rarely runs.
- **`exchange.sendResponseHeaders(200, body.length)`** — the *body length* (not -1) is sent because we know the exact byte count beforehand — that enables HTTP chunkless framing.
- **HTML as a text block** (`"""..."""`, lines 226-717): a ~500-line HTML/JS/CSS literal. Java text block = raw literal with common-indent stripping; no interpolation needed because all data flows at runtime through the embedded `fetch('/stats')` JS. This is a *good* use of text blocks (long literal, would otherwise be 500 `+`-joins or an external resource).

## 3.17 `worker.Worker` — the local parallel engine

```java
public class Worker implements AutoCloseable {
    private final String workerId;
    private final int threadCount;
    private final ExecutorService executor;
    private volatile AtomicBoolean activeCancellation;
```
- **`executor = Executors.newFixedThreadPool(threadCount)`** — the *exact line where local parallelism is created*. `newFixedThreadPool` = core==max==`threadCount`, unbounded `LinkedBlockingQueue`, non-daemon (so an unfinished pool keeps the JVM alive — hence the explicit `close()`). **Reused across all chunks of the worker's lifetime** (Javadoc line 18-19) — thread startup cost paid once.
  - *Why fixed, not cached?* Hash throughput scales with *concurrent hashes*; the pool size is the user's tuning knob (CLI arg, default `availableProcessors()`). A cached pool would spawn threads per task (here: `threadCount` tasks per chunk) → unbounded growth to exactly `threadCount` anyway, plus churn.
- **`volatile AtomicBoolean activeCancellation`** — a *reference* to a per-chunk flag, republished each chunk. `volatile` on the *reference* so `cancelCurrentChunk()` (called from the worker's socket-reader thread) sees the *latest chunk's* flag. **Why an AtomicBoolean instead of a volatile boolean?** `cancelCurrentChunk` does `cancellation.set(true)` and the hash threads do `cancelled.get()` — only visibility needed, but the *same object* is also the `found`-style shared stop condition passed to `searchRange`, whose contract uses `AtomicBoolean` uniformly, and `found` genuinely needs **`compareAndSet`** (exactly-one winner per worker). Using `AtomicBoolean` for both keeps the `searchRange` signature `(..., AtomicBoolean found, AtomicBoolean cancelled)` uniform.
- **`cancelCurrentChunk()`**: `AtomicBoolean cancellation = activeCancellation;` — **a local snapshot of the volatile read** (read once, use again) — then `if (cancellation != null) cancellation.set(true);`. The snapshot idiom prevents a *different* chunk's flag from being captured between the null-check and the `set` (chunk finished, field became null, next chunk started). No synchronization needed, just the volatile field + local copy.

```java
public String processChunk(Chunk chunk, PasswordGenerator generator, byte[] targetHash)
        throws InterruptedException, ExecutionException {
```
- **The parallel fan-out (THE answer to "where exactly is parallel execution implemented"):**
  1. Split `[start, end)` into `threadCount` contiguous slices: `chunkSize = total / threadCount; remainder = total % threadCount`; slice `i` gets `chunkSize + (i < remainder ? 1 : 0)` — the classic even split with remainder distributed one-by-one (no gaps, no overlaps).
  2. Shared flags: `AtomicBoolean found`, `AtomicBoolean cancelled`; `activeCancellation = cancelled` (publish to the reader thread).
  3. **`CompletionService<String> completion = new ExecutorCompletionService<>(executor);`** — wraps the pool so *completed* task results arrive in a queue **in completion order, not submission order**. `Submit(String)` returns a `Future<String>`.
  4. Submit **one task per slice** as a lambda (a `Callable<String>` because it *returns* the found password or null):
```java
futures.add(completion.submit(() -> {
    ...
    return HashCracker.searchRange(taskStart, taskEnd, generator, targetHash, found, cancelled);
}));
```
     The lambda captures `workerId`, `taskStart`, `taskEnd`, `found`, `cancelled`, `targetHash`, `generator` — all *effectively final*.
  5. **Reap:** `for (...) { String result = completion.take().get(); if (result != null) { cancel all futures; return result; } }` — `take()` **blocks** until *some* task completes (the first finisher); if it found the password, `future.cancel(true)` interrupts the siblings (`true` = interrupt their threads). **Why `CompletionService` instead of holding the `List<Future>` and calling `futures.get(i).get()` each?** `list.get(i).get()` waits for task *i* specifically — so if task #1 is slow, you block on it even though task #4 already found the password. `CompletionService.take()` returns whoever is *done* — the found password surfaces with zero extra delay. *This is the precise "why CompletionService" answer.*
  6. The `finally { activeCancellation = null; }` detaches the flag so `cancelCurrentChunk()` is safe between chunks.

- **`Future#get` + `ExecutionException`:** the checked exceptions declared on `processChunk` (`throws InterruptedException, ExecutionException`) come from `completion.take()` (InterruptedException) and `Future.get()` (ExecutionException wrapping a runtime exception thrown inside the task). Both are caught (line 130) to *cancel all siblings* before rethrowing — no orphaned hashing threads.

## 3.18 `worker.HashCracker` — the hot loop
```java
public final class HashCracker {
    private HashCracker() {}
```
- **Utility-class idiom:** `final` class (no subclassing) + **private constructor** (no instances) → a namespace for static methods.
```java
public static String searchRange(long start, long end, PasswordGenerator generator,
                                 byte[] targetHash, AtomicBoolean found, AtomicBoolean cancelled) {
    for (long i = start; i < end; i++) {
        if (found.get() || cancelled.get() || Thread.currentThread().isInterrupted()) return null;
        String password = generator.indexToPassword(i);
        if (HashingService.matches(password, targetHash)) {
            if (found.compareAndSet(false, true)) return password;
            return null;
        }
    }
    return null;
}
```
- **The three exit checks each iteration** (line 49): `found` (someone found it), `cancelled` (ABORT/EOF → `cancelCurrentChunk`), `Thread.currentThread().isInterrupted()` (pool shutdown or `future.cancel(true)`). Checking *each* hash (~microseconds) means a found/cancelled run stops within **one hash iteration** — the "low latency global cancellation" requirement, *implemented as a polled flag, not a thread kill*.
- **`found.compareAndSet(false, true)`** as the *winner* test: two threads in the same worker can hash the same... no — slices are disjoint, but *the coordinator* can reassign; more relevantly, if two threads somehow reach a match, exactly **one** gets the password and the other returns null. The CAS is the "exactly one winner" at the *worker* level (mirroring the coordinator-level CAS in `CoordinatorState`).
- **Stateless static method** → the class is thread-safe by construction (no mutable fields). **Q: why pass everything as parameters (generator, target, flags) instead of instance fields?** An instance shared by threads needs those fields immutable/final/volatile anyway; passing them makes the thread-safety obligation *explicit in the signature* and allows the `found`/`cancelled` flags to be **per-chunk** (fresh each `processChunk`).

## 3.19 `worker.WorkerClient` — the worker main + transport

**Declaration:** `public class WorkerClient implements AutoCloseable`, and it *also* contains `main` (the worker entry). Both roles in one class.
```java
private final Socket socket;
private final BufferedReader reader;
private final BufferedWriter writer;
private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();
private volatile boolean runEnded;
private volatile Runnable cancellationHook;
private Thread readerThread;
private volatile long activeChunkId = -1;
private volatile long activeGeneration = 0;
private Thread heartbeatThread;
private volatile boolean heartbeatStopped;
```
- **`BlockingQueue<Message> inbox = new LinkedBlockingQueue<>()`** — the *inbox* between the reader thread and the main work loop. Unbounded → `offer()` (reader) never blocks → the reader thread can never be stalemated by a slow main loop; the *consumer* (`receive()`) does the blocking with a timeout. **Why a queue and not direct hand-off?** Decouples two different *pacing* domains: the socket delivers whenever TCP delivers; the main loop consumes only between chunks. The queue is the buffer that lets cancellation (on the reader thread) preceed main's next check.
- **`volatile Runnable cancellationHook`** — installed by main (`setCancellationHook(worker::cancelCurrentChunk)`), invoked by the reader thread on ABORT/EOF. `Runnable` is a **functional interface**; the **method reference** `worker::cancelCurrentChunk` compiles to a tiny adapter calling that no-arg public method. *This is the "dependency injection via hook" pattern — the transport class knows nothing about hashing; it just invokes a callback.*
- **`volatile long activeChunkId` / `activeGeneration`** — published by main (`setActiveChunk`), read by the heartbeat thread every 2 s. `volatile` = visibility (no RMW, so no atomics needed).
- **POISON sentinel** (line 55-58): a *constant* `Message` used as the "connection closed" marker in the inbox; `receive()` returns null when it sees `POISON` (by identity `==` — line 277: `message == null || message == POISON`). **Q: why a sentinel instead of a special flag?** Because `receive()` can only return `Message` or null; the *cause* (ABORT message vs EOF) matters: on EOF there is no message to deliver, but the main loop must still break out — the POISON is that "synthetic message." A `null` return alone couldn't distinguish "queue empty after timeout" (→ null too) from "run ended." *Actually* the timeout returns null *without* POISON, and POISON → null return *with* `runEnded` already set — the main loop then checks `isRunEnded()` context. A good detail.
- **`CONNECT_TIMEOUT_MS = 5_000`**, **`READ_TIMEOUT_MS = 15_000`**, **`HEARTBEAT_INTERVAL_MS = 2_000`** — `static final` int/long constants with digit-underscore separators (`5_000` = 5000, Java 7+ readability).

**Constructor:** `Socket socket = new Socket();` then **`socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);`** — a *non-blocking-timeout* connect (the 3-arg `connect` with timeout) — without it, a blackholed host would hang forever. On `IOException`, the socket is closed and the original exception **rethrown with a SUPPRESSED** close-exception (`e.addSuppressed(closeError)` — the standard "don't lose the second exception" pattern, Java 7+: the close failure is *attached* to the primary exception as a suppressed exception and reported with it).

**`start()`** (line 131-135): `readerThread = new Thread(this::readLoop, "worker-socket-reader"); readerThread.setDaemon(true); readerThread.start();` — **manual `Thread` + method reference + `setDaemon(true)`**: daemon = *non-blocking JVM exit* — if the main work loop finishes, the JVM exits without waiting for the reader (which is blocked in `readLine()`). **Q: daemon vs non-daemon?** A non-daemon reader would keep the JVM alive forever after main exits (blocked read on an open socket). The heartbeat thread is also daemon for the same reason.

**`startHeartbeats(String workerId)`** (line 161-187): a lambda `() -> { while (...) { send(HEARTBEAT); Thread.sleep(2000); } }` run in a daemon Thread. **Q: why a *thread + sleep* for heartbeats instead of the `ScheduledExecutorService`?** (a) it's one periodic task; a scheduler would add a pool of threads; (b) the loop *needs* per-iteration state checks (`!heartbeatStopped && !runEnded && !socket.isClosed()`) and a *fire-and-forget* semantics with `catch IOException → break` (socket dead → stop). `Thread.sleep` is *interruptible*; an `InterruptedException` restores the flag (`Thread.currentThread().interrupt()`) and breaks. This is a *simple periodic task*, so a plain thread is the lighter hammer.

**`readLoop()`** (line 196-223): the reader-thread main body — `while ((line = reader.readLine()) != null)` → `Message.fromJson`. On **ABORT**: `onRemoteEnd()` (sets `runEnded=true`, invokes `cancellationHook`) + `deliver(message)` (so the main loop *also* sees the ABORT as a message and can report it). On **EOF** (readLine null) or **IOException**: `onConnectionEnd(...)` → `onRemoteEnd()` + `inbox.offer(POISON)`. **This read loop is the *entire* receiver side of the worker**; the main loop then just drains the inbox.

**`send(Message)`** (line 258): `synchronized` on the *instance* — the worker's outgoing messages are serialized per-connection (the *main* thread sends REGISTER/REQUEST/RESULT, the *heartbeat* thread sends HEARTBEAT — *two threads writing one socket*, hence the sync). **Q: why synchronized and not a queue?** The heartbeat and main sends are *independent* message types; the protocol on the wire only needs *each line to be intact* — per-connection synchronization guarantees that. A send-queue would add latency for zero correctness gain (the heartbeat doesn't need to be *ordered* before the next result — one-way, no ack).

**`receive()`** (line 274-285): `inbox.poll(READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)` — a *timed* poll: blocks up to 15 s for a reply; on **timeout** returns null *without* POISON (the main loop treats it as "coordinator unresponsive" and exits, line 438-441). **`InterruptedException`** → restore flag + throw `IllegalStateException` (line 281-283) — you cannot *ignore* an interrupt in a loop that should be responsive.

**`main(String[] args)`** (line 341-562) — the worker entry:
- **CLI parsing via `args.length > N`**: host (default `127.0.0.1`), port (5000), `threadCount` (default `Runtime.getRuntime().availableProcessors()` — **`Runtime.availableProcessors()`**: the JVM's view of CPU count), deviceType (default `LAPTOP`), mobile flag (`Boolean.parseBoolean(args[4])` — note: any string other than `"true"` (case-insensitive) → false, so `null` arg → false).
- **`try (WorkerClient client = new WorkerClient(host, port)) { ... }`** — **try-with-resources** on `WorkerClient` (works because it implements `AutoCloseable`); `client.close()` is called automatically at the end of the block, *even on exception*.
- **The work loop** (line 425-546): `while(true)`:
  - `client.setActiveChunk(-1, 0)` (report idle to heartbeats).
  - Build `REQUEST_CHUNK` payload, `client.send(...)`, `client.receive()` (in a try/catch for `TimeoutException` → break).
  - `switch (response.getType())`: `WAIT` → `Thread.sleep(500); continue;` (poll again shortly); `DONE`/`ABORT` → break; `ERROR` → throw `IllegalStateException`; `CHUNK_ASSIGNMENT` → decode payload (`p.path("chunkId").asLong()` etc.), `new Chunk(chunkId, start, end)`, `setActiveChunk(chunkId, generation)`, time the chunk with `System.nanoTime()`, call `worker.processChunk(chunk, generator, targetHash)`, check `client.isRunEnded()` (skip reporting if cancelled), build `CHUNK_RESULT` payload (echo back workerId/chunkId/generation + found + password), send, `receive()` the `RESULT_ACK`, `totalChunksProcessed++`, `if (foundPassword != null) break;`.
- **The `finally`** (line 551): `worker.close()` — *always* hands the local thread pool back, even on an error path.
- **`localHostname()`** (line 313-319): `InetAddress.getLocalHost().getHostName()` with `UnknownHostException` → `"worker"` (best-effort).

## 3.20 `hashing.HashingService` — SHA-256 with a ThreadLocal

```java
public final class HashingService {
    private HashingService() {}

    public static final ThreadLocal<MessageDigest> DIGEST = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    });
```
- **The #1 crypto-concurrency fact in the project:** **`MessageDigest` is NOT thread-safe** (it mutates internal state across `update`/`digest`). Two options the project *did not* choose: (a) `synchronized` per digest call — one lock serializes all hashing threads → *kills* the parallel speedup; (b) a fresh `getInstance` per hash — an allocation + provider lookup per candidate. Chosen: **`ThreadLocal<MessageDigest>`** — *one digest instance per thread*, created lazily, never shared → **zero locks, zero per-hash allocation**. This is the canonical answer to "how do you make a non-thread-safe object fast in a thread pool."
- **`ThreadLocal.withInitial(Supplier<T>)`** (Java 8+): a factory form — the `Supplier` lambda runs the *first time* `get()` is called *on that thread*, and its value is cached for that thread's lifetime. Contrast `new ThreadLocal<>()` with a manual `if (get()==null) set(...)` — racy in a naive form. The lambda throws `NoSuchAlgorithmException` (checked) so it is wrapped in a **runtime** `IllegalStateException` (a checked exception cannot escape a `Supplier.get` that declares none).
- **`static final`** on `DIGEST`: one ThreadLocal per *class*; each thread sees *its own* digest instance via `.get()`.
```java
public static byte[] sha256(String password) {
    MessageDigest digest = DIGEST.get();
    digest.reset();
    return digest.digest(password.getBytes(StandardCharsets.US_ASCII));
}
```
- **`digest.reset()` is MANDATORY** (Javadoc line 44-48): `MessageDigest` *accumulates* all input ever fed to it — without `reset()`, hash #2 would be SHA-256(input1 + input2). This is a classic bug; the call is on *every* use.
- **`StandardCharsets.US_ASCII`**: the charset keyspace is `a-z0-9` — pure 7-bit chars — so `US_ASCII` is the *fastest, most correct* encoding (one byte per char, no multi-byte UTF-8 sequences, no platform-default surprises). `getBytes()` without a charset = platform default = a portability bug waiting to happen.
- **`matches`** (line 38-40): `MessageDigest.isEqual(sha256(password), targetHash)` — **`MessageDigest.isEqual`** (`java.security`) is a **constant-time** byte-array comparison (no early exit on first mismatching byte → resists timing side channels). *Alternative:* `Arrays.equals` — correct but *early-exit*; for a local cracker the difference is immaterial, but using `MessageDigest.isEqual` is the *textbook-correct* choice for hash comparison, and it is in the `java.security` package you already imported.
- **`targetToBytes`** (line 30-35): `HexFormat.of().parseHex(target)` — **`java.util.HexFormat` (Java 17)**: the modern hex utility. Length validated explicitly first (`64` chars = 32 bytes) so the error message names the contract. *Old way:* `DatatypeConverter.parseHexBinary` (legacy) or manual `Integer.parseInt(str.substring(i,i+2),16)` in a loop.

## 3.21 `hashing.PasswordGenerator` — index ↔ password (base-N odometer)
- `public final class`, four `final` fields, one constructor, two public methods — **immutable value object**, "one instance shared by all worker threads" (Javadoc line 16-17). Immutable → *trivially* thread-safe (no state to race on).
```java
public String indexToPassword(long num) {
    char[] password = new char[length];
    for (int i = length - 1; i >= 0; i--) {
        password[i] = charset.charAt((int) (num % charsetSize));
        num /= charsetSize;
    }
    return new String(password);
}
```
- **The algorithm:** base-`N` decomposition of the index with the *first* charset character as the **least-significant digit** (LSB-first odometer). Index 0 → every digit 0 → the all-`'a'` string `"aaaaa"` (= `Target_AAAAA` at index 0). Index `N^L−1` → all digits `N−1` → `"99999"`. This is *exactly* why `TARGET_AAAAA` is "first index (0)" and `TARGET_99999` is "last index" (Config Javadoc) — the two boundary test vectors are *defined* by this mapping.
- **`new char[length]`** — a *char array* (not a StringBuilder): the loop fills from the *end* (most-significant position last), which is natural for division-from-the-right. `new String(char[])` builds the result — *one allocation* per candidate, unavoidable (the result is a new string each time). *Alternative the professor may raise:* a `StringBuilder` loop with `insert(0, ...)` — *worse* (O(L) insert per char). Or precomputing digit strings — more memory, same asymptotic. The char[] is the tight form.
- **`charset.charAt(index)`** vs `charset.charAt` on the *decomposed* digit: `num % charsetSize` gives the digit 0..N-1; `charAt` maps digit→character. `(int)` cast because `num` is `long`, `charAt` takes `int` — the digit is `< 2^31`, cast is lossless.
- **`getTotalCombinations()`** — returned from a `final` field computed in the constructor (loop ×, not `Math.pow`, same integer-math reason as `Config.totalCombinations`). *Why recompute in `Config.totalCombinations()` too instead of calling the generator?* Because `Config` exists *before* any generator (the coordinator builds `Config` first, and needs the total to split chunks); the worker builds a generator *from* the REGISTER_ACK. Two owners of the same formula, one per side.

## 3.22 `Main` — the coordinator entry point
```java
public class Main {
    private static final int PORT = 5000;
    private static final String TARGET_HEX = TARGET_99999;   // via static import
    private static final String CHARSET = Config.CHARSET_DEFAULT;
    private static final int PASSWORD_LENGTH = Config.LENGTH_DEFAULT;
    private static final long LEASE_DURATION = 10_000L;
    private static final long TARGET_CHUNK_COUNT = 100L;
```
- **Seven `private static final` constants** — *the single place to configure a run*. `static` = run-level (not per-instance; `Main` has no instances anyway). `final` = compile-time constant (note: `TARGET_99999` is itself a compile-time constant String, so `TARGET_HEX` *inlines* it; `CHARSET_DEFAULT` likewise — a professor asking "can I edit only Config and recompile?" gets the constant-inlining answer: recompile everything).
- `10_000L` — the **`L` suffix** is *required* for a `long` literal beyond `int` range and conventional for readability (`10000` alone is an `int`; `10_000L` is unambiguously a long).
```java
long chunkSize = Math.max(1L, Math.ceilDiv(totalCombinations, TARGET_CHUNK_COUNT));
```
- **`Math.ceilDiv(int,int)/(long,long)`** (Java 18): *integer* ceiling division — `ceilDiv(a,b) = (a + b - 1) / b` semantics without overflow. **Why not `(int) Math.ceil((double) total / 100.0)`?** Floating-point division loses precision for keyspace sizes near `2^53` — `ceilDiv` is exact integer math. This is a *very* answerable "why this method" line.
- `new Config(...)` → `config.totalCombinations()` → **`if (totalCombinations <= 0) throw new IllegalStateException(...)`** — *illegal state* (a computed value that should be positive isn't) vs `IllegalArgumentException` (a *caller* passed something wrong). The distinction is deliberate and exam-worthy.
- **`Runtime.getRuntime().addShutdownHook(new Thread(server::close));`** (line 71): **`Runtime`** (`java.lang`) is the per-JVM singleton (`getRuntime()` is not a constructor — you cannot `new Runtime()`). **`addShutdownHook(Thread)`**: the hook runs when the JVM *shuts down* (Ctrl+C on some platforms, `kill -TERM`, `System.exit`). `new Thread(server::close)` — a **method reference** on the field as a `Runnable`. This is how "the Ctrl+C case" gets clean coordinated shutdown: the hook calls the *same idempotent* `close()`.
- **`server::close` as method reference vs a lambda:** `() -> server.close()` ≡ `server::close` — the method reference is the *named form* for "call this exact no-arg method." Both compile to essentially the same thing; `server::close` is the idiomatic shorter spelling.
- **`server.start()`** — blocks on the accept loop (line 153 `CoordinatorServer.start`) until the run ends or `close()` is called. *After* `start()` returns (run terminal), line 81 reads `coordinatorState.getOutcome()` (the `AtomicReference` get — always a consistent read) and prints the final password or NOT FOUND.
- **`resolveTarget(String[] args)`** (line 106-139) — a *static private* method (helper for `main`, no instance state): a `switch (a.toLowerCase())` on the vector name → the corresponding constant; else a **regex** `a.matches("[0-9a-f]{64}")` accepts a raw SHA-256 hex. Uppercase hex is *normalized* via `a.toLowerCase().matches(...)` then `a.toLowerCase()` returned — *Config* requires lowercase, so normalization is here not in `Config`. On failure, `throw new IllegalArgumentException(...)` with a multi-line usage message (string concatenation, no `format`).
  - *Q: why a `switch` on a String and not a `HashMap<String,String>` lookup?* `switch` on `String` compiles to a hash-dispatch over the *constants* — zero allocation, no map to maintain; the five named vectors are a *closed set* of compile-time-known names, so a switch is the natural exhaustive form (the `default` handles the open set = raw hashes).

---
# PHASE 4 — Collections, Generics, OOP & Modifiers (mapped to exact code)

## 4.1 Every collection in the project (complete table)

| Location | Declaration | Type | Thread-safety | Why this choice |
|---|---|---|---|---|
| `CoordinatorServer:45` | `Set<Socket> activeConnections = ConcurrentHashMap.newKeySet()` | Set (ConcurrentHashMap-backed) | ✅ built-in | added on accept thread, removed on handler threads, iterated+cleared by `close()` on a 3rd |
| `CoordinatorServer:47` | `Set<ClientHandler> activeHandlers = ConcurrentHashMap.newKeySet()` | Set | ✅ built-in | same 3-thread pattern; ABORT broadcast iteration is weakly consistent |
| `CoordinatorState:21,23` | `AtomicReference<String>` / `AtomicReference<RunOutcome>` | atomic ref | ✅ CAS | exactly-one-winner transitions with no lock |
| `CoordinatorServer:49` | `AtomicBoolean closed` | atomic bool | ✅ CAS | idempotent close() |
| `ChunkManager:24` | `List<Chunk> chunks = new ArrayList<>()` | List | ❌ → protected by **every synchronized method** | random access + index insertion for the mobile carve; n≈100 |
| `ChunkManager:27` | `AtomicLong completedCandidates` | atomic long | ✅ | multi-thread completion counter |
| `WorkerRegistry:15` | `ConcurrentMap<String,WorkerInfo> workers = new ConcurrentHashMap<>()` | Map | ✅ built-in | register/remove/snapshot from 3 thread groups |
| `WorkerInfo:23-29` | `volatile long lastHeartbeatMs; volatile long activeChunkId; volatile boolean deadFlagged;` | scalars | visibility only | plain set / read across threads, no RMW |
| `RunStats:15` | `ConcurrentMap<String,WorkerStats> perWorker` | Map | ✅ built-in | `computeIfAbsent` atomic get-or-create from many handler threads |
| `RunStats.WorkerStats` | `AtomicLong candidates; AtomicInteger chunks` | atomics | ✅ | written by handlers, read concurrently by monitor |
| `Worker:35` | `volatile AtomicBoolean activeCancellation` | atomic bool ref | ✅ + visibility | per-chunk flag republished, read from reader thread |
| `Worker.processChunk` locals | `AtomicBoolean found; AtomicBoolean cancelled; List<Future<String>> futures = new ArrayList<>()` | atomics + local List | atomics ✅; list touched only by submitting thread until futures used | `found` needs CAS (one winner); list is single-threaded bookkeeping |
| `WorkerClient:67` | `BlockingQueue<Message> inbox = new LinkedBlockingQueue<>()` | unbounded BlockingQueue | ✅ built-in | reader-thread → main-thread hand-off with timeout read |
| `CoordinatorServer:71` | `ScheduledExecutorService leaseScheduler = Executors.newSingleThreadScheduledExecutor()` | executor | ✅ | periodic fault-tolerance sweep |
| `CoordinatorServer:120` | `ExecutorService clientPool = Executors.newCachedThreadPool()` | executor | ✅ | one thread per worker connection, reusable |
| `MonitorServer:51,86` | `ExecutorService httpExecutor = Executors.newFixedThreadPool(2)` | executor | ✅ | two dashboard request threads |
| `Worker:29,48` | `ExecutorService executor = Executors.newFixedThreadPool(threadCount)` | executor | ✅ | the local hashing fan-out pool |
| `Worker.processChunk` | `CompletionService<String> completion = new ExecutorCompletionService<>(executor)` | CompletionService | ✅ (internal queue) | reap results in *completion order* |

## 4.2 The classic comparisons — with the project's exact usage

**`HashMap` vs `ConcurrentHashMap`** — the project uses *only* `ConcurrentHashMap`, and *only* where multiple threads really touch it (registry, stats, connection sets). It never uses a bare `HashMap`. If a professor asks "where would a `HashMap` be *legal* here?" the answer: inside the locks — e.g. `chunks` could be a `Map<Long,Chunk>` guarded by the `synchronized` methods; nothing outside a lock or `volatile` is mutated with a non-concurrent collection.
- Internally: `HashMap` = one bucket array + resize (all-or-nothing, not safe); `ConcurrentHashMap` (Java 8+) = *separate chaining + tree bins* with **CAS on empty buckets** and **synchronized on the bucket head** for collisions — fine-grained, no global lock, reads mostly lock-free. `newKeySet()` = a `KeySetView` on a map with a constant dummy value.
- `Collections.synchronizedMap(new HashMap<>())` = a *coarse* lock over **every** operation (one `ReentrantLock`-like monitor per map). It would be *correct* here but coarser: two different put()s from different workers would serialize; a `ConcurrentHashMap` lets them proceed in parallel. And `synchronizedMap` still requires *manual* external synchronization around multi-step operations (iteration + add) — its `iterator()` must be guarded.

**`HashSet` vs `ConcurrentHashMap.newKeySet()`** — see Phase 2/3. Add: `HashSet` iteration while another thread puts → `ConcurrentModificationException` possible, or silent stale data; `newKeySet()` iteration is weakly consistent (the loop sees a *some* consistent state and never throws).

**`ArrayList` vs `LinkedList`** — used exactly once: `ChunkManager.chunks`. `ArrayList` = contiguous array, O(1) `get(i)`, amortized O(1) add-at-end, O(n) add-in-middle (element shift). `LinkedList` = O(n) `get(i)` (node walk, poor cache locality), O(1) add-in-middle *if you hold the iterator/position*. The mobile path calls `chunks.add(i, mobileChunk)` — O(n) shift — but with n≈100 and inside a lock the shift is nanoseconds; the O(1) random reads in every scan dominate. So `ArrayList` wins on locality + scan speed. *The honest caveat:* for very large n or frequent middle insertion, a balanced tree or `LinkedList` would differ; at this scale it does not.

**`List` vs `Set` vs `Queue`** — all three appear, each for its contract: `List` = *ordered, indexable, allow duplicates* (chunks are inherently ordered ranges, and *position matters* for the carve-insert); `Set` = *membership only, no duplicates* (a socket/handler appears once); `BlockingQueue` = *bounded/unbounded hand-off with blocking operations* (the inbox). Choosing any of them by *contract name* in the field type is good style.

**`Iterator` vs enhanced for loop** — `for (Chunk chunk : chunks)` compiles to an iterator loop; no explicit `Iterator` variable exists *except* the *implicit* one. An explicit `Iterator` would be needed for *removal during iteration* (`it.remove()`) — never done on `chunks` (status changes are in-place, no structural mutation during a scan). `ConcurrentHashMap`'s key-set iterators *cannot* remove-via-iterator for the same weak-consistency reason; the code calls `set.remove(x)` directly (line 208) instead — the correct idiom.

**`BlockingQueue` vs `Future`/`Promise`** — `WorkerClient.inbox` (BlockingQueue) carries *many independent messages* over the connection's whole life; `Worker`'s `CompletionService` uses an *internal* queue for *one batch* of chunk tasks. A `Future` alone would only wait in *submission order*; the queue-in-front-of-tasks is what reorders by completion.

## 4.3 Generics in this exact code
- **Field-level generics:** `Set<Socket>`, `List<Chunk>`, `ConcurrentMap<String, WorkerInfo>`, `AtomicReference<RunOutcome>`, `BlockingQueue<Message>`, `List<Future<String>>`, `CompletionService<String>`.
- **The diamond `<>`** everywhere (`new ArrayList<>()`, `new AtomicReference<>()`, `new ConcurrentHashMap<>()`) — target-typing (Java 7+): the generic argument is inferred from the left-hand side.
- **Bounded/wildcard generics: NOT present** in the project (no `<? extends T>` / `<? super T>`). If asked: the classic Producer-Consumer (`PECS`) rule — "producer extends, consumer super" — would matter e.g. if a helper took `Collection<? extends Message>` to read from any message collection; nothing here needs it. `ExecutorCompletionService<String>` is the most *nestedly generic* use: a service of `Future<String>` results.
- **Generics erasure** (if asked): at runtime `List<Chunk>` is just `List`; `Future<String>`'s `get()` returns `Object` cast to `String` in the bytecode — *why* checked casts appear, and why you cannot `new T()` or `T[]` for a type variable.
- **`Message` has no generics** — the `payload` is `JsonNode` (an *object tree*), which is effectively how the protocol sidesteps "one generic envelope for 11 payload shapes": Jackson's tree model *is* the dynamic generic.

## 4.4 OOP concepts with exact locations
- **Encapsulation:** *everywhere* — `private` fields + getters; the strongest is `Chunk` (its `assign/complete/requeueIfExpired/reslice/cancel` encapsulate the *state machine* — no caller can write `chunk.status = X` directly).
- **Abstraction / interfaces:** `Runnable` (ClientHandler, Worker pool tasks, reader/heartbeat/shutdown threads), `AutoCloseable` (CoordinatorServer, Worker, WorkerClient, MonitorServer), `ExecutorService`/`ScheduledExecutorService`/`CompletionService`/`ConcurrentMap`/`BlockingQueue` as *interfaces* with `Executors`/`LinkedBlockingQueue`/`ConcurrentHashMap`/`ExecutorCompletionService` as *implementations* — **program to the interface** is the house style (`private final ConcurrentMap<String,WorkerInfo> workers = new ConcurrentHashMap<>();`).
- **Composition over inheritance:** *the whole project* — no `extends` between project classes. `CoordinatorServer` *has-a* ChunkManager, WorkerRegistry, CoordinatorState, RunStats, MonitorServer, clientPool, leaseScheduler. *Why?* These are collaborating *services*; inheriting them would (a) leak their internals, (b) force single-inheritance chains, (c) break the "swap the collaborator for a fake in a test" property.
- **Polymorphism:** *runtime* polymorphism appears where `ExecutorService.execute`/`CompletionService.submit` hold lambdas/method references (each handler/task's `run()`/`call()` is resolved virtually); the *static dispatch* pattern is the enum `switch` (that is *not* polymorphism — it's a dispatch on a data field; worth stating the distinction).
- **Method overloading vs overriding:** overriding = `run()`, `close()` (ClientHandler's `run` overrides `Runnable.run`; every `close()` overrides `AutoCloseable.close`). Overloading = essentially *none* in the project (no two methods with the same name-different-sig in one class — a clean design; `put`-style overloads come from Jackson).
- **Record as OOP:** `RunOutcome` = a *value class*; its `equals` is structural (value equality) vs the identity-equality default of other classes here.
- **Final at three levels (know all three, all in the codebase):**
  | form | where | effect |
  |---|---|---|
  | `final class` | `Config`, `HashCracker`, `HashingService`, `PasswordGenerator`, `WorkerStats` (nested) | cannot be subclassed |
  | `final` field | every DTO (`ChunkLease`, `ChunkAssignment`, `Config`, `PasswordGenerator`), `WorkerId`-style | reference assigned once; **does NOT make the object immutable** (arrays/maps behind a final ref are still mutable) — *the exam trap*; immutability here is real because the *referents* are strings/primitives or the field is `byte[]` defensively *cloned* (`targetHash.clone()`) |
  | `final` method | none in the project (all overridable unless the class is final) | — |
- **`static` usages:** constants (every `static final` constant), utility methods (`HashCracker.*`, `HashingService.*`, `Main.resolveTarget`, `MonitorServer.nowMs/localHostname` no wait — `nowMs` is `private static long nowMs(long)` in WorkerClient), factories (`RunOutcome.found`), mappers (`private static final ObjectMapper MAPPER` — one per class). *Static field + thread-safety:* the `MAPPER`s are shared across threads; ObjectMapper is read-only after construction → safe.
- **`volatile` — every exact spot and why:** `CoordinatorServer.running` (accept-loop visibility), `WorkerInfo.lastHeartbeatMs/activeChunkId/deadFlagged` (cross-thread visibility), `Worker.activeCancellation`, `WorkerClient.runEnded/cancellationHook/activeChunkId/activeGeneration/heartbeatStopped`. All are *visibility-only* (set once/read many, or plain writes) — *none* needs atomic *update* except where an `Atomic*` exists; that is the precise vocabulary: **volatile = visibility + ordering, not atomicity of compound operations.**
- **`private static final` vs `private final`:** `MAPPER` (per-class, shared) vs `socket` (per-instance). The rule: shared across all instances → static; belongs to one object's state → instance.

## 4.5 Dependency injection — exact forms present
1. **Constructor DI** (primary): `CoordinatorServer` receives (ChunkManager, WorkerRegistry, CoordinatorState, leaseDuration, targetHash, Config); `ClientHandler` receives 13 collaborators; `MonitorServer` receives 8. *Benefit: no hidden coupling, testable, explicit lifecycle.*
2. **Callback/hook DI:** `WorkerClient.setCancellationHook(worker::cancelCurrentChunk)` — the transport receives a *behavior* it does not know about (a `Runnable`) — inversion of control.
3. **Shared-service DI:** `Main` builds the graph (Config → ChunkManager → WorkerRegistry → CoordinatorState → CoordinatorServer) and *injects the same instances* into both `CoordinatorServer` and (via it) every `ClientHandler` — **explicit shared singletons** instead of a DI framework. *A professor may ask "why not Spring?"* — no framework needed at this size; the constructor graph is fully visible in `main()`, and the project has exactly one external dependency (Jackson) for a reason.

---
# PHASE 5 — Concurrency, Multithreading & Parallel Execution (exact locations)

## 5.1 "Where exactly is parallel execution implemented?" — the full answer

**Level 1 — across machines (the distributed parallelism):**
- `Main.java:60-68` — `new CoordinatorServer(PORT, ...)`; `Main.java:178`/`CoordinatorServer:185` — `clientPool.execute(handler)` runs **one `ClientHandler` per worker connection** on a cached pool → N workers ⇒ N handler threads ⇒ N parallel protocol streams.
- Each worker process (launched by the user as separate JVMs) hashes *its own* chunks while others hash others → the keyspace `N^L` is searched in parallel across devices.

**Level 2 — inside one worker (local parallelism):**
- **Pool creation:** `Worker.java:48` — `this.executor = Executors.newFixedThreadPool(threadCount);`
- **Task submission:** `Worker.java:102-113` — `completion.submit(() -> HashCracker.searchRange(...))` in a `for` loop, one `Callable` per slice.
- **The actual work:** `HashCracker.java:44-63` — `searchRange` is the per-thread hot loop.
- **Completion harvesting:** `Worker.java:120` — `completion.take().get()` (in completion order).
- **Cross-chunk state shared by the threads:** `AtomicBoolean found` (`Worker.java:83`), `AtomicBoolean cancelled` (`Worker.java:88`) — the only shared mutable state, both atomic.

**Level 3 — the fault-tolerance scheduler:** `CoordinatorServer:71` (single-thread scheduled executor), task body in `startLeaseScheduler()` at `CoordinatorServer:307-321` runs every 20 ms *concurrently* with all handler threads.

**Level 4 — the dashboard:** `MonitorServer:86` fixed-2 pool via `server.setExecutor`.

## 5.2 Thread inventory with exact creation lines (recap table for oral answer)

| Thread | Created at | Daemon? | What it runs |
|---|---|---|---|
| client-pool threads ×N | `CoordinatorServer:120` pool, tasks at `:185` | no (pool default) | `ClientHandler.run()` — the whole per-worker protocol |
| lease scheduler ×1 | `CoordinatorServer:71` | no | expired-lease + dead-worker sweep, 20 ms |
| monitor HTTP ×2 | `MonitorServer:86/90` | no (must be shut down explicitly!) | dashboard requests |
| `coordinator-shutdown` ×1, one-shot | `ClientHandler:666-672` | no (it is the closer) | `server.close()` — *off the pool thread to avoid deadlock* |
| JVM shutdown hook ×1 | `Main:71` | — (JVM-managed) | `server.close()` on Ctrl+C/kill |
| worker hashing pool ×threadCount | `Worker:48` | no | `HashCracker.searchRange` slices |
| `worker-socket-reader` ×1 | `WorkerClient:132-134` | **yes** | `readLoop()` — blocks in `readLine()`, feeds inbox |
| `worker-heartbeat` ×1 | `WorkerClient:162-186` | **yes** | HEARTBEAT ping loop + `Thread.sleep(2000)` |

## 5.3 Concurrency-API decision table (the "why this API" answers)

| Decision in code | Alternatives | Why the chosen one |
|---|---|---|
| `ExecutorService` + pools vs `new Thread` per task | manual threads | pooled threads: reuse, fleet lifecycle (`shutdown/awaitTermination`), no per-connection creation cost, daemon/termination control |
| `newCachedThreadPool` (clientPool) | fixed | unknown number of workers; cached = thread per arriving connection, reuse, 60 s reap |
| `newFixedThreadPool` (worker hashing) | cached | the *count* is the tuning knob; fixed = predictable CPU usage |
| `newSingleThreadScheduledExecutor` (lease sweep) | Thread+sleep, or `newScheduledThreadPool(2)` | one periodic task; a scheduler gives a clean `shutdown()` + no-overlap `scheduleWithFixedDelay`; single thread preserves the `isWorkerDead()` single-caller guarantee |
| `ScheduledExecutorService` vs `Thread.sleep` in a loop | while+sleep | lifecycle (awaitTermination in close), fixed-delay semantics, interruptible |
| `CompletionService` in `Worker.processChunk` | `Future.get(i)` in submission order | completion-order = found password surfaces immediately, without waiting on the slowest slice |
| `AtomicBoolean found` with **CAS** | `synchronized` flag block, `volatile boolean` | exactly-one-winner *and* flag-read stop condition in the same primitive per hash — no lock in the hot loop (a lock there would serialize the cracker) |
| `AtomicReference` in `CoordinatorState` | `synchronized` methods, `volatile` | lock-free *reads* + atomic exactly-once *transitions* (CAS null→value); the object still serves as the monitor for the *block-level* state updates |
| `AtomicLong completedCandidates` (ChunkManager) | plain long (would be safe under the lock) | robustness: the counter's correctness does not depend on remembering the lock |
| `ConcurrentHashMap.newKeySet()` (server sets) | `HashSet`, `Collections.synchronizedSet` | per-operation concurrency + weakly-consistent iteration; no external locking protocol |
| `ConcurrentHashMap` + `computeIfAbsent` (RunStats) | get/put two-step | the two-step is racy (double-create); `computeIfAbsent` is one atomic operation |
| `LinkedBlockingQueue` (worker inbox) | `ArrayBlockingQueue`, `ConcurrentLinkedQueue` | unbounded (reader must *never* block — it must stay responsive to ABORT), built-in, supports `poll(timeout)` for the read timeout |
| `volatile` fields everywhere for set/read-only cross-thread values | `Atomic*` | atomicity of update is not needed — *visibility only*; volatile is the minimal sufficient annotation |
| `synchronized (coordinatorState)` blocks | `ReentrantLock` | critical sections are short, code clarity, cannot forget to unlock; the class *is* the natural shared monitor |
| `synchronized` *methods* on `ChunkManager` | annotating only the writes | *all* state-touching methods (incl. reads like `getTotalChunks`) lock the same monitor → one consistent invariant for the whole queue |
| `synchronized` on `sendMessage` (ClientHandler) / `send` (WorkerClient) | global I/O lock | the lock object is *per-connection* (the handler / the client) — the finest object that excludes exactly the writers of *that* socket |
| daemon threads for worker reader/heartbeat | non-daemon | they block/loop independently of main; daemon = JVM exits when the work loop ends; plus they stop themselves on socket close |
| `Thread.sleep(500)` on WAIT / `sleep(2000)` heartbeat | `Lock`+`Condition.await`, busy-wait | coarse waits with no fairness or spurious handling needed; sleep is interruptible (both sites restore the interrupt flag on `InterruptedException`) |

## 5.4 Race-condition reasoning a professor will press you on

**Q1: "Two workers report the same found password the same instant. What happens?"**
`handleChunkResult` runs on two pool threads, both `synchronized (coordinatorState)`, both call `completeChunk` (each for *its own chunk* — disjoint, fine) and both with `found=true` call `coordinatorState.reportPassword(pw)` → **only one CAS** (`foundPassword.compareAndSet(null, pw)`) returns true. The loser gets `false`, sees `passwordRecorded=false`, its ACK says so. Then exactly one thread wins `setOutcome` and runs `finishRun`. *Result: one winner, one summary, no double ABORT storm* (the loser's `broadcastAbort` is skipped because its `finishRunIfFirst` returned at the CAS).

**Q2: "A chunk is reassigned, then the old (slow) worker reports its result. What stops the double-count?"**
`Chunk.complete(workerId, generation)` → `validateLease` — after a requeue the chunk is PENDING/ASSIGNED to *someone else* with a *higher* generation → `IllegalStateException` → `handleChunkResult` catches → `sendError` (result rejected) → `runStats.recordResult` never runs → the candidates are not counted. **The generation is the fence.**

**Q3: "close() is called from three threads at once. What serializes it?"**
`if (!closed.compareAndSet(false, true)) return;` — the CAS admits exactly one thread into the body; the others return immediately. Everything after (close serverSocket, close sockets, shutdown executors) runs once.

**Q4: "Why does `finishRun` spawn a new thread to close()? Wouldn't calling it directly deadlock?"**
`finishRun` executes *on a client-pool thread*. `close()` calls `clientPool.shutdown()` then `clientPool.awaitTermination(...)` — the calling thread would block until the pool empties, but *it is in the pool and its task will not finish until it returns* → **self-deadlock**. From a fresh thread, the pool can drain (that task is not part of what `shutdown` waits on, because it already ran and returned... more precisely, the pool still contains the *other* handlers; the new thread is outside the pool so its await is unblocked by them finishing). This is **the** deadlock-avoidance detail in the codebase — be ready to draw the two boxes (pool thread / shutdown thread) in the exam.

**Q5: "The server closes the socket while a handler is blocked in readLine(). How does it wake up?"**
`CoordinatorServer.close()` step 2 closes every `activeConnections` socket. A blocking `readLine()` on a closed socket throws/EOFs → the handler's `catch (IOException)` / loop-end fires → its `finally` cleanup runs → handler exits. *The socket close is the unblock mechanism* — you cannot "interrupt" a thread stuck in socket I/O; closing the channel is the portable way.

**Q6: "What if a worker's hashing threads find the password but the main thread is still in `client.receive()` waiting for the next chunk?"**
They can't be in *that* state simultaneously on the same chunk — the main thread is *inside* `worker.processChunk` (blocked in `completion.take()`) while hashing runs; `processChunk` *is* the wait. On the next loop it sends `CHUNK_RESULT{found=true}`; meanwhile *other* workers may already have received ABORT (the coordinator broadcasts on `passwordRecorded`). If the coordinator already finished, the worker's reader thread sets `runEnded` and the main loop's `isRunEnded()` check (WorkerClient:501) drops the now-meaningless result send.

**Q7: "Why is `sendMessage` synchronized but `handleMessage` is not?"**
`handleMessage` is called *only* from the handler's own thread (one reader, one loop) — no concurrent call. `sendMessage` is called from the handler's thread **and** from any other handler thread via `broadcastAbort → pushAbort` — two writers, one `BufferedWriter` → synchronization needed *on the writer's owner* (the handler). *Granularity question answered.*

## 5.5 The "memory model" vocabulary — one-paragraph oral answers

- **`volatile`** gives (a) *visibility* of writes to all threads and (b) a *happens-before* edge. It does *not* make read-modify-write atomic (`i++` on a volatile int is still a race) — hence `AtomicLong`/`AtomicInteger` where the code needs *update* atomicity, and plain `volatile` where only *publication* is needed (`WorkerInfo` fields).
- **`synchronized`** gives *mutual exclusion* + a *memory barrier* at entry/exit (everything written inside is visible after release). The project uses it at three granularities: whole-object monitors (`synchronized (coordinatorState)`, `ChunkManager` methods) and per-connection writers (`synchronized` methods).
- **Atomics** (`AtomicReference/AtomicBoolean/AtomicLong/AtomicInteger`) give *single operation* atomicity via CAS — no lock, no monitor, no blocking. Used precisely where a *transition* (null→value, false→true, add-increment) must be indivisible.
- **`happens-before` sources present in the code:** thread start/join, `volatile` reads/writes, monitor enter/exit, executor `execute` submission → task execution (JMM: actions before `submit` happen-before the task), `Future.get` (task's writes happen-before `get`'s result read). *Cite the executor one for the Worker pool: the chunk's `start/end/flags` set in `processChunk` are guaranteed visible inside each submitted task because `executor.execute` creates the edge.*

---
# PHASE 6 — Networking, Streams & (Anti-)Serialization

## 6.1 The TCP path, layer by layer (both sides are identical in shape)

**Read chain:** `Socket.getInputStream()` → `InputStreamReader(StandardCharsets.UTF_8)` → `BufferedReader` → `readLine()`
**Write chain:** `BufferedWriter` → `OutputStreamWriter(StandardCharsets.UTF_8)` → `Socket.getOutputStream()` → (implicit `flush()`)

| Class | Package | Role |
|---|---|---|
| `Socket` / `ServerSocket` | `java.net` | one TCP connection / the listening socket |
| `getInputStream()` / `getOutputStream()` | `java.net.Socket` | the two **byte streams** of the connection |
| `InputStreamReader` / `OutputStreamWriter` | `java.io` | **byte ↔ char bridge** (a `Reader`/`Writer` that wraps a stream) with an *explicit charset* |
| `BufferedReader` / `BufferedWriter` | `java.io` | 8 KB buffer; `readLine()` framing; `newLine()` platform line separator |
| `StandardCharsets.UTF_8` | `java.nio.charset` | the named constant — no `UnsupportedCharsetException` possible, no platform default |

**Key distinctions the professor likes:**
- **`InputStream` vs `Reader`:** bytes vs 16-bit chars. *You cannot read text straight off a socket stream without a decoder* — that is the whole reason `InputStreamReader` exists. `BufferedReader extends Reader`; `readLine()` strips the line terminator and returns **`null` on EOF** — the null is the *protocol's end-of-connection signal* on both sides (`ClientHandler.run` line 162, `WorkerClient.readLoop` line 199).
- **`Writer` vs `OutputStream`:** same bytes/chars split on the output side. `OutputStreamWriter` *encodes* chars→bytes; `BufferedWriter.write(String)` + `newLine()` + `flush()` is the per-message write (both `sendMessage`/`send` methods).
- **`BufferedReader` vs `Scanner`:** `Scanner` is higher-level (token/number parsing) but *slow* (builds a `Pattern` matcher per default delimiter) and locale-sensitive for numbers; `BufferedReader.readLine()` is the standard **line-oriented** API and fast. *The project never uses `Scanner` — good, and defensible.*
- **`newLine()` vs writing `"\n"`:** `newLine()` uses `System.lineSeparator()` — on the JVMs used (Linux) it is `"\n"`; the JSON-lines protocol only needs *a* consistent separator (the reader's `readLine` accepts both `\n` and `\r\n`), so portability is preserved.

**`InetSocketAddress` vs `SocketAddress`:** the concrete class; `socket.getRemoteSocketAddress().toString()` = `"/192.168.x.x:51234"` (the `/`-leading host:port string the registry stores and the monitor later splits on `lastIndexOf(':')` + `substring(1)`).
**`InetAddress.getLocalHost().getHostName()`** — worker self-identification, `UnknownHostException` downgraded to `"worker"`.
**`InetSocketAddress(port)` / `(host, port)` + `CONNECT_TIMEOUT_MS`** — `socket.connect(addr, 5000)`: a *timeout'd* connect (plain `new Socket(host, port)` would block indefinitely on a blackholed host).

## 6.2 TCP vs UDP (asked constantly — the project's answer is TCP, and these are the reasons you state)
- TCP = **ordered, reliable, bytes in sequence, connection-oriented**; delivery is *eventually* guaranteed (retransmit, ACK, ordering) — *required* for a request/response protocol where one lost `CHUNK_ASSIGNMENT` breaks the whole worker loop.
- UDP = datagrams, no order/reliability, lower latency — the protocol would need *its own* ACK/sequence/reorder layer; not worth it at this scale.
- **Blocking I/O vs non-blocking:** the project is **blocking** (`readLine()` blocks the handler thread; the *thread pool* provides the concurrency — "one thread per connection", the classic model). *NIO (non-blocking, `Selector`)* would let *one* thread multiplex thousands of sockets — overkill for a handful of workers, and would re-write `handleMessage` into a state machine. Know this trade-off; the exam may ask "when would you switch to NIO?" → when concurrent *connections* (not concurrent *CPU work*) become large.

## 6.3 Serialization — what it is and where it is *deliberately* not JSON vs Java Serializable
- The project's **serialization = Jackson JSON** (one `Object` ↔ one JSON line per message): `Message.toJson()` (`ObjectMapper.writeValueAsString`) / `Message.fromJson` (`readValue(json, Message.class)`). Jackson serializes **fields + getters**: `type` (enum → name string), `requestId`, `payload` (a `JsonNode` tree → re-emitted as raw JSON — Jackson treats nodes as *pass-through*).
- **Java `Serializable`** (`java.io.Serializable` + `ObjectOutputStream`): *not used anywhere in this project.* If asked "why not?": binary format tied to class shape + UID, **cross-process version fragility** (a client built against an old `Message` must deserialize a new one), *not human-decryptable* on the wire (you cannot `netcat` it), and the *deserialization-gadget* attack class. JSON lines are debuggable with any tool and language-agnostic. This is the "wire format as data, not as object graph" principle.
- **`HttpServer` responses in the monitor** are also "serialized" — but as **`byte[]`** (`MAPPER.writeValueAsBytes(buildStatsJson())`) written directly to `exchange.getResponseBody()` — no string round trip; `sendResponseHeaders(200, body.length)` because the length is known.
- **`HexFormat`** is the *other* serialization in the project: bytes ↔ hex for the 32-byte SHA-256 target (`targetToBytes` on both sides, `toHex` in the REGISTER_ACK payload).

## 6.4 The message-framing problem (a favorite exam topic, and the answer is `readLine`)
TCP is a *byte stream* — it does **not** preserve message boundaries. The protocol's answer: **newline-delimited JSON** — every message is one line, terminated by `newLine()`, so `readLine()` *is* the framing. *Alternative framing:* a 4-byte length prefix + payload (what many real protocols use). *Why the project chose lines:* (a) human-readable on the wire, (b) JSON messages are tiny (no multi-KB payloads; the largest is the REGISTER_ACK < 300 bytes), so a line-based limit is irrelevant, (c) `readLine` gives zero framing code. *Know the weakness:* a `readLine()` on a *very* long line still works (it grows the buffer) but a binary payload could not travel — irrelevant here because payloads are JSON only.

## 6.5 The `HttpServer` specifics (bonus A, exact API)
- `com.sun.net.httpserver.HttpServer` / `HttpExchange` — JDK module `jdk.httpserver`. `HttpExchange`: `getRequestHeaders()`/`getResponseHeaders()`, `sendResponseHeaders(int rCode, long responseLength)`, `getResponseBody()` (`OutputStream`), `close()`.
- **Request → handler → reply sequence** (both `handleIndex`/`handleStats`): build body bytes → set `Content-Type` header → `sendResponseHeaders(200, len)` → write body via **try-with-resources on the OutputStream** (line 109/133: `try (OutputStream out = exchange.getResponseBody())`) → the `HttpServer` closes the exchange afterwards.
- *Why a separate port 5001:* one connection speaks *one* protocol; port 5000 is the long-lived worker JSON protocol — mixing HTTP on it would require a handshake/sniffing on connect. A second `HttpServer` on its own port = clean isolation (state: `MonitorServer` is a *read-only observer* — it holds no locks and never mutates run state, so it cannot interfere with the protocol).

# PHASE 7 — Cross-Project Relationships (exact call graph)

## 7.1 Coordinator-side call graph
```
Main.main
 ├─ Config(new) → totalCombinations()
 ├─ HashingService.targetToBytes(targetHex)         [common→hashing]
 ├─ ChunkManager(new) → per-Chunk: Chunk(new)       [coordinator→common]
 ├─ WorkerRegistry(new); CoordinatorState(new)
 └─ CoordinatorServer(new)                          [injects all of the above]
       ├─ MonitorServer(new)  (optional, port busy → null)
       ├─ start()
       │    ├─ startLeaseScheduler() → every 20 ms:
       │    │     ├─ ChunkManager.requeueExpiredChunks() → Chunk.requeueIfExpired() (→ChunkLease.isExpired)
       │    │     └─ detectDeadWorkers()
       │    │          ├─ WorkerRegistry.snapshot()
       │    │          ├─ WorkerInfo.isWorkerDead()/getLastHeartbeatMs()
       │    │          └─ ChunkManager.requeueWorkerChunks(id) → Chunk.requeueIfHeldBy(id)
       │    ├─ serverSocket.accept() → per connection:
       │    │     ├─ activeConnections.add(socket); activeHandlers.add(handler)
       │    │     └─ clientPool.execute(new ClientHandler(...))
       │    └─ (SocketException on close → loop exits) → finally: close()
       └─ close(): CAS → close serverSocket → close all sockets → shutdown
             (leaseScheduler) → shutdown (clientPool) → awaitTermination ×2 → close monitor
ClientHandler.run()  [per worker connection, pool thread]
 ├─ reader.readLine() loop → Message.fromJson(line)   [common]
 ├─ handleMessage → switch:
 │    ├─ handleRegister → WorkerRegistry.register(UUID.randomUUID()) → WorkerInfo(new)
 │    │                    → HashingService.toHex(targetHash) → sendMessage(REGISTER_ACK)
 │    ├─ handleChunkRequest → synchronized(coordinatorState):
 │    │      ├─ CoordinatorState.isPasswordFound()
 │    │      ├─ ChunkManager.assignNextAssignment(workerId, lease, mobile)
 │    │      │    └─ Chunk.assign(workerId, lease) → ChunkLease(new); generation++
 │    │      └─ ChunkManager.getCompletedChunks()/getFinishedChunks()/getTotalChunks()
 │    │    → finishRunIfFirst(NOT_FOUND) [if exhausted] → sendMessage(...)
 │    ├─ handleChunkResult
 │    │      → CoordinatorState.getOutcome() (fast path)
 │    │      → HashingService.matches(password, targetHash)   [server-side re-verify]
 │    │      → synchronized(coordinatorState):
 │    │            ├─ ChunkManager.completeChunk → Chunk.complete → validateLease
 │    │            │    → completedCandidates.addAndGet(size)
 │    │            └─ CoordinatorState.reportPassword(pw)  [CAS one-winner]
 │    │      → RunStats.recordResult(workerId, candidates)
 │    │      → sendMessage(RESULT_ACK)
 │    │      → finishRunIfFirst(RunOutcome.found(pw))
 │    └─ handleHeartbeat → WorkerRegistry.getWorker → WorkerInfo.touch(now, chunkId)
 ├─ finishRunIfFirst → CoordinatorState.setOutcome(outcome)  [CAS exactly-once]
 └─ finishRun
      ├─ ChunkManager.cancelAll() → per non-COMPLETED Chunk.cancel()
      ├─ server.broadcastAbort(reason)   [only if found]
      │    └─ per ClientHandler: pushAbort → synchronized sendMessage
      ├─ summary printf (RunStats.snapshot, ChunkManager counters, System.nanoTime)
      └─ new Thread(server::close, "coordinator-shutdown").start()
```

## 7.2 Worker-side call graph
```
WorkerClient.main
 ├─ WorkerClient(new) → Socket.connect(InetSocketAddress, 5000) → reader/writer
 ├─ client.start()  → new Thread(readLoop, daemon)
 │     readLoop: readLine → Message.fromJson
 │        ├─ ABORT → onRemoteEnd() [runEnded=true; cancellationHook.run()] + deliver
 │        ├─ other → deliver → inbox.offer
 │        └─ EOF/IOError → onRemoteEnd + inbox.offer(POISON)
 ├─ send(REGISTER{hostname, threadCount, deviceType, mobile}) → receive() → REGISTER_ACK
 │    → workerId; targetHex; charset; passwordLength
 ├─ HashingService.targetToBytes(targetHex); PasswordGenerator(new)
 ├─ Worker(new workerId, threadCount) → Executors.newFixedThreadPool
 ├─ client.setCancellationHook(worker::cancelCurrentChunk)   [DI of a Runnable]
 ├─ client.startHeartbeats(workerId) → daemon thread: send(HEARTBEAT)+sleep(2000)
 └─ work loop:
      ├─ setActiveChunk(-1,0); send(REQUEST_CHUNK); receive()
      ├─ WAIT → sleep(500) + continue
      ├─ DONE/ABORT/ERROR → break/throw
      └─ CHUNK_ASSIGNMENT:
           ├─ new Chunk(chunkId, start, end)  [local copy]
           ├─ setActiveChunk(chunkId, generation)   [published to heartbeat thread]
           ├─ worker.processChunk(chunk, generator, targetHash)
           │    ├─ slice computation (base + remainder)
           │    ├─ AtomicBoolean found/cancelled; activeCancellation = cancelled
           │    ├─ per slice: completion.submit(Callable →
           │    │    HashCracker.searchRange(...))
           │    │         loop → PasswordGenerator.indexToPassword(i)
           │    │              → HashingService.matches(pw, targetHash)
           │    │              → ThreadLocal<MessageDigest>.get() → reset → digest
           │    │         found.compareAndSet(false,true) → winner
           │    └─ completion.take() loop → first non-null → cancel(true) siblings
           ├─ isRunEnded()? → drop result, break
           ├─ send(CHUNK_RESULT{workerId, chunkId, generation, found[, password]})
           └─ receive() → RESULT_ACK → totalChunksProcessed++
      finally: worker.close() → cancelCurrentChunk + executor.shutdown/awaitTermination
      (try-with-resources) client.close() → heartbeatStopped + socket.close
```

## 7.3 "Where is concept X?" — quick location index (use this in the oral exam)

| Concept | Exact location(s) |
|---|---|
| Parallelism (local) | pool: `Worker:48`; submit: `Worker:102-113`; work: `HashCracker:44-63`; reap: `Worker:120` |
| Parallelism (distributed) | accept: `CoordinatorServer:173`; handler-per-worker: `:185`; worker JVMs: separate `WorkerClient.main` |
| A `Thread` created *directly* | `Main:71` (shutdown hook), `ClientHandler:666` (coordinator-shutdown), `WorkerClient:132` (reader), `WorkerClient:162` (heartbeat) |
| `Runnable` implementations | `ClientHandler` (class-level); lambdas: `Main:71`, `ClientHandler:666`, `WorkerClient:162`; method refs: `server::close`, `worker::cancelCurrentChunk`, `this::handleStats` |
| `Callable` | the lambda passed to `completion.submit` in `Worker:102` (returns the password or null) |
| Synchronization | `ChunkManager` (all public methods), `synchronized (coordinatorState)` blocks: `ClientHandler:357`, `:531`; `synchronized sendMessage` `ClientHandler:721`; `synchronized send` `WorkerClient:258`; `synchronized buildStatsJson` `MonitorServer:141` |
| Atomic operations | `CoordinatorState:21,23,33,52`; `CoordinatorServer:49,218`; `ChunkManager:152`; `RunStats:35-40`; `Worker:83,88,148-151`; `HashCracker:56` |
| Volatile fields | `CoordinatorServer:69`; `WorkerInfo:23,25,29`; `Worker:35`; `WorkerClient:72,74,84,86,90` |
| TCP accept | `CoordinatorServer:119` (bind), `:173` (accept) |
| TCP connect | `WorkerClient:101` |
| Serialization (JSON) | `Message:61-79`; payload build: `ObjectNode.put` in `ClientHandler`, `WorkerClient` |
| Deserialization | `Message.fromJson` → call sites `ClientHandler:164`, `WorkerClient:202` |
| ThreadLocal | `HashingService:21-27` |
| Scheduled execution | `CoordinatorServer:71,307-321` |
| Blocking queue | `WorkerClient:67,239,276` |
| Completion service | `Worker:86,87,102,120` |
| Enums in switches | `ClientHandler:220` (server), `WorkerClient:449` (client) |
| Records | `RunOutcome:8` |
| `var` usage | `ClientHandler:652` (`for (var entry : ...)`), `WorkerClient:362,373,397,431,470` |
| Text blocks | `MonitorServer:226-717` |
| Method references | `Main:71`, `MonitorServer:87-88`, `ClientHandler:666` (lambda actually), `WorkerClient:415`, `WorkerClient:132` (`this::readLoop`) |
| Try-with-resources | `WorkerClient:364` (worker client), `MonitorServer:109,133` (response streams) |
| Defensive copy | `CoordinatorServer:105` (`targetHash.clone()`), `ClientHandler:120` |
| `Objects.requireNonNull` | `CoordinatorServer:93-96` |
| Suppressed exceptions | `WorkerClient:106` (`e.addSuppressed`) |
| `addSuppressed`/exception wrapping | checked→unchecked: `Message:67,77`; `HashingService:25` |
| `String#matches` regex | `Config:52`, `Main:126,130` |
| `Math.ceilDiv` | `Main:53` |
| `UUID.randomUUID` | `WorkerRegistry:29`, `CoordinatorServer:275`, `WorkerClient` (every request id) |
| `Runtime` API | `Main:71` (`addShutdownHook`), `WorkerClient:349` (`availableProcessors`) |
| `System.nanoTime` (durations) | `CoordinatorServer:115`, `ClientHandler:647`, `WorkerClient:342,486`; `System.currentTimeMillis` (wall deadlines/heartbeats) `Chunk:64`, `WorkerInfo:57-58`, `ClientHandler:258` |

## 7.4 The two clocks (a subtle, excellent exam detail)
- **`System.nanoTime()`** — *monotonic*, arbitrary origin → used for **durations** ("how long did the run/chunk take"): `startWallTimeNs` (CoordinatorServer:115, the name is a misnomer — it is a nanoTime value), `ClientHandler:647`, `WorkerClient:342/486`.
- **`System.currentTimeMillis()`** — *wall clock* → used where a value must be *comparable across components/processes* or human-meaningful: lease `expiresAt` (Chunk:64 — also serialized to the worker), heartbeat timestamps (WorkerInfo), the worker's `registeredAtMs`. *Never mix them in a subtraction; this codebase keeps them separate.*

---
# PHASE 8 — Professor-Style Question Bank, with Model Answers

> Format: **Q** (what he asks) → **Short answer** (say this, in English) → **Deeper** (why it is true) → **Location** (where in your code).

## 8.1 `Message` & the JSON protocol

**Q1 (direct): "What does `private static final ObjectMapper MAPPER = new ObjectMapper();` do, word by word?"**
- Short: "It creates one shared, thread-safe Jackson mapper per class: `static` = one per Message class, `final` = never reassigned, `private` = used only through `toJson()`/`fromJson()`." Deeper: ObjectMapper is safe for concurrent reads once configured; a shared instance avoids per-message allocation and is the documented Jackson usage. Location: `Message:18` (also `CoordinatorServer:66`, `ClientHandler:37`, `MonitorServer:69`).

**Q2 (why): "Why Jackson at all, and why `JsonNode` for the payload instead of typed objects?"**
- Short: "The payload is a free-form JSON object; `JsonNode` is Jackson's in-memory tree, so one `Message` class carries all 11 payload shapes without 11 DTOs. We extract fields with `path("name").asXxx()` which never throws on a missing key." Deeper: typed payloads would need Jackson polymorphic deserialization (`@JsonTypeInfo`) or per-type readValue; the tree model keeps the protocol open and the envelope uniform. `get("x")` returns null for missing keys; `path("x")` returns a `MissingNode` whose `asInt(default)` yields the default — that is why the code uses `path` for optional fields (e.g. `payload.path("mobile").asBoolean(false)`, ClientHandler:305). Location: `Message:25,71-79`.

**Q3 (difference): "What is ObjectNode vs JsonNode, and why does `pushAbort` cast `(ObjectNode) abort.getPayload()`?"**
- Short: "`JsonNode` is the common abstract parent (any JSON value, effectively read-only); `ObjectNode` is the *mutable* object node with `put`. The field is typed `JsonNode` because inbound payloads can be any shape; `sendMessage` needs the mutable `put`, so the known-ABORT payload is downcast." Deeper: casts are safe here because the ABORT message was *built* with `createObjectNode()`. The inbound/outbound asymmetry is the essence. Location: `ClientHandler:698`; built at `CoordinatorServer:275-276`.

**Q4 (what-if): "What happens if we delete the no-arg constructor of Message?"**
- Short: "`fromJson` breaks: Jackson (without `@JsonCreator`) deserializes via a no-arg constructor + setters. Deleting it makes `readValue(json, Message.class)` throw `InvalidDefinitionException`." Deeper: alternatives (`@JsonCreator` on the 3-arg constructor) exist but change the API; the no-arg + setters form is the default bean convention. Also *both* the no-arg **and** the validating 3-arg constructors coexist = **overloading**. Location: `Message:27-35`.

**Q5 (why): "Why does `toJson()` catch a *checked* `JsonProcessingException` and rethrow `IllegalStateException`?"**
- Short: "Jackson's I/O methods throw checked exceptions, but a serialization failure here is a programming error (our objects are simple), not an expected I/O hiccup — wrapping it as a runtime exception keeps every caller (including the pool-task lambdas) free of try/catch boilerplate." Deeper: this is the *checked→unchecked boundary translation* pattern; `fromJson` similarly wraps into `IllegalArgumentException` so the *protocol handlers* only deal with one exception family. Location: `Message:61-79`.

**Q6 (difference): "import com.fasterxml.jackson.databind.ObjectMapper vs import com.fasterxml.jackson.core.JsonProcessingException — what's the difference between those *jars*?"**
- Short: "Two artifacts of the same library: `jackson-core` (low-level stream parser, the exceptions) and `jackson-databind` (ObjectMapper, the tree model, data binding). Our pom lists only `jackson-databind`; `jackson-core` arrives *transitively* — Maven brings `core` and `annotations` automatically." Deeper: transitive dependency resolution is exactly why you see `core` classes imported without declaring them. Location: `pom.xml:16-22`, `Message:4-6`.

## 8.2 `Message`, line `private JsonNode payload;` — Jackson round-trip specifics

**Q7: "How does the enum `type` travel on the wire?"**
- Short: "Jackson serializes enums as their **name string** by default — the wire contains `"type":"REGISTER"`; on read, `readValue` maps the string back by name, and an unknown name fails deserialization — a free protocol validator." Deeper: you can change this with `@JsonValue`/`@JsonValue`-style annotations or `writeEnumsUsingIndexes` — not needed here. Location: `Message:21`, `MessageType:6`.

**Q8 (direct): "What does `MAPPER.createObjectNode().put("workerId", workerId)` return, and why can we chain five puts?"**
- Short: "`createObjectNode()` returns a new empty `ObjectNode`; `put` mutates it *and returns the same node* (a fluent API), so each chained `put` operates on the one object." Deeper: contrast `StringBuilder` (fluent) vs `Map.put` (void) — node building is deliberately builder-style. Location: `ClientHandler:313-318`, `WorkerClient:373-377`.

## 8.3 The chunk model

**Q9 (direct): "Walk me through `Chunk.assign`."**
- Short: "It is the PENDING→ASSIGNED transition: it *refuses* if the status is not PENDING (IllegalStateException), bumps `generation` by 1, builds a `ChunkLease(workerId, generation, now + leaseDuration)`, sets the status, and returns the lease for the caller to copy into the assignment." Deeper: bumping *before* the lease means the lease always carries the *new* generation — the fence. Location: `Chunk:59-68`.

**Q10 (why): "Why does `Chunk` have a `generation` at all?"**
- Short: "Two chunks can be assigned to the same worker, or one worker's lease can expire and the chunk assigned to someone else. When the *slow* worker finally reports, the (workerId, generation) pair no longer matches the current lease → `validateLease` throws → the stale result is rejected. The generation is the cheap, per-chunk fencing token that makes 'late result' impossible without any network round-trip." Deeper: this is the standard fencing pattern; the coordinator additionally *re-hashes* any password claim, so the fence + re-verify are two independent layers. Location: `Chunk:23,63,134-142`, `ClientHandler:532`.

**Q11 (why-modifier): "Why are `start` and `end` NOT final in Chunk, but `chunkId` is?"**
- Short: "`chunkId` is identity — it must never change. `start`/`end` are redefined by `reslice()` for the mobile-worker carve: a PENDING chunk's front slice becomes a *new* small chunk and the original keeps the tail. Since reslicing is only legal while PENDING (no live lease), no observer can see a half-changed range." Deeper: the alternative (immutable + replace whole object) would need list replacement + id remapping; the in-place guard is simpler and the invariant is enforced by the status check. Location: `Chunk:12-18,115-124`; carve at `ChunkManager:127-135`.

**Q12 (difference): "`requeueIfExpired()` returns a boolean — why not void?"**
- Short: "So the caller can *count* how many chunks were requeued (`requeued++`) and log the total — a state-transition method that reports whether it actually transitioned." Deeper: same idiom as `isWorkerDead()` (returns true only on the *transition*) — one log line per event, not per scan. Location: `Chunk:80-90`, `ChunkManager:184-192`.

**Q13 (what-if): "What breaks if `cancel()` on a COMPLETED chunk did NOT throw?"**
- Short: "Nothing crashes — the guard is a *second* safety net. In practice `cancelAll()` only calls `cancel()` on chunks whose status is not COMPLETED (it checks first). But if someone later refactored `cancelAll` and called `cancel()` unconditionally, a completed chunk would be rewritten to CANCELLED, corrupting the 'candidates searched' accounting and the summary counts." Deeper: `IllegalStateException` = "this object is in a state where that operation is illegal" — the semantically correct exception (vs IllegalArgumentException = bad *argument*). Location: `Chunk:126-132`, `ChunkManager:156-165`.

**Q14: "Why does the Chunk class not use `record` or make everything immutable?"**
- Short: "Because it is a *stateful machine* with a lifecycle: PENDING→ASSIGNED→COMPLETED/CANCELLED, with requeue and reslice transitions. Immutability would force replace-the-object-on-every-transition; at ~100 chunks mutated under one lock, a small mutable class whose *methods* encapsulate the legal transitions is clearer and faster." Deeper: the *immutable siblings* (`ChunkLease`, `ChunkAssignment`) are exactly the values that get copied to workers — the split is "stateful entity vs value copy." Location: `Chunk` whole vs `ChunkLease`/`ChunkAssignment`.

## 8.4 Config & PasswordGenerator

**Q15 (direct): "Why is `Config` declared `public final class` with all-`final` fields?"**
- Short: "`final class` = no subclassing; all fields `final` with no setters = instances are created once, validated in the constructor, then cannot change. That makes Config trivially thread-safe and safe to share between the coordinator's threads — a value object." Deeper: `final` on a *reference* field only prevents *reassignment*; real immutability here also relies on the referents being immutable (`String`, primitives) — the `byte[]` case shows the exception and its fix (defensive `clone()`). Location: `Config:20-48`.

**Q16 (why): "Why compute `totalCombinations()` in a loop instead of `Math.pow`?"**
- Short: "`Math.pow` returns a `double` — floating point; for large L the double loses integer precision and you'd need a lossy `(long)` cast. The loop does exact integer multiplication: 36×36×36×36×36 = 60,466,176 exactly." Deeper: rule of thumb — if the result is an integer that fits a `long`, stay in `long` arithmetic. Location: `Config:78-84`, `PasswordGenerator:40-44`.

**Q17 (direct): "Explain `indexToPassword`. Index 0 gives 'aaaaa' — why?"**
- Short: "It is a base-N (base-36) odometer with the *first* charset character as the least-significant digit. Index 0 has all digits 0 → every `num % 36` is 0 → `charset.charAt(0)` = 'a' → 'aaaaa'. Index 36^L-1 has all digits 35 → the last charset character → '99999'." Deeper: this *defines* the test vectors — the first/last keyspace positions are exactly `TARGET_AAAAA`/`TARGET_99999`. The loop fills `password[i]` from i=L-1 down to 0 while repeatedly `% N` and `/ N` the number — standard radix decomposition, LSB-first. Location: `PasswordGenerator:54-61`, `Config:28-35`.

**Q18: "Is `PasswordGenerator` thread-safe?"**
- Short: "Yes — by immutability: all fields `final` of immutable/referentially-stable types, no mutable state, so any number of worker threads can share one instance with zero synchronization." Deeper: this is the *strongest* form of thread safety (no synchronization needed at all) — better than "synchronized methods", because there is nothing to lock. Location: `PasswordGenerator:19-28`; shared at `WorkerClient:407` across all `Worker` threads.

## 8.5 ChunkManager (the big synchronization questions)

**Q19 (why — the flagship question): "Why are all public methods of ChunkManager `synchronized`?"**
- Short: "The ChunkManager is the single owner of chunk state. Handler threads call `assignNextAssignment`/`completeChunk` simultaneously, and the lease-scheduler thread calls `requeueExpiredChunks` — all of them read AND mutate the chunk list and statuses. Making every public method `synchronized` means they all lock the *same* monitor (`this`), so any sequence of read-check-act across these methods is atomic — a chunk can't be assigned and requeued in the same instant." Deeper: `synchronized` compiles to `monitorenter/monitorexit` — the JVM releases the monitor *automatically* on every exit path, including exceptions (no "forgot unlock"). Location: `ChunkManager:74,146,156,168,173,184,201,224,229,236,244,251`.

**Q20 (deadlock): "You also have `synchronized (coordinatorState)` in ClientHandler, and inside it you call ChunkManager methods which are themselves synchronized. Two locks — can that deadlock?"**
- Short: "Only if lock *order* can diverge. Here it cannot: every path that holds the `coordinatorState` lock and then enters ChunkManager is `state → manager`. No ChunkManager method ever acquires the state lock (nothing inside `synchronized(this)` calls back into synchronized blocks on `coordinatorState`). One consistent global order = no cycle in the wait-for graph = no deadlock." Deeper: *this* is the formal argument (lock ordering / no wait-for cycle). Also note the *opposite* order is avoided deliberately: `handleChunkResult` sends the RESULT_ACK *after* both locks are released, and the summary/close happens fully outside locks. Location: `ClientHandler:357-407,531-537`; `ChunkManager` (no back-lock).

**Q21 (why): "Why a linear scan `findChunkByChunkId` instead of a Map?"**
- Short: "Chunk ids are dense (0..n-1) and n is ~100 (TARGET_CHUNK_COUNT=100). An O(n) scan inside an already-locked method is nanoseconds; a `HashMap<Long,Chunk>` would add a second structure that every mutation (reslice-insert, requeue) must keep in sync — more code, no measurable gain at this scale." Deeper: know both answers and the scale argument; at 100k chunks you would switch (or use `chunks.get(chunkId)` if ids stayed index-aligned — they stop aligning after mobile-carve insertions, which is why it's a scan, not `get(id)`). Location: `ChunkManager:214-221`, `Main:36`.

**Q22 (why): "Why ArrayList for chunks and not LinkedList or Queue?"**
- Short: "We do O(1) `get(i)` scans repeatedly, and once in a while an *indexed insertion* in the middle (the mobile carve: `chunks.add(i, mobileChunk)`). ArrayList: O(1) get, amortized O(n) middle insert — fine at n≈100. LinkedList: O(n) get (walk + cache misses) makes every scan worse; a Queue can't do positional insert at all." Deeper: the decision hinges on the *mix* of operations: the carve insertion is rare, the scans are constant — array locality wins. Location: `ChunkManager:24,109-131`.

**Q23 (why): "Why is `completedCandidates` an AtomicLong if `completeChunk` is already synchronized?"**
- Short: "It is *also* read by `getCompletedCandidates()` which is synchronized, so under today's lock a plain long would work. AtomicLong makes the invariant robust: any *future* lock-free read (e.g. the monitor) still sees a well-defined latest value, and `addAndGet` is a single atomic read-modify-write if the update ever moves outside the lock. It costs nothing." Deeper: be honest about the redundancy — professors reward the "it would work as a plain field; I kept the atomic as defense-in-depth" answer over the false "the lock doesn't protect it." Location: `ChunkManager:27,152,168-170`.

**Q24 (what-if): "What if two workers request chunks in the same instant?"**
- Short: "Each handler thread enters `assignNextAssignment` and takes *different*... no — the *same* ChunkManager monitor: they queue. The first picks chunk #k, assigns it (status→ASSIGNED), releases. The second scans, sees #k no longer PENDING, takes #k+1. No double-assignment, because the *check-and-assign* is one critical section." Deeper: this is the "read-check-act atomicity" the whole synchronized design buys. Location: `ChunkManager:74-91`.

## 8.6 The server & client handler

**Q25 (why — flagship): "Why `ConcurrentHashMap.newKeySet()` for activeConnections instead of HashSet?"**
- Short: "Three threads touch that set: the accept thread adds, each handler thread removes its own socket in a finally, and close() iterates+clears from a third thread. HashSet under concurrent add/remove can corrupt its internal table and iteration can throw ConcurrentModificationException. newKeySet() gives a Set whose operations are individually thread-safe and whose iterators are weakly consistent — never throw CME." Deeper: `newKeySet()` (Java 8) returns a key-set view backed by a ConcurrentHashMap with a shared dummy value — the standard "thread-safe Set" idiom, since CHM has no newKeyView equivalent for sets you build yourself. `Collections.synchronizedSet` would work only with *external* locking around compound operations; CHM needs none. Location: `CoordinatorServer:45,47,176,183,188,208`.

**Q26 (why-modifier): "Does `final` on `activeConnections` make it immutable?"**
- Short: "No. `final` only freezes the *reference* — the field can't be reassigned. The *contents* are still mutated by other threads (add/remove) — that's exactly the point: one stable, shared, thread-safely-mutable set. A common exam trap: `final` = unassignable, not unmodifiable." Deeper: true immutability requires final reference AND immutable referent; here the referent is deliberately *not* immutable — that is why it is a concurrent set. Location: `CoordinatorServer:45`.

**Q27 (why): "Why a *cached* thread pool for client handlers and a *fixed* pool for the worker's hashing?"**
- Short: "The coordinator does not know how many workers will connect (and it's a small, bursty number) — cached pool = one thread per arriving connection, reuse for up to 60 s idle, no size to pre-guess. The worker's pool size is a *knob* (CLI arg, default = core count) — fixed pool = exactly `threadCount` threads, predictable CPU, reused across all chunks (startup cost once). Cached there would just grow to the same number with extra churn, and a fixed pool at the coordinator would either idle threads or reject the (N+1)-th worker." Deeper: cached pool parameters (core 0, max unbounded, SynchronousQueue, 60 s keep-alive) are the reason `RejectedExecutionException` can still occur — only after `shutdown()` — which is why `start()` has that specific catch with the `if (running)` rethrow. Location: `CoordinatorServer:120,184-193`; `Worker:48`.

**Q28 (why): "Why `ScheduledExecutorService` with `scheduleWithFixedDelay` for the lease sweep?"**
- Short: "Because I need a *periodic* task with clean lifecycle: the scheduler thread runs the sweep every 20 ms, and I can `shutdown()` it in close(). `scheduleWithFixedDelay` waits for each run to *finish* before scheduling the next — a slow sweep never overlaps itself (unlike `scheduleAtFixedRate`, which fires on the clock and lets late runs pile up). And a single scheduler thread also guarantees `detectDeadWorkers` (and `isWorkerDead`) has exactly one caller." Deeper: alternatives — a plain Thread with a while+sleep loop (no lifecycle handle, hand-rolled), or `ThreadPoolTimer`-style — all worse here; also the 20 ms period vs 10 s lease means requeue happens within ~20 ms of expiry. Location: `CoordinatorServer:71,307-321,335-353`.

**Q29 (why): "Why a *single* scheduler thread?"**
- Short: "`newSingleThreadScheduledExecutor` = a dedicated task serializes all sweeps in order. Correctness of dead-worker detection relies on that: `WorkerInfo.isWorkerDead()` is a check-then-set that is only safe with one caller; with a 2-thread scheduled pool, two sweeps could race and both log 'declared dead'." Deeper: if parallel sweeps were ever needed, the method would have to become atomic (`AtomicBoolean.compareAndSet`) — the current design instead restricts the caller. Location: `CoordinatorServer:71`; `WorkerInfo:40-46`.

**Q30 (why — flagship): "Why `AtomicBoolean closed`, and why `compareAndSet(false, true)` at the top of close()?"**
- Short: "close() can be called concurrently from the shutdown-hook thread, the one-shot shutdown thread, AND the accept loop's finally. I want *exactly one* of them to actually close things. `closed.compareAndSet(false, true)` is an atomic test-and-set: the winner (false→true) proceeds; every other caller reads true at the CAS and returns immediately. A plain boolean would let two threads both read false; a volatile boolean would fix visibility but not the race." Deeper: this is the idempotency gate; it also makes the Javadoc's "idempotent, safe from the shutdown hook" true by construction. Location: `CoordinatorServer:49,216-220`; callers: `Main:71`, `ClientHandler:666`, `CoordinatorServer:200`.

**Q31: "Why does close() close the client sockets *before* shutting down the pool?"**
- Short: "Handlers are usually *blocked* in `reader.readLine()`. `clientPool.shutdown()` alone doesn't wake them (shutdown() is graceful — it doesn't interrupt running tasks). Closing their sockets makes the blocked read return EOF/IOException *immediately*, so the handlers finish, the pool can terminate, and `awaitTermination` succeeds within its 5 s budget. Order = unblock the waiters first, then drain." Deeper: this is also why the `activeConnections` set exists at all — to reach every socket from close(). Location: `CoordinatorServer:234-250`.

**Q32 (difference): "Explain `shutdown()` vs `shutdownNow()` and where you use each."**
- Short: "`shutdown()` = graceful: no *new* tasks accepted, already-running ones finish. `shutdownNow()` = abrupt: interrupts running tasks and returns queued ones. My pattern everywhere is the standard escalation: `shutdown()` → `awaitTermination(5s)` → if not done, `shutdownNow()` → wait again (CoordinatorServer.awaitTermination:291-305; Worker.close():160-177; MonitorServer.close():204-216)." Deeper: the final `InterruptedException` path also calls `shutdownNow()` and then *restores* the interrupt flag (`Thread.currentThread().interrupt()`) — clearing it would lose the signal. Location: all three shutdown methods.

**Q33 (why): "Why `volatile boolean running`? Why not AtomicBoolean?"**
- Short: "`running` is a *flag read in a loop* and written once per side: `start()` sets true, `close()` sets false. I need *visibility* (the accept loop must see the false promptly) — volatile provides that. I do **not** need an atomic *transition* (nobody does a test-and-set on it), so AtomicBoolean would be extra machinery. The real stop happens on the socket close (accept() throwing SocketException); `running` is the co-check." Deeper: same visibility-only-vs-atomicity distinction as the WorkerInfo fields — name it, it recurs. Location: `CoordinatorServer:69,158-172,222-223`.

**Q34 (direct): "Walk me through a malformed line arriving from a worker."**
- Short: "`readLine()` gets the garbage, `Message.fromJson` throws `IllegalArgumentException` (its catch of JsonProcessingException wraps it), the inner catch logs it and calls `sendError` with the message — the connection *survives* and keeps reading. Only an `IOException` ends the connection; a bad line answers an ERROR and moves on." Deeper: the design rationale (ClientHandler javadoc 133-135): a malformed line must not kill a possibly-fine worker; the ERROR reply keeps the worker from hanging on a reply that will never come. Location: `ClientHandler:162-176`.

**Q35 (why — the deadlock flagship): "In finishRun you spawn a new Thread to call server.close(). Why not call it directly?"**
- Short: "finishRun runs *on a client-pool thread*. close() step 4 is `clientPool.shutdown()` + `awaitTermination` — if a pool thread waits for *its own pool* to terminate, and that task won't finish until it returns, it's a self-deadlock. From a brand-new thread outside the pool, the await is safe. That's why the code comments call it out explicitly." Deeper: the *other* close() entry points (shutdown hook, accept finally) are already outside the pool, so only this path needs the indirection. Location: `ClientHandler:600-614 (javadoc),666-672`; restriction documented at `CoordinatorServer:204-214`.

**Q36 (why): "Why is `sendMessage` synchronized?"**
- Short: "Because the *same* BufferedWriter is written by two different threads: this handler's own reply path, and the *terminal* ABORT broadcast from another handler via `broadcastAbort → pushAbort`. Synchronizing on the handler instance serializes exactly the writers of *this* connection, so a JSON line can't interleave with another. Locking on the handler (not a global lock) keeps worker A's abort from delaying worker B's reply." Deeper: `synchronized method` = monitor on `this`; the alternative `synchronized (writer) { ... }` would work too (synchronizing on the *resource*) — method-level is the idiom here. Worker side mirrors it: `WorkerClient.send` is synchronized because the *main* thread and the *heartbeat* thread both write that socket. Location: `ClientHandler:713-726`; `WorkerClient:257-264`.

**Q37 (why): "Why build the response payload *inside* `synchronized (coordinatorState)` but `sendMessage` *outside* it?"**
- Short: "Under the lock I read consistent state (found? which chunk to assign? done?) — that read-decide must be atomic. Sending over TCP is *blocking I/O* and can take milliseconds or more; doing it under a global lock would let one slow worker stall *every* other worker's requests. So: decide under the lock, communicate outside it — the standard 'no blocking I/O in a critical section' rule." Deeper: same for the log line (deferred `assignmentLog` printed after the lock). And the *exactly-once* finish (`finishRunIfFirst`) is also deferred to after the lock — CAS makes it safe to run outside. Location: `ClientHandler:355-420,531-581`.

**Q38 (direct): "What are the four cases in `handleChunkRequest`, in order?"**
- Short: "1) password already found → ABORT; 2) a PENDING chunk exists → assign it and reply CHUNK_ASSIGNMENT (with workerId, chunkId, start, end, generation, expiresAt); 3) no pending chunk AND finished==total → DONE, and flag `runDone` so the terminal NOT_FOUND cleanup runs exactly once after the lock; 4) no pending chunk but work is still in flight (all chunks ASSIGNED) → WAIT." Deeper: the ordering matters — found-check *first* so a late worker stops instantly; the exhaust-check *inside* the lock so the count is consistent. Location: `ClientHandler:342-420`.

**Q39 (why — security): "A worker sends CHUNK_RESULT with found=true and a password. Why doesn't the coordinator just trust it?"**
- Short: "It re-hashes: `HashingService.matches(password, targetHash)` computes SHA-256 of the *claimed password* and constant-time-compares it to the target. Only if *that* passes does it touch state. A buggy or malicious worker can never declare a win — and the (workerId, generation) lease check independently rejects stale results." Deeper: defense in depth — three independent gates: type validation, lease fencing, cryptographic verification. `matches` uses `MessageDigest.isEqual` (constant-time) + a per-thread digest. Location: `ClientHandler:518`, `HashingService:38-40,50-54`.

**Q40 (why): "Why does the coordinator send the target hash back to the worker in REGISTER_ACK?"**
- Short: "So the worker has *no* local per-run configuration — one source of truth. The coordinator (and its CLI) defines the run; the worker just hashes whatever it's told. Adding a key/charset change requires no worker rebuild or restart of its config." Deeper: the Javadoc (Main:15-18, WorkerClient:326-330) states this principle; it's also why REGISTER_ACK carries three fields and the worker validates all three are present (WorkerClient:401-404). Location: `ClientHandler:316-318`; `WorkerClient:397-407`.

### 8.9 MonitorServer (Q41–Q47)

**Q41 (direct): "What is MonitorServer and why does it have its own port?"**
- Short: "It's the bonus live dashboard: a small embedded HTTP server on port 5001 that serves a static HTML page (`/`) and a JSON snapshot (`/stats`). It runs on a separate port so watching the cluster never touches the TCP worker protocol on port 5000." Deeper: the Javadoc (MonitorServer:18-40) says it is *intentionally an observer* — it holds no locks of its own and never mutates run state, so it cannot influence the protocol. Port: `MONITOR_PORT = 5001` in CoordinatorServer:80; created in the constructor at MonitorServer:85. Location: `coordinator/MonitorServer.java`.

**Q42 (why): "Why does MonitorServer create its own HTTP executor instead of using the JDK default?"**
- Short: "Because a *custom* executor passed to `HttpServer` is NOT shut down by `server.stop()` — only the auto-created default is. Since the default pool's threads are not daemons, using it would keep the JVM alive after the run; the explicit executor lets `close()` drain it." Deeper — this is stated in both the field Javadoc (MonitorServer:44-51) and `close()` (MonitorServer:197-216). The executor is a fixed pool of 2 (MonitorServer:86); `server.setExecutor(httpExecutor)` at line 90; `close()` does `stop(0)` → `shutdown()` → await 2 s → `shutdownNow()` (MonitorServer:206-215). Classic hidden dependency of `com.sun.net.httpserver`.

**Q43 (direct): "What endpoints does the dashboard register, and how?"**
- Short: "Create contexts with method references: `server.createContext(\"/\", this::handleIndex)` and `createContext(\"/stats\", this::handleStats)` at MonitorServer:87-88 — each maps a path prefix to an `HttpHandler`." Deeper: `handleIndex` (MonitorServer:105-112) returns the static text block with `Content-Type: text/html`; `handleStats` (117-136) serializes `buildStatsJson()` to bytes, returns 500 with `{}` if serialization throws (a stats glitch must not take the dashboard down, 121-130). `sendResponseHeaders(200, body.length)` then writes via try-with-resources on the response body stream.

**Q44 (why): "Why is buildStatsJson() synchronized?"**
- Short: "Because `handleStats` can be called concurrently by the two HTTP-pool threads (two browser tabs, or a burst), and the method builds one consistent ObjectNode by sampling several shared stores — `runStats`, `chunkManager`, `workerRegistry`, `coordinatorState`. The synchronized keyword uses the MonitorServer instance as the lock, so two snapshot builds never interleave." Deeper: MonitorServer:141. Note the method reads each store's public query methods (which have their own locking/atomics); the extra sync makes the *combination* atomic at a single point in time — one coherent picture per HTTP call. It does **not** synchronize on the data sources, so it never participates in the protocol's lock graph.

**Q45 (API): "Explain getResponseHeaders, sendResponseHeaders, and getResponseBody in the handlers."**
- Short: "Three-step HttpExchange contract: set response headers first (`Content-Type`), then `sendResponseHeaders(200, bodyLength)` which flushes the status line + headers to the wire and declares the body size (or -1 for chunked), then write the body through the returned `OutputStream`." Deeper: both handlers follow the identical shape (MonitorServer:106-111, 131-135). The try-with-resources closes the body stream, which marks the exchange done. Note 200 means OK; 500 is the only error used (125). If you call the write after close or send headers twice, you get an `IllegalStateException`.

**Q46 (why): "Why is DASHBOARD_HTML a text block instead of concatenated Strings?"**
- Short: "The page is ~500 lines of HTML+CSS+JS with quotes, newlines and indentation — a text block (`\"\"\" … \"\"\"`, MonitorServer:226-717) keeps it literally readable in source; the alternative would be hundreds of `\\n` escapes." Deeper: text blocks were finalized in Java 15 (the project targets Java 21). The compiler strips the *incidental* common indentation and drops blank lines' significance, so the indentation you see in the source doesn't leak into the HTML. `@param` note: it's a `private static final String` compile-time constant — built once per class load.

**Q47 (difference): "What is alive vs dead in the dashboard, and how does it stay consistent with the coordinator?"**
- Short: "Alive = heartbeat younger than `HEARTBEAT_DEAD_AFTER_MS = 7_000` ms (MonitorServer:64, 187-188); dead otherwise. The constant deliberately *duplicates* the one in CoordinatorServer:77 — the dashboard mirrors the same liveness rule the real requeue logic uses." Deeper: MonitorServer only *visualizes*; it never calls requeue. It reads `workerRegistry.snapshot()` (copy of WorkerInfo) and `lastHeartbeatMs` (MonitorServer:165, 187). A worker appears dead here exactly when (or right before) the coordinator's scheduler would requeue its chunks.

### 8.10 Worker and HashCracker (Q48–Q56)

**Q48 (why): "Why does Worker use a fixed thread pool, and why is it created once?"**
- Short: "Fixed because the hash capacity of this machine is exactly `threadCount` — more threads would only add scheduling overhead, and a pool that resizes cannot be reasoned about. Created once in the constructor (Worker:48) so thread-startup cost is paid once per worker lifetime and reused for every chunk." Deeper: `Executors.newFixedThreadPool(threadCount)` — bounded, LIFO wait queue. The class Javadoc (Worker:18-19) states the reuse rationale explicitly. Pool size = CLI arg 3 or `availableProcessors()` (WorkerClient:347-349).

**Q49 (why/algorithm): "Explain the chunk-split math. Why does the first `remainder` threads get one extra?"**
- Short: "A range of `total` indexes over `t` threads can't always divide evenly. Base size = `total / t`; the first `total % t` threads receive one extra index (Worker:76-77, 95). The slices are contiguous via a running `currentStart`, so the union is exactly `[start, end)` with no overlap and no gap." Deeper: with total=10, t=3: sizes 4,3,3. The `if (currentSize == 0) continue;` guard (Worker:96-98) handles the legitimate edge where the pool has more threads than indexes left. Correctness argument: sum of sizes = t·(total/t) + (total mod t) = total.

**Q50 (why): "Why use a CompletionService instead of just calling future.get(i) in order?"**
- Short: "`Future.get(i)` waits for task *i* in *submission* order — you'd block on the slowest slice even after a faster one already found the password. A CompletionService's `take()` returns whichever task *finished first* (Worker:119-121), so the first non-null result wins immediately and the still-running siblings are interrupted." Deeper: `ExecutorCompletionService` (Worker:86) is a `CompletionService` adapter over the pool — internally it submits each task through a decorated callable that publishes its Future to a `BlockingQueue` on completion. Trade-off: you lose per-task addressing (no `futures.get(3)`), only ordering by completion, which is exactly what a search wants.

**Q51 (why): "How does cancellation of an in-flight chunk work, thread by thread?"**
- Short: "Three layers. (1) The remote ABORT/EOF wakes the WorkerClient reader thread, which invokes the `cancellationHook` = `worker::cancelCurrentChunk` (WorkerClient:415) — that does `activeCancellation.set(true)`. (2) Meanwhile, in `Worker.processChunk`, a local `found` was set and `future.cancel(true)` interrupts the sibling threads (Worker:123-124). (3) Inside `HashCracker.searchRange`, *every* loop iteration checks `found.get() || cancelled.get() || Thread.currentThread().isInterrupted()` (HashCracker:49) and returns null — so stop latency ≤ 1 hash, microseconds. Note cancellation is **cooperative**, not preemptive: no thread is killed."

**Q52 (why): "activeCancellation is a volatile field of type AtomicBoolean — why not just an AtomicBoolean directly, or an ordinary boolean?"**
- Short: "An ordinary boolean has no visibility guarantee across threads. The `volatile` on the *reference* publishes the *current* AtomicBoolean object itself: `cancelCurrentChunk` snapshots it once (`AtomicBoolean cancellation = activeCancellation;` Worker:148) and then CAS/set on that snapshot — safe even if a new chunk swaps the reference mid-flight. Between chunks the field is null (worker:138 sets it back to null), and null-check makes that a no-op." Deeper: the field is reassigned per chunk (Worker:90, 138), so a plain `static`-style single AtomicBoolean would let a cancellation meant for chunk N leak into chunk N+1. The volatile read at Worker:148 is the happens-before edge that makes the *current* flag visible to the cancelling thread.

**Q53 (why): "Why is HashCracker all static with a private constructor?"**
- Short: "It's a utility/namespace class: it holds no state — every piece of state (`found`, `cancelled`, generator, target) arrives as parameters. A private constructor (HashCracker:20-21) prevents instantiation; static methods make it impossible to call the class without the required state. That's what makes it trivially thread-safe: concurrent calls share nothing." Deeper: contrast with `Worker`, which *is* stateful (owns the pool). Same idiom as `HashingService` (private ctor at line 17). Statelessness is the design: the Javadoc (HashCracker:13-15) says so explicitly.

**Q54 (why): "Why does the winner claim the result with compareAndSet instead of just returning the password?"**
- Short: "Two threads can hash the same index or both find the same password in the same window. `found.compareAndSet(false, true)` (HashCracker:56) grants exactly one thread the right to return the password; everyone else that sees `found.get()` true returns null. That's why the Javadoc says the password 'costs at most one extra candidate'." Deeper: it's the *one-shot winner* idiom used three times in the project — here at chunk level (HashCracker:56), in `CoordinatorState.reportPassword` (CoordinatorState:33) and `setOutcome` (CoordinatorState:52) at run level. Atomic compare-set on `false→true` is the canonical CAS usage.

**Q55 (direct): "What does processChunk return, and what happens to unfinished siblings?"**
- Short: "Returns the found password (first non-null completion), or null if the whole chunk was clean. On a find it calls `future.cancel(true)` on every submitted future (Worker:124) — `cancel(true)` = interrupt the thread if it's still running. The finally block always re-nulls `activeCancellation` (Worker:138)." Deeper: the `try/catch/finally` (Worker:116-139) also cancels all futures before re-throwing an `InterruptedException | ExecutionException`, so no hashing thread is ever orphaned.

**Q56 (why): "Worker.close() — why shutdown, then await 5 s, then shutdownNow?"**
- Short: "Escalation pattern: first `shutdown()` (Worker:162) lets in-flight tasks finish; if that takes >5 s, `shutdownNow()` (Worker:167) interrupts stragglers; one more 5 s await, then give up and log. `InterruptedException` during the wait → `shutdownNow()` plus `Thread.currentThread().interrupt()` (Worker:173-176) to *restore* the interrupt status that await consumed." Deeper: same idiom as CoordinatorServer.awaitTermination (CoordinatorServer:291-305) — the project standard. Restoring the flag is the textbook rule: catching InterruptedException clears it; re-setting tells the caller up the stack that interruption happened.

### 8.11 HashingService (Q57–Q63)

**Q57 (why — the exam favorite): "MessageDigest is not thread-safe. What did you do about it, and why this way?"**
- Short: "Requirement 1 of the project: each hashing thread keeps its **own** `MessageDigest` in a `ThreadLocal` (HashingService:21). Threads never call `update()`/`digest()` on a shared instance, so there is no interleaving of partial digests — no lock needed at all."

**Q58 (difference): "Compare the three possible designs for thread-safe hashing."**
- Short: "(1) **Synchronized shared instance** — correct but serializes all threads through one lock: hashing becomes single-threaded anyway, defeating the pool. (2) **Fresh `MessageDigest.getInstance` per call** — thread-safe (local variable) but allocates + initializes an instance per candidate: 60 M candidates means 60 M allocations, garbage storms. (3) **ThreadLocal** — each thread lazily creates exactly one instance (`ThreadLocal.withInitial`, HashingService:21-27) and reuses it forever: zero per-call allocation, zero contention. That's why it wins here." Deeper: the lambda in `withInitial` runs `MessageDigest.getInstance("SHA-256")` once per thread that first calls `get()`. A pooled thread therefore caches its digest for the whole run.

**Q59 (why): "What would break if sha256() forgot digest.reset()?"**
- Short: "`MessageDigest` **accumulates** everything ever passed to it since the last reset. Without `reset()` (HashingService:52), the second hash is computed over `text1 + text2`, the third over `text1 + text2 + text3` — every hash after the first one is wrong." Deeper: the Javadoc (HashingService:45-48) states the mandate. `digest(byte[])` = `reset + update + digest` in one call is equivalent, which is why the two-line form (reset, then `digest(bytes)`) makes the invariant visible.

**Q60 (why): "Why getBytes(StandardCharsets.US_ASCII) and not the platform default?"**
- Short: "`str.getBytes()` without a charset uses `file.encoding`, which differs per JVM/OS — the *same* password could hash to different bytes on two machines, silently breaking the whole comparison. The keyspace is a-z0-9 (all < 128), so US_ASCII is exact, zero-width-loss, and identical everywhere (HashingService:53)." Deeper: `StandardCharsets.US_ASCII` is a Java 7+ constant (no more `UnsupportedEncodingException` to handle).

**Q61 (difference): "Why MessageDigest.isEqual and not Arrays.equals for comparing the 32 result bytes?"**
- Short: "`MessageDigest.isEqual` (HashingService:39) is **constant-time** — it always inspects the full length regardless of where a mismatch occurs. `Arrays.equals` bails out on the first differing byte, so the time it takes leaks how many leading bytes of the correct secret prefix the wrong password got right: a remote timing side channel (the 2013 'BREACH-style' hash comparison attack)." Deeper: in a brute-force tool the risk is theoretical (an attacker who measures the server's response time to *our* verification), but using the constant-time primitive costs nothing and is the correct habit for anything password-related.

**Q62 (direct): "What's the role of targetToBytes, and why is length 64 enforced?"**
- Short: "SHA-256 output is 32 bytes = 64 lowercase hex characters. `targetToBytes` (HashingService:30-35) checks `target.length() == 64` then uses `HexFormat.of().parseHex` to decode. The coordinator then *defensively clones* the byte array (CoordinatorServer:105, ClientHandler:120) so later mutation or `reset` surprises can't corrupt a shared target." Deeper: `HexFormat` is Java 17+ — the reason the project can require Java 21. The defensive clone is cheap (32 bytes) and the project's documented pattern for shared `byte[]`.

**Q63 (why): "Why is toHex hand-rolled with String.format('%02x') instead of HexFormat.of().formatHex?"**
- Short: "It works — but it's slower: `String.format` builds a `Formatter` per call. A production version would be `HexFormat.of().formatHex(bytes)`. Here `toHex` is called once per registration (REGISTER_ACK), never in the hot loop, so the speed loss is irrelevant (HashingService:57-63). The pre-sized `StringBuilder(bytes.length * 2)` shows the intent: 2 hex chars per byte." Deeper: good answer for 'where *would* your code be faster in production' — name the hot path you *would* change.

### 8.12 WorkerClient — transport & reader thread (Q64–Q70)

**Q64 (architecture): "Walk me through how one worker talks to the coordinator. How many threads are involved, and what does each do?"**
- Short: "Three: (1) the **main thread** runs the protocol loop in `WorkerClient.main` (341-562) — sends messages via `send()` (258-264, `synchronized`) and waits for replies via `receive()` (274-285) which polls the inbox; (2) the **daemon reader thread** `worker-socket-reader` (132-134) blocks on `reader.readLine()` and *feeds the inbox* — this is what makes cancellation cheap; (3) the **daemon heartbeat thread** `worker-heartbeat` (162-186) sends a one-way ping every 2 s carrying the current chunk id." Deeper: plus the `threadCount` hashing pool inside `Worker`. The inbox is a `LinkedBlockingQueue` created unbounded (WorkerClient:67).

**Q65 (why): "Why is there even a separate reader thread? Can't the main thread just read the socket?"**
- Short: "If the main thread read the socket, it would be busy *hashing* for up to a whole chunk and could not see an ABORT arriving in the middle. The dedicated reader observes the connection *independently of what main is doing*; on ABORT or EOF it calls the cancellation hook (which flips the chunk's cancelled flag) and drops a message/poison into the inbox, so the main thread stops on its next iteration — within one hash." Deeper: class Javadoc WorkerClient:31-37 — "That design is what makes global cancellation cheap (PDF Requirement 3)." The reader is the *authority* on run-end; the heartbeat thread just stops pinging on socket death (173-175).

**Q66 (why): "What is the POISON message, and why a separate static instance?"**
- Short: "`POISON` (WorkerClient:55-58) is a single `Message` of type ABORT created once. When the connection ends by EOF (not by an explicit ABORT line), the reader has no real message to deliver, so it offers this sentinel (WorkerClient:246). `receive()` treats *identity* `message == POISON` (WorkerClient:277) as 'run ended' and returns null — exactly like a real ABORT." Deeper: the classic **poison pill** from producer-consumer patterns. Identity (`==`) works because it's a single `static final` instance — never deserialized, never copied. A real ABORT carries the actual reason payload (209-213) — both paths converge on `null` → main breaks out.

**Q67 (why): "Why is inbox a LinkedBlockingQueue with offer() rather than an ArrayBlockingQueue or ArrayDeque?"**
- Short: "(a) Unbounded: `offer()` on a `LinkedBlockingQueue` never blocks (it only blocks when capacity is finite) — the Javadoc says so at WorkerClient:234-237 — so the reader thread can never stall, no matter how fast the coordinator pushes. (b) `offer` vs `add`/`put`: offer returns a boolean and never throws for capacity. ArrayBlockingQueue requires choosing a capacity at construction; ArrayDeque is unsynchronized — wrong for cross-thread use." Deeper: `LinkedBlockingQueue` uses two locks (put-take) — here only one direction writes. The queue is effectively ≤2 messages (request–response rhythm), so unbounded is zero-cost in practice.

**Q68 (why): "Why are readerThread and heartbeatThread daemons?"**
- Short: "`readerThread.setDaemon(true)` (WorkerClient:133) and `heartbeatThread.setDaemon(true)` (185): they exist only to serve the connection. When the main method returns, non-daemon threads would keep the JVM alive hanging on `readLine()` / `Thread.sleep()`; daemons die with the JVM automatically. Additionally their loops self-terminate on `runEnded` / EOF." Deeper: daemon = no role in program correctness for shutdown; if the main thread blocks forever in `readLine`, a daemon JVM is the safety net. Note the worker's hashing pool is NOT daemon — it's managed explicitly via `worker.close()` in the finally (WorkerClient:553).

**Q69 (API): "explain socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)"**
- Short: "Three-arg `connect` = the **2-arg version plus a deadline**: if the TCP three-way handshake doesn't complete within 5 s (WorkerClient:45, used at 101), it throws `SocketTimeoutException` (a subtype of `IOException`) instead of hanging for the OS-level default (often 75 s+). A constructor `new Socket(host, port)` has **no** timeout option." Deeper: `InetSocketAddress` is the `SocketAddress` abstraction (hostname + port); `Socket.connect(SocketAddress, int)` is the API. The constructor catches the failure, closes the socket, and uses `e.addSuppressed(closeError)` (106) so the cleanup failure doesn't hide the original connect error.

**Q70 (direct): "What does receive() do, and what are its four outcomes?"
- Short: "`receive()` (WorkerClient:274-285) = `inbox.poll(READ_TIMEOUT_MS, MILLISECONDS)` — blocking wait with 15 s cap. Outcomes: (1) a valid Message (any normal response); (2) null *from timeout* → `TimeoutException` (main prints 'No reply… exiting', 438-440); (3) null *because of the POISON* or a delivered run-end marker → returns null (main breaks: 'run ended on the coordinator side', 443-447); (4) `InterruptedException` → restore the flag (`Thread.currentThread().interrupt()`) and wrap in `IllegalStateException`." Deeper: poll(timeout) is the *only* way to get a timed wait on a BlockingQueue; `take()` would block forever on a dead connection — the whole point of the timeout is a liveness check on the coordinator itself.

### 8.13 WorkerClient — main loop, close, misc (Q71–Q77)

**Q71 (direct): "Which fields of WorkerClient are volatile, and why each one?"**
- Short: "`runEnded` (72) — written by the reader thread, read by main; `cancellationHook` (74) — installed by main *before* register, called from reader thread later; `activeChunkId` / `activeGeneration` (84-86) — written by main when an assignment arrives, read by the heartbeat thread for every ping; `heartbeatStopped` (90) — set in `close()` (301), checked by the heartbeat loop. In every case: one thread publishes, another observes, no other synchronization between them — that's the textbook definition of a field that needs `volatile` (or an atomic/lock)."

**Q72 (why): "Why is send() synchronized when the protocol is request–response?"**
- Short: "Because there are *two* senders on the same writer: the main thread (REGISTER, REQUEST_CHUNK, CHUNK_RESULT) and the heartbeat thread (HEARTBEAT every 2 s). A heartbeat line can arrive in the middle of a CHUNK_RESULT's write; BufferedWriter has no internal line-level atomic guarantee, so unsynchronized writes would interleave JSON mid-line → malformed message on the coordinator side. `synchronized send` (WorkerClient:258) serializes every write through the object monitor." Deeper: symmetric design to `ClientHandler.sendMessage` (ClientHandler:721) — on *both* sides the writer is shared by ≥2 threads, so both sides guard it. On the coordinator side the competing write is the ABORT push-from-another-handler; here it's the heartbeat.

**Q73 (why): "WorkerClient.close() sets heartbeatStopped and then closes the socket — why is that enough to stop both daemon threads?"**
- Short: "`socket.close()` (WorkerClient:302) unblocks the reader mid-`readLine()` → `readLine` returns null or throws IOException → `onConnectionEnd` fires (one more poison). The heartbeat loop either hits the flag (301) or its `send` throws IOException on the dead socket and the catch block exits the loop (172-176). No join() needed: threads end within their current iteration; as daemons they'd die with the JVM anyway." Deeper: `close()` is intentionally *not* idempotent-guarded like the server's — main's single try-with-resources call is the only caller (364, 551-554 in practice). Closing the socket is the universal unblock for *both* reader threads: read() and any pending write().

**Q74 (why): "Thread.sleep(500) in the WAIT case — what if the coordinator never assigns again for 20 seconds?"**
- Short: "The loop is `send REQUEST_CHUNK → receive (15 s timeout) → WAIT → sleep 500 → repeat`. So in the worst case the worker checks every ~500 ms while idle; if the coordinator stays silent, `receive()` throws `TimeoutException` after 15 s and the worker exits (438-440). The heartbeat runs the whole time on its own thread, so liveness is unaffected. 500 ms is a tuning choice: short enough to pick up work fast, long enough not to hammer the coordinator." Deeper: `Thread.sleep` releases no locks (we hold none) but *does* clear-on-interrupt: catching `InterruptedException` must restore the flag (done at 179-181 in the heartbeat loop).

**Q75 (api — exception technique): "e.addSuppressed(closeError) — what is it and when do you use it?"**
- Short: "Java 7+ `Throwable.addSuppressed(Throwable)` attaches a *second* exception to a *primary* one that is being thrown/propagated, so `printStackTrace` shows both. Pattern in a finally/catch: when cleanup itself fails while you're already handling another failure (WorkerClient:102-107), you throw the original error but record the cleanup failure as suppressed rather than losing either." Deeper: the alternative — `if (closeError != null) e.addSuppressed(closeError)` — is exactly what `try-with-resources` does *for you* on implicit close. Recognize the idiom.

**Q76 (why): "Why try-with-resources on the WorkerClient in main instead of try/finally + close()?"**
- Short: "It implements `AutoCloseable` (42), so `try (WorkerClient client = new WorkerClient(host, port))` (364) guarantees `close()` runs exactly once, even if REGISTER throws, `Integer.parseInt` blows up, or the protocol loop breaks out. try/finally is the same, but 4 more lines and the classic mistake of forgetting `if (client != null)`." Deeper: `AutoCloseable.close() throws Exception` (vs `Closeable extends it with IOException`) — here WorkerClient.close() throws `IOException` explicitly (300) which is a narrowing — callers must still handle it, TWR propagates it automatically.

**Q77 (direct): "The work loop's `switch (response.getType())` — what are the five branches and what must the worker NOT do after a found-from-us?"**
- Short: "WAIT → sleep(500) + continue (450-455). DONE → print NOT FOUND + break (456-459). ABORT → break (460-463). ERROR → throw IllegalStateException (464-465). CHUNK_ASSIGNMENT → hash, then check `client.isRunEnded()` (501) — if true skip reporting the now-meaningless result and break — otherwise send CHUNK_RESULT, wait for RESULT_ACK, verify it's an ack, and break on `foundPassword != null` (536-539)." Deeper: the 501-504 check is the "cancellation happened *during* hashing" branch: the chunk was cancelled by the hook; reporting it would be noise (or worse: rejected as stale). Note the `setActiveChunk(-1, 0)` at loop top (428) and `setActiveChunk(chunkId, generation)` before `processChunk` (484) — the heartbeat always reports the *current* in-flight range.

### 8.14 Main entry point (Q78–Q83)

**Q78 (direct): "Walk Main.main in order."**
- Short: "1. `resolveTarget(args)` (line 43) — CLI override or compiled default. 2. Build `Config` (45). 3. `totalCombinations = config.totalCombinations()` and reject ≤0 (47-51). 4. `chunkSize = Math.max(1L, Math.ceilDiv(totalCombinations, TARGET_CHUNK_COUNT))` (53) → `new ChunkManager(totalCombinations, chunkSize)` (54). 5. Fresh `WorkerRegistry` + `CoordinatorState` (55-56). 6. `HashingService.targetToBytes` (57). 7. `new CoordinatorServer(...)` (60-68). 8. **`Runtime.getRuntime().addShutdownHook(new Thread(server::close))` (71)**. 9. `server.start()` (79) — blocks until run ends. 10. Print outcome (81-86)."

**Q79 (why): "Runtime.addShutdownHook(new Thread(server::close)) — what does it do and why is it safe to call server.close() from a hook thread?"**
- Short: "When the JVM starts shutting down (Ctrl+C, kill, System.exit, all non-daemon threads finished), the hook runs `server.close()` on a fresh thread — guaranteeing a full graceful cleanup (sockets, pools, scheduler) even under hard interrupt. Calling close() from that hook is *safe* while a handler thread would *deadlock* (see Q38 in §8.6: close() awaits the client pool's termination)." Deeper: shutdown hooks run concurrently with each other; the ordering here — hook starts, close() CAS (CoordinatorServer:218) means if the run already closed itself, the hook is a no-op. Note the Javadoc: `server::close` binds a bound method reference on an instance — a `Runnable` via `new Thread(Runnable)` constructor.

**Q80 (direct): "Why Math.ceilDiv and not (totalCombinations + TARGET - 1) / TARGET?"**
- Short: "`Math.ceilDiv(x, y)` (Java 18+, used at Main:53) is the exact ceil-division operator: it handles negatives and overflow edge cases you'd have to hand-roll. The `Math.max(1L, …)` guards the tiny-keyspace case where totalCombinations < TARGET_CHUNK_COUNT → chunkSize must not be 0." Deeper: `Math.ceilDiv` was added in Java 18 (the project targets 21 — a good 'what's new' answer). ChunkManager then derives `totalChunks = (total + chunkSize - 1) / chunkSize` and the last chunk can be shorter — that's why the Worker split math has a remainder branch.

**Q81 (why): "resolveTarget: switch (a.toLowerCase()) over Strings — when is a String switch legal?"**
- Short: "Java 7+ compiles a `switch` over String to an implicit `hashCode()` lookup → equality check (effectively a hash map on constants; the bytecode uses `String.hashCode` + `equals`). It's only legal when every case label is a **compile-time constant** string literal. Main:113-126 uses five literals; the `default:` case handles both regex fallbacks ('raw hex' lowercase 126-128, and 'uppercase hex' normalized to lowercase 129-132), and throws on anything else (133-137)." Deeper: `Config` requires *lowercase* hex (hence the `.toLowerCase()` normalization before validating). The regex `[0-9a-f]{64}` is the cheap-and-precise check.

**Q82 (direct): "import static common.Config.\*; (Main:10) — what does it enable, and is it dangerous?"**
- Short: "It pulls every *static member* of `Config` (the five `TARGET_*` constants, `CHARSET_DEFAULT`, `LENGTH_DEFAULT`) into Main's namespace so `TARGET_99999` at line 25 resolves without a qualifier. Not dangerous by itself, but a wildcard **static** import in particular can create shadowing/confusion — most style guides recommend importing only the constants you need. Main actually uses only `TARGET_99999` (25) plus the named references in `resolveTarget`."

**Q83 (direct): "Where does '99999' come from, and why is it a valid named target?"**
- Short: "Because with charset a-z0-9 (N=36), L=5 (Main:29), the keyspace enumerates as a base-36 odometer: index 0 = 'aaaaa', index 36⁵−1 = '99999'. Both are the boundary strings of every run — perfect regression vectors, one for 'immediately found' and one for 'only the last index'. `TARGET_NOT_FOUND` is the all-zero hash, which no password of this keyspace produces, so the run exercises the full NOT_FOUND path (Config:41)." Deeper: `TARGET_IMCQ6` is the mid-keyspace vector. The 'not-found' path matters as much as 'found' — it's the path that tests DONE + cancellation + NOT_FOUND summary code (Main:84-85).

### 8.15 Cross-cutting Java syntax & OOP (Q84–Q95)

**Q84 (direct): "Where is `var` used, and what does the compiler actually do with it?"**
- Short: "`var` (Java 10+) infers the *local variable's* type from the initializer; it is **not** dynamic typing. In this project: `for (var entry : runStats.snapshot().entrySet())` (ClientHandler:652) → `Map.Entry<String, RunStats.WorkerStats>`; `var factory = JsonNodeFactory.instance;` (WorkerClient:362). Rules: `var` only for local variables / enhanced-for — never for fields, method params, or return types; the initializer must be non-null (a `var x = null;` is a compile error)." Deeper: benefit = shorter generics (`var entry` hides `Map.Entry<String, WorkerStats>`); drawback = you must be able to *name* the type on demand — an exam favorite follow-up.

**Q85 (direct): "RunOutcome — what kind of class is it, and what do you get 'for free' from a record?"**
- Short: "`public record RunOutcome(boolean found, String password)` — a **record** (Java 16+, preview in 14/15). For free: a canonical constructor, accessors named after the components (`found()`, `password()` — NOT getters), `equals`/`hashCode`/`toString` based on all components, and it's `final`. Plus static conveniences: `RunOutcome.NOT_FOUND` and the factory `RunOutcome.found(password)` (RunOutcome:10-13)." Deeper: records are designed for *immutable value carriers*. Use them where identity doesn't matter but *value equality* does — here CoordinatorState compares outcomes, and `found()` is the accessor used at ClientHandler:627/634.

**Q86 (difference): "Lambda vs method reference — where does the project use each?"**
- Short: "Lambda: the anonymous logic — the lease scheduler task (`leaseScheduler.scheduleWithFixedDelay(() -> {...}, ...)` CoordinatorServer:308), the reader threads (`() -> readLoop`, WorkerClient:132), the worker pool tasks (Worker:102), the shutdown hook. Method reference: where an *existing* method fits — `server::close` (Main:71) bound instance, `this::handleIndex` / `this::handleStats` (MonitorServer:87-88), `worker::cancelCurrentChunk` (WorkerClient:415). They're interchangeable whenever the lambda body is exactly one method call." Deeper: `x::method` is desugared into a lambda at compile time; bound refs (`this::`, `obj::`) capture the object; unbound (`String::valueOf`) leave the receiver to the first argument. Method refs read *intent* ("I'm wiring this method in") vs lambdas ("new logic here").

**Q87 (why): "NoSuchAlgorithmException is checked — how do you handle it in a static ThreadLocal initializer?"**
- Short: "You *can't* declare a checked exception from a lambda assigned to `Supplier`, so it's wrapped: `throw new IllegalStateException(\"SHA-256 is not available\", e);` (HashingService:24-26). Rationale: every JVM implementation *must* support SHA-256 (JCA requirement), so a throw here means a broken JVM — a fatal environment bug, i.e. an unchecked `IllegalStateException` is the correct category." Deeper: the general rule — checked exceptions should cross API boundaries where the *caller* can do something. When the only reasonable reaction is 'this program can't run', wrap in a runtime exception. Same reason Main's `server.start()` IOException is declared, but a hash algorithm lookup failure is not.

**Q88 (direct): "What is Objects.requireNonNull(x, \"msg\") doing in the constructors?"**
- Short: "Defensive null-check with a *named* message: `Objects.requireNonNull(chunkManager, \"ChunkManager is required\")` (CoordinatorServer:93-96). Compared to a hand-written `if (x == null) throw ...` it's a one-liner; compared to no check, it fails *fast at construction* with a clear message instead of an NPE much later inside the run." Deeper: a classic fail-fast idiom; the message names which of several similar constructor args was null.

**Q89 (why): "targetHash.clone() in two places — why clone a byte[]?"**
- Short: "Because `byte[]` is mutable and reference-passed. Without copying, every holder (CoordinatorServer:105, ClientHandler:120) shares one array — one holder calling `digest.reset()` doesn't touch it, but any accidental `System.arraycopy` or `Arrays.fill` on a shared target would corrupt the run for everyone. A 32-byte clone is free; it makes each holder's copy *defensive*." Deeper: same category as `String` constants being `final` — immutable-state discipline. (A truly immutable alternative is `byte[]` wrapped in no one, or using a `ByteBuffer.asReadOnlyBuffer`-style wrapper — not worth it for 32 bytes.)

**Q90 (direct): "10_000L, 5_000, 2_000, 7_000 — what are underscores and the L?"**
- Short: "Underscores are digit separators (Java 7+): compile-time only, the bytecode sees `10000L`. The `L` makes literals `long` (without it `10_000` is an `int`; assigning to a `long` still works by widening, but explicit L signals intent and protects you if a value exceeds Integer.MAX_VALUE). Use: lease 10 s, connect timeout 5 s, heartbeat 2 s, dead-after 7 s (CoordinatorServer:73-77, WorkerClient:45-51, Main:32)." Deeper: also valid in floats/hex/binary (`0b1010_1100`). The project's constants are all time-based ms values — underscores let you read "ten thousand" in one glance.

**Q91 (difference): "What's the difference between the three server-ish objects' close() contracts?"**
- Short: "`CoordinatorServer.close()` — idempotent (`AtomicBoolean` CAS at CoordinatorServer:218), throws nothing (checked `Exception` from AutoCloseable is *narrowed away* in the override), and must never be called from a client-pool thread (deadlock, Q38). `Worker.close()` — cancels in-flight chunk, then shutdown/await/shutdownNow escalation, throws nothing. `WorkerClient.close() throws IOException` (WorkerClient:300) — the socket.close() can genuinely fail, so it declares it. `MonitorServer.close()` — stop(0) + explicit executor shutdown (because stop() does **not** drain a custom executor)." Deeper: the `@Override` on a narrowed `close()` signature (dropping the checked throw) is allowed — override may *narrow*, never broaden, exceptions.

**Q92 (api): "Enum serialization: how does MessageType travel over the wire?"**
- Short: "It doesn't travel as a Java enum. `Message.toJson` serializes the type as its **name string** (\"REGISTER\", ...) via Jackson's default enum handling; on the other side `Message.fromJson` parses the string back into the constant. So the protocol is **string-stable**: workers and coordinator can be different *builds* of the same codebase as long as the constant names match." Deeper: Jackson maps enums by `name()` by default (`@JsonCreator`/`@JsonValue` or `@JsonProperty` could change that). Important for the exam: if you add a MessageType constant, both sides must understand it — the `default:` branches (ClientHandler:233-234, WorkerClient:441-442) exist precisely to answer ERROR/IllegalStateException for types the other side doesn't know.

**Q93 (why): "Why does ClientHandler implement Runnable and WorkerClient/Worker/MonitorServer/CoordinatorServer implement AutoCloseable?"**
- Short: "`Runnable` = 'I am a task' — the client pool needs something to `execute(...)` (CoordinatorServer:185); implementing it just means `void run()`. `AutoCloseable` = 'I own resources that must be returned' — it enables **try-with-resources**, which Main (CoordinatorServer, via the hook), WorkerClient.main (`try (WorkerClient client = ...)` 364), and the Worker all use. The markers are *contracts*: the compiler rejects any object passed to TWR that doesn't implement it." Deeper: no inheritance — *only* interface adoption for behavior; the project has zero extends between its own classes (composition throughout, §4).

**Q94 (why): "Why are Heartbeat, WAIT and ERROR each handled 'cheaply' — what makes each O(1)?"**
- Short: "HEARTBEAT (ClientHandler:248-260) touches only the one `WorkerInfo`: `info.touch(...)`. It's answered with *nothing* — no socket write at all, so a dying worker never blocks on a reply it will never process. WAIT (WorkerClient:450-455) is a *client-side* sleep+retry — no coordinator state change on the server (the server just answered a normal REQUEST_CHUNK). ERROR is a 1-line payload write. All three are deliberately minimized because they fire at high frequency: 2 s per worker (heartbeats), N times per second during a WAIT storm, on every malformed input." Deeper: the design choice to make liveness *one-way* (worker → coordinator) is what keeps the coordinator's hot path at O(workers) instead of O(workers × round-trips).

**Q95 (meta — 'where is the hard part?'): "If asked to name the 3 hardest concurrency bugs you *prevented*, which do you name?"**
- Short: "(1) **Terminal-state double-execution** — many workers can see 'run is over' in the same millisecond; prevented by the one-shot `CoordinatorState.setOutcome` CAS (CoordinatorState:52) so cancellation+summary runs *exactly once*. (2) **Self-deadlock in shutdown** — a handler thread calling `server.close()` which awaits the very pool that handler belongs to; prevented by the separate one-shot `coordinator-shutdown` thread (ClientHandler:666-672). (3) **Stale/lying worker results** — a requeued chunk finishing late, or a worker claiming a fake find; prevented by the (workerId, generation, status) triple check inside `completeChunk` *plus* server-side re-hash (ClientHandler:518, 531-537). Each has an exam Q: Q33 (stale result), Q38 (deadlock), and Q39 (re-hash) in §8.6."

---

## Phase 8 complete

All classes covered, all six question styles (direct / why / difference / location / API / replacement) present. Ready for the mock exam.











