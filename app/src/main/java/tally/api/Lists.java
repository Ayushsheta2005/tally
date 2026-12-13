package tally.api;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;
import tally.core.ApiException;
import tally.core.Json;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Cursor pagination, newest first. The cursor is an object id; the page boundary is the
 * (created_at, id) pair of that object, so inserts during paging never shift or repeat rows
 * the way OFFSET pagination would.
 */
@Component
public class Lists {
    private static final Set<String> TABLES = Set.of("payment_intents", "refunds", "transfers", "payouts", "events", "webhook_endpoints");

    private final JdbcTemplate jdbc;

    public Lists(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public <T> ObjectNode page(String table, String merchantId, String limitRaw, String startingAfter, String endingBefore,
                               String extraWhere, List<Object> extraArgs, RowMapper<T> mapper,
                               java.util.function.Function<T, ObjectNode> view, String url) {
        if (!TABLES.contains(table)) throw new IllegalArgumentException(table);
        int limit = 10;
        if (limitRaw != null) {
            try {
                limit = Integer.parseInt(limitRaw);
            } catch (NumberFormatException e) {
                limit = -1;
            }
            if (limit < 1 || limit > 100) throw ApiException.invalid("parameter_invalid_integer", "limit must be between 1 and 100.", "limit");
        }
        if (startingAfter != null && endingBefore != null) {
            throw ApiException.invalid("parameter_conflict", "Use only one of starting_after and ending_before.", null);
        }
        String cursor = startingAfter != null ? startingAfter : endingBefore;
        boolean backwards = endingBefore != null;

        StringBuilder sql = new StringBuilder("select * from ").append(table).append(" where merchant_id = ?");
        List<Object> args = new ArrayList<>();
        args.add(merchantId);
        if (extraWhere != null) {
            sql.append(" and ").append(extraWhere);
            args.addAll(extraArgs);
        }
        if (cursor != null) {
            sql.append(" and (created_at, id) ").append(backwards ? ">" : "<")
                    .append(" (select created_at, id from ").append(table).append(" where id = ? and merchant_id = ?)");
            args.add(cursor);
            args.add(merchantId);
        }
        sql.append(backwards ? " order by created_at asc, id asc" : " order by created_at desc, id desc").append(" limit ?");
        args.add(limit + 1);

        List<T> rows = new ArrayList<>(jdbc.query(sql.toString(), mapper, args.toArray()));
        boolean hasMore = rows.size() > limit;
        if (hasMore) rows = rows.subList(0, limit);
        if (backwards) Collections.reverse(rows);

        ObjectNode out = Json.object();
        out.put("object", "list");
        out.put("url", url);
        out.put("has_more", hasMore);
        ArrayNode data = out.putArray("data");
        for (T r : rows) data.add(view.apply(r));
        return out;
    }
}
