# Tally

**A payments ledger API that stays correct when clients retry, the processor times out and the
process crashes halfway through a request.** Stripe-style payment intents, refunds, transfers,
payouts and signed webhooks on a double-entry ledger, in Java 21, Spring Boot and PostgreSQL.
It comes with crash-injection, concurrency and property tests that check it actually stays correct.

```
client ──HTTP──▶ API ──▶ IdempotencyRunner ──▶ phase 1 (tx) ──▶ processor call ──▶ phase 2 (tx)
                          │ key row: hash,        │ attempt row +       (no tx, same     │ ledger entry +
                          │ recovery point,       │ processor key       processor key)   │ state change +
                          │ lock generation       ▼                                     ▼ outbox event
                          ▼                   PostgreSQL ◀───────────────────────────────┘
                    replay / 409 / 422            ▲        ▲                    │
                                                  │        │                    ▼
                                       reconciler ┘  jobs ┘ (funds release,   dispatcher ──▶ merchant
                                     (settles ambiguous     payouts,          (SKIP LOCKED,  webhook
                                      processor outcomes)   settlement)        lease, HMAC)   endpoint
```

## Invariants

These are the guarantees, and each one is checked by tests:

| # | Invariant | Mechanism | Checked by |
|---|---|---|---|
| I1 | A retried request has exactly one effect | Idempotency keys storing the final response; processor called with a stored key | `ConcurrencyTest.fiftyClientsOneKeyOneCharge`, property test retries, k6 retry storm |
| I2 | A reused key with a different body is rejected | SHA-256 of method + path + canonical JSON | `ApiTest.sameKeyDifferentBodyIs422` |
| I3 | Every journal entry sums to zero per currency | App check **and** a deferred constraint trigger at COMMIT | Verifier after every test; mutation check |
| I4 | Merchant balances never go below zero | Row locks in ascending id order + floor check | Concurrent payouts/refunds/transfers tests |
| I5 | A crash at any point loses or duplicates nothing | Atomic phases with recovery points; lock fencing | `CrashRecoveryTest` (every phase boundary) |
| I6 | Ambiguous processor outcomes are always settled | Attempts with stored processor keys + reconciler | `CrashRecoveryTest` (lost reply, timeout, 5xx), property test |
| I7 | Every committed state change emits its event, and only then | Transactional outbox, SKIP LOCKED dispatcher | `WebhookTest`, mutation check |
| I8 | Objects move only along their state machines | Transition table + version column + row lock | `UnitTest`, capture-vs-cancel race |
| I9 | Stored balances equal the sum of postings | Updated in the same transaction as postings | `verify-ledger` after every test |

`java -jar tally.jar verify-ledger` re-derives all of this from raw tables.

## Quickstart

Needs Java 21, PostgreSQL 17 binaries and (for load tests) k6.

```bash
make up          # local Postgres on :55440
make sim         # fake card processor on :4242 (separate terminal)
make run         # API on :8080 (separate terminal)
make test        # unit, API, crash, concurrency, webhook and property tests
```

### A walkthrough with curl

```bash
ADMIN="Authorization: Bearer tk_admin_dev_only_change_me"
KEY=$(curl -s -XPOST localhost:8080/v1/merchants -H "$ADMIN" -d '{"name":"acme"}' | jq -r .api_key)
AUTH="Authorization: Bearer $KEY"

# Pay, with an idempotency key
curl -s -XPOST localhost:8080/v1/payment_intents -H "$AUTH" -H "Idempotency-Key: order-42" \
  -d '{"amount": 10000, "currency": "usd", "payment_method": "pm_card_ok", "confirm": true}'
# -> status "succeeded", fee 320 (2.9% + 30)

# Retry the same request: the same response, and no second charge
curl -s -XPOST localhost:8080/v1/payment_intents -H "$AUTH" -H "Idempotency-Key: order-42" \
  -d '{"amount": 10000, "currency": "usd", "payment_method": "pm_card_ok", "confirm": true}'

# Same key, different body -> 422 idempotency_key_in_use
curl -s -XPOST localhost:8080/v1/payment_intents -H "$AUTH" -H "Idempotency-Key: order-42" \
  -d '{"amount": 1, "currency": "usd"}'

# Declined card -> 402 card_error
curl -s -XPOST localhost:8080/v1/payment_intents -H "$AUTH" \
  -d '{"amount": 5000, "currency": "usd", "payment_method": "pm_card_declined", "confirm": true}'

curl -s localhost:8080/v1/balance -H "$AUTH"
curl -s -XPOST localhost:8080/v1/refunds -H "$AUTH" -d '{"payment_intent": "pi_...", "amount": 2500}'
curl -s -XPOST localhost:8080/v1/webhook_endpoints -H "$AUTH" -d '{"url": "https://example.com/hook"}'
curl -s localhost:8080/v1/admin/ledger/verify -H "$ADMIN"
```

