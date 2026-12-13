package tally.payments;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tally.TallyProperties;
import tally.core.ApiException;
import tally.core.Ids;
import tally.core.Money;
import tally.core.Params;
import tally.db.Tx;
import tally.events.EventWriter;
import tally.idem.ApiResponse;
import tally.idem.IdemContext;
import tally.idem.IdempotencyRunner.RetryLater;
import tally.ledger.AccountKind;
import tally.ledger.Accounts;
import tally.ledger.LedgerWriter;
import tally.processor.ProcessorClient;
import tally.processor.ProcessorClient.Ambiguous;
import tally.processor.ProcessorClient.Approved;
import tally.processor.ProcessorClient.Declined;
import tally.processor.ProcessorClient.NotFound;
import tally.processor.ProcessorClient.Outcome;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static tally.payments.PaymentStates.*;

/**
 * Payment intents and refunds. Every operation that calls the processor has the same shape:
 *
 * <ol>
 *   <li>Phase 1 (one transaction): validate, move to an in-flight state, and record a
 *       processor attempt with the processor idempotency key we are about to use.</li>
 *   <li>Phase 2 (no transaction): call the processor with that key. No database locks are
 *       held across the network call.</li>
 *   <li>Phase 3 (one transaction): {@code finalize*}, which applies the outcome. It is
 *       idempotent and is shared with the reconciler, so whichever of the two gets there
 *       first applies the result and the other just reads it.</li>
 * </ol>
 *
 * An ambiguous processor result (timeout, lost reply, 5xx) ends the request with 503 and
 * leaves the attempt pending. The client may retry with the same key, which re-sends the
 * same processor key, or the reconciler settles it (I6).
 */
@Service
public class PaymentService {
    public static final List<String> CREATE_POINTS = List.of("created", "attempt_created");
    public static final List<String> ATTEMPT_POINTS = List.of("attempt_created");
    public static final List<String> REFUND_POINTS = List.of("reserved");

    private final JdbcTemplate jdbc;
    private final Tx tx;
    private final Repo repo;
    private final Accounts accounts;
    private final LedgerWriter ledger;
    private final EventWriter events;
    private final ProcessorClient processor;
    private final TallyProperties props;
    private final MeterRegistry metrics;

    public PaymentService(JdbcTemplate jdbc, Tx tx, Repo repo, Accounts accounts, LedgerWriter ledger, EventWriter events,
                          ProcessorClient processor, TallyProperties props, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.repo = repo;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.processor = processor;
        this.props = props;
        this.metrics = metrics;
    }

    // ================================================================== create / confirm

    public ApiResponse create(String merchantId, Params p, IdemContext ctx) {
        long amount = p.requireAmount("amount");
        String currency = Money.currency(p.optString("currency"), "currency");
        if (amount < props.getMinimumAmount()) {
            throw ApiException.invalid("amount_too_small",
                    "Amount must be at least " + props.getMinimumAmount() + " in the smallest currency unit.", "amount");
        }
        String captureMethod = p.optEnum("capture_method", "automatic", "automatic", "manual");
        String pm = p.optString("payment_method");
        String metadata = p.metadataJson();
        boolean confirm = p.raw().path("confirm").asBoolean(false);
        if (confirm && pm == null) throw ApiException.missing("payment_method");

        ctx.step("created", () -> {
            String id = Ids.next("pi");
            jdbc.update("""
                    insert into payment_intents (id, merchant_id, amount, currency, capture_method, status, payment_method, metadata)
                    values (?, ?, ?, ?, ?, ?, ?, ?::jsonb)""",
                    id, merchantId, amount, currency, captureMethod, REQUIRES_CONFIRMATION, pm, metadata);
            events.emit(merchantId, "payment_intent.created", Repo.view(repo.pi(merchantId, id)));
            ctx.put("payment_intent", id);
        });
        String piId = ctx.get("payment_intent");
        if (!confirm) return ctx.finish(() -> ApiResponse.ok(Repo.view(repo.pi(merchantId, piId))));
        return confirmFlow(merchantId, piId, pm, ctx);
    }

