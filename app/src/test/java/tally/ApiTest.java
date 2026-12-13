package tally;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tally.TestApp.Merchant;
import tally.TestApp.Resp;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** The HTTP API against a real server, database and processor simulator. */
class ApiTest {
    static final TestApp app = TestApp.get();
    Merchant m;

    @BeforeEach
    void setUp() {
        app.sim.faults().declineRate = 0;
        m = app.merchant("api-test");
    }

    @AfterEach
    void ledgerStillConsistent() {
        assertEquals(List.of(), app.verify());
    }

    static String key() { return UUID.randomUUID().toString(); }

    Resp pay(Merchant who, long amount, String pm) {
        return app.post("/v1/payment_intents", who.key(), key(),
                Map.of("amount", amount, "currency", "usd", "payment_method", pm, "confirm", true));
    }

    // ---------------------------------------------------------------- payments

    @Test
    void automaticPaymentSucceedsAndBooksFee() {
        Resp r = pay(m, 10_000, "pm_card_ok");
        assertEquals(200, r.status(), r.toString());
        assertEquals("succeeded", r.str("status"));
        assertEquals(10_000, r.num("amount_captured"));
        assertEquals(320, r.num("fee"));
        assertEquals(9_680, app.pending(m, "usd"));
        app.settle();
        assertEquals(0, app.pending(m, "usd"));
        assertEquals(9_680, app.available(m, "usd"));
    }

    @Test
    void createThenConfirmSeparately() {
        Resp c = app.post("/v1/payment_intents", m.key(), key(), Map.of("amount", 2_000, "currency", "USD"));
        assertEquals(200, c.status());
        assertEquals("requires_confirmation", c.str("status"));
        assertEquals("usd", c.str("currency"));
        Resp f = app.post("/v1/payment_intents/" + c.id() + "/confirm", m.key(), key(), Map.of("payment_method", "pm_card_ok"));
        assertEquals("succeeded", f.str("status"), f.toString());
        Resp again = app.post("/v1/payment_intents/" + c.id() + "/confirm", m.key(), key(), Map.of("payment_method", "pm_card_ok"));
        assertEquals(400, again.status());
        assertEquals("payment_intent_unexpected_state", again.errorCode());
    }

    @Test
    void declinedCardReturns402AndFailsTheIntent() {
        Resp r = pay(m, 5_000, "pm_card_insufficient_funds");
        assertEquals(402, r.status());
        assertEquals("insufficient_funds", r.errorCode());
        String id = r.body().path("error").path("payment_intent").path("id").asText();
        Resp g = app.get("/v1/payment_intents/" + id, m.key());
        assertEquals("failed", g.str("status"));
        assertEquals("insufficient_funds", g.body().path("last_payment_error").path("code").asText());
        assertEquals(0, app.pending(m, "usd"));
    }

    @Test
    void manualCaptureCanCaptureLess() {
        Resp a = app.post("/v1/payment_intents", m.key(), key(),
                Map.of("amount", 10_000, "currency", "usd", "payment_method", "pm_card_ok", "capture_method", "manual", "confirm", true));
        assertEquals("requires_capture", a.str("status"), a.toString());
        assertEquals(0, app.pending(m, "usd"));
        Resp over = app.post("/v1/payment_intents/" + a.id() + "/capture", m.key(), key(), Map.of("amount_to_capture", 10_001));
        assertEquals(400, over.status());
        assertEquals("amount_too_small", app.post("/v1/payment_intents/" + a.id() + "/capture", m.key(), key(),
                Map.of("amount_to_capture", 49)).errorCode());
        Resp c = app.post("/v1/payment_intents/" + a.id() + "/capture", m.key(), key(), Map.of("amount_to_capture", 6_000));
        assertEquals("succeeded", c.str("status"), c.toString());
        assertEquals(6_000, c.num("amount_captured"));
        assertEquals(6_000 - 204, app.pending(m, "usd"));   // fee: 174 + 30
    }

