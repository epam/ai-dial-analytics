package com.epam.aidial.analytics.service.setting;

import com.epam.aidial.analytics.exception.SettingValidationException;
import com.epam.aidial.analytics.service.enrichment.support.AppRoutePath;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The rules of a {@code pull-sources} write; each refusal names the entry by its index. */
final class PullSourcesValidator {

    static final int MAX_SOURCES = 100;

    private PullSourcesValidator() {
    }

    static void validate(PullSourcesSetting setting) {
        final List<PullSource> sources = setting == null ? null : setting.sources();
        if (sources == null) {
            throw new SettingValidationException("sources is required; an empty list allows no source");
        }
        if (sources.size() > MAX_SOURCES) {
            throw new SettingValidationException("sources lists " + sources.size() + " pairs; at most " + MAX_SOURCES
                    + " are allowed");
        }
        final Set<PullSource> seen = new HashSet<>();
        for (int i = 0; i < sources.size(); i++) {
            final String at = "sources[" + i + "]";
            final PullSource entry = sources.get(i);
            if (entry == null) {
                throw new SettingValidationException(at + " is required");
            }
            PullConnectionName.problem(entry.connection()).ifPresent(problem -> {
                throw new SettingValidationException(at + ".connection " + problem);
            });
            AppRoutePath.problem(entry.path()).ifPresent(problem -> {
                throw new SettingValidationException(at + ".path " + problem);
            });
            if (!seen.add(entry)) {
                throw new SettingValidationException(at + " repeats the pair (" + entry.connection() + ", " + entry.path() + ")");
            }
        }
    }
}
