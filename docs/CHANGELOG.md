# Changelog and defect log

Every defect found after the code first worked is recorded here with what found it and the test
that now guards against it. Most were found by the project's own tests (the property test, load
tests, a review pass), not by hand.

| # | Defect | Found by | Fix | Guarded by |
|---|---|---|---|---|
| 1 | Test configuration was passed as Spring *default* properties, so `application.yml` overrode it and the first test run pointed at the dev database. | First test run (all API tests 401) | Test settings are passed as command-line arguments, which take precedence. | Every integration test (they fail if the config is ignored) |
| 2 | A manual capture below the minimum charge amount let the fee (capped at the amount) consume the whole capture: the merchant netted 0, and no pending-funds row was written. | `LedgerPropertyTest`, try 9 of 1000 (verifier: "pending funds … do not match the capture") | Captures below `minimum-amount` are rejected with `amount_too_small`; the verifier's pending-funds rule is exact for net-zero captures. | `ApiTest.manualCaptureCanCaptureLess`, property test |
| 3 | Webhook test assumed events arrive in order. They don't: a batch is sent in parallel, and Stripe does not promise ordering either. | `WebhookTest` | Ordering is documented as not guaranteed (ADR 002); the test compares sets. | `WebhookTest.deliversSignedEventsInOrder` |
