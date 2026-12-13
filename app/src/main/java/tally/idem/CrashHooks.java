package tally.idem;

import org.springframework.stereotype.Component;
import tally.TallyProperties;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Test-only crash injection. Production code calls {@link #point(String)} at every phase
 * boundary; it does nothing unless crash hooks are enabled and a test armed that point.
 * An armed point fires once, simulating the process dying right there: nothing after it
 * runs, the idempotency key stays locked, and an open transaction rolls back.
 */
@Component
public class CrashHooks {
    public static final class InjectedCrash extends RuntimeException {
        public InjectedCrash(String point) { super("injected crash at " + point, null, false, false); }
    }

    private final boolean enabled;
    private final Set<String> armed = ConcurrentHashMap.newKeySet();

    public CrashHooks(TallyProperties props) {
        this.enabled = props.isCrashHooksEnabled();
    }

    public void point(String name) {
        if (enabled && armed.remove(name)) throw new InjectedCrash(name);
    }

    public void arm(String name) {
        if (!enabled) throw new IllegalStateException("crash hooks are disabled");
        armed.add(name);
    }

    public void disarmAll() { armed.clear(); }
}
