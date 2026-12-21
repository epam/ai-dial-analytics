package com.epam.aidial.analytics.web.security;

import com.epam.aidial.analytics.service.table.grant.ColumnPolicy;
import org.apache.commons.lang3.StringUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Parses a {@code roles-mapping} property — {@code security.defaults.roles-mapping},
 * {@code providers.<name>.roles-mapping} or {@code security.api-key.roles-mapping} — into what each provider role
 * confers: its privileges and its default read-column selector ({@link RoleMapping}).
 *
 * <p>A mapping value is either a list naming {@link RoleBundle}s and {@link Privilege}s, mixed, or an object
 * {@code {"privileges": [...], "columns": {"selector": "all" | "non_sensitive"}}} whose {@code columns} is optional.
 * Every token is resolved here and the result is closed under {@link PrivilegeImplications}, so a bundle is never
 * observable below this point and implication has one source of truth. A role whose closed set lacks {@code TABLE_READ}
 * carries no selector, whatever its {@code columns} state. Otherwise its selector is, in order: the object's
 * {@code columns}; otherwise the union of its bundles' selectors, {@code all} winning; otherwise {@code non_sensitive}.
 *
 * <p>A token that names neither, a column list, an unknown selector or member, or a malformed value <b>fails
 * startup</b>, with an error naming the property and the role. Silently dropping it is what let a deployment believe
 * a role was mapped when it was not — the same failure mode as a mis-cased {@code security.mode}.
 */
public final class RolesMappingParser {

    private static final TypeReference<LinkedHashMap<String, JsonNode>> RAW_TYPE = new TypeReference<>() {
    };

    private static final String TO_SELECTOR = "Map the role to READ_ONLY_SENSITIVE_ANALYTIC, or use the object form with a "
            + "selector, {\"privileges\": [\"TABLE_READ\", ...], \"columns\": {\"selector\": \"all\"}}";

    /** Each retired privilege name, with what replaces it. */
    private static final Map<String, String> RETIRED = Map.of(
            "TABLE_SENSITIVE", "no privilege is a clearance on sensitive columns. " + TO_SELECTOR,
            "TABLE_READ_SENSITIVE", "no privilege is a clearance on sensitive columns. " + TO_SELECTOR,
            "TABLE_LIST", "listing tables is part of TABLE_GET. Map the role to TABLE_GET, or drop the name");

    private RolesMappingParser() {
    }

    /**
     * Parses {@code json} into role name → what it confers. A blank value yields an empty mapping.
     *
     * @param propertyName the property the JSON came from, named in any failure
     */
    public static Map<String, RoleMapping> parse(JsonMapper jsonMapper, String json, String propertyName) {
        if (StringUtils.isBlank(json)) {
            return Map.of();
        }
        final Map<String, JsonNode> raw;
        try {
            raw = jsonMapper.readValue(json, RAW_TYPE);
        } catch (JacksonException ex) {
            throw new IllegalStateException("Invalid " + propertyName + " JSON: " + ex.getMessage(), ex);
        }
        final Map<String, RoleMapping> result = new LinkedHashMap<>();
        raw.forEach((role, value) -> result.put(role, resolve(value, role, propertyName)));
        return Map.copyOf(result);
    }

    /** One role's mapping value, the list or the object form. */
    private static RoleMapping resolve(JsonNode value, String role, String propertyName) {
        if (value == null || value.isNull()) {
            return RoleMapping.NONE;
        }
        if (value.isArray()) {
            return fromTokens(value, null, role, propertyName);
        }
        if (!value.isObject()) {
            throw invalid(propertyName, role, "the value must be a list of bundles and privileges, or an object "
                    + "{\"privileges\": [...], \"columns\": {\"selector\": \"all\" | \"non_sensitive\"}}");
        }
        for (final String member : value.propertyNames()) {
            if (!"privileges".equals(member) && !"columns".equals(member)) {
                throw invalid(propertyName, role, "unknown member '" + member + "'; the object takes 'privileges' and 'columns'");
            }
        }
        final JsonNode privileges = value.get("privileges");
        if (privileges != null && !privileges.isNull() && !privileges.isArray()) {
            throw invalid(propertyName, role, "'privileges' must be a list of bundles and privileges");
        }
        return fromTokens(privileges, selector(value.get("columns"), role, propertyName), role, propertyName);
    }

    /** The {@code columns} of the object form: absent, or a selector object naming {@code all} or {@code non_sensitive}. */
    private static String selector(JsonNode columns, String role, String propertyName) {
        if (columns == null || columns.isNull()) {
            return null;
        }
        if (columns.isArray()) {
            throw invalid(propertyName, role, "'columns' takes a selector, not a column list: a mapping is not validated "
                    + "against the catalog and would not follow a rename or drop, so list columns on a table's access entry");
        }
        final JsonNode selector = columns.get("selector");
        if (!columns.isObject() || columns.size() != 1 || selector == null || !selector.isString()
                || !ColumnPolicy.SELECTORS.contains(selector.asString())) {
            throw invalid(propertyName, role, "'columns' must be {\"selector\": \"all\"} or {\"selector\": \"non_sensitive\"}");
        }
        return selector.asString();
    }

    /** Resolves a token list to the closed privilege set it confers and the role's default selector. */
    private static RoleMapping fromTokens(JsonNode tokens, String explicitSelector, String role, String propertyName) {
        final Set<Privilege> declared = EnumSet.noneOf(Privilege.class);
        String bundleSelector = null;
        if (tokens != null && !tokens.isNull()) {
            for (final JsonNode token : tokens) {
                if (!token.isString()) {
                    throw invalid(propertyName, role, "'" + token + "' is not a bundle or privilege name");
                }
                final String name = token.asString().trim();
                final RoleBundle bundle = RoleBundle.byName(name);
                if (bundle != null) {
                    declared.addAll(bundle.declaredPrivileges());
                    bundleSelector = ColumnPolicy.ALL.equals(bundleSelector) ? bundleSelector : bundle.selector();
                } else {
                    declared.add(privilege(name, token.asString(), role, propertyName));
                }
            }
        }
        final Set<Privilege> closed = Set.copyOf(PrivilegeImplications.closure(declared));
        if (!closed.contains(Privilege.TABLE_READ)) {
            // the role may still govern through another mapping's read, so a selector kept here would widen that read
            return new RoleMapping(closed, null);
        }
        final String selector = explicitSelector != null ? explicitSelector : bundleSelector;
        return new RoleMapping(closed, selector != null ? selector : ColumnPolicy.NON_SENSITIVE);
    }

    /** One privilege name, or a startup failure. */
    private static Privilege privilege(String name, String token, String role, String propertyName) {
        for (final Privilege privilege : Privilege.values()) {
            if (privilege.name().equals(name)) {
                return privilege;
            }
        }
        if (RETIRED.containsKey(name)) {
            throw invalid(propertyName, role, "'" + token + "' was retired: " + RETIRED.get(name));
        }
        throw invalid(propertyName, role, "it maps to '" + token + "', which names neither a bundle nor a privilege. "
                + "Bundles: " + Arrays.toString(RoleBundle.values()) + "; privileges: " + Arrays.toString(Privilege.values()));
    }

    private static IllegalStateException invalid(String propertyName, String role, String why) {
        return new IllegalStateException("Invalid " + propertyName + ": role '" + role + "': " + why);
    }
}
