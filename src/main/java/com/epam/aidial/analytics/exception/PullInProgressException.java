package com.epam.aidial.analytics.exception;

/** Another run of the same {@code pull} pipeline is in progress; mapped to 409 {@code pull_in_progress}. */
public class PullInProgressException extends RuntimeException {

    public PullInProgressException(String message) {
        super(message);
    }
}
