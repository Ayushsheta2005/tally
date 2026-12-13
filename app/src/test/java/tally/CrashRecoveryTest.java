package tally;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tally.TestApp.Merchant;
import tally.TestApp.Resp;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;

/**
 * I5 and I6: the process can die at any phase boundary, and the processor can fail in any
 * way, without money being lost, created or moved twice.
 */
class CrashRecoveryTest {
    static final TestApp app = TestApp.get();
    Merchant m;

    @BeforeEach
    void setUp() {
        app.crash.disarmAll();
        var f = app.sim.faults();
        f.lostReplyRate = 0; f.timeoutRate = 0; f.error500Rate = 0; f.latencyMillis = 0; f.declineRate = 0;
        m = app.merchant("crash-test");
    }

    @AfterEach
    void tearDown() {
        app.crash.disarmAll();
        var f = app.sim.faults();
        f.lostReplyRate = 0; f.timeoutRate = 0; f.error500Rate = 0; f.latencyMillis = 0;
        app.jobs.reconcile();
        assertEquals(List.of(), app.verify());
        assertEquals(0, app.jdbc.queryForObject("select count(*) from processor_attempts where status = 'pending'", Integer.class));
    }

    static final Map<String, Object> PAY = Map.of("amount", 10_000, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true);

    long simCaptured() { return app.sim.stats().getOrDefault("captured_usd", 0L); }

    /** Simulates the dead request's lock timing out. */
    void expireLock(String key) {
        app.jdbc.update("update idempotency_keys set locked_at = now() - interval '1 hour' where key = ?", key);
    }

    long piCount() {
        return app.jdbc.queryForObject("select count(*) from payment_intents where merchant_id = ?", Long.class, m.id());
    }

    long events() {
        return app.jdbc.queryForObject("select count(*) from events where merchant_id = ?", Long.class, m.id());
    }

    @ParameterizedTest(name = "crash at {0}, then the client retries")
    @ValueSource(strings = {"created:before_commit", "created", "attempt_created:before_commit", "attempt_created", "finished:before_commit"})
    void paymentCrashThenRetry(String point) {
        long before = simCaptured();
        String key = UUID.randomUUID().toString();
        app.crash.arm("payment_intents.create:" + point);
        Resp crashed = app.post("/v1/payment_intents", m.key(), key, PAY);
        assertEquals(500, crashed.status(), crashed.toString());

        Resp early = app.post("/v1/payment_intents", m.key(), key, PAY);
        assertEquals(409, early.status(), "the dead request still holds the key");

        expireLock(key);
        Resp retry = app.post("/v1/payment_intents", m.key(), key, PAY);
        assertEquals(200, retry.status(), retry.toString());
        assertEquals("succeeded", retry.str("status"));
        assertEquals(1, piCount(), "exactly one payment intent");
        assertEquals(10_000, simCaptured() - before, "the card was charged exactly once");
        assertEquals(9_680, app.pending(m, "usd"));
        assertEquals(2, events(), "created + succeeded, no duplicates");
        assertEquals(retry.body(), app.post("/v1/payment_intents", m.key(), key, PAY).body(), "and now it replays");
    }

