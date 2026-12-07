package com.epam.aidial.analytics.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code query.csv.*} properties bind from the real {@code application.yml}, and an invalid stream timeout or
 * concurrency limit fails startup naming its property, whether or not streaming is on.
 */
class QueryCsvPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(BindCsvProperties.class);

    @Test
    void cappedModeIsTheDefault() {
        contextRunner.run(context -> {
            final QueryCsvProperties props = context.getBean(QueryCsvProperties.class);
            assertThat(props.streaming()).isFalse();
            assertThat(props.streamTimeout()).isEqualTo(Duration.ofHours(1));
            assertThat(props.maxConcurrentStreams()).isEqualTo(4);
        });
    }

    @Test
    void environmentVariablesOverrideTheDefaults() {
        contextRunner.withSystemProperties("QUERY_CSV_STREAMING=true", "QUERY_CSV_STREAM_TIMEOUT=10m", "QUERY_CSV_MAX_CONCURRENT_STREAMS=2")
                .run(context -> {
                    final QueryCsvProperties props = context.getBean(QueryCsvProperties.class);
                    assertThat(props.streaming()).isTrue();
                    assertThat(props.streamTimeout()).isEqualTo(Duration.ofMinutes(10));
                    assertThat(props.maxConcurrentStreams()).isEqualTo(2);
                });
    }

    @Test
    void subSecondStreamTimeoutFailsStartupNamingTheProperty() {
        contextRunner.withPropertyValues("query.csv.stream-timeout=500ms").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("query.csv.stream-timeout");
        });
    }

    @Test
    void streamTimeoutAboveTheLongestFailsStartupNamingTheProperty() {
        contextRunner.withPropertyValues("query.csv.stream-timeout=36501d").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("query.csv.stream-timeout");
        });
    }

    @Test
    void zeroConcurrentStreamsFailsStartupNamingThePropertyWithStreamingOff() {
        contextRunner.withPropertyValues("query.csv.max-concurrent-streams=0").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("query.csv.max-concurrent-streams");
        });
    }

    @EnableConfigurationProperties(QueryCsvProperties.class)
    static class BindCsvProperties {
    }
}