    @Test
    void cancelOnlyFromCancelableStates() {
        Resp a = app.post("/v1/payment_intents", m.key(), key(),
                Map.of("amount", 1_000, "currency", "usd", "payment_method", "pm_card_ok", "capture_method", "manual", "confirm", true));
        Resp c = app.post("/v1/payment_intents/" + a.id() + "/cancel", m.key(), key(), null);
        assertEquals("canceled", c.str("status"), c.toString());
        Resp cap = app.post("/v1/payment_intents/" + a.id() + "/capture", m.key(), key(), null);
        assertEquals(400, cap.status());
        Resp done = pay(m, 1_000, "pm_card_ok");
        Resp bad = app.post("/v1/payment_intents/" + done.id() + "/cancel", m.key(), key(), null);
        assertEquals(400, bad.status());
    }

    @Test
    void validationErrors() {
        assertEquals("parameter_missing", app.post("/v1/payment_intents", m.key(), key(), Map.of("currency", "usd")).errorCode());
        assertEquals("amount_too_small", app.post("/v1/payment_intents", m.key(), key(), Map.of("amount", 49, "currency", "usd")).errorCode());
        assertEquals("parameter_invalid_integer", app.post("/v1/payment_intents", m.key(), key(), Map.of("amount", 10.5, "currency", "usd")).errorCode());
        assertEquals("parameter_invalid_integer", app.post("/v1/payment_intents", m.key(), key(), Map.of("amount", -5, "currency", "usd")).errorCode());
        assertEquals("amount_too_large", app.post("/v1/payment_intents", m.key(), key(),
                Map.of("amount", 40_000_000_000_000_000L, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true)).errorCode());
        assertEquals("currency_unsupported", app.post("/v1/payment_intents", m.key(), key(), Map.of("amount", 500, "currency", "xyz")).errorCode());
        assertEquals("invalid_json", app.post("/v1/payment_intents", m.key(), key(), "{not json").errorCode());
        Map<String, Object> meta = new HashMap<>();
        for (int i = 0; i < 21; i++) meta.put("k" + i, "v");
        assertEquals("metadata_invalid", app.post("/v1/payment_intents", m.key(), key(),
                Map.of("amount", 500, "currency", "usd", "metadata", meta)).errorCode());
    }

    // ---------------------------------------------------------------- auth & isolation

    @Test
    void authErrors() {
        assertEquals(401, app.get("/v1/balance", null).status());
        assertEquals(401, app.get("/v1/balance", "tk_nope").status());
        assertEquals(403, app.get("/v1/admin/ledger/verify", m.key()).status());
        assertEquals(403, app.post("/v1/payment_intents", TestApp.ADMIN_KEY, key(), Map.of("amount", 500, "currency", "usd")).status());
    }

    @Test
    void merchantsCannotSeeEachOther() {
        Merchant other = app.merchant("other");
        Resp p = pay(m, 1_000, "pm_card_ok");
        assertEquals(404, app.get("/v1/payment_intents/" + p.id(), other.key()).status());
        assertEquals(404, app.post("/v1/refunds", other.key(), key(), Map.of("payment_intent", p.id())).status());
        assertEquals(404, app.post("/v1/payment_intents/" + p.id() + "/cancel", other.key(), key(), null).status());
        assertEquals(0, app.get("/v1/payment_intents", other.key()).body().path("data").size());
    }

    // ---------------------------------------------------------------- idempotency

    @Test
    void sameKeySameBodyReplaysExactly() {
        String k = key();
        Map<String, Object> body = Map.of("amount", 1_234, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true);
        Resp a = app.post("/v1/payment_intents", m.key(), k, body);
        Resp b = app.post("/v1/payment_intents", m.key(), k, body);
        assertEquals(a.status(), b.status());
        assertEquals(a.body(), b.body());
        assertEquals(1, app.get("/v1/payment_intents", m.key()).body().path("data").size());
    }

    @Test
    void sameKeyDifferentBodyIs422() {
        String k = key();
        app.post("/v1/payment_intents", m.key(), k, Map.of("amount", 1_000, "currency", "usd"));
        Resp b = app.post("/v1/payment_intents", m.key(), k, Map.of("amount", 1_001, "currency", "usd"));
        assertEquals(422, b.status());
        assertEquals("idempotency_key_in_use", b.errorCode());
    }

    @Test
    void sameKeyOnAnotherEndpointIs422() {
        String k = key();
        Resp p = app.post("/v1/payment_intents", m.key(), k, Map.of("amount", 1_000, "currency", "usd"));
        assertEquals(422, app.post("/v1/payment_intents/" + p.id() + "/cancel", m.key(), k, Map.of("amount", 1_000, "currency", "usd")).status());
    }

