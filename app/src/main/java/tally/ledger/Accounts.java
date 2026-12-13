package tally.ledger;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tally.db.Tx;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Looks up (and lazily creates) ledger accounts. Creation runs in its own transaction so a
 * cached account id can never point at a row that a caller's rollback erased.
 */
@Component
public class Accounts {
    public record Account(long id, AccountKind kind, String currency, boolean tracksBalance) {}

    public static final String PLATFORM_OWNER = "platform";

    private final JdbcTemplate jdbc;
    private final Tx tx;
    private final Map<String, Account> cache = new ConcurrentHashMap<>();

    public Accounts(JdbcTemplate jdbc, Tx tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public Account merchant(String merchantId, AccountKind kind, String currency) {
        if (!kind.merchantOwned) throw new IllegalArgumentException(kind + " is a platform account");
        return get("merchant", merchantId, kind, currency);
    }

    public Account platform(AccountKind kind, String currency) {
        if (kind.merchantOwned) throw new IllegalArgumentException(kind + " is a merchant account");
        return get("platform", PLATFORM_OWNER, kind, currency);
    }

    private Account get(String ownerType, String ownerId, AccountKind kind, String currency) {
        String cacheKey = ownerType + "/" + ownerId + "/" + kind.dbName + "/" + currency;
        Account cached = cache.get(cacheKey);
        if (cached != null) return cached;
        // Read on the caller's connection: no second connection on the hot path. Accounts are only
        // ever inserted by merchant creation or the REQUIRES_NEW fallback below, never in a
        // transaction that posts, so a row visible here is committed and safe to cache.
        List<Account> existing = jdbc.query(
                "select id, tracks_balance from accounts where owner_type = ? and owner_id = ? and kind = ? and currency = ?",
                (rs, i) -> new Account(rs.getLong(1), kind, currency, rs.getBoolean(2)), ownerType, ownerId, kind.dbName, currency);
        if (!existing.isEmpty()) {
            cache.put(cacheKey, existing.get(0));
            return existing.get(0);
        }
        Account a = tx.runNew(() -> {
            jdbc.update("""
                    insert into accounts (owner_type, owner_id, kind, currency, normal_side, has_floor, tracks_balance)
                    values (?, ?, ?, ?, ?, ?, ?) on conflict (owner_type, owner_id, kind, currency) do nothing""",
                    ownerType, ownerId, kind.dbName, currency,
                    kind.normalSide == AccountKind.Side.DEBIT ? "debit" : "credit", kind.hasFloor, kind.merchantOwned);
            return jdbc.queryForObject(
                    "select id, tracks_balance from accounts where owner_type = ? and owner_id = ? and kind = ? and currency = ?",
                    (rs, i) -> new Account(rs.getLong(1), kind, currency, rs.getBoolean(2)),
                    ownerType, ownerId, kind.dbName, currency);
        });
        cache.put(cacheKey, a);
        return a;
    }

    /**
     * Creates every platform account up front. Lazy creation runs in its own transaction and so
     * needs a second pool connection while the caller holds one; under a burst of first-time
     * payments that can exhaust the pool. Eager creation keeps the lazy path a cold fallback.
     */
    @jakarta.annotation.PostConstruct
    void createPlatformAccounts() {
        for (String cur : tally.core.Money.CURRENCIES) {
            for (AccountKind k : AccountKind.values()) if (!k.merchantOwned) platform(k, cur);
        }
    }

    /** Creates a new merchant's accounts in the caller's transaction (they commit with the merchant). */
    public void createMerchantAccounts(String merchantId) {
        for (String cur : tally.core.Money.CURRENCIES) {
            for (AccountKind k : AccountKind.values()) {
                if (!k.merchantOwned) continue;
                jdbc.update("""
                        insert into accounts (owner_type, owner_id, kind, currency, normal_side, has_floor, tracks_balance)
                        values ('merchant', ?, ?, ?, ?, ?, true) on conflict (owner_type, owner_id, kind, currency) do nothing""",
                        merchantId, k.dbName, cur, k.normalSide == AccountKind.Side.DEBIT ? "debit" : "credit", k.hasFloor);
            }
        }
    }

    /** Natural balance (positive = funds held) of a merchant account, from the running balance. */
    public long merchantBalance(String merchantId, AccountKind kind, String currency) {
        Long raw = jdbc.query(
                "select balance from accounts where owner_type = 'merchant' and owner_id = ? and kind = ? and currency = ?",
                rs -> rs.next() ? rs.getLong(1) : 0L, merchantId, kind.dbName, currency);
        return kind.normalSide.sign * (raw == null ? 0L : raw);
    }

    /** Natural balance of a platform account, computed from its postings (it has no running balance). */
    public long platformBalance(AccountKind kind, String currency) {
        Long raw = jdbc.queryForObject("""
                select coalesce(sum(p.amount), 0) from postings p join accounts a on a.id = p.account_id
                where a.owner_type = 'platform' and a.kind = ? and a.currency = ?""",
                Long.class, kind.dbName, currency);
        return kind.normalSide.sign * (raw == null ? 0L : raw);
    }

    public void clearCache() { cache.clear(); }
}
