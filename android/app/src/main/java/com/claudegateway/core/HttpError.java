package com.claudegateway.core;

/** HTTP status carrying error, thrown by the request parser. */
public final class HttpError extends Exception {
    public final int status;

    public HttpError(int status, String message) {
        super(message);
        this.status = status;
    }
}
