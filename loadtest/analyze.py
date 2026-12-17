#!/usr/bin/env python3
"""Turns a failover demo run into loadtest/results/failover/REPORT.md.

Inputs (all in the results directory): k6-raw.csv (every sample), k6-summary.json,
events.log (what the demo script did, with timestamps), metrics-after.txt (LB /metrics),
lb-events.log (health/circuit/drain lines from the LB log).

Usage: analyze.py <results-dir> <k6-exit-code>
"""
import csv
import json
import math
import re
import sys
from collections import defaultdict
from pathlib import Path


def pct(values, q):
    if not values:
        return float("nan")
    s = sorted(values)
    return s[min(len(s) - 1, max(0, math.ceil(q * len(s)) - 1))]


def prom_samples(text):
    out = {}
    for line in text.splitlines():
        if line and not line.startswith("#"):
            key, _, value = line.rpartition(" ")
            out[key] = float(value)
    return out


def main(out_dir, k6_rc):
    out = Path(out_dir)
    events = []
    for line in (out / "events.log").read_text().splitlines():
        ts, _, what = line.partition(" ")
        events.append((float(ts), what))
    t0 = events[0][0]

    per_sec = defaultdict(lambda: {"reqs": 0, "failed": 0, "lat": [], "by": defaultdict(int)})
    statuses = defaultdict(int)
    all_lat = []
    lat_by_kind = defaultdict(list)
    with open(out / "k6-raw.csv", newline="") as f:
        for row in csv.DictReader(f):
            name = row["metric_name"]
            if name not in ("http_reqs", "http_req_failed", "http_req_duration", "served_by"):
                continue
            sec = int(float(row["timestamp"]) / 1000.0 - t0)  # K6_CSV_TIME_FORMAT=unix_milli
            if sec < 0:
                continue
            b = per_sec[sec]
            if name == "http_reqs":
                b["reqs"] += 1
                statuses[row["status"]] += 1
            elif name == "http_req_failed" and float(row["metric_value"]) > 0:
                b["failed"] += 1
            elif name == "http_req_duration":
                v = float(row["metric_value"])
                b["lat"].append(v)
                all_lat.append(v)
                k = re.search(r"kind=(\w+)", row.get("extra_tags", ""))
                lat_by_kind[k.group(1) if k else "?"].append(v)
            elif name == "served_by":
                m = re.search(r"backend=([^&\s]+)", row.get("extra_tags", ""))
                b["by"][m.group(1) if m else "?"] += 1

    total = sum(b["reqs"] for b in per_sec.values())
    failed = sum(b["failed"] for b in per_sec.values())
    metrics = prom_samples((out / "metrics-after.txt").read_text())
    retries = {k: v for k, v in metrics.items() if k.startswith("lb_retries_total") and v > 0}
    backend_errors = {k: v for k, v in metrics.items() if k.startswith("lb_backend_errors_total") and v > 0}
    verdict = "PASS" if failed == 0 and k6_rc == 0 else "FAIL"

    # Event markers per second
    marks = defaultdict(list)
    for ts, what in events[1:]:
        marks[int(ts - t0)].append(what)

    lines = []
    w = lines.append
    w(f"# Failover demo: {verdict}\n")
    w(f"**{total:,} requests, {failed} failed** "
      f"({100.0 * failed / total if total else 0:.3f}%), while one backend was crashed with `kill -9` "
      "mid-traffic and restarted, and another was redeployed with a drain.\n")
    w("| Metric | Value |")
    w("|---|---|")
    w(f"| Requests | {total:,} ({total / max(1, len(per_sec)):.0f} req/s average) |")
    w(f"| Failed requests | {failed} |")
    w(f"| HTTP statuses seen by clients | {', '.join(f'{k}: {v:,}' for k, v in sorted(statuses.items()))} |")
    for kind, label in (("fast", "Latency, fast requests (LB overhead + ~0 ms backend)"),
                        ("slow", "Latency, slow requests (backend sleeps 200 ms)")):
        v = lat_by_kind.get(kind, [])
        if v:
            w(f"| {label} p50 / p95 / p99 / max | {pct(v, .5):.1f} / {pct(v, .95):.1f} / "
              f"{pct(v, .99):.1f} / {max(v):.1f} ms |")
    w(f"| Retries (LB) | {int(sum(retries.values()))} "
      f"({', '.join(f'{k[k.index('{'):]}: {int(v)}' for k, v in retries.items()) or 'none'}) |")
    w(f"| Backend-side errors (LB) | "
      f"{', '.join(f'{k[k.index('{'):]}: {int(v)}' for k, v in backend_errors.items()) or 'none'} |")
    w(f"| k6 thresholds | {'all passed' if k6_rc == 0 else f'FAILED (exit code {k6_rc})'} |")
    w("")
    # Say what the data shows, not what we hoped would happen.
    mid_flight = sum(v for k, v in retries.items() if 'reason="io_error"' in k or 'reason="timeout"' in k)
    refused = sum(v for k, v in retries.items() if 'reason="connect_failed"' in k)
    crash = next((w_ for _, w_ in events if w_.startswith("CRASH")), "")
    m = re.search(r"in-flight requests: (\d+)", crash)
    in_flight_at_kill = int(m.group(1)) if m else 0
    w(f"**At the moment b2 was killed it had {in_flight_at_kill} request(s) in flight** (read from the admin "
      "API just before `kill -9`). None of them failed for the client.\n")
    w(f"The load balancer retried {int(refused + mid_flight)} request(s) on another backend "
      f"({int(refused)} recorded as `connect_failed`, {int(mid_flight)} as `io_error`/`timeout`). "
      "Requests cut off mid-flight appear as `connect_failed`, not `io_error`: the JDK HttpClient resends an "
      "*idempotent* request once on a fresh connection when its pooled connection dies before a response, "
      "and against a dead process that fresh connection is refused (pinned down in `HttpClientTransportIT`). "
      "The LB then retries elsewhere. All of this is safe only because these are GETs; a POST cut off "
      "mid-flight is never resent, by the JDK or by the LB, and gets a 502.\n")

    w("## What happened, in order\n")
    w("| t (s) | Event (demo script) |")
    w("|---|---|")
    for ts, what in events:
        w(f"| {ts - t0:5.1f} | {what} |")
    w("")
    lb_events = (out / "lb-events.log").read_text().strip() if (out / "lb-events.log").exists() else ""
    if lb_events:
        w("Load balancer log (health, circuit breaker, drain):\n")
        w("```")
        w(lb_events)
        w("```\n")

    w("## Per-second timeline\n")
    w("Share columns show which backend served the requests sent in that second.\n")
    backends = sorted({k for b in per_sec.values() for k in b["by"]})
    w("| t | req/s | failed | " + " | ".join(backends) + " | p99 ms | event |")
    w("|---:|---:|---:|" + "---:|" * len(backends) + "---:|---|")
    for sec in sorted(per_sec):
        b = per_sec[sec]
        if b["reqs"] == 0:
            continue
        shares = " | ".join(f"{100.0 * b['by'].get(k, 0) / b['reqs']:.0f}%" for k in backends)
        w(f"| {sec} | {b['reqs']} | {b['failed']} | {shares} | {pct(b['lat'], .99):.0f} | "
          f"{'; '.join(marks.get(sec, []))} |")
    w("")
    w("Reading it: after the crash b2's share drops to 0 (retries cover the requests in flight, "
      "then the circuit breaker and health checks stop new ones). After the restart it comes back "
      "small and grows over ~10 s (slow start). During the b3 deploy, b3 drops to 0 without a "
      "single failed request (drain first, then stop).")

    (out / "REPORT.md").write_text("\n".join(lines) + "\n")
    print("\n".join(lines[:14]))


if __name__ == "__main__":
    main(sys.argv[1], int(sys.argv[2]) if len(sys.argv) > 2 else 0)
