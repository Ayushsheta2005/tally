package tally.jobs;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tally.TallyProperties;
import tally.db.Tx;
import tally.events.Dispatcher;
import tally.events.EventWriter;
import tally.ledger.AccountKind;
import tally.ledger.Accounts;
import tally.ledger.LedgerWriter;
import tally.payments.MoneyMovement;
import tally.payments.PaymentService;
import tally.payments.Repo;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * Background work. Each job is a plain method that does one bounded batch and returns how
 * much it did, so tests can call them directly and deterministically. In a running server a
 * scheduler calls them in a loop. All jobs are safe to run on several instances at once:
 * they claim rows with FOR UPDATE SKIP LOCKED or take an advisory lock.
 */
@Component
public class Jobs {
    private static final Logger log = LoggerFactory.getLogger(Jobs.class);
    private static final long SETTLEMENT_LOCK = 0x7a11_5e77L;

    private final JdbcTemplate jdbc;
    private final Tx tx;
    private final Accounts accounts;
    private final LedgerWriter ledger;
    private final EventWriter events;
    private final PaymentService payments;
    private final Dispatcher dispatcher;
    private final TallyProperties props;
    private final MeterRegistry metrics;
    private ScheduledExecutorService scheduler;

    public Jobs(JdbcTemplate jdbc, Tx tx, Accounts accounts, LedgerWriter ledger, EventWriter events, PaymentService payments,
                Dispatcher dispatcher, TallyProperties props, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.payments = payments;
        this.dispatcher = dispatcher;
        this.props = props;
        this.metrics = metrics;
    }

    @PostConstruct
    void start() {
        if (!props.isJobsEnabled()) return;
        scheduler = Executors.newScheduledThreadPool(5);
        long every = props.getJobInterval().toMillis();
        schedule("availability", this::releaseAvailableFunds, every);
        schedule("payouts", this::settlePayouts, every);
        schedule("reconciler", this::reconcile, every);
        schedule("dispatcher", dispatcher::runOnce, Math.max(50, every / 10));
        schedule("settlement", this::settleProcessor, every * 10);
        schedule("key_reaper", this::reapKeys, 60_000);
    }

