# Development Plan: Java 21 Load Balancer with Health Checks

This is the working plan for the project. Every stage ends with runnable code, tests,
and commands to verify it. We stop after each stage until you say "next".

---

## 1. Architecture

```mermaid
flowchart LR
    C[Clients] -->|HTTP :8080| PS[ProxyServer<br/>HttpServer + virtual threads]
    PS --> PH[ProxyHandler]
    PH --> RL[RateLimiter<br/>optional]
    RL --> SR[StickyResolver<br/>cookie / none]
    SR --> SEL[BackendSelector]
    SEL --> POOL[(BackendPool<br/>copy-on-write list)]
    SEL --> STRAT{{LoadBalancingStrategy<br/>RR / WRR / LeastConn / ConsistentHash / P2C}}
    PH --> RET[RetryExecutor<br/>idempotency rules]
    RET --> FWD[Forwarder<br/>java.net.http.HttpClient<br/>pooled keep-alive]
    FWD --> B1[Backend 1]
    FWD --> B2[Backend 2]
    FWD --> B3[Backend 3]

    AHC[ActiveHealthChecker<br/>ScheduledExecutorService] -->|GET /health| B1 & B2 & B3
    AHC --> POOL
    RET -->|success / failure| PT[PassiveTracker]
    PT --> CB[CircuitBreaker per backend]
    CB --> POOL

    RET --> MET[MetricsRegistry<br/>LongAdder + histograms]
    ADM[AdminServer :9090] --> MET
    ADM --> POOL
    CFG[ConfigLoader + WatchService<br/>hot reload] --> POOL
    CFG --> STRAT
```

### Request lifecycle

1. `ProxyServer` accepts the connection. Each request runs on its own **virtual thread**,
   so blocking I/O is cheap and the code stays simple and synchronous.
2. `ProxyHandler` builds a `RequestContext`: request id (`X-Request-Id`, kept if the client
   sent one), client IP, method, path, query, headers, and the body.
3. `BackendSelector` asks the `BackendPool` for **eligible** backends:
   `healthy && !draining && circuitBreaker.allowRequest()`, then applies slow start.
4. Sticky sessions: if a valid sticky cookie points to an eligible backend, use it;
   otherwise fall back to the strategy and re-pin.
5. The `LoadBalancingStrategy` picks one backend from the candidates.
6. `Forwarder` copies the request (minus hop-by-hop headers, plus `X-Forwarded-*`)
   and sends it with a shared, pooled `HttpClient`.
7. On failure, `RetryExecutor` decides: retry on a *different* backend if the method is
   idempotent and retries remain; else return **502** (bad gateway) or **504** (timeout).
   No eligible backend at all returns **503**.
8. The outcome feeds the `PassiveTracker` / `CircuitBreaker` and the `MetricsRegistry`.
9. The response (status, filtered headers, streamed body) is written back to the client.

### Two ports

| Port | Purpose | Why separate |
|------|---------|--------------|
| `8080` | Public traffic (proxy) | Clients only reach backends |
| `9090` | `/metrics`, `/admin/*` | Admin API must never be exposed publicly; also lets Prometheus scrape without passing through the proxy path |

---

## 2. Project structure (Maven)

```
load-balancer/
├── pom.xml
├── config.yaml
├── Dockerfile
├── docker-compose.yml
├── README.md
├── loadtest/                      k6 scripts + wrk commands + results
├── demo-backends/
│   ├── DemoBackend.java           single-file JDK app, no dependencies
│   └── Dockerfile
└── src/
    ├── main/java/io/github/raj_diwate/lb/
    │   ├── Main.java
    │   ├── LoadBalancer.java      wires everything together, start/stop
    │   ├── config/      LbConfig (records), ConfigLoader, ConfigValidator, ConfigWatcher, ConfigReconciler
    │   ├── proxy/       ProxyServer, ProxyHandler, Forwarder, HeaderPolicy, RequestContext,
    │   │                RetryExecutor, ProxyException, StickySessionResolver
    │   ├── strategy/    LoadBalancingStrategy, RoundRobin, WeightedRoundRobin,
    │   │                LeastConnections, ConsistentHash, PowerOfTwoChoices, StrategyFactory
    │   ├── backend/     Backend, BackendPool, BackendState, SlowStart
    │   ├── health/      ActiveHealthChecker, PassiveTracker, CircuitBreaker, HealthThresholds
    │   ├── metrics/     MetricsRegistry, LatencyHistogram, PrometheusFormatter
    │   ├── admin/       AdminServer, AdminHandlers (JSON via Jackson)
    │   └── ratelimit/   TokenBucketRateLimiter (stage 9 extra)
    ├── main/resources/logback.xml
    └── test/java/io/github/raj_diwate/lb/...   unit tests (*Test) + integration tests (*IT)
```

