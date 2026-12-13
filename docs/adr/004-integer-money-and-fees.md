# ADR 004: Integer minor units and fee rounding

**Status:** accepted

## Context
Floating point cannot represent 0.10 exactly, so money must never be a `double`.

## Decision
- Amounts are `long` minor units (cents, paise) with a lowercase ISO currency. All supported currencies have two decimals.
- Fee = round_half_up(amount × 290 / 10 000) + 30, computed in integers as `(amount × bps + 5000) / 10000` with `Math.*Exact` (overflow is an error, never a wrong number), and capped at the amount.
- The merchant receives `amount − fee` exactly, so the rounding error goes to the platform and the entry always balances.
- **The fee is not returned on refunds.** Stripe works the same way, and it keeps a refund entry independent of the original fee.
- Captures below the minimum charge amount (50) are rejected. The property test found that a 1% manual capture of a small payment let the fee consume the whole capture (see CHANGELOG).

## Consequences
Rounding is a single unit-tested rule, and there is no `BigDecimal` anywhere on the hot path.
