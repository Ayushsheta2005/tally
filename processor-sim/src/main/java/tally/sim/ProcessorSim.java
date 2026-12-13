package tally.sim;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A fake card acquirer. It behaves like a real processor in the ways that matter to
 * Tally: every call carries an idempotency key, the first decision for a key is final,
 * and the network between us can fail in every way a real one can (declines, latency,
 * timeouts, 500s, and "approved but the reply never arrived").
 *
 * <pre>
 * POST /charges   {key, amount, currency, payment_method, capture}  -> 200 approved | 402 declined
 * POST /captures  {key, charge_key, amount}                         -> 200 | 402
 * POST /refunds   {key, charge_key, amount}                         -> 200 | 402
 * GET  /charges/{key}  /captures/{key}  /refunds/{key}              -> recorded outcome | 404
 * POST /admin/faults {...}   POST /admin/reset   GET /admin/stats
 * </pre>
 */
public final class ProcessorSim implements AutoCloseable {

    /** Fault knobs. Rates are probabilities in [0,1]; all randomness comes from one seed. */
    public static final class Faults {
        public volatile double declineRate = 0;
        public volatile double timeoutRate = 0;     // decide, then reply after timeoutMillis
        public volatile double lostReplyRate = 0;   // decide, then drop the connection
        public volatile double error500Rate = 0;    // fail before deciding anything
        public volatile long latencyMillis = 0;
        public volatile long timeoutMillis = 3_000;
    }

    /** A recorded decision. Immutable once stored. */
    record Decision(String kind, String key, String chargeKey, long amount, String currency,
                    boolean approved, String declineCode, String id) {}

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final Faults faults = new Faults();
    private final Map<String, Decision> charges = new ConcurrentHashMap<>();
    private final Map<String, Decision> captures = new ConcurrentHashMap<>();
    private final Map<String, Decision> refunds = new ConcurrentHashMap<>();
    /** per charge key: captured and refunded totals, guarded by synchronizing on the charge decision */
    private final Map<String, long[]> chargeTotals = new ConcurrentHashMap<>();
    private final AtomicLong ids = new AtomicLong();
    private final AtomicLong requests = new AtomicLong();
    private Random random;

