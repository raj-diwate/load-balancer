// Throughput/latency benchmark: closed model (each VU sends its next request as soon as the
// last one returns), so req/s shows the maximum the system sustains at that concurrency.
//   k6 run -e TARGET=http://localhost:8080/api/items -e VUS=32 -e DURATION=15s loadtest/k6-bench.js
import http from 'k6/http';
import { check } from 'k6';

export const options = {
  vus: parseInt(__ENV.VUS || '32'),
  duration: __ENV.DURATION || '15s',
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: { http_req_failed: ['rate==0'] },
};

export default function () {
  const res = http.get(__ENV.TARGET);
  check(res, { 'status is 200': (r) => r.status === 200 });
}
