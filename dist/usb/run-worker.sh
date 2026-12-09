#!/usr/bin/env bash
# Runs the distributed-cracker worker on a machine with no Java installed.
#
# Usage:
#   ./setup.sh            (extract the bundled JDK once)
#   ./run-worker.sh <coordinator-ip> [port] [threads] [device-label]
#     e.g. ./run-worker.sh 192.168.1.17 5000 8 LAPTOP
#     (omit threads to use all available cores;
#      device-label tags the worker in the coordinator's logs/summary)
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Locate the bundled JDK. The tarball extracts to the original folder name
# (e.g. corretto-21.0.7); accept any directory that contains bin/java.
JDK=""
for cand in "$DIR"/*/bin/java; do
    if [ -x "$cand" ]; then
        JDK="$(dirname "$(dirname "$cand")")"
        break
    fi
done

if [ -z "$JDK" ]; then
    if [ -f "$DIR/jdk-21.0.7.tar.gz" ]; then
        echo "Extracting bundled JDK (first run only, ~1 min)..."
        tar -xzf "$DIR/jdk-21.0.7.tar.gz" -C "$DIR"
        for cand in "$DIR"/*/bin/java; do
            if [ -x "$cand" ]; then
                JDK="$(dirname "$(dirname "$cand")")"
                break
            fi
        done
    fi

    if [ -z "$JDK" ]; then
        echo "Error: no bundled java found in $DIR" >&2
        exit 1
    fi
fi

if [ "$#" -lt 1 ]; then
    echo "Usage: $0 <coordinator-ip> [port]" >&2
    echo "Example: $0 192.168.1.17 5000" >&2
    exit 1
fi

HOST="$1"
PORT="${2:-5000}"
THREADS="${3:-}"
DEVICE="${4:-LAPTOP}"

# Quick reachability check before starting
if command -v nc >/dev/null 2>&1; then
    if ! nc -z -w 3 "$HOST" "$PORT"; then
        echo "Warning: $HOST:$PORT does not appear reachable. Continuing anyway..." >&2
    fi
fi

echo "Starting worker -> $HOST:$PORT"
exec "$JDK/bin/java" -cp "$DIR/ds-cracker.jar" worker.WorkerClient "$HOST" "$PORT" $THREADS "$DEVICE"
