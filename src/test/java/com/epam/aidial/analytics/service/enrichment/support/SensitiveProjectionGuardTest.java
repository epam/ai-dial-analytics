package com.epam.aidial.analytics.service.enrichment.support;

import com.epam.aidial.analytics.exception.ColumnNotEntitledException;
import com.epam.aidial.analytics.service.query.CatalogQueryService;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess.ColumnVisibility;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccessFixture;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.ColumnMappingRepository;
import com.epam.aidial.analytics.service.table.TableDefinitionEntity;
import com.epam.aidial.analytics.service.table.grant.TableAccessEvaluator;
import com.epam.aidial.analytics.web.security.SecurityMode;
import com.epam.aidial.analytics.web.security.SecurityModeResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The runner's data-plane guard refuses, {@code 403 column_not_entitled}, a column the caller's effective read-column
 * policy excludes — a sensitive column for a {@code non_sensitive} reader as much as a column a list leaves out — and
 * re-attributes a parse failure only for a caller from whom something is excluded.
 */
class SensitiveProjectionGuardTest {

    private static final String SOURCE = "dial_usage_log";

    private final ColumnMappingRepository columns = mock(ColumnMappingRepository.class);
    private final SensitiveColumnAccess access = mock(SensitiveColumnAccess.class);
    private final SensitiveProjectionGuard guard = new SensitiveProjectionGuard(access, columns, mock(CatalogQueryService.class));

    @BeforeEach
    void sourceWithOneSensitiveColumn() {
        final ColumnMappingEntity claims = new ColumnMappingEntity();
        claims.setTableName(SOURCE);
        claims.setName("jwt_claims");
        claims.setSourceName("jwt_claims");
        claims.setSensitive(true);
        when(columns.findByTableNameOrderByOrdinal(SOURCE)).thenReturn(List.of(claims));
    }

    @Test
    @DisplayName("a non_sensitive reader projecting a sensitive column is refused column_not_entitled")
    void nonSensitiveReaderIsRefusedTheSensitiveColumn() {
        when(access.visibleColumns(SOURCE)).thenReturn(new ColumnVisibility(Set.of()));

        assertThatThrownBy(() -> guard.enforce(SOURCE, List.of("jwt_claims"), "scan"))
                .isInstanceOf(ColumnNotEntitledException.class)
                .hasMessageContaining("'jwt_claims'")
                .hasMessageContaining("read-column policy excludes");
    }

