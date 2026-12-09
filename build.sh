#!/usr/bin/env bash
# ---------------------------------------------------------------------------
# One command after ANY source change (especially the target hash):
#
#   ./build.sh              compile + rebuild jar + sync USB (if mounted)
#
# The worker side (Laptop 2, USB) is stateless: it takes the target from the
# coordinator in REGISTER_ACK, so it only needs the SAME jar build as the
# coordinator - which this script keeps true by syncing the jar to the USB
# automatically whenever it is mounted.
#
# To run a different target WITHOUT any build at all, pass it to Main:
#   java -cp dist/ds-cracker.jar Main aaaaa
#   java -cp dist/ds-cracker.jar Main 99999
#   java -cp dist/ds-cracker.jar Main <64-char-sha256-hex>
# ---------------------------------------------------------------------------
set -euo pipefail

PROJECT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
M2="$HOME/.m2/repository/com/fasterxml/jackson/core"
JARS=(
    "$M2/jackson-databind/2.17.2/jackson-databind-2.17.2.jar"
    "$M2/jackson-core/2.17.2/jackson-core-2.17.2.jar"
    "$M2/jackson-annotations/2.17.2/jackson-annotations-2.17.2.jar"
)

# Find a Java 21 javac (corretto install as used on this machine, else PATH).
JAVAC="$HOME/.jdks/corretto-21.0.7/bin/javac"
[ -x "$JAVAC" ] || JAVAC="javac"

for j in "${JARS[@]}"; do
    if [ ! -f "$j" ]; then
        echo "ERROR: missing dependency jar: $j" >&2
        echo "Fetch with mvn (or IntelliJ) once, then re-run." >&2
        exit 1
    fi
done

echo "== [1/3] Compiling =="
cd "$PROJECT"
# Relative paths: the @-sources file is whitespace-tokenized, and the project
# directory name contains a space.
find src/main/java -name '*.java' > /tmp/ds-sources.txt
mkdir -p target/classes
"$JAVAC" -Xlint:all -cp "$(IFS=:; echo "${JARS[*]}")" \
    -d target/classes @/tmp/ds-sources.txt
echo "   compiled $(grep -c . /tmp/ds-sources.txt) files -> target/classes"

echo "== [2/3] Rebuilding dist/ds-cracker.jar =="
STAGE="$(mktemp -d /tmp/ds-fatjar.XXXXXX)"
trap 'rm -rf "$STAGE"' EXIT
cp -r "$PROJECT/target/classes/." "$STAGE/"
for j in "${JARS[@]}"; do
    (cd "$STAGE" && unzip -qo "$j")
done
rm -f "$STAGE/META-INF/MANIFEST.MF"
jar --create --file "$PROJECT/dist/ds-cracker.jar" -C "$STAGE" .
echo "   $PROJECT/dist/ds-cracker.jar ($(du -h "$PROJECT/dist/ds-cracker.jar" | cut -f1))"

echo "== [3/3] Syncing USB worker bundle =="
USB_DIR="/media/dwieb/Ventoy/ds-worker"
if [ -d "$USB_DIR" ] && [ -w "$USB_DIR" ]; then
    cp "$PROJECT/dist/ds-cracker.jar" "$USB_DIR/"
    A="$(md5sum "$PROJECT/dist/ds-cracker.jar" | cut -d' ' -f1)"
    B="$(md5sum "$USB_DIR/ds-cracker.jar" | cut -d' ' -f1)"
    if [ "$A" = "$B" ]; then
        echo "   USB synced: $USB_DIR/ds-cracker.jar (md5 $A)"
    else
        echo "   ERROR: USB copy does not match (md5 $B). Re-copy or check the stick." >&2
        exit 1
    fi
else
    echo "   USB NOT MOUNTED - skipped. Re-run './build.sh' (or re-copy the jar"
    echo "   to /media/dwieb/Ventoy/ds-worker/) after plugging it in, so both"
    echo "   sides run the same build."
fi

echo "Done. Coordinator:  java -cp dist/ds-cracker.jar Main [target]"
echo "                 Worker:  ./run-worker.sh <coordinator-ip> 5000"
