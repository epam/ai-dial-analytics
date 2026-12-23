package com.epam.aidial.analytics.exception;

import lombok.Getter;

/** A snapshot a {@code pull} pipeline refuses whole; mapped to 422 with {@link Reason#code()}. The message carries no value. */
@Getter
public class SnapshotRejectedException extends RuntimeException {

    /** Why the snapshot is refused. */
    public enum Reason {
        FORMAT_UNSUPPORTED("snapshot_format_unsupported"),
        STALE("snapshot_stale"),
        INVALID("snapshot_invalid");

        private final String code;

        Reason(String code) {
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    private final Reason reason;

    public SnapshotRejectedException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }
}
