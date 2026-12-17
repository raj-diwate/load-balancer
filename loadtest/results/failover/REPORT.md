# Failover demo: PASS

**18,001 requests, 0 failed** (0.000%), while one backend was crashed with `kill -9` mid-traffic and restarted, and another was redeployed with a drain.

| Metric | Value |
|---|---|
| Requests | 18,001 (295 req/s average) |
| Failed requests | 0 |
| HTTP statuses seen by clients | 200: 18,001 |
| Latency, fast requests (LB overhead + ~0 ms backend) p50 / p95 / p99 / max | 1.0 / 2.5 / 5.9 / 27.1 ms |
| Latency, slow requests (backend sleeps 200 ms) p50 / p95 / p99 / max | 201.3 / 203.6 / 206.8 / 352.1 ms |
| Retries (LB) | 3 ({backend="b2",reason="connect_failed"}: 3) |
| Backend-side errors (LB) | {backend="b2",kind="connect_failed"}: 3 |
| k6 thresholds | all passed |

**At the moment b2 was killed it had 1 request(s) in flight** (read from the admin API just before `kill -9`). None of them failed for the client.

The load balancer retried 3 request(s) on another backend (3 recorded as `connect_failed`, 0 as `io_error`/`timeout`). Requests cut off mid-flight appear as `connect_failed`, not `io_error`: the JDK HttpClient resends an *idempotent* request once on a fresh connection when its pooled connection dies before a response, and against a dead process that fresh connection is refused (pinned down in `HttpClientTransportIT`). The LB then retries elsewhere. All of this is safe only because these are GETs; a POST cut off mid-flight is never resent, by the JDK or by the LB, and gets a 502.

## What happened, in order

| t (s) | Event (demo script) |
|---|---|
|   0.0 | load test start: 300 req/s for 60 s |
|  15.1 | CRASH b2: kill -9 (in-flight requests: 1) |
|  30.1 | RESTART b2 |
|  30.9 | b2 process is up (LB must notice via health checks, then slow start) |
|  40.9 | DEPLOY b3: drain via admin API |
|  41.2 | DEPLOY b3: drained (0 in flight), stopping gracefully |
|  42.4 | DEPLOY b3: new version up, undrained |
|  60.3 | load test end (k6 exit code 0) |

Load balancer log (health, circuit breaker, drain):

```
14:10:34.186 Circuit OPEN for b2(http://localhost:9002) (CLOSED -> OPEN): stopping traffic
14:10:36.074 Backend b2(http://localhost:9002) is now UNHEALTHY after 2 failed checks (last: connect_failed: ConnectException)
14:10:51.109 Backend b2(http://localhost:9002) is HEALTHY again after 2 successful checks
14:10:51.109 Circuit CLOSED for b2(http://localhost:9002) (OPEN -> CLOSED)
14:11:00.065 Draining b3(http://localhost:9003) (4 in flight)
14:11:01.469 Undrained b3(http://localhost:9003): back in rotation
```

## Per-second timeline

Share columns show which backend served the requests sent in that second.

