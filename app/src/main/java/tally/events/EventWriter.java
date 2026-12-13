package tally.events;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tally.core.Ids;
import tally.core.Json;

import java.time.Instant;

/**
 * The transactional outbox (I7). An event and its pending deliveries are inserted in the
 * caller's transaction, next to the state change they describe: no commit, no event;
 * commit, guaranteed event. The dispatcher sends them later.
 */
@Component
public class EventWriter {
    private final JdbcTemplate jdbc;

    public EventWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public String emit(String merchantId, String type, ObjectNode object) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("events must be written inside the transaction that caused them");
        }
        String id = Ids.next("evt");
        ObjectNode payload = Json.object();
        payload.put("id", id);
        payload.put("object", "event");
        payload.put("type", type);
        payload.put("created", Instant.now().getEpochSecond());
        payload.putObject("data").set("object", object.deepCopy());
        jdbc.update("insert into events (id, merchant_id, type, payload) values (?, ?, ?, ?)",
                id, merchantId, type, payload.toString());
        jdbc.update("""
                insert into deliveries (event_id, endpoint_id, status)
                select ?, id, 'pending' from webhook_endpoints
                where merchant_id = ? and status = 'enabled' and (? = any(enabled_events) or '*' = any(enabled_events))""",
                id, merchantId, type);
        return id;
    }
}
