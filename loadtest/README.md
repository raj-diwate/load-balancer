# Failover load test

One command runs real processes under real load and breaks things on purpose:

```bash
./loadtest/run-failover-demo.sh          # needs java 21, k6, curl, python3; K6=/path/to/k6 if not on PATH
```

| Time | What the script does | What it proves |
|---|---|---|
| 0–15 s | 300 req/s across 3 demo backends | baseline |
| 15 s | `kill -9` backend b2 while requests are in flight | retries, circuit breaker, health checks |
| 30 s | restart b2 | health-check recovery, then slow start |
| 41 s | rolling deploy of b3: drain via admin API → wait for 0 in flight → stop → start → undrain | zero-downtime deploy |
| 60 s | stop, collect `/metrics` and `/admin/status`, write the report | |

20% of requests hit `/slow?ms=200`, so a few are always in flight on each backend: the crash
cuts real requests off mid-flight, which is the hard case. k6 uses a **constant arrival rate**
(requests keep coming at 300/s however slow the system gets), and its thresholds require
**zero failed requests**; the script exits non-zero otherwise.

Results go to `results/failover/`. Read **[REPORT.md](results/failover/REPORT.md)**: summary,
event timeline, load balancer log excerpt and a per-second table of traffic share per backend.

## Latest result

**18,001 requests, 0 failed.** Fast requests p50 / p95 / p99: 1.0 / 2.5 / 5.9 ms.

## What this test found (and what was fixed)

1. **Nagle's algorithm in the JDK HttpServer: median latency 44 ms → 1.3 ms.** The JDK's built-in
   server leaves Nagle on and writes headers and body separately, so small responses waited
   for a ~40 ms delayed ACK. Fixed with `sun.net.httpserver.nodelay=true`
   (`util/NetworkDefaults`), with a regression test that fails at a 47 ms median when Nagle is on.
2. **Slow start skewed round robin.** Traffic declined by a recovering backend all went to the
   next backend in the round-robin sequence (65% vs 26% instead of an even split), because asking a
   stateful strategy twice consumes an extra turn. Fixed in `PoolBackendSelector`, with a test.
3. **The JDK HttpClient silently resends idempotent requests.** When a pooled connection dies
   before the response, it retries GET/PUT/DELETE once on a new connection; against a crashed
   backend that shows up as `ConnectException` even though the request was sent. Safe for
   idempotent requests and never done for POST, which is what the retry rules rely on.
   `HttpClientTransportIT` pins this behaviour down, and the load balancer refuses to start with
   `-Djdk.httpclient.enableAllMethodRetry=true`, which would let the JDK resend POSTs.

## Files

| File | Purpose |
|---|---|
| `run-failover-demo.sh` | starts everything, runs k6, injects failures, collects evidence |
| `k6-failover.js` | the load: constant arrival rate, zero-failure thresholds, per-backend counter |
| `demo-config.yaml` | LB config tuned so 60 s shows every phase (1 s health checks, 10 s slow start) |
| `analyze.py` | turns k6's raw samples and the LB's metrics into `REPORT.md` |
