package com.epam.aidial.analytics.sync;

import java.io.IOException;

/**
 * No decoder can read the blob: its leading bytes are neither the gzip magic {@code 1F 8B} nor the zstd magic
 * {@code 28 B5 2F FD}, or it is zstd with a frame whose window is over 8 MiB. Repeating the read cannot succeed: the
 * failure ledger records it as {@code unsupported_format}.
 */
public class UnsupportedBlobFormatException extends IOException {

    public UnsupportedBlobFormatException(String message) {
        super(message);
    }

    public UnsupportedBlobFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
