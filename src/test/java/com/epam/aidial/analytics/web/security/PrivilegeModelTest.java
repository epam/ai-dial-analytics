package com.epam.aidial.analytics.web.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The privilege vocabulary itself: the implication DAG, the bundles' closures, and the mapping parser.
 *
 * <p>These are the invariants everything else assumes. The bundles are stored minimally and closed by the
 * DAG, so a wrong edge would silently change what {@code FULL_ADMIN} and {@code READ_ONLY_ADMIN} confer —
 * and the change's whole compatibility claim is that those two keep exactly the authority the two
 * application roles carried.
 */
class PrivilegeModelTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    @DisplayName("the DAG has exactly the four admitted direct edges")
    void directEdges() {
        assertThat(PrivilegeImplications.directlyImplied(Privilege.TABLE_MODIFY))
                .containsExactly(Privilege.TABLE_GET);
        assertThat(PrivilegeImplications.directlyImplied(Privilege.SAVED_QUERY_WRITE))
                .containsExactly(Privilege.SAVED_QUERY_READ);
        assertThat(PrivilegeImplications.directlyImplied(Privilege.SAVED_QUERY_PUBLISH))
                .containsExactly(Privilege.SAVED_QUERY_READ);
        assertThat(PrivilegeImplications.directlyImplied(Privilege.SETTINGS_WRITE))
                .containsExactly(Privilege.SETTINGS_READ);
        // Every other privilege implies nothing at all — TABLE_READ and TABLE_GET included.
        final Set<Privilege> granting = EnumSet.of(Privilege.TABLE_MODIFY,
                Privilege.SAVED_QUERY_WRITE, Privilege.SAVED_QUERY_PUBLISH, Privilege.SETTINGS_WRITE);
        for (final Privilege privilege : Privilege.values()) {
            if (!granting.contains(privilege)) {
                assertThat(PrivilegeImplications.directlyImplied(privilege))
                        .as("%s must imply nothing", privilege)
                        .isEmpty();
            }
        }
    }

    @Test
    @DisplayName("both saved-query writes imply the read, and neither implies the other")
    void savedQueryWritesImplyRead() {
        // A saved query or dashboard is replaced whole, and a dashboard replace carries the generation a
        // read returned, so a write grant without the read could edit only what its holder remembered. No
        // read check consults either write, so each adds exactly the read to what its holder may see.
        assertThat(PrivilegeImplications.closureOf(Privilege.SAVED_QUERY_WRITE))
                .containsExactlyInAnyOrder(Privilege.SAVED_QUERY_WRITE, Privilege.SAVED_QUERY_READ);
        assertThat(PrivilegeImplications.closureOf(Privilege.SAVED_QUERY_PUBLISH))
                .containsExactlyInAnyOrder(Privilege.SAVED_QUERY_PUBLISH, Privilege.SAVED_QUERY_READ);
        assertThat(PrivilegeImplications.conferring(Privilege.SAVED_QUERY_READ)).containsExactlyInAnyOrder(
                Privilege.SAVED_QUERY_READ, Privilege.SAVED_QUERY_WRITE, Privilege.SAVED_QUERY_PUBLISH);
        assertThat(PrivilegeImplications.conferring(Privilege.SAVED_QUERY_WRITE))
                .containsExactly(Privilege.SAVED_QUERY_WRITE);
        assertThat(PrivilegeImplications.conferring(Privilege.SAVED_QUERY_PUBLISH))
                .containsExactly(Privilege.SAVED_QUERY_PUBLISH);
    }

    @Test
    @DisplayName("the settings write implies the settings read, and nothing implies the write")
    void settingsWriteImpliesRead() {
        assertThat(PrivilegeImplications.closureOf(Privilege.SETTINGS_WRITE))
                .containsExactlyInAnyOrder(Privilege.SETTINGS_WRITE, Privilege.SETTINGS_READ);
        assertThat(PrivilegeImplications.conferring(Privilege.SETTINGS_READ))
                .containsExactlyInAnyOrder(Privilege.SETTINGS_READ, Privilege.SETTINGS_WRITE);
        assertThat(PrivilegeImplications.conferring(Privilege.SETTINGS_WRITE))
                .containsExactly(Privilege.SETTINGS_WRITE);
    }

    @Test
    @DisplayName("every bundle reads the settings, and only the full administrator writes them")
    void settingsAcrossBundles() {
        for (final RoleBundle bundle : RoleBundle.values()) {
            assertThat(bundle.privileges()).as("%s reads the settings", bundle).contains(Privilege.SETTINGS_READ);
            assertThat(bundle.privileges().contains(Privilege.SETTINGS_WRITE))
                    .as("%s writes the settings", bundle)
                    .isEqualTo(bundle == RoleBundle.FULL_ADMIN);
        }
    }

    @Test
    @DisplayName("read and get are independent: neither implies the other, and modify implies get alone")
    void tableReadAndGetAreIndependent() {
        assertThat(PrivilegeImplications.closureOf(Privilege.TABLE_READ)).containsExactly(Privilege.TABLE_READ);
        assertThat(PrivilegeImplications.closureOf(Privilege.TABLE_GET)).containsExactly(Privilege.TABLE_GET);
        assertThat(PrivilegeImplications.closureOf(Privilege.TABLE_MODIFY)).containsExactlyInAnyOrder(
                Privilege.TABLE_MODIFY, Privilege.TABLE_GET);
    }

    @Test
    @DisplayName("write confers no read of any kind")
    void writeIsIsolated() {
        assertThat(PrivilegeImplications.closureOf(Privilege.TABLE_WRITE))
                .as("a row insert only confirms a column name the caller already guessed, so WRITE leaks the "
                        + "inventory without containing it")
                .containsExactly(Privilege.TABLE_WRITE);
        assertThat(PrivilegeImplications.conferring(Privilege.TABLE_READ))
                .doesNotContain(Privilege.TABLE_WRITE);
        assertThat(PrivilegeImplications.conferring(Privilege.TABLE_GET))
                .doesNotContain(Privilege.TABLE_WRITE);
    }

    @Test
    @DisplayName("conferring names every list a check must consult")
    void conferringSets() {
        assertThat(PrivilegeImplications.conferring(Privilege.TABLE_GET)).containsExactlyInAnyOrder(
                Privilege.TABLE_GET, Privilege.TABLE_MODIFY);
        assertThat(PrivilegeImplications.conferring(Privilege.TABLE_READ)).containsExactly(Privilege.TABLE_READ);
        assertThat(PrivilegeImplications.conferring(Privilege.TABLE_MODIFY))
                .containsExactly(Privilege.TABLE_MODIFY);
    }

    @Test
    @DisplayName("the retired table privileges are gone from the vocabulary, and the grant keys are the four verbs")
    void retiredPrivilegesAreGone() {
        assertThat(java.util.Arrays.stream(Privilege.values()).map(Enum::name))
                .doesNotContain("TABLE_LIST", "TABLE_SENSITIVE", "TABLE_READ_SENSITIVE");
        assertThat(com.epam.aidial.analytics.service.table.grant.PrivilegeScope.GRANTABLE.stream()
                .map(com.epam.aidial.analytics.service.table.grant.PrivilegeScope::grantKey))
                .containsExactly("get", "read", "write", "modify");
    }

    @Test
    @DisplayName("each bundle closes to exactly its expected privilege set, and carries its default selector")
    void bundleClosures() {
        assertThat(RoleBundle.FULL_ADMIN.privileges()).containsExactlyInAnyOrder(Privilege.values());
        assertThat(RoleBundle.FULL_ADMIN.selector()).isEqualTo("all");

        assertThat(RoleBundle.READ_ONLY_ADMIN.privileges()).containsExactlyInAnyOrder(
                Privilege.TABLE_READ, Privilege.TABLE_GET,
                Privilege.REGISTRY_READ, Privilege.AUDIT_READ,
                Privilege.SAVED_QUERY_READ, Privilege.SAVED_QUERY_WRITE, Privilege.SETTINGS_READ);
        assertThat(RoleBundle.READ_ONLY_ADMIN.selector()).isEqualTo("non_sensitive");

        assertThat(RoleBundle.READ_ONLY_ANALYTIC.privileges()).containsExactlyInAnyOrder(
                Privilege.TABLE_READ, Privilege.SAVED_QUERY_READ, Privilege.SAVED_QUERY_WRITE, Privilege.SETTINGS_READ);
        assertThat(RoleBundle.READ_ONLY_ANALYTIC.selector()).isEqualTo("non_sensitive");

        assertThat(RoleBundle.READ_ONLY_SENSITIVE_ANALYTIC.privileges()).containsExactlyInAnyOrder(
                Privilege.TABLE_READ, Privilege.SAVED_QUERY_READ, Privilege.SAVED_QUERY_WRITE, Privilege.SETTINGS_READ);
        assertThat(RoleBundle.READ_ONLY_SENSITIVE_ANALYTIC.selector()).isEqualTo("all");
    }

    @Test
    @DisplayName("the analyst bundles carry no administrative authority")
    void analystBundlesAreNotAdministrative() {
        final Set<Privilege> administrative = EnumSet.of(
                Privilege.TABLE_CREATE, Privilege.TABLE_DELETE, Privilege.TABLE_GRANT,
                Privilege.TABLE_WRITE, Privilege.TABLE_MODIFY, Privilege.REGISTRY_ADMIN,
                Privilege.DATA_SYNC_OPERATE, Privilege.SAVED_QUERY_PUBLISH, Privilege.AUDIT_READ,
                Privilege.SETTINGS_WRITE);
        assertThat(RoleBundle.READ_ONLY_ANALYTIC.privileges()).doesNotContainAnyElementsOf(administrative);
        assertThat(RoleBundle.READ_ONLY_SENSITIVE_ANALYTIC.privileges())
                .as("this bundle makes sensitive reads reachable without administrative authority")
                .doesNotContainAnyElementsOf(administrative);
    }

    @Test
    @DisplayName("bundles are stored minimally, not as their closure")
    void bundlesAreStoredMinimally() {
        assertThat(RoleBundle.READ_ONLY_SENSITIVE_ANALYTIC.declaredPrivileges())
                .as("one source of truth for implication: the DAG, not a hand-copied closure")
                .containsExactlyInAnyOrder(Privilege.TABLE_READ, Privilege.SAVED_QUERY_WRITE, Privilege.SETTINGS_READ);
        for (final RoleBundle bundle : RoleBundle.values()) {
            if (bundle != RoleBundle.FULL_ADMIN) {
                assertThat(bundle.declaredPrivileges())
                        .as("%s must not declare a privilege it already confers by implication", bundle)
                        .doesNotContain(Privilege.SAVED_QUERY_READ);
            }
        }
    }

    @Test
    @DisplayName("a mapping naming only a saved-query write confers the read as well")
    void mappingWriteConfersRead() {
        final Map<String, RoleMapping> mapping = RolesMappingParser.parse(jsonMapper,
                "{\"writer\":[\"SAVED_QUERY_WRITE\"],\"publisher\":[\"SAVED_QUERY_PUBLISH\"]}",
                "security.defaults.roles-mapping");
        assertThat(mapping.get("writer").privileges())
                .containsExactlyInAnyOrder(Privilege.SAVED_QUERY_WRITE, Privilege.SAVED_QUERY_READ);
        assertThat(mapping.get("publisher").privileges())
                .containsExactlyInAnyOrder(Privilege.SAVED_QUERY_PUBLISH, Privilege.SAVED_QUERY_READ);
    }

    @Test
    @DisplayName("a mapping accepts bundle and privilege names mixed, closed under implication")
    void mappingMixesBundlesAndPrivileges() {
        final Map<String, RoleMapping> mapping = RolesMappingParser.parse(jsonMapper,
                "{\"admin\":[\"FULL_ADMIN\"],\"viewer\":[\"TABLE_MODIFY\",\"SAVED_QUERY_READ\"]}",
                "security.defaults.roles-mapping");
        assertThat(mapping.get("admin").privileges()).containsExactlyInAnyOrder(Privilege.values());
        assertThat(mapping.get("viewer").privileges()).containsExactlyInAnyOrder(
                Privilege.TABLE_MODIFY, Privilege.TABLE_GET, Privilege.SAVED_QUERY_READ);
        assertThat(mapping.get("viewer").selector()).as("no read, no selector").isNull();
    }

    @Test
    @DisplayName("a role's selector: none without a read, else the object's columns, else its bundles' with all winning, else non_sensitive")
    void mappingSelectors() {
        final Map<String, RoleMapping> mapping = RolesMappingParser.parse(jsonMapper, "{"
                        + "\"bare\":[\"TABLE_READ\"],"
                        + "\"sensitive\":[\"READ_ONLY_SENSITIVE_ANALYTIC\"],"
                        + "\"both\":[\"READ_ONLY_ANALYTIC\",\"READ_ONLY_SENSITIVE_ANALYTIC\"],"
                        + "\"explicit\":{\"privileges\":[\"READ_ONLY_SENSITIVE_ANALYTIC\"],\"columns\":{\"selector\":\"non_sensitive\"}},"
                        + "\"object\":{\"privileges\":[\"TABLE_READ\"]},"
                        + "\"selectorOnly\":{\"columns\":{\"selector\":\"all\"}},"
                        + "\"getOnly\":{\"privileges\":[\"TABLE_GET\"],\"columns\":{\"selector\":\"all\"}}}",
                "security.defaults.roles-mapping");
        assertThat(mapping.get("bare")).isEqualTo(new RoleMapping(Set.of(Privilege.TABLE_READ), "non_sensitive"));
        assertThat(mapping.get("sensitive").selector()).isEqualTo("all");
        assertThat(mapping.get("both").selector()).isEqualTo("all");
        assertThat(mapping.get("explicit").selector()).isEqualTo("non_sensitive");
        assertThat(mapping.get("object")).isEqualTo(new RoleMapping(Set.of(Privilege.TABLE_READ), "non_sensitive"));
        assertThat(mapping.get("selectorOnly")).as("a selector grants nothing by itself").isEqualTo(new RoleMapping(Set.of(), null));
        assertThat(mapping.get("getOnly")).as("a mapping with no read carries no selector")
                .isEqualTo(new RoleMapping(Set.of(Privilege.TABLE_GET), null));
    }

    @Test
    @DisplayName("a retired privilege, a column list, an unknown selector or member, and a malformed value fail startup")
    void malformedMappingsFail() {
        for (final String value : java.util.List.of(
                "[\"TABLE_SENSITIVE\"]",
                "[\"TABLE_LIST\"]",
                "[\"TABLE_READ_SENSITIVE\"]",
                "{\"privileges\":[\"TABLE_READ\"],\"columns\":[\"a\"]}",
                "{\"privileges\":[\"TABLE_READ\"],\"columns\":{\"selector\":\"everything\"}}",
                "{\"privileges\":[\"TABLE_READ\"],\"columns\":{}}",
                "{\"privileges\":[\"TABLE_READ\"],\"columns\":\"all\"}",
                "{\"privileges\":[\"TABLE_READ\"],\"rows\":{}}",
                "{\"privileges\":\"TABLE_READ\"}",
                "\"TABLE_READ\"")) {
            assertThatThrownBy(() -> RolesMappingParser.parse(jsonMapper, "{\"analyst\":" + value + "}", "providers.p.roles-mapping"))
                    .as(value)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("providers.p.roles-mapping")
                    .hasMessageContaining("analyst");
        }
        assertThatThrownBy(() -> RolesMappingParser.parse(jsonMapper, "{\"analyst\":[\"TABLE_SENSITIVE\"]}", "providers.p.roles-mapping"))
                .hasMessageContaining("retired").hasMessageContaining("READ_ONLY_SENSITIVE_ANALYTIC");
        assertThatThrownBy(() -> RolesMappingParser.parse(jsonMapper, "{\"analyst\":[\"TABLE_READ_SENSITIVE\"]}", "providers.p.roles-mapping"))
                .hasMessageContaining("retired").hasMessageContaining("READ_ONLY_SENSITIVE_ANALYTIC");
        assertThatThrownBy(() -> RolesMappingParser.parse(jsonMapper, "{\"analyst\":[\"TABLE_LIST\"]}", "providers.p.roles-mapping"))
                .hasMessageContaining("retired").hasMessageContaining("Map the role to TABLE_GET");
    }

    @Test
    @DisplayName("an unknown mapping value fails startup, naming the value and the property")
    void unknownMappingValueFails() {
        assertThatThrownBy(() -> RolesMappingParser.parse(
                jsonMapper, "{\"analyst\":[\"TABLE_PEEK\"]}", "security.api-key.roles-mapping"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("TABLE_PEEK")
                .hasMessageContaining("security.api-key.roles-mapping")
                .hasMessageContaining("analyst");
    }

    @Test
    @DisplayName("a blank mapping yields no privileges rather than failing")
    void blankMappingIsEmpty() {
        assertThat(RolesMappingParser.parse(jsonMapper, "  ", "security.defaults.roles-mapping")).isEmpty();
        assertThat(RolesMappingParser.parse(jsonMapper, null, "security.defaults.roles-mapping")).isEmpty();
    }

    @Test
    @DisplayName("security.mode is matched case-insensitively and rejects anything else")
    void securityModeParsing() {
        assertThat(SecurityMode.parse("oidc")).isEqualTo(SecurityMode.OIDC);
        assertThat(SecurityMode.parse("OIDC")).isEqualTo(SecurityMode.OIDC);
        assertThat(SecurityMode.parse(" Oidc ")).isEqualTo(SecurityMode.OIDC);
        assertThat(SecurityMode.parse("none")).isEqualTo(SecurityMode.NONE);
        assertThat(SecurityMode.parse(null)).isEqualTo(SecurityMode.NONE);
        assertThat(SecurityMode.parse("")).isEqualTo(SecurityMode.NONE);
        assertThatThrownBy(() -> SecurityMode.parse("disabled"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("disabled")
                .hasMessageContaining("security.mode");
    }

    @Test
    @DisplayName("a provider entry replaces the default whole, and a role takes its selector from its own provider only")
    void selectorsStayWithTheirProvider() {
        final IdentityProviderUtils utils = new IdentityProviderUtils(jsonMapper,
                new SecurityProperties("oidc", false, false, new SecurityProperties.Defaults(
                        "{\"analysts\":{\"privileges\":[\"TABLE_READ\"],\"columns\":{\"selector\":\"all\"}}}", null, null)),
                new IdentityProvidersProperties(Map.of("a", provider("{\"analysts\":[\"READ_ONLY_ANALYTIC\"],\"S\":[\"READ_ONLY_SENSITIVE_ANALYTIC\"]}"))));
        final UserRolesResolver providerA = new UserRolesResolver(utils.getRolesMapping(
                provider("{\"analysts\":[\"READ_ONLY_ANALYTIC\"],\"S\":[\"READ_ONLY_SENSITIVE_ANALYTIC\"]}")));
        final UserRolesResolver providerB = new UserRolesResolver(utils.getRolesMapping(provider(null)));
        final java.util.List<org.springframework.security.core.GrantedAuthority> roles = java.util.List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority("analysts"),
                new org.springframework.security.core.authority.SimpleGrantedAuthority("S"));

        assertThat(providerA.selectors(roles)).isEqualTo(Map.of("analysts", "non_sensitive", "S", "all"));
        assertThat(providerB.selectors(roles)).as("the default entry, and no selector borrowed from provider a")
                .isEqualTo(Map.of("analysts", "all"));
        assertThat(providerB.resolve(roles)).containsExactly(Privilege.TABLE_READ);
    }

    private static IdentityProvidersProperties.ProviderConfig provider(String rolesMapping) {
        return new IdentityProvidersProperties.ProviderConfig(
                "https://issuer.example", "https://issuer.example/jwks", null, null, null, null, null, null, rolesMapping, null, null, null);
    }

    @Test
    @DisplayName("every entry point builds the same authority shape")
    void authorityShape() {
        assertThat(CallerAuthorities.build(
                        EnumSet.of(Privilege.TABLE_READ), java.util.List.of("analytics-viewers"), Map.of("analytics-viewers", "all")))
                .extracting(org.springframework.security.core.GrantedAuthority::getAuthority)
                .containsExactlyInAnyOrder("PRIVILEGE_TABLE_READ", "PROVIDER_ROLE_analytics-viewers",
                        ProviderRoleAuthority.selector("analytics-viewers", "all").getAuthority());
        assertThat(PrivilegeAuthority.parse("PRIVILEGE_TABLE_READ")).isEqualTo(Privilege.TABLE_READ);
        assertThat(PrivilegeAuthority.parse("PROVIDER_ROLE_analytics-viewers")).isNull();
    }
}