    public ProcessorSim(int port, long seed) throws IOException {
        this.random = new Random(seed);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 512);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/", this::handle);
        server.start();
    }

    public int port() { return server.getAddress().getPort(); }
    public Faults faults() { return faults; }

    @Override public void close() { server.stop(0); }

    public synchronized void reset(long seed) {
        charges.clear(); captures.clear(); refunds.clear(); chargeTotals.clear();
        Faults f = new Faults();
        faults.declineRate = f.declineRate; faults.timeoutRate = f.timeoutRate;
        faults.lostReplyRate = f.lostReplyRate; faults.error500Rate = f.error500Rate;
        faults.latencyMillis = f.latencyMillis; faults.timeoutMillis = f.timeoutMillis;
        random = new Random(seed);
    }

    private synchronized double roll() { return random.nextDouble(); }

    /** Totals of everything the processor has recorded, for reconciliation checks. */
    public Map<String, Long> stats() {
        Map<String, Long> s = new TreeMap<>();
        for (Decision d : charges.values()) {
            s.merge("charges_approved", d.approved ? 1L : 0L, Long::sum);
            s.merge("charges_declined", d.approved ? 0L : 1L, Long::sum);
        }
        for (Map.Entry<String, long[]> e : chargeTotals.entrySet()) {
            Decision c = charges.get(e.getKey());
            String cur = c == null ? "xxx" : c.currency;
            s.merge("captured_" + cur, e.getValue()[0], Long::sum);
            s.merge("refunded_" + cur, e.getValue()[1], Long::sum);
        }
        s.put("requests", requests.get());
        return s;
    }

    // ------------------------------------------------------------------ HTTP

    private void handle(HttpExchange ex) throws IOException {
        requests.incrementAndGet();
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (path.startsWith("/admin/")) { admin(ex, method, path); return; }
            if (method.equals("GET")) { lookup(ex, path); return; }
            if (!method.equals("POST")) { send(ex, 405, err("method_not_allowed")); return; }

            JsonNode body = JSON.readTree(ex.getRequestBody());
            if (faults.latencyMillis > 0) Thread.sleep(faults.latencyMillis);
            if (roll() < faults.error500Rate) { send(ex, 500, err("internal")); return; }

            Decision d = switch (path) {
                case "/charges" -> decideCharge(body);
                case "/captures" -> decideCapture(body);
                case "/refunds" -> decideRefund(body);
                default -> null;
            };
            if (d == null) { send(ex, 404, err("not_found")); return; }

            // The decision is recorded. Now the reply may still get lost on the way back.
            if (roll() < faults.lostReplyRate) { ex.close(); return; }
            if (roll() < faults.timeoutRate) Thread.sleep(faults.timeoutMillis);
            send(ex, d.approved ? 200 : 402, render(d));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ex.close();
        } catch (Exception e) {
            send(ex, 400, err("bad_request: " + e.getMessage()));
        }
    }

    private Decision decideCharge(JsonNode b) {
        String key = text(b, "key");
        return charges.computeIfAbsent(key, k -> {
            long amount = b.get("amount").asLong();
            String pm = b.path("payment_method").asText("pm_card_ok");
            String decline = switch (pm) {
                case "pm_card_declined" -> "card_declined";
                case "pm_card_insufficient_funds" -> "insufficient_funds";
                default -> roll() < faults.declineRate ? "card_declined" : null;
            };
            Decision d = new Decision("charge", k, null, amount, text(b, "currency"),
                    decline == null, decline, "ch_" + ids.incrementAndGet());
            if (d.approved) {
                boolean capture = b.path("capture").asBoolean(true);
                chargeTotals.put(k, new long[]{capture ? amount : 0, 0});
            }
            return d;
        });
    }

    private Decision decideCapture(JsonNode b) {
        String key = text(b, "key");
        return captures.computeIfAbsent(key, k -> {
            String chargeKey = text(b, "charge_key");
            long amount = b.get("amount").asLong();
            Decision charge = charges.get(chargeKey);
            if (charge == null || !charge.approved) return declined("capture", k, chargeKey, amount, "charge_not_found");
            long[] t = chargeTotals.get(chargeKey);
            synchronized (t) {
                if (t[0] != 0 || amount > charge.amount) return declined("capture", k, chargeKey, amount, "invalid_capture");
                t[0] = amount;
            }
            return new Decision("capture", k, chargeKey, amount, charge.currency, true, null, "cp_" + ids.incrementAndGet());
        });
    }

    private Decision decideRefund(JsonNode b) {
        String key = text(b, "key");
        return refunds.computeIfAbsent(key, k -> {
            String chargeKey = text(b, "charge_key");
            long amount = b.get("amount").asLong();
            Decision charge = charges.get(chargeKey);
            if (charge == null || !charge.approved) return declined("refund", k, chargeKey, amount, "charge_not_found");
            long[] t = chargeTotals.get(chargeKey);
            synchronized (t) {
                if (t[1] + amount > t[0]) return declined("refund", k, chargeKey, amount, "amount_exceeds_captured");
                t[1] += amount;
            }
            return new Decision("refund", k, chargeKey, amount, charge.currency, true, null, "rf_" + ids.incrementAndGet());
        });
    }

    private static Decision declined(String kind, String key, String chargeKey, long amount, String code) {
        return new Decision(kind, key, chargeKey, amount, null, false, code, null);
    }

    private void lookup(HttpExchange ex, String path) throws IOException {
        String[] parts = path.split("/");
        if (parts.length != 3) { send(ex, 404, err("not_found")); return; }
        Map<String, Decision> store = switch (parts[1]) {
            case "charges" -> charges;
            case "captures" -> captures;
            case "refunds" -> refunds;
            default -> null;
        };
        Decision d = store == null ? null : store.get(parts[2]);
        if (d == null) { send(ex, 404, err("not_found")); return; }
        send(ex, d.approved ? 200 : 402, render(d));
    }

    private void admin(HttpExchange ex, String method, String path) throws IOException {
        if (!path.equals("/admin/stats") && !method.equals("POST")) { send(ex, 405, err("method_not_allowed")); return; }
        switch (path) {
            case "/admin/faults" -> {
                JsonNode b = JSON.readTree(ex.getRequestBody());
                if (b.has("decline_rate")) faults.declineRate = b.get("decline_rate").asDouble();
                if (b.has("timeout_rate")) faults.timeoutRate = b.get("timeout_rate").asDouble();
                if (b.has("lost_reply_rate")) faults.lostReplyRate = b.get("lost_reply_rate").asDouble();
                if (b.has("error_500_rate")) faults.error500Rate = b.get("error_500_rate").asDouble();
                if (b.has("latency_ms")) faults.latencyMillis = b.get("latency_ms").asLong();
                if (b.has("timeout_ms")) faults.timeoutMillis = b.get("timeout_ms").asLong();
                send(ex, 200, "{}");
            }
            case "/admin/reset" -> {
                JsonNode b = JSON.readTree(ex.getRequestBody());
                reset(b.path("seed").asLong(1));
                send(ex, 200, "{}");
            }
            case "/admin/stats" -> send(ex, 200, JSON.writeValueAsString(stats()));
            default -> send(ex, 404, err("not_found"));
        }
    }

    private static String render(Decision d) {
        ObjectNode n = JSON.createObjectNode();
        n.put("key", d.key);
        n.put("kind", d.kind);
        n.put("status", d.approved ? "approved" : "declined");
        n.put("amount", d.amount);
        if (d.id != null) n.put("id", d.id);
        if (d.declineCode != null) n.put("decline_code", d.declineCode);
        return n.toString();
    }

    private static String err(String code) { return "{\"error\":\"" + code + "\"}"; }

    private static String text(JsonNode b, String field) {
        JsonNode v = b.get(field);
        if (v == null || v.asText().isEmpty()) throw new IllegalArgumentException("missing " + field);
        return v.asText();
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    public static void main(String[] args) throws IOException {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 4242;
        long seed = args.length > 1 ? Long.parseLong(args[1]) : 1;
        ProcessorSim sim = new ProcessorSim(port, seed);
        System.out.println("processor-sim listening on 127.0.0.1:" + sim.port());
    }
}
