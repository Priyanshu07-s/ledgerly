package com.ledgerly.ledger;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Enables configuration properties for the core ledger layer.
 */
@Configuration
@EnableConfigurationProperties(LedgerPaginationProperties.class)
public class LedgerConfig {
}
