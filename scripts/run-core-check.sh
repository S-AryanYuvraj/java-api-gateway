#!/usr/bin/env bash
# Compiles and runs the framework-free core with plain javac/java.
# No Maven, no Spring, no downloads. For machines without a build tool.
set -euo pipefail
cd "$(dirname "$0")/.."
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
javac -encoding UTF-8 -d "$OUT" \
  src/main/java/com/aryan/gateway/ratelimit/RateLimitResult.java \
  src/main/java/com/aryan/gateway/ratelimit/RateLimiter.java \
  src/main/java/com/aryan/gateway/ratelimit/TokenBucket.java \
  src/main/java/com/aryan/gateway/ratelimit/InMemoryRateLimiter.java \
  src/test/java/com/aryan/gateway/ratelimit/CoreSelfCheck.java
java -cp "$OUT" com.aryan.gateway.ratelimit.CoreSelfCheck
