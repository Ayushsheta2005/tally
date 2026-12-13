package tally.ledger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tally.TallyProperties;
import tally.core.ApiException;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The only code that writes postings. Must run inside the caller's transaction, so the
 * ledger entry commits or rolls back together with the business change that caused it.
 *
 * <ul>
 *   <li>I3: legs must sum to zero per currency (checked here, and again by the database at COMMIT).</li>
 *   <li>I4: merchant accounts are row-locked in ascending id order (no deadlocks between opposite
 *       transfers) and their floor is checked before anything is written.</li>
 *   <li>I9: their running balance is updated in the same transaction as the postings.</li>
 *   <li>Hot platform accounts are neither locked nor updated (see ADR 005).</li>
 * </ul>
 */
@Component
public class LedgerWriter {
    public record Leg(Accounts.Account account, long amount) {}

    private final JdbcTemplate jdbc;
    private final TallyProperties props;

    public LedgerWriter(JdbcTemplate jdbc, TallyProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    public long post(String kind, String refType, String refId, List<Leg> legs) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("ledger writes must run inside a transaction");
        }
        List<Leg> nonZero = legs.stream().filter(l -> l.amount() != 0).toList();
        if (nonZero.size() < 2) throw new IllegalStateException("a journal entry needs at least two non-zero legs");

        Map<String, Long> perCurrency = new HashMap<>();
        Map<Long, Long> deltaByAccount = new LinkedHashMap<>();
        Map<Long, Accounts.Account> accountsById = new HashMap<>();
        for (Leg l : nonZero) {
            perCurrency.merge(l.account().currency(), l.amount(), Math::addExact);
            deltaByAccount.merge(l.account().id(), l.amount(), Math::addExact);
            accountsById.put(l.account().id(), l.account());
        }
        perCurrency.forEach((cur, sum) -> {
            if (sum != 0) throw new IllegalStateException("unbalanced entry " + kind + " in " + cur + ": " + sum);
        });

        // Lock the accounts whose running balance we maintain, always in ascending id order.
        List<Accounts.Account> locked = new ArrayList<>();
        for (Accounts.Account a : accountsById.values()) {
            if (a.tracksBalance() || props.isLockPlatformAccounts()) locked.add(a);
        }
        locked.sort(Comparator.comparingLong(Accounts.Account::id));
        Map<Long, Long> newBalance = new HashMap<>();
        for (Accounts.Account a : locked) {
            long current = jdbc.queryForObject("select balance from accounts where id = ? for update", Long.class, a.id());
            long next = Math.addExact(current, deltaByAccount.get(a.id()));
            if (a.kind().hasFloor && a.kind().normalSide.sign * next < 0) {
                throw new ApiException(400, "invalid_request_error", "balance_insufficient",
                        "Insufficient " + a.kind().dbName + " balance in " + a.currency() + ".", "amount", null, null);
            }
            newBalance.put(a.id(), next);
        }

        long entryId = jdbc.queryForObject(
                "insert into journal_entries (kind, ref_type, ref_id) values (?, ?, ?) returning id",
                Long.class, kind, refType, refId);
        jdbc.batchUpdate("insert into postings (entry_id, account_id, currency, amount) values (?, ?, ?, ?)",
                nonZero, nonZero.size(), (ps, leg) -> {
                    ps.setLong(1, entryId);
                    ps.setLong(2, leg.account().id());
                    ps.setString(3, leg.account().currency());
                    ps.setLong(4, leg.amount());
                });
        for (Map.Entry<Long, Long> e : newBalance.entrySet()) {
            jdbc.update("update accounts set balance = ? where id = ?", e.getValue(), e.getKey());
        }
        return entryId;
    }

    /** A debit of {@code amount} to {@code debit} and a matching credit to {@code credit}. */
    public static List<Leg> move(Accounts.Account debit, Accounts.Account credit, long amount) {
        return List.of(new Leg(debit, amount), new Leg(credit, -amount));
    }
}
