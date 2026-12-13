package tally;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tally.TestApp.Merchant;
import tally.TestApp.Resp;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** Many clients at once. Every test starts all threads behind one latch to maximise overlap. */
class ConcurrencyTest {
    static final TestApp app = TestApp.get();
    Merchant m;

    @BeforeEach
    void setUp() {
        m = app.merchant("concurrency");
        app.sim.faults().latencyMillis = 0;
    }

    @AfterEach
    void consistent() {
        app.sim.faults().latencyMillis = 0;
        assertEquals(List.of(), app.verify());
    }

    static <T> List<T> race(int n, Callable<T> task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<T>> fs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            fs.add(pool.submit(() -> {
                go.await();
                return task.call();
            }));
        }
        go.countDown();
        List<T> out = new ArrayList<>();
        for (Future<T> f : fs) out.add(f.get());
        pool.shutdown();
        return out;
    }

    static Map<Integer, Integer> statuses(List<Resp> rs) {
        Map<Integer, Integer> m = new HashMap<>();
        for (Resp r : rs) m.merge(r.status(), 1, Integer::sum);
        return m;
    }

    void fund(long times) {
        for (int i = 0; i < times; i++) {
            app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(),
                    Map.of("amount", 10_000, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true));
        }
        app.settle();
    }

    @Test
    void fiftyClientsOneKeyOneCharge() throws Exception {
        long before = app.sim.stats().getOrDefault("captured_usd", 0L);
        app.sim.faults().latencyMillis = 100;    // keep the winner busy while the others arrive
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("amount", 4_200, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true);
        List<Resp> rs = race(50, () -> app.post("/v1/payment_intents", m.key(), key, body));
        Map<Integer, Integer> st = statuses(rs);
        assertEquals(50, st.getOrDefault(200, 0) + st.getOrDefault(409, 0), st.toString());
        assertTrue(st.getOrDefault(200, 0) >= 1);
        Resp winner = rs.stream().filter(r -> r.status() == 200).findFirst().orElseThrow();
        rs.stream().filter(r -> r.status() == 200).forEach(r -> assertEquals(winner.body(), r.body()));
        assertEquals(1, app.jdbc.queryForObject("select count(*) from payment_intents where merchant_id = ?", Integer.class, m.id()));
        assertEquals(4_200, app.sim.stats().get("captured_usd") - before);
        assertEquals(winner.body(), app.post("/v1/payment_intents", m.key(), key, body).body());
    }

    @Test
    void concurrentRefundsNeverExceedTheCapture() throws Exception {
        fund(3);
        String pi = app.get("/v1/payment_intents?limit=1", m.key()).body().path("data").get(0).path("id").asText();
        List<Resp> rs = race(25, () -> app.post("/v1/refunds", m.key(), UUID.randomUUID().toString(),
                Map.of("payment_intent", pi, "amount", 1_000)));
        long ok = rs.stream().filter(r -> r.status() == 200 && r.str("status").equals("succeeded")).count();
        assertEquals(10, ok, statuses(rs).toString());
        rs.stream().filter(r -> r.status() != 200).forEach(r ->
                assertTrue(List.of("amount_too_large", "charge_already_refunded").contains(r.errorCode()), r.toString()));
        assertEquals(10_000, app.get("/v1/payment_intents/" + pi, m.key()).num("amount_refunded"));
        assertEquals(3 * 9_680 - 10_000, app.available(m, "usd"));
    }

    @Test
    void concurrentPayoutsNeverOverdraw() throws Exception {
        fund(1); // 9 680 available
        List<Resp> rs = race(30, () -> app.post("/v1/payouts", m.key(), UUID.randomUUID().toString(),
                Map.of("amount", 1_000, "currency", "usd")));
        assertEquals(9, rs.stream().filter(r -> r.status() == 200).count(), statuses(rs).toString());
        rs.stream().filter(r -> r.status() != 200).forEach(r -> assertEquals("balance_insufficient", r.errorCode(), r.toString()));
        assertEquals(680, app.available(m, "usd"));
    }

    @Test
    void opposingTransfersDoNotDeadlockAndConserveMoney() throws Exception {
        Merchant b = app.merchant("concurrency-b");
        fund(2);
        // give b something to send back
        app.post("/v1/transfers", m.key(), UUID.randomUUID().toString(), Map.of("amount", 9_000, "currency", "usd", "destination", b.id()));
        long total = app.available(m, "usd") + app.available(b, "usd");
        List<Resp> rs = race(40, () -> {
            boolean ab = Math.random() < 0.5;
            Merchant from = ab ? m : b;
            Merchant to = ab ? b : m;
            return app.post("/v1/transfers", from.key(), UUID.randomUUID().toString(),
                    Map.of("amount", 500, "currency", "usd", "destination", to.id()));
        });
        for (Resp r : rs) assertTrue(r.status() == 200 || "balance_insufficient".equals(r.errorCode()), r.toString());
        assertEquals(total, app.available(m, "usd") + app.available(b, "usd"));
    }

    /**
     * Regression (found by the mixed load test): the funds-release job ran a whole batch of
     * merchants in one transaction, taking account locks out of global order, and deadlocked
     * against transfers between the same merchants.
     */
    @Test
    void backgroundJobsRunAlongsideTransfersWithoutDeadlock() throws Exception {
        List<Merchant> ms = new ArrayList<>();
        for (int i = 0; i < 6; i++) ms.add(app.merchant("jobs-vs-transfers-" + i));
        for (Merchant x : ms) {
            app.post("/v1/payment_intents", x.key(), UUID.randomUUID().toString(),
                    Map.of("amount", 100_000, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true));
        }
        app.settle(); // everyone has an available balance
        for (int round = 0; round < 15; round++) {
            // newest merchant first: release order then runs against ascending account-id order
            for (Merchant x : ms.reversed()) {
                app.post("/v1/payment_intents", x.key(), UUID.randomUUID().toString(),
                        Map.of("amount", 1_000, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true));
            }
        }
        // 90 pending-funds rows across 6 merchants; release them while merchants transfer to each other
        java.util.concurrent.atomic.AtomicInteger job = new java.util.concurrent.atomic.AtomicInteger();
        List<Resp> rs = race(24, () -> {
            if (job.getAndIncrement() < 4) {
                while (app.jobs.releaseAvailableFunds() > 0) { /* drain */ }
                return new Resp(200, tally.core.Json.object());
            }
            Resp last = null;
            for (int i = 0; i < 10; i++) {
                Merchant from = ms.get((int) (Math.random() * ms.size()));
                Merchant to = ms.get((int) (Math.random() * ms.size()));
                if (from == to) continue;
                last = app.post("/v1/transfers", from.key(), UUID.randomUUID().toString(),
                        Map.of("amount", 10, "currency", "usd", "destination", to.id()));
                if (last.status() != 200) return last;
            }
            return last == null ? new Resp(200, tally.core.Json.object()) : last;
        });
        for (Resp r : rs) assertEquals(200, r.status(), r.toString());
        assertEquals(0, app.jdbc.queryForObject("select count(*) from pending_funds where released_at is null", Integer.class));
    }

    @Test
    void captureAndCancelRaceHasOneWinner() throws Exception {
        for (int round = 0; round < 10; round++) {
            Resp a = app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(), Map.of("amount", 1_000,
                    "currency", "usd", "payment_method", "pm_card_ok", "capture_method", "manual", "confirm", true));
            List<Resp> rs = race(2, new Callable<>() {
                final java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
                public Resp call() {
                    String op = n.getAndIncrement() == 0 ? "capture" : "cancel";
                    return app.post("/v1/payment_intents/" + a.id() + "/" + op, m.key(), UUID.randomUUID().toString(), null);
                }
            });
            String finalStatus = app.get("/v1/payment_intents/" + a.id(), m.key()).str("status");
            assertTrue(List.of("succeeded", "canceled").contains(finalStatus));
            long winners = rs.stream().filter(r -> r.status() == 200).count();
            assertEquals(1, winners, rs.toString());
            assertEquals(finalStatus, rs.stream().filter(r -> r.status() == 200).findFirst().orElseThrow().str("status"));
        }
    }
}
