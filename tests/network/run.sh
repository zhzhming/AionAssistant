#!/bin/sh
# Test-only: production source is read, never copied over or edited.
set -eu
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH= cd -- "$HERE/../.." && pwd)
SOURCE=${1:-$REPO_ROOT}
MODE=${2:-strict}
ROUNDS=${3:-64}
case "$SOURCE" in *.java) SERVER=$SOURCE;; *) SERVER=$SOURCE/app/src/main/java/com/aion/assistant/fileshare/FileShareServer.java;; esac
[ -f "$SERVER" ] || { echo "Missing complete production source: $SERVER" >&2; exit 2; }
command -v javac >/dev/null || { echo 'JDK 17 required (javac missing)' >&2; exit 2; }
command -v java >/dev/null || { echo 'JDK 17 required (java missing)' >&2; exit 2; }
case "$MODE" in strict|legacy|legacy-race) :;; *) echo 'mode must be strict, legacy, or legacy-race' >&2; exit 2;; esac
OUT=$(mktemp -d /tmp/aion_network_regression_XXXXXX)
mkdir -p "$OUT/classes"
printf 'SOURCE=%s\nMODE=%s\nARTIFACTS=%s\n' "$SERVER" "$MODE" "$OUT"
sha256sum "$SERVER" | tee "$OUT/source.before.sha256"
java -version 2>&1
# Compile the supplied, unchanged Java server; it has no Android dependencies.
javac -encoding UTF-8 -d "$OUT/classes" "$SERVER" "$HERE/evidence/network_tests/AuditNetwork.java" "$HERE/evidence/network_tests/AuditRace.java" "$HERE/NetworkRegression.java" >"$OUT/compile.log" 2>&1 || { cat "$OUT/compile.log"; exit 2; }
cat "$OUT/compile.log"
set +e
case "$MODE" in
 strict) java -cp "$OUT/classes" NetworkRegression "$OUT/data" "$ROUNDS" >"$OUT/validation.log" 2>&1;;
 legacy) java -cp "$OUT/classes" AuditNetwork "$OUT/data" >"$OUT/validation.log" 2>&1;;
 legacy-race) java -Djava.security.manager=allow -cp "$OUT/classes" AuditRace "$OUT/data" >"$OUT/validation.log" 2>&1;;
esac
RC=$?
set -e
cat "$OUT/validation.log"
sha256sum "$SERVER" | tee "$OUT/source.after.sha256"
if ! cmp -s "$OUT/source.before.sha256" "$OUT/source.after.sha256"; then
 echo 'INVALID: production source changed during this run; rerun against stable snapshot' >&2
 RC=2
fi
printf 'EXIT=%s ARTIFACTS=%s\n' "$RC" "$OUT"
exit "$RC"