| t | req/s | failed | b1 | b2 | b3 | p99 ms | event |
|---:|---:|---:|---:|---:|---:|---:|---|
| 0 | 267 | 0 | 33% | 34% | 33% | 216 |  |
| 1 | 304 | 0 | 34% | 33% | 34% | 207 |  |
| 2 | 301 | 0 | 34% | 33% | 33% | 206 |  |
| 3 | 302 | 0 | 33% | 33% | 34% | 205 |  |
| 4 | 293 | 0 | 33% | 33% | 34% | 205 |  |
| 5 | 309 | 0 | 33% | 33% | 33% | 204 |  |
| 6 | 293 | 0 | 33% | 33% | 34% | 204 |  |
| 7 | 299 | 0 | 33% | 34% | 33% | 205 |  |
| 8 | 304 | 0 | 34% | 33% | 33% | 203 |  |
| 9 | 300 | 0 | 34% | 33% | 33% | 202 |  |
| 10 | 296 | 0 | 31% | 34% | 34% | 202 |  |
| 11 | 302 | 0 | 34% | 32% | 33% | 203 |  |
| 12 | 302 | 0 | 34% | 33% | 33% | 202 |  |
| 13 | 306 | 0 | 34% | 34% | 33% | 202 |  |
| 14 | 297 | 0 | 33% | 34% | 33% | 202 |  |
| 15 | 297 | 0 | 49% | 2% | 49% | 204 | CRASH b2: kill -9 (in-flight requests: 1) |
| 16 | 300 | 0 | 50% | 0% | 50% | 202 |  |
| 17 | 300 | 0 | 50% | 0% | 50% | 202 |  |
| 18 | 300 | 0 | 49% | 0% | 51% | 202 |  |
| 19 | 301 | 0 | 51% | 0% | 49% | 203 |  |
| 20 | 299 | 0 | 50% | 0% | 50% | 203 |  |
| 21 | 305 | 0 | 50% | 0% | 50% | 202 |  |
| 22 | 299 | 0 | 50% | 0% | 50% | 203 |  |
| 23 | 297 | 0 | 49% | 0% | 51% | 202 |  |
| 24 | 295 | 0 | 50% | 0% | 50% | 202 |  |
| 25 | 306 | 0 | 50% | 0% | 50% | 205 |  |
| 26 | 297 | 0 | 51% | 0% | 48% | 201 |  |
| 27 | 302 | 0 | 48% | 0% | 52% | 201 |  |
| 28 | 300 | 0 | 51% | 0% | 49% | 201 |  |
| 29 | 295 | 0 | 49% | 0% | 51% | 202 |  |
| 30 | 305 | 0 | 50% | 0% | 50% | 205 | RESTART b2; b2 process is up (LB must notice via health checks, then slow start) |
| 31 | 295 | 0 | 50% | 0% | 50% | 202 |  |
| 32 | 301 | 0 | 49% | 5% | 47% | 203 |  |
| 33 | 302 | 0 | 49% | 7% | 44% | 203 |  |
| 34 | 298 | 0 | 45% | 9% | 46% | 203 |  |
| 35 | 305 | 0 | 42% | 17% | 41% | 202 |  |
| 36 | 300 | 0 | 39% | 18% | 43% | 202 |  |
| 37 | 298 | 0 | 45% | 15% | 40% | 203 |  |
| 38 | 300 | 0 | 36% | 24% | 40% | 202 |  |
| 39 | 305 | 0 | 39% | 24% | 37% | 202 |  |
| 40 | 285 | 0 | 34% | 30% | 36% | 202 | DEPLOY b3: drain via admin API |
| 41 | 308 | 0 | 52% | 47% | 1% | 204 | DEPLOY b3: drained (0 in flight), stopping gracefully |
| 42 | 300 | 0 | 39% | 39% | 22% | 205 | DEPLOY b3: new version up, undrained |
| 43 | 305 | 0 | 33% | 35% | 31% | 202 |  |
| 44 | 299 | 0 | 33% | 33% | 34% | 202 |  |
| 45 | 297 | 0 | 33% | 33% | 34% | 202 |  |
| 46 | 304 | 0 | 33% | 35% | 33% | 202 |  |
| 47 | 296 | 0 | 34% | 32% | 33% | 202 |  |
| 48 | 301 | 0 | 34% | 33% | 34% | 201 |  |
| 49 | 297 | 0 | 32% | 34% | 34% | 202 |  |
| 50 | 307 | 0 | 34% | 34% | 33% | 202 |  |
| 51 | 299 | 0 | 33% | 33% | 33% | 202 |  |
| 52 | 301 | 0 | 34% | 33% | 33% | 202 |  |
| 53 | 296 | 0 | 33% | 33% | 34% | 201 |  |
| 54 | 299 | 0 | 34% | 34% | 32% | 202 |  |
| 55 | 306 | 0 | 32% | 34% | 34% | 202 |  |
| 56 | 298 | 0 | 34% | 34% | 33% | 202 |  |
| 57 | 295 | 0 | 32% | 34% | 34% | 202 |  |
| 58 | 300 | 0 | 34% | 32% | 34% | 201 |  |
| 59 | 302 | 0 | 34% | 33% | 33% | 202 |  |
| 60 | 29 | 0 | 31% | 34% | 34% | 203 | load test end (k6 exit code 0) |

Reading it: after the crash b2's share drops to 0 (retries cover the requests in flight, then the circuit breaker and health checks stop new ones). After the restart it comes back small and grows over ~10 s (slow start). During the b3 deploy, b3 drops to 0 without a single failed request (drain first, then stop).
