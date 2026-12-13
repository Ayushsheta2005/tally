package tally;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import tally.core.Json;
import tally.events.Dispatcher;
import tally.idem.CrashHooks;
import tally.jobs.Jobs;
import tally.ledger.LedgerVerifier;
import tally.sim.ProcessorSim;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * One real Tally server for the whole test JVM: a fresh PostgreSQL database, the processor
 * simulator and the Spring app, all on random ports. Background jobs are off; tests call
 * them explicitly, so every test is deterministic. Tests isolate themselves by creating
 * their own merchants.
 */
public final class TestApp {
    public static final String ADMIN_KEY = "tk_admin_test_key_0000";

    private static TestApp instance;

    public final ProcessorSim sim;
    public final ConfigurableApplicationContext ctx;
    public final String baseUrl;
    public final JdbcTemplate jdbc;
    public final Jobs jobs;
    public final Dispatcher dispatcher;
    public final CrashHooks crash;
    public final LedgerVerifier verifier;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    public static synchronized TestApp get() {
        if (instance == null) {
            try {
                instance = new TestApp();
            } catch (Exception e) {
                throw new IllegalStateException("could not start the test app", e);
            }
        }
        return instance;
    }

    private TestApp() throws Exception {
        String pgUrl = env("TALLY_TEST_PG_URL", "jdbc:postgresql://127.0.0.1:55440/postgres");
        String user = env("TALLY_TEST_PG_USER", "postgres");
        String pass = env("TALLY_TEST_PG_PASSWORD", "");
        String db = "tally_t_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection c = DriverManager.getConnection(pgUrl, user, pass); Statement s = c.createStatement()) {
            s.execute("create database " + db);
        }
        String dbUrl = pgUrl.substring(0, pgUrl.lastIndexOf('/') + 1) + db;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> dropDatabase(pgUrl, user, pass, db)));

        sim = new ProcessorSim(0, 42);
        sim.faults().timeoutMillis = 1_500;
        ctx = new SpringApplicationBuilder(TallyApplication.class).run(Stream.of(
                "server.port=0",
                "spring.main.banner-mode=off",
                "logging.level.root=WARN",
                "logging.level.tally=WARN",
                "spring.datasource.url=" + dbUrl,
                "spring.datasource.username=" + user,
                "spring.datasource.password=" + pass,
                "spring.datasource.hikari.maximum-pool-size=60",
                "tally.admin-key=" + ADMIN_KEY,
                "tally.processor-url=http://127.0.0.1:" + sim.port(),
                "tally.processor-timeout=1s",
                "tally.jobs-enabled=false",
                "tally.crash-hooks-enabled=true",
                "tally.lock-timeout=3s",
                "tally.reconcile-after=0s",
                "tally.availability-delay=0s",
                "tally.payout-delay=0s",
                "tally.webhook-timeout=2s",
                "tally.webhook-backoff-base=50ms",
                "tally.webhook-backoff-cap=400ms",
                "tally.webhook-max-attempts=6",
                "tally.webhook-disable-after=1h",
                "tally.webhook-lease=5s",
                "tally.webhook-allow-private-hosts=true"
        ).map(a -> "--" + a).toArray(String[]::new));
        baseUrl = "http://127.0.0.1:" + ctx.getEnvironment().getProperty("local.server.port");
        jdbc = ctx.getBean(JdbcTemplate.class);
        jobs = ctx.getBean(Jobs.class);
        dispatcher = ctx.getBean(Dispatcher.class);
        crash = ctx.getBean(CrashHooks.class);
        verifier = ctx.getBean(LedgerVerifier.class);
    }

    private static void dropDatabase(String pgUrl, String user, String pass, String db) {
        if (System.getenv("TALLY_TEST_KEEP_DB") != null) return;
        try (Connection c = DriverManager.getConnection(pgUrl, user, pass); Statement s = c.createStatement()) {
            s.execute("drop database if exists " + db + " with (force)");
        } catch (SQLException ignored) {
            // best effort
        }
    }

    private static String env(String k, String def) {
        String v = System.getenv(k);
        return v == null || v.isBlank() ? def : v;
    }

    // ------------------------------------------------------------------ HTTP client

    public record Resp(int status, ObjectNode body) {
        public String id() { return body.path("id").asText(); }
        public String str(String f) { return body.path(f).asText(); }
        public long num(String f) { return body.path(f).asLong(); }
        public String errorCode() { return body.path("error").path("code").asText(null); }
        @Override public String toString() { return status + " " + body; }
    }

    public Resp call(String method, String path, String apiKey, String idemKey, Object body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(30));
        if (apiKey != null) b.header("Authorization", "Bearer " + apiKey);
        if (idemKey != null) b.header("Idempotency-Key", idemKey);
        if (method.equals("GET")) {
            b.GET();
        } else {
            String s = body == null ? "" : body instanceof String str ? str : Json.write(body);
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(s));
        }
        try {
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            ObjectNode n = r.body().isBlank() ? Json.object() : Json.parse(r.body());
            return new Resp(r.statusCode(), n);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    public Resp post(String path, String apiKey, String idemKey, Object body) {
        return call("POST", path, apiKey, idemKey, body);
    }

    public Resp get(String path, String apiKey) {
        return call("GET", path, apiKey, null, null);
    }

    /** Creates a merchant and returns its API key. */
    public Merchant merchant(String name) {
        Resp r = post("/v1/merchants", ADMIN_KEY, null, java.util.Map.of("name", name));
        if (r.status() != 200) throw new IllegalStateException(r.toString());
        return new Merchant(r.id(), r.str("api_key"));
    }

    public record Merchant(String id, String key) {}

    /** Natural available / pending balance of a merchant in a currency. */
    public long available(Merchant m, String cur) { return balance(m, "available", cur); }
    public long pending(Merchant m, String cur) { return balance(m, "pending", cur); }

    private long balance(Merchant m, String which, String cur) {
        Resp r = get("/v1/balance", m.key());
        for (var n : r.body().path(which)) if (n.path("currency").asText().equals(cur)) return n.path("amount").asLong();
        return 0;
    }

    public List<String> verify() { return verifier.verify(); }

    /** Runs the background jobs until there is nothing left to do (webhooks excluded). */
    public void settle() {
        while (jobs.releaseAvailableFunds() > 0) { /* drain */ }
        while (jobs.settlePayouts() > 0) { /* drain */ }
    }
}
