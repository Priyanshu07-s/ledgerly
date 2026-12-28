package com.ledgerly.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Seed passwords bound exclusively from environment variables.
 */
@ConfigurationProperties(prefix = "ledgerly.security.seed")
public class SeedUsersProperties {

    private String adminPassword;
    private String analystPassword;
    private String clientPassword;

    public String getAdminPassword() {
        return adminPassword;
    }

    public void setAdminPassword(String adminPassword) {
        this.adminPassword = adminPassword;
    }

    public String getAnalystPassword() {
        return analystPassword;
    }

    public void setAnalystPassword(String analystPassword) {
        this.analystPassword = analystPassword;
    }

    public String getClientPassword() {
        return clientPassword;
    }

    public void setClientPassword(String clientPassword) {
        this.clientPassword = clientPassword;
    }
}
