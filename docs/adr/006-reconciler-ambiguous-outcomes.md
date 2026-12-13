# ADR 006: Processor attempts and the reconciler

**Status:** accepted

## Context
A call to the card processor can fail in ways that leave its outcome unknown: a timeout, a dropped connection after the processor decided, or a 5xx. Retrying with a new request could charge twice. Giving up could leave a charge the platform never booked.

## Decision
- Before calling, phase 1 inserts a `processor_attempts` row with a unique `processor_key`, and commits. The processor is idempotent on that key.
- The outcome is a sealed type: `Approved | Declined | Ambiguous` (plus `NotFound` for lookups). Ambiguous ends the request with **503 "retry with the same key"**: nothing is stored and the key is unlocked.
- A client retry re-sends **the same processor key**, so the processor returns its recorded answer.
- The **reconciler** job finds attempts pending for longer than `reconcile-after`. It looks each one up at the processor; if the processor never saw it (404), it re-sends with the same key; then it applies the answer.
- Applying an answer (`finalizeCharge`, `finalizeCapture`, `finalizeRefund`) is idempotent. It locks the intent, then the attempt, and does nothing if the attempt is already settled. So a client retry and the reconciler can race and still book once (`reconcilerAndRetryRaceToTheSameAnswer`).

## Consequences
- I6: after a reconciler pass nothing is left `processing` and the processor's totals equal Tally's. The property test and the load-test checks both assert this.
- Refunds reserve the merchant's funds **before** calling the processor (`refunds_in_flight`), so a merchant can never refund money it no longer holds while the call is in flight. A failed refund reverses the reservation.
