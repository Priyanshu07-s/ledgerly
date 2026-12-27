package com.ledgerly.ledger;

/**
 * Shared constants for the core ledger schema and seeded accounts.
 */
public final class LedgerConstants {

    /**
     * Fixed primary key of the seeded system funding account in V1__init.sql.
     * It is the only account allowed to go negative and has no cached balance row.
     */
    public static final long SYSTEM_FUNDING_ACCOUNT_ID = 1L;
    public static final String SYSTEM_OWNER_CLIENT_ID = "system";
    public static final String SYSTEM_FUNDING_CURRENCY = "USD";

    private LedgerConstants() {
    }
}
