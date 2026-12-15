# ds-worker USB bundle

USB stick as a **distribution medium** for the worker: copy the jar (and the
launcher scripts) from the USB to any worker laptop — Linux, macOS, or
Windows — and run it. No installer, no build on the target machine.

## Contents

- `ds-cracker.jar`    – the worker (self-contained: project classes + Jackson)
- `jdk-21.0.7.tar.gz` – Amazon Corretto 21, **for Linux targets** (extracted
                        on first run by `run-worker.sh`)
- `corretto-21.0.7-windows-x64.zip` – Amazon Corretto 21 **portable zip for
                        Windows targets** (extracted on first run by
                        `run-worker.ps1`)
- `run-worker.sh`     – Linux launcher (works even when the target has no
                        Java; auto-extracts the bundled JDK on first run)
- `run-worker.ps1`    – Windows launcher (same behavior: extracts the
                        bundled JDK zip on first run — no Java install, no
                        installer, no admin rights)
- `README-USB.md`     – this file

## Important: the worker is stateless

The worker holds **no target hash**. The target (plus charset and password
length) is sent by the coordinator in `REGISTER_ACK` at registration, so the
same jar works for every test vector the coordinator runs:

```bash
java -cp ds-cracker.jar Main aaaaa
java -cp ds-cracker.jar Main 99999
java -cp ds-cracker.jar Main <64-char-sha256-hex>
```

Changing the target never requires touching anything here.

**One rule: all machines must run the same jar build.** On the build laptop
(Laptop A), run `./build.sh` after any code change — when the USB is mounted
it re-copies the jar into this folder with an md5 check, so this folder can
never silently hold a stale build. (Windows builds: `build.ps1`.)

## Typical flow (copy the jar to another laptop)

**1. Build / refresh on Laptop A**

```bash
# USB stick plugged in and mounted
cd "/home/dwieb/IdeaProjects/distrubed system"
./build.sh                       # rebuilds dist/ds-cracker.jar, re-copies it
                                 # here with an md5-verified sync
# check the stick:
ls -lh /media/dwieb/Ventoy/ds-worker/ds-cracker.jar
md5sum /media/dwieb/Ventoy/ds-worker/ds-cracker.jar   # compare with dist/
```

**2. On the worker laptop — Linux, Java 21 installed?**

```bash
# copy from the USB to a local folder (faster than running off the stick)
mkdir -p ~/ds-worker && cp /media/<user>/*/ds-worker/ds-cracker.jar ~/ds-worker/

# connectivity check (optional but fast):
ping <laptop-A-ip>
nc -vz <laptop-A-ip> 5000

# run the worker (all cores):
java -cp ~/ds-worker/ds-cracker.jar worker.WorkerClient <laptop-A-ip> 5000
# fixed threads + label (recommended for multi-worker logs):
java -cp ~/ds-worker/ds-cracker.jar worker.WorkerClient <laptop-A-ip> 5000 8 LAPTOP-B
```

**3. On the worker laptop — Linux, NO Java installed**

Use the USB-boot / bundled-JDK path (`jdk-21.0.7.tar.gz` must be in this
folder):

```bash
ls /media
cd /media/<user>/Ventoy/ds-worker
chmod +x run-worker.sh
./run-worker.sh <laptop-A-ip> 5000 8 LAPTOP-B
# first run extracts the JDK (~1 min); re-runs reuse it
```

**4. On the worker laptop — Windows (no Java needed if the zip is bundled)**

```powershell
# copy the folder from the USB (e.g. D:\ds-worker) to a local folder:
Copy-Item D:\ds-worker\* $HOME\ds-worker\ -Recurse
cd $HOME\ds-worker

.\run-worker.ps1 <laptop-A-ip> 5000 8 LAPTOP-WIN
```

First run: the script extracts the bundled JDK zip (~2 min) and then connects.
Re-runs reuse the extracted folder. If a JDK zip is **not** bundled, the
script falls back to any `java` on PATH.

**Where do the JDK files come from?** Amazon Corretto publishes both formats
from the same download page (https://docs.aws.amazon.com/corretto):

- Linux: `corretto-21.0.7-linux-x64.tar.gz` → rename to `jdk-21.0.7.tar.gz`
- Windows: `corretto-21.0.7-windows-x64.zip`

Download them once on the build laptop and copy them into this USB folder
(together with the jar) so both `run-worker.sh` and `run-worker.ps1` have
their bundled JDK. A fresh target machine now only needs the USB — nothing
else.

## Scaling to many workers from one USB

Nothing changes per extra machine: the coordination is pull-based, so any
number of workers can point at the same coordinator IP, started in any order
(even mid-run). Give each a distinct label so the coordinator logs and the
dashboard stay readable:

```bash
java -cp ds-cracker.jar worker.WorkerClient 192.168.1.17 5000 4 LAPTOP-B
java -cp ds-cracker.jar worker.WorkerClient 192.168.1.17 5000 8 LAPTOP-C
.\run-worker.ps1   192.168.1.17 5000 8 LAPTOP-WIN
```

Watch the whole cluster live on the coordinator: `http://<laptop-A-ip>:5001`.
`kill -9` any worker mid-run to demo fault tolerance — within ~7 s it is
declared dead and its exact chunk is requeued to a surviving worker.
Default run has 30 chunks, so more than 30 workers just alternate work and
`WAIT` (harmless, but pointless).

## Verifying the jar is current (before the exam demo)

```bash
# on Laptop A:
md5sum dist/ds-cracker.jar

# on any worker (Linux):
md5sum ds-cracker.jar
# Windows:
Get-FileHash ds-cracker.jar -Algorithm MD5
```

The hashes must match. A mismatch means one side has a stale build — copy the
jar from the USB again.

## If the coordinator IP is different

Substitute the coordinator's current LAN address (the machine running
`Main` — check with `hostname -I` on the coordinator).

## No `nc`? (connectivity check is optional)

If the target has no `nc`/PowerShell probe, just run the worker: a 5 s
connect timeout is built into the jar, so a wrong IP fails fast instead of
hanging.

## Troubleshooting

- **Connection times out / refused** — coordinator not running
  (`java -cp ds-cracker.jar Main <target>` on Laptop A), or its firewall
  blocks TCP 5000 (`sudo ufw allow 5000/tcp`), or the machines are on
  different subnets / a guest network with client isolation.
- **`UnsupportedClassVersionError` (Java)** — the target has an older JDK.
  On Linux use the bundled JDK via `run-worker.sh`; on Windows let
  `run-worker.ps1` extract its bundled zip (or install Java 21).
- **`ClassNotFoundException: com.fasterxml.jackson...`** — you ran with a
  bare `target/classes` copy instead of the self-contained
  `ds-cracker.jar`. Use the jar from this folder.
- **Slow start from the stick** — USB sticks are slow; copy the jar to the
  laptop first (step 2), or on first USB-boot run the JDK extraction takes a
  couple of minutes.
- **`Reported password does not match`** — coordinator and worker are on
  different builds. Re-copy from the USB (md5-check it).
- **Windows firewall prompt** — allow Java on Private networks; the worker
  needs only outbound traffic.