    @ParameterizedTest(name = "crash at {0}, the client never comes back")
    @ValueSource(strings = {"created", "attempt_created", "finished:before_commit"})
    void paymentCrashNoRetryReconcilerSettles(String point) {
        long before = simCaptured();
        app.crash.arm("payment_intents.create:" + point);
        app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(), PAY);
        app.jobs.reconcile();
        String status = app.jdbc.queryForObject("select status from payment_intents where merchant_id = ?", String.class, m.id());
        if (point.equals("created")) {
            assertEquals("requires_confirmation", status, "never reached the processor: nothing to settle");
            assertEquals(0, simCaptured() - before);
        } else {
            // attempt_created: the processor never saw it; the reconciler sends it with the same key.
            // finished:before_commit: the processor charged; the reconciler finds and books it.
            assertEquals("succeeded", status);
            assertEquals(10_000, simCaptured() - before);
            assertEquals(9_680, app.pending(m, "usd"));
        }
    }

    @ParameterizedTest(name = "refund crash at {0}, then retry")
    @ValueSource(strings = {"reserved:before_commit", "reserved", "finished:before_commit"})
    void refundCrashThenRetry(String point) {
        Resp p = app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(), PAY);
        app.settle();
        long refundedBefore = app.sim.stats().getOrDefault("refunded_usd", 0L);
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("payment_intent", p.id(), "amount", 3_000);
        app.crash.arm("refunds.create:" + point);
        assertEquals(500, app.post("/v1/refunds", m.key(), key, body).status());
        expireLock(key);
        Resp r = app.post("/v1/refunds", m.key(), key, body);
        assertEquals("succeeded", r.str("status"), r.toString());
        assertEquals(3_000, app.sim.stats().get("refunded_usd") - refundedBefore, "refunded exactly once");
        assertEquals(6_680, app.available(m, "usd"));
        assertEquals(1, app.jdbc.queryForObject("select count(*) from refunds where merchant_id = ?", Integer.class, m.id()));
    }

    // ---------------------------------------------------------------- ambiguous processor outcomes

    @ParameterizedTest(name = "processor fault {0}, client retries")
    @ValueSource(strings = {"lost_reply", "timeout", "error_500"})
    void ambiguousThenRetry(String fault) {
        long before = simCaptured();
        String key = UUID.randomUUID().toString();
        setFault(fault, 1.0);
        Resp r = app.post("/v1/payment_intents", m.key(), key, PAY);
        assertEquals(503, r.status(), r.toString());
        assertEquals("processor_unavailable", r.errorCode());
        assertEquals("processing", app.jdbc.queryForObject("select status from payment_intents where merchant_id = ?", String.class, m.id()));
        setFault(fault, 0);
        Resp retry = app.post("/v1/payment_intents", m.key(), key, PAY);
        assertEquals("succeeded", retry.str("status"), retry.toString());
        assertEquals(10_000, simCaptured() - before, "one charge, however many calls");
    }

    @ParameterizedTest(name = "processor fault {0}, reconciler settles")
    @ValueSource(strings = {"lost_reply", "timeout", "error_500"})
    void ambiguousThenReconcile(String fault) {
        long before = simCaptured();
        setFault(fault, 1.0);
        assertEquals(503, app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(), PAY).status());
        setFault(fault, 0);
        assertEquals(1, app.jobs.reconcile());
        assertEquals("succeeded", app.jdbc.queryForObject("select status from payment_intents where merchant_id = ?", String.class, m.id()));
        assertEquals(10_000, simCaptured() - before);
    }

    @Test
    void ambiguousDeclineIsSettledAsDeclined() {
        setFault("lost_reply", 1.0);
        Map<String, Object> body = Map.of("amount", 10_000, "currency", "usd", "payment_method", "pm_card_declined", "confirm", true);
        assertEquals(503, app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(), body).status());
        setFault("lost_reply", 0);
        app.jobs.reconcile();
        assertEquals("failed", app.jdbc.queryForObject("select status from payment_intents where merchant_id = ?", String.class, m.id()));
        assertEquals(0, app.pending(m, "usd"));
    }

    @Test
    void reconcilerAndRetryRaceToTheSameAnswer() throws Exception {
        long before = simCaptured();
        String key = UUID.randomUUID().toString();
        setFault("lost_reply", 1.0);
        app.post("/v1/payment_intents", m.key(), key, PAY);
        setFault("lost_reply", 0);
        app.sim.faults().latencyMillis = 200;
        CompletableFuture<Integer> rec = CompletableFuture.supplyAsync(app.jobs::reconcile);
        Resp retry = app.post("/v1/payment_intents", m.key(), key, PAY);
        rec.get();
        assertEquals("succeeded", retry.str("status"));
        assertEquals(10_000, simCaptured() - before);
        assertEquals(9_680, app.pending(m, "usd"), "booked once");
    }

    // ---------------------------------------------------------------- fencing

    @Test
    void aStalledRequestIsFencedOutWhenItsLockIsTakenOver() throws Exception {
        long before = simCaptured();
        String key = UUID.randomUUID().toString();
        app.sim.faults().latencyMillis = 700;
        CompletableFuture<Resp> slow = CompletableFuture.supplyAsync(() -> app.post("/v1/payment_intents", m.key(), key, PAY));
        Thread.sleep(300);                        // the slow request is now waiting on the processor
        expireLock(key);                          // ...long enough that its lock expires
        Resp takeover = app.post("/v1/payment_intents", m.key(), key, PAY);
        Resp stalled = slow.get();
        assertEquals(200, takeover.status(), takeover.toString());
        assertEquals(409, stalled.status(), "the stalled request may not commit: " + stalled);
        assertEquals("idempotency_key_taken_over", stalled.errorCode());
        assertEquals(10_000, simCaptured() - before);
        assertEquals(takeover.body(), app.post("/v1/payment_intents", m.key(), key, PAY).body(), "the winner's response is stored");
    }

    private void setFault(String fault, double rate) {
        var f = app.sim.faults();
        switch (fault) {
            case "lost_reply" -> f.lostReplyRate = rate;
            case "timeout" -> f.timeoutRate = rate;
            case "error_500" -> f.error500Rate = rate;
            default -> throw new IllegalArgumentException(fault);
        }
    }
}
