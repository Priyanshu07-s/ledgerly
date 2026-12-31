package com.ledgerly.ledger;

import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Configurable pagination defaults and hard caps for dashboard list endpoints.
 */
@Validated
@ConfigurationProperties(prefix = "ledgerly.pagination")
public class LedgerPaginationProperties {

    @Positive
    private int defaultPageSize = 20;

    @Positive
    private int maxPageSize = 50;

    public int getDefaultPageSize() {
        return defaultPageSize;
    }

    public void setDefaultPageSize(int defaultPageSize) {
        this.defaultPageSize = defaultPageSize;
    }

    public int getMaxPageSize() {
        return maxPageSize;
    }

    public void setMaxPageSize(int maxPageSize) {
        this.maxPageSize = maxPageSize;
    }
}
