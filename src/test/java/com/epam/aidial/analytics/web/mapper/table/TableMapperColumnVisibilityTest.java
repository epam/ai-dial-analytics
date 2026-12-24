package com.epam.aidial.analytics.web.mapper.table;

import com.epam.aidial.analytics.exception.TableValidationException;
import com.epam.aidial.analytics.service.audit.TableSnapshot;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess.ColumnVisibility;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.TableAccessService;
import com.epam.aidial.analytics.service.table.TableDefinitionEntity;
import com.epam.aidial.analytics.service.table.TableStatus;
import com.epam.aidial.analytics.service.table.TableType;
import com.epam.aidial.analytics.service.table.TableView;
import com.epam.aidial.analytics.service.table.grant.EffectivePermissions;
import com.epam.aidial.analytics.service.table.grant.TableCallerPermissions;
import com.epam.aidial.analytics.web.dto.query.QueryFieldType;
import com.epam.aidial.analytics.web.dto.table.PatchSchemaRequest;
import com.epam.aidial.analytics.web.dto.table.TableDto;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The catalog management surface's column list. Every {@link TableDto} that carries columns — get, the mutation
 * responses, the revision read — is built by {@code TableMapper.toDto}, which lists every column, sensitive ones
 * included, whatever the caller's read-column policy; that policy only feeds {@code columns_restricted}, which reports the
 * caller's query access.
 */
class TableMapperColumnVisibilityTest {

    private final TableCallerPermissions permissions = mock(TableCallerPermissions.class);
    private final SensitiveColumnAccess sensitiveAccess = mock(SensitiveColumnAccess.class);
    private final com.epam.aidial.analytics.service.table.relayout.TableLayouts layouts =
            mock(com.epam.aidial.analytics.service.table.relayout.TableLayouts.class);
    private final TableMapper mapper = new TableMapper(permissions, sensitiveAccess, mock(TableAccessService.class), layouts);

    @BeforeEach
    void permissionsAreIrrelevantHere() {
        when(permissions.resolve(any(), any(), any())).thenReturn(EffectivePermissions.uniform(true));
        when(sensitiveAccess.visibleColumns(any(TableDefinitionEntity.class), any())).thenReturn(ColumnVisibility.ALL);
        when(sensitiveAccess.visibleColumnsAtRevision(any(TableDefinitionEntity.class), any(), any(), any())).thenReturn(ColumnVisibility.ALL);
    }

    private static TableSnapshot snapshot() {
        return new TableSnapshot(view(), null, null);
    }

    private static TableView view() {
        final TableDefinitionEntity definition = new TableDefinitionEntity();
        definition.setName("finance_costs");
        definition.setType(TableType.SOURCE);
        definition.setStatus(TableStatus.ACTIVE);
        definition.setOrderingKey(new ArrayList<>(List.of("k")));
        return new TableView(definition, List.of(column("k", 0, false), column("employee_name", 1, true)));
    }

    private static ColumnMappingEntity column(String name, int ordinal, boolean sensitive) {
        final ColumnMappingEntity col = new ColumnMappingEntity();
        col.setTableName("finance_costs");
        col.setName(name);
        col.setSourceName(name);
        col.setType(QueryFieldType.STRING);
        col.setOrdinal(ordinal);
        col.setSensitive(sensitive);
        return col;
    }

    @Test
    @DisplayName("every column is listed with its flag, a sensitive one included")
    void everyColumnIsListedWithItsFlag() {
        final List<TableDto.ColumnDto> columns = mapper.toDto(view()).columns();
        assertThat(columns).extracting(TableDto.ColumnDto::name).containsExactly("k", "employee_name");
        assertThat(columns.get(1).sensitive()).isTrue();
    }

    @Test
    @DisplayName("a column the caller's read-column policy excludes is still listed, and reported through columns_restricted")
    void readColumnPolicyDoesNotFilterTheManagementSurface() {
        final ColumnVisibility visibility = new ColumnVisibility(Set.of("k"));
        when(sensitiveAccess.visibleColumns(any(TableDefinitionEntity.class), any())).thenReturn(visibility);
        final TableView view = view();

        assertThat(mapper.toDto(view).columns()).extracting(TableDto.ColumnDto::name).containsExactly("k", "employee_name");
        verify(permissions).resolve(same(view.definition()), same(visibility), same(view.columns()));
    }

    @Test
    @DisplayName("a revision lists its snapshot's every column and judges columns_restricted by the revision decision")
    void revisionUsesTheRevisionDecision() {
        final TableView view = view();
        final TableDefinitionEntity life = new TableDefinitionEntity();
        final TableDefinitionEntity sourceLife = new TableDefinitionEntity();
        final ColumnVisibility atRevision = new ColumnVisibility(Set.of("k"));
        when(sensitiveAccess.visibleColumnsAtRevision(same(view.definition()), same(view.columns()), same(life), same(sourceLife)))
                .thenReturn(atRevision);

        assertThat(mapper.toDto(new TableSnapshot(view, life, sourceLife), true).columns())
                .extracting(TableDto.ColumnDto::name).containsExactly("k", "employee_name");
        verify(permissions).resolve(same(view.definition()), same(atRevision), same(view.columns()));
    }

    @Test
    @DisplayName("visibility intersects: a column either decision hides stays hidden")
    void visibilitiesIntersect() {
        final ColumnVisibility then = new ColumnVisibility(Set.of("a", "b"));
        assertThat(then.and(ColumnVisibility.ALL)).isEqualTo(then);
        assertThat(ColumnVisibility.ALL.and(then)).isEqualTo(then);
        assertThat(then.and(new ColumnVisibility(Set.of("b", "c"))).visible()).containsExactly("b");
        assertThat(ColumnVisibility.ALL.and(ColumnVisibility.ALL)).isEqualTo(ColumnVisibility.ALL);
    }

    @Test
    @DisplayName("the layout is the table's current state, so the revision read omits it")
    void revisionReadCarriesNoLayout() {
        when(layouts.layout(any())).thenReturn("aligned");

        assertThat(mapper.toDto(view()).layout()).isEqualTo("aligned");
        assertThat(mapper.toDto(snapshot(), true).layout()).isNull();
    }

    @Test
    @DisplayName("A schema patch carries the version column through, and refuses a blank one")
    void patchCarriesTheVersionColumn() {
        assertThat(mapper.toPatchInput(patch(null)).versionColumn()).isNull();
        assertThat(mapper.toPatchInput(patch("_updated_at")).versionColumn()).isEqualTo("_updated_at");
        assertThatThrownBy(() -> mapper.toPatchInput(patch(" "))).isInstanceOf(TableValidationException.class)
                .hasMessageContaining("cannot be cleared");
    }

    private static PatchSchemaRequest patch(String versionColumn) {
        return new PatchSchemaRequest(null, null, null, null, null, null, null, null, null, null, null, versionColumn);
    }
}
