package tally.idem;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import tally.db.Tx;

import java.util.List;
import java.util.function.Supplier;

/**
 * One execution of an idempotent request. Work is split into atomic phases: each
 * {@link #step} is one database transaction that also advances the key's recovery point,
 * so a retry after a crash resumes at the first phase that did not commit.
 *
 * Every phase first re-checks that this execution still owns the key (its lock generation).
 * If the lock expired and another request took over, this one is fenced out and can no
 * longer commit anything.
 */
public final class IdemContext {
    public static final String STARTED = "started";
    public static final String FINISHED = "finished";

    /** Thrown when another execution has taken over this key. */
    public static final class FencedOut extends RuntimeException {
        FencedOut() { super("idempotency key taken over by another request", null, false, false); }
    }

    private final JdbcTemplate jdbc;
    private final Tx tx;
    private final CrashHooks hooks;
    private final String endpoint;
    private final long keyRowId;
    private final long gen;
    private final List<String> points;
    private final ObjectNode context;
    private String point;

    IdemContext(JdbcTemplate jdbc, Tx tx, CrashHooks hooks, String endpoint, long keyRowId, long gen,
                List<String> points, String point, ObjectNode context) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.hooks = hooks;
        this.endpoint = endpoint;
        this.keyRowId = keyRowId;
        this.gen = gen;
        this.points = points;
        this.point = point;
        this.context = context;
    }

    public String recoveryPoint() { return point; }
    public long keyRowId() { return keyRowId; }

    public String get(String k) {
        return context.hasNonNull(k) ? context.get(k).asText() : null;
    }

    public void put(String k, String v) { context.put(k, v); }

    /**
     * Runs {@code work} as one transaction and moves the recovery point to {@code to},
     * unless an earlier execution already got past {@code to}.
     */
    public void step(String to, Runnable work) {
        int target = points.indexOf(to);
        if (target < 0) throw new IllegalArgumentException("unknown recovery point " + to);
        if (points.indexOf(point) >= target) return;
        tx.runVoid(() -> {
            fence();
            work.run();
            jdbc.update("update idempotency_keys set recovery_point = ?, context = ?::jsonb where id = ?",
                    to, context.toString(), keyRowId);
            hooks.point(endpoint + ":" + to + ":before_commit");
        });
        point = to;
        hooks.point(endpoint + ":" + to);
    }

    /** The final phase: its work and the stored response commit together. */
    public ApiResponse finish(Supplier<ApiResponse> work) {
        ApiResponse r = tx.run(() -> {
            fence();
            ApiResponse out = work.get();
            store(out);
            hooks.point(endpoint + ":finished:before_commit");
            return out;
        });
        point = FINISHED;
        return r;
    }

    /** Stores a response without other work (used for cacheable errors). */
    void storeAlone(ApiResponse r) {
        tx.runVoid(() -> {
            fence();
            store(r);
        });
    }

    void unlock() {
        jdbc.update("update idempotency_keys set locked_at = null where id = ? and lock_gen = ?", keyRowId, gen);
    }

    private void store(ApiResponse r) {
        jdbc.update("""
                update idempotency_keys set response_code = ?, response_body = ?, recovery_point = ?,
                       context = ?::jsonb, locked_at = null where id = ?""",
                r.status(), r.body(), FINISHED, context.toString(), keyRowId);
    }

    private void fence() {
        Long owned = jdbc.query("select id from idempotency_keys where id = ? and lock_gen = ? for update",
                rs -> rs.next() ? rs.getLong(1) : null, keyRowId, gen);
        if (owned == null) throw new FencedOut();
    }
}
