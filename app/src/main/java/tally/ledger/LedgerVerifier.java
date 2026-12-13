package tally.ledger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Re-derives every ledger invariant from raw data. Used by `tally verify-ledger`, the admin
 * API, and after every property-test run. An empty report means the books are consistent.
 */
@Component
public class LedgerVerifier {
    private final JdbcTemplate jdbc;

    public LedgerVerifier(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<String> verify() {
        List<String> problems = new ArrayList<>();

        // I3: each entry balances per currency.
        jdbc.query("""
                select entry_id, currency, sum(amount) from postings
                group by entry_id, currency having sum(amount) <> 0 limit 20""",
                rs -> { problems.add("I3 entry " + rs.getLong(1) + " unbalanced in " + rs.getString(2) + " by " + rs.getLong(3)); });

        // I3 (global): the whole ledger sums to zero per currency.
        jdbc.query("select currency, sum(amount) from postings group by currency having sum(amount) <> 0",
                rs -> { problems.add("I3 ledger total in " + rs.getString(1) + " is " + rs.getLong(2)); });

        // I9: running balances equal the sum of postings.
        jdbc.query("""
                select a.id, a.kind, a.balance, coalesce(p.s, 0) from accounts a
                left join (select account_id, sum(amount) s from postings group by account_id) p on p.account_id = a.id
                where a.tracks_balance and a.balance <> coalesce(p.s, 0) limit 20""",
                rs -> { problems.add("I9 account " + rs.getLong(1) + " (" + rs.getString(2) + ") stores " + rs.getLong(3)
                        + " but postings sum to " + rs.getLong(4)); });

        // I4: no floored account is below zero (credit-normal: raw balance must be <= 0).
        jdbc.query("""
                select id, kind, balance from accounts where has_floor and
                ((normal_side = 'credit' and balance > 0) or (normal_side = 'debit' and balance < 0)) limit 20""",
                rs -> { problems.add("I4 account " + rs.getLong(1) + " (" + rs.getString(2) + ") below floor: " + rs.getLong(3)); });

        // Captured amounts on payment intents equal what the ledger booked as captured.
        jdbc.query("""
                select pi.id, pi.amount_captured, coalesce(l.s, 0) from payment_intents pi
                left join (select e.ref_id, sum(p.amount) s from journal_entries e
                           join postings p on p.entry_id = e.id
                           join accounts a on a.id = p.account_id and a.kind = 'processor_receivable'
                           where e.kind = 'payment_captured' group by e.ref_id) l on l.ref_id = pi.id
                where pi.amount_captured <> coalesce(l.s, 0) limit 20""",
                rs -> { problems.add("capture " + rs.getString(1) + " says " + rs.getLong(2) + " but ledger booked " + rs.getLong(3)); });

        // Refund bookkeeping: amount_refunded = pending + succeeded refunds.
        jdbc.query("""
                select pi.id, pi.amount_refunded, coalesce(r.s, 0) from payment_intents pi
                left join (select payment_intent_id, sum(amount) s from refunds
                           where status in ('pending', 'succeeded') group by payment_intent_id) r on r.payment_intent_id = pi.id
                where pi.amount_refunded <> coalesce(r.s, 0) limit 20""",
                rs -> { problems.add("refunds of " + rs.getString(1) + ": intent says " + rs.getLong(2) + ", refunds sum " + rs.getLong(3)); });

        // Every capture that left the merchant anything has exactly one pending-funds row of (amount - fee).
        jdbc.query("""
                select pi.id from payment_intents pi left join pending_funds f on f.source_id = pi.id
                where pi.amount_captured > 0 group by pi.id, pi.amount_captured, pi.fee
                having count(f.id) <> (case when pi.amount_captured > pi.fee then 1 else 0 end)
                    or coalesce(sum(f.amount), 0) <> pi.amount_captured - pi.fee limit 20""",
                rs -> { problems.add("pending funds for " + rs.getString(1) + " do not match the capture"); });

        return problems;
    }
}
