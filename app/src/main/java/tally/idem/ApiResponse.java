package tally.idem;

import com.fasterxml.jackson.databind.node.ObjectNode;
import tally.core.ApiException;
import tally.core.Json;

/** A finished HTTP response: status plus the exact JSON body (replayed byte-for-byte). */
public record ApiResponse(int status, String body) {

    public static ApiResponse ok(ObjectNode body) {
        return new ApiResponse(200, body.toString());
    }

    public static ApiResponse error(ApiException e) {
        ObjectNode err = Json.object();
        err.put("type", e.type);
        err.put("code", e.code);
        err.put("message", e.getMessage());
        if (e.param != null) err.put("param", e.param);
        if (e.object != null) err.set(e.objectName, e.object);
        ObjectNode root = Json.object();
        root.set("error", err);
        return new ApiResponse(e.status, root.toString());
    }

    public static ApiResponse internal(String code, String message, int status) {
        ObjectNode err = Json.object();
        err.put("type", "api_error");
        err.put("code", code);
        err.put("message", message);
        ObjectNode root = Json.object();
        root.set("error", err);
        return new ApiResponse(status, root.toString());
    }
}