    public ApiResponse confirm(String merchantId, String piId, Params p, IdemContext ctx) {
        return confirmFlow(merchantId, piId, p.optString("payment_method"), ctx);
    }

    private ApiResponse confirmFlow(String merchantId, String piId, String pmParam, IdemContext ctx) {
        ctx.step("attempt_created", () -> {
            Repo.Pi pi = repo.lockPi(merchantId, piId);
            if (!pi.status().equals(REQUIRES_CONFIRMATION)) throw ApiException.unexpectedState("payment_intent", pi.status(), "confirmed");
            String pm = pmParam != null ? pmParam : pi.paymentMethod();
            if (pm == null) throw ApiException.missing("payment_method");
            Map<String, Object> sets = new LinkedHashMap<>();
            sets.put("payment_method", pm);
            sets.put("processing_since", Timestamp.from(Instant.now()));
            repo.transition(pi, PROCESSING, sets);
            String attemptId = Ids.next("pa");
            repo.insertAttempt(attemptId, "charge", piId, null, pi.amount(), "tally_" + attemptId);
            ctx.put("attempt", attemptId);
        });
        String attemptId = ctx.get("attempt");
        Repo.Attempt a = repo.attempt(attemptId);
        Repo.Pi pi = repo.pi(merchantId, piId);
        Outcome o = processor.charge(a.processorKey(), a.amount(), pi.currency(), pi.paymentMethod(),
                pi.captureMethod().equals("automatic"));
        if (o instanceof Ambiguous || o instanceof NotFound) throw new RetryLater(o.toString());
        return ctx.finish(() -> finalizeCharge(attemptId, o));
    }

    /** Applies a charge outcome. Idempotent; must run inside a transaction. */
    public ApiResponse finalizeCharge(String attemptId, Outcome o) {
        String piId = repo.attempt(attemptId).paymentIntentId();
        Repo.Pi pi = repo.lockPiById(piId);          // lock order: intent, then attempt
        Repo.Attempt a = repo.lockAttempt(attemptId);
        if (a.status().equals("pending")) {
            switch (o) {
                case Approved ok -> {
                    repo.finishAttempt(attemptId, "approved", null);
                    if (pi.captureMethod().equals("automatic")) {
                        pi = applyCapture(pi, a.amount(), PROCESSING);
                    } else {
                        pi = repo.transition(pi, REQUIRES_CAPTURE, Map.of());
                        events.emit(pi.merchantId(), "payment_intent.amount_capturable_updated", Repo.view(pi));
                    }
                    metrics.counter("tally_payments", "result", "approved").increment();
                }
                case Declined d -> {
                    repo.finishAttempt(attemptId, "declined", d.code());
                    pi = repo.transition(pi, FAILED, Map.of("last_error_code", d.code() == null ? "card_declined" : d.code()));
                    events.emit(pi.merchantId(), "payment_intent.payment_failed", Repo.view(pi));
                    metrics.counter("tally_payments", "result", "declined").increment();
                }
                default -> throw new IllegalArgumentException("cannot finalize with " + o);
            }
        }
        return chargeResponse(pi);
    }

    private static ApiResponse chargeResponse(Repo.Pi pi) {
        if (pi.status().equals(FAILED)) {
            return ApiResponse.error(ApiException.cardError(pi.lastErrorCode(), "payment_intent", Repo.view(pi)));
        }
        return ApiResponse.ok(Repo.view(pi));
    }

