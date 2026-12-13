package tally;

import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.lifecycle.AfterProperty;
import tally.TestApp.Merchant;
import tally.TestApp.Resp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Random sequences of API calls, with the processor randomly dropping replies or failing,
 * and clients randomly retrying earlier requests. After every sequence:
 *
 * <ul>
 *   <li>the ledger verifier finds nothing wrong (I3, I4, I9);</li>
 *   <li>nothing is left in flight once the reconciler has run (I6);</li>
 *   <li>each merchant's balance equals what an independent model computes from the business
 *       objects (payments, refunds, transfers, payouts), not from the ledger;</li>
 *   <li>the processor's own totals equal Tally's (money was charged and refunded exactly once);</li>
 *   <li>every retried request got the same answer as the first time (I1).</li>
 * </ul>
 */
class LedgerPropertyTest {
    static final TestApp app = TestApp.get();
    static final List<String> CURRENCIES = List.of("usd", "eur");

    sealed interface Op permits Pay, Capture, Cancel, Refund, Transfer, Payout, Settle, Faults, Retry {}
    record Pay(int merchant, long amount, String card, boolean manual, String currency) implements Op {}
    record Capture(int pi, int percent) implements Op {}
    record Cancel(int pi) implements Op {}
    record Refund(int pi, Long amount) implements Op {}
    record Transfer(int from, long amount, String currency) implements Op {}
    record Payout(int merchant, long amount, boolean failing, String currency) implements Op {}
    record Settle() implements Op {}
    record Faults(double lostReply, double error500) implements Op {}
    record Retry(int request) implements Op {}

    record Sent(String path, String key, Map<String, Object> body, Resp first) {}

    @Provide
    Arbitrary<List<Op>> ops() {
        Arbitrary<Integer> who = Arbitraries.integers().between(0, 1);
        Arbitrary<Integer> idx = Arbitraries.integers().between(0, 30);
        Arbitrary<String> cur = Arbitraries.of(CURRENCIES);
        Arbitrary<Op> pay = Combinators.combine(who, Arbitraries.longs().between(50, 20_000),
                Arbitraries.frequency(net.jqwik.api.Tuple.of(8, "pm_card_ok"), net.jqwik.api.Tuple.of(1, "pm_card_declined"),
                        net.jqwik.api.Tuple.of(1, "pm_card_insufficient_funds")),
                Arbitraries.of(true, false, false), cur).as(Pay::new);
        Arbitrary<Op> capture = Combinators.combine(idx, Arbitraries.integers().between(1, 100)).as(Capture::new);
        Arbitrary<Op> cancel = idx.map(Cancel::new);
        Arbitrary<Op> refund = Combinators.combine(idx, Arbitraries.longs().between(1, 8_000).injectNull(0.3)).as(Refund::new);
        Arbitrary<Op> transfer = Combinators.combine(who, Arbitraries.longs().between(1, 8_000), cur).as(Transfer::new);
        Arbitrary<Op> payout = Combinators.combine(who, Arbitraries.longs().between(1, 8_000), Arbitraries.of(false, false, true), cur)
                .as(Payout::new);
        Arbitrary<Op> settle = Arbitraries.just(new Settle());
        Arbitrary<Op> faults = Combinators.combine(Arbitraries.of(0.0, 0.0, 0.3, 1.0), Arbitraries.of(0.0, 0.0, 0.3)).as(Faults::new);
        Arbitrary<Op> retry = idx.map(Retry::new);
        Arbitrary<Op> op = Arbitraries.frequencyOf(
                net.jqwik.api.Tuple.of(10, pay), net.jqwik.api.Tuple.of(3, capture), net.jqwik.api.Tuple.of(2, cancel),
                net.jqwik.api.Tuple.of(5, refund), net.jqwik.api.Tuple.of(3, transfer), net.jqwik.api.Tuple.of(3, payout),
                net.jqwik.api.Tuple.of(3, settle), net.jqwik.api.Tuple.of(2, faults), net.jqwik.api.Tuple.of(4, retry));
        return op.list().ofMinSize(5).ofMaxSize(40);
    }

