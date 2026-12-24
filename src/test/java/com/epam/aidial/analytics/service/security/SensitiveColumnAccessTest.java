package com.epam.aidial.analytics.service.security;

import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import com.epam.aidial.analytics.service.query.ComputedFields;
import com.epam.aidial.analytics.service.query.model.ComparisonNode;
import com.epam.aidial.analytics.service.query.model.ComparisonOp;
import com.epam.aidial.analytics.service.query.model.FieldExpr;
import com.epam.aidial.analytics.service.query.model.ValueExpr;
import com.epam.aidial.analytics.service.query.model.ValueType;
import com.epam.aidial.analytics.service.security.SensitiveColumnAccess.ColumnVisibility;
import com.epam.aidial.analytics.service.table.ColumnMappingEntity;
import com.epam.aidial.analytics.service.table.ColumnMappingRepository;
import com.epam.aidial.analytics.service.table.TableAccess;
import com.epam.aidial.analytics.service.table.TableDefinitionEntity;
import com.epam.aidial.analytics.service.table.TableDefinitionRepository;
import com.epam.aidial.analytics.service.table.TableType;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import com.epam.aidial.analytics.service.table.grant.ColumnPolicyCodec;
import com.epam.aidial.analytics.service.table.grant.GoverningAccess;
import com.epam.aidial.analytics.service.table.grant.TableAccessEvaluator;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicy;
import com.epam.aidial.analytics.service.table.rowpolicy.RowPolicyCodec;
import com.epam.aidial.analytics.web.security.CallerAuthorities;
import com.epam.aidial.analytics.web.security.IdentityProviderUtils;
import com.epam.aidial.analytics.web.security.IdentityProvidersProperties;
import com.epam.aidial.analytics.web.security.Privilege;
import com.epam.aidial.analytics.web.security.ProviderRolePrivileges;
import com.epam.aidial.analytics.web.security.SecurityMode;
import com.epam.aidial.analytics.web.security.SecurityModeResolver;
import com.epam.aidial.analytics.web.security.SecurityProperties;
import com.epam.aidial.analytics.web.security.UserRolesResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Policy matrix for {@link SensitiveColumnAccess}: whether the caller may read or get a table, and which of its columns
 * its effective read-column policy admits, decided <b>per owning table</b>.
 *
 * <p>Each column is judged on its owning table, and an enrichment's read side is its source's, so within one flattened
 * entity the source's entries decide both tables, each column judged by its own classification. The {@code none}-mode
 * case fails open, reading the mode from the one resolver every other gate reads.
 */
class SensitiveColumnAccessTest {

    private static final String SOURCE = "dial_usage_log";
    private static final String ENRICHMENT = "usage_insights";

    private final SecurityClaimsExtractor claims = new SecurityClaimsExtractor();
    private final TableDefinitionRepository definitions = mock(TableDefinitionRepository.class);
    private final ColumnMappingRepository columns = mock(ColumnMappingRepository.class);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private final ProviderRolePrivileges rolePrivileges = mock(ProviderRolePrivileges.class);
    private final JsonMapper jsonMapper = new JsonMapperConfiguration().jsonMapper();
    private final RowPolicyCodec rowPolicyCodec = new RowPolicyCodec(jsonMapper);
    private final ColumnPolicyCodec columnPolicyCodec = new ColumnPolicyCodec(jsonMapper);

    private SensitiveColumnAccess access(SecurityMode mode) {
        final GoverningAccess governing = new GoverningAccess(definitions);
        return new SensitiveColumnAccess(new TableAccessEvaluator(definitions, governing, claims), resolver(mode), definitions,
                columns, governing, claims, rolePrivileges, rowPolicyCodec, columnPolicyCodec);
    }

    private static SecurityModeResolver resolver(SecurityMode mode) {
        return new SecurityModeResolver(mode.code());
    }

    private static void authenticateWith(Set<Privilege> privileges, String... providerRoles) {
        authenticateWith(privileges, Map.of(), providerRoles);
    }

