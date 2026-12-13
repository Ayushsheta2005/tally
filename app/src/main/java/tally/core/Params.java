package tally.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Iterator;
import java.util.Map;

/** Typed access to a JSON request body with Stripe-style error messages. */
public final class Params {
    private final ObjectNode body;

    public Params(ObjectNode body) {
        this.body = body;
    }

    public ObjectNode raw() { return body; }

    public boolean has(String name) { return body.hasNonNull(name); }

    public long requireAmount(String name) {
        JsonNode n = body.get(name);
        if (n == null || n.isNull()) throw ApiException.missing(name);
        return amount(name, n);
    }

    public Long optAmount(String name) {
        JsonNode n = body.get(name);
        return n == null || n.isNull() ? null : amount(name, n);
    }

    /**
     * Largest amount accepted anywhere (Stripe's limit). Without it an approved charge whose fee
     * calculation overflows could never be booked: found in review, see CHANGELOG.
     */
    public static final long MAX_AMOUNT = 99_999_999L;

    private static long amount(String name, JsonNode n) {
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.asLong() <= 0) {
            throw ApiException.invalid("parameter_invalid_integer",
                    "Invalid " + name + ": must be a positive integer in the currency's smallest unit.", name);
        }
        if (n.asLong() > MAX_AMOUNT) {
            throw ApiException.invalid("amount_too_large", "Invalid " + name + ": at most " + MAX_AMOUNT + ".", name);
        }
        return n.asLong();
    }

    /** A unix timestamp in seconds (not money, so not subject to MAX_AMOUNT). */
    public Long optTimestamp(String name) {
        JsonNode n = body.get(name);
        if (n == null || n.isNull()) return null;
        if (!n.isIntegralNumber() || !n.canConvertToLong() || n.asLong() < 0 || n.asLong() > 253_402_300_799L) {
            throw ApiException.invalid("parameter_invalid_timestamp", "Invalid " + name + ": must be a unix timestamp in seconds.", name);
        }
        return n.asLong();
    }

    public String requireString(String name) {
        String s = optString(name);
        if (s == null || s.isBlank()) throw ApiException.missing(name);
        return s;
    }

    public String optString(String name) {
        JsonNode n = body.get(name);
        if (n == null || n.isNull()) return null;
        if (!n.isTextual()) throw ApiException.invalid("parameter_invalid_string", "Invalid " + name + ": must be a string.", name);
        return n.asText();
    }

    public String optEnum(String name, String def, String... allowed) {
        String v = optString(name);
        if (v == null) return def;
        for (String a : allowed) if (a.equals(v)) return v;
        throw ApiException.invalid("parameter_invalid_enum", "Invalid " + name + ": must be one of " + String.join(", ", allowed) + ".", name);
    }

    /** Up to 20 string keys (max 40 chars) with string values (max 500 chars). */
    public String metadataJson() {
        JsonNode n = body.get("metadata");
        if (n == null || n.isNull()) return "{}";
        if (!(n instanceof ObjectNode o)) throw ApiException.invalid("metadata_invalid", "metadata must be an object.", "metadata");
        if (o.size() > 20) throw ApiException.invalid("metadata_invalid", "metadata can have at most 20 keys.", "metadata");
        Iterator<Map.Entry<String, JsonNode>> it = o.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            if (e.getKey().length() > 40 || !e.getValue().isTextual() || e.getValue().asText().length() > 500) {
                throw ApiException.invalid("metadata_invalid",
                        "metadata keys must be at most 40 characters and values strings of at most 500.", "metadata");
            }
        }
        return o.toString();
    }
}
