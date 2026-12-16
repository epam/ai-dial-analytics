package com.epam.aidial.analytics.web.security;

/**
 * The unit of authorization: one atomic application privilege, named {@code <OBJECT>_<VERB>} over the
 * object classes {@code TABLE}, {@code REGISTRY}, {@code AUDIT}, {@code SAVED_QUERY}, {@code DATA_SYNC} and
 * {@code SETTINGS}. A gate names the privilege it needs; a {@code roles-mapping} entry names the
 * privileges a provider role confers, directly or through a {@link RoleBundle}.
 *
 * <p>Four of these are <em>table-scoped</em>: they may be held globally, over every table, or granted on a
 * single table, with effective access the union of the two. Which four is classified in
 * {@code service.table.grant.PrivilegeScope}, next to the grant lists that carry them — a {@code TABLE_}
 * prefix does not itself imply table scope ({@code TABLE_CREATE} has no table to be scoped to).
 *
 * <p>The table privileges form two independent families: management ({@link #TABLE_GET}, conferred by
 * {@link #TABLE_MODIFY}) and query ({@link #TABLE_READ}). No privilege is a clearance on sensitive columns: which
 * columns a reader reads is its read-column policy.
 *
 * <p>Implication between privileges is stated once, in {@link PrivilegeImplications}, and admitted only
 * where it is disclosure-monotone, or where a privilege editing whole documents implies their read and no
 * read check consults it. Notably {@code TABLE_WRITE} implies nothing.
 */
public enum Privilege {

    /** See a table on the management surface: its definition and complete column inventory. */
    TABLE_GET,

    /** Query a table's rows, on the columns the caller's read-column policy admits. Confers no {@link #TABLE_GET}. */
    TABLE_READ,

    /** Insert rows into a table. Confers no read of any kind. */
    TABLE_WRITE,

    /** Evolve a table's schema, sensitive columns and the {@code sensitive} flag included, and update its description. */
    TABLE_MODIFY,

    /** Create a catalog table. Global-only: there is no table yet to scope it to. */
    TABLE_CREATE,

    /** Delete a catalog table. Global-only, deliberately not delegable by a grant. */
    TABLE_DELETE,

    /** Read and replace a table's access entries (privileges, row and column policies per role). Global-only. */
    TABLE_GRANT,

    /** Read the pipeline and sink control planes, and data-sync run status. */
    REGISTRY_READ,

    /** Author the registry: pipelines and pipeline execution. */
    REGISTRY_ADMIN,

    /** Read the audit activity feed. */
    AUDIT_READ,

    /** Advance ingestion without reference to a stored declaration (backfill). */
    DATA_SYNC_OPERATE,

    /** Read the saved queries and dashboards the caller may see. */
    SAVED_QUERY_READ,

    /**
     * Create, replace and delete the caller's own {@code personal} saved queries and {@code private}
     * dashboards. Implies {@link #SAVED_QUERY_READ}.
     */
    SAVED_QUERY_WRITE,

    /**
     * Create, replace and delete {@code common} saved queries and {@code public} dashboards, and change a
     * dashboard's visibility — curate shared definitions. Implies {@link #SAVED_QUERY_READ}.
     */
    SAVED_QUERY_PUBLISH,

    /** Read the instance settings. Global-only. */
    SETTINGS_READ,

    /** Replace the instance settings, each written whole. Global-only. Implies {@link #SETTINGS_READ}. */
    SETTINGS_WRITE;

}
