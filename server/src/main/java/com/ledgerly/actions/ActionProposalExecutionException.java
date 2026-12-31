package com.ledgerly.actions;

import org.springframework.http.HttpStatusCode;

/**
 * Safe domain exception thrown when confirming an action proposal fails, carrying only a fixed error code and message.
 */
public class ActionProposalExecutionException extends RuntimeException {

    private final HttpStatusCode status;
    private final String code;

    public ActionProposalExecutionException(HttpStatusCode status, String code, String fixedMessage) {
        super(fixedMessage);
        this.status = status;
        this.code = code;
    }

    public HttpStatusCode getStatus() {
        return status;
    }

    public String getCode() {
        return code;
    }
}
