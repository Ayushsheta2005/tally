package tally.core;

import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * A client-visible error. {@link #storable()} decides whether the idempotency layer may
 * cache it: an error that is the request's real outcome (a validation failure, a business
 * rule) is cached; an error that says "try again" (a conflict, a rate limit) is not.
 */
public class ApiException extends RuntimeException {
    public final int status;
    public final String type;
    public final String code;
    public final String param;
    /** Optional object attached to the error, e.g. the payment intent on a card decline. */
    public final ObjectNode object;
    public final String objectName;

    public ApiException(int status, String type, String code, String message, String param,
                        String objectName, ObjectNode object) {
        super(message);
        this.status = status;
        this.type = type;
        this.code = code;
        this.param = param;
        this.objectName = objectName;
        this.object = object;
    }

    public boolean storable() {
        return status >= 400 && status < 500 && status != 401 && status != 409 && status != 429;
    }

    public static ApiException invalid(String code, String message, String param) {
        return new ApiException(400, "invalid_request_error", code, message, param, null, null);
    }

    public static ApiException missing(String param) {
        return invalid("parameter_missing", "Missing required parameter: " + param + ".", param);
    }

    public static ApiException notFound(String what, String id) {
        return new ApiException(404, "invalid_request_error", "resource_missing",
                "No such " + what + ": '" + id + "'", "id", null, null);
    }

    public static ApiException unexpectedState(String what, String state, String action) {
        return invalid(what + "_unexpected_state",
                "This " + what.replace('_', ' ') + " is " + state + " and cannot be " + action + ".", null);
    }

    public static ApiException conflict(String code, String message) {
        return new ApiException(409, "idempotency_error", code, message, null, null, null);
    }

    public static ApiException keyReused() {
        return new ApiException(422, "idempotency_error", "idempotency_key_in_use",
                "Keys for idempotent requests can only be used with the same parameters they were first used with.",
                null, null, null);
    }

    public static ApiException unauthorized(String message) {
        return new ApiException(401, "invalid_request_error", "api_key_invalid", message, null, null, null);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(403, "invalid_request_error", "forbidden", message, null, null, null);
    }

    public static ApiException rateLimited() {
        return new ApiException(429, "rate_limit_error", "rate_limit",
                "Too many requests hit the API too quickly.", null, null, null);
    }

    public static ApiException cardError(String code, String objectName, ObjectNode object) {
        return new ApiException(402, "card_error", code, "Your card was declined.", null, objectName, object);
    }
}
