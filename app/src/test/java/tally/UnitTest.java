package tally;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import tally.core.Json;
import tally.core.Money;
import tally.events.Signer;
import tally.payments.PaymentStates;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Pure unit tests: no database, no network. */
class UnitTest {

    @Test
    void feeIsPercentagePlusFixedRoundedHalfUp() {
        assertEquals(320, Money.fee(10_000, 290, 30));      // 290 + 30
        assertEquals(31, Money.fee(50, 290, 30));           // 1.45 -> 1, + 30
        assertEquals(32, Money.fee(52, 290, 30));           // 1.508 -> 2, + 30
        assertEquals(59, Money.fee(1017, 290, 30));         // 29.493 -> 29, + 30
        assertEquals(60, Money.fee(1018, 290, 30));         // 29.522 -> 30, + 30
        assertEquals(180, Money.fee(5172, 290, 30));        // 149.988 -> 150, + 30
    }

    @Test
    void feeNeverExceedsAmount() {
        assertEquals(10, Money.fee(10, 290, 30));
    }

    @Test
    void feeRejectsNonPositive() {
        assertThrows(IllegalArgumentException.class, () -> Money.fee(0, 290, 30));
    }

    @Test
    void feeOverflowIsAnErrorNotAWrongNumber() {
        assertThrows(ArithmeticException.class, () -> Money.fee(Long.MAX_VALUE / 2, 290, 30));
    }

    @Test
    void canonicalJsonIgnoresKeyOrder() {
        ObjectNode a = Json.parse("{\"b\":1,\"a\":{\"y\":2,\"x\":[3,{\"q\":1,\"p\":2}]}}");
        ObjectNode b = Json.parse("{\"a\":{\"x\":[3,{\"p\":2,\"q\":1}],\"y\":2},\"b\":1}");
        assertEquals(Json.canonical(a), Json.canonical(b));
        assertNotEquals(Json.canonical(a), Json.canonical(Json.parse("{\"b\":2,\"a\":{}}")));
    }

    @Test
    void stateMachineAllowsOnlyListedTransitions() {
        assertTrue(PaymentStates.allowed("requires_confirmation", "processing"));
        assertTrue(PaymentStates.allowed("processing", "succeeded"));
        assertTrue(PaymentStates.allowed("requires_capture", "canceled"));
        assertFalse(PaymentStates.allowed("succeeded", "canceled"));
        assertFalse(PaymentStates.allowed("failed", "processing"));
        assertFalse(PaymentStates.allowed("requires_confirmation", "succeeded"));
        assertThrows(IllegalStateException.class, () -> PaymentStates.check("canceled", "succeeded"));
        assertTrue(PaymentStates.terminal("succeeded"));
        assertFalse(PaymentStates.terminal("processing"));
    }

    @Test
    void signatureRoundTrip() {
        Instant now = Instant.ofEpochSecond(1_800_000_000L);
        String body = "{\"id\":\"evt_1\"}";
        String h = Signer.header(now.getEpochSecond(), body, List.of("whsec_a"));
        assertTrue(Signer.verify(h, body, "whsec_a", Duration.ofMinutes(5), now));
        assertFalse(Signer.verify(h, body + " ", "whsec_a", Duration.ofMinutes(5), now), "tampered body");
        assertFalse(Signer.verify(h, body, "whsec_b", Duration.ofMinutes(5), now), "wrong secret");
        assertFalse(Signer.verify(h, body, "whsec_a", Duration.ofMinutes(5), now.plusSeconds(301)), "stale timestamp");
        assertFalse(Signer.verify("garbage", body, "whsec_a", Duration.ofMinutes(5), now));
        assertFalse(Signer.verify(null, body, "whsec_a", Duration.ofMinutes(5), now));
    }

    @Test
    void rateLimiterAllowsBurstThenRefills() throws InterruptedException {
        TallyProperties p = new TallyProperties();
        p.setRateLimitPerSecond(20);
        p.setRateLimitBurst(5);
        tally.api.RateLimiter rl = new tally.api.RateLimiter(p);
        for (int i = 0; i < 5; i++) assertTrue(rl.tryAcquire("k"));
        assertFalse(rl.tryAcquire("k"), "burst exhausted");
        assertTrue(rl.tryAcquire("other"), "buckets are per key");
        Thread.sleep(120); // 20/s -> ~2 tokens
        assertTrue(rl.tryAcquire("k"));
    }

    @Test
    void webhookUrlsMayNotReachPrivateNetworks() {
        for (String bad : List.of("http://127.0.0.1:4242/admin/reset", "http://localhost/x", "http://169.254.169.254/latest/meta-data",
                "http://10.0.0.5/", "http://192.168.1.1/", "http://172.16.0.1/", "http://[::1]/", "http://100.64.0.1/",
                "ftp://example.com/", "http://user:pw@example.com/", "not a url")) {
            assertNotNull(tally.events.WebhookUrls.problem(bad, false), bad);
        }
        assertNull(tally.events.WebhookUrls.problem("http://127.0.0.1:9099/hook", true), "allowed in dev/test mode");
        assertNull(tally.events.WebhookUrls.problem("https://93.184.215.14/hook", false), "public address");
    }

    @Test
    void rotationSignsWithBothSecrets() {
        Instant now = Instant.now();
        String body = "{}";
        String h = Signer.header(now.getEpochSecond(), body, List.of("whsec_new", "whsec_old"));
        assertTrue(Signer.verify(h, body, "whsec_new", Duration.ofMinutes(5), now));
        assertTrue(Signer.verify(h, body, "whsec_old", Duration.ofMinutes(5), now));
    }
}
