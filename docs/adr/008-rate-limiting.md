# ADR 008: In-memory rate limiting, and what changes with many nodes

**Status:** accepted for a single node

## Decision
A token bucket per API key, held in memory (`RateLimiter`). It is configured by `tally.rate-limit-per-second` and `rate-limit-burst`; 0 turns it off. When empty it returns 429 with `Retry-After`, and 429 is never stored against the idempotency key, so the client can retry.

## Consequences and the multi-node version
With N instances behind a load balancer each allows the full rate, so the effective limit is N× the configured one. The multi-node design would:
- keep the bucket in Redis, refilled atomically by a Lua script (`tokens`, `last_refill` per key); or
- use per-instance buckets of rate/N with sticky routing by API key, accepting some unfairness;
- fail open, with a local bucket as fallback, if Redis is unavailable, because rate limiting protects capacity, not correctness.

Correctness never depends on the limiter. Concurrency safety comes from the database.
