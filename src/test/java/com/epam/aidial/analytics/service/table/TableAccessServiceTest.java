package com.epam.aidial.analytics.service.table;

import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import com.epam.aidial.analytics.exception.AccessConflictException;
import com.epam.aidial.analytics.exception.EnrichmentFollowsSourceException;
import com.epam.aidial.analytics.exception.SystemTableException;
import com.epam.aidial.analytics.exception.TableNotFoundException;
import com.epam.aidial.analytics.exception.TableValidationException;
import com.epam.aidial.analytics.service.query.model.ComparisonNode;
import com.epam.aidial.analytics.service.query.model.ComparisonOp;
import com.epam.aidial.analytics.service.query.model.FieldExpr;
import com.epam.aidial.analytics.service.query.model.FilterNode;
import com.epam.aidial.analytics.service.query.model.ValueExpr;
import com.epam.aidial.analytics.service.query.model.ValueType;
import com.epam.aidial.analytics.service.table.TableAccessService.AccessEntry;
import com.epam.aidial.analytics.service.table.TableAccessService.EntryReplacement;
import com.epam.aidial.analytics.service.table.TableAccessService.EntryRequest;
import com.epam.aidial.analytics.service.table.TableAccessService.IneffectiveGrant;
import com.epam.aidial.analytics.service.table.TableAccessService.IneffectiveReason;
import com.epam.aidial.analytics.service.table.TableAccessService.RowsRequest;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicyCodec;
import com.epam.aidial.analytics.service.table.grant.RoleGenerationCodec;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicy;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyCodec;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyConditions;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyService;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.ProviderRolePrivileges;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.DoubleNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.LongNode;
import tools.jackson.databind.node.StringNode;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit behaviour of {@link TableAccessService}: the role-keyed entry over the three stored documents, the {@code PUT}
 * check order, whole-entry replace, empty-entry removal, canonical ordering, the generation with its per-role conflict
 * detection, the read-column policy, the informational {@code sensitive_columns}, and the ineffective-grant report.
 * Validation here is mode-independent, so it holds in {@code none} mode too.
 */
class TableAccessServiceTest {

    private static final ColumnPolicy ALL = ColumnPolicy.ALL_COLUMNS;
    private static final ColumnPolicy NON_SENSITIVE = ColumnPolicy.NON_SENSITIVE_COLUMNS;

    private final JsonMapper jsonMapper = new JsonMapperConfiguration().jsonMapper();
    private final TableDefinitionRepository definitions = mock(TableDefinitionRepository.class);
    private final ColumnMappingRepository columns = mock(ColumnMappingRepository.class);
    private final ProviderRolePrivileges providerRolePrivileges = mock(ProviderRolePrivileges.class);
    private final RowPolicyCodec rowPolicyCodec = new RowPolicyCodec(jsonMapper);
    private final ColumnPolicyCodec columnPolicyCodec = new ColumnPolicyCodec(jsonMapper);
    private final RowPolicyService rowPolicies = mock(RowPolicyService.class);
    private final RowPolicyConditions conditions = mock(RowPolicyConditions.class);
    private final TableAccessService service = new TableAccessService(definitions, columns, providerRolePrivileges,
            rowPolicyCodec, columnPolicyCodec, rowPolicies, conditions, new RoleGenerationCodec(jsonMapper));

    private TableDefinitionEntity table;

    @BeforeEach
    void setUp() {
        table = table("t", TableType.SOURCE);
        table.setAccessGeneration(4);
        stored(table);
        when(columns.findByTableNameOrderByOrdinal("t")).thenReturn(List.of(column("t", "a"), column("t", "b"), column("t", "c")));
        when(rowPolicies.validate(anyString(), anyString(), any())).thenAnswer(invocation -> invocation.getArgument(2));
    }

    @Test
    void putStoresTheEntryInTheThreeDocumentsAndBumpsTheGeneration() {
        final EntryReplacement result = service.put("t", "X", request(4, List.of("read"), filterRows(), cols("b", "a")));

        assertThat(result.generation()).isEqualTo(5);
        assertThat(result.role()).isEqualTo("X");
        assertThat(result.entry().privileges()).containsExactly(Privilege.TABLE_READ);
        assertThat(result.entry().columns()).isEqualTo(ColumnPolicy.list(List.of("a", "b")));
        assertThat(table.getAccess().getRead()).containsExactly("X");
        assertThat(rowPolicyCodec.read(table.getRowPolicies())).containsKey("X");
        assertThat(columnPolicyCodec.read(table.getColumnPolicies())).containsEntry("X", ColumnPolicy.list(List.of("a", "b")));
        assertThat(table.getAccessGeneration()).isEqualTo(5);
    }

    @Test
    void selectorsAreStoredAsWrittenAndNeverExpanded() {
        assertThat(service.put("t", "X", request(4, List.of("read"), null, NON_SENSITIVE)).entry().columns()).isEqualTo(NON_SENSITIVE);
        assertThat(service.put("t", "Y", request(5, List.of("read"), null, ALL)).entry().columns()).isEqualTo(ALL);

        assertThat(columnPolicyCodec.read(table.getColumnPolicies())).containsEntry("X", NON_SENSITIVE).containsEntry("Y", ALL);
        assertThat(table.getColumnPolicies()).contains("\"selector\"").doesNotContain("\"a\"");
        assertThat(service.list("t").roles().get("X").columns()).isEqualTo(NON_SENSITIVE);
    }

