# Results

All numbers come from `./loadtest/run.sh` on one laptop. Every scenario starts on a fresh
database and ends with correctness checks. Raw k6 summaries are in `loadtest/out/` (not committed;
rerun to regenerate them).

**Setup:**
- Apple M5 (10 cores, 16 GB), macOS 26.5. PostgreSQL 17.12 local, not tuned beyond `max_connections=300`.
- Tally: one JVM (1 GB heap, virtual threads, Hikari pool 40). The processor simulator and k6 run on the same machine.
- The simulator adds **20 ms latency** to every processor call (a card network round trip is never free). Every payment latency below includes it.
- Background jobs run during the tests: funds release, payouts, settlement, reconciler, webhook dispatcher.

## 1. Correctness under load

After each scenario, `run.sh` waits for in-flight work to settle and then checks:

| Scenario | Requests | Ledger verifier | Processor captured = Tally captured | Processor refunded = Tally refunded | Intents = distinct client keys |
|---|---|---|---|---|---|
| steady (300/s, 60 s) | 18,017 | OK | 4,557,822.83 = 4,557,822.83 | 0 = 0 | 17,967 = 17,967 |
| retry storm (100 new payments/s, 45 s) | 14,713 | OK | 249,620.80 = 249,620.80 | 0 = 0 | **4,501 = 4,501** |
| mixed (270/s, 60 s) | 21,304 | OK | 1,063,009.88 = 1,063,009.88 | 2,724.00 = 2,724.00 | 7,789 = 7,789 |
| webhooks (200/s, 30 s) | 6,100 | OK | match | 0 = 0 | 6,000 = 6,000 |
| hot accounts, naive (30 s) | 19,216 | OK | match | 0 = 0 | 19,016 = 19,016 |
| hot accounts, split (30 s) | 38,016 | OK | match | 0 = 0 | 37,816 = 37,816 |

Amounts are in dollars.

**Retry storm.** The processor drops 15% of replies, returns 5xx on 5% and hangs past the client
timeout on 2%. Every payment is sent as **three identical concurrent requests**, then retried with
jittered exponential backoff until it gets a final answer. That made **14,691 requests for 4,501
payments**, and 69% of the requests got a 409 or 503 ("in progress" / "retry"), as designed.

The outcome: exactly 4,501 payment intents, every one succeeded, and the processor's total equals
the ledger's to the cent. No payment was charged twice, and none was lost.

## 2. Latency

| Scenario | Throughput | p50 | p95 | p99 | Errors |
|---|---|---|---|---|---|
| steady: create + confirm + capture in one call | 300 req/s | 24 ms | 56 ms | 196 ms | 0 |
| mixed: 40% pay, 15% list + refund, 10% transfer, 7% payout, 28% reads | 270 req/s | 8 ms | 32 ms | 44 ms | 0 |
| webhooks: steady payments with 3 endpoints' worth of events | 200 req/s | 25 ms | 29 ms | 53 ms | 0 |

**Webhook delivery lag** (event committed → receiver got a 2xx): **p50 56 ms, p99 110 ms**, over
18,000 deliveries.

Steady-state p99 varied between runs, from 87 ms to 196 ms on the same build, because k6, the
simulator, Postgres and the app share one laptop. The p50 and p95 figures were stable.

## 3. The hot-account fix (ADR 005)

Every payment touches two platform accounts (`processor_receivable`, `platform_fee_revenue`). The
test runs 64 clients sending payments back to back across 200 merchants:

| Platform accounts | Payments/s | p50 | p95 | p99 |
|---|---|---|---|---|
| Locked with a running balance (naive) | 625 | 53 ms | 349 ms | 608 ms |
| Never locked; balance computed (Tally) | **1,237** | 44 ms | 77 ms | **155 ms** |
| | **1.98×** | | | **3.9× lower** |

In the naive mode every capture in the system queues on the same two rows. The split design
leaves contention only where it is needed: on each merchant's own accounts, which carry the
balance floors.

## 4. A defect the load test found

The first `mixed` run failed its thresholds:

| | Before | After |
|---|---|---|
| p95 | 2,361 ms | 32 ms |
| p99 | 3,994 ms | 44 ms |
| Failed requests | 27 | 0 |
| Deadlocks in the log | 34 | 0 |

The cause was the funds-release job, which settled 100 merchants' rows in one transaction and so
took account locks out of global order against transfers. The fix (one row per transaction) and its
regression test are in [`CHANGELOG.md`](CHANGELOG.md) #4.

## 5. Test suite

| Suite | Tests | What it covers |
|---|---|---|
| `UnitTest` | 10 | fee rounding and overflow, canonical JSON, state machine, signatures, rotation, rate limiter, SSRF filter |
| `ApiTest` | 22 | every endpoint, validation, auth, merchant isolation, idempotency replay / 422, pagination |
| `CrashRecoveryTest` | 20 | a crash at every phase boundary (with and without retry); lost reply, timeout and 5xx; reconciler vs retry race; lock fencing |
| `ConcurrencyTest` | 6 | 50 clients on one key; concurrent refunds, payouts, two-way transfers, capture vs cancel; jobs vs transfers |
| `WebhookTest` | 8 | signing, retries with backoff, dead letters, rotation, auto-disable + replay, outbox atomicity, concurrent dispatchers |
| `LedgerPropertyTest` | 1 property | random operation sequences under processor faults and retries vs an independent model; run at 1,000 tries (~20,000 operations) |

The full suite runs in about 25 s at the default 40 property tries.
[`MUTATIONS.md`](MUTATIONS.md) shows that disabling any of 16 safety mechanisms makes it fail.
The one mutant that survives (the optimistic version check, which is redundant with the row lock)
is explained there.
