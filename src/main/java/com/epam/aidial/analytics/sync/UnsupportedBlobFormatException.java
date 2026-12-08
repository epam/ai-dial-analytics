package com.epam.aidial.analytics.sync;

import java.io.IOException;

/**
 * A blob's leading bytes are neither the gzip magic {@code 1F 8B} nor the zstd magic {@code 28 B5 2F FD}, so no
 * decoder can read it. Repeating the read cannot succeed: the failure ledger records it as {@code unsupported_format}.
 */
public class UnsupportedBlobFormatException extends IOException {

    public UnsupportedBlobFormatException(String message) {
        super(message);
    }
}
