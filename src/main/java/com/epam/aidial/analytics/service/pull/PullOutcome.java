package com.epam.aidial.analytics.service.pull;

import java.util.Locale;

/** What ADAS decided about a posted snapshot. */
public enum PullOutcome {
    UNCHANGED, PENDING, APPLIED, MISMATCHED, HELD;

    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }
}