    @Test
    void readWithoutColumnsIs422AndWritesNothing() {
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of("read"), null, null)))
                .isInstanceOf(TableValidationException.class).hasMessageContaining("'columns'");
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of("get", "read"), filterRows(), null)))
                .isInstanceOf(TableValidationException.class);
        assertThat(table.getAccessGeneration()).isEqualTo(4);
        assertThat(table.getAccess().getRead()).isEmpty();

        assertThat(service.put("t", "X", request(4, List.of("get", "write"), null, null)).entry())
                .as("an entry without read may leave columns null").isEqualTo(new AccessEntry(
                        List.of(Privilege.TABLE_GET, Privilege.TABLE_WRITE), null, null));
    }

    @Test
    void sensitiveColumnsAreReportedOnEveryResponseQualifiedAndSorted() {
        final ColumnMappingEntity secret = column("t", "c");
        secret.setSensitive(true);
        when(columns.findByTableNameOrderByOrdinal("t")).thenReturn(List.of(column("t", "a"), column("t", "b"), secret));
        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        when(definitions.findBySourceTable("t")).thenReturn(List.of(enrichment));
        final ColumnMappingEntity note = column("e", "note");
        note.setSensitive(true);
        when(columns.findByTableNameOrderByOrdinal("e")).thenReturn(List.of(column("e", "label"), note));

        assertThat(service.list("t").sensitiveColumns()).containsExactly("c", "e.note");
        assertThat(service.put("t", "X", request(4, List.of("read"), null, NON_SENSITIVE)).sensitiveColumns()).containsExactly("c", "e.note");
        assertThat(service.get("t", "X").sensitiveColumns()).containsExactly("c", "e.note");
    }

    @Test
    void putReplacesTheWholeEntryAndLeavesOtherRolesAlone() {
        service.put("t", "X", request(4, List.of("read", "write"), filterRows(), cols("a", "b")));
        service.put("t", "Y", request(5, List.of("get"), null, null));

        final EntryReplacement result = service.put("t", "X", request(6, List.of("read"), null, ALL));

        assertThat(result.entry()).isEqualTo(new AccessEntry(List.of(Privilege.TABLE_READ), null, ALL));
        assertThat(service.list("t").roles()).containsOnlyKeys("X", "Y");
        assertThat(service.list("t").roles().get("Y").privileges()).containsExactly(Privilege.TABLE_GET);
        assertThat(rowPolicyCodec.read(table.getRowPolicies())).doesNotContainKey("X");
        assertThat(columnPolicyCodec.read(table.getColumnPolicies())).containsEntry("X", ALL);
    }

    @Test
    void privilegesAreDeduplicatedInCanonicalOrderAndNullMeansNone() {
        assertThat(service.put("t", "X", request(4, List.of("modify", "get", "modify"), null, null)).entry().privileges())
                .containsExactly(Privilege.TABLE_GET, Privilege.TABLE_MODIFY);
        final EntryReplacement nullPrivileges = service.put("t", "Z", request(5, null, null, cols("a")));
        assertThat(nullPrivileges.entry().privileges()).isEmpty();
        assertThat(nullPrivileges.entry().columns()).isEqualTo(ColumnPolicy.list(List.of("a")));
    }

    @Test
    void anEmptyEntryRemovesTheRoleAndStillBumps() {
        service.put("t", "X", request(4, List.of("write"), null, null));

        final EntryReplacement removed = service.put("t", "X", request(5, List.of(), null, null));

        assertThat(removed.entry().isEmpty()).isTrue();
        assertThat(removed.generation()).isEqualTo(6);
        assertThatThrownBy(() -> service.get("t", "X")).isInstanceOf(TableNotFoundException.class);
        assertThat(service.list("t").roles()).isEmpty();
    }

    @Test
    void emptyPutForRoleWithNoEntryAnswersWithoutBumpingOrTouchingDocument() {
        final String accessBefore = jsonMapper.writeValueAsString(table.getAccess());
        final TableAccess accessObject = table.getAccess();

        final EntryReplacement result = service.put("t", "Z", request(4, List.of(), null, null));

        assertThat(result.generation()).isEqualTo(4);
        assertThat(table.getAccessGeneration()).isEqualTo(4);
        assertThat(table.getAccess()).isSameAs(accessObject);
        assertThat(jsonMapper.writeValueAsString(table.getAccess())).isEqualTo(accessBefore);
        assertThat(table.getRowPolicies()).isEqualTo("{}");
        assertThat(table.getColumnPolicies()).isEqualTo("{}");
    }

    @Test
    void anUnchangedPutWritesNothingEvenOverReserialisedText() {
        service.put("t", "X", request(4, List.of("read"), filterRows(), cols("a")));
        // Postgres re-serialises JSONB: the stored text read back differs from the codec's output.
        table.setRowPolicies(table.getRowPolicies().replace(":", ": ").replace(",", ", "));
        table.setColumnPolicies("{\"X\": [\"a\"]}");
        final String rows = table.getRowPolicies();
        final String cols = table.getColumnPolicies();
        final TableAccess access = table.getAccess();

        final EntryReplacement result = service.put("t", "X", request(5, List.of("read"), filterRows(), cols("a")));

        assertThat(result.generation()).isEqualTo(5);
        assertThat(table.getAccessGeneration()).isEqualTo(5);
        assertThat(table.getRowPolicies()).isSameAs(rows);
        assertThat(table.getColumnPolicies()).isSameAs(cols);
        assertThat(table.getAccess()).isSameAs(access);
    }

    @Test
    void theRoleIsTrimmedOnEveryMethod() {
        service.put("t", " X ", request(4, List.of("read"), null, ALL));

        assertThat(service.get("t", "  X").role()).isEqualTo("X");
        service.delete("t", "X  ", null);
        assertThat(service.list("t").roles()).isEmpty();
        assertThat(table.getAccessGeneration()).isEqualTo(6);
    }

    @Test
    void deleteOfRoleWithNoEntryIsNotFoundAndChangesNothing() {
        assertThatThrownBy(() -> service.delete("t", "nobody", null)).isInstanceOf(TableNotFoundException.class);
        assertThatThrownBy(() -> service.delete("t", "nobody", "4")).isInstanceOf(TableNotFoundException.class);
        // No entry is 404 before the generation is compared, even with one above the table's.
        assertThatThrownBy(() -> service.delete("t", "nobody", "9")).isInstanceOf(TableNotFoundException.class);
        assertThat(table.getAccessGeneration()).isEqualTo(4);
    }

    @Test
    void anUnknownTableIsNotFoundOnEveryMethodBeforeTheBody() {
        when(definitions.findById("nope")).thenReturn(Optional.empty());
        when(definitions.findForUpdate("nope")).thenReturn(Optional.empty());
        final EntryRequest invalid = new EntryRequest(null, List.of("read"), new RowsRequest(filter(), "a = 1"), null);

        assertThatThrownBy(() -> service.list("nope")).isInstanceOf(TableNotFoundException.class);
        assertThatThrownBy(() -> service.get("nope", "X")).isInstanceOf(TableNotFoundException.class);
        assertThatThrownBy(() -> service.delete("nope", "X", "x")).isInstanceOf(TableNotFoundException.class);
        assertThatThrownBy(() -> service.put("nope", "X", invalid)).isInstanceOf(TableNotFoundException.class);
    }

    @Test
    void theEnrichmentRefusalPrecedesTheGenerationAndTheBody() {
        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        enrichment.setSourceTable("t");
        stored(enrichment);

        assertThatThrownBy(() -> service.put("e", "X", new EntryRequest(null, List.of("read"), null, null)))
                .isInstanceOf(EnrichmentFollowsSourceException.class).hasMessageContaining("'t'");
        assertThatThrownBy(() -> service.put("e", "X", request(9, List.of(), new RowsRequest(filter(), "a = 1"), null)))
                .isInstanceOf(EnrichmentFollowsSourceException.class);
        assertThatThrownBy(() -> service.put("e", "READ_ONLY_ANALYTIC", request(0, List.of(), new RowsRequest(null, null), null)))
                .isInstanceOf(EnrichmentFollowsSourceException.class);
        assertThatThrownBy(() -> service.put("e", "X", request(0, List.of(), null, cols())))
                .isInstanceOf(EnrichmentFollowsSourceException.class);
        assertThatThrownBy(() -> service.put("e", "X", request(0, List.of(), null, ALL)))
                .isInstanceOf(EnrichmentFollowsSourceException.class);
        assertThat(service.put("e", "labeler", request(0, List.of("write"), null, null)).entry().privileges())
                .containsExactly(Privilege.TABLE_WRITE);
    }

    @Test
    void anUnusableGenerationIs422BeforeStalenessAndTheBody() {
        for (final JsonNode generation : new JsonNode[] {null, JsonNodeFactory.instance.nullNode(), StringNode.valueOf("4"),
                DoubleNode.valueOf(4.5), DoubleNode.valueOf(4.0), JsonNodeFactory.instance.numberNode(new BigInteger("9223372036854775808"))}) {
            assertThatThrownBy(() -> service.put("t", "X", new EntryRequest(generation, List.of(), null, cols())))
                    .isInstanceOf(TableValidationException.class).hasMessageContaining("generation");
        }
        assertThat(table.getAccessGeneration()).isEqualTo(4);
    }

    @Test
    void staleGenerationIs409WithoutTheCurrentValueAndBeforeInvalidRoleOrBody() {
        table.setAccessGeneration(42);
        table.setAccessRoleGenerations("{\"READ_ONLY_ANALYTIC\": 42}");

        assertThatThrownBy(() -> service.put("t", "READ_ONLY_ANALYTIC", request(41, List.of(), null, cols())))
                .isInstanceOf(AccessConflictException.class)
                .hasMessageNotContaining("42")
                .hasMessageNotContaining("41");
        assertThatThrownBy(() -> service.put("t", "READ_ONLY_ANALYTIC", request(41, List.of("read"), null, null)))
                .as("before the read-without-columns check").isInstanceOf(AccessConflictException.class);
        assertThat(table.getAccessGeneration()).isEqualTo(42);
        assertThat(service.list("t").roles()).isEmpty();
    }

    @Test
    void writesToDifferentRolesFromOneReadBothSucceed() {
        assertThat(service.put("t", "X", request(4, List.of("read"), null, ALL)).generation()).isEqualTo(5);
        assertThat(service.put("t", "Y", request(4, List.of("read"), null, ALL)).generation()).isEqualTo(6);
        service.delete("t", "X", "5");
        assertThat(table.getAccessGeneration()).isEqualTo(7);
    }

    @Test
    void writesToOneRoleFromOneReadConflict() {
        service.put("t", "X", request(4, List.of("read"), null, ALL));

        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of("get"), null, null))).isInstanceOf(AccessConflictException.class);
        assertThatThrownBy(() -> service.delete("t", "X", "4")).isInstanceOf(AccessConflictException.class);
        assertThat(table.getAccessGeneration()).isEqualTo(5);
        assertThat(service.get("t", "X").entry().privileges()).containsExactly(Privilege.TABLE_READ);
    }

    @Test
    void retriedPutAfterSuccessAnswersTheEntryAndWritesNothing() {
        service.put("t", "X", request(4, List.of("read"), filterRows(), cols("b", "a")));
        service.put("t", "Y", request(5, List.of("get"), null, null));

        final EntryReplacement retried = service.put("t", "X", request(4, List.of("read"), filterRows(), cols("a", "b")));

        assertThat(retried.generation()).isEqualTo(6);
        assertThat(retried.entry().columns()).isEqualTo(ColumnPolicy.list(List.of("a", "b")));
        assertThat(table.getAccessGeneration()).isEqualTo(6);
    }

    @Test
    void generationAboveTheTablesConflicts() {
        assertThatThrownBy(() -> service.put("t", "X", request(5, List.of("read"), null, ALL))).isInstanceOf(AccessConflictException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(5, List.of(), null, cols())))
                .as("before the body checks").isInstanceOf(AccessConflictException.class);
        service.put("t", "X", request(4, List.of("read"), null, ALL));
        assertThatThrownBy(() -> service.delete("t", "X", "6")).isInstanceOf(AccessConflictException.class);
        assertThat(table.getAccessGeneration()).isEqualTo(5);
    }

    @Test
    void deletedRoleKeepsItsMarkSoAnOlderPutConflicts() {
        service.put("t", "X", request(4, List.of("read"), null, ALL));
        service.delete("t", "X", "5");

        assertThat(table.getAccessGeneration()).isEqualTo(6);
        assertThatThrownBy(() -> service.put("t", "X", request(5, List.of("read"), null, ALL))).isInstanceOf(AccessConflictException.class);
        assertThat(service.put("t", "X", request(6, List.of("read"), null, ALL)).generation()).isEqualTo(7);
    }

    @Test
    void deleteGenerationMustBeAnInteger() {
        service.put("t", "X", request(4, List.of("read"), null, ALL));
        for (final String generation : List.of("", "5.0", "5.5", "five", "9223372036854775808")) {
            assertThatThrownBy(() -> service.delete("t", "X", generation)).isInstanceOf(TableValidationException.class)
                    .hasMessageContaining("generation");
        }
        assertThat(table.getAccessGeneration()).isEqualTo(5);
    }

    @Test
    void theRoleIsCheckedBeforeTheSystemRefusalWhichPrecedesTheOtherBodyChecks() {
        table.setSystem(true);

        assertThatThrownBy(() -> service.put("t", "READ_ONLY_ADMIN", request(4, List.of("write"), null, null)))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", " ", request(4, List.of("read"), null, ALL)))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", "*", request(4, List.of("write"), null, null)))
                .isInstanceOf(SystemTableException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of("read", "write"), null, null)))
                .as("the system refusal precedes the read-without-columns check").isInstanceOf(SystemTableException.class);
        assertThat(service.put("t", "viewers", request(4, List.of("read"), null, cols("a"))).generation()).isEqualTo(5);
    }

    @Test
    void theRemainingBodyChecksAre422() {
        for (final String retired : List.of("list", "sensitive", "read_sensitive")) {
            assertThatThrownBy(() -> service.put("t", "X", request(4, List.of(retired), null, null)))
                    .isInstanceOf(TableValidationException.class).hasMessageContaining(retired);
        }
        assertThatThrownBy(() -> service.put("t", "*", request(4, List.of("modify"), null, null)))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of(), new RowsRequest(null, null), null)))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of(), new RowsRequest(filter(), "a = 1"), null)))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of(), null, cols())))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of(), null, cols("A"))))
                .isInstanceOf(TableValidationException.class).hasMessageContaining("'A'");
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of(), null, cols(""))))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of("read"), null, ColumnPolicy.selector("everything"))))
                .isInstanceOf(TableValidationException.class).hasMessageContaining("'everything'");
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of("read"), null, ColumnPolicy.selector(""))))
                .as("an object without a selector").isInstanceOf(TableValidationException.class);
        assertThat(table.getAccessGeneration()).isEqualTo(4);
    }

    @Test
    void whereIsTranslatedAndStoredAsItsFilter() {
        final FilterNode translated = filter();
        when(conditions.toFilter("t", "project = 'P-1'")).thenReturn(translated);

        final EntryReplacement result = service.put("t", "X", request(4, List.of("read"), new RowsRequest(null, "project = 'P-1'"), ALL));

        assertThat(result.entry().rows()).isEqualTo(new RowPolicy(translated));
        verify(rowPolicies).validate(eq("t"), eq("X"), eq(new RowPolicy(translated)));
    }

    @Test
    void columnPoliciesNameExposedColumnsAndQualifiedEnrichmentColumns() {
        final TableDefinitionEntity enrichment = table("deployment_ref", TableType.ENRICHMENT);
        when(definitions.findBySourceTable("t")).thenReturn(List.of(enrichment));
        when(columns.findByTableNameOrderByOrdinal("deployment_ref")).thenReturn(List.of(column("deployment_ref", "display_name")));

        assertThat(service.put("t", "X", request(4, List.of("read"), null, cols("deployment_ref.display_name", "a"))).entry().columns())
                .isEqualTo(ColumnPolicy.list(List.of("a", "deployment_ref.display_name")));
        assertThatThrownBy(() -> service.put("t", "X", request(5, List.of("read"), null, cols("display_name"))))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.put("t", "X", request(5, List.of("read"), null, cols("other.display_name"))))
                .isInstanceOf(TableValidationException.class);
    }

    @Test
    void physicalNameIsNotColumnPolicyName() {
        final ColumnMappingEntity renamed = column("t", "ingest_time");
        renamed.setSourceName("ingested");
        when(columns.findByTableNameOrderByOrdinal("t")).thenReturn(List.of(renamed));

        assertThat(service.put("t", "X", request(4, List.of("read"), null, cols("ingest_time"))).entry().columns())
                .isEqualTo(ColumnPolicy.list(List.of("ingest_time")));
        assertThatThrownBy(() -> service.put("t", "X", request(5, List.of("read"), null, cols("ingested"))))
                .isInstanceOf(TableValidationException.class).hasMessageContaining("'ingested'");
    }

    @Test
    void eachIneffectiveReasonIsReported() {
        when(providerRolePrivileges.holdsGlobally("global-reader", Privilege.TABLE_READ)).thenReturn(true);
        when(providerRolePrivileges.mappedSelectors("global-reader")).thenReturn(Set.of(ColumnPolicy.ALL));
        assertThat(reasons(service.put("t", "global-reader", request(4, List.of("read"), null, ALL))))
                .containsExactly(IneffectiveReason.ALREADY_GLOBAL);

        service.put("t", "X", request(5, List.of("read"), null, cols("a")));
        assertThat(reasons(service.put("t", "*", request(6, List.of("read"), null, ALL))))
                .containsExactly(IneffectiveReason.LIFTS_COLUMN_POLICIES, IneffectiveReason.EVERYONE_READS_ALL_ROWS);
        assertThat(reasons(service.put("t", "*", request(7, List.of("read"), null, cols("a")))))
                .as("a column list does not narrow rows").containsExactly(IneffectiveReason.EVERYONE_READS_ALL_ROWS);
        assertThat(reasons(service.put("t", "*", request(8, List.of("read"), filterRows(), ALL)))).isEmpty();

        service.put("t", "*", request(9, List.of(), null, null));
        service.put("t", "Y", request(10, List.of("read"), filterRows(), ALL));
        assertThat(reasons(service.put("t", "*", request(11, List.of("read"), null, cols("a")))))
                .containsExactly(IneffectiveReason.LIFTS_ROW_POLICIES, IneffectiveReason.EVERYONE_READS_ALL_ROWS);
        assertThat(reasons(service.put("t", "*", request(12, List.of("read"), null, ALL))))
                .containsExactly(IneffectiveReason.LIFTS_ROW_POLICIES, IneffectiveReason.LIFTS_COLUMN_POLICIES,
                        IneffectiveReason.EVERYONE_READS_ALL_ROWS);
    }

    @Test
    void globalReadWhoseColumnsDifferFromTheMappedDefaultIsAnOverride() {
        when(providerRolePrivileges.holdsGlobally("R", Privilege.TABLE_READ)).thenReturn(true);
        when(providerRolePrivileges.mappedSelectors("R")).thenReturn(Set.of(ColumnPolicy.NON_SENSITIVE));

        assertThat(reasons(service.put("t", "R", request(4, List.of("read"), null, NON_SENSITIVE))))
                .containsExactly(IneffectiveReason.ALREADY_GLOBAL);
        assertThat(service.put("t", "R", request(5, List.of("read"), null, ALL)).ineffectiveGrants())
                .extracting(IneffectiveGrant::reason, grant -> grant.message().contains("[non_sensitive]"))
                .containsExactly(tuple(IneffectiveReason.OVERRIDES_MAPPED_COLUMNS, true));
        assertThat(reasons(service.put("t", "R", request(6, List.of("read"), null, cols("a")))))
                .containsExactly(IneffectiveReason.OVERRIDES_MAPPED_COLUMNS);

        when(providerRolePrivileges.mappedSelectors("R")).thenReturn(Set.of(ColumnPolicy.NON_SENSITIVE, ColumnPolicy.ALL));
        assertThat(reasons(service.put("t", "R", request(7, List.of("read"), null, NON_SENSITIVE))))
                .as("one provider's default is not every provider's").containsExactly(IneffectiveReason.OVERRIDES_MAPPED_COLUMNS);
        assertThat(reasons(service.put("t", "R", request(8, List.of("get"), null, null)))).isEmpty();
    }

    @Test
    void readForEveryoneAdmittingSensitiveColumnsIsReportedWithTheirNames() {
        final ColumnMappingEntity secret = column("t", "b");
        secret.setSensitive(true);
        when(columns.findByTableNameOrderByOrdinal("t")).thenReturn(List.of(column("t", "a"), secret));
        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        when(definitions.findBySourceTable("t")).thenReturn(List.of(enrichment));
        final ColumnMappingEntity note = column("e", "note");
        note.setSensitive(true);
        when(columns.findByTableNameOrderByOrdinal("e")).thenReturn(List.of(note));

        assertThat(service.put("t", "*", request(4, List.of("read"), null, ALL)).ineffectiveGrants())
                .extracting(IneffectiveGrant::reason, grant -> grant.message().contains("[b, e.note]"))
                .containsExactly(tuple(IneffectiveReason.EVERYONE_READS_ALL_ROWS, false),
                        tuple(IneffectiveReason.EVERYONE_READS_SENSITIVE_COLUMNS, true));
        assertThat(service.put("t", "*", request(5, List.of("read"), null, cols("a", "b"))).ineffectiveGrants())
                .extracting(IneffectiveGrant::reason, grant -> grant.message().contains("[b]"))
                .containsExactly(tuple(IneffectiveReason.EVERYONE_READS_ALL_ROWS, false),
                        tuple(IneffectiveReason.EVERYONE_READS_SENSITIVE_COLUMNS, true));
        assertThat(reasons(service.put("t", "*", request(6, List.of("read"), null, NON_SENSITIVE))))
                .containsExactly(IneffectiveReason.EVERYONE_READS_ALL_ROWS);
        assertThat(reasons(service.put("t", "*", request(7, List.of("read"), filterRows(), ALL)))).as("a row policy confines it").isEmpty();
    }

    @Test
    void liftsColumnPoliciesIsJudgedOnSelectorsAgainstTheCurrentClassification() {
        final ColumnMappingEntity secret = column("t", "b");
        secret.setSensitive(true);
        when(columns.findByTableNameOrderByOrdinal("t")).thenReturn(List.of(column("t", "a"), secret, column("t", "c")));
        service.put("t", "X", request(4, List.of("read"), null, NON_SENSITIVE));

        assertThat(reasons(service.put("t", "*", request(5, List.of("read"), null, NON_SENSITIVE))))
                .containsExactly(IneffectiveReason.EVERYONE_READS_ALL_ROWS);
        assertThat(reasons(service.put("t", "*", request(6, List.of("read"), null, cols("a", "c")))))
                .containsExactly(IneffectiveReason.EVERYONE_READS_ALL_ROWS);
        assertThat(reasons(service.put("t", "*", request(7, List.of("read"), null, cols("b")))))
                .containsExactly(IneffectiveReason.LIFTS_COLUMN_POLICIES, IneffectiveReason.EVERYONE_READS_ALL_ROWS,
                        IneffectiveReason.EVERYONE_READS_SENSITIVE_COLUMNS);
        assertThat(reasons(service.put("t", "*", request(8, List.of("read"), null, ALL))))
                .containsExactly(IneffectiveReason.LIFTS_COLUMN_POLICIES, IneffectiveReason.EVERYONE_READS_ALL_ROWS,
                        IneffectiveReason.EVERYONE_READS_SENSITIVE_COLUMNS);

        secret.setSensitive(false);
        assertThat(service.get("t", "*").ineffectiveGrants()).extracting(IneffectiveGrant::reason)
                .as("with nothing classified, non_sensitive hides nothing all admits").containsExactly(IneffectiveReason.EVERYONE_READS_ALL_ROWS);
    }

    @Test
    void everyoneReadsAllRowsNeedsReadForEveryoneWithNoRowsOnNonEnrichment() {
        assertThat(reasons(service.put("t", "*", request(4, List.of("get"), null, null)))).isEmpty();
        assertThat(reasons(service.put("t", "*", request(5, List.of(), filterRows(), null)))).isEmpty();
        assertThat(reasons(service.put("t", "X", request(6, List.of("read"), null, ALL)))).isEmpty();

        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        enrichment.setSourceTable("t");
        enrichment.getAccess().setRead(List.of("*"));
        stored(enrichment);
        assertThat(service.list("e").ineffectiveGrants()).as("state left on an enrichment").isEmpty();
        assertThat(service.get("e", "*").ineffectiveGrants()).isEmpty();
    }

    @Test
    void readsReportEveryStoredEntryInRoleOrderAndTheOneRoleReadItsEntryOnly() {
        service.put("t", "X", request(4, List.of("read"), filterRows(), ALL));
        when(providerRolePrivileges.holdsGlobally("global-reader", Privilege.TABLE_READ)).thenReturn(true);
        when(providerRolePrivileges.mappedSelectors("global-reader")).thenReturn(Set.of(ColumnPolicy.ALL));
        service.put("t", "global-reader", request(5, List.of("read"), null, ALL));
        service.put("t", "*", request(6, List.of("read"), null, ALL));

        assertThat(service.list("t").ineffectiveGrants()).extracting(IneffectiveGrant::role, IneffectiveGrant::reason).containsExactly(
                tuple("*", IneffectiveReason.LIFTS_ROW_POLICIES),
                tuple("*", IneffectiveReason.EVERYONE_READS_ALL_ROWS),
                tuple("global-reader", IneffectiveReason.ALREADY_GLOBAL));
        assertThat(service.get("t", "*").ineffectiveGrants()).extracting(IneffectiveGrant::reason)
                .containsExactly(IneffectiveReason.LIFTS_ROW_POLICIES, IneffectiveReason.EVERYONE_READS_ALL_ROWS);
        assertThat(service.get("t", "X").ineffectiveGrants()).isEmpty();

        // The whole-configuration read loads the enrichments once, not once per entry.
        clearInvocations(definitions);
        service.list("t");
        verify(definitions, times(1)).findBySourceTable("t");
    }

    @Test
    void readsJudgeAlreadyGlobalOnTheRoleMappingInForceAtTheRead() {
        assertThat(reasons(service.put("t", "R", request(4, List.of("read"), null, ALL)))).isEmpty();

        when(providerRolePrivileges.holdsGlobally("R", Privilege.TABLE_READ)).thenReturn(true);
        when(providerRolePrivileges.mappedSelectors("R")).thenReturn(Set.of(ColumnPolicy.ALL));
        assertThat(service.get("t", "R").ineffectiveGrants()).extracting(IneffectiveGrant::reason)
                .containsExactly(IneffectiveReason.ALREADY_GLOBAL);
        assertThat(service.list("t").ineffectiveGrants()).extracting(IneffectiveGrant::reason)
                .containsExactly(IneffectiveReason.ALREADY_GLOBAL);

        when(providerRolePrivileges.holdsGlobally("R", Privilege.TABLE_READ)).thenReturn(false);
        assertThat(service.get("t", "R").ineffectiveGrants()).isEmpty();
    }

    @Test
    void readsOfTableWithNothingToReportCarryAnEmptyReport() {
        assertThat(service.list("t").ineffectiveGrants()).isEmpty();
        service.put("t", "X", request(4, List.of("read"), filterRows(), ALL));
        assertThat(service.list("t").ineffectiveGrants()).isEmpty();
    }

    @Test
    void storedEveryoneWriteIsDroppedByTheNextPutOfThatEntryAndLeftByOthers() {
        table.getAccess().setWrite(List.of("*"));

        service.put("t", "other", request(4, List.of("read"), null, ALL));
        assertThat(table.getAccess().getWrite()).containsExactly("*");
        service.put("t", "*", request(5, List.of("read"), null, ALL));
        assertThat(table.getAccess().getWrite()).isEmpty();
        assertThat(table.getAccess().getRead()).containsExactly("other", "*");
    }

    @Test
    void anInvalidPutWritesNothing() {
        assertThatThrownBy(() -> service.put("t", "X", request(4, List.of("read"), null, cols("zzz"))))
                .isInstanceOf(TableValidationException.class);

        verify(definitions, never()).save(any());
        assertThat(table.getAccess().getRead()).isEmpty();
    }

    // --- catalog transfer seams ---------------------------------------------------------------------

    @Test
    void entryForReturnsWhatPutWouldStoreAndThrowsItsRefusal() {
        assertThat(service.entryFor(table, " X ", importBody(List.of("read", "get"), null, cols("b", "a"))))
                .isEqualTo(new AccessEntry(List.of(Privilege.TABLE_GET, Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("a", "b"))));
        assertThatThrownBy(() -> service.entryFor(table, "*", importBody(List.of("write"), null, null)))
                .isInstanceOf(TableValidationException.class);
        assertThatThrownBy(() -> service.entryFor(table, "X", importBody(List.of("read"), null, null)))
                .as("a read without columns").isInstanceOf(TableValidationException.class);
        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        assertThatThrownBy(() -> service.entryFor(enrichment, "X", importBody(List.of("read"), null, ALL)))
                .isInstanceOf(EnrichmentFollowsSourceException.class);
        // An empty entry is what a PUT that removes the role stores; only the import refuses it.
        assertThat(service.entryFor(table, "X", importBody(List.of(), null, null)).isEmpty()).isTrue();
        assertThatThrownBy(() -> service.importEntryFor(table, "X", importBody(List.of(), null, null)))
                .isInstanceOf(TableValidationException.class)
                .hasMessageContaining("DELETE /v1/tables/{name}/access?role=");
    }

    @Test
    void putKeepsItsCheckOrderAfterTheSeamIsSplitOut() {
        // A stale generation is reported before the body's refusal, as before.
        service.put("t", "X", request(4, List.of("read"), null, ALL));
        assertThatThrownBy(() -> service.put("t", "X", request(3, List.of("read"), null, cols())))
                .isInstanceOf(AccessConflictException.class);
    }

    @Test
    void importEntriesWritesChangedEntriesSkipsEqualOnesAndMovesTheGenerationOncePerChangedRole() {
        service.put("t", "Y", request(4, List.of("read"), null, ALL));
        service.put("t", "Z", request(5, List.of("get"), null, null));
        assertThat(table.getAccessGeneration()).isEqualTo(6);

        when(definitions.findTypes(any())).thenReturn(List.of(type(table)));
        final var statuses = service.importEntries(Map.of("t", Map.of(
                " X ", importBody(List.of("read"), null, ALL),
                "Y", importBody(List.of("read", "get"), null, ALL),
                "Z", importBody(List.of("get"), null, null))));

        assertThat(statuses.get("t")).containsEntry("X", TableAccessService.ImportStatus.CREATED)
                .containsEntry("Y", TableAccessService.ImportStatus.REPLACED)
                .containsEntry("Z", TableAccessService.ImportStatus.SKIPPED);
        assertThat(table.getAccessGeneration()).isEqualTo(8);
        assertThat(service.list("t").roles()).containsOnlyKeys("X", "Y", "Z");
        // A re-run changes nothing.
        service.importEntries(Map.of("t", Map.of("X", importBody(List.of("read"), null, ALL))));
        assertThat(table.getAccessGeneration()).isEqualTo(8);
        verify(definitions, times(2)).flush();
        // The lock is each row's first load: a row loaded before it would be returned stale by the lock.
        verify(definitions, never()).findAllById(any());
    }

    @Test
    void importEntriesRefusesAnEmptyEntryAndLocksEnrichmentsFirst() {
        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        stored(enrichment);
        when(definitions.findTypes(any())).thenReturn(List.of(type(table))).thenReturn(List.of(type(table), type(enrichment)));
        assertThatThrownBy(() -> service.importEntries(Map.of("t", Map.of("X", importBody(List.of(), null, null)))))
                .isInstanceOf(TableValidationException.class);

        service.importEntries(new TreeMap<>(Map.of(
                "t", Map.of("X", importBody(List.of("read"), null, ALL)),
                "e", Map.of("X", importBody(List.of("write"), null, null)))));
        final var order = org.mockito.Mockito.inOrder(definitions);
        order.verify(definitions).findForUpdate("e");
        order.verify(definitions).findForUpdate("t");
    }

    @Test
    void importEntriesLocksEveryTableBeforeCheckingAnyEntry() {
        final TableDefinitionEntity other = table("u", TableType.SOURCE);
        stored(other);
        when(definitions.findTypes(any())).thenReturn(List.of(type(table), type(other)));
        when(conditions.toFilter(anyString(), anyString())).thenReturn(filter());

        service.importEntries(Map.of("t", Map.of("X", importBody(List.of("read"), new RowsRequest(null, "a = 'P-1'"), ALL)),
                "u", Map.of("X", importBody(List.of("read"), null, ALL))));

        final var order = org.mockito.Mockito.inOrder(definitions, conditions);
        order.verify(definitions).findForUpdate("t");
        order.verify(definitions).findForUpdate("u");
        order.verify(conditions).toFilter("t", "a = 'P-1'");
    }

    @Test
    void portableViewReducesStoredEntriesInStepOrder() {
        table.getAccess().setRead(List.of("*", "READ_ONLY_ANALYTIC", "X"));
        table.getAccess().setWrite(List.of("*"));
        table.setColumnPolicies(columnPolicyCodec.write(Map.of("*", NON_SENSITIVE, "READ_ONLY_ANALYTIC", ALL,
                "X", ColumnPolicy.list(List.of("a", "e.note")), "Y", ColumnPolicy.list(List.of("b")))));
        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        when(definitions.findBySourceTable("t")).thenReturn(List.of(enrichment));
        when(columns.findByTableNameOrderByOrdinal("e")).thenReturn(List.of(column("e", "note")));
        clearInvocations(columns);

        final TableAccessService.PortableAccess kept = service.portable(table);
        verify(columns, times(1)).findByTableNameOrderByOrdinal("t");
        assertThat(kept.entries()).containsOnlyKeys("*", "X", "Y");
        assertThat(kept.entries().get("*")).isEqualTo(new AccessEntry(List.of(Privilege.TABLE_READ), null, NON_SENSITIVE));
        assertThat(kept.leftBehind()).extracting(TableAccessService.LeftBehind::role, TableAccessService.LeftBehind::error)
                .containsExactly(tuple("*", "validation_error"), tuple("READ_ONLY_ANALYTIC", "validation_error"));
        assertThat(kept.leftBehind().get(0).entry().privileges()).containsExactly(Privilege.TABLE_WRITE);
        assertThat(TableAccessService.enrichmentsNamed(kept.entries())).containsExactly("e");

        final TableAccessService.PortableAccess skipped = service.portable(table).withoutSkipped("e"::equals);
        assertThat(skipped.entries()).containsOnlyKeys("*", "Y");
        assertThat(skipped.leftBehind()).extracting(TableAccessService.LeftBehind::role, TableAccessService.LeftBehind::error)
                .containsExactly(tuple("*", "validation_error"), tuple("READ_ONLY_ANALYTIC", "validation_error"),
                        tuple("X", "dependency_skipped"));
    }

    @Test
    void portableViewOfEnrichmentAndSystemTable() {
        final TableDefinitionEntity enrichment = table("e", TableType.ENRICHMENT);
        enrichment.getAccess().setRead(List.of("X"));
        enrichment.getAccess().setWrite(List.of("X"));
        final TableAccessService.PortableAccess enriched = service.portable(enrichment);
        assertThat(enriched.entries().get("X")).isEqualTo(new AccessEntry(List.of(Privilege.TABLE_WRITE), null, null));
        assertThat(enriched.leftBehind()).extracting(TableAccessService.LeftBehind::error).containsExactly("enrichment_follows_source");

        final TableDefinitionEntity system = table("s", TableType.SOURCE);
        system.setSystem(true);
        system.getAccess().setRead(List.of("X"));
        system.getAccess().setWrite(List.of("X"));
        system.setColumnPolicies(columnPolicyCodec.write(Map.of("X", ALL)));
        final TableAccessService.PortableAccess systemAccess = service.portable(system);
        assertThat(systemAccess.entries().get("X")).isEqualTo(new AccessEntry(List.of(Privilege.TABLE_READ), null, ALL));
        assertThat(systemAccess.leftBehind()).extracting(TableAccessService.LeftBehind::error).containsExactly("table_is_system");
    }

    private static TableDefinitionRepository.NameAndType type(TableDefinitionEntity definition) {
        return new TableDefinitionRepository.NameAndType() {
            @Override
            public String getName() {
                return definition.getName();
            }

            @Override
            public TableType getType() {
                return definition.getType();
            }
        };
    }

    /** A column list as sent: unsorted, possibly empty or repeating, never normalised. */
    private static ColumnPolicy cols(String... names) {
        return new ColumnPolicy(null, List.of(names));
    }

    private static EntryRequest importBody(List<String> privileges, RowsRequest rows, ColumnPolicy columns) {
        return new EntryRequest(null, privileges, rows, columns);
    }

    private static List<IneffectiveReason> reasons(EntryReplacement replacement) {
        return replacement.ineffectiveGrants().stream().map(IneffectiveGrant::reason).toList();
    }

    private static EntryRequest request(long generation, List<String> privileges, RowsRequest rows, ColumnPolicy columns) {
        return new EntryRequest(LongNode.valueOf(generation), privileges, rows, columns);
    }

    private static RowsRequest filterRows() {
        return new RowsRequest(filter(), null);
    }

    private static FilterNode filter() {
        return new ComparisonNode(ComparisonOp.EQ, List.of(new FieldExpr("a"), new ValueExpr(ValueType.STRING, "P-1")));
    }

    private void stored(TableDefinitionEntity definition) {
        when(definitions.findById(definition.getName())).thenReturn(Optional.of(definition));
        when(definitions.findForUpdate(definition.getName())).thenReturn(Optional.of(definition));
    }

    private static TableDefinitionEntity table(String name, TableType type) {
        final TableDefinitionEntity definition = new TableDefinitionEntity();
        definition.setName(name);
        definition.setType(type);
        return definition;
    }

    private static ColumnMappingEntity column(String table, String name) {
        final ColumnMappingEntity column = new ColumnMappingEntity();
        column.setTableName(table);
        column.setName(name);
        column.setSourceName(name);
        return column;
    }
}