    @Test
    void keysAreScopedToTheApiKey() {
        Merchant other = app.merchant("other");
        String k = key();
        Resp a = app.post("/v1/payment_intents", m.key(), k, Map.of("amount", 1_000, "currency", "usd"));
        Resp b = app.post("/v1/payment_intents", other.key(), k, Map.of("amount", 1_000, "currency", "usd"));
        assertEquals(200, b.status());
        assertNotEquals(a.id(), b.id());
    }

    @Test
    void validationErrorsAreStoredButConflictsAreNot() {
        String k = key();
        Resp a = app.post("/v1/payment_intents", m.key(), k, Map.of("amount", 10, "currency", "usd"));
        assertEquals(400, a.status());
        Resp b = app.post("/v1/payment_intents", m.key(), k, Map.of("amount", 10, "currency", "usd"));
        assertEquals(a.body(), b.body(), "a real outcome is replayed");
        Integer stored = app.jdbc.queryForObject("select count(*) from idempotency_keys where key = ? and response_code = 400", Integer.class, k);
        assertEquals(1, stored);
    }

    @Test
    void declineIsStoredAndReplayed() {
        String k = key();
        Map<String, Object> body = Map.of("amount", 1_000, "currency", "usd", "payment_method", "pm_card_declined", "confirm", true);
        Resp a = app.post("/v1/payment_intents", m.key(), k, body);
        Resp b = app.post("/v1/payment_intents", m.key(), k, body);
        assertEquals(402, b.status());
        assertEquals(a.body(), b.body());
    }

    // ---------------------------------------------------------------- refunds

    @Test
    void partialRefundsUpToTheCapturedAmount() {
        Resp p = pay(m, 10_000, "pm_card_ok");
        pay(m, 10_000, "pm_card_ok"); // a second payment, so the balance covers a full refund of the first
        app.settle();
        Resp r1 = app.post("/v1/refunds", m.key(), key(), Map.of("payment_intent", p.id(), "amount", 4_000));
        assertEquals("succeeded", r1.str("status"), r1.toString());
        Resp tooMuch = app.post("/v1/refunds", m.key(), key(), Map.of("payment_intent", p.id(), "amount", 6_001));
        assertEquals("amount_too_large", tooMuch.errorCode());
        Resp rest = app.post("/v1/refunds", m.key(), key(), Map.of("payment_intent", p.id()));
        assertEquals(6_000, rest.num("amount"), rest.toString());
        assertEquals("charge_already_refunded", app.post("/v1/refunds", m.key(), key(), Map.of("payment_intent", p.id())).errorCode());
        assertEquals(10_000, app.get("/v1/payment_intents/" + p.id(), m.key()).num("amount_refunded"));
        assertEquals(2 * 9_680 - 10_000, app.available(m, "usd"), "the fee is not returned on refund");
    }

    @Test
    void refundNeedsAvailableBalance() {
        Resp p = pay(m, 10_000, "pm_card_ok");
        // funds still pending: nothing available to refund from
        Resp r = app.post("/v1/refunds", m.key(), key(), Map.of("payment_intent", p.id(), "amount", 100));
        assertEquals(400, r.status());
        assertEquals("balance_insufficient", r.errorCode());
        assertEquals(0, app.get("/v1/payment_intents/" + p.id(), m.key()).num("amount_refunded"), "rolled back");
    }

    @Test
    void refundOfUncapturedPaymentIsRejected() {
        Resp p = pay(m, 1_000, "pm_card_declined");
        String id = p.body().path("error").path("payment_intent").path("id").asText();
        assertEquals("payment_intent_unexpected_state", app.post("/v1/refunds", m.key(), key(), Map.of("payment_intent", id)).errorCode());
    }

    // ---------------------------------------------------------------- transfers & payouts

    @Test
    void transfersMoveAvailableFunds() {
        Merchant b = app.merchant("dest");
        pay(m, 10_000, "pm_card_ok");
        app.settle();
        Resp t = app.post("/v1/transfers", m.key(), key(), Map.of("amount", 3_000, "currency", "usd", "destination", b.id()));
        assertEquals(200, t.status(), t.toString());
        assertEquals(6_680, app.available(m, "usd"));
        assertEquals(3_000, app.available(b, "usd"));
        assertEquals(200, app.get("/v1/transfers/" + t.id(), b.key()).status(), "destination can read it");
        Resp over = app.post("/v1/transfers", m.key(), key(), Map.of("amount", 6_681, "currency", "usd", "destination", b.id()));
        assertEquals("balance_insufficient", over.errorCode());
        assertEquals("transfer_to_self", app.post("/v1/transfers", m.key(), key(),
                Map.of("amount", 1, "currency", "usd", "destination", m.id())).errorCode());
        assertEquals(404, app.post("/v1/transfers", m.key(), key(),
                Map.of("amount", 1, "currency", "usd", "destination", "mer_nope")).status());
    }

