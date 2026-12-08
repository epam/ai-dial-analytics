package com.epam.aidial.analytics.integration;

import io.opentelemetry.instrumentation.jdbc.datasource.OpenTelemetryDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins that the {@code DataSource} goes through every bean post-processor in {@code none} mode, the default, as
 * {@link PostProcessedBeansIntegrationTest} pins it in {@code oidc} mode.
 */
class PostProcessedBeansNoneModeIntegrationTest extends AbstractClickHouseIntegrationTest {

    @Autowired
    private DataSource dataSource;

    @Test
    void dataSourceCarriesTheJdbcTracingWrapper() {
        assertThat(dataSource).isInstanceOf(OpenTelemetryDataSource.class);
    }
}
