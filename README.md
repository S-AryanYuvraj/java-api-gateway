# Java API Gateway + Rate Limiter

I built this to understand rate limiting properly instead of just
reading about token buckets. It is a Spring Boot API gateway that
rate-limits callers with a token bucket and proxies to backends chosen
by configuration. The limiter itself is small, it holds up under
concurrency, and unit and integration tests cover it.

Stack: Java 17, Spring Boot 3.3.5, Maven, Redis as an optional store.
There is no database. Rate-limit state is ephemeral by design, and
there is no authentication yet either: identity headers are bucket
keys, not validated credentials (see the limits section below).

Demo page: https://java-api-gateway-demo.vercel.app

That page is static. It runs a small simulation of the token bucket in
your browser, with the same defaults as the service (capacity 20,
refill 5 per second), so a burst of 30 shows 20 allowed and 10 refused
with `429` and `Retry-After`. The Spring Boot backend itself is not
hosted yet. Run it locally with the steps below, or see the Render
notes at the end for the free hosting route. The page source is in
`demo/index.html`.

## How a request moves through it

```mermaid
flowchart LR
    Client([Client]) --> Health[Health endpoint]
    Client --> Filter[Rate limit filter]
    Filter --> Ceiling{"Per-IP ceiling token available?"}
    Ceiling -->|No| Reject[429 Too Many Requests]
    Ceiling -->|Yes| Bucket{"Identity bucket token available?"}
    Bucket -->|No| Reject
    Bucket -->|Yes| Routes{Route}
    Filter -.-> Store[(In-memory or Redis Lua store)]
    Routes --> Demo[Demo endpoint]
    Routes --> Proxy[Gateway proxy]
    Proxy --> Upstream[Configured upstream service]
```

Caller identity is `X-Api-Key`, else `X-User-Id`, else client IP.
Identity values are SHA-256 hashed before use as bucket keys, so raw
API keys are never stored in memory or Redis. On top of that there is
a second, larger per-IP ceiling bucket (default 10x the identity
limit). That bounds abuse from one source: rotating invented API keys
cannot bypass limiting, because every request also spends an IP token.

Empty buckets return `429` with `Retry-After`, `X-RateLimit-Limit`,
and `X-RateLimit-Remaining`. If the limiter store is unavailable, say
Redis is down, requests get `503`. It fails closed, never silently
unlimited. The store is in-memory by default, or Redis with an atomic
Lua script for shared limits across instances.

Two smaller points. `/health` bypasses rate limiting and returns
status only. And `/gateway/**` proxies to upstreams from configuration
only, so callers cannot choose the upstream host through the request
path.

### Token bucket
Each caller gets a bucket of `capacity` tokens (burst size) refilling at
`refill-per-second` (sustained rate). Refill is lazy, computed from elapsed
time on each request, no background thread. Empty bucket → 429 with
`Retry-After` = seconds until one token is available.

Why token bucket over fixed window: bursts are allowed up to capacity, and
there is no window boundary where a caller can spend 2x the limit.

### In-memory vs Redis
In-memory is correct for one gateway instance and needs zero setup.
Idle buckets are evicted once they have been unused longer than the
full-refill time, so the map does not grow without bound from one-off
callers. With two instances each keeps its own buckets, so the effective
limit doubles. That is when you flip one config flag:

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

## Running it

Requires JDK 17+ and Maven.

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
bash scripts/run-core-check.sh   # plain javac/java self-check
```

Redis mode (needs a running Redis on localhost:6379):

```bash
java -jar target/java-api-gateway-0.1.0.jar --gateway.rate-limit.store=redis
```

### Settings in application.yml

```yaml
gateway:
  rate-limit:
    store: memory
    capacity: 20
    refill-per-second: 5
    ip-capacity-multiplier: 10   # per-IP ceiling = capacity x this
  trust-forwarded-for: false     # true only behind a trusted reverse proxy
  routes:
    - path-prefix: /gateway/users    # /gateway/users/123 -> http://localhost:9001/123
      upstream: http://localhost:9001
    - path-prefix: /gateway/orders
      upstream: http://localhost:9002
```

Invalid configuration fails startup with a clear message: unknown store
values, non-positive limits, malformed route prefixes, and upstreams that
are not plain `http(s)://host[:port][/path]` URLs are all rejected instead
of being silently replaced.

`trust-forwarded-for` controls whether `X-Forwarded-For` determines the
client IP. Leave it off unless the gateway is reachable only through a
trusted reverse proxy that overwrites that header (the Docker Compose +
Nginx deployment in `deploy/` does this); otherwise any caller could spoof
the header and dodge the per-IP ceiling.

### Proxy behaviour

- Longest matching route prefix wins; the rest of the path and the query
  string are forwarded. No matching route → `404 {"error":"no_route"}`.
- Upstream down or timeout → `502 {"error":"upstream_unavailable"}`. Error
  bodies never echo the request path or the internal upstream address.
- Hop-by-hop headers are dropped in both directions, as are the gateway's
  own `X-Api-Key` / `X-User-Id` identity headers, so an upstream cannot
  mistake an unvalidated bucket key for authenticated identity.
  `Authorization` and `Cookie` are forwarded.
- Request bodies are capped at 1 MiB (`413` above that) and upstream
  response bodies at 5 MiB. Bodies are buffered, not streamed, and upstream
  redirects are returned to the caller, never followed.

