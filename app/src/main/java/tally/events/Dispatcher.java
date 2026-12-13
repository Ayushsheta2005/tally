package tally.events;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tally.TallyProperties;
import tally.db.Tx;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Delivers webhook events at least once (I7).
 *
 * Claiming uses FOR UPDATE SKIP LOCKED, so any number of dispatcher threads or app instances
 * share the work without sending the same delivery concurrently. A claim pushes the row's
 * next_attempt_at forward by a lease, so the HTTP call happens outside any transaction and a
 * dispatcher that dies mid-send simply lets the lease expire.
 */
@Component
public class Dispatcher implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(Dispatcher.class);

    private record Claimed(long id, String eventId, int attempts, String payload, String endpointId, String url,
                           String secret, String previousSecret, String endpointStatus) {}

    private final JdbcTemplate jdbc;
    private final Tx tx;
    private final TallyProperties props;
    private final MeterRegistry metrics;
    private final HttpClient http;
    private final ExecutorService pool;

    public Dispatcher(JdbcTemplate jdbc, Tx tx, TallyProperties props, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.props = props;
        this.metrics = metrics;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).version(HttpClient.Version.HTTP_1_1).build();
        this.pool = Executors.newFixedThreadPool(Math.max(1, props.getDispatcherThreads()));
    }

    /** Claims and sends one batch of due deliveries. Returns how many were attempted. */
    public int runOnce() {
        List<Claimed> batch = tx.run(this::claim);
        List<Future<?>> futures = new ArrayList<>();
        for (Claimed c : batch) futures.add(pool.submit(() -> deliver(c)));
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (Exception e) {
                log.warn("delivery task failed", e);
            }
        }
        return batch.size();
    }

    private List<Claimed> claim() {
        List<Claimed> rows = jdbc.query("""
                select d.id, d.event_id, d.attempts, e.payload, w.id, w.url, w.secret,
                       case when w.previous_expires_at > now() then w.previous_secret end, w.status
                from deliveries d
                join events e on e.id = d.event_id
                join webhook_endpoints w on w.id = d.endpoint_id
                where d.status = 'pending' and d.next_attempt_at <= now()
                order by d.next_attempt_at
                limit ?
                for update of d skip locked""",
                (rs, i) -> new Claimed(rs.getLong(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5),
                        rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)),
                props.getDispatcherBatch());
        for (Claimed c : rows) {
            jdbc.update("update deliveries set next_attempt_at = now() + make_interval(secs => ?) where id = ?",
                    props.getWebhookLease().toMillis() / 1000.0, c.id());
        }
        return rows;
    }

    private void deliver(Claimed c) {
        if (!"enabled".equals(c.endpointStatus())) {
            jdbc.update("update deliveries set status = 'dead', last_error = 'endpoint disabled' where id = ? and status = 'pending'", c.id());
            metrics.counter("tally_webhook_deliveries", "result", "dead").increment();
            return;
        }
        String blocked = WebhookUrls.problem(c.url(), props.isWebhookAllowPrivateHosts());
        long t = Instant.now().getEpochSecond();
        List<String> secrets = new ArrayList<>();
        secrets.add(c.secret());
        if (c.previousSecret() != null) secrets.add(c.previousSecret());
        Integer status = null;
        String error = null;
        Timer.Sample sample = Timer.start(metrics);
        if (blocked != null) {
            error = "destination not allowed: " + blocked; // counts as a failed attempt; never sent
        } else try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(c.url()))
                    .timeout(props.getWebhookTimeout())
                    .header("Content-Type", "application/json")
                    .header("User-Agent", "Tally-Webhooks/1.0")
                    .header(Signer.HEADER, Signer.header(t, c.payload(), secrets))
                    .POST(HttpRequest.BodyPublishers.ofString(c.payload()))
                    .build();
            HttpResponse<Void> res = http.send(req, HttpResponse.BodyHandlers.discarding());
            status = res.statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            error = "interrupted";
        } catch (Exception e) {
            error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
        sample.stop(metrics.timer("tally_webhook_attempt_seconds"));

        boolean ok = status != null && status >= 200 && status < 300;
        if (ok) {
            jdbc.update("""
                    update deliveries set status = 'delivered', attempts = attempts + 1, last_status_code = ?,
                           last_error = null, delivered_at = now() where id = ? and status = 'pending'""", status, c.id());
            jdbc.update("update webhook_endpoints set failing_since = null where id = ? and failing_since is not null", c.endpointId());
            metrics.counter("tally_webhook_deliveries", "result", "delivered").increment();
            return;
        }
        int attempts = c.attempts() + 1;
        String err = error != null ? error : "http " + status;
        if (attempts >= props.getWebhookMaxAttempts()) {
            jdbc.update("""
                    update deliveries set status = 'dead', attempts = ?, last_status_code = ?, last_error = ?
                    where id = ? and status = 'pending'""", attempts, status, err, c.id());
            metrics.counter("tally_webhook_deliveries", "result", "dead").increment();
        } else {
            jdbc.update("""
                    update deliveries set attempts = ?, last_status_code = ?, last_error = ?,
                           next_attempt_at = now() + make_interval(secs => ?) where id = ? and status = 'pending'""",
                    attempts, status, err, backoff(attempts).toMillis() / 1000.0, c.id());
            metrics.counter("tally_webhook_deliveries", "result", "retry").increment();
        }
        // An endpoint that has failed continuously for too long is disabled.
        jdbc.update("update webhook_endpoints set failing_since = now() where id = ? and failing_since is null", c.endpointId());
        jdbc.update("""
                update webhook_endpoints set status = 'disabled'
                where id = ? and status = 'enabled' and failing_since < now() - make_interval(secs => ?)""",
                c.endpointId(), props.getWebhookDisableAfter().toMillis() / 1000.0);
    }

    /** Exponential backoff with "equal jitter": half fixed, half random, capped. */
    Duration backoff(int attempts) {
        long base = props.getWebhookBackoffBase().toMillis();
        long cap = props.getWebhookBackoffCap().toMillis();
        long exp = Math.min(cap, base * (1L << Math.min(30, attempts - 1)));
        long half = exp / 2;
        return Duration.ofMillis(half + ThreadLocalRandom.current().nextLong(half + 1));
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
