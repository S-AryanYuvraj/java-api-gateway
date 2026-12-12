# Architecture decisions

## Token bucket over fixed window
I picked a token bucket over a fixed window. Each caller gets a bucket that refills continuously. Bursts up to capacity
are allowed, the sustained rate is bounded, and there is no fixed-window
boundary where a caller can spend twice the limit in a short period.

## Lazy refill, no background thread
Refill is computed from elapsed time on each request. State per key is two
numbers, work per request is O(1), and there is no scheduler to leak or
drift.

## Two buckets per request: identity and per-IP ceiling
Caller identity is `X-Api-Key`, then `X-User-Id`, then client IP. Those
headers are not validated credentials, so on their own they would let a
caller rotate invented keys and get a fresh bucket every request. Every
request therefore also spends from a larger per-IP ceiling bucket
(capacity x `ip-capacity-multiplier`, default 10). When the identity
already is the IP, only one bucket is charged. Trade-off: callers behind
one NAT address share the ceiling, which is why the multiplier is generous
and configurable.

## Hashed bucket keys
Identity values are SHA-256 hashed before use as bucket keys. Raw API keys
are never stored in the in-memory map or in Redis, key length is bounded
regardless of what a caller sends, and over-long identity headers are
ignored in favour of the IP bucket.

## Forwarded-for trust is explicit
`X-Forwarded-For` determines the client IP only when
`gateway.trust-forwarded-for=true`. That setting is safe only when the
gateway is reachable exclusively through a trusted reverse proxy that
overwrites the header; the Docker Compose + Nginx deployment binds the
gateway to localhost and overwrites the header, so it enables the flag.
Directly exposed deployments must leave it off, or callers could spoof
their IP and dodge the per-IP ceiling. The last header entry is used,
matching a proxy that appends the real client address.

## In-memory default, Redis for multiple instances
In-memory limiting is correct for one gateway instance and needs no setup.
With multiple instances, each process would keep separate buckets and the
effective limit would multiply, so Redis is available behind one config
flag for a shared limit. Buckets are synchronized per key, so contention is
limited to requests from the same caller instead of a single global lock.

## Idle-bucket eviction
When the in-memory map grows past a threshold, buckets idle longer than
the full-refill time are evicted. Such a bucket has refilled to full, so
it is identical to a fresh bucket and eviction never changes a caller's
limit. A bucket evicted concurrently with an in-flight acquire is marked
evicted, and the acquire retries against the live bucket instead of
spending a token on an orphan.

## Atomic Redis check-and-consume
The Redis implementation runs refill, check, and consume as one Lua script.
Redis executes scripts atomically, so two instances cannot both spend the
last token. A GET-then-SET sequence from Java would race. The script uses
Redis server time, so gateway clock skew does not corrupt refill math, and
keys expire after a bucket would have fully refilled.

## Fail closed when the store is down
If the limiter store throws (for example Redis is unreachable), the filter
answers `503 rate_limiter_unavailable` instead of a 500 or, worse, letting
traffic through unlimited. Fail-open would be a deliberate per-deployment
policy change, not an accident.

## Health endpoint exemption
`/health` is never rate-limited and returns status only. Throttling health
checks can make an orchestrator kill a healthy instance during a traffic
spike, and store/route details are deployment information unauthenticated
callers do not need.

## Client backoff signals
Rejected requests return HTTP 429 with `Retry-After` and
`X-RateLimit-Limit` / `X-RateLimit-Remaining` headers, so clients can back
off instead of retrying immediately.

## Proxy trust boundary
Upstream hosts come only from operator configuration, validated at startup
(plain http/https URLs, no embedded credentials, query, or fragment), so
callers cannot point the proxy at arbitrary internal addresses through the
request path. Hop-by-hop headers and the gateway's own identity headers
are stripped before forwarding; `Authorization` and `Cookie` pass through.
Bodies are buffered with size caps (1 MiB request, 5 MiB response),
redirects are never followed, and error bodies are fixed strings that do
not echo paths or internal upstream addresses.

## Fail-fast configuration
Unknown store values, invalid limits, malformed route prefixes, and
duplicate routes fail startup with a clear message. Silently substituting
defaults for a typo would quietly change limiting or proxying behaviour.

## Framework-free core
The token bucket and in-memory limiter have no Spring dependencies. Spring
provides the web filter, configuration, and proxy shell. This keeps the
core logic directly unit-testable.

## Limits I know about
- API keys identify buckets; they are not validated credentials. Real
  authentication is future work, and the per-IP ceiling is the abuse bound
  until then.
- In-memory eviction is opportunistic: a flood of simultaneously active
  distinct keys can still grow the map between sweeps.
- The proxy buffers bodies; streaming, websockets, and per-upstream
  connection pooling are future work.
- No CORS configuration, so browser cross-origin calls are blocked by
  default.
- No database is used: rate-limit state is ephemeral by design.

## How deployment is shaped
Single AWS EC2 instance with Docker Compose (gateway + Redis) and Nginx is
the documented deployment target (see `deploy/aws-ec2.md`). The gateway
binds to localhost, Redis is not published to the host at all, and Nginx is
the only public entry point. Running multiple gateway instances would use
the Redis store so limits stay shared.