Dependencies (kept deliberately small):
`jackson-databind`, `jackson-dataformat-yaml`, `slf4j-api`, `logback-classic`;
test: `junit-jupiter`, `mockito-core`, `assertj-core`, `awaitility`.
Plugins: `maven-surefire` (unit), `maven-failsafe` (integration), `maven-shade` (fat jar), `jacoco` (coverage).

---

## 3. Key design decisions

### Proxy core
- **`HttpServer` + virtual-thread executor**: `server.setExecutor(Executors.newVirtualThreadPerTaskExecutor())`.
  One virtual thread per request means blocking calls don't tie up OS threads.
- **One shared `HttpClient`** (HTTP/1.1, `connectTimeout` from config). It keeps a pool of
  keep-alive connections per backend automatically. Read timeout = `HttpRequest.timeout()`.
- **Transport seam for Netty**: the proxy talks to an interface `BackendTransport`
  (`send(ForwardRequest) -> ForwardResponse`) and the server sits behind `ProxyServer`.
  Swapping in Netty later means new implementations of these two interfaces only.
- **Request bodies are buffered** (up to `maxRequestBodyBytes`, default 10 MB → else 413),
  because a retry must be able to replay the body. **Response bodies are streamed**
  (`BodyHandlers.ofInputStream()`), so large downloads don't sit in memory.
- **Header handling**: strip hop-by-hop headers (`Connection`, `Keep-Alive`, `Proxy-Authenticate`,
  `Proxy-Authorization`, `TE`, `Trailer`, `Transfer-Encoding`, `Upgrade`) **plus any header named
  inside `Connection:`**. Append to `X-Forwarded-For`, set `X-Forwarded-Proto`, `X-Forwarded-Host`,
  `X-Request-Id`. Note: `HttpClient` refuses to set some headers (`Host`, `Content-Length`, …);
  we document that and let the client compute them.
- Known `HttpServer` quirks we handle: `sendResponseHeaders(code, -1)` for empty bodies,
  `0` for unknown-length (chunked), and no body for `HEAD`/`204`/`304`.

### Strategies (`select(List<Backend> candidates, RequestContext ctx) -> Optional<Backend>`)
| Strategy | How | Thread safety |
|---|---|---|
| Round robin | `floorMod(counter.getAndIncrement(), n)` | `AtomicInteger`, overflow-safe |
| Weighted RR | nginx "smooth weighted round robin" (avoids bursts like A,A,A,B) | small `ReentrantLock`; state keyed by backend id |
| Least connections | lowest `activeRequests / effectiveWeight`, random tie-break | `AtomicInteger` per backend |
| Consistent hash | `TreeMap` ring, ~150 virtual nodes × weight, hash of client IP (or a header); walk clockwise to the next **eligible** node | immutable ring rebuilt on pool change, published via `volatile` |
| Power of two choices | pick 2 random, keep the less loaded | `ThreadLocalRandom` |

The strategy receives only the eligible candidates, so strategies never deal with health logic.

### Health
- **Active checks**: `ScheduledExecutorService` ticks every `interval`; each probe runs on a
  virtual thread with its own timeout, so one slow backend can't delay the others.
- **Passive checks**: every real request reports success/failure (connect error, timeout,
  and optionally 5xx) to the backend's tracker.
- **Thresholds**: unhealthy after `unhealthyThreshold` (N) consecutive failures, healthy after
  `healthyThreshold` (M) consecutive successes — hysteresis prevents flapping.
- **Circuit breaker** (per backend, driven by real traffic):
  `CLOSED → OPEN` after K consecutive failures; `OPEN → HALF_OPEN` after `openDuration`;
  `HALF_OPEN` lets a limited number of trial requests through; success → `CLOSED`, failure → `OPEN`.
  State is an `AtomicReference` with CAS transitions.