    @AfterProperty
    void faultsOff() {
        var f = app.sim.faults();
        f.lostReplyRate = 0;
        f.error500Rate = 0;
        f.declineRate = 0;
    }

    @Property
    void ledgerMatchesTheModelUnderFaultsAndRetries(@ForAll("ops") List<Op> ops) {
        Merchant[] ms = {app.merchant("prop-a"), app.merchant("prop-b")};
        List<String> pis = new ArrayList<>();
        List<Sent> sent = new ArrayList<>();

        for (Op op : ops) {
            switch (op) {
                case Pay p -> {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("amount", p.amount());
                    body.put("currency", p.currency());
                    body.put("payment_method", p.card());
                    body.put("confirm", true);
                    if (p.manual()) body.put("capture_method", "manual");
                    Resp r = send(sent, ms[p.merchant()], "/v1/payment_intents", body);
                    String id = r.status() == 200 ? r.id() : r.body().path("error").path("payment_intent").path("id").asText(null);
                    if (id == null) {
                        // 503: the intent exists but we don't know its id from the response
                        id = app.jdbc.queryForObject("select id from payment_intents where merchant_id = ? order by created_at desc limit 1",
                                String.class, ms[p.merchant()].id());
                    }
                    pis.add(ms[p.merchant()].key() + "|" + id);
                }
                case Capture c -> {
                    if (pis.isEmpty()) continue;
                    String[] pi = pis.get(c.pi() % pis.size()).split("\\|");
                    long amount = app.jdbc.queryForObject("select amount from payment_intents where id = ?", Long.class, pi[1]);
                    long cap = Math.max(1, amount * c.percent() / 100);
                    send(sent, key(ms, pi[0]), "/v1/payment_intents/" + pi[1] + "/capture", Map.of("amount_to_capture", cap));
                }
                case Cancel c -> {
                    if (pis.isEmpty()) continue;
                    String[] pi = pis.get(c.pi() % pis.size()).split("\\|");
                    send(sent, key(ms, pi[0]), "/v1/payment_intents/" + pi[1] + "/cancel", Map.of());
                }
                case Refund r -> {
                    if (pis.isEmpty()) continue;
                    String[] pi = pis.get(r.pi() % pis.size()).split("\\|");
                    Map<String, Object> body = new HashMap<>();
                    body.put("payment_intent", pi[1]);
                    if (r.amount() != null) body.put("amount", r.amount());
                    send(sent, key(ms, pi[0]), "/v1/refunds", body);
                }
                case Transfer t -> send(sent, ms[t.from()], "/v1/transfers",
                        Map.of("amount", t.amount(), "currency", t.currency(), "destination", ms[1 - t.from()].id()));
                case Payout p -> send(sent, ms[p.merchant()], "/v1/payouts", p.failing()
                        ? Map.of("amount", p.amount(), "currency", p.currency(), "destination", "bank_fail")
                        : Map.of("amount", p.amount(), "currency", p.currency()));
                case Settle s -> app.settle();
                case Faults f -> {
                    app.sim.faults().lostReplyRate = f.lostReply();
                    app.sim.faults().error500Rate = f.error500();
                }
                case Retry r -> {
                    if (sent.isEmpty()) continue;
                    int i = r.request() % sent.size();
                    Sent s = sent.get(i);
                    Resp again = app.post(s.path(), keyOf(ms, s), s.key(), s.body());
                    if (stored(s.first().status())) {
                        assertEquals(s.first().status(), again.status(), "retry of " + s);
                        assertEquals(s.first().body(), again.body(), "retry of " + s);
                    } else {
                        sent.set(i, new Sent(s.path(), s.key(), s.body(), again)); // a later retry must match this one
                    }
                }
            }
        }

        // Quiesce: processor healthy, reconcile what's in flight, release funds, finish payouts.
        faultsOff();
        app.jobs.reconcile();
        app.settle();

        assertEquals(List.of(), app.verify(), "ledger verifier");
        assertEquals(0, app.jdbc.queryForObject("select count(*) from processor_attempts where status = 'pending'", Integer.class));
        assertEquals(0, app.jdbc.queryForObject("select count(*) from payment_intents where status = 'processing'", Integer.class));
        for (Merchant m : ms) {
            for (String cur : CURRENCIES) {
                long model = modelBalance(m.id(), cur);
                assertEquals(0, app.pending(m, cur), "all funds released");
                assertEquals(model, app.available(m, cur), "balance of " + m.id() + " in " + cur);
                assertTrue(app.available(m, cur) >= 0);
            }
        }
        for (String cur : CURRENCIES) {
            Map<String, Long> stats = app.sim.stats();
            assertEquals(dbSum("select coalesce(sum(amount_captured), 0) from payment_intents where currency = ?", cur),
                    stats.getOrDefault("captured_" + cur, 0L), "processor captured total in " + cur);
            assertEquals(dbSum("select coalesce(sum(amount), 0) from refunds where status = 'succeeded' and currency = ?", cur),
                    stats.getOrDefault("refunded_" + cur, 0L), "processor refunded total in " + cur);
        }
    }

