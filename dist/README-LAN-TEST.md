# Two-laptop LAN test

No source changes are required. `CoordinatorServer` binds the wildcard address
on port 5000 (`new ServerSocket(port)`), confirmed as `*:5000`, and
`WorkerClient` already accepts a host and port.

## Laptop A (Coordinator)

Current Wi-Fi address of this machine: **192.168.1.17** (`wlp2s0`, /24).
Re-check it if the router hands out a different address:

```bash
hostname -I
ip -4 addr show wlp2s0
```

Restart the coordinator (stop any old instance first so port 5000 is free):

```bash
ss -ltnp | grep :5000      # find an old instance, kill <pid> or stop it in IntelliJ
cd "/home/dwieb/IdeaProjects/distrubed system"
java -cp dist/ds-cracker.jar Main
```

> **Important:** `dist/ds-cracker.jar` was rebuilt with the current fixes
> (10 s lease, chunk count 30, shared target hash). Both laptops must use this
> jar — do not mix it with the `target/classes` build from IntelliJ.

Allow inbound TCP 5000 in the firewall (ufw is active on this machine):

```bash
sudo ufw status | grep 5000
sudo ufw allow 5000/tcp
sudo ufw status | grep 5000
```

If firewalld is used instead:

```bash
sudo firewall-cmd --add-port=5000/tcp --permanent
sudo firewall-cmd --reload
sudo firewall-cmd --list-ports
```

Confirm the listener is on all interfaces:

```bash
ss -ltn | grep :5000
# expected: LISTEN ... *:5000
```

## Laptop B (Worker)

Requirements: Java 21 and the `ds-cracker.jar` file (2.3 MB, includes Jackson).
Check Java:

```bash
java -version
```

B must be on the same subnet, e.g. `192.168.1.x/24` with gateway `192.168.1.1`.

Test reachability before starting the worker:

```bash
ping 192.168.1.17
nc -vz 192.168.1.17 5000          # Linux/macOS
```

Windows PowerShell:

```powershell
Test-NetConnection 192.168.1.17 -Port 5000
# TcpTestSucceeded : True
```

Run the worker (use A's real Wi-Fi IP, not 127.0.0.1 or a Docker/VirtualBox IP):

```bash
java -cp ds-cracker.jar worker.WorkerClient 192.168.1.17 5000
```

Windows PowerShell uses the same command:

```powershell
java -cp ds-cracker.jar worker.WorkerClient 192.168.1.17 5000
```

## Expected log sequence

Coordinator (A):

```text
New connection: /192.168.1.<B>:<port>
[...] Received: REGISTER | Request ID: ...
[Coordinator] Registered worker: <uuid> (<laptop-B-hostname>), threads: <N>
[...] Received: REQUEST_CHUNK | Request ID: ...
[Coordinator] Assigned chunk 0 to worker <uuid> | generation=1
[...] Received: CHUNK_RESULT | Request ID: ...
[Coordinator] Completed chunk 0 from worker <uuid> | found=false
...
[Coordinator] Completed chunk 29 from worker <uuid> | found=true
[Coordinator] Target password found: 99999
```

Worker (B):

```text
Connected to Coordinator: 192.168.1.17:5000
Registered worker: <uuid>
Worker <uuid> initialized with <N> threads
Assigned chunk 0 | range [0, 2015540) | generation=1
Chunk 0 processed in ... ms | found=false
Chunk 0 accepted. Total processed: 1
...
Chunk 29 processed in ... ms | found=true
Chunk 29 accepted. Total processed: 30
Password found: 99999
```

The password is `99999`, which is the last candidate in the keyspace, so the
worker processes all 30 chunks before finding it. The coordinator prints
`Total chunks: 30` at startup. Expected local run time is roughly 30–60 s
depending on CPU.

## Troubleshooting order

1. **Ping fails** -> different subnet, VPN, or Wi-Fi client/AP isolation.
   Disconnect VPNs. If the router/guest network isolates clients, use a phone
   hotspot or a normal home router with isolation disabled.
2. **Ping works, port test fails** -> host firewall on A. Run the ufw/firewalld
   commands above. Confirm `ss -ltn | grep :5000` shows `*:5000`.
3. **Port test works, worker says connection refused** -> coordinator stopped or
   was restarted. Start it again.
4. **`BindException: Address already in use`** -> an old coordinator is still
   running. Stop it (IntelliJ red square or `kill <pid>`), then restart.
5. **`UnsupportedClassVersionError`** -> Laptop B has an older JDK. Install
   Java 21.
6. **`ClassNotFoundException: com.fasterxml.jackson...`** -> run with
   `-cp ds-cracker.jar`, not with a bare `target/classes` directory.
7. **`Invalid chunk lease`** -> an outdated build with a 3-second lease is
   still running somewhere. Make sure both laptops use the rebuilt
   `ds-cracker.jar` (10 s lease), restart the coordinator, and stop any old
   IntelliJ run of `Main`. If a chunk genuinely takes longer than 10 s on a
   slow machine, raise `LEASE_DURATION` in `src/main/java/Main.java` and
   rebuild the jar.
8. **`Reported password does not match`** -> coordinator and worker are running
   different builds/target hashes. Use the same `ds-cracker.jar` on both.
9. **Windows firewall prompt on B** -> allow Java on Private networks. Only
   outbound traffic is needed on B for this test.

## Important

- Use the Wi-Fi IP `192.168.1.17`, not `172.x` (Docker), `192.168.49.x`
  (minikube), or `127.0.0.1`.
- Both laptops must run the same jar so `TARGET_HEX` matches.
- Do not change `PORT` or `TARGET_HEX` for this test.
