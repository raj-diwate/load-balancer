# Load Balancer with Health Checks (Java 21)

An HTTP reverse proxy and load balancer built from scratch on the JDK: pluggable balancing
strategies, active and passive health checks, per-backend circuit breakers, safe retries,
graceful draining, slow start, hot-reloadable YAML config, an admin API and Prometheus metrics.
No frameworks: `com.sun.net.httpserver` + `java.net.http` + virtual threads, about 3,900 lines of code (5,500 with comments).

**Highlights (all measured, see [Testing](#testing-and-results)):**

- **0 failed requests out of 18,001** while a backend was killed with `kill -9` under 300 req/s,
  restarted, and another backend was redeployed with a drain ([report](loadtest/results/failover/REPORT.md))
- **~12,000 req/s** through the proxy at 128 concurrent clients, **+0.6 ms p50** over a direct call
  at low concurrency, on a shared 4-vCPU machine ([benchmark](loadtest/results/benchmark/BENCHMARK.md))
- **224 tests** (unit + integration + an end-to-end incident scenario), **95% line / 84% branch coverage**,
  enforced in the build
- Testing found and fixed **7 real bugs**, including a concurrency race, a 40 ms Nagle stall and a
  hidden JDK retry behaviour ([what testing found](#what-testing-found))

---

## Contents

- [Architecture](#architecture)
- [Quick start](#quick-start)
- [Features](#features)
- [Configuration reference](#configuration-reference)
- [Admin API](#admin-api)
- [Metrics](#metrics)
- [Design decisions](#design-decisions)
- [Testing and results](#testing-and-results)
- [What testing found](#what-testing-found)
- [Known limitations and next steps](#known-limitations-and-next-steps)
- [Project structure](#project-structure)
- [License](#license)

---

## Architecture

```mermaid
flowchart LR
    C([Clients]) -->|":8080"| PS["ProxyServer<br/>virtual thread per request"]
    PS --> PH[ProxyHandler]
    PH --> RE["RetryExecutor<br/>idempotency rules"]
    RE --> SS["StickyBackendSelector<br/>signed cookie"]
    SS --> PBS["PoolBackendSelector<br/>eligible → strategy<br/>→ slow start → circuit permit"]
    PBS --> ST["Strategy<br/>RR · WRR · least-conn<br/>consistent-hash · P2C"]
    PBS --> POOL[("BackendPool<br/>copy-on-write")]
    RE --> TR["HttpClientTransport<br/>keep-alive pool<br/>stall watchdog"]
    TR --> BK

    subgraph BK [Backends]
        direction TB
        B1[b1]
        B2[b2]
        B3[b3]
    end

    AHC["ActiveHealthChecker<br/>GET /health<br/>every N seconds"] -.-> BK
    AHC -->|healthy / unhealthy| POOL
    RE -->|outcomes| PT[PassiveHealthTracker] --> CB["CircuitBreaker<br/>per backend"]
    RE --> MR[("MetricsRegistry<br/>LongAdder, histograms")]
    ADM["AdminServer :9090<br/>/metrics, /admin/*"] --> MR
    ADM --> POOL
    CW["ConfigWatcher<br/>config.yaml"] --> REC[ConfigReconciler] --> POOL
```

**One request, when a backend dies mid-flight:**

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant LB as Load balancer
    participant B2 as Backend b2
    participant B3 as Backend b3
    C->>LB: GET /api/items
    Note over LB: eligible backends → round robin picks b2<br/>(reserve in-flight slot, circuit permit)
    LB->>B2: GET /api/items + X-Forwarded-For, X-Request-Id
    B2--xLB: connection reset (process crashed)
    Note over LB: passive failure on b2 (circuit counts it)<br/>GET is idempotent → retry on a backend not yet tried
    LB->>B3: GET /api/items
    B3-->>LB: 200 OK
    LB-->>C: 200 OK (streamed), X-Request-Id
    Note over LB,B2: after N failures b2's circuit opens,<br/>health checks mark it down, no new traffic
```

**Circuit breaker, per backend:**

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN: failureThreshold consecutive failures
    OPEN --> HALF_OPEN: openDuration elapsed (next request)
    HALF_OPEN --> CLOSED: successThreshold successful trials
    HALF_OPEN --> OPEN: any trial fails
```

---

## Quick start

**Requirements:** Java 21, Maven 3.9. Optional: Docker, [k6](https://k6.io) for the load tests.

### Run locally

```bash
git clone https://github.com/raj-diwate/load-balancer.git && cd load-balancer
```
```bash
mvn verify                     # build, 224 tests, coverage report in target/site/jacoco/
```
Start three demo backends, each in its own terminal:
```bash
java demo-backends/DemoBackend.java --port 9001 --name b1
```
```bash
java demo-backends/DemoBackend.java --port 9002 --name b2
```
```bash
java demo-backends/DemoBackend.java --port 9003 --name b3
```
Start the load balancer (reads `./config.yaml`):
```bash
java -jar target/load-balancer.jar
```
Try it:
```bash
curl -i localhost:8080/hello                 # proxied; see X-Backend and X-Request-Id
```
```bash
curl -s localhost:9090/admin/status          # live status, p50/p95/p99
```
```bash
curl -X POST localhost:9002/mode/unhealthy   # make b2 fail its health checks; watch it leave rotation
```

The demo backend also has `/slow?ms=500`, `/fail?rate=0.3`, `/status/{code}`, `/echo` and
`POST /mode/{healthy|unhealthy|slow|failing}`.

### Run with Docker

```bash
mvn -DskipTests package
```
```bash
docker compose up --build -d
```
```bash
docker compose kill b2      # crash a backend: traffic keeps flowing
```
```bash
docker compose start b2     # it comes back via health checks, then ramps up (slow start)
```
Edit `docker/config.yaml` on the host and the running container reloads it. Add
`--profile monitoring` to also start Prometheus on `:9091`.

The image is **distroless Java 21** (no shell, no package manager, runs as `nonroot`, 268 MB);
its `HEALTHCHECK` uses a tiny Java probe because there is no `curl` to call.

### Run the failure demo and benchmark

```bash
./loadtest/run-failover-demo.sh    # kill -9 a backend under load; asserts 0 failed requests
```
```bash
./loadtest/run-benchmark.sh        # direct vs through the LB at 8/32/128 concurrent users
```

---

## Features

| Area | What it does |
|---|---|
| **Proxying** | Forwards method, path, query, headers and body; streams responses. Strips hop-by-hop headers (including any named in `Connection:`), adds `X-Forwarded-For/Proto/Host` and `X-Request-Id` (reuses a safe client id for tracing). Pooled keep-alive connections, connect and read timeouts, idle timeout on response bodies. |
| **Strategies** | Round robin (lock-free), smooth weighted round robin (nginx's algorithm), least connections (weight-aware), consistent hashing (virtual nodes, IP-hash stickiness), power of two choices. One active at a time, chosen by you in config (never switched automatically), swappable at runtime; see [Choosing a strategy](#choosing-a-strategy). |
| **Active health checks** | `GET /health` on every backend at an interval, in parallel on virtual threads, separate connection pool. Down after N failures, up after M successes (hysteresis). |
| **Passive health checks** | Every real request's outcome feeds a per-backend circuit breaker (CLOSED → OPEN → HALF_OPEN). |
| **Slow start** | A recovered or newly added backend ramps from 10% to 100% of its share. |
| **Retries** | On a *different* backend, up to `maxRetries`. Idempotent methods only, plus POST when the connection was refused (never sent). 502/503/504 responses retried for idempotent requests. |
| **Errors** | 502 backend unreachable or broken response, 504 backend too slow, 503 no eligible backend (with `Retry-After`), 413 body too large. A body that breaks mid-stream drops the connection instead of sending a truncated body that looks complete. |
| **Draining** | Stop new traffic to a backend, let in-flight requests finish; drain-and-remove with timeout. Race-free (see [what testing found](#what-testing-found)). |
| **Sticky sessions** | HMAC-signed cookie (never exposes internal URLs, can't be forged), falls back and re-pins when the pinned backend is unavailable. IP stickiness via consistent hashing. |
| **Config** | YAML with defaults; strict parsing (unknown and duplicate keys are errors); all problems reported at once; hot reload on file change or `POST /admin/reload`; a broken file never replaces a working config. |
| **Observability** | Prometheus `/metrics`, JSON `/admin/status` with p50/p95/p99 over the last 60 s, async access log with request ids. |

---

## Configuration reference

`config.yaml` (fully commented in the repo). Only `backends` is required.

| Key | Default | Hot reload | Meaning |
|---|---|:---:|---|
| `server.port` | 8080 | restart | Public proxy port |
| `server.adminPort` | 9090 | restart | `/metrics` and `/admin/*`; `-1` disables |
| `server.adminToken` | none | yes | If set, mutating admin calls need `Authorization: Bearer <token>` |
| `server.maxRequestBodyBytes` | 10 MiB | restart | Larger bodies get 413 |
| `strategy` | `round-robin` | yes | `round-robin`, `weighted-round-robin`, `least-connections`, `consistent-hash` (alias `ip-hash`), `p2c` |
| `backends[]` | (required) | yes | `{ id, url, weight }`; ids are `[A-Za-z0-9_.-]`, weight 1–1000 |
| `timeouts.connectMs` | 1000 | restart | TCP connect to a backend |
| `timeouts.readMs` | 5000 | restart | Wait for response headers; also idle timeout while the body streams |
| `healthCheck.enabled / path / intervalMs / timeoutMs` | true, `/health`, 2000, 1000 | restart | Active checks (`timeoutMs < intervalMs`) |
| `healthCheck.unhealthyThreshold / healthyThreshold` | 3 / 2 | restart | Hysteresis |
| `circuitBreaker.failureThreshold / openDurationMs` | 5 / 10000 | restart | Passive checks |
| `circuitBreaker.halfOpenMaxCalls / successThreshold` | 3 / 2 | restart | Trial requests when half-open |
| `circuitBreaker.countServerErrors` | true | restart | Count 5xx responses as failures |
| `slowStart.durationMs` | 30000 | restart | Ramp-up for recovered/new backends; 0 = off |
| `retry.maxRetries` | 2 | yes | Extra attempts, each on a different backend |
| `retry.retryNonIdempotentOnConnectFailure` | true | yes | Retry POST if the connection was refused |
| `retry.retryOnStatuses` | `[502, 503, 504]` | yes | Retried for idempotent requests |
| `drain.timeoutMs` | 30000 | yes | How long removal waits for in-flight requests |
| `sticky.mode` | `none` | yes | `none` or `cookie` |
| `sticky.cookieName / secret / maxAgeSeconds` | `LB_STICKY`, random, 0 | yes | Set the same `secret` on every LB instance |

Reloading applies the difference: new backends are added (in slow start), removed ones are
**drained, then removed**, weight changes keep each backend's health and counters, a changed
URL replaces the backend. Changes to "restart" settings are logged, never half-applied.

### Choosing a strategy

The five strategies are pluggable: they share one interface (`LoadBalancingStrategy`), so changing
the algorithm is a config change, not a code change. **Only one is active at a time, and the
operator chooses it** with `strategy:` in `config.yaml` (default `round-robin`). The load balancer
never picks or switches the strategy by itself.

- **Switch it live:** edit `strategy:` and save, or call `POST /admin/reload`. The new strategy is
  swapped in atomically within about a second (`Config reload: strategy round-robin -> least-connections`);
  in-flight requests finish with the old one. No restart, no dropped connections.
- **Check it:** `GET /admin/status` (`"strategy"`) or `lb_info{strategy="..."}` on `/metrics`.
- **A wrong name** stops startup with the list of valid names; during a reload the whole change is
  rejected and the current strategy keeps running.

What *is* automatic is the set of backends the strategy may choose from, decided per request:

1. a valid sticky cookie (`sticky.mode: cookie`) sends the request to its pinned backend and skips the strategy;
2. unhealthy, draining and circuit-open backends are removed;
3. the configured strategy picks one of the rest;
4. slow start may pass over a backend that has just recovered or been added;
5. on a retry, the same strategy is asked again without the failed backend.

In short: **you choose the rule; the system chooses the candidates.** Least connections and P2C
react to live load, but within their own rule.

| Situation | Strategy |
|---|---|
| Identical servers, requests of similar cost | `round-robin` |
| Servers of different capacity | `weighted-round-robin` + `weight:` per backend |
| Request cost varies a lot (5 ms vs 2 s) | `least-connections` |
| The same client should reach the same server (local cache, sessions without cookies) | `consistent-hash` |
| Large pool, or several LB instances in front of one pool | `p2c` |

Switching to or from `consistent-hash` remaps clients to backends, so per-server caches warm up
again. Choosing the strategy automatically from latency and error metrics is listed under
[Known limitations and next steps](#known-limitations-and-next-steps).

---

## Admin API

On the admin port (`:9090`). GETs are open (for Prometheus); everything else needs the bearer
token when `server.adminToken` is set.

| Method and path | Purpose |
|---|---|
| `GET /metrics` | Prometheus text format |
| `GET /health` | Liveness of the LB process itself (not "are backends up") |
| `GET /admin/status` | Totals, latency percentiles, every backend's state |
| `GET /admin/backends` | Backend list with live state |
| `POST /admin/backends` `{"id","url","weight"}` | Add a backend (201, 400 with all problems, 409 if it exists) |
| `PATCH /admin/backends/{id}` `{"weight": n}` | Change weight |
| `DELETE /admin/backends/{id}?timeoutMs=` | Drain, then remove (202) |
| `POST /admin/backends/{id}/drain` and `/undrain` | Take out of / put back into rotation |
| `POST /admin/reload` | Re-read config.yaml now (400 with details if invalid; nothing changes) |

Runtime changes are **not written back to config.yaml**: the file is the source of truth and the
next reload makes the pool match it again. The API is for incidents, the file for permanent changes.

---

## Metrics

| Metric | Type | Labels |
|---|---|---|
| `lb_requests_total` | counter | `code_class` (as sent to the client) |
| `lb_request_duration_seconds` | histogram | (client-observed, incl. retries and streaming) |
| `lb_inflight_requests` | gauge | |
| `lb_no_backend_total`, `lb_client_disconnects_total`, `lb_aborted_responses_total` | counter | |
| `lb_backend_responses_total` | counter | `backend`, `code_class` |
| `lb_backend_errors_total` | counter | `backend`, `kind` (`connect_failed`, `timeout`, `io_error`) |
| `lb_retries_total` | counter | `backend` (the one that failed), `reason` |
| `lb_backend_response_seconds` | histogram | `backend` (time to response headers) |
| `lb_backend_active_requests`, `lb_backend_up`, `lb_backend_eligible`, `lb_backend_draining`, `lb_backend_weight`, `lb_backend_slow_start_factor` | gauge | `backend` |
| `lb_backend_circuit_state` | gauge | `backend`, `state` (one series per state) |

Example queries: `sum(rate(lb_requests_total{code_class="5xx"}[1m]))`,
`histogram_quantile(0.99, sum by (le) (rate(lb_request_duration_seconds_bucket[5m])))`.

---

## Design decisions

**Active vs passive health checks: why both.** Active probes find a dead server even with no
traffic and bring it back once it recovers, but `/health` can say "OK" while real requests fail
(a broken database connection behind a healthy process). Passive checks watch real traffic and
catch that, but need traffic and let a few requests hit the problem first. Each covers the other's
blind spot. Hysteresis (down after N, up after M) stops a backend on the edge from flapping.

**Why retry only idempotent requests.** If a request may have reached the backend, sending it again
is safe only when doing it twice has the same effect as doing it once: GET, HEAD, PUT, DELETE,
OPTIONS. A `POST /payments` that timed out may already have charged the card. The one safe
exception is a refused connection: the backend never saw the request, so even a POST can go
elsewhere. Retries always go to a *different* backend, with no backoff (waiting doesn't help when
the next attempt is a different server). Worst-case latency is (1 + maxRetries) × read timeout.

**502 vs 503 vs 504.** 502: a backend couldn't be reached or sent a broken response. 504: it accepted
the request but didn't answer in time. 503: the LB has no eligible backend at all.

**Sticky sessions: trade-offs.** Stickiness keeps a user on the server holding their in-memory
session, but: load becomes uneven (one heavy user stays heavy on one server); when that server
dies or is drained the session is lost anyway; scaling out doesn't help existing users (they stay
pinned to the old servers); and every deploy disturbs sessions. The better fix is to make backends
stateless with a **shared session store** (Redis, a database, or signed client-side tokens); then
any server can serve any request and stickiness becomes an optional cache-locality optimisation.

**Virtual threads instead of async code.** A proxy spends nearly all its time waiting on the network.
One virtual thread per request keeps the code plain and blocking (easy to read, debug and reason
about) while scaling to thousands of concurrent requests. The transport sits behind a
`BackendTransport` interface, so a Netty implementation could replace it without touching
strategies, health or retries.

**Concurrency choices.** The backend pool is copy-on-write (readers take no lock; rare writers swap an
immutable list). Round robin uses one `AtomicInteger`. The circuit breaker is one immutable snapshot
swapped with compare-and-set, so state, counters and timestamps always change together. Metrics use
`LongAdder` (no contention on hot counters). The strategy, retry policy and sticky settings are
`volatile` references, which is what makes hot reload safe.

**Testability.** Everything time-based (circuit breaker, slow start, percentile windows) takes an
injectable `Ticker`, so "open for 10 seconds" is tested in microseconds without `sleep`.

**Small, auditable runtime.** Dependencies: Jackson and SLF4J/Logback. The Docker image is distroless
and runs as non-root.

---

## Testing and results

| | |
|---|---|
| Unit tests | 139: strategies (exact fairness under 64 threads, consistent-hash key movement), circuit breaker (every transition, contention), retry rules with a mocked transport, config validation, metrics format |
| Integration tests | 85: real backends and the real proxy over loopback: failover, draining, hot reload through file renames, admin API, sticky cookies, JDK behaviour the retry rules depend on |
| End-to-end scenario | `IncidentScenarioIT`: one continuous run under load through a crash, recovery with slow start, and removal by editing config.yaml: **15,000–20,000 requests per run, 0 failed** |
| Coverage | ~95% lines, ~84% branches (varies by a few tenths between runs: some retry and timing paths are timing-dependent); build fails below 90% / 80% |
| Failover load test | k6 at 300 req/s, `kill -9` a backend, restart it, rolling-deploy another: **18,001 requests, 0 failed**, fast-path p99 5.9 ms. [Report with per-second timeline](loadtest/results/failover/REPORT.md) |

### Benchmark

Same request sent directly to a backend vs through the load balancer. k6, the LB and the backends
all share **one 4-vCPU machine**, so treat the numbers as relative, not as capacity.
[Full results](loadtest/results/benchmark/BENCHMARK.md).

| Concurrent users | Direct to backend | Through LB (3 backends) | LB p50 / p99 |
|---:|---:|---:|---:|
| 8 | 21,732 req/s | 6,719 req/s | 0.91 / 4.70 ms |
| 32 | 24,874 req/s | 9,391 req/s | 2.96 / 9.87 ms |
| 128 | 25,975 req/s | 12,082 req/s | 8.90 / 39.46 ms |

At low concurrency the extra hop adds **0.6 ms at p50 and 2 ms at p99**. Throughput through the LB is
about half of direct: for each request the LB does at least the backend's I/O work (parse, connect,
send, read, write) on the same four cores. The access log, now asynchronous, costs ~36% at 128 users
(it cost 48% when it was synchronous).

---

## What testing found

Writing the tests and load tests surfaced real bugs. Each was reproduced first, then fixed, and
is now covered by a test.

1. **A drain race.** `release()` checked "in-flight count is zero" *before* reading the draining flag;
   in between, a new request could start, and the backend was declared drained with a request still
   running. Found by a stress test (failed in round 30 of 50). Fixed by reading the flag first, then
   the count, the same order as the drainer (a Dekker-style handshake).
2. **Client hang-ups counted against backends.** `transferTo()` can't tell a failed read (backend's
   fault) from a failed write (client left), so users closing tabs could open a healthy backend's
   circuit. Replaced with a copy loop that blames the right side; client disconnects are logged as 499.
3. **Truncated responses that looked complete.** Closing the exchange after a mid-body failure wrote
   the final chunk, so a cut-off body looked like a full one. The handler now drops the connection.
4. **Intermittent 502s under bursts:** traced to the kernel's accept queue overflowing (`ListenOverflows`
   in `/proc/net/netstat`), then proven by shrinking the backlog to make it deterministic. This exposed a
   real gap: the LB has no per-backend connection cap (see limitations).
5. **A 40 ms Nagle stall.** The JDK HttpServer leaves Nagle's algorithm on and writes headers and body
   separately, so small responses waited for a delayed ACK. **Median latency 44 ms → 1.3 ms** with
   `TCP_NODELAY`. A regression test fails at a 47 ms median if it comes back.
6. **Slow start skewed round robin.** Traffic declined by a recovering backend went to the next one in
   the sequence (65% / 26% instead of an even split) because asking a stateful strategy twice uses up a
   turn. Fixed; stateful strategies are now asked once per request.
7. **The JDK HttpClient silently resends idempotent requests** when a pooled connection dies before the
   response, reporting a `ConnectException` even though the request *was* sent. Safe for GET; never done
   for POST, which is what the retry rules rely on. Tests now pin this behaviour, and the LB refuses to
   start with `-Djdk.httpclient.enableAllMethodRetry=true`.

Smaller ones: duplicate YAML keys silently overwrote each other; a 502 could leave no WARN log line;
a failed port bind leaked threads; the access log halved throughput while synchronous.

---

## Known limitations and next steps

- **No per-backend connection cap.** A burst of N client requests can become N new connections to one
  backend (found in testing, item 4 above). Production LBs cap this with a queue (Envoy
  `max_connections`/`max_pending_requests`, nginx `max_conns`). Next step: `maxConnectionsPerBackend`
  with a bounded wait queue.
- **No rate limiting, TLS termination, WebSockets or response caching.** TLS is usually terminated in
  front (cloud LB, ingress); rate limiting per client IP (token bucket) is a natural next feature.
- **The health check timeout and circuit breaker settings need a restart** to change.
- **Retries have no global budget.** Under a widespread outage every request may be tried up to
  1 + maxRetries times (a retry budget, e.g. "retries ≤ 20% of requests", would bound that).
- **The strategy is never chosen automatically.** That is deliberate: a fixed, operator-chosen rule is
  predictable and easy to test. An adaptive mode could switch strategies from the per-backend latency and
  error metrics, or a latency-aware strategy (EWMA of response time) could be added; either would need
  hysteresis to avoid flapping, and switching away from `consistent-hash` loses client affinity.
- **Runtime admin changes aren't persisted** (by design: config.yaml is the source of truth).
- **Without `sticky.secret`, cookies don't survive a restart** or work across several LB instances.
- **Docker image build:** the jar is built by Maven outside the image (`mvn package`), then copied in.

---

## Project structure

```
src/main/java/io/github/raj_diwate/lb/
├── Main.java, LoadBalancer.java, LbOptions.java, HealthProbe.java
├── proxy/      ProxyServer, ProxyHandler, RetryExecutor, RetryPolicy, HeaderPolicy,
│               HttpClientTransport (BackendTransport), StallWatchdog, PoolBackendSelector
├── strategy/   RoundRobin, WeightedRoundRobin, LeastConnections, ConsistentHash, PowerOfTwoChoices
├── backend/    Backend, BackendPool, BackendSpec, SlowStart
├── health/     ActiveHealthChecker, PassiveHealthTracker, CircuitBreaker, HealthStatus
├── metrics/    MetricsRegistry, LatencyHistogram, SlidingWindowPercentiles, PrometheusFormatter
├── config/     LbConfig, ConfigLoader, ConfigValidator, ConfigReconciler, ConfigWatcher
├── sticky/     StickySessions, StickyBackendSelector
├── admin/      AdminServer
└── util/       Ticker, NetworkDefaults
demo-backends/  DemoBackend.java (single file, JDK only) + Dockerfile
loadtest/       k6 scripts, failover demo, benchmark, results
docker/         compose config, Prometheus config
```

---

## License

[MIT](LICENSE) © 2026 Raj Diwate
