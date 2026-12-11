#!/bin/sh
# Offline checks only: no Gradle downloads and no Minecraft startup.
# Usage: FE_DEPS=/tmp NEOFORGE_UNIVERSAL=/path/to/universal.jar sh tools/check.sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
DEPS=${FE_DEPS:-/tmp}
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT HUP INT TERM
CP=
for jar in bus-8.0.5 asm asm-tree asm-analysis asm-util log4j-api loader-4.0.42 modlauncher-11.0.5 securejarhandler-3.0.8 annotations-13.0 typetools-0.6.3; do
    test -f "$DEPS/$jar.jar" || { echo "Missing dependency: $DEPS/$jar.jar" >&2; exit 1; }
    CP="${CP:+$CP:}$DEPS/$jar.jar"
done
cd "$ROOT"
rg --files src/main/java tools/src -g '*.java' > "$OUT/sources.txt"
javac --release 21 -encoding UTF-8 -proc:none -cp "$CP" -d "$OUT" @"$OUT/sources.txt"
CP="$CP:$OUT"
java -cp "$CP" harness.Harness
java -cp "$CP" harness.TrackingBusCheck
java -cp "$CP" harness.PostRewriteCheck
for test in RaceCheck CancelCheck CacheConsistencyCheck BusDifferentialCheck; do java -cp "$CP" "harness.$test"; done
java -cp "$CP" io.github.nutant.fastevents.HolderCacheCheck
java -cp "$CP" io.github.nutant.fastevents.StateDependencyCheck
java -cp "$CP" io.github.nutant.fastevents.Pr38Check
# Invalid chunk size forces code generation to fail before any listener is run.
java -Dfastevents.steps=0 -cp "$CP" harness.BusDifferentialCheck
java -Deventbus.checkTypesOnDispatch=true -cp "$CP" harness.BusDifferentialCheck dispatch-checks-only
if [ -n "${NEOFORGE_UNIVERSAL:-}" ]; then
    java -cp "$CP" harness.NeoForgeRewriteCheck "$NEOFORGE_UNIVERSAL"
else
    echo 'SKIPPED real NeoForge bytecode check: set NEOFORGE_UNIVERSAL'
fi
