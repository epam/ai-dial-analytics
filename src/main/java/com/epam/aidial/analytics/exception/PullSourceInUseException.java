package com.epam.aidial.analytics.exception;

/** A {@code pull-sources} write drops a source that an enabled {@code pull} pipeline reads; 409 {@code pull_source_in_use}. */
public class PullSourceInUseException extends RuntimeException {

    public PullSourceInUseException(String message) {
        super(message);
    }
}
