package tally.processor;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import tally.TallyProperties;
import tally.core.Json;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Talks to the card processor. Every call carries a processor idempotency key that Tally
 * stores before calling, so repeating a call (after a crash, a timeout, or from the
 * reconciler) can never charge twice. Anything other than a clear answer is Ambiguous:
 * the charge may or may not have happened, and only a later lookup can tell.
 */
@Component
public class ProcessorClient {

    public sealed interface Outcome permits Approved, Declined, Ambiguous, NotFound {}
    public record Approved(String processorId) implements Outcome {}
    public record Declined(String code) implements Outcome {}
    public record Ambiguous(String reason) implements Outcome {}
    /** Only from lookups: the processor never recorded this key. */
    public record NotFound() implements Outcome {}

    private final HttpClient http;
    private final TallyProperties props;
    private final MeterRegistry metrics;

    public ProcessorClient(TallyProperties props, MeterRegistry metrics) {
        this.props = props;
        this.metrics = metrics;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .version(HttpClient.Version.HTTP_1_1)
                .build();
    }

    public Outcome charge(String key, long amount, String currency, String paymentMethod, boolean capture) {
        ObjectNode b = Json.object();
        b.put("key", key);
        b.put("amount", amount);
        b.put("currency", currency);
        b.put("payment_method", paymentMethod);
        b.put("capture", capture);
        return post("charge", "/charges", b);
    }

    public Outcome capture(String key, String chargeKey, long amount) {
        ObjectNode b = Json.object();
        b.put("key", key);
        b.put("charge_key", chargeKey);
        b.put("amount", amount);
        return post("capture", "/captures", b);
    }

    public Outcome refund(String key, String chargeKey, long amount) {
        ObjectNode b = Json.object();
        b.put("key", key);
        b.put("charge_key", chargeKey);
        b.put("amount", amount);
        return post("refund", "/refunds", b);
    }

    /** Asks what the processor recorded for a key: Approved, Declined, NotFound or Ambiguous. */
    public Outcome lookup(String kind, String key) {
        String path = switch (kind) {
            case "charge" -> "/charges/";
            case "capture" -> "/captures/";
            case "refund" -> "/refunds/";
            default -> throw new IllegalArgumentException(kind);
        };
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.getProcessorUrl() + path + key))
                .timeout(props.getProcessorTimeout()).GET().build();
        return send(kind + "_lookup", req, true);
    }

    private Outcome post(String kind, String path, ObjectNode body) {
        HttpRequest req = HttpRequest.newBuilder(URI.create(props.getProcessorUrl() + path))
                .timeout(props.getProcessorTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build();
        return send(kind, req, false);
    }

    private Outcome send(String kind, HttpRequest req, boolean lookup) {
        Outcome o;
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            o = switch (res.statusCode()) {
                case 200 -> new Approved(field(res.body(), "id"));
                case 402 -> new Declined(field(res.body(), "decline_code"));
                case 404 -> lookup ? new NotFound() : new Ambiguous("http 404");
                default -> new Ambiguous("http " + res.statusCode());
            };
        } catch (IOException e) {
            o = new Ambiguous(e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            o = new Ambiguous("interrupted");
        }
        metrics.counter("tally_processor_calls", "kind", kind, "outcome", o.getClass().getSimpleName().toLowerCase()).increment();
        return o;
    }

    private static String field(String body, String name) {
        try {
            JsonNode n = Json.MAPPER.readTree(body);
            return n.path(name).asText(null);
        } catch (IOException e) {
            return null;
        }
    }
}
