package com.ledgerly.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configurable security limits for login/transfer rate limiting and request body size.
 */
@ConfigurationProperties(prefix = "ledgerly.security")
public class SecurityLimitsProperties {

    private RateLimit rateLimit = new RateLimit();
    private long maxRequestBytes = 65_536L;

    public RateLimit getRateLimit() {
        return rateLimit;
    }

    public void setRateLimit(RateLimit rateLimit) {
        this.rateLimit = rateLimit;
    }

    public long getMaxRequestBytes() {
        return maxRequestBytes;
    }

    public void setMaxRequestBytes(long maxRequestBytes) {
        this.maxRequestBytes = maxRequestBytes;
    }

    public static class RateLimit {
        private int loginPerMinute = 10;
        private int transferPerMinute = 60;
        private int chatPerMinute = 20;

        public int getLoginPerMinute() {
            return loginPerMinute;
        }

        public void setLoginPerMinute(int loginPerMinute) {
            this.loginPerMinute = loginPerMinute;
        }

        public int getTransferPerMinute() {
            return transferPerMinute;
        }

        public void setTransferPerMinute(int transferPerMinute) {
            this.transferPerMinute = transferPerMinute;
        }

        public int getChatPerMinute() {
            return chatPerMinute;
        }

        public void setChatPerMinute(int chatPerMinute) {
            this.chatPerMinute = chatPerMinute;
        }
    }
}
