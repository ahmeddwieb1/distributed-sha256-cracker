# ---------------------------------------------------------------------------
# Windows twin of build.sh:
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
#
# After ANY code change: compiles all sources with javac 21 and rebuilds
# dist\ds-cracker.jar (classes + Jackson) — identical layout to build.sh.
# Workers on any OS run the jar the same way:
#
#   java -cp ds-cracker.jar worker.WorkerClient <coordinator-ip> 5000 [threads] [label]
#
# Requirements:
#   - JDK 21 on PATH (javac + jar available).
#   - The three Jackson 2.17.2 jars once under
#       %USERPROFILE%\.m2\repository\com\fasterxml\jackson\core
#     (let Maven/IntelliJ resolve dependencies once; then they are there).
#   - (Optional) set $UsbDir to a bundle folder, e.g. "D:\Ventoy\ds-worker",
#     for md5-verified bundle sync (same as what build.sh does for the USB).
# ---------------------------------------------------------------------------
$ErrorActionPreference = "Stop"
$Project = Split-Path -Parent $MyInvocation.MyCommand.Path
$m2   = Join-Path $HOME ".m2/repository/com/fasterxml/jackson/core"
$jars = @(
    (Join-Path $m2 "jackson-databind/2.17.2/jackson-databind-2.17.2.jar"),
    (Join-Path $m2 "jackson-core/2.17.2/jackson-core-2.17.2.jar"),
    (Join-Path $m2 "jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar")
)

# Optional: folder to sync the jar into (thumb drive, share, ...).
# E.g.  $UsbDir = "D:\Ventoy\ds-worker"
$UsbDir = ""

$missing = @()
foreach ($j in $jars) { if (-not (Test-Path $j)) { $missing += $j } }
if ($missing.Count -gt 0) {
    $missing | ForEach-Object { Write-Error "Missing dependency jar: $_" }
    Write-Error "Fetch them once with Maven (or open the project in IntelliJ), then re-run."
    exit 1
}

Write-Host "== [1/3] Compiling =="
Set-Location $Project

$sources = Get-ChildItem -Recurse -Path "src\main\java" -Filter *.java |
    ForEach-Object { $_.FullName }
$sourcesFile = Join-Path $env:TEMP "ds-sources.txt"
Set-Content -Path $sourcesFile -Value $sources -Encoding ASCII

New-Item -ItemType Directory -Force -Path "target\classes" | Out-Null
& javac -Xlint:all -cp (($jars -join ";")) -d "target\classes" "@$sourcesFile"
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
Write-Host "   compiled $($sources.Count) files -> target\classes"

Write-Host "== [2/3] Rebuilding dist\ds-cracker.jar =="
$stage = Join-Path $env:TEMP ("ds-fatjar." + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $stage | Out-Null
try {
    # 1. staged classes
    Copy-Item -Recurse -Force (Join-Path "target\classes\*") $stage
    # 2. the three Jackson jars on top of the classes (fat jar, like build.sh)
    foreach ($j in $jars) {
        $tmp = Join-Path $env:TEMP ("ds-ux." + [guid]::NewGuid().ToString("N"))
        Expand-Archive -Path $j -DestinationPath $tmp -Force
        Copy-Item -Recurse -Force (Join-Path $tmp "*") $stage
        Remove-Item -Recurse -Force $tmp
    }
    # 3. drop the Jackson-shipped manifest (we add none)
    $mf = Join-Path $stage "META-INF\MANIFEST.MF"
    if (Test-Path $mf) { Remove-Item $mf -Force }
    # 4. build the jar
    New-Item -ItemType Directory -Force -Path "dist" | Out-Null
    & jar --create --file "dist\ds-cracker.jar" -C $stage .
    if ($LASTEXITCODE -ne 0) { throw "jar failed" }
    $sizeKB = [math]::Round((Get-Item "dist\ds-cracker.jar").Length / 1KB)
    Write-Host "   dist\ds-cracker.jar ($sizeKB KB)"
}
finally {
    Remove-Item -Recurse -Force $stage -ErrorAction SilentlyContinue
}

Write-Host "== [3/3] Syncing USB worker bundle =="
if ($UsbDir -and (Test-Path $UsbDir)) {
    $dst = Join-Path $UsbDir "ds-cracker.jar"
    Copy-Item -Force "dist\ds-cracker.jar" $dst
    $a = (Get-FileHash "dist\ds-cracker.jar" -Algorithm MD5).Hash
    $b = (Get-FileHash $dst -Algorithm MD5).Hash
    if ($a -eq $b) {
        Write-Host "   bundle synced: $dst (md5 $a)"
    } else {
        throw "bundle copy does not match (md5 $b). Re-copy or check the drive."
    }
} elseif ($UsbDir) {
    Write-Warning "bundle folder not found: $UsbDir - skipped."
} else {
    Write-Host "   bundle sync skipped (set `$UsbDir in this script to enable)."
}

Write-Host "Done."
Write-Host "  Coordinator:  java -cp dist\ds-cracker.jar Main [target]"
Write-Host "  Worker:       java -cp ds-cracker.jar worker.WorkerClient <ip> 5000 [threads] [label]"
