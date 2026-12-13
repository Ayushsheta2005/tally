package tally.payments;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tally.TallyProperties;
import tally.core.ApiException;
import tally.core.Ids;
import tally.core.Json;
import tally.core.Money;
import tally.core.Params;
import tally.events.EventWriter;
import tally.idem.ApiResponse;
import tally.idem.IdemContext;
import tally.ledger.AccountKind;
import tally.ledger.Accounts;
import tally.ledger.LedgerWriter;

/** Transfers between merchants and payouts to a merchant's bank. Neither calls the processor. */
@Service
public class MoneyMovement {
    /** Payouts to this destination fail when they arrive (to exercise the reversal path). */
    public static final String FAILING_DESTINATION = "bank_fail";

    private final JdbcTemplate jdbc;
    private final Accounts accounts;
    private final LedgerWriter ledger;
    private final EventWriter events;
    private final Repo repo;
    private final TallyProperties props;

    public MoneyMovement(JdbcTemplate jdbc, Accounts accounts, LedgerWriter ledger, EventWriter events, Repo repo,
                         TallyProperties props) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.ledger = ledger;
        this.events = events;
        this.repo = repo;
        this.props = props;
    }

    public ApiResponse transfer(String merchantId, Params p, IdemContext ctx) {
        long amount = p.requireAmount("amount");
        String currency = Money.currency(p.optString("currency"), "currency");
        String destination = p.requireString("destination");
        String metadata = p.metadataJson();
        if (destination.equals(merchantId)) throw ApiException.invalid("transfer_to_self", "Cannot transfer to yourself.", "destination");
        return ctx.finish(() -> {
            Integer exists = jdbc.queryForObject("select count(*) from merchants where id = ?", Integer.class, destination);
            if (exists == null || exists == 0) throw ApiException.notFound("merchant", destination);
            String id = Ids.next("tr");
            jdbc.update("""
                    insert into transfers (id, merchant_id, destination_merchant, amount, currency, metadata)
                    values (?, ?, ?, ?, ?, ?::jsonb)""", id, merchantId, destination, amount, currency, metadata);
            ledger.post("transfer", "transfer", id, LedgerWriter.move(
                    accounts.merchant(merchantId, AccountKind.MERCHANT_AVAILABLE, currency),
                    accounts.merchant(destination, AccountKind.MERCHANT_AVAILABLE, currency), amount));
            ObjectNode view = transferView(id);
            events.emit(merchantId, "transfer.created", view);
            events.emit(destination, "transfer.received", view);
            return ApiResponse.ok(view);
        });
    }

    public ObjectNode transferView(String id) {
        return jdbc.queryForObject("select * from transfers where id = ?", (rs, i) -> {
            ObjectNode n = Json.object();
            n.put("id", rs.getString("id"));
            n.put("object", "transfer");
            n.put("amount", rs.getLong("amount"));
            n.put("currency", rs.getString("currency"));
            n.put("source", rs.getString("merchant_id"));
            n.put("destination", rs.getString("destination_merchant"));
            n.set("metadata", Json.parse(rs.getString("metadata")));
            n.put("created", rs.getTimestamp("created_at").toInstant().getEpochSecond());
            return n;
        }, id);
    }

    public ApiResponse payout(String merchantId, Params p, IdemContext ctx) {
        long amount = p.requireAmount("amount");
        String currency = Money.currency(p.optString("currency"), "currency");
        String destination = p.optString("destination");
        if (destination == null) destination = "bank_default";
        String metadata = p.metadataJson();
        final String dest = destination;
        return ctx.finish(() -> {
            String id = Ids.next("po");
            jdbc.update("""
                    insert into payouts (id, merchant_id, amount, currency, destination, status, arrival_at, metadata)
                    values (?, ?, ?, ?, ?, 'in_transit', now() + make_interval(secs => ?), ?::jsonb)""",
                    id, merchantId, amount, currency, dest, props.getPayoutDelay().toMillis() / 1000.0, metadata);
            ledger.post("payout_created", "payout", id, LedgerWriter.move(
                    accounts.merchant(merchantId, AccountKind.MERCHANT_AVAILABLE, currency),
                    accounts.platform(AccountKind.PAYOUTS_IN_TRANSIT, currency), amount));
            ObjectNode view = Repo.view(repo.payout(merchantId, id));
            events.emit(merchantId, "payout.created", view);
            return ApiResponse.ok(view);
        });
    }
}
