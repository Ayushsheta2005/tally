package tally.payments;

import java.util.Map;
import java.util.Set;

/**
 * The payment intent state machine (I8). Anything not in this table is rejected.
 *
 * <pre>
 * requires_confirmation ─confirm─▶ processing ─approved (automatic)─▶ succeeded
 *          │                           ├─approved (manual)─▶ requires_capture ─capture─▶ succeeded
 *          │                           │                                        └─cancel─▶ canceled
 *          │                           └─declined─▶ failed
 *          └─cancel─▶ canceled
 * </pre>
 */
public final class PaymentStates {
    public static final String REQUIRES_CONFIRMATION = "requires_confirmation";
    public static final String PROCESSING = "processing";
    public static final String REQUIRES_CAPTURE = "requires_capture";
    public static final String SUCCEEDED = "succeeded";
    public static final String FAILED = "failed";
    public static final String CANCELED = "canceled";

    static final Map<String, Set<String>> ALLOWED = Map.of(
            REQUIRES_CONFIRMATION, Set.of(PROCESSING, CANCELED),
            PROCESSING, Set.of(SUCCEEDED, REQUIRES_CAPTURE, FAILED),
            REQUIRES_CAPTURE, Set.of(SUCCEEDED, CANCELED),
            SUCCEEDED, Set.of(),
            FAILED, Set.of(),
            CANCELED, Set.of());

    private PaymentStates() {}

    public static boolean allowed(String from, String to) {
        Set<String> next = ALLOWED.get(from);
        return next != null && next.contains(to);
    }

    public static void check(String from, String to) {
        if (!allowed(from, to)) throw new IllegalStateException("illegal payment intent transition " + from + " -> " + to);
    }

    public static boolean terminal(String s) {
        return ALLOWED.getOrDefault(s, Set.of()).isEmpty();
    }
}
