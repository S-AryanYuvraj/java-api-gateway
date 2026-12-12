#!/usr/bin/env python3
"""Load test for the gateway. Stdlib only, no pip installs.

Usage:
  python3 scripts/load_test.py [--url http://localhost:8080/api/demo]
                               [--requests 2000] [--concurrency 20]
                               [--api-key load-test] [--unique-keys]

By default every request uses the same API key, so run the gateway with a
large bucket to measure throughput, e.g.:
  java -jar target/java-api-gateway-0.1.0.jar \
      --gateway.rate-limit.capacity=100000 --gateway.rate-limit.refill-per-second=100000
Use --unique-keys to give each request its own bucket instead.
Reports status counts, wall time, RPS, and p50/p95/p99 latency. Numbers are
whatever this machine actually did; nothing is hardcoded.
"""
import argparse
import collections
import concurrent.futures
import statistics
import time
import urllib.error
import urllib.request


def one_request(args, i):
    req = urllib.request.Request(args.url)
    req.add_header("X-Api-Key", f"{args.api_key}-{i}" if args.unique_keys else args.api_key)
    start = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            resp.read()
            status = resp.status
    except urllib.error.HTTPError as e:
        e.read()
        status = e.code
    except (urllib.error.URLError, OSError):
        status = 0  # connection failure: counted, not a crash
    return status, (time.perf_counter() - start) * 1000.0


def pct(sorted_ms, p):
    idx = min(len(sorted_ms) - 1, int(len(sorted_ms) * p / 100))
    return sorted_ms[idx]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", default="http://localhost:8080/api/demo")
    ap.add_argument("--requests", type=int, default=2000)
    ap.add_argument("--concurrency", type=int, default=20)
    ap.add_argument("--api-key", default="load-test")
    ap.add_argument("--unique-keys", action="store_true")
    args = ap.parse_args()
    if args.requests < 1 or args.concurrency < 1:
        ap.error("--requests and --concurrency must be positive")

    wall_start = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        results = list(pool.map(lambda i: one_request(args, i), range(args.requests)))
    wall = time.perf_counter() - wall_start

    statuses = collections.Counter(s for s, _ in results)
    lat = sorted(ms for _, ms in results)
    print(f"url={args.url} requests={args.requests} concurrency={args.concurrency} "
          f"unique_keys={args.unique_keys}")
    print(f"statuses={dict(sorted(statuses.items()))}")
    print(f"wall={wall:.2f}s rps={args.requests / wall:.1f}")
    print(f"latency_ms mean={statistics.mean(lat):.2f} p50={pct(lat, 50):.2f} "
          f"p95={pct(lat, 95):.2f} p99={pct(lat, 99):.2f} max={lat[-1]:.2f}")


if __name__ == "__main__":
    main()