Test cards: `pm_card_ok`, `pm_card_declined`, `pm_card_insufficient_funds`. The simulator can
inject declines, latency, timeouts, dropped replies and 5xx errors (`POST :4242/admin/faults`).

## API

| Endpoint | |
|---|---|
| `POST /v1/payment_intents` | create (optionally `confirm: true`, `capture_method: manual`) |
| `POST /v1/payment_intents/{id}/confirm` · `/capture` · `/cancel` | |
| `GET /v1/payment_intents[/{id}]` | cursor pagination: `limit`, `starting_after`, `ending_before` |
| `POST /v1/refunds`, `GET /v1/refunds[/{id}]` | partial refunds, reserved before the processor call |
| `POST /v1/transfers`, `GET /v1/transfers/{id}` | between merchants |
| `POST /v1/payouts`, `GET /v1/payouts[/{id}]` | `destination: bank_fail` exercises the reversal path |
| `GET /v1/balance` | available and pending, per currency |
| `GET /v1/events[/{id}]` | |
| `POST /v1/webhook_endpoints`, `/{id}`, `/{id}/rotate_secret`, `/{id}/replay` | |
| `POST /v1/merchants`, `GET /v1/admin/ledger/verify`, `GET /v1/admin/balances` | admin key |

Errors look like `{"error": {"type", "code", "message", "param"}}`. Every POST accepts
`Idempotency-Key`. Responses carry `Request-Id` and `Tally-Version`. Prometheus metrics are at
`/actuator/prometheus`.

## Results

All measured on one laptop with 20 ms of simulated processor latency
([`docs/RESULTS.md`](docs/RESULTS.md) has the method and caveats):

- **Exactly once under a retry storm.** 4,501 payments were sent as 14,691 requests (three
  concurrent duplicates each, plus backoff retries) while the processor dropped 15% of replies,
  failed 5% and timed out 2%. The result was 4,501 payment intents, and the processor's total
  matched the ledger's to the cent.
- **300 payments/s** at p50 24 ms / p95 56 ms. A mixed workload ran at 270 req/s with p99 44 ms
  and zero errors.
- **The hot-account design doubles throughput:** 625 → 1,237 payments/s, with p99 608 → 155 ms.
- **Webhooks:** 18,000 deliveries, with commit-to-receiver lag p50 56 ms / p99 110 ms.
- **67 tests:** crash injection at every phase boundary, races, and a property test checked at
  1,000 random sequences. Disabling any of 16 safety mechanisms fails the suite
  ([`docs/MUTATIONS.md`](docs/MUTATIONS.md)).
- **10 defects found after the code first worked** (a deadlock, SSRF, an overflow that could leave
  a charge unbooked…). Each one was caught by the load tests, the property test or an independent
  review, and each is logged with its regression test ([`docs/CHANGELOG.md`](docs/CHANGELOG.md)).

## Design documents

- [`docs/PLAN.md`](docs/PLAN.md): the full design
- [`docs/adr/`](docs/adr): eight decision records
- [`docs/MUTATIONS.md`](docs/MUTATIONS.md): which tests catch each disabled safety mechanism
- [`docs/CHANGELOG.md`](docs/CHANGELOG.md): defects found after the code first worked, and how