- **Slow start**: a recovered backend's effective weight ramps linearly from ~10% to 100%
  over `slowStartDuration`. Weight-aware strategies use the effective weight directly; for
  the others, the pool applies a probabilistic admission filter.
- **Clock injection**: breaker, slow start and rate limiter take a `java.time.Clock` /
  `LongSupplier`, so tests are fast and deterministic (no `Thread.sleep`).

### Failure handling
- Retry only **idempotent** methods (`GET, HEAD, PUT, DELETE, OPTIONS`), on a backend not
  already tried, up to `maxRetries`.
- Exception: a **connection refused / connect timeout** is safe to retry even for `POST`,
  because the request never reached the backend (configurable, default on).
- Error mapping: no eligible backend → **503** + JSON message; connect error / reset /
  bad response → **502**; read timeout → **504**. Every error carries `X-Request-Id`.
- **Draining**: `draining=true` removes a backend from selection; in-flight requests finish;
  the admin API reports the remaining in-flight count, and removal completes at 0 (or after
  `drainTimeout`).

### Sticky sessions
- Modes: `none`, `cookie`, `ip-hash` (= consistent-hash strategy).
- Cookie stores an opaque backend id (not the internal URL), `HttpOnly`, `SameSite=Lax`.
- If the pinned backend is unhealthy/draining, choose a new one and re-set the cookie.
- Trade-offs written up in the README (uneven load, lost sessions on failure, harder scaling,
  shared session store such as Redis as the better fix).

### Metrics
- Counters are `LongAdder` (fast under contention): total requests, per backend, by status
  class, timeouts, retries, 503s.
- Gauges: active connections per backend, health (1/0), circuit state.
- Latency: a fixed-bucket histogram exported Prometheus-style (`_bucket`, `_sum`, `_count`)
  plus p50/p95/p99 computed from a sliding time window (last 60 s) for `/admin/status`.
- `GET /metrics` → Prometheus text format; `GET /admin/status` → JSON.

### Config, hot reload, admin
- `config.yaml` maps to immutable Java **records**, validated on load (bad config is rejected
  and the old config keeps running).
- Hot reload: `WatchService` on the config directory (debounced, works with editors and
  Kubernetes ConfigMap symlink swaps) + `POST /admin/reload`.
- **Reconciler** diffs old vs new: new backends are added (start in slow start after first
  healthy check), removed ones are **drained** (not dropped), weight changes keep counters
  and health state. Strategy swaps are an atomic `volatile` reference change.
  Listen ports need a restart (documented).
- Admin API: `GET /admin/status`, `GET /admin/backends`, `POST /admin/backends`,
  `DELETE /admin/backends/{id}`, `POST /admin/backends/{id}/drain`, `POST /admin/backends/{id}/undrain`,
  `POST /admin/reload`. Optional bearer token.

---

## 4. Example `config.yaml`

```yaml
server:
  port: 8080
  adminPort: 9090
  maxRequestBodyBytes: 10485760
strategy: round-robin          # round-robin | weighted-round-robin | least-connections | consistent-hash | p2c
backends:
  - { id: b1, url: "http://localhost:9001", weight: 1 }
  - { id: b2, url: "http://localhost:9002", weight: 2 }
  - { id: b3, url: "http://localhost:9003", weight: 1 }
timeouts:
  connectMs: 1000
  readMs: 5000
healthCheck:
  path: /health
  intervalMs: 2000
  timeoutMs: 1000
  unhealthyThreshold: 3
  healthyThreshold: 2
circuitBreaker:
  failureThreshold: 5
  openDurationMs: 10000
  halfOpenMaxCalls: 3
slowStart:
  durationMs: 30000
retry:
  maxRetries: 2
  retryNonIdempotentOnConnectFailure: true
sticky:
  mode: none                    # none | cookie | ip-hash
  cookieName: LB_STICKY
rateLimit:
  enabled: false
  requestsPerSecond: 100
  burst: 200
```

---

## 5. Stages

> Small deviation from the brief: tests are written **with each stage**, not saved for
> stage 7. Stage 7 then adds the end-to-end failover suite and the coverage report.