    private static void authenticateWith(Set<Privilege> privileges, Map<String, String> selectors, String... providerRoles) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "caller", "n/a", CallerAuthorities.build(privileges, List.of(providerRoles), selectors)));
    }

    /** A table whose {@code key} list names {@code roles}. */
    private void tableGranting(String name, Privilege key, String... roles) {
        final TableDefinitionEntity definition = new TableDefinitionEntity();
        definition.setName(name);
        final TableAccess grants = new TableAccess();
        grants.setRolesFor(key, List.of(roles));
        definition.setAccess(grants);
        when(definitions.findById(name)).thenReturn(Optional.of(definition));
    }

    @Test
    @DisplayName("none mode fails open, with no privileges and no grants")
    void securityDisabledFailsOpen() {
        when(definitions.findById(anyString())).thenReturn(Optional.empty());
        final SensitiveColumnAccess access = access(SecurityMode.NONE);
        assertThat(access.mayRead(SOURCE)).isTrue();
        assertThat(access.mayGet(SOURCE)).isTrue();
        assertThat(access.visibleColumns(SOURCE).isAll()).isTrue();
    }

    @Test
    @DisplayName("global TABLE_READ reads the rows and does not get the definition")
    void globalReadConfersNoGet() {
        when(definitions.findById(anyString())).thenReturn(Optional.empty());
        authenticateWith(EnumSet.of(Privilege.TABLE_READ));
        final SensitiveColumnAccess access = access(SecurityMode.OIDC);
        assertThat(access.mayRead(SOURCE)).isTrue();
        assertThat(access.mayGet(SOURCE)).isFalse();
    }

    @Test
    @DisplayName("an enrichment's read is its source's")
    void enrichmentFollowsItsSource() {
        final TableDefinitionEntity source = new TableDefinitionEntity();
        source.setName(SOURCE);
        source.getAccess().setRolesFor(Privilege.TABLE_READ, List.of("analysts"));
        when(definitions.findById(SOURCE)).thenReturn(Optional.of(source));
        enrichment();

        authenticateWith(EnumSet.noneOf(Privilege.class), "analysts");
        final SensitiveColumnAccess access = access(SecurityMode.OIDC);
        assertThat(access.mayRead(ENRICHMENT)).isTrue();
        assertThat(access.mayGet(ENRICHMENT)).isFalse();
    }

    @Test
    @DisplayName("a write grant confers no read and no get")
    void writeGrantConfersNothing() {
        tableGranting(SOURCE, Privilege.TABLE_WRITE, "ingest-bot");
        authenticateWith(EnumSet.noneOf(Privilege.class), "ingest-bot");

        final SensitiveColumnAccess access = access(SecurityMode.OIDC);
        assertThat(access.mayGet(SOURCE)).isFalse();
        assertThat(access.mayRead(SOURCE)).isFalse();
    }

    // --- column visibility -------------------------------------------------------------------------

    @Test
    @DisplayName("a role sees only its listed columns, a sensitive one included")
    void roleSeesOnlyItsListedColumns() {
        final TableDefinitionEntity t = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "a", false), column(SOURCE, "b", true), column(SOURCE, "c", false));
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("a", "b")));
        authenticateWith(EnumSet.noneOf(Privilege.class), "X");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    @DisplayName("an entry's non_sensitive selector hides the sensitive columns, judged when the request is served")
    void nonSensitiveSelectorHidesSensitiveColumns() {
        final TableDefinitionEntity t = table(SOURCE);
        final ColumnMappingEntity b = column(SOURCE, "b", false);
        columnsOf(SOURCE, column(SOURCE, "a", false), b);
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.NON_SENSITIVE_COLUMNS);
        authenticateWith(EnumSet.noneOf(Privilege.class), "X");
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactlyInAnyOrder("a", "b");

        b.setSensitive(true);
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("classified since").containsExactly("a");
    }

    @Test
    @DisplayName("an entry's all selector hides nothing")
    void allSelectorHidesNothing() {
        final TableDefinitionEntity t = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "a", false), column(SOURCE, "s", true));
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.ALL_COLUMNS);
        authenticateWith(EnumSet.noneOf(Privilege.class), Map.of("X", ColumnPolicy.NON_SENSITIVE), "X");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).isAll()).as("the entry overrides the mapped selector").isTrue();
    }

    @Test
    @DisplayName("a read entry stored without columns, as before selectors existed, reads as the migration converts it")
    void legacyReadEntryWithoutColumnsReadsAsConverted() {
        final TableDefinitionEntity t = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "a", false), column(SOURCE, "s", true));
        entry(t, "X", List.of(Privilege.TABLE_READ), null, null);
        authenticateWith(EnumSet.noneOf(Privilege.class), Map.of("X", ColumnPolicy.ALL), "X");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("read alone, whatever the mapping").containsExactly("a");

        t.getAccess().setSensitive(List.of("X"));
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).isAll()).as("with the retired clearance").isTrue();
    }

    @Test
    @DisplayName("an unconverted list of a role the retired key leaves out loses its sensitive names, as the migration would")
    void legacyListOfUnclearedRoleReadsAsConverted() {
        final TableDefinitionEntity t = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "a", false), column(SOURCE, "s", true));
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("a", "s")));
        authenticateWith(EnumSet.noneOf(Privilege.class), Map.of(), "X");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("no retired key: the list as stated")
                .containsExactlyInAnyOrder("a", "s");

        t.getAccess().setSensitive(List.of("Y"));
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("X left out of the retired key").containsExactly("a");

        t.getAccess().setSensitive(List.of("X"));
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("X in the retired key keeps its list")
                .containsExactlyInAnyOrder("a", "s");
    }

    @Test
    @DisplayName("a global reader with no entry reads its role's mapped selector, and non_sensitive without one")
    void globalReaderUsesItsMappedSelector() {
        final TableDefinitionEntity t = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "a", false), column(SOURCE, "s", true));
        when(rolePrivileges.holdsGlobally("Y", Privilege.TABLE_READ)).thenReturn(true);

        authenticateWith(EnumSet.of(Privilege.TABLE_READ), Map.of("Y", ColumnPolicy.ALL), "Y");
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).isAll()).as("mapped all").isTrue();

        authenticateWith(EnumSet.of(Privilege.TABLE_READ), Map.of("Y", ColumnPolicy.NON_SENSITIVE), "Y");
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("mapped non_sensitive").containsExactly("a");

        authenticateWith(EnumSet.of(Privilege.TABLE_READ), "Y");
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("no selector mapped").containsExactly("a");
    }

    @Test
    @DisplayName("a selector on the caller's own mapping that grants no read does not widen the read another mapping credits to that role")
    void selectorWithoutReadDoesNotWiden() {
        final TableDefinitionEntity t = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "a", false), column(SOURCE, "s", true));
        final String defaults = "{\"ops\":[\"TABLE_READ\"]}";
        final IdentityProvidersProperties.ProviderConfig provider = new IdentityProvidersProperties.ProviderConfig(
                "https://issuer.example", "https://issuer.example/jwks", null, null, null, null, null, null,
                "{\"ops\":{\"privileges\":[\"TABLE_GET\"],\"columns\":{\"selector\":\"all\"}},\"analysts\":[\"READ_ONLY_ANALYTIC\"]}",
                null, null, null);
        final IdentityProvidersProperties providers = new IdentityProvidersProperties(Map.of("p", provider));
        final UserRolesResolver ownMapping = new UserRolesResolver(new IdentityProviderUtils(jsonMapper,
                new SecurityProperties("oidc", false, false, new SecurityProperties.Defaults(defaults, null, null)), providers)
                .getRolesMapping(provider));
        final List<SimpleGrantedAuthority> roles = List.of(new SimpleGrantedAuthority("ops"), new SimpleGrantedAuthority("analysts"));
        authenticateWith(ownMapping.resolve(roles), ownMapping.selectors(roles), "ops", "analysts");

        final ProviderRolePrivileges merged = new ProviderRolePrivileges(jsonMapper, providers, defaults, null, resolver(SecurityMode.OIDC));
        final GoverningAccess governing = new GoverningAccess(definitions);
        final SensitiveColumnAccess access = new SensitiveColumnAccess(new TableAccessEvaluator(definitions, governing, claims),
                resolver(SecurityMode.OIDC), definitions, columns, governing, claims, merged, rowPolicyCodec, columnPolicyCodec);

        assertThat(access.visibleColumns(t).visible()).as("ops governs through the defaults' read, as non_sensitive").containsExactly("a");
    }

    @Test
    @DisplayName("two roles' lists are combined when neither carries a row policy")
    void unionWithoutRowPolicies() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("a")));
        entry(t, "Y", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("b")));
        authenticateWith(EnumSet.noneOf(Privilege.class), "X", "Y");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    @DisplayName("one role's columns are not shown on another role's rows")
    void confiningRolesIntersect() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "R", List.of(Privilege.TABLE_READ), "P1", ColumnPolicy.list(List.of("a", "project")));
        entry(t, "U", List.of(Privilege.TABLE_READ), "P2", ColumnPolicy.ALL_COLUMNS);
        authenticateWith(EnumSet.noneOf(Privilege.class), "R", "U");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactlyInAnyOrder("a", "project");
    }

    @Test
    @DisplayName("a role with no row policy shows the columns it allows on every row")
    void rowUnrestrictedRoleWidens() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "R", List.of(Privilege.TABLE_READ), "P1", ColumnPolicy.list(List.of("a", "project")));
        entry(t, "U", List.of(Privilege.TABLE_READ), null, ColumnPolicy.ALL_COLUMNS);
        authenticateWith(EnumSet.noneOf(Privilege.class), "R", "U");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).isAll()).isTrue();
    }

    @Test
    @DisplayName("a confining non_sensitive role and a confining list role meet on the listed non-sensitive columns")
    void selectorAndListIntersect() {
        final TableDefinitionEntity t = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "a", false), column(SOURCE, "c", false), column(SOURCE, "s", true));
        entry(t, "R", List.of(Privilege.TABLE_READ), "P1", ColumnPolicy.list(List.of("a", "s")));
        entry(t, "U", List.of(Privilege.TABLE_READ), "P2", ColumnPolicy.NON_SENSITIVE_COLUMNS);
        authenticateWith(EnumSet.noneOf(Privilege.class), "R", "U");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactly("a");
    }

    @Test
    @DisplayName("a column every confining role lists is visible")
    void intersectionOfConfiningRoles() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "R", List.of(Privilege.TABLE_READ), "P1", ColumnPolicy.list(List.of("a", "c")));
        entry(t, "U", List.of(Privilege.TABLE_READ), "P2", ColumnPolicy.list(List.of("b", "c")));
        authenticateWith(EnumSet.noneOf(Privilege.class), "R", "U");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactly("c");
    }

    @Test
    @DisplayName("a rows-only entry without a read path adds rows but no columns")
    void rowsOnlyEntryTakesNoPart() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "X", List.of(Privilege.TABLE_READ), "P1", ColumnPolicy.list(List.of("a", "project")));
        entry(t, "N", List.of(), "P2", null);
        authenticateWith(EnumSet.noneOf(Privilege.class), "X", "N");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactlyInAnyOrder("a", "project");
    }

    @Test
    @DisplayName("a role that only gets the table does not widen a reader's columns")
    void getOnlyRoleDoesNotWiden() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("a")));
        entry(t, "G", List.of(Privilege.TABLE_GET), null, null);
        authenticateWith(EnumSet.noneOf(Privilege.class), "X", "G");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactly("a");
    }

    @Test
    @DisplayName("a global reader is confined by its role's entry with no privileges")
    void globalReaderConfinedByEntryWithNoPrivileges() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "X", List.of(), null, ColumnPolicy.list(List.of("a")));
        when(rolePrivileges.holdsGlobally("X", Privilege.TABLE_READ)).thenReturn(true);
        authenticateWith(EnumSet.of(Privilege.TABLE_READ), Map.of("X", ColumnPolicy.ALL), "X");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("the entry overrides the mapped all").containsExactly("a");
    }

    @Test
    @DisplayName("a * entry with columns and no privileges confines no one")
    void everyoneEntryWithoutPrivilegesConfinesNoOne() {
        final TableDefinitionEntity t = table(SOURCE);
        entry(t, "*", List.of(), null, ColumnPolicy.list(List.of("a")));
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.ALL_COLUMNS);
        authenticateWith(EnumSet.noneOf(Privilege.class), "X");

        assertThat(access(SecurityMode.OIDC).visibleColumns(t).isAll()).isTrue();
    }

    @Test
    @DisplayName("a caller with no governing role is judged a non_sensitive reader, an unauthenticated one included; none mode and the system identity are not narrowed")
    void noGoverningRoleReadsNonSensitive() {
        final TableDefinitionEntity t = table(SOURCE);
        final List<ColumnMappingEntity> own = List.of(column(SOURCE, "a", false), column(SOURCE, "s", true));
        columnsOf(SOURCE, own.toArray(ColumnMappingEntity[]::new));
        entry(t, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("s")));
        authenticateWith(EnumSet.of(Privilege.TABLE_GET), "someone-else");
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).containsExactly("a");

        authenticateWith(EnumSet.of(Privilege.TABLE_GET), "X");
        assertThat(access(SecurityMode.NONE).visibleColumns(t).isAll()).isTrue();

        SecurityContextHolder.clearContext();
        assertThat(access(SecurityMode.OIDC).visibleColumns(t).visible()).as("unauthenticated, so no role at all").containsExactly("a");
        assertThat(access(SecurityMode.OIDC).visibleColumnsAtRevision(t, own, t, null).visible()).as("at a revision").containsExactly("a");

        final List<ColumnVisibility> asSystem = new ArrayList<>();
        new SystemIdentity().runAsSystem(() -> {
            asSystem.add(access(SecurityMode.OIDC).visibleColumns(t));
            asSystem.add(access(SecurityMode.OIDC).visibleColumnsAtRevision(t, own, t, null));
        });
        assertThat(asSystem).as("the system identity carries no provider role and reads every column").allMatch(ColumnVisibility::isAll);
    }

    @Test
    @DisplayName("an enrichment's columns follow its source's lists by qualified name")
    void enrichmentByQualifiedName() {
        final TableDefinitionEntity source = table(SOURCE);
        entry(source, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("project_id", ENRICHMENT + ".display_name")));
        final TableDefinitionEntity enrichment = enrichment();
        authenticateWith(EnumSet.noneOf(Privilege.class), "X");

        final ColumnVisibility visibility = access(SecurityMode.OIDC).visibleColumns(enrichment);
        assertThat(visibility.visible()).containsExactly("display_name");
        assertThat(access(SecurityMode.OIDC).visibleColumns(source).allows("project_id")).isTrue();
    }

    @Test
    @DisplayName("a non_sensitive selector on the source judges each enrichment column by its own classification")
    void enrichmentColumnsJudgedByTheirOwnClassification() {
        final TableDefinitionEntity source = table(SOURCE);
        columnsOf(SOURCE, column(SOURCE, "project_id", true));
        entry(source, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.NON_SENSITIVE_COLUMNS);
        final TableDefinitionEntity enrichment = enrichment();
        columnsOf(ENRICHMENT, column(ENRICHMENT, "label", false), column(ENRICHMENT, "note", true));
        authenticateWith(EnumSet.noneOf(Privilege.class), "X");

        assertThat(access(SecurityMode.OIDC).visibleColumns(enrichment).visible()).containsExactly("label");
        assertThat(access(SecurityMode.OIDC).visibleColumns(source).visible()).isEmpty();
    }

    @Test
    @DisplayName("an enrichment maintainer that may not read the source is judged a non_sensitive reader")
    void enrichmentMaintainer() {
        final TableDefinitionEntity source = table(SOURCE);
        entry(source, "X", List.of(Privilege.TABLE_READ), null, ColumnPolicy.list(List.of("project_id")));
        final TableDefinitionEntity enrichment = enrichment();
        columnsOf(ENRICHMENT, column(ENRICHMENT, "label", false), column(ENRICHMENT, "note", true));
        enrichment.getAccess().setModify(List.of("M"));
        authenticateWith(EnumSet.noneOf(Privilege.class), "M");

        assertThat(access(SecurityMode.OIDC).visibleColumns(enrichment).visible()).containsExactly("label");
    }

    @Test
    @DisplayName("a computed field is visible exactly when the columns it returns are")
    void computedFieldsFollowTheirColumns() {
        final ColumnMappingEntity body = column(ComputedFields.TABLE, "request_body", false);
        final ColumnMappingEntity markers = column(ComputedFields.TABLE, "request_cache_control", false);
        final List<ColumnMappingEntity> own = List.of(body, markers);
        final ColumnMappingEntity computed = ComputedFields.of(ComputedFields.TABLE, own).getFirst().column();

        assertThat(new ColumnVisibility(Set.of("request_body")).allows(computed, own)).isFalse();
        assertThat(new ColumnVisibility(Set.of("request_body", "request_cache_control")).allows(computed, own)).isTrue();
        assertThat(ColumnVisibility.ALL.allows(computed, own)).isTrue();
    }

    private TableDefinitionEntity table(String name) {
        final TableDefinitionEntity definition = new TableDefinitionEntity();
        definition.setName(name);
        definition.setType(TableType.SOURCE);
        when(definitions.findById(name)).thenReturn(Optional.of(definition));
        return definition;
    }

    private TableDefinitionEntity enrichment() {
        final TableDefinitionEntity enrichment = new TableDefinitionEntity();
        enrichment.setName(ENRICHMENT);
        enrichment.setType(TableType.ENRICHMENT);
        enrichment.setSourceTable(SOURCE);
        when(definitions.findById(ENRICHMENT)).thenReturn(Optional.of(enrichment));
        return enrichment;
    }

    private void columnsOf(String table, ColumnMappingEntity... own) {
        when(columns.findByTableNameOrderByOrdinal(table)).thenReturn(List.of(own));
    }

    /** Stores {@code role}'s entry on {@code table}: privileges, a row policy on {@code project} when {@code rowsProject} is set, and columns. */
    private void entry(TableDefinitionEntity table, String role, List<Privilege> privileges, String rowsProject, ColumnPolicy policy) {
        privileges.forEach(privilege -> {
            final List<String> roles = new ArrayList<>(table.getAccess().rolesFor(privilege));
            roles.add(role);
            table.getAccess().setRolesFor(privilege, roles);
        });
        if (rowsProject != null) {
            final Map<String, RowPolicy> policies = new TreeMap<>(rowPolicyCodec.read(table.getRowPolicies()));
            policies.put(role, new RowPolicy(new ComparisonNode(ComparisonOp.EQ,
                    List.of(new FieldExpr("project"), new ValueExpr(ValueType.STRING, rowsProject)))));
            table.setRowPolicies(rowPolicyCodec.write(policies));
        }
        if (policy != null) {
            final Map<String, ColumnPolicy> policies = new TreeMap<>(columnPolicyCodec.read(table.getColumnPolicies()));
            policies.put(role, policy);
            table.setColumnPolicies(columnPolicyCodec.write(policies));
        }
    }

    private static ColumnMappingEntity column(String table, String name, boolean sensitive) {
        final ColumnMappingEntity column = new ColumnMappingEntity();
        column.setTableName(table);
        column.setName(name);
        column.setSourceName(name);
        column.setSensitive(sensitive);
        return column;
    }

    @Test
    @DisplayName("unauthenticated in oidc mode reads and gets nothing")
    void unauthenticatedInOidcModeSeesNothing() {
        when(definitions.findById(anyString())).thenReturn(Optional.empty());
        final SensitiveColumnAccess access = access(SecurityMode.OIDC);
        assertThat(access.mayRead(SOURCE)).isFalse();
        assertThat(access.mayGet(SOURCE)).isFalse();
    }
}
