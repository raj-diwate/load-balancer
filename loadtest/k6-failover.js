// Failover load test: a steady arrival rate of GET requests while backends crash and deploy.
//
//   k6 run -e TARGET=http://localhost:8080 loadtest/k6-failover.js
//
// constant-arrival-rate means requests keep arriving at RATE/s no matter how slow the system
// gets, like real users. (A fixed number of looping VUs would quietly send less traffic when the
// system slows down and hide problems: "coordinated omission".)
import http from 'k6/http';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const TARGET = __ENV.TARGET || 'http://localhost:8080';
const RATE = parseInt(__ENV.RATE || '300');
const DURATION = __ENV.DURATION || '60s';

// Which backend served each request (from the X-Backend header the demo backends set).
const servedBy = new Counter('served_by');

export const options = {
  scenarios: {
    failover: {
      executor: 'constant-arrival-rate',
      rate: RATE,
      timeUnit: '1s',
      duration: DURATION,
      preAllocatedVUs: 50,
      maxVUs: 300,
    },
  },
  thresholds: {
    // The whole point: not a single failed request. k6 exits non-zero if this is broken.
    http_req_failed: ['rate==0'],
    checks: ['rate==1'],
    http_req_duration: ['p(99)<1000'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

export default function () {
  // 80% fast requests, 20% that take 200 ms: at 300 req/s that keeps ~4 requests in flight on
  // each backend, so the crash really cuts requests off mid-flight (the hard case).
  const slow = Math.random() < 0.2;
  const res = http.get(slow ? `${TARGET}/slow?ms=200` : `${TARGET}/api/items`, {
    tags: { kind: slow ? 'slow' : 'fast' },
  });
  check(res, { 'status is 200': (r) => r.status === 200 });
  servedBy.add(1, { backend: res.headers['X-Backend'] || 'none' });
}
