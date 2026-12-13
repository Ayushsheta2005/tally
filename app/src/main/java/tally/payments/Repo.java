package tally.payments;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import tally.core.ApiException;
import tally.core.Json;

import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

/** Row access and JSON views for payments, refunds, transfers and payouts. */
@Component
public class Repo {

    public record Pi(String id, String merchantId, long amount, String currency, String captureMethod, String status,
                     long amountCaptured, long amountRefunded, long fee, String paymentMethod, String lastErrorCode,
                     String metadata, int version, Timestamp createdAt) {}

    public record Attempt(String id, String kind, String paymentIntentId, String refundId, long amount,
                          String processorKey, String status, String declineCode) {}

    public record Refund(String id, String merchantId, String paymentIntentId, long amount, String currency,
                         String status, String failureReason, String metadata, Timestamp createdAt) {}

    public record Payout(String id, String merchantId, long amount, String currency, String destination,
                         String status, Timestamp arrivalAt, String metadata, Timestamp createdAt) {}

    public static final RowMapper<Pi> PI = (rs, i) -> new Pi(rs.getString("id"), rs.getString("merchant_id"), rs.getLong("amount"),
            rs.getString("currency"), rs.getString("capture_method"), rs.getString("status"), rs.getLong("amount_captured"),
            rs.getLong("amount_refunded"), rs.getLong("fee"), rs.getString("payment_method"), rs.getString("last_error_code"),
            rs.getString("metadata"), rs.getInt("version"), rs.getTimestamp("created_at"));

    public static final RowMapper<Attempt> ATTEMPT = (rs, i) -> new Attempt(rs.getString("id"), rs.getString("kind"),
            rs.getString("payment_intent_id"), rs.getString("refund_id"), rs.getLong("amount"), rs.getString("processor_key"),
            rs.getString("status"), rs.getString("decline_code"));

    public static final RowMapper<Refund> REFUND = (rs, i) -> new Refund(rs.getString("id"), rs.getString("merchant_id"),
            rs.getString("payment_intent_id"), rs.getLong("amount"), rs.getString("currency"), rs.getString("status"),
            rs.getString("failure_reason"), rs.getString("metadata"), rs.getTimestamp("created_at"));

    public static final RowMapper<Payout> PAYOUT = (rs, i) -> new Payout(rs.getString("id"), rs.getString("merchant_id"),
            rs.getLong("amount"), rs.getString("currency"), rs.getString("destination"), rs.getString("status"),
            rs.getTimestamp("arrival_at"), rs.getString("metadata"), rs.getTimestamp("created_at"));

    private final JdbcTemplate jdbc;