    @Test
    @DisplayName("a policy admitting the sensitive column passes, and so does a projection of a column the catalog does not hold")
    void admittingPolicyPasses() {
        when(access.visibleColumns(SOURCE)).thenReturn(new ColumnVisibility(Set.of("jwt_claims")));
        assertThatCode(() -> guard.enforce(SOURCE, List.of("jwt_claims"), "scan")).doesNotThrowAnyException();

        when(access.visibleColumns(SOURCE)).thenReturn(ColumnVisibility.ALL);
        assertThatCode(() -> guard.enforce(SOURCE, List.of("jwt_claims"), "scan")).doesNotThrowAnyException();

        when(access.visibleColumns(SOURCE)).thenReturn(new ColumnVisibility(Set.of()));
        assertThatCode(() -> guard.enforce(SOURCE, List.of("event_id"), "scan")).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a computed field is refused when a column whose values it returns is excluded")
    void computedFieldOfAnEnrichmentIsRefusedLikeTheBody() {
        final String payload = "dial_usage_log_payload";
        final ColumnMappingEntity body = new ColumnMappingEntity();
        body.setTableName(payload);
        body.setName("request_body");
        body.setSourceName("request_body");
        body.setSensitive(true);
        when(columns.findByTableNameOrderByOrdinal(payload)).thenReturn(List.of(body));
        final TableDefinitionEntity enrichment = new TableDefinitionEntity();
        enrichment.setName(payload);
        final CatalogQueryService catalog = mock(CatalogQueryService.class);
        when(catalog.activeEnrichmentsOf(SOURCE)).thenReturn(List.of(enrichment));
        when(access.visibleColumns(SOURCE)).thenReturn(ColumnVisibility.ALL);
        when(access.visibleColumns(enrichment)).thenReturn(new ColumnVisibility(Set.of()));
        final SensitiveProjectionGuard entityGuard = new SensitiveProjectionGuard(access, columns, catalog);

        assertThatThrownBy(() -> entityGuard.enforceEntity(SOURCE, List.of(payload + ".request_body_full"), "scan"))
                .isInstanceOf(ColumnNotEntitledException.class)
                .hasMessageContaining(payload + ".request_body_full")
                .as("the refusal says the enrichment follows its source's access")
                .hasMessageContaining("governed by its source's access entries");
        assertThatThrownBy(() -> entityGuard.enforceEntity(SOURCE, List.of(payload + ".request_body_rebuild"), "group-rows"))
                .isInstanceOf(ColumnNotEntitledException.class);

        when(access.visibleColumns(enrichment)).thenReturn(new ColumnVisibility(Set.of("request_body")));
        assertThatCode(() -> entityGuard.enforceEntity(SOURCE, List.of(payload + ".request_body_full"), "scan"))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("a column a list leaves out is refused column_not_entitled under either spelling")
    void listExcludedColumnIsRefusedUnderEitherSpelling() {
        final ColumnMappingEntity version = new ColumnMappingEntity();
        version.setTableName(SOURCE);
        version.setName("ingest_time");
        version.setSourceName("ingested");
        final ColumnMappingEntity claims = columns.findByTableNameOrderByOrdinal(SOURCE).getFirst();
        when(columns.findByTableNameOrderByOrdinal(SOURCE)).thenReturn(List.of(claims, version));
        when(access.visibleColumns(SOURCE)).thenReturn(new ColumnVisibility(Set.of("event_id")));

        assertThatThrownBy(() -> guard.enforce(SOURCE, List.of("ingested"), "scan"))
                .isInstanceOf(ColumnNotEntitledException.class)
                .hasMessageContaining("'ingest_time'")
                .hasMessageNotContaining("'ingested'");
        assertThatThrownBy(() -> guard.enforce(SOURCE, List.of("ingest_time"), "scan"))
                .isInstanceOf(ColumnNotEntitledException.class);
        assertThat(guard.reattribute(SOURCE, "scan", new IllegalStateException("parse")))
                .isInstanceOf(ColumnNotEntitledException.class);
    }

    @Test
    @DisplayName("an excluded enrichment column is refused, and re-attributes a parse failure, when the source excludes nothing")
    void excludedEnrichmentColumnIsRefused() {
        final String labels = "usage_labels";
        final ColumnMappingEntity label = new ColumnMappingEntity();
        label.setTableName(labels);
        label.setName("label");
        label.setSourceName("label");
        when(columns.findByTableNameOrderByOrdinal(labels)).thenReturn(List.of(label));
        final TableDefinitionEntity enrichment = new TableDefinitionEntity();
        enrichment.setName(labels);
        final CatalogQueryService catalog = mock(CatalogQueryService.class);
        when(catalog.activeEnrichmentsOf(SOURCE)).thenReturn(List.of(enrichment));
        when(access.visibleColumns(SOURCE)).thenReturn(ColumnVisibility.ALL);
        when(access.visibleColumns(labels)).thenReturn(new ColumnVisibility(Set.of()));
        when(access.visibleColumns(enrichment)).thenReturn(new ColumnVisibility(Set.of()));
        final SensitiveProjectionGuard entityGuard = new SensitiveProjectionGuard(access, columns, catalog);

        assertThatThrownBy(() -> entityGuard.enforceEntity(SOURCE, List.of("jwt_claims", labels + ".label"), "scan"))
                .isInstanceOf(ColumnNotEntitledException.class)
                .hasMessageContaining(labels + ".label");
        final RuntimeException failure = new IllegalStateException("parse");
        assertThat(entityGuard.reattribute(SOURCE, "scan", failure, true)).isInstanceOf(ColumnNotEntitledException.class);
        assertThat(entityGuard.reattribute(SOURCE, "scan", failure, false)).as("the source alone excludes nothing").isSameAs(failure);
    }

    @Test
    @DisplayName("a parse failure of a caller from whom nothing is excluded is returned untouched")
    void reattributionKeepsAnUnrestrictedCallersFailure() {
        final RuntimeException failure = new IllegalStateException("parse");
        when(access.visibleColumns(SOURCE)).thenReturn(ColumnVisibility.ALL);
        assertThat(guard.reattribute(SOURCE, "scan", failure)).isSameAs(failure);

        when(access.visibleColumns(SOURCE)).thenReturn(new ColumnVisibility(Set.of("jwt_claims")));
        assertThat(guard.reattribute(SOURCE, "scan", failure)).as("the policy excludes none of the columns").isSameAs(failure);

        when(access.visibleColumns(SOURCE)).thenReturn(new ColumnVisibility(Set.of()));
        assertThat(guard.reattribute(SOURCE, "scan", failure)).isInstanceOf(ColumnNotEntitledException.class);
    }

    @Test
    @DisplayName("none mode fails open")
    void noneModeFailsOpen() {
        final SensitiveProjectionGuard open = new SensitiveProjectionGuard(
                SensitiveColumnAccessFixture.withoutColumnPolicies(mock(TableAccessEvaluator.class),
                        new SecurityModeResolver(SecurityMode.NONE.code())),
                columns, mock(CatalogQueryService.class));
        assertThatCode(() -> open.enforce(SOURCE, List.of("jwt_claims"), "scan")).doesNotThrowAnyException();
    }
}
