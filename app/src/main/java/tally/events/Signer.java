package tally.events;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Webhook signatures: {@code Tally-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, t + "." + body)>}.
 * During a secret rotation the header carries one v1 per active secret. Receivers must use a
 * constant-time comparison and reject timestamps outside the tolerance (replay protection).
 */
public final class Signer {
    public static final String HEADER = "Tally-Signature";

    private Signer() {}

    public static String sign(String secret, long timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] sig = mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(sig);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String header(long timestamp, String body, List<String> secrets) {
        StringBuilder sb = new StringBuilder("t=").append(timestamp);
        for (String s : secrets) sb.append(",v1=").append(sign(s, timestamp, body));
        return sb.toString();
    }

    /** Verifies a header against one secret. Returns false on any mismatch, malformed header or stale timestamp. */
    public static boolean verify(String header, String body, String secret, Duration tolerance, Instant now) {
        if (header == null) return false;
        long t = -1;
        List<String> sigs = new ArrayList<>();
        for (String part : header.split(",")) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].equals("t")) {
                try {
                    t = Long.parseLong(kv[1]);
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (kv[0].equals("v1")) {
                sigs.add(kv[1]);
            }
        }
        if (t < 0 || sigs.isEmpty()) return false;
        if (Math.abs(now.getEpochSecond() - t) > tolerance.toSeconds()) return false;
        byte[] expected = sign(secret, t, body).getBytes(StandardCharsets.UTF_8);
        boolean match = false;
        for (String s : sigs) {
            // constant-time: MessageDigest.isEqual does not short-circuit on the first differing byte
            match |= MessageDigest.isEqual(expected, s.getBytes(StandardCharsets.UTF_8));
        }
        return match;
    }
}
