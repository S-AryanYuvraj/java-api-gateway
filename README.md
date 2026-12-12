# Java API Gateway + Rate Limiter

A Spring Boot API gateway that rate-limits every caller with a token bucket
and proxies to backends by config. The rate limiter is small, correct
under concurrency, and covered by unit and integration tests.

**Stack:** Java 17, Spring Boot 3.3.5, Maven, Redis (optional store).
No database — rate-limit state is ephemeral by design.

## Architecture

```mermaid
flowchart LR
    Client([Client]) --> Filter[Rate limit filter]
    Filter --> Health[Health endpoint]
    Filter --> Bucket{Token available?}
    Bucket -->|No| Reject[429 Too Many Requests]
    Bucket -->|Yes| Routes{Route}
    Filter -.-> Store[(In-memory or Redis Lua store)]
    Routes --> Demo[Demo endpoint]
    Routes --> Proxy[Gateway proxy]
    Proxy --> Upstream[Upstream service]
```

- Callers are identified by API key, user ID, or IP address.
- Each caller has a token bucket; empty buckets return `429` with `Retry-After`.
- The store is in-memory by default, or Redis with an atomic Lua script for shared limits across instances.
- Health checks bypass rate limiting, and gateway routes proxy to configured upstream services.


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

`mvn test` → **Tests run: 10, Failures: 0, Errors: 0**.
`./scripts/run-core-check.sh` → **8 checks passed** with plain javac/java.

- `TokenBucketTest` — burst, refill over time (fake clock), cap at capacity, Retry-After math
- `InMemoryRateLimiterTest` — per-key isolation; 20 threads x 25 attempts on a 50-token
  bucket allow exactly 50 (frozen clock, so any race shows up as a wrong count)
- `GatewayIntegrationTest` — MockMvc: health unlimited, 429 + Retry-After after capacity,
  separate buckets per API key, unknown route 404, dead upstream 502
- `CoreSelfCheck` — same core assertions with plain javac, no JUnit/Spring

## Load test

Local load test with a large bucket so the limiter does not reject
requests (`capacity=100000, refill=100000`, endpoint `/api/demo`).
These are local development numbers, not production benchmarks:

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

Manual checks:
- Default limits (capacity 20, refill 5/s): a burst past capacity returns
  `429` with `Retry-After`, `X-RateLimit-Limit`, and
  `X-RateLimit-Remaining` headers.
- Unknown route returns `404 no_route`; a route to a stopped upstream
  returns `502 upstream_unavailable`.
- The Redis Lua script was checked against a local Redis instance for
  acquire, reject, retry-after, and key expiry behaviour.

## Known limitations

- In-memory buckets are never evicted; a flood of distinct keys grows the map.
  Fix: evict buckets idle longer than the full-refill time (they equal fresh buckets).
- If Redis is down in redis mode, requests throw (fail-closed). Fail-open vs
  fail-closed is a policy decision to make explicitly per deployment.
- `X-Api-Key` is trusted as identity, not validated. Auth (Spring Security) is future work.
- Proxy buffers request/response bodies; no streaming or per-upstream pooling.

## Deployment

AWS EC2 deployment is documented in `deploy/aws-ec2.md`: a single EC2
instance running Docker Compose (gateway + Redis) behind Nginx, with
HTTPS through Certbot when a domain is configured. This repository is
deploy-ready; it is not currently deployed to a public AWS demo.