    public Repo(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------ payment intents

    public Pi pi(String merchantId, String id) {
        List<Pi> l = jdbc.query("select * from payment_intents where id = ? and merchant_id = ?", PI, id, merchantId);
        if (l.isEmpty()) throw ApiException.notFound("payment_intent", id);
        return l.get(0);
    }

    /** Locks the payment intent row for the rest of the transaction. Scoped to the merchant (isolation). */
    public Pi lockPi(String merchantId, String id) {
        List<Pi> l = jdbc.query("select * from payment_intents where id = ? and merchant_id = ? for update", PI, id, merchantId);
        if (l.isEmpty()) throw ApiException.notFound("payment_intent", id);
        return l.get(0);
    }

    Pi lockPiById(String id) {
        return jdbc.queryForObject("select * from payment_intents where id = ? for update", PI, id);
    }

    /**
     * Moves a locked intent to a new status, checking the state machine and the version.
     * {@code sets} adds column updates (trusted column names only).
     */
    Pi transition(Pi pi, String to, Map<String, Object> sets) {
        PaymentStates.check(pi.status(), to);
        StringJoiner sj = new StringJoiner(", ");
        sj.add("status = ?").add("version = version + 1").add("updated_at = now()");
        Object[] args = new Object[sets.size() + 3];
        int i = 0;
        args[i++] = to;
        for (Map.Entry<String, Object> e : sets.entrySet()) {
            sj.add(e.getKey() + " = ?");
            args[i++] = e.getValue();
        }
        args[i++] = pi.id();
        args[i] = pi.version();
        int n = jdbc.update("update payment_intents set " + sj + " where id = ? and version = ?", args);
        if (n != 1) throw new IllegalStateException("concurrent modification of " + pi.id());
        return jdbc.queryForObject("select * from payment_intents where id = ?", PI, pi.id());
    }

    Pi update(Pi pi, String setSql, Object... args) {
        Object[] all = new Object[args.length + 2];
        System.arraycopy(args, 0, all, 0, args.length);
        all[args.length] = pi.id();
        all[args.length + 1] = pi.version();
        int n = jdbc.update("update payment_intents set " + setSql + ", version = version + 1, updated_at = now() where id = ? and version = ?", all);
        if (n != 1) throw new IllegalStateException("concurrent modification of " + pi.id());
        return jdbc.queryForObject("select * from payment_intents where id = ?", PI, pi.id());
    }

    // ------------------------------------------------------------ attempts

    Attempt attempt(String id) {
        return jdbc.queryForObject("select * from processor_attempts where id = ?", ATTEMPT, id);
    }

    Attempt lockAttempt(String id) {
        return jdbc.queryForObject("select * from processor_attempts where id = ? for update", ATTEMPT, id);
    }

    void insertAttempt(String id, String kind, String piId, String refundId, long amount, String processorKey) {
        jdbc.update("""
                insert into processor_attempts (id, kind, payment_intent_id, refund_id, amount, processor_key, status)
                values (?, ?, ?, ?, ?, ?, 'pending')""", id, kind, piId, refundId, amount, processorKey);
    }

    void finishAttempt(String id, String status, String declineCode) {
        jdbc.update("update processor_attempts set status = ?, decline_code = ?, finished_at = now() where id = ? and status = 'pending'",
                status, declineCode, id);
    }

    /** The approved charge attempt of an intent (its processor key identifies the charge for captures and refunds). */
    String chargeKey(String piId) {
        return jdbc.queryForObject("""
                select processor_key from processor_attempts
                where payment_intent_id = ? and kind = 'charge' and status = 'approved'""", String.class, piId);
    }

    // ------------------------------------------------------------ refunds & payouts

    public Refund refund(String merchantId, String id) {
        List<Refund> l = jdbc.query("select * from refunds where id = ? and merchant_id = ?", REFUND, id, merchantId);
        if (l.isEmpty()) throw ApiException.notFound("refund", id);
        return l.get(0);
    }

    Refund lockRefund(String id) {
        return jdbc.queryForObject("select * from refunds where id = ? for update", REFUND, id);
    }

    public Payout payout(String merchantId, String id) {
        List<Payout> l = jdbc.query("select * from payouts where id = ? and merchant_id = ?", PAYOUT, id, merchantId);
        if (l.isEmpty()) throw ApiException.notFound("payout", id);
        return l.get(0);
    }

    // ------------------------------------------------------------ views

    public static ObjectNode view(Pi p) {
        ObjectNode n = Json.object();
        n.put("id", p.id());
        n.put("object", "payment_intent");
        n.put("amount", p.amount());
        n.put("amount_captured", p.amountCaptured());
        n.put("amount_refunded", p.amountRefunded());
        n.put("currency", p.currency());
        n.put("status", p.status());
        n.put("capture_method", p.captureMethod());
        n.put("fee", p.fee());
        if (p.paymentMethod() != null) n.put("payment_method", p.paymentMethod()); else n.putNull("payment_method");
        if (p.lastErrorCode() != null) {
            n.putObject("last_payment_error").put("type", "card_error").put("code", p.lastErrorCode());
        } else {
            n.putNull("last_payment_error");
        }
        n.set("metadata", Json.parse(p.metadata()));
        n.put("created", p.createdAt().toInstant().getEpochSecond());
        return n;
    }

    public static ObjectNode view(Refund r) {
        ObjectNode n = Json.object();
        n.put("id", r.id());
        n.put("object", "refund");
        n.put("payment_intent", r.paymentIntentId());
        n.put("amount", r.amount());
        n.put("currency", r.currency());
        n.put("status", r.status());
        if (r.failureReason() != null) n.put("failure_reason", r.failureReason()); else n.putNull("failure_reason");
        n.set("metadata", Json.parse(r.metadata()));
        n.put("created", r.createdAt().toInstant().getEpochSecond());
        return n;
    }

    public static ObjectNode view(Payout p) {
        ObjectNode n = Json.object();
        n.put("id", p.id());
        n.put("object", "payout");
        n.put("amount", p.amount());
        n.put("currency", p.currency());
        n.put("destination", p.destination());
        n.put("status", p.status());
        n.put("arrival_date", p.arrivalAt().toInstant().getEpochSecond());
        n.set("metadata", Json.parse(p.metadata()));
        n.put("created", p.createdAt().toInstant().getEpochSecond());
        return n;
    }
}
