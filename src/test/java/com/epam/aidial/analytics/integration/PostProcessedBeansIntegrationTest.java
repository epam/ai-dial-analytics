package com.epam.aidial.analytics.integration;

import io.opentelemetry.instrumentation.jdbc.datasource.OpenTelemetryDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Pins that the {@code DataSource} goes through every bean post-processor in {@code oidc} mode.
 *
 * <p>The method-security advisor is built while post-processors are still being registered. Resolving the
 * table-access evaluator there would create it, its repository, the JPA {@code EntityManagerFactory} and the
 * {@code DataSource} before the remaining post-processors exist, so the {@code DataSource} would miss its JDBC
 * tracing wrapper, with nothing but a startup warning per early bean to show for it.
 */
class PostProcessedBeansIntegrationTest extends AbstractOidcAuthIntegrationTest {

    @Autowired
    private DataSource dataSource;

    @Test
    void dataSourceCarriesTheJdbcTracingWrapper() {
        assertThat(dataSource).isInstanceOf(OpenTelemetryDataSource.class);
    }
}
