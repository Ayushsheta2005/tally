package tally.idem;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tally.TallyProperties;
import tally.core.ApiException;
import tally.core.Ids;
import tally.core.Json;
import tally.db.Tx;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Runs every mutating request through an idempotency key (I1, I2, I5).
 *
 * <ol>
 *   <li>Acquire: insert-or-fetch the key row and lock it. A stored response is replayed
 *       verbatim. A different request body under the same key is rejected (422). A key held
 *       by a live request is rejected (409). Otherwise take the lock and bump its generation.</li>
 *   <li>Execute: the endpoint runs its phases through {@link IdemContext}; each phase is one
 *       transaction that advances the recovery point, so a retry resumes where a crash left off.</li>
 *   <li>Outcome: real outcomes (success, decline, validation or business errors) are stored
 *       with the key. "Try again" outcomes (processor unreachable, internal error) unlock the
 *       key without storing anything.</li>
 * </ol>
 *
 * Requests sent without an Idempotency-Key get a random one, so there is a single code path.
 */
@Component
public class IdempotencyRunner {
    private static final Logger log = LoggerFactory.getLogger(IdempotencyRunner.class);

    /** The processor could not be reached or did not answer; safe to retry with the same key. */
    public static final class RetryLater extends RuntimeException {
        public RetryLater(String message) { super(message, null, false, false); }
    }

    public record Request(String apiKeyId, String endpoint, String idempotencyKey,
                          String method, String path, ObjectNode body) {}

    private record Acquired(long id, long gen, String point, ObjectNode context, ApiResponse replay) {}

    private final JdbcTemplate jdbc;
    private final Tx tx;
    private final CrashHooks hooks;
    private final TallyProperties props;
    private final MeterRegistry metrics;

    public IdempotencyRunner(JdbcTemplate jdbc, Tx tx, CrashHooks hooks, TallyProperties props, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.hooks = hooks;
        this.props = props;
        this.metrics = metrics;
    }

    /**
     * @param points the endpoint's recovery points in order, excluding "started" and "finished"
     */
    public ApiResponse run(Request req, List<String> points, Function<IdemContext, ApiResponse> endpoint) {
        String key = req.idempotencyKey();
        if (key == null || key.isBlank()) {
            key = "auto_" + Ids.random(24);
        } else if (key.length() > 255) {
            return ApiResponse.error(ApiException.invalid("idempotency_key_too_long",
                    "Idempotency keys can be at most 255 characters long.", null));
        }
        String hash = Json.sha256(req.method() + " " + req.path() + "\n" + Json.canonical(req.body()));

        Acquired a;
        try {
            final String k = key;
            a = tx.run(() -> acquire(req, k, hash));
        } catch (ApiException e) {
            metrics.counter("tally_idempotency_rejected", "code", e.code).increment();
            return ApiResponse.error(e);
        }
        if (a.replay() != null) {
            metrics.counter("tally_idempotency_replays", "endpoint", req.endpoint()).increment();
            return a.replay();
        }

        List<String> all = new ArrayList<>();
        all.add(IdemContext.STARTED);
        all.addAll(points);
        all.add(IdemContext.FINISHED);
        IdemContext ctx = new IdemContext(jdbc, tx, hooks, req.endpoint(), a.id(), a.gen(), all, a.point(), a.context());
        try {
            return endpoint.apply(ctx);
        } catch (ApiException e) {
            ApiResponse r = ApiResponse.error(e);
            if (e.storable()) {
                try {
                    ctx.storeAlone(r);
                } catch (IdemContext.FencedOut f) {
                    return ApiResponse.internal("idempotency_key_taken_over", "Request superseded by a retry.", 409);
                }
            } else {
                ctx.unlock();
            }
            return r;
        } catch (RetryLater e) {
            ctx.unlock();
            metrics.counter("tally_processor_retry_later", "endpoint", req.endpoint()).increment();
            return ApiResponse.internal("processor_unavailable",
                    "The payment processor did not respond. Retry with the same Idempotency-Key.", 503);
        } catch (CrashHooks.InjectedCrash e) {
            // Simulated process death: nothing else runs, the key stays locked.
            return ApiResponse.internal("injected_crash", e.getMessage(), 500);
        } catch (IdemContext.FencedOut e) {
            return ApiResponse.internal("idempotency_key_taken_over", "Request superseded by a retry.", 409);
        } catch (RuntimeException e) {
            log.error("request {} failed", req.endpoint(), e);
            try {
                ctx.unlock();
            } catch (RuntimeException ignored) {
                // the lock expires on its own
            }
            return ApiResponse.internal("internal_error", "An internal error occurred. Retry with the same Idempotency-Key.", 500);
        }
    }

    private Acquired acquire(Request req, String key, String hash) {
        jdbc.update("""
                insert into idempotency_keys (api_key_id, key, request_method, request_path, request_hash, recovery_point)
                values (?, ?, ?, ?, ?, ?) on conflict (api_key_id, key) do nothing""",
                req.apiKeyId(), key, req.method(), req.path(), hash, IdemContext.STARTED);
        KeyRow row = jdbc.queryForObject("""
                select id, request_hash, recovery_point, context, response_code, response_body, lock_gen,
                       locked_at is not null and locked_at > now() - make_interval(secs => ?) as live_lock
                from idempotency_keys where api_key_id = ? and key = ? for update""",
                (rs, i) -> new KeyRow(rs.getLong("id"), rs.getString("request_hash"), rs.getString("recovery_point"),
                        rs.getString("context"), (Integer) rs.getObject("response_code"), rs.getString("response_body"),
                        rs.getLong("lock_gen"), rs.getBoolean("live_lock")),
                props.getLockTimeout().toMillis() / 1000.0, req.apiKeyId(), key);

        if (!row.requestHash().equals(hash)) throw ApiException.keyReused();
        if (row.responseCode() != null) {
            return new Acquired(row.id(), 0, IdemContext.FINISHED, null, new ApiResponse(row.responseCode(), row.responseBody()));
        }
        if (row.liveLock()) {
            throw ApiException.conflict("idempotency_key_in_progress",
                    "There is currently another in-progress request using this Idempotency-Key. Retry later.");
        }
        long gen = row.lockGen() + 1;
        jdbc.update("update idempotency_keys set locked_at = now(), lock_gen = ?, last_run_at = now() where id = ?",
                gen, row.id());
        return new Acquired(row.id(), gen, row.recoveryPoint(), Json.parse(row.context()), null);
    }

    private record KeyRow(long id, String requestHash, String recoveryPoint, String context, Integer responseCode,
                          String responseBody, long lockGen, boolean liveLock) {}
}
