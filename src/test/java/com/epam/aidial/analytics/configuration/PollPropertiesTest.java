package com.epam.aidial.analytics.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code poll.*} properties bind from the real {@code application.yml}: one worker by default, and a worker count
 * outside {@code 1..16} fails startup naming {@code poll.workers}.
 */
class PollPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(BindPollProperties.class);

    @Test
    void oneWorkerIsTheDefault() {
        contextRunner.run(context -> assertThat(context.getBean(PollProperties.class).workers()).isEqualTo(1));
    }

    @Test
    void environmentVariableSetsTheWorkerCount() {
        contextRunner.withSystemProperties("POLL_WORKERS=4")
                .run(context -> assertThat(context.getBean(PollProperties.class).workers()).isEqualTo(4));
    }

    @Test
    void sixteenWorkersAreAccepted() {
        contextRunner.withPropertyValues("poll.workers=16")
                .run(context -> assertThat(context.getBean(PollProperties.class).workers()).isEqualTo(16));
    }

    @Test
    void zeroWorkersFailStartupNamingTheProperty() {
        contextRunner.withPropertyValues("poll.workers=0").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("poll.workers");
        });
    }

    @Test
    void seventeenWorkersFailStartupNamingTheProperty() {
        contextRunner.withPropertyValues("poll.workers=17").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("poll.workers");
        });
    }

    @Test
    void positionalConstructorWithoutWorkersMeansOne() {
        PollProperties props = new PollProperties(true, "-", Duration.ofMinutes(1), Duration.ofMinutes(10), Duration.ZERO,
                Duration.ofMinutes(10), "day");
        assertThat(props.workers()).isEqualTo(1);
    }

    @EnableConfigurationProperties(PollProperties.class)
    static class BindPollProperties {
    }
}
