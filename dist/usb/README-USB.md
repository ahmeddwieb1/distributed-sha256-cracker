# ds-worker USB bundle

Self-contained worker for the distributed password cracker. Runs on a fresh
Linux boot with **no Java installed** — the JDK is bundled.

## Contents

- `jdk-21.0.7.tar.gz`  – Amazon Corretto JDK 21 (extracted on first run)
- `ds-cracker.jar`     – the worker (includes Jackson)
- `run-worker.sh`      – one command to start the worker
- `README-USB.md`      – this file

## Important: the worker is stateless

This worker holds **no target hash**. The target (plus charset and password
length) is sent to it by the coordinator in `REGISTER_ACK` at startup. So
whichever target the coordinator runs — e.g.

```bash
java -cp ds-cracker.jar Main aaaaa
java -cp ds-cracker.jar Main 99999
java -cp ds-cracker.jar Main <64-char-sha256-hex>
```

…is exactly what this machine will crack. Changing targets on the coordinator
never requires touching anything here.

One rule: both sides must run the **same build** of the jar in the first
place. On Laptop A, run `./build.sh` after any code change — it rebuilds the
jar and re-copies it to this `ds-worker` folder automatically when the USB is
mounted (md5-verified), so this folder can't silently hold a stale build.

## Quick start (on the machine booted from this USB)

```bash
# 1. Find where this USB folder mounted
ls /media          # e.g. /media/YOURNAME/Ventoy/ds-worker

cd /media/YOURNAME/Ventoy/ds-worker
chmod +x run-worker.sh

# 2. Start the worker, pointing at the coordinator's LAN IP
./run-worker.sh 192.168.1.17 5000
```

Optional third argument sets the number of hashing threads (default: all
available cores) and an optional fourth argument sets the device label shown
in the coordinator logs:

```bash
./run-worker.sh 192.168.1.17 5000 8 "USB-B"
```

The first run extracts the JDK (about a minute), then connects, registers, and
starts pulling chunks. You should see:

```text
Starting worker -> 192.168.1.17:5000 (threads=all, device=auto-label)
Connected to Coordinator: 192.168.1.17:5000
Registered worker: <uuid>
Worker <uuid> initialized with <N> threads
Assigned chunk 0 | range [...] | generation=1
...
Password found: 99999
```

Build notes for this revision:

- The worker sends a heartbeat every 2 s; if it dies, the coordinator detects
  it and reclaims exactly the unprocessed part of its range (no rework).
- When the password is found, all workers are stopped within ~1 s.

## If the coordinator IP is different

Substitute the coordinator's current LAN address (the machine running `Main`):

```bash
./run-worker.sh <coordinator-ip> 5000
```

## No `nc`? (connectivity check is optional)

If the machine has no `nc`, the script skips the reachability check and
connects directly. A 5 s connect timeout is built into the jar, so a wrong IP
fails fast instead of hanging.

## Troubleshooting

- **Connection times out / refused** – make sure the coordinator is running
  (e.g. `java -cp ds-cracker.jar Main 99999`) and its firewall allows TCP 5000
  (`sudo ufw allow 5000/tcp`), and both hosts are on the same subnet.
- **`UnsupportedClassVersionError`** – shouldn't happen; the bundled JDK is 21.
- **Slow start** – USB sticks are slow; extracting the JDK can take a couple
  of minutes. Re-runs reuse the already-extracted `corretto-21.0.7/` folder.
