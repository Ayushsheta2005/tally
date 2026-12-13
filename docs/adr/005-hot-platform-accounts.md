# ADR 005: Hot platform accounts are neither locked nor given a running balance

**Status:** accepted. This supersedes the plan's "snapshots" idea.

## Context
Every capture credits `platform_fee_revenue` and debits `processor_receivable`. If those rows are locked and updated like merchant accounts, every payment in the system serialises on two rows: the classic hot-account problem.

The plan proposed periodic balance snapshots: platform balance = last snapshot + postings since. That design was dropped. A snapshot defined as "postings with id ≤ N" is unsafe with `bigserial`, because ids are assigned at insert, not at commit. A transaction holding id 100 can commit after one holding id 101, so a snapshot taken at 101 silently misses 100.

## Decision
- **Merchant accounts** (`tracks_balance = true`) keep a running balance, updated under a row lock in the same transaction as their postings. These are the accounts with floors (I4), and contention on them is per merchant.
- **Platform accounts** have no running balance and are never locked. Their balance is `SUM(postings)` computed on demand, which is fine for admin reads and the settlement job.
- `tally.lock-platform-accounts=true` switches to the naive design, which locks and maintains platform balances too. It exists only for the benchmark.

## Consequences
- Throughput no longer collapses on two rows. `docs/RESULTS.md` has the before/after numbers.
- Platform balance reads cost O(postings). At real scale this would become a periodic rollup keyed by commit order (for example a counter bumped by the settlement job inside an advisory lock), not by id.
- `verify-ledger` still checks I3 globally, so platform balances are covered by the zero-sum check.
