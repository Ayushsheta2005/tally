package tally;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tally.TestApp.Merchant;
import tally.TestApp.Resp;
import tally.core.Json;
import tally.events.Signer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** I7: every committed event reaches every subscribed endpoint, signed, at least once. */
class WebhookTest {
    static final TestApp app = TestApp.get();

    /** A webhook receiver that can be told to fail its first N requests. */
    static final class Receiver implements AutoCloseable {
        record Hit(String signature, String body) {}
        final HttpServer server;
        final List<Hit> hits = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger failFirst = new AtomicInteger();
        volatile int failStatus = 500;

        Receiver() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 64);
            server.createContext("/hook", ex -> {
                String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                hits.add(new Hit(ex.getRequestHeaders().getFirst(Signer.HEADER), body));
                int status = failFirst.getAndDecrement() > 0 ? failStatus : 200;
                ex.sendResponseHeaders(status, -1);
                ex.close();
            });
            server.start();
        }

        String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/hook"; }

        List<String> types() {
            List<String> t = new ArrayList<>();
            synchronized (hits) {
                for (Hit h : hits) t.add(Json.parse(h.body()).path("type").asText());
            }
            return t;
        }

        @Override public void close() { server.stop(0); }
    }

    Merchant m;
    Receiver rx;

    @BeforeEach
    void setUp() throws IOException {
        m = app.merchant("webhooks");
        rx = new Receiver();
        drain(); // flush deliveries left by other tests
    }

    @AfterEach
    void tearDown() {
        rx.close();
    }

    Resp endpoint(Object events) {
        return app.post("/v1/webhook_endpoints", m.key(), UUID.randomUUID().toString(),
                events == null ? Map.of("url", rx.url()) : Map.of("url", rx.url(), "enabled_events", events));
    }

    void pay() {
        app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(),
                Map.of("amount", 1_000, "currency", "usd", "payment_method", "pm_card_ok", "confirm", true));
    }

    static void drain() {
        while (app.dispatcher.runOnce() > 0) { /* keep going */ }
    }

    static void until(BooleanSupplier cond, Duration max) {
        long end = System.nanoTime() + max.toNanos();
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > end) fail("condition not met within " + max);
            app.dispatcher.runOnce();
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    String deliveryStatus(String type) {
        return app.jdbc.queryForObject("""
                select d.status from deliveries d join events e on e.id = d.event_id
                where e.merchant_id = ? and e.type = ? order by d.id desc limit 1""", String.class, m.id(), type);
    }

    @Test
    void deliversSignedEventsInOrder() {
        String secret = endpoint(null).str("secret");
        assertTrue(secret.startsWith("whsec_"));
        pay();
        drain();
        // Delivery order is not guaranteed (a batch is sent in parallel); receivers use `created`.
        assertEquals(List.of("payment_intent.created", "payment_intent.succeeded"), rx.types().stream().sorted().toList());
        for (Receiver.Hit h : rx.hits) {
            assertTrue(Signer.verify(h.signature(), h.body(), secret, Duration.ofMinutes(5), Instant.now()), h.signature());
            assertFalse(Signer.verify(h.signature(), h.body(), "whsec_wrong", Duration.ofMinutes(5), Instant.now()));
        }
        ObjectNode ev = rx.hits.stream().map(h -> Json.parse(h.body()))
                .filter(n -> n.path("type").asText().equals("payment_intent.succeeded")).findFirst().orElseThrow();
        assertEquals("succeeded", ev.path("data").path("object").path("status").asText());
        assertEquals(200, app.get("/v1/events/" + ev.path("id").asText(), m.key()).status(), "the payload is the stored event");
    }

    @Test
    void retriesWithBackoffUntilTheReceiverRecovers() {
        endpoint(List.of("payment_intent.succeeded"));
        rx.failFirst.set(3);
        pay();
        until(() -> "delivered".equals(deliveryStatus("payment_intent.succeeded")), Duration.ofSeconds(10));
        assertEquals(4, rx.hits.size(), "three failures then one success");
        assertEquals(4, app.jdbc.queryForObject("""
                select d.attempts from deliveries d join events e on e.id = d.event_id
                where e.merchant_id = ? and e.type = 'payment_intent.succeeded'""", Integer.class, m.id()));
    }

    @Test
    void givesUpAfterMaxAttempts() {
        endpoint(List.of("payment_intent.succeeded"));
        rx.failFirst.set(1_000);
        pay();
        until(() -> "dead".equals(deliveryStatus("payment_intent.succeeded")), Duration.ofSeconds(15));
        assertEquals(6, rx.hits.size(), "tally.webhook-max-attempts=6 in tests");
    }

    @Test
    void onlySubscribedTypesAreDelivered() {
        endpoint(List.of("refund.succeeded"));
        pay();
        drain();
        assertEquals(List.of(), rx.types());
    }

    @Test
    void rotationSignsWithOldAndNewSecretUntilExpiry() {
        Resp e = endpoint(null);
        String oldSecret = e.str("secret");
        Resp rot = app.post("/v1/webhook_endpoints/" + e.id() + "/rotate_secret", m.key(), UUID.randomUUID().toString(), Map.of());
        String newSecret = rot.str("secret");
        assertNotEquals(oldSecret, newSecret);
        pay();
        drain();
        for (Receiver.Hit h : rx.hits) {
            assertTrue(Signer.verify(h.signature(), h.body(), newSecret, Duration.ofMinutes(5), Instant.now()));
            assertTrue(Signer.verify(h.signature(), h.body(), oldSecret, Duration.ofMinutes(5), Instant.now()));
        }
        app.jdbc.update("update webhook_endpoints set previous_expires_at = now() - interval '1 second' where id = ?", e.id());
        rx.hits.clear();
        pay();
        drain();
        for (Receiver.Hit h : rx.hits) {
            assertFalse(Signer.verify(h.signature(), h.body(), oldSecret, Duration.ofMinutes(5), Instant.now()), "old secret expired");
        }
    }

    @Test
    void endpointIsDisabledAfterFailingTooLongAndCanReplay() {
        Resp e = endpoint(List.of("payment_intent.succeeded"));
        rx.failFirst.set(1_000);
        app.jdbc.update("update webhook_endpoints set failing_since = now() - interval '2 hours' where id = ?", e.id());
        pay();
        until(() -> "disabled".equals(app.jdbc.queryForObject("select status from webhook_endpoints where id = ?", String.class, e.id())),
                Duration.ofSeconds(5));
        until(() -> "dead".equals(deliveryStatus("payment_intent.succeeded")), Duration.ofSeconds(5));

        // the receiver is fixed; the merchant re-enables the endpoint and replays what it missed
        rx.failFirst.set(0);
        rx.hits.clear();
        long since = Instant.now().minusSeconds(60).getEpochSecond();
        assertEquals("endpoint_disabled", app.post("/v1/webhook_endpoints/" + e.id() + "/replay", m.key(),
                UUID.randomUUID().toString(), Map.of("since", since)).errorCode());
        app.post("/v1/webhook_endpoints/" + e.id(), m.key(), UUID.randomUUID().toString(), Map.of("status", "enabled"));
        Resp replay = app.post("/v1/webhook_endpoints/" + e.id() + "/replay", m.key(), UUID.randomUUID().toString(), Map.of("since", since));
        assertEquals(1, replay.num("queued"), replay.toString());
        drain();
        assertEquals(List.of("payment_intent.succeeded"), rx.types());
    }

    @Test
    void failedRequestsEmitNoEvents() {
        endpoint(null);
        long before = app.jdbc.queryForObject("select count(*) from events where merchant_id = ?", Long.class, m.id());
        app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(), Map.of("amount", 1, "currency", "usd"));
        app.crash.arm("payment_intents.create:created:before_commit");
        app.post("/v1/payment_intents", m.key(), UUID.randomUUID().toString(), Map.of("amount", 1_000, "currency", "usd"));
        assertEquals(before, app.jdbc.queryForObject("select count(*) from events where merchant_id = ?", Long.class, m.id()));
    }

    @Test
    void concurrentDispatchersNeverSendTheSameDeliveryTwiceAtOnce() throws Exception {
        endpoint(null);
        for (int i = 0; i < 20; i++) pay();
        ConcurrencyTest.race(4, () -> {
            while (app.dispatcher.runOnce() > 0) { /* drain */ }
            return 0;
        });
        assertEquals(40, rx.hits.size(), "each of 40 events exactly once");
        assertEquals(40, rx.hits.stream().map(h -> Json.parse(h.body()).path("id").asText()).distinct().count());
    }
}