    /**
     * Books a capture: the intent moves to succeeded, the ledger records the money owed by the
     * processor split between merchant and platform fee, and the merchant's share starts its
     * pending period.
     */
    private Repo.Pi applyCapture(Repo.Pi pi, long amount, String expectedFrom) {
        if (!pi.status().equals(expectedFrom)) throw new IllegalStateException("capture from " + pi.status());
        long fee = Money.fee(amount, props.getFeeBasisPoints(), props.getFeeFixed());
        Map<String, Object> sets = new LinkedHashMap<>();
        sets.put("amount_captured", amount);
        sets.put("fee", fee);
        Repo.Pi updated = repo.transition(pi, SUCCEEDED, sets);
        String cur = pi.currency();
        ledger.post("payment_captured", "payment_intent", pi.id(), List.of(
                new LedgerWriter.Leg(accounts.platform(AccountKind.PROCESSOR_RECEIVABLE, cur), amount),
                new LedgerWriter.Leg(accounts.merchant(pi.merchantId(), AccountKind.MERCHANT_PENDING, cur), -(amount - fee)),
                new LedgerWriter.Leg(accounts.platform(AccountKind.PLATFORM_FEE_REVENUE, cur), -fee)));
        if (amount - fee > 0) {
            jdbc.update("""
                    insert into pending_funds (merchant_id, currency, amount, source_id, available_on)
                    values (?, ?, ?, ?, now() + make_interval(secs => ?))""",
                    pi.merchantId(), cur, amount - fee, pi.id(), props.getAvailabilityDelay().toMillis() / 1000.0);
        }
        events.emit(pi.merchantId(), "payment_intent.succeeded", Repo.view(updated));
        return updated;
    }

    // ================================================================== capture / cancel

    public ApiResponse capture(String merchantId, String piId, Params p, IdemContext ctx) {
        Long requested = p.optAmount("amount_to_capture");
        ctx.step("attempt_created", () -> {
            Repo.Pi pi = repo.lockPi(merchantId, piId);
            if (!pi.status().equals(REQUIRES_CAPTURE)) throw ApiException.unexpectedState("payment_intent", pi.status(), "captured");
            if (hasPendingAttempt(piId, "capture")) {
                throw ApiException.invalid("capture_in_progress", "A capture for this payment intent is already in progress.", null);
            }
            long amount = requested == null ? pi.amount() : requested;
            if (amount > pi.amount()) {
                throw ApiException.invalid("amount_too_large", "amount_to_capture cannot exceed the authorized amount.", "amount_to_capture");
            }
            if (amount < props.getMinimumAmount()) {
                // Below the minimum the fee would swallow the whole capture (found by the property test).
                throw ApiException.invalid("amount_too_small",
                        "amount_to_capture must be at least " + props.getMinimumAmount() + ".", "amount_to_capture");
            }
            String attemptId = Ids.next("pa");
            repo.insertAttempt(attemptId, "capture", piId, null, amount, "tally_" + attemptId);
            ctx.put("attempt", attemptId);
        });
        String attemptId = ctx.get("attempt");
        Repo.Attempt a = repo.attempt(attemptId);
        Outcome o = processor.capture(a.processorKey(), repo.chargeKey(piId), a.amount());
        if (o instanceof Ambiguous || o instanceof NotFound) throw new RetryLater(o.toString());
        return ctx.finish(() -> finalizeCapture(attemptId, o));
    }

    public ApiResponse finalizeCapture(String attemptId, Outcome o) {
        String piId = repo.attempt(attemptId).paymentIntentId();
        Repo.Pi pi = repo.lockPiById(piId);
        Repo.Attempt a = repo.lockAttempt(attemptId);
        if (a.status().equals("pending")) {
            switch (o) {
                case Approved ok -> {
                    repo.finishAttempt(attemptId, "approved", null);
                    pi = applyCapture(pi, a.amount(), REQUIRES_CAPTURE);
                }
                case Declined d -> repo.finishAttempt(attemptId, "declined", d.code());
                default -> throw new IllegalArgumentException("cannot finalize with " + o);
            }
            a = repo.attempt(attemptId);
        }
        if (a.status().equals("declined")) {
            return ApiResponse.error(new ApiException(402, "card_error", a.declineCode(), "The capture was declined.",
                    null, "payment_intent", Repo.view(pi)));
        }
        return ApiResponse.ok(Repo.view(pi));
    }

