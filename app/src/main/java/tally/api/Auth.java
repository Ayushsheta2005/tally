package tally.api;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tally.TallyProperties;
import tally.core.ApiException;
import tally.core.Ids;
import tally.core.Json;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * API keys: {@code Authorization: Bearer tk_...}. Only a SHA-256 hash and the last four
 * characters are stored; a leaked database does not leak usable keys.
 */
@Component
public class Auth {
    public static final String ADMIN_KEY_ID = "key_admin";

    public record Principal(String apiKeyId, String merchantId, String role) {
        public boolean admin() { return role.equals("admin"); }
    }

    private final JdbcTemplate jdbc;
    private final TallyProperties props;
    private final RateLimiter limiter;
    private final Map<String, Principal> cache = new ConcurrentHashMap<>();

    public Auth(JdbcTemplate jdbc, TallyProperties props, RateLimiter limiter) {
        this.jdbc = jdbc;
        this.props = props;
        this.limiter = limiter;
    }

    @PostConstruct
    void bootstrapAdmin() {
        String key = props.getAdminKey();
        jdbc.update("""
                insert into api_keys (id, merchant_id, role, secret_hash, last4, api_version) values (?, null, 'admin', ?, ?, ?)
                on conflict (id) do update set secret_hash = excluded.secret_hash, last4 = excluded.last4""",
                ADMIN_KEY_ID, Json.sha256(key), key.substring(key.length() - 4), props.getApiVersion());
    }

    public Principal authenticate(HttpServletRequest req) {
        String h = req.getHeader("Authorization");
        if (h == null || !h.startsWith("Bearer ")) {
            throw ApiException.unauthorized("You did not provide an API key. Use 'Authorization: Bearer <key>'.");
        }
        String secret = h.substring(7).trim();
        String hash = Json.sha256(secret);
        Principal p = cache.get(hash);
        if (p == null) {
            List<Principal> rows = jdbc.query(
                    "select id, merchant_id, role from api_keys where secret_hash = ? and revoked_at is null",
                    (rs, i) -> new Principal(rs.getString(1), rs.getString(2), rs.getString(3)), hash);
            if (rows.isEmpty()) throw ApiException.unauthorized("Invalid API key provided.");
            p = rows.get(0);
            cache.put(hash, p);
        }
        if (!limiter.tryAcquire(p.apiKeyId())) throw ApiException.rateLimited();
        return p;
    }

    public static Principal requireMerchant(Principal p) {
        if (p.merchantId() == null) throw ApiException.forbidden("This endpoint needs a merchant API key.");
        return p;
    }

    public static Principal requireAdmin(Principal p) {
        if (!p.admin()) throw ApiException.forbidden("This endpoint needs the platform admin key.");
        return p;
    }

    /** Creates a merchant and its first API key. Returns the secret, shown only once. */
    public String createMerchantKey(String merchantId) {
        String secret = "tk_" + Ids.random(32);
        jdbc.update("insert into api_keys (id, merchant_id, role, secret_hash, last4, api_version) values (?, ?, 'merchant', ?, ?, ?)",
                Ids.next("key"), merchantId, Json.sha256(secret), secret.substring(secret.length() - 4), props.getApiVersion());
        return secret;
    }
}