    /** Statuses that are a final, stored outcome of a request and must replay identically. */
    static boolean stored(int status) {
        return Set.of(200, 400, 402, 404, 422).contains(status);
    }

    static Resp send(List<Sent> sent, Merchant m, String path, Map<String, Object> body) {
        String key = UUID.randomUUID().toString();
        Resp r = app.post(path, m.key(), key, body);
        assertTrue(Set.of(200, 400, 402, 404, 503).contains(r.status()), "unexpected " + r + " for " + path + " " + body);
        sent.add(new Sent(path, key, body, r));
        return r;
    }

    static Merchant key(Merchant[] ms, String apiKey) {
        return ms[0].key().equals(apiKey) ? ms[0] : ms[1];
    }

    /** Which merchant sent a request: payment intent paths carry it in our bookkeeping, others we try both. */
    static String keyOf(Merchant[] ms, Sent s) {
        // The idempotency key is unique per merchant API key, so look up who owns it.
        String apiKeyId = app.jdbc.queryForObject("select api_key_id from idempotency_keys where key = ?", String.class, s.key());
        String merchant = app.jdbc.queryForObject("select merchant_id from api_keys where id = ?", String.class, apiKeyId);
        return ms[0].id().equals(merchant) ? ms[0].key() : ms[1].key();
    }

    long dbSum(String sql, String cur) {
        return app.jdbc.queryForObject(sql, Long.class, cur);
    }

    /** A merchant's balance computed from business objects only, never from the ledger. */
    long modelBalance(String merchant, String cur) {
        long captured = app.jdbc.queryForObject(
                "select coalesce(sum(amount_captured - fee), 0) from payment_intents where merchant_id = ? and currency = ?",
                Long.class, merchant, cur);
        long refunded = app.jdbc.queryForObject(
                "select coalesce(sum(amount), 0) from refunds where merchant_id = ? and currency = ? and status <> 'failed'",
                Long.class, merchant, cur);
        long out = app.jdbc.queryForObject("select coalesce(sum(amount), 0) from transfers where merchant_id = ? and currency = ?",
                Long.class, merchant, cur);
        long in = app.jdbc.queryForObject("select coalesce(sum(amount), 0) from transfers where destination_merchant = ? and currency = ?",
                Long.class, merchant, cur);
        long paidOut = app.jdbc.queryForObject(
                "select coalesce(sum(amount), 0) from payouts where merchant_id = ? and currency = ? and status <> 'failed'",
                Long.class, merchant, cur);
        return captured - refunded + in - out - paidOut;
    }
}
