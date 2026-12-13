# ADR 001: Idempotency per request, executed in atomic phases

**Status:** accepted

## Context
Clients retry. Networks drop replies, load balancers retry on their own, and users double-click. A payments API must give a retried request exactly one effect (I1). A request also does work in several steps, one of which (the processor call) cannot sit inside a database transaction. The process can die between any two steps (I5).

Two common designs:
1. **Per-entity dedup:** a unique constraint on something like `(merchant, client_reference)`. This only covers creation and says nothing about a request that died halfway.
2. **Per-request keys with stored responses** (Stripe's `Idempotency-Key`). Each request records its key, a hash of its parameters, how far it got, and finally its response.

## Decision
Option 2, with the request split into **atomic phases**, following Brandur Leach's design for Stripe-style keys.

- The key row is unique on `(api_key_id, key)` and stores `request_hash` (SHA-256 of method, path and canonical JSON), `recovery_point`, a `context` jsonb, a lock (`locked_at`, `lock_gen`) and the final response.
- **Acquire** runs in one transaction: insert-or-fetch the row `FOR UPDATE`, then:
  - a different hash → 422;
  - a stored response → replay it byte for byte;
  - a live lock → 409;
  - otherwise take the lock.
- Each **phase** is one transaction that does its work *and* advances `recovery_point`. A retry skips phases that already committed and resumes at the first one that did not.
- The **processor call** sits between phases, outside any transaction, and always uses a processor key stored in an earlier phase (ADR 006).
- **Final outcomes** (success, decline, validation errors, business-rule errors) are stored. **"Try again" outcomes** (processor ambiguous, internal error, 409, 429) are not stored; they unlock the key so a retry can finish the job.
- A request without a key gets a random internal one, so there is a single code path.

## Consequences
- Crash injection at every phase boundary (`CrashRecoveryTest`) gives exactly one charge and one ledger entry.
- Every endpoint is written as a list of phases. That is more ceremony than a single `@Transactional` method, but the crash points become explicit and testable.
- Keys expire after 24 h (`tally.key-ttl`). A retry after that is a new request; Stripe works the same way.