    public ApiResponse cancel(String merchantId, String piId, IdemContext ctx) {
        return ctx.finish(() -> {
            Repo.Pi pi = repo.lockPi(merchantId, piId);
            if (!PaymentStates.allowed(pi.status(), CANCELED)) throw ApiException.unexpectedState("payment_intent", pi.status(), "canceled");
            if (hasPendingAttempt(piId, "capture")) {
                throw ApiException.invalid("capture_in_progress", "A capture for this payment intent is in progress.", null);
            }
            pi = repo.transition(pi, CANCELED, Map.of());
            events.emit(merchantId, "payment_intent.canceled", Repo.view(pi));
            return ApiResponse.ok(Repo.view(pi));
        });
    }

    private boolean hasPendingAttempt(String piId, String kind) {
        Integer n = jdbc.queryForObject("select count(*) from processor_attempts where payment_intent_id = ? and kind = ? and status = 'pending'",
                Integer.class, piId, kind);
        return n != null && n > 0;
    }

    // ================================================================== refunds

    public ApiResponse refund(String merchantId, Params p, IdemContext ctx) {
        String piId = p.requireString("payment_intent");
        Long requested = p.optAmount("amount");
        String metadata = p.metadataJson();
        ctx.step("reserved", () -> {
            Repo.Pi pi = repo.lockPi(merchantId, piId);
            if (!pi.status().equals(SUCCEEDED)) throw ApiException.unexpectedState("payment_intent", pi.status(), "refunded");
            long remaining = pi.amountCaptured() - pi.amountRefunded();
            long amount = requested == null ? remaining : requested;
            if (remaining <= 0) throw ApiException.invalid("charge_already_refunded", "This payment has already been fully refunded.", "payment_intent");
            if (amount > remaining) {
                throw ApiException.invalid("amount_too_large",
                        "Refund amount (" + amount + ") is greater than the unrefunded amount (" + remaining + ").", "amount");
            }
            String refundId = Ids.next("re");
            jdbc.update("""
                    insert into refunds (id, merchant_id, payment_intent_id, amount, currency, status, metadata)
                    values (?, ?, ?, ?, ?, 'pending', ?::jsonb)""", refundId, merchantId, piId, amount, pi.currency(), metadata);
            repo.update(pi, "amount_refunded = amount_refunded + ?", amount);
            // Reserve the money first, so a merchant can never refund funds it no longer holds (I4).
            ledger.post("refund_reserved", "refund", refundId, LedgerWriter.move(
                    accounts.merchant(merchantId, AccountKind.MERCHANT_AVAILABLE, pi.currency()),
                    accounts.platform(AccountKind.REFUNDS_IN_FLIGHT, pi.currency()), amount));
            String attemptId = Ids.next("pa");
            repo.insertAttempt(attemptId, "refund", piId, refundId, amount, "tally_" + attemptId);
            events.emit(merchantId, "refund.created", Repo.view(repo.refund(merchantId, refundId)));
            ctx.put("refund", refundId);
            ctx.put("attempt", attemptId);
        });
        String attemptId = ctx.get("attempt");
        Repo.Attempt a = repo.attempt(attemptId);
        Outcome o = processor.refund(a.processorKey(), repo.chargeKey(piId), a.amount());
        if (o instanceof Ambiguous || o instanceof NotFound) throw new RetryLater(o.toString());
        return ctx.finish(() -> finalizeRefund(attemptId, o));
    }

