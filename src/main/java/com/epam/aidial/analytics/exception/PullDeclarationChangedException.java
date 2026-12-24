package com.epam.aidial.analytics.exception;

/** A snapshot fetched under another generation of the declaration; mapped to 409 {@code pull_declaration_changed}. */
public class PullDeclarationChangedException extends RuntimeException {

    public PullDeclarationChangedException(String message) {
        super(message);
    }
}
