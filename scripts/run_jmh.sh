#!/usr/bin/env bash
# Runs the JMH suite and writes benchmarks/results/jmh.json (plus machine.json).
# Usage: scripts/run_jmh.sh [regex] [extra JMH args...]   e.g. scripts/run_jmh.sh KernelBench -f 1
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
source "$ROOT/scripts/env.sh"
FILTER="${1:-.*}"; shift || true
OUT="${JMH_OUT:-$ROOT/benchmarks/results/jmh.json}"
(cd "$ROOT" && mvn -q -DskipTests install -pl engine -am && mvn -q -DskipTests package -pl benchmarks/jmh)
JVM="--enable-preview --add-modules=jdk.incubator.vector --enable-native-access=ALL-UNNAMED --add-opens=java.base/java.nio=ALL-UNNAMED -Dchronovault.native=$ROOT/native/build -Xmx8g"
java $JVM -jar "$ROOT/benchmarks/jmh/target/benchmarks.jar" "$FILTER" \
  -jvmArgsAppend "$JVM" -f "${JMH_FORKS:-2}" -wi "${JMH_WARMUP:-3}" -i "${JMH_ITER:-5}" -w 1s -r 1s \
  -rf json -rff "$OUT" "$@"
# JMH records the JVM path and arguments; keep local paths (and the user name in them) out of the results
"$ROOT/.venv/bin/python" - "$OUT" "$ROOT" "$HOME" <<'PY'
import sys
out, root, home = sys.argv[1:]
text = open(out).read().replace(root, "<repo>").replace(home, "~")
open(out, "w").write(text)
PY
"$ROOT/.venv/bin/python" "$ROOT/benchmarks/machine.py" > "$ROOT/benchmarks/results/machine.json"
echo "wrote $OUT"
