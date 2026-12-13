package tally.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import tally.core.ApiException;
import tally.core.Ids;
import tally.core.Json;
import tally.core.Params;
import tally.idem.ApiResponse;
import tally.idem.IdemContext;

import java.net.URI;
import java.sql.Array;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Webhook endpoint management: create, rotate secret, enable, replay. */
@Component
public class WebhookEndpoints {
    public record Endpoint(String id, String merchantId, String url, List<String> events, String status, java.sql.Timestamp createdAt) {}

    public static final RowMapper<Endpoint> MAPPER = (rs, i) -> new Endpoint(rs.getString("id"), rs.getString("merchant_id"),
            rs.getString("url"), list(rs.getArray("enabled_events")), rs.getString("status"), rs.getTimestamp("created_at"));

    private final JdbcTemplate jdbc;

    public WebhookEndpoints(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private static List<String> list(Array a) throws SQLException {
        List<String> out = new ArrayList<>();
        for (Object o : (Object[]) a.getArray()) out.add((String) o);
        return out;
    }

    public static ObjectNode view(Endpoint e) {
        ObjectNode n = Json.object();
        n.put("id", e.id());
        n.put("object", "webhook_endpoint");
        n.put("url", e.url());
        ArrayNode arr = n.putArray("enabled_events");
        e.events().forEach(arr::add);
        n.put("status", e.status());
        n.put("created", e.createdAt().toInstant().getEpochSecond());
        return n;
    }

    public ApiResponse create(String merchantId, Params p, IdemContext ctx) {
        String url = p.requireString("url");
        try {
            URI u = URI.create(url);
            if (u.getScheme() == null || !(u.getScheme().equals("http") || u.getScheme().equals("https")) || u.getHost() == null) {
                throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) {
            throw ApiException.invalid("url_invalid", "url must be an absolute http(s) URL.", "url");
        }
        List<String> types = new ArrayList<>();
        JsonNode ev = p.raw().get("enabled_events");
        if (ev == null || ev.isNull()) {
            types.add("*");
        } else if (ev.isArray() && !ev.isEmpty()) {
            ev.forEach(t -> types.add(t.asText()));
        } else {
            throw ApiException.invalid("enabled_events_invalid", "enabled_events must be a non-empty array.", "enabled_events");
        }
        return ctx.finish(() -> {
            String id = Ids.next("we");
            String secret = "whsec_" + Ids.random(32);
            jdbc.update("insert into webhook_endpoints (id, merchant_id, url, secret, enabled_events, status) values (?, ?, ?, ?, ?, 'enabled')",
                    ps -> {
                        ps.setString(1, id);
                        ps.setString(2, merchantId);
                        ps.setString(3, url);
                        ps.setString(4, secret);
                        ps.setArray(5, ps.getConnection().createArrayOf("text", types.toArray()));
                    });
            ObjectNode v = view(get(merchantId, id));
            v.put("secret", secret); // returned once, at creation
            return ApiResponse.ok(v);
        });
    }

    public Endpoint get(String merchantId, String id) {
        List<Endpoint> l = jdbc.query("select * from webhook_endpoints where id = ? and merchant_id = ?", MAPPER, id, merchantId);
        if (l.isEmpty()) throw ApiException.notFound("webhook_endpoint", id);
        return l.get(0);
    }

    /** New secret now; the old one keeps signing alongside it until it expires. */
    public ApiResponse rotate(String merchantId, String id, Params p, IdemContext ctx) {
        long expiresIn = p.optAmount("expires_in") == null ? 86_400 : p.optAmount("expires_in");
        return ctx.finish(() -> {
            get(merchantId, id);
            String secret = "whsec_" + Ids.random(32);
            jdbc.update("""
                    update webhook_endpoints set previous_secret = secret, secret = ?,
                           previous_expires_at = now() + make_interval(secs => ?) where id = ?""", secret, (double) expiresIn, id);
            ObjectNode v = view(get(merchantId, id));
            v.put("secret", secret);
            return ApiResponse.ok(v);
        });
    }

    public ApiResponse update(String merchantId, String id, Params p, IdemContext ctx) {
        String status = p.optEnum("status", null, "enabled", "disabled");
        return ctx.finish(() -> {
            get(merchantId, id);
            if (status != null) {
                jdbc.update("update webhook_endpoints set status = ?, failing_since = null where id = ?", status, id);
            }
            return ApiResponse.ok(view(get(merchantId, id)));
        });
    }

    /** Queues new deliveries of past events (e.g. after an outage on the receiver's side). */
    public ApiResponse replay(String merchantId, String id, Params p, IdemContext ctx) {
        Long since = p.optAmount("since");
        if (since == null) throw ApiException.missing("since");
        return ctx.finish(() -> {
            Endpoint e = get(merchantId, id);
            if (!e.status().equals("enabled")) throw ApiException.invalid("endpoint_disabled", "Enable the endpoint before replaying.", null);
            int n = jdbc.update("""
                    insert into deliveries (event_id, endpoint_id, status)
                    select ev.id, w.id, 'pending' from events ev join webhook_endpoints w on w.id = ?
                    where ev.merchant_id = ? and ev.created_at >= to_timestamp(?)
                      and (ev.type = any(w.enabled_events) or '*' = any(w.enabled_events))""",
                    id, merchantId, (double) since);
            ObjectNode out = Json.object();
            out.put("object", "replay");
            out.put("webhook_endpoint", id);
            out.put("queued", n);
            return ApiResponse.ok(out);
        });
    }
}
