package com.epam.aidial.analytics.service.pull;

import java.time.Duration;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The duration grammar of a {@code pull} declaration: a whole number followed by {@code s}, {@code m} or {@code h}. */
public final class PullDuration {

    private static final Pattern GRAMMAR = Pattern.compile("(\\d{1,6})([smh])");

    private PullDuration() {
    }

    public static Optional<Duration> parse(String text) {
        final Matcher matcher = text == null ? null : GRAMMAR.matcher(text);
        if (matcher == null || !matcher.matches()) {
            return Optional.empty();
        }
        final long amount = Long.parseLong(matcher.group(1));
        return Optional.of(switch (matcher.group(2)) {
            case "s" -> Duration.ofSeconds(amount);
            case "m" -> Duration.ofMinutes(amount);
            default -> Duration.ofHours(amount);
        });
    }
}
