package com.epam.aidial.analytics.exception;

/**
 * Every streamed CSV export slot ({@code query.csv.max-concurrent-streams}) was taken, so the request was refused before
 * any statement was sent. Retryable once a running export ends. Mapped to HTTP 429 with the stable code
 * {@code csv_stream_limit_reached}.
 */
public class CsvStreamSaturatedException extends RuntimeException {
    public CsvStreamSaturatedException(String message) {
        super(message);
    }
}
