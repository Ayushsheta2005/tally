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

    /** Moves due pending funds into the merchant's available balance. */
    public int releaseAvailableFunds() {
        return tx.run(() -> {
            record Due(long id, String merchant, String currency, long amount, String source) {}
            List<Due> due = jdbc.query("""
                    select id, merchant_id, currency, amount, source_id from pending_funds
                    where released_at is null and available_on <= now()
                    order by available_on limit 100 for update skip locked""",
                    (rs, i) -> new Due(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getString(5)));
            for (Due d : due) {
                ledger.post("funds_available", "payment_intent", d.source(), LedgerWriter.move(
                        accounts.merchant(d.merchant(), AccountKind.MERCHANT_PENDING, d.currency()),
                        accounts.merchant(d.merchant(), AccountKind.MERCHANT_AVAILABLE, d.currency()), d.amount()));
                jdbc.update("update pending_funds set released_at = now() where id = ?", d.id());
                var obj = tally.core.Json.object().put("object", "balance_transaction").put("source", d.source())
                        .put("amount", d.amount()).put("currency", d.currency());
                events.emit(d.merchant(), "balance.available", obj);
            }
            metrics.counter("tally_job_items", "job", "availability").increment(due.size());
            return due.size();
        });
    }

    /** Completes payouts that reached their arrival time; failed ones are reversed. */
    public int settlePayouts() {
        return tx.run(() -> {
            List<Repo.Payout> due = jdbc.query("""
                    select * from payouts where status = 'in_transit' and arrival_at <= now()
                    order by arrival_at limit 100 for update skip locked""", Repo.PAYOUT);
            for (Repo.Payout p : due) {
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
            }
            metrics.counter("tally_job_items", "job", "payouts").increment(due.size());
            return due.size();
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

    /** Deletes idempotency keys past their TTL. */
    public int reapKeys() {
        return jdbc.update("""
                delete from idempotency_keys where created_at < now() - make_interval(secs => ?)
                and (locked_at is null or locked_at < now() - make_interval(secs => ?))""",
                props.getKeyTtl().toMillis() / 1000.0, props.getLockTimeout().toMillis() / 1000.0);
    }
}