    private void schedule(String name, IntSupplier job, long everyMillis) {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                // drain: keep going while full batches come back
                int n;
                int rounds = 0;
                do {
                    n = job.getAsInt();
                } while (n > 0 && ++rounds < 50);
            } catch (Exception e) {
                log.warn("job {} failed", name, e);
            }
        }, everyMillis, everyMillis, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        if (scheduler != null) scheduler.shutdownNow();
    }

    /**
     * Runs {@code item} once per claimed row, each in its own short transaction.
     *
     * One transaction per row is deliberate: a batch touching many merchants takes account locks
     * out of global order and deadlocks against transfers (found by the mixed load test, see
     * CHANGELOG). A row that keeps failing is skipped for the rest of the run instead of blocking
     * every row behind it.
     */
    private int perRow(String job, java.util.function.Function<List<String>, Boolean> item) {
        List<String> failed = new java.util.ArrayList<>();
        int done = 0;
        for (int i = 0; i < 100; i++) {
            Boolean did;
            lastClaimed.remove();
            try {
                did = tx.run(() -> item.apply(failed));
            } catch (RuntimeException e) {
                log.warn("job {} item failed", job, e);
                String bad = lastClaimed.get();
                if (bad == null || failed.contains(bad)) break;
                failed.add(bad);
                continue;
            }
            if (!Boolean.TRUE.equals(did)) break;
            done++;
        }
        metrics.counter("tally_job_items", "job", job).increment(done);
        return done;
    }

    private final ThreadLocal<String> lastClaimed = new ThreadLocal<>();

    /** Moves due pending funds into the merchant's available balance. */
    public int releaseAvailableFunds() {
        return perRow("availability", failed -> {
            record Due(long id, String merchant, String currency, long amount, String source) {}
            List<Due> due = jdbc.query(con -> {
                        var ps = con.prepareStatement("""
                                select id, merchant_id, currency, amount, source_id from pending_funds
                                where released_at is null and available_on <= now() and not (id::text = any(?))
                                order by available_on limit 1 for update skip locked""");
                        ps.setArray(1, con.createArrayOf("text", failed.toArray()));
                        return ps;
                    },
                    (rs, i) -> new Due(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5)));
            if (due.isEmpty()) return false;
            Due d = due.get(0);
            lastClaimed.set(String.valueOf(d.id()));
            ledger.post("funds_available", "payment_intent", d.source(), LedgerWriter.move(
                    accounts.merchant(d.merchant(), AccountKind.MERCHANT_PENDING, d.currency()),
                    accounts.merchant(d.merchant(), AccountKind.MERCHANT_AVAILABLE, d.currency()), d.amount()));
            jdbc.update("update pending_funds set released_at = now() where id = ?", d.id());
            var obj = tally.core.Json.object().put("object", "balance_transaction").put("source", d.source())
                    .put("amount", d.amount()).put("currency", d.currency());
            events.emit(d.merchant(), "balance.available", obj);
            return true;
        });
    }

    /** Completes payouts that reached their arrival time; failed ones are reversed. */
    public int settlePayouts() {
        return perRow("payouts", failed -> {
            List<Repo.Payout> due = jdbc.query(con -> {
                var ps = con.prepareStatement("""
                        select * from payouts where status = 'in_transit' and arrival_at <= now()
                        and not (id = any(?))
                        order by arrival_at limit 1 for update skip locked""");
                ps.setArray(1, con.createArrayOf("text", failed.toArray()));
                return ps;
            }, Repo.PAYOUT);
            if (due.isEmpty()) return false;
            Repo.Payout p = due.get(0);
            lastClaimed.set(p.id());
            String cur = p.currency();
            if (p.destination().equals(MoneyMovement.FAILING_DESTINATION)) {
                jdbc.update("update payouts set status = 'failed', version = version + 1, updated_at = now() where id = ?", p.id());
                ledger.post("payout_failed", "payout", p.id(), LedgerWriter.move(
                        accounts.platform(AccountKind.PAYOUTS_IN_TRANSIT, cur),
                        accounts.merchant(p.merchantId(), AccountKind.MERCHANT_AVAILABLE, cur), p.amount()));
                events.emit(p.merchantId(), "payout.failed", Repo.view(withStatus(p, "failed")));
            } else {
                jdbc.update("update payouts set status = 'paid', version = version + 1, updated_at = now() where id = ?", p.id());
                ledger.post("payout_paid", "payout", p.id(), LedgerWriter.move(
                        accounts.platform(AccountKind.PAYOUTS_IN_TRANSIT, cur),
                        accounts.platform(AccountKind.BANK_CASH, cur), p.amount()));
                events.emit(p.merchantId(), "payout.paid", Repo.view(withStatus(p, "paid")));
            }
            return true;
        });
    }

    private static Repo.Payout withStatus(Repo.Payout p, String status) {
        return new Repo.Payout(p.id(), p.merchantId(), p.amount(), p.currency(), p.destination(), status, p.arrivalAt(),
                p.metadata(), p.createdAt());
    }

    /** Settles stale pending processor attempts (I6). */
    public int reconcile() {
        List<String> stale = jdbc.queryForList("""
                select id from processor_attempts where status = 'pending'
                and created_at < now() - make_interval(secs => ?) order by created_at limit 100""",
                String.class, props.getReconcileAfter().toMillis() / 1000.0);
        int done = 0;
        for (String id : stale) {
            try {
                if (payments.reconcile(id)) done++;
            } catch (RuntimeException e) {
                log.warn("reconcile {} failed", id, e);
            }
        }
        return done;
    }

    /** The processor pays out what it owes: processor_receivable moves into bank_cash. */
    public int settleProcessor() {
        return tx.run(() -> {
            Boolean got = jdbc.queryForObject("select pg_try_advisory_xact_lock(?)", Boolean.class, SETTLEMENT_LOCK);
            if (!Boolean.TRUE.equals(got)) return 0;
            int n = 0;
            for (String cur : tally.core.Money.CURRENCIES) {
                long owed = accounts.platformBalance(AccountKind.PROCESSOR_RECEIVABLE, cur);
                if (owed <= 0) continue;
                ledger.post("processor_settlement", "settlement", cur + "-" + System.currentTimeMillis(), LedgerWriter.move(
                        accounts.platform(AccountKind.BANK_CASH, cur), accounts.platform(AccountKind.PROCESSOR_RECEIVABLE, cur), owed));
                n++;
            }
            metrics.counter("tally_job_items", "job", "settlement").increment(n);
            return 0; // one pass per run; never drains in a loop
        });
    }

    /**
     * Deletes idempotency keys past their TTL, but never one stopped midway: its next retry must
     * resume it rather than start a second operation (found in review, see CHANGELOG).
     */
    public int reapKeys() {
        return jdbc.update("""
                delete from idempotency_keys where created_at < now() - make_interval(secs => ?)
                and (locked_at is null or locked_at < now() - make_interval(secs => ?))
                and recovery_point in ('finished', 'started')""",
                props.getKeyTtl().toMillis() / 1000.0, props.getLockTimeout().toMillis() / 1000.0);
    }
}
