package com.epam.aidial.analytics.exception;

/** A request over a configured size or record limit; mapped to 413 {@code payload_too_large}. */
public class PayloadTooLargeException extends RuntimeException {

    public PayloadTooLargeException(String message) {
        super(message);
    }
}
