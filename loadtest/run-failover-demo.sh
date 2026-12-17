#!/usr/bin/env bash
# Failover demo: real processes, real load, real crashes.
#
#   ./loadtest/run-failover-demo.sh            (needs: java 21, k6, curl, python3)
#   K6=/path/to/k6 RATE=500 ./loadtest/run-failover-demo.sh
#
# Timeline (60 s, constant arrival rate):
#   15 s  kill -9 b2            crash with requests in flight
#   30 s  restart b2            health checks bring it back, slow start ramps it up
#   42 s  rolling deploy of b3  drain -> wait for in-flight = 0 -> stop -> start -> undrain
# Results: loadtest/results/failover/  (REPORT.md is the one to read)
set -euo pipefail
cd "$(dirname "$0")/.."

K6=${K6:-k6}
RATE=${RATE:-300}
OUT=loadtest/results/failover
ADMIN=http://localhost:9090
export K6_CSV_TIME_FORMAT=unix_milli   # sub-second timestamps for the per-second timeline
export NO_PROXY="localhost,127.0.0.1${NO_PROXY:+,$NO_PROXY}" no_proxy="localhost,127.0.0.1${no_proxy:+,$no_proxy}"

command -v "$K6" >/dev/null || { echo "k6 not found (set K6=/path/to/k6)"; exit 1; }
rm -rf "$OUT" && mkdir -p "$OUT"
[ -f target/load-balancer.jar ] || mvn -q -B -DskipTests package

PIDFILE=$(mktemp)
# shellcheck disable=SC2329  # invoked by the EXIT trap below
cleanup() {
  while read -r p; do kill "$p" 2>/dev/null || true; done < "$PIDFILE"
  rm -f "$PIDFILE"
}
trap cleanup EXIT

START=$(date +%s.%N)
event() {
  local t; t=$(date +%s.%N)
  printf '%s %s\n' "$t" "$*" >> "$OUT/events.log"
  printf '[t=%5.1fs] %s\n' "$(echo "$t - $START" | bc)" "$*"
}

start_backend() { # port name
  java demo-backends/DemoBackend.java --port "$1" --name "$2" >> "$OUT/backend-$2.log" 2>&1 &
  echo $! >> "$PIDFILE"
  echo $!
}

wait_ok() { # url
  for _ in $(seq 150); do curl -sf -o /dev/null "$1" && return 0; sleep 0.1; done
  echo "timed out waiting for $1"; exit 1
}

in_flight() { # backend id -> active requests per the admin API
  curl -s "$ADMIN/admin/backends" | python3 -c "import json,sys; print(next(b['activeRequests'] for b in json.load(sys.stdin) if b['id']=='$1'))"
}

echo "== starting 3 demo backends and the load balancer"
start_backend 9001 b1 > /dev/null   # b1 is never touched again; the PID file still stops it
B2=$(start_backend 9002 b2); B3=$(start_backend 9003 b3)
for p in 9001 9002 9003; do wait_ok "http://localhost:$p/health"; done
java -jar target/load-balancer.jar --config loadtest/demo-config.yaml > "$OUT/lb.log" 2>&1 &
echo $! >> "$PIDFILE"
wait_ok "$ADMIN/health"; wait_ok "http://localhost:8080/"

START=$(date +%s.%N)
event "load test start: $RATE req/s for 60 s"
"$K6" run --quiet --no-color --no-usage-report -e TARGET=http://localhost:8080 -e RATE="$RATE" -e DURATION=60s \
  --out csv="$OUT/k6-raw.csv" --summary-export="$OUT/k6-summary.json" \
  loadtest/k6-failover.js > "$OUT/k6-output.txt" 2>&1 &
K6PID=$!

sleep 15
event "CRASH b2: kill -9 (in-flight requests: $(in_flight b2))"
kill -9 "$B2"

sleep 15
event "RESTART b2"
B2=$(start_backend 9002 b2)
wait_ok "http://localhost:9002/health"
event "b2 process is up (LB must notice via health checks, then slow start)"

sleep 10
event "DEPLOY b3: drain via admin API"
curl -s -o /dev/null -X POST "$ADMIN/admin/backends/b3/drain"
until [ "$(in_flight b3)" = "0" ]; do sleep 0.05; done
event "DEPLOY b3: drained (0 in flight), stopping gracefully"
kill "$B3"; wait "$B3" 2>/dev/null || true
B3=$(start_backend 9003 b3)
wait_ok "http://localhost:9003/health"
curl -s -o /dev/null -X POST "$ADMIN/admin/backends/b3/undrain"
event "DEPLOY b3: new version up, undrained"

set +e
wait "$K6PID"; K6RC=$?
set -e
event "load test end (k6 exit code $K6RC)"

curl -s "$ADMIN/metrics" > "$OUT/metrics-after.txt"
curl -s "$ADMIN/admin/status" > "$OUT/status-after.json"
grep -E "UNHEALTHY|HEALTHY again|Circuit|Draining|Undrained|no other backend|broke mid-body" "$OUT/lb.log" \
  | sed -E 's/^([0-9:.]+) +[A-Z]+ +\[[^]]*\] +[^ ]+ - /\1 /' > "$OUT/lb-events.log" || true

python3 loadtest/analyze.py "$OUT" "$K6RC"
echo
echo "Report: $OUT/REPORT.md"
exit "$K6RC"
