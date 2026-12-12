# Java API Gateway + Rate Limiter

A Spring Boot API gateway that rate-limits every caller with a token bucket
and proxies to backends by config. Built as interview-grade Java proof:
the interesting part (the limiter) is small, correct under concurrency, and
explainable end to end.

**Stack:** Java 17, Spring Boot 3.3.5, Maven, Redis (optional store).
No database — rate-limit state is ephemeral by design.

## Architecture

```
client
  |  X-Api-Key / X-User-Id / IP
  v
RateLimitFilter ---- 429 + Retry-After (bucket empty)
  |  token consumed, X-RateLimit-* headers set
  +--> /health        (never rate-limited)
  +--> /api/demo      (demo endpoint, no upstream needed)
  +--> /gateway/**    ProxyController -> upstream from application.yml
                           longest path-prefix wins; 404 no route; 502 upstream down

RateLimiter (interface)
  +-- InMemoryRateLimiter   ConcurrentHashMap<key, TokenBucket>   (default)
  +-- RedisRateLimiter      one Lua script per check, atomic     (store=redis)
```

### Token bucket
Each caller gets a bucket of `capacity` tokens (burst size) refilling at
`refill-per-second` (sustained rate). Refill is lazy — computed from elapsed
time on each request, no background thread. Empty bucket → 429 with
`Retry-After` = seconds until one token is available.

Why token bucket over fixed window: bursts are allowed up to capacity, and
there is no window boundary where a caller can spend 2x the limit.

### In-memory vs Redis
In-memory is correct for **one** gateway instance and needs zero setup.
With two instances each keeps its own buckets, so the effective limit
doubles — that is when you flip one config flag:

```yaml
gateway:
  rate-limit:
    store: redis   # memory | redis
```

The Redis implementation runs the whole check-and-consume as a single Lua
script. Redis executes scripts atomically, so two instances racing for the
same key cannot both spend the last token (a GET-then-SET from Java would
race). It uses Redis's own clock, and keys expire after the bucket would
have fully refilled, so idle callers clean themselves up.

## Run

```bash
mvn test                                   # test suite
mvn package -DskipTests
java -jar target/java-api-gateway-0.1.0.jar   # http://localhost:8080

curl localhost:8080/health
curl -H "X-Api-Key: demo" localhost:8080/api/demo -i   # watch X-RateLimit-Remaining
# repeat 21+ times quickly (default capacity 20, refill 5/s) -> 429 + Retry-After
```

No Maven? The core limiter is framework-free:

```bash
./scripts/run-core-check.sh   # plain javac/java self-check
```

Redis mode (needs a running Redis on localhost:6379):

```bash
java -jar target/java-api-gateway-0.1.0.jar --gateway.rate-limit.store=redis
```

### Routes (application.yml)

```yaml
gateway:
  rate-limit:
    store: memory
    capacity: 20
    refill-per-second: 5
  routes:
    - path-prefix: /gateway/users    # /gateway/users/123 -> http://localhost:9001/123
      upstream: http://localhost:9001
    - path-prefix: /gateway/orders
      upstream: http://localhost:9002
```

## Tests

`mvn test` → **Tests run: 10, Failures: 0, Errors: 0** (2026-12-12, OpenJDK 17.0.21.1).
`./scripts/run-core-check.sh` → **8 checks passed** with plain javac/java.

- `TokenBucketTest` — burst, refill over time (fake clock), cap at capacity, Retry-After math
- `InMemoryRateLimiterTest` — per-key isolation; 20 threads x 25 attempts on a 50-token
  bucket allow exactly 50 (frozen clock, so any race shows up as a wrong count)
- `GatewayIntegrationTest` — MockMvc: health unlimited, 429 + Retry-After after capacity,
  separate buckets per API key, unknown route 404, dead upstream 502
- `CoreSelfCheck` — same core assertions with plain javac, no JUnit/Spring

## Measured numbers

Measured 2026-12-12 on the build box (shared 1.5 vCPU, load client on the
same box — so these are floor numbers, not a benchmark claim). Gateway run
with a huge bucket (`capacity=100000, refill=100000`) so the limiter never
rejects; endpoint `/api/demo`:

