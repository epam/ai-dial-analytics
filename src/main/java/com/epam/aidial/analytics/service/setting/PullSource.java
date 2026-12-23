package com.epam.aidial.analytics.service.setting;

/** One source a {@code pull} pipeline may read: a connection the Enrichment Runner is configured with, and a path under it. */
public record PullSource(String connection, String path) {
}