    public ApiResponse finalizeRefund(String attemptId, Outcome o) {
        Repo.Attempt unlocked = repo.attempt(attemptId);
        Repo.Pi pi = repo.lockPiById(unlocked.paymentIntentId());
        Repo.Attempt a = repo.lockAttempt(attemptId);
        Repo.Refund r = repo.lockRefund(a.refundId());
        if (a.status().equals("pending")) {
            String cur = r.currency();
            switch (o) {
                case Approved ok -> {
                    repo.finishAttempt(attemptId, "approved", null);
                    jdbc.update("update refunds set status = 'succeeded', version = version + 1, updated_at = now() where id = ?", r.id());
                    ledger.post("refund_succeeded", "refund", r.id(), LedgerWriter.move(
                            accounts.platform(AccountKind.REFUNDS_IN_FLIGHT, cur),
                            accounts.platform(AccountKind.PROCESSOR_RECEIVABLE, cur), r.amount()));
                    events.emit(r.merchantId(), "refund.succeeded", Repo.view(repo.refund(r.merchantId(), r.id())));
                }
                case Declined d -> {
                    repo.finishAttempt(attemptId, "declined", d.code());
                    jdbc.update("update refunds set status = 'failed', failure_reason = ?, version = version + 1, updated_at = now() where id = ?",
                            d.code(), r.id());
                    repo.update(pi, "amount_refunded = amount_refunded - ?", r.amount());
                    ledger.post("refund_reversed", "refund", r.id(), LedgerWriter.move(
                            accounts.platform(AccountKind.REFUNDS_IN_FLIGHT, cur),
                            accounts.merchant(r.merchantId(), AccountKind.MERCHANT_AVAILABLE, cur), r.amount()));
                    events.emit(r.merchantId(), "refund.failed", Repo.view(repo.refund(r.merchantId(), r.id())));
                }
                default -> throw new IllegalArgumentException("cannot finalize with " + o);
            }
        }
        return ApiResponse.ok(Repo.view(repo.refund(r.merchantId(), r.id())));
    }

    // ================================================================== reconciliation

    /**
     * Settles one stale pending attempt (I6): ask the processor what happened; if it never saw
     * the request, send it again with the same key; then apply whatever the answer is.
     * Returns true if the attempt was finalized.
     */
    public boolean reconcile(String attemptId) {
        Repo.Attempt a = repo.attempt(attemptId);
        if (!a.status().equals("pending")) return false;
        Outcome o = processor.lookup(a.kind(), a.processorKey());
        if (o instanceof NotFound) {
            Repo.Pi pi = jdbc.queryForObject("select * from payment_intents where id = ?", Repo.PI, a.paymentIntentId());
            o = switch (a.kind()) {
                case "charge" -> processor.charge(a.processorKey(), a.amount(), pi.currency(), pi.paymentMethod(),
                        pi.captureMethod().equals("automatic"));
                case "capture" -> processor.capture(a.processorKey(), repo.chargeKey(pi.id()), a.amount());
                case "refund" -> processor.refund(a.processorKey(), repo.chargeKey(pi.id()), a.amount());
                default -> throw new IllegalStateException(a.kind());
            };
        }
        if (o instanceof Ambiguous || o instanceof NotFound) return false;
        final Outcome outcome = o;
        tx.runVoid(() -> {
            switch (a.kind()) {
                case "charge" -> finalizeCharge(attemptId, outcome);
                case "capture" -> finalizeCapture(attemptId, outcome);
                case "refund" -> finalizeRefund(attemptId, outcome);
                default -> throw new IllegalStateException(a.kind());
            }
        });
        metrics.counter("tally_reconciled", "kind", a.kind()).increment();
        return true;
    }

    public static ObjectNode balanceView(Accounts accounts, String merchantId, List<String> currencies) {
        ObjectNode n = tally.core.Json.object();
        n.put("object", "balance");
        var avail = n.putArray("available");
        var pend = n.putArray("pending");
        for (String c : currencies) {
            avail.addObject().put("amount", accounts.merchantBalance(merchantId, AccountKind.MERCHANT_AVAILABLE, c)).put("currency", c);
            pend.addObject().put("amount", accounts.merchantBalance(merchantId, AccountKind.MERCHANT_PENDING, c)).put("currency", c);
        }
        return n;
    }
}
