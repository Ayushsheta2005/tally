package tally.ledger;

/**
 * The chart of accounts. Postings are signed (debit +, credit −). A "credit-normal" account
 * holds money owed to someone, so its natural balance is negative in raw posting terms.
 */
public enum AccountKind {
    /** Captured funds not yet available to the merchant. */
    MERCHANT_PENDING("merchant_pending", true, Side.CREDIT, true),
    /** Funds the merchant can refund from, transfer or pay out. */
    MERCHANT_AVAILABLE("merchant_available", true, Side.CREDIT, true),
    /** What the processor owes the platform for captured charges. */
    PROCESSOR_RECEIVABLE("processor_receivable", false, Side.DEBIT, false),
    /** The platform's fee income. */
    PLATFORM_FEE_REVENUE("platform_fee_revenue", false, Side.CREDIT, false),
    /** The (simulated) settlement bank account. */
    BANK_CASH("bank_cash", false, Side.DEBIT, false),
    /** Payouts sent to merchants' banks but not confirmed yet. */
    PAYOUTS_IN_TRANSIT("payouts_in_transit", false, Side.CREDIT, false),
    /** Refunds reserved from a merchant's balance while the processor call is in flight. */
    REFUNDS_IN_FLIGHT("refunds_in_flight", false, Side.CREDIT, false);

    public enum Side {
        DEBIT(1), CREDIT(-1);
        public final int sign;
        Side(int sign) { this.sign = sign; }
    }

    public final String dbName;
    public final boolean merchantOwned;
    public final Side normalSide;
    /** If true, the account's natural balance may never go below zero. */
    public final boolean hasFloor;

    AccountKind(String dbName, boolean merchantOwned, Side normalSide, boolean hasFloor) {
        this.dbName = dbName;
        this.merchantOwned = merchantOwned;
        this.normalSide = normalSide;
        this.hasFloor = hasFloor;
    }

    public static AccountKind fromDb(String name) {
        for (AccountKind k : values()) if (k.dbName.equals(name)) return k;
        throw new IllegalArgumentException("unknown account kind " + name);
    }
}
