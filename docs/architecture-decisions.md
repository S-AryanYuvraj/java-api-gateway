# Architecture decisions

## Token bucket over fixed window
Each caller gets a bucket that refills continuously. Bursts up to capacity
are allowed, the sustained rate is bounded, and there is no fixed-window
boundary where a caller can spend twice the limit in a short period.

## Lazy refill, no background thread
Refill is computed from elapsed time on each request. State per key is two
numbers, work per request is O(1), and there is no scheduler to leak or
drift.

## One bucket per caller
Caller identity is `X-Api-Key`, then `X-User-Id`, then client IP. Buckets
are synchronized per key, so contention is limited to requests from the
same caller instead of a single global lock.

## In-memory default, Redis for multiple instances
In-memory limiting is correct for one gateway instance and needs no setup.
With multiple instances, each process would keep separate buckets and the
effective limit would multiply, so Redis is available behind one config
flag for a shared limit.

## Atomic Redis check-and-consume
The Redis implementation runs refill, check, and consume as one Lua script.
Redis executes scripts atomically, so two instances cannot both spend the
last token. A GET-then-SET sequence from Java would race. The script uses
Redis server time, so gateway clock skew does not corrupt refill math, and
keys expire after a bucket would have fully refilled.

## Health endpoint exemption
`/health` is never rate-limited. Throttling health checks can make an
orchestrator kill a healthy instance during a traffic spike.

## Client backoff signals
Rejected requests return HTTP 429 with `Retry-After` and
`X-RateLimit-Limit` / `X-RateLimit-Remaining` headers, so clients can back
off instead of retrying immediately.

## Framework-free core
The token bucket and in-memory limiter have no Spring dependencies. Spring
provides the web filter, configuration, and proxy shell. This keeps the
core logic directly unit-testable.

## Known limitations
- In-memory buckets are not evicted yet; many distinct keys grow the map.
  Evicting buckets idle longer than the full-refill time is the planned fix.
- Redis mode currently fails closed if Redis is unavailable. Fail-open vs
  fail-closed is a policy choice to make explicitly per deployment.
- API keys identify buckets; they are not validated credentials. Real
  authentication is future work.
- The proxy buffers request and response bodies; streaming and per-upstream
  connection pooling are future work.
- No database is used: rate-limit state is ephemeral by design.

## Deployment shape
Single AWS EC2 instance with Docker Compose (gateway + Redis) and Nginx is
the documented deployment target (see `deploy/aws-ec2.md`). Redis stays on
private ports. Running multiple gateway instances would use the Redis store
so limits stay shared.
