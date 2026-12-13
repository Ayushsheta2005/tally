package tally.api;

import org.springframework.stereotype.Component;
import tally.TallyProperties;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A token bucket per API key, in memory. Good enough for one instance; several instances
 * would each allow the full rate (a shared store would fix that, see ADR 008).
 */
@Component
public class RateLimiter {
    private static final class Bucket {
        double tokens;
        long lastNanos;
        Bucket(double tokens, long now) { this.tokens = tokens; this.lastNanos = now; }
    }

    private final double perSecond;
    private final int burst;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    public RateLimiter(TallyProperties props) {
        this.perSecond = props.getRateLimitPerSecond();
        this.burst = props.getRateLimitBurst();
    }

    public boolean tryAcquire(String key) {
        if (perSecond <= 0) return true;
        long now = System.nanoTime();
        Bucket b = buckets.computeIfAbsent(key, k -> new Bucket(burst, now));
        synchronized (b) {
            b.tokens = Math.min(burst, b.tokens + (now - b.lastNanos) / 1e9 * perSecond);
            b.lastNanos = now;
            if (b.tokens < 1) return false;
            b.tokens -= 1;
            return true;
        }
    }
}
