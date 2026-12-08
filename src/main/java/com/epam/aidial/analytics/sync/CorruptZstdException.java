package com.epam.aidial.analytics.sync;

import java.io.IOException;

/**
 * A blob starts with the zstd magic but its zstd stream is invalid: a bad frame header, an invalid block or a bad
 * content checksum. Repeating the read cannot succeed: the failure ledger records it as {@code corrupt_zstd}. An
 * early end of the stream is not this exception but an {@link java.io.EOFException}, which stays transient.
 */
public class CorruptZstdException extends IOException {

    public CorruptZstdException(String message, Throwable cause) {
        super(message, cause);
    }
}
