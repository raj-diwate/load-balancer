# Benchmark results

Machine: 4 vCPU (Intel(R) Xeon(R) Processor @ 2.10GHz), openjdk version "21.0.13.1" 2026-11-17.
**k6, the load balancer and the backends all share these cores**, so absolute numbers are a lower bound
and mostly show *relative* cost. Request: `GET /api/items` (tiny JSON, ~0 ms of backend work).
Closed model: each virtual user sends its next request as soon as the previous one returns.

| Setup | VUs | req/s | p50 ms | p95 ms | p99 ms | failed |
|---|---:|---:|---:|---:|---:|---:|
| direct to backend | 8 | 21,732 | 0.23 | 0.72 | 1.99 | 0.00% |
| via LB, 1 backend | 8 | 7,460 | 0.86 | 1.97 | 3.99 | 0.00% |
| via LB, 3 backends | 8 | 6,719 | 0.91 | 2.46 | 4.70 | 0.00% |
| direct to backend | 32 | 24,874 | 0.92 | 3.27 | 6.11 | 0.00% |
| via LB, 1 backend | 32 | 9,430 | 3.01 | 6.09 | 9.27 | 0.00% |
| via LB, 3 backends | 32 | 9,391 | 2.96 | 6.39 | 9.87 | 0.00% |
| direct to backend | 128 | 25,975 | 3.70 | 11.95 | 23.32 | 0.00% |
| via LB, 1 backend | 128 | 12,569 | 8.71 | 20.56 | 35.60 | 0.00% |
| via LB, 3 backends | 128 | 12,082 | 8.90 | 21.71 | 39.46 | 0.00% |
| via LB, 3 backends, **access log on** | 128 | 7,695 | 14.09 | 34.33 | 56.59 | 0.00% |

## Overhead of the extra hop (LB with 1 backend vs direct)

| VUs | throughput | added p50 | added p99 |
|---:|---:|---:|---:|
| 8 | 34% of direct | +0.63 ms | +1.99 ms |
| 32 | 38% of direct | +2.09 ms | +3.17 ms |
| 128 | 48% of direct | +5.01 ms | +12.28 ms |