    @Test
    void payoutsPayOrFailAndReverse() {
        pay(m, 10_000, "pm_card_ok");
        app.settle();
        Resp ok = app.post("/v1/payouts", m.key(), key(), Map.of("amount", 1_000, "currency", "usd"));
        Resp bad = app.post("/v1/payouts", m.key(), key(), Map.of("amount", 2_000, "currency", "usd", "destination", "bank_fail"));
        assertEquals("in_transit", ok.str("status"));
        assertEquals(9_680 - 3_000, app.available(m, "usd"));
        app.settle();
        assertEquals("paid", app.get("/v1/payouts/" + ok.id(), m.key()).str("status"));
        assertEquals("failed", app.get("/v1/payouts/" + bad.id(), m.key()).str("status"));
        assertEquals(9_680 - 1_000, app.available(m, "usd"), "failed payout returned");
        assertEquals("balance_insufficient", app.post("/v1/payouts", m.key(), key(),
                Map.of("amount", 9_000, "currency", "usd")).errorCode());
    }

    // ---------------------------------------------------------------- lists & events

    @Test
    void cursorPaginationWalksEveryRowOnce() {
        for (int i = 0; i < 7; i++) app.post("/v1/payment_intents", m.key(), key(), Map.of("amount", 100 + i, "currency", "usd"));
        Resp p1 = app.get("/v1/payment_intents?limit=3", m.key());
        assertTrue(p1.body().path("has_more").asBoolean());
        String last = p1.body().path("data").get(2).path("id").asText();
        Resp p2 = app.get("/v1/payment_intents?limit=3&starting_after=" + last, m.key());
        String last2 = p2.body().path("data").get(2).path("id").asText();
        Resp p3 = app.get("/v1/payment_intents?limit=3&starting_after=" + last2, m.key());
        assertEquals(1, p3.body().path("data").size());
        assertFalse(p3.body().path("has_more").asBoolean());
        java.util.Set<Long> amounts = new java.util.HashSet<>();
        for (Resp p : List.of(p1, p2, p3)) p.body().path("data").forEach(n -> amounts.add(n.path("amount").asLong()));
        assertEquals(7, amounts.size());
        Resp back = app.get("/v1/payment_intents?limit=3&ending_before=" + p2.body().path("data").get(0).path("id").asText(), m.key());
        assertEquals(p1.body().path("data"), back.body().path("data"));
        assertEquals(400, app.get("/v1/payment_intents?limit=101", m.key()).status());
    }

    @Test
    void eventsAreWrittenWithTheStateChange() {
        pay(m, 1_000, "pm_card_ok");
        Resp ev = app.get("/v1/events?limit=10", m.key());
        List<String> types = new java.util.ArrayList<>();
        ev.body().path("data").forEach(e -> types.add(e.path("type").asText()));
        assertEquals(List.of("payment_intent.succeeded", "payment_intent.created"), types);
        String id = ev.body().path("data").get(0).path("id").asText();
        assertEquals("payment_intent", app.get("/v1/events/" + id, m.key()).body().path("data").path("object").path("object").asText());
    }

    @Test
    void responsesCarryVersionAndRequestId() {
        Resp bad = app.call("GET", "/v1/balance", m.key(), null, null);
        assertEquals(200, bad.status());
        // unknown version is rejected
        var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(app.baseUrl + "/v1/balance"))
                .header("Authorization", "Bearer " + m.key()).header("Tally-Version", "1999-01-01").GET().build();
        try {
            var res = java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            assertEquals(400, res.statusCode());
            assertTrue(res.headers().firstValue("Request-Id").orElse("").startsWith("req_"));
            assertEquals("2026-12-01", res.headers().firstValue("Tally-Version").orElse(""));
        } catch (Exception e) {
            fail(e);
        }
    }
}
