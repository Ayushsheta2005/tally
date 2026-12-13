# Changelog and defect log

Every defect found after the code first worked is recorded here with what found it and the test
that now guards against it. Most were found by the project's own tests (the property test, load
tests, a review pass), not by hand.

| # | Defect | Found by | Fix | Guarded by |
|---|---|---|---|---|
| 1 | Test configuration was passed as Spring *default* properties, so `application.yml` overrode it and the first test run pointed at the dev database. | First test run (all API tests 401) | Test settings are passed as command-line arguments, which take precedence. | Every integration test (they fail if the config is ignored) |
| 2 | A manual capture below the minimum charge amount let the fee (capped at the amount) consume the whole capture: the merchant netted 0, and no pending-funds row was written. | `LedgerPropertyTest`, try 9 of 1000 (verifier: "pending funds … do not match the capture") | Captures below `minimum-amount` are rejected with `amount_too_small`; the verifier's pending-funds rule is exact for net-zero captures. | `ApiTest.manualCaptureCanCaptureLess`, property test |
| 3 | Webhook test assumed events arrive in order. They don't: a batch is sent in parallel, and Stripe does not promise ordering either. | `WebhookTest` | Ordering is documented as not guaranteed (ADR 002); the test compares sets. | `WebhookTest.deliversSignedEventsInOrder` |
| 4 | **Deadlock between background jobs and transfers.** The funds-release and payout jobs processed up to 100 rows in one transaction across many merchants. Each ledger entry locked its accounts in ascending order, but the batch as a whole did not, so a transfer Y→X could hold the lock the batch needed next. 34 deadlocks and a starved connection pool (471 waiting) in a 60 s mixed run: p95 2.4 s, p99 4 s. | k6 `mixed` scenario | Jobs claim and settle **one row per transaction** (`FOR UPDATE SKIP LOCKED LIMIT 1`). A row that keeps failing is skipped for the rest of the run instead of blocking the queue. | `ConcurrencyTest.backgroundJobsRunAlongsideTransfersWithoutDeadlock` (failed 3/3 before the fix), mixed load test |
| 5 | **An approved charge could be impossible to book.** There was no upper bound on `amount`. For a huge amount the processor approves, then the fee calculation overflows (`Math.multiplyExact`) on every finalize attempt, so the payment stays `processing` with real money taken. | Independent review (subagent) | Every money parameter is capped at 99,999,999 (Stripe's limit), checked before anything is written. | `ApiTest.validationErrors` |
| 6 | **SSRF through webhook URLs.** Any http(s) URL was accepted, including loopback, cloud metadata (169.254.169.254) and private ranges. A merchant could make Tally POST to internal services; here, to the simulator's `/admin/reset`. | Independent review | `WebhookUrls` resolves the host and rejects loopback, link-local, private, CGNAT and multicast addresses, both at creation and before every send (DNS rebinding). The simulator's admin endpoints require POST. Private hosts need `tally.webhook-allow-private-hosts=true` (dev/test only). | `UnitTest.webhookUrlsMayNotReachPrivateNetworks` |
| 7 | **Pool starvation on a cold account cache.** Every account lookup that missed the cache opened a `REQUIRES_NEW` transaction, so a second connection was needed while the request held one. After a restart, a burst of 40+ first payments could exhaust the pool. | Independent review | Accounts are created eagerly (platform at startup, merchant with the merchant) and looked up on the caller's connection. `REQUIRES_NEW` is only a cold fallback. | Load tests after restart |
| 8 | **The key reaper could delete a key stopped midway.** A client retrying after 24 h would then start a second operation (for example a second partial refund). | Independent review | The reaper deletes only keys that are finished or never started any phase. | Code review; documented in ADR 001 |
| 9 | Revoked API keys stayed valid until restart (unbounded cache), and the built-in dev admin key gave no warning. | Independent review | Auth cache entries live 30 s; a warning is logged when the dev admin key is in use. | Code review |
| 10 | The replay endpoint's `since` (a Unix timestamp) was parsed as a money amount, so it broke once the amount cap existed. | `WebhookTest` after fix 5 | Timestamps have their own parser. | `WebhookTest.endpointIsDisabledAfterFailingTooLongAndCanReplay` |

**Known limitations (not fixed, by decision):**
- Re-enabling a disabled webhook endpoint does not re-queue what it missed; the merchant replays explicitly with `/replay`.
- `failing_since` is reset only by a successful delivery.
- The rate limiter is per instance (ADR 008).
- Webhook secrets are stored in plaintext (ADR 007).
