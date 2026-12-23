package com.epam.aidial.analytics.service.setting;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

/** The {@code pull-sources} setting: the sources a {@code pull} pipeline may read, compared exactly. */
public record PullSourcesSetting(@JsonProperty("sources") List<PullSource> sources) {

    public boolean allows(String connection, String path) {
        return sources != null && sources.contains(new PullSource(connection, path));
    }
}
