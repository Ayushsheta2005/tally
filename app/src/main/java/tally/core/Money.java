package tally.core;

import java.util.Set;

/**
 * Money rules. Amounts are always integer minor units (cents, paise) — never floating point.
 * Every supported currency has two decimal places, so one rounding rule covers all of them.
 */
public final class Money {
    public static final Set<String> CURRENCIES = Set.of("usd", "inr", "eur", "gbp");

    private Money() {}

    public static String currency(String raw, String param) {
        if (raw == null || raw.isBlank()) throw ApiException.missing(param);
        String c = raw.toLowerCase();
        if (!CURRENCIES.contains(c)) {
            throw ApiException.invalid("currency_unsupported", "Unsupported currency: " + raw + ".", param);
        }
        return c;
    }

    /**
     * Fee = round_half_up(amount * bps / 10_000) + fixed, capped at the amount itself.
     * Integer arithmetic only: (amount * bps + 5_000) / 10_000 is half-up for non-negative values.
     */
    public static long fee(long amount, int basisPoints, long fixed) {
        if (amount <= 0) throw new IllegalArgumentException("amount must be positive");
        long percentage = Math.addExact(Math.multiplyExact(amount, (long) basisPoints), 5_000L) / 10_000L;
        return Math.min(amount, Math.addExact(percentage, fixed));
    }
}