| # | Stage | Main files | Verify with | Concepts shown |
|---|-------|-----------|-------------|----------------|
| 1 | **Basic proxy + demo backends** | `pom.xml`, `Main`, `ProxyServer`, `ProxyHandler`, `Forwarder`, `HeaderPolicy`, `RequestContext`, `DemoBackend.java` | `mvn test`; start 1 backend + LB; `curl -v localhost:8080/hello` shows `X-Forwarded-For`, `X-Request-Id`; POST body echo | virtual threads, hop-by-hop headers, connection pooling, timeouts |
| 2 | **Strategies** | `strategy/*`, `Backend`, `BackendPool`, `StrategyFactory` | unit tests: distribution, weights, thread safety with 64 threads; ring stability (only ~1/n keys move when a node is added) | `AtomicInteger`, smooth WRR, consistent hashing |
| 3 | **Health checks + circuit breaker + slow start** | `health/*`, `SlowStart` | tests with fake clock; demo: `curl -X POST localhost:9001/mode/unhealthy` on a backend and watch it leave rotation | `ScheduledExecutorService`, hysteresis, circuit breaker states |
| 4 | **Retries, timeouts, 502/503/504, draining** | `RetryExecutor`, `ProxyException`, error responses, drain logic | tests: POST not retried, GET retried, all-down → 503, slow backend → 504, drain waits for in-flight | idempotency, HTTP error semantics |
| 5 | **Metrics** | `metrics/*`, `AdminServer` (read-only part) | `curl localhost:9090/metrics`, `curl localhost:9090/admin/status`; histogram unit tests | `LongAdder`, histograms, percentiles, Prometheus format |
| 6 | **Config, hot reload, admin API, sticky sessions** | `config/*`, `admin/*`, `StickySessionResolver` | edit `config.yaml` while running and see backends change; admin add/remove/drain via curl; cookie stickiness test | records, `WatchService`, `volatile` swaps, reconciliation |
| 7 | **Full test suite** | `*IT` integration tests, JaCoCo | `mvn verify` → coverage report in `target/site/jacoco` | in-process end-to-end testing |
| 8 | **Failure demo** | `loadtest/k6-failover.js`, script that kills a backend mid-run | k6 run with a backend killed at 15 s → **0 failed requests**, retries counter > 0 | failover, retries, passive detection |
| 9 | **Docker, benchmarks, README, extras** | `Dockerfile` (multi-stage), `docker-compose.yml`, README with diagrams, benchmark table, rate limiter | `docker compose up --build`; `wrk -t4 -c100 -d30s`; README results | packaging, observability, token bucket |
| 10 | **Resume kit** | kept outside the repository | — | resume bullet + likely interview Q&A |

### Demo backend features (stage 1, extended later)
Single file, JDK only, run with `java demo-backends/DemoBackend.java --port 9001 --name b1`:
- `GET /` and any path → JSON echo (server name, method, path, received headers)
- `POST /echo` → returns the body
- `GET /health` → 200 or 503 depending on mode
- `GET /slow?ms=3000` → delayed reply
- `GET /fail?rate=0.3` → random 500s
- `POST /mode/{healthy|unhealthy|slow|failing}` → change behaviour at runtime (for demos)

---

## 6. Definition of done (resume-ready)
- `mvn verify` passes: unit + integration tests, coverage report.
- `docker compose up` brings up LB + 3 backends; README walkthrough works copy-paste.
- Benchmark table (req/s, p50/p99) and a failover run with 0 failed requests.
- README: Mermaid diagram, setup, config reference, design decisions, trade-offs.
- Resume bullet + interview Q&A document.

---

## 7. Known limitations found during development (for the README)

- **No per-backend connection cap.** Each concurrent request may open a new connection to a
  backend, so a burst of N client requests can mean N simultaneous TCP connects to one server.
  Found in stage 7: 500 concurrent requests overflowed a test backend's accept queue (backlog
  128); the kernel dropped SYNs (`ListenOverflows` in /proc/net/netstat rose), the retransmit
  came after ~1 s, past the 1 s connect timeout, and clients got 502. Production LBs bound
  this (Envoy `max_connections` / `max_pending_requests`, nginx `max_conns` + queue).
  Candidate stage 9 extra: `maxConnectionsPerBackend` with a bounded wait queue.
- Admin API changes are not persisted to config.yaml (by design: the file is the source of truth).
- Random sticky secret (when none configured) doesn't survive restarts or span LB instances.
