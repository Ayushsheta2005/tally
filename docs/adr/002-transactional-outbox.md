# ADR 002: Transactional outbox for webhooks

**Status:** accepted

## Context
Merchants learn about payments through webhooks. Writing the state change and then publishing the event is a dual write. A crash between the two loses the event, and publishing first can announce something that then rolls back.

## Decision
- `EventWriter.emit` inserts the event and one `deliveries` row per subscribed endpoint **in the same transaction as the state change**. It refuses to run outside a transaction.
- The dispatcher delivers later:
  - It claims due deliveries with `FOR UPDATE SKIP LOCKED` and pushes `next_attempt_at` forward by a lease.
  - It sends the HTTP request after the claiming transaction has committed. A dispatcher that dies mid-send just lets the lease expire.
  - On 2xx the delivery is `delivered`. Otherwise it retries with exponential backoff and jitter, and becomes `dead` after `webhook-max-attempts`.
  - An endpoint that has failed continuously for `webhook-disable-after` is disabled.
  - Merchants can re-enable it and **replay** events since a time.

## Consequences
- No commit, no event; commit, guaranteed event (I7). `WebhookTest.failedRequestsEmitNoEvents` and the mutation check cover this.
- Delivery is **at least once**: a receiver can see an event twice (a lease expiring during a slow 200). Receivers dedupe on `event.id`.
- Delivery is **not ordered**: a batch is sent in parallel and retries reorder things. Receivers use `created` and refetch the object. Stripe makes the same promise.
- Several dispatcher threads or instances can run together without sending one delivery concurrently (`concurrentDispatchersNeverSendTheSameDeliveryTwiceAtOnce`).
