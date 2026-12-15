# ---------------------------------------------------------------------------
# Windows twin of run-worker.sh — runs the worker on a machine WITHOUT Java
# installed: the portable JDK (a .zip, e.g. corretto-21.0.7-windows-x64.zip)
# is extracted next to this script on first run and used directly. No
# installer, no admin rights, no PATH changes.
#
# Expected files in this folder (the USB ds-worker folder):
#   ds-cracker.jar
#   run-worker.ps1
#   corretto-21.0.7-windows-x64.zip     (any *.zip that extracts to
#                                        <name>\bin\java.exe works)
#
# Usage (PowerShell, from this folder):
#   .\run-worker.ps1 <coordinator-ip> [port] [threads] [device-label]
#
# Examples:
#   .\run-worker.ps1 192.168.1.17 5000
#   .\run-worker.ps1 192.168.1.17 5000 8 LAPTOP-B
# ---------------------------------------------------------------------------
$ErrorActionPreference = "Stop"
$dir = Split-Path -Parent $MyInvocation.MyCommand.Path

if ($args.Count -lt 1) {
    Write-Error "Usage: $`0 <coordinator-ip> [port] [threads] [device-label]"
    Write-Error "Example: $`0 192.168.1.17 5000 8 LAPTOP-B"
    exit 1
}

$host_ = $args[0]
$port  = if ($args.Count -ge 2) { $args[1] } else { "5000" }
$threads = if ($args.Count -ge 3) { $args[2] } else { $null }
$device  = if ($args.Count -ge 4) { $args[3] } else { $null }

$jar = Join-Path $dir "ds-cracker.jar"
if (-not (Test-Path $jar)) {
    Write-Error "ds-cracker.jar not found next to this script ($dir)."
    exit 1
}

# ---- Locate java: bundled (extracted) JDK next to the script, else PATH ----
# Mirrors run-worker.sh: any subfolder containing bin\java.exe works.
$java = $null
Get-ChildItem -Path $dir -Directory | ForEach-Object {
    $cand = Join-Path $_.FullName "bin\java.exe"
    if (-not $java -and (Test-Path $cand)) { $java = $cand }
}

if (-not $java) {
    $zip = Get-ChildItem -Path $dir -Filter "*jdk*.zip" -ErrorAction SilentlyContinue |
           Select-Object -First 1
    if ($zip) {
        Write-Host "Extracting bundled JDK (first run only, ~2 min)..."
        Expand-Archive -Path $zip.FullName -DestinationPath $dir -Force
        Get-ChildItem -Path $dir -Directory | ForEach-Object {
            $cand = Join-Path $_.FullName "bin\java.exe"
            if (-not $java -and (Test-Path $cand)) { $java = $cand }
        }
    }
}

if ($java) {
    Write-Host "Using bundled JDK: $java"
} elseif (Get-Command java -ErrorAction SilentlyContinue) {
    $java = "java"   # fall back to an installed JDK if present
    Write-Host "No bundled JDK found; using installed java from PATH."
} else {
    Write-Error "No bundled JDK (place a *.zip JDK next to this script) and no java on PATH."
    exit 1
}

# ---- Quick reachability check (TCP), like the nc check in run-worker.sh ----
Write-Host "Checking $host_ : $port ..."
try {
    $t = (Get-Date)
    $c = New-Object System.Net.Sockets.TcpClient
    $c.Connect($host_, [int]$port)
    $c.Close()
    Write-Host ("   reachable in {0} ms" -f ((Get-Date) - $t).TotalMilliseconds)
} catch {
    Write-Warning "   $host_ :$port does not appear reachable. Continuing anyway..."
}

Write-Host "Starting worker -> $host_ :$port (threads=$(if($threads) {$threads} else {'all'}), device=$(if($device) {$device} else {'auto-label'}))"

$javaArgs = @("-cp", $jar, "worker.WorkerClient", $host_, $port)
if ($threads) { $javaArgs += $threads }
if ($device)  { $javaArgs += $device }
& $java @javaArgs
exit $LASTEXITCODE