```
$ python3 scripts/load_test.py --requests 2000 --concurrency 20
statuses={200: 2000}  wall=5.02s  rps=398.3
latency_ms mean=49.68 p50=18.97 p95=94.49 p99=800.22

$ python3 scripts/load_test.py --requests 5000 --concurrency 50
statuses={200: 5000}  wall=8.41s  rps=594.3
latency_ms mean=81.73 p50=67.34 p95=110.89 p99=2070.84

$ python3 scripts/load_test.py --requests 5000 --concurrency 50 --unique-keys
statuses={200: 5000}  wall=7.48s  rps=668.1
latency_ms mean=71.81 p50=31.75 p95=99.28 p99=1004.34
```

Re-run on a quiet machine before quoting RPS anywhere; update this section
with the new run instead of editing numbers by hand.

Also verified live on the same box:
- Default limits (capacity 20, refill 5/s): burst of 25 same-key requests →
  22x 200 then 429s (the extra 2 are refill during the burst), 429 carries
  `Retry-After: 1`, `X-RateLimit-Limit: 20`, `X-RateLimit-Remaining: 0`.
- Unknown route → 404 `no_route`; route to a dead upstream → 502
  `upstream_unavailable`.
- Redis Lua script (extracted verbatim from `RedisRateLimiter.java`, run via
  `redis-cli --eval` against redis-server 7.0.15, capacity 3): acquires
  returned `1 2 0`, `1 1 0`, `1 0 0`, then `0 0 1000` (rejected,
  retry-after 1000s at refill 0.001/s), key TTL set.

Not yet verified: successful proxy forwarding to a live upstream, and the
Java-to-Redis wiring end to end. The build box blocks outbound TCP from Java
processes, so both fail there for environment reasons, not code reasons.
First run on a normal machine: start any upstream on :9001, curl
`/gateway/users/123`; start Redis, run with `store=redis`, burst past
capacity and expect 429s. Then update this section.

## Known limitations

- In-memory buckets are never evicted; a flood of distinct keys grows the map.
  Fix: evict buckets idle longer than the full-refill time (they equal fresh buckets).
- If Redis is down in redis mode, requests throw (fail-closed). Fail-open vs
  fail-closed is a policy decision to make explicitly per deployment.
- `X-Api-Key` is trusted as identity, not validated. Auth (Spring Security) is future work.
- Proxy buffers request/response bodies; no streaming or per-upstream pooling.

## Interview Q&A (drill notes)

- **Why token bucket, not fixed window?** Bursts up to capacity, no boundary
  double-spend, O(1) state per key (two numbers).
- **What breaks with 2 instances?** In-memory limits multiply by instance
  count. Fix: shared store (Redis), atomic via Lua.
- **Why Lua instead of GET/SET?** Atomicity. Check-and-consume must be one
  step or concurrent requests overspend the bucket.
- **Thread safety in-memory?** ConcurrentHashMap for key lookup, synchronized
  per bucket — contention only between requests from the same caller.
- **Why is /health exempt?** A throttled health check makes an orchestrator
  kill a healthy instance.
- **Retry-After calculation?** ceil((1 - tokens) / refillPerSecond).


## AWS EC2 deployment

Deploy-ready, not live yet: single EC2 instance + Docker Compose
(gateway + Redis) + Nginx reverse proxy, HTTPS via Certbot when a domain
exists. Full steps, security-group ports, env vars, health check and cost
control are in `deploy/aws-ec2.md`. No load balancer, Terraform or Ansible.
Do not claim a live AWS demo until `curl http://127.0.0.1:8080/health`
passes on the EC2 host and Nginx serves it publicly.


## Runtime verification 2026-12-12

Ran the packaged jar locally: `GET /health` = UP (memory store, 2 routes),
`GET /api/demo` with an API key = 200 with rate-limit headers, burst of 30
same-key requests = 20x 200 then 10x 429 with `Retry-After: 1`.
Env-placeholder `application.yml` was also run via external config and
health stayed UP. Maven test re-run was blocked in that box by Maven Central
network/SSL access, so the 10/10 result above remains the 2026-12-12 build
measurement, not a fresh re-run. Docker Compose build was not verified in
that box (no Docker installed).
