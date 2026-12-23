package com.epam.aidial.analytics.service.setting;

import java.time.Instant;

/** The stored {@code pull-sources} setting with the time and author of its last write. */
public record StoredPullSourcesSetting(PullSourcesSetting setting, Instant updatedAt, String updatedBy) {
}
