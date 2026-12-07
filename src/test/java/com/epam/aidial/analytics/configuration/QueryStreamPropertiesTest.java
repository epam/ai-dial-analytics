package com.epam.aidial.analytics.configuration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The {@code query.stream.*} group sizing binds from the real {@code application.yml} to the record's defaults, and a
 * value below 1 fails startup naming its property.
 */
class QueryStreamPropertiesTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withUserConfiguration(BindStreamProperties.class);

    @Test
    void defaultsBindFromApplicationYaml() {
        contextRunner.run(context -> {
            final QueryStreamProperties props = context.getBean(QueryStreamProperties.class);
            assertThat(props).isEqualTo(QueryStreamProperties.DEFAULTS);
            assertThat(props.groupMaxBytes()).isEqualTo(8L << 20);
            assertThat(props.rebuiltGroupStartRows()).isEqualTo(16);
        });
    }

    @Test
    void environmentVariablesOverrideTheDefaults() {
        contextRunner.withSystemProperties("QUERY_STREAM_GROUP_MAX_BYTES=1048576", "QUERY_STREAM_REBUILT_GROUP_START_ROWS=4")
                .run(context -> {
                    final QueryStreamProperties props = context.getBean(QueryStreamProperties.class);
                    assertThat(props.groupMaxBytes()).isEqualTo(1L << 20);
                    assertThat(props.rebuiltGroupStartRows()).isEqualTo(4);
                });
    }

    @Test
    void zeroGroupMaxBytesFailsStartupNamingTheProperty() {
        assertFailsNaming("query.stream.group-max-bytes=0", "groupMaxBytes");
    }

    @Test
    void negativeGroupMaxBytesFailsStartupNamingTheProperty() {
        assertFailsNaming("query.stream.group-max-bytes=-1", "groupMaxBytes");
    }

    @Test
    void zeroStartRowsFailsStartupNamingTheProperty() {
        assertFailsNaming("query.stream.rebuilt-group-start-rows=0", "rebuiltGroupStartRows");
    }

    @Test
    void negativeStartRowsFailsStartupNamingTheProperty() {
        assertFailsNaming("query.stream.rebuilt-group-start-rows=-3", "rebuiltGroupStartRows");
    }

    private void assertFailsNaming(String property, String field) {
        contextRunner.withPropertyValues(property).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("query.stream").hasMessageContaining(field);
        });
    }

    @EnableConfigurationProperties(QueryStreamProperties.class)
    static class BindStreamProperties {
    }
}
