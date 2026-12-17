#!/usr/bin/env bash
# Benchmark: how much does the load balancer cost?
#   A) k6 -> backend directly          (baseline)
#   B) k6 -> LB -> the same backend    (B - A = overhead of the extra hop)
#   C) k6 -> LB -> 3 backends
# at 8, 32 and 128 concurrent virtual users. Results: loadtest/results/benchmark/BENCHMARK.md
#
#   K6=/path/to/k6 ./loadtest/run-benchmark.sh
set -euo pipefail
cd "$(dirname "$0")/.."
K6=${K6:-k6}
DURATION=${DURATION:-15s}
OUT=loadtest/results/benchmark
export NO_PROXY="localhost,127.0.0.1${NO_PROXY:+,$NO_PROXY}" no_proxy="localhost,127.0.0.1${no_proxy:+,$no_proxy}"
rm -rf "$OUT" && mkdir -p "$OUT"
[ -f target/load-balancer.jar ] || mvn -q -B -DskipTests package

PIDS=()
cleanup() { for p in "${PIDS[@]}"; do kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT
wait_ok() { for _ in $(seq 150); do curl -sf -o /dev/null "$1" && return 0; sleep 0.1; done; echo "timeout: $1"; exit 1; }

for p in 1 2 3; do
  java demo-backends/DemoBackend.java --port 900$p --name b$p > "$OUT/backend-b$p.log" 2>&1 & PIDS+=($!)
done
for p in 9001 9002 9003; do wait_ok "http://localhost:$p/health"; done

cat > "$OUT/lb-1-backend.yaml" <<YAML
server: { port: 8081, adminPort: 9091 }
backends: [ { id: b1, url: "http://localhost:9001" } ]
YAML
cat > "$OUT/lb-3-backends.yaml" <<YAML
server: { port: 8083, adminPort: 9093 }
backends:
  - { id: b1, url: "http://localhost:9001" }
  - { id: b2, url: "http://localhost:9002" }
  - { id: b3, url: "http://localhost:9003" }
YAML
sed 's/8083/8084/; s/9093/9094/' "$OUT/lb-3-backends.yaml" > "$OUT/lb-3-backends-accesslog.yaml"
# Access logging off for the main runs (one log line per request is a cost of its own; measured separately below).
ACCESS_LOG_LEVEL=WARN java -jar target/load-balancer.jar --config "$OUT/lb-1-backend.yaml" > "$OUT/lb-1.log" 2>&1 & PIDS+=($!)
ACCESS_LOG_LEVEL=WARN java -jar target/load-balancer.jar --config "$OUT/lb-3-backends.yaml" > "$OUT/lb-3.log" 2>&1 & PIDS+=($!)
ACCESS_LOG_LEVEL=INFO java -jar target/load-balancer.jar --config "$OUT/lb-3-backends-accesslog.yaml" > "$OUT/lb-3-accesslog.log" 2>&1 & PIDS+=($!)
for u in http://localhost:8081/ http://localhost:8083/ http://localhost:8084/; do wait_ok "$u"; done

run() { # label target vus
  local file="$OUT/$1-$3vu.json"
  "$K6" run --quiet --no-usage-report -e TARGET="$2" -e VUS="$3" -e DURATION="$DURATION" \
    --summary-export="$file" loadtest/k6-bench.js > /dev/null 2>&1 || echo "  ($1 @ $3 VUs: k6 reported failures)"
  python3 -c "import json;m=json.load(open('$file'))['metrics'];d=m['http_req_duration'];print(f\"  {'$1':22s} {$3:4d} VUs  {m['http_reqs']['rate']:8.0f} req/s  p50 {d['med']:6.2f} ms  p99 {d['p(99)']:6.2f} ms\")"
}

echo "== warm-up (JIT)"
for t in http://localhost:9001/api/items http://localhost:8081/api/items http://localhost:8083/api/items http://localhost:8084/api/items; do
  "$K6" run --quiet --no-usage-report -e TARGET="$t" -e VUS=32 -e DURATION=8s loadtest/k6-bench.js > /dev/null 2>&1 || true
done

echo "== measuring ($DURATION per run)"
for vus in 8 32 128; do
  run direct          http://localhost:9001/api/items "$vus"
  run lb-1-backend    http://localhost:8081/api/items "$vus"
  run lb-3-backends   http://localhost:8083/api/items "$vus"
done
run lb-3-backends-accesslog http://localhost:8084/api/items 128

python3 - "$OUT" <<'PY'
import json, os, platform, sys, glob
out = sys.argv[1]
def load(name):
    m = json.load(open(f"{out}/{name}.json"))["metrics"]
    d = m["http_req_duration"]
    return m["http_reqs"]["rate"], d["med"], d["p(95)"], d["p(99)"], m["http_req_failed"]["value"] if "value" in m["http_req_failed"] else m["http_req_failed"].get("rate", 0)
cpu = next((l.split(":", 1)[1].strip() for l in open("/proc/cpuinfo") if l.startswith("model name")), platform.processor())
lines = ["# Benchmark results", "",
         f"Machine: {os.cpu_count()} vCPU ({cpu}), {os.popen('java -version 2>&1 | grep -v Picked | head -1').read().strip()}.",
         "**k6, the load balancer and the backends all share these cores**, so absolute numbers are a lower bound",
         "and mostly show *relative* cost. Request: `GET /api/items` (tiny JSON, ~0 ms of backend work).",
         "Closed model: each virtual user sends its next request as soon as the previous one returns.", "",
         "| Setup | VUs | req/s | p50 ms | p95 ms | p99 ms | failed |", "|---|---:|---:|---:|---:|---:|---:|"]
rows = {}
for vus in (8, 32, 128):
    for label, name in (("direct to backend", "direct"), ("via LB, 1 backend", "lb-1-backend"), ("via LB, 3 backends", "lb-3-backends")):
        r = load(f"{name}-{vus}vu"); rows[(name, vus)] = r
        lines.append(f"| {label} | {vus} | {r[0]:,.0f} | {r[1]:.2f} | {r[2]:.2f} | {r[3]:.2f} | {r[4]:.2%} |")
r = load("lb-3-backends-accesslog-128vu")
lines.append(f"| via LB, 3 backends, **access log on** | 128 | {r[0]:,.0f} | {r[1]:.2f} | {r[2]:.2f} | {r[3]:.2f} | {r[4]:.2%} |")
lines += ["", "## Overhead of the extra hop (LB with 1 backend vs direct)", "",
          "| VUs | throughput | added p50 | added p99 |", "|---:|---:|---:|---:|"]
for vus in (8, 32, 128):
    d, l = rows[("direct", vus)], rows[("lb-1-backend", vus)]
    lines.append(f"| {vus} | {100 * l[0] / d[0]:.0f}% of direct | +{l[1] - d[1]:.2f} ms | +{l[3] - d[3]:.2f} ms |")
open(f"{out}/BENCHMARK.md", "w").write("\n".join(lines) + "\n")
print("\n".join(lines))
PY