## Tests

`mvn test` runs 25 tests; one live-Redis test is skipped unless
`REDIS_TEST=true` with a Redis on localhost:6379.
`bash scripts/run-core-check.sh` runs 11 checks with plain javac/java.

- `TokenBucketTest`: burst, refill over time (fake clock), cap at capacity, Retry-After math
- `InMemoryRateLimiterTest`: per-key isolation; 20 threads x 25 attempts on a 50-token
  bucket allow exactly 50 (frozen clock, so any race shows up as a wrong count);
  idle-bucket eviction past the sweep threshold
- `GatewayIntegrationTest`: MockMvc: health unlimited and status-only, 429 + Retry-After
  after capacity, separate buckets per API key, rotating API keys still hit the per-IP
  ceiling, unknown route 404, dead upstream 502
- `RateLimitFilterTest`: identity hashing and length bound, `X-Forwarded-For` honoured
  only when trusted (last entry wins, garbage ignored), key rotation hits the IP
  ceiling, limiter failure is 503 fail-closed
- `ProxyControllerTest`: against a raw-socket upstream: path/query/body forwarded,
  identity and hop-by-hop headers stripped, oversized body 413, 404 without echoing the path
- `GatewayPropertiesTest`: malformed upstreams/prefixes, duplicate routes, invalid
  limits, and unknown store values all fail fast
- `RedisRateLimiterTest`: live Redis Lua bucket (`REDIS_TEST=true` only)
- `CoreSelfCheck`: core assertions with plain javac, no JUnit/Spring


## Load test numbers (local only)

Local load test with a large bucket so the limiter does not reject
requests (`capacity=100000, refill=100000`, endpoint `/api/demo`), run
against the packaged app on a local development machine. These are local
development numbers, not production benchmarks; the Python client and the
gateway shared the same machine, so client overhead is included:

```
$ python3 scripts/load_test.py --requests 2000 --concurrency 20
statuses={200: 2000}
wall=6.17s rps=324.4
latency_ms mean=60.88 p50=51.95 p95=110.15 p99=788.62 max=1193.15

$ python3 scripts/load_test.py --requests 5000 --concurrency 50
statuses={200: 5000}
wall=11.99s rps=417.1
latency_ms mean=116.18 p50=89.02 p95=205.52 p99=1795.26 max=3158.31

$ python3 scripts/load_test.py --requests 5000 --concurrency 50 --unique-keys
statuses={200: 5000}
wall=11.39s rps=438.9
latency_ms mean=109.57 p50=80.70 p95=210.92 p99=1514.62 max=3440.37
```

Manual checks:
- Default limits (capacity 20, refill 5/s): a burst of 30 same-key requests
  returns 20x `200` then 10x `429` with `Retry-After: 1`.
- Rotating invented API keys from one IP eventually returns `429` from the
  per-IP ceiling instead of a fresh bucket every request.
- Unknown route returns `404 no_route`; a route to a stopped upstream
  returns `502 upstream_unavailable`; an oversized proxy body returns `413`.
- The Redis Lua script was checked directly against a local Redis instance
  for acquire, reject, retry-after, and key expiry, and the live-Redis test
  above covers the Java wiring where a Redis is available. With Redis
  unreachable in redis mode, requests return `503` (fail-closed).

## Limits I know about

- `X-Api-Key` / `X-User-Id` are trusted as bucket identity, not validated.
  Authentication (for example Spring Security with real API-key lookup) is
  future work; until then the per-IP ceiling is the abuse bound, and
  callers behind one NAT address share that ceiling.
- In-memory limiting is per instance. Multiple instances need the Redis
  store for one shared limit. In-memory eviction is opportunistic (swept
  when the map passes a size threshold), so a flood of simultaneously
  active distinct keys can still grow the map between sweeps.
- Redis mode fails closed with `503` if Redis is unavailable. Fail-open vs
  fail-closed is a policy decision to make explicitly per deployment.
- The proxy buffers request/response bodies (1 MiB / 5 MiB caps); no
  streaming, websockets, or per-upstream connection pooling.
- No CORS configuration: browser cross-origin calls are blocked by default.
  Add explicit allowed origins if a browser client ever needs this API.
- No Maven wrapper is checked in, so building needs a local Maven install
  (or the framework-free core check above).

## Deploying it

AWS EC2 deployment is documented in `deploy/aws-ec2.md`: a single EC2
instance running Docker Compose (gateway + Redis) behind Nginx, with
HTTPS through Certbot when a domain is configured. This repository is
deploy-ready; it is not currently deployed to a public AWS demo.

The static demo page linked at the top is hosted on Vercel. The
backend is not hosted anywhere yet, so there is no live API URL.

A free hosted backend fits Render's free Docker web service (in-memory
store, no Redis needed). The owner step is: create a free Render
account, connect GitHub, choose New > Web Service, pick this
repository, select the Docker runtime and the Free instance type, and
deploy. No environment variables are needed. The app binds to the
`PORT` environment variable Render injects (8080 locally). After the
deploy, open the service URL with `/health` on the end to check it.
Free instances sleep after idle periods and take about a minute to
wake, and the 512 MB memory limit is why the Docker image caps JVM
heap with `-XX:MaxRAMPercentage=75.0`.
