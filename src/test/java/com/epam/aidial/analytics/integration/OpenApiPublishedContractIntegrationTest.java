package com.epam.aidial.analytics.integration;

import com.epam.aidial.analytics.service.query.model.Expr;
import com.epam.aidial.analytics.service.query.model.PageSpec;
import com.epam.aidial.analytics.service.query.model.StructuredQuery;
import com.epam.aidial.analytics.web.dto.dashboard.DashboardRequestDto;
import com.epam.aidial.analytics.web.dto.query.saved.SavedQueryRequestDto;
import com.epam.aidial.analytics.web.dto.table.PatchSchemaRequest;
import com.epam.aidial.analytics.web.dto.table.UpdateTableRequest;
import com.epam.aidial.analytics.web.dto.table.access.PutAccessEntryRequest;
import com.epam.aidial.analytics.web.openapi.OpenApiMarkings;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialects;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the <b>published</b> OpenAPI document says, as opposed to what the handlers do: the registry's optional
 * enum filters, and the operation ids, tags and {@code x-preview} / {@code x-internal} extensions a generated
 * client depends on ({@code openspec/specs/openapi-document/spec.md}).
 *
 * <p>These are the assertions whose absence let a contract defect ship. Nothing in this repo asserted
 * {@code /v3/api-docs} at all, so a parameter whose default was correct in code, correct in its own prose
 * description, and <em>absent</em> from the document looked fine at every level a test was looking. It was
 * not fine: a generated client, an OpenAPI-rendered filter form and a {@code <select>} built from an enum
 * with no empty option all fill an optional parameter from its first accepted value or its {@code example},
 * so the published ordering and example <em>are</em> the effective default for every such caller. With
 * {@code compiled} first and {@code example = "compiled"}, callers that never mentioned {@code view} sent
 * {@code view=compiled} — answered 200 with authored declarations under the compiled name until the
 * contract guard turned that silent mis-answer into a refusal.
 *
 * <p>Boots over PostgreSQL only: the document is produced by springdoc from the controller annotations, so
 * no ClickHouse backend is involved in generating it.
 */
class OpenApiPublishedContractIntegrationTest extends AbstractPostgresIntegrationTest {

    private static final String LIST_PATH = "/v1/pipelines";
    private static final String READ_PATH = "/v1/pipelines/{name}";
    private static final String BACKFILL_PATH = "/v1/data-sync/backfill";
    private static final String ACCESS_PATH = "/v1/tables/{name}/access";
    private static final String PREVIEW = OpenApiMarkings.PREVIEW;
    private static final String INTERNAL = OpenApiMarkings.INTERNAL;
    private static final String QUERIES_PATH = "/v1/queries/";

    /** Request bodies the service reads, each checked against the schema its operation publishes. */
    private static final List<Body> ACCEPTED_BODIES = List.of(
            new Body("post /v1/queries/execute", StructuredQuery.class, """
                    {"entity": "dial_usage_log", "mode": "row", "select": [{"expr": {"type": "field", "name": "chat_id"}}],
                     "filter": {"op": "eq", "args": [{"type": "field", "name": "chat_id"}, {"type": "value", "value_type": "null", "value": null}]}}
                    """),
            new Body("post /v1/queries/execute", StructuredQuery.class, """
                    {"entity": "dial_usage_log", "mode": "row",
                     "filter": {"op": "eq", "args": [{"type": "field", "name": "chat_id"}, {"type": "value", "value_type": "null"}]}}
                    """),
            new Body("put /v1/tables/{name}/access", PutAccessEntryRequest.class, """
                    {"generation": 3, "privileges": ["get", "read"], "rows": null, "columns": {"selector": "non_sensitive"}}
                    """),
            new Body("put /v1/tables/{name}/access", PutAccessEntryRequest.class, """
                    {"generation": 3, "privileges": ["get"], "rows": null, "columns": null}
                    """),
            new Body("put /v1/tables/{name}/access", PutAccessEntryRequest.class, """
                    {"generation": 3, "privileges": null, "rows": {"where": "project = 'project-1'"}, "columns": ["project"]}
                    """),
            new Body("post /v1/dashboards", DashboardRequestDto.class, """
                    {"name": "Weekly adoption", "visibility": "private", "generation": null, "time": null,
                     "settings": {"theme": "dark", "filters": {"project": ["project-1"]}, "refresh": 60},
                     "widgets": [{"id": "w1", "saved_query_id": "sq_1", "layout": {"x": 0, "y": 0, "w": 6, "h": 4},
                                  "settings": {"color": "blue", "stacked": true}}]}
                    """),
            new Body("put /v1/dashboards/{id}", DashboardRequestDto.class, """
                    {"name": "Weekly adoption", "generation": 3, "settings": null, "time": {"mode": "relative", "period": "P7D"},
                     "widgets": [{"id": "w1", "saved_query_id": "sq_1", "layout": {"x": 0, "y": 0, "w": 6, "h": 4}, "settings": null}]}
                    """),
            new Body("post /v1/saved-queries", SavedQueryRequestDto.class, """
                    {"name": "Daily cost", "sql": "SELECT count(*) FROM dial_usage_log", "time": null,
                     "chart": {"type": null, "x_field": null, "y_field": null}}
                    """),
            new Body("patch /v1/tables/{name}/schema", PatchSchemaRequest.class, """
                    {"ttl": null, "drop": ["old_column"]}
                    """),
            new Body("patch /v1/tables/{name}/schema", PatchSchemaRequest.class, """
                    {"update": [{"name": "email", "tag": null, "display_name": null, "description": null, "sensitive": null, "heavy": null}]}
                    """),
            new Body("put /v1/tables/{name}", UpdateTableRequest.class, """
                    {"description": null, "tag_order": null}
                    """),
            new Body("post /v1/otel/sink/{sinkName}/v1/logs", JsonNode.class, """
                    {"resourceLogs": [{"resource": {"attributes": []}, "scopeLogs": []}]}
                    """),
            new Body("post /v1/otel/sink/{sinkName}/v1/traces", JsonNode.class, """
                    {"resourceSpans": [{"resource": {"attributes": []}, "scopeSpans": []}]}
                    """),
            new Body("post /v1/otel/sink/{sinkName}/v1/metrics", JsonNode.class, """
                    {"resourceMetrics": [{"resource": {"attributes": []}, "scopeMetrics": []}]}
                    """));

    @Autowired
    private JsonMapper jsonMapper;

    /**
     * The default has to be published, not merely true. Both reads carry {@code view}, and a consumer that
     * reads only this document must arrive at {@code source} for both.
     *
     * <p>The {@code enum} assertion is not redundant with the default one: the rejected alternative in this
     * change's design — supplying {@code schema} on {@code @Parameter} — can publish the default while
     * <em>replacing</em> springdoc's derived schema, dropping the accepted values entirely. A test that
     * checked only the default would pass that broken document.
     */
    @Test
    void viewPublishesSourceAsItsDefaultOnBothPipelineReads() throws Exception {
        final JsonNode document = document();

        for (final String path : List.of(LIST_PATH, READ_PATH)) {
            final JsonNode view = parameter(document, path, "view");

            assertThat(view.path("schema").path("default").asString())
                    .as("published default of view on GET %s", path)
                    .isEqualTo("source");
            assertThat(values(view))
                    .as("published accepted values of view on GET %s", path)
                    .containsExactly("source", "compiled");
            assertThat(view.path("example").asString())
                    .as("published example of view on GET %s", path)
                    .isEqualTo("source");
        }
    }

    /**
     * {@code kind} is the parameter that must <b>not</b> gain a default, for the opposite reason: an absent
     * {@code kind} returns every kind, so publishing one would silently narrow a listing that asked to be
     * unnarrowed — dropping rows rather than refusing, which is worse than the defect above. It still owes
     * an ordering, because {@code external} is declared but unimplemented and a form picking the first or
     * the middle member must not land on it.
     */
    @Test
    void kindPublishesNoDefaultAndOffersTheUnimplementedKindLast() throws Exception {
        final JsonNode kind = parameter(document(), LIST_PATH, "kind");

        assertThat(kind.path("schema").has("default"))
                .as("kind must publish no default: an absent kind returns every kind")
                .isFalse();
        assertThat(values(kind))
                .as("published accepted values of kind")
                .endsWith("external");
    }

    /**
     * The backfill list's {@code state} filter publishes its <b>wire</b> spelling. The enum has no {@code @JsonValue},
     * so without an explicit schema springdoc would publish the constant names, which the binder accepts but the
     * status never reports. Like {@code kind}, an absent {@code state} means every run, so it must publish no default.
     */
    @Test
    void backfillStatePublishesItsWireValuesAndNoDefault() throws Exception {
        final JsonNode state = parameter(document(), BACKFILL_PATH, "state");

        assertThat(state.path("schema").has("default"))
                .as("state must publish no default: an absent state lists every run")
                .isFalse();
        assertThat(values(state))
                .as("published accepted values of state")
                .containsExactly("running", "completed", "failed");
    }

    /**
     * The access list and the one-role read are two handlers on one path and method, which OpenAPI cannot tell apart.
     * The document must publish them as one {@code GET} whose {@code role} is optional, with both answers described:
     * a required {@code role} would leave a generated client no way to list the entries.
     */
    @Test
    void tableAccessPublishesOneGetWithAnOptionalRoleCoveringListAndRead() throws Exception {
        final JsonNode document = document();
        final JsonNode get = document.path("paths").path(ACCESS_PATH).path("get");
        final JsonNode role = parameter(document, ACCESS_PATH, "role");

        assertThat(role.path("in").asString()).isEqualTo("query");
        assertThat(role.path("required").asBoolean(false)).as("role must be optional: without it the GET lists every entry").isFalse();
        assertThat(role.path("description").asString()).contains("omit it to list every role's entry");
        assertThat(get.path("summary").asString()).contains("List a table's access entries").contains("read one role's entry");
        assertThat(get.path("description").asString()).contains("Without `role`").contains("With `role`");
        final List<String> answers = new ArrayList<>();
        for (final JsonNode media : get.path("responses").path("200").path("content")) {
            media.path("schema").path("oneOf").forEach(shape -> answers.add(shape.path("$ref").asString()));
        }
        assertThat(answers).containsExactlyInAnyOrder("#/components/schemas/AccessEntriesDto", "#/components/schemas/AccessEntryDto");
        for (final String method : List.of("put", "delete")) {
            final JsonNode required = document.path("paths").path(ACCESS_PATH).path(method).path("parameters");
            assertThat(required.toString()).as("%s keeps a required role", method).contains("\"name\":\"role\"");
            for (final JsonNode parameter : required) {
                if ("role".equals(parameter.path("name").asString())) {
                    assertThat(parameter.path("required").asBoolean(false)).as("%s role required", method).isTrue();
                }
            }
        }
    }

    /**
     * Handlers that share a Java method name publish resource-named ids. Derived from the method name, all three
     * were {@code create} and told apart only by a scan-order {@code _N} suffix.
     */
    @Test
    void handlersSharingMethodNamePublishResourceNamedIds() throws Exception {
        final JsonNode document = document();

        assertThat(operation(document, "post", "/v1/dashboards").path("operationId").asString()).isEqualTo("createDashboard");
        assertThat(operation(document, "post", "/v1/saved-queries").path("operationId").asString()).isEqualTo("createSavedQuery");
        assertThat(operation(document, "post", "/v1/tables").path("operationId").asString()).isEqualTo("createTable");
        final List<String> suffixed = new ArrayList<>();
        forEachOperation(document, (name, op) -> {
            if (op.path("operationId").asString().matches(".*_\\d+")) {
                suffixed.add(name);
            }
        });
        assertThat(suffixed).as("operations with a collision suffix").isEmpty();
    }

    /**
     * The query surfaces share one tag, declared once, whose description carries the experimental status. The set
     * is derived from the path, not from the tag: an operation under {@code /v1/queries/} that declares another tag
     * fails here, and so does a {@code Queries} operation outside that path.
     */
    @Test
    void querySurfacesShareTheQueriesTag() throws Exception {
        final JsonNode document = document();

        final List<String> violations = new ArrayList<>();
        forEachOperation(document, (name, op) -> {
            final boolean query = isQueryOperation(name);
            final List<String> tags = strings(op.path("tags"));
            if (query && !tags.equals(List.of("Queries"))) {
                violations.add(name + " is under " + QUERIES_PATH + " but publishes tags " + tags);
            } else if (!query && tags.contains("Queries")) {
                violations.add(name + " publishes the Queries tag but is not under " + QUERIES_PATH);
            }
        });
        assertThat(violations).as("operations whose path and Queries tag disagree").isEmpty();
        assertThat(queryOperations(document)).as("the query surfaces must be found, or this test passes vacuously").hasSizeGreaterThanOrEqualTo(5);
        final List<JsonNode> declared = new ArrayList<>();
        document.path("tags").forEach(tag -> {
            if ("Queries".equals(tag.path("name").asString())) {
                declared.add(tag);
            }
        });
        assertThat(declared).as("the Queries tag is declared once").hasSize(1);
        assertThat(declared.getFirst().path("description").asString()).contains("Experimental");
        assertThat(document.toString()).doesNotContain("Structured Queries (experimental)");
    }

    /**
     * Every operation publishes exactly one tag, and every tag in use is declared once at the top level with a
     * description. Checked on the document as well as on the annotations, because a tag can also arrive through
     * {@code @Operation(tags = …)} with no {@code @Tag} declaring it.
     */
    @Test
    void everyOperationCarriesOneDeclaredDescribedTag() throws Exception {
        final JsonNode document = document();
        final Map<String, Integer> declared = new HashMap<>();
        document.path("tags").forEach(tag -> {
            assertThat(tag.path("description").asString("")).as("description of tag %s", tag.path("name")).isNotBlank();
            declared.merge(tag.path("name").asString(), 1, Integer::sum);
        });
        assertThat(declared.values()).as("each tag is declared once").allMatch(count -> count == 1);
        final List<String> violations = new ArrayList<>();
        forEachOperation(document, (name, op) -> {
            final List<String> tags = strings(op.path("tags"));
            if (tags.size() != 1) {
                violations.add(name + " publishes tags " + tags);
            } else if (!declared.containsKey(tags.getFirst())) {
                violations.add(name + " publishes the undeclared tag " + tags.getFirst());
            }
        });
        assertThat(violations).as("operations without exactly one declared tag").isEmpty();
    }

    /**
     * {@code x-preview} is the boolean {@code true} on every operation under {@code /v1/queries/} and absent on every
     * other operation, so a new query endpoint without the marking fails whatever tag it declares.
     */
    @Test
    void querySurfacesAreMarkedPreview() throws Exception {
        final JsonNode document = document();

        final List<String> violations = new ArrayList<>();
        forEachOperation(document, (name, op) -> {
            final boolean query = isQueryOperation(name);
            final JsonNode preview = op.path(PREVIEW);
            if (query && !(preview.isBoolean() && preview.asBoolean())) {
                violations.add(name + " is under " + QUERIES_PATH + " but does not carry x-preview: true as a boolean");
            } else if (!query && op.has(PREVIEW)) {
                violations.add(name + " carries x-preview but is not under " + QUERIES_PATH);
            }
        });
        assertThat(violations).as("operations whose path and x-preview disagree").isEmpty();
        for (final String[] op : List.of(new String[] {"get", LIST_PATH}, new String[] {"post", "/v1/saved-queries"},
                new String[] {"get", "/v1/dashboards"})) {
            assertThat(operation(document, op[0], op[1]).has(PREVIEW)).as("%s %s carries no x-preview", op[0], op[1]).isFalse();
        }
    }

    /**
     * {@code x-internal} marks the OTLP receivers and the runner data plane, and nothing a client calls: not the
     * operator surfaces {@code preview} and {@code refresh} beside the runner endpoints, nor the sink registry.
     */
    @Test
    void machineProducerOperationsAreMarkedInternal() throws Exception {
        final JsonNode document = document();

        for (final String path : List.of("/v1/pipelines/{name}/scan", "/v1/pipelines/{name}/group-rows",
                "/v1/pipelines/{name}/materialize", "/v1/pipelines/{name}/rows", "/v1/otel/sink/{sinkName}/v1/logs",
                "/v1/otel/sink/{sinkName}/v1/traces", "/v1/otel/sink/{sinkName}/v1/metrics")) {
            final JsonNode internal = operation(document, "post", path).path(INTERNAL);
            assertThat(internal.isBoolean() && internal.asBoolean()).as("POST %s carries x-internal: true as a boolean", path).isTrue();
        }
        for (final String[] op : List.of(new String[] {"post", "/v1/pipelines/{name}/preview"},
                new String[] {"post", "/v1/pipelines/{name}/refresh"}, new String[] {"get", LIST_PATH},
                new String[] {"post", "/v1/queries/execute"}, new String[] {"post", "/v1/otel/sinks"})) {
            assertThat(operation(document, op[0], op[1]).has(INTERNAL)).as("%s %s carries no x-internal", op[0], op[1]).isFalse();
        }
    }

    /**
     * The top-level tags are in name order, which is the heading order Swagger UI shows. springdoc's own order is
     * hash order, so without the sort it would move when a tag's description changes.
     */
    @Test
    void topLevelTagsAreSortedByName() throws Exception {
        final List<String> names = new ArrayList<>();
        document().path("tags").forEach(tag -> names.add(tag.path("name").asString()));

        assertThat(names).isSortedAccordingTo(Comparator.naturalOrder()).hasSizeGreaterThan(1);
    }

    /**
     * A polymorphic body maps each discriminator value Jackson reads to its subtype's schema. Without the mapping a
     * generator falls back to the schema names ({@code FieldExpr}) as the values of {@code type}, which the service refuses.
     * The mapping is on the base component and on every {@code oneOf} of its subtypes that a member is published as, and
     * each subtype pins {@code type} to its own value, so the {@code oneOf} is disjoint for a validator that ignores the
     * discriminator: {@code {"type": "field", "name": "x"}} matches {@code FieldExpr} alone.
     */
    @Test
    void polymorphicBodiesMapEachDiscriminatorValueToItsSubtype() throws Exception {
        final JsonNode document = document();
        final JsonNode schemas = document.path("components").path("schemas");

        for (final Class<?> base : List.of(Expr.class, PageSpec.class)) {
            final Map<String, String> expected = new TreeMap<>();
            for (final JsonSubTypes.Type subtype : base.getAnnotation(JsonSubTypes.class).value()) {
                expected.put(subtype.name(), "#/components/schemas/" + subtype.value().getSimpleName());
            }
            final Map<String, String> published = new TreeMap<>();
            schemas.path(base.getSimpleName()).path("discriminator").path("mapping").properties()
                    .forEach(entry -> published.put(entry.getKey(), entry.getValue().asString()));
            assertThat(published).as("discriminator mapping of %s", base.getSimpleName()).isEqualTo(expected);
            expected.forEach((id, ref) -> {
                final JsonNode own = ownMembers(schemas.path(ref.substring(ref.lastIndexOf('/') + 1)));
                assertThat(strings(own.path("properties").path("type").path("enum"))).as("%s pins type", ref).containsExactly(id);
                assertThat(strings(own.path("required"))).as("%s requires type", ref).contains("type");
            });
        }
        final Map<String, JsonNode> mappings = new HashMap<>();
        schemas.forEach(schema -> {
            if (schema.path("discriminator").path("mapping").isObject()) {
                mappings.put(refSet(stringMap(schema.path("discriminator").path("mapping")).values()), schema.path("discriminator"));
            }
        });
        final List<String> inlineUnmapped = new ArrayList<>();
        final List<String> inlineMapped = new ArrayList<>();
        forEachSchema(document, "", (path, schema) -> {
            if (!schema.path("oneOf").isArray()) {
                return;
            }
            final List<String> refs = new ArrayList<>();
            schema.path("oneOf").forEach(member -> refs.add(member.path("$ref").asString("")));
            final JsonNode discriminator = mappings.get(refSet(refs));
            if (discriminator != null) {
                if (discriminator.equals(schema.path("discriminator"))) {
                    inlineMapped.add(path);
                } else {
                    inlineUnmapped.add(path);
                }
            }
        });
        assertThat(inlineUnmapped).as("oneOf of a base's subtypes without the base's discriminator").isEmpty();
        assertThat(inlineMapped).as("members published as a oneOf of subtypes must be found, or this check passes vacuously")
                .anyMatch(path -> path.endsWith("OutputColumn.properties.expr"))
                .anyMatch(path -> path.endsWith("StructuredQuery.properties.page"));
        final List<String> unmapped = new ArrayList<>();
        final List<String> dangling = new ArrayList<>();
        schemas.properties().forEach(entry -> {
            final JsonNode discriminator = entry.getValue().path("discriminator");
            if (discriminator.isObject() && discriminator.path("mapping").isEmpty()) {
                unmapped.add(entry.getKey());
            }
            discriminator.path("mapping").properties().forEach(mapped -> {
                final String ref = mapped.getValue().asString();
                if (!schemas.has(ref.substring(ref.lastIndexOf('/') + 1))) {
                    dangling.add(entry.getKey() + "." + mapped.getKey() + " -> " + ref);
                }
            });
        });
        assertThat(unmapped).as("schemas with a discriminator but no mapping").isEmpty();
        assertThat(dangling).as("discriminator mappings to a schema the document does not publish").isEmpty();
    }

    /**
     * A filter node is chosen by its {@code op}, whose values the two wire nodes split between them, so their {@code oneOf}
     * is disjoint without a discriminator. The subquery node the SQL front end builds internally is no wire shape, and the
     * internal relation model behind it is not published.
     */
    @Test
    void filterNodesPublishOnlyTheWireNodes() throws Exception {
        final JsonNode schemas = document().path("components").path("schemas");

        final List<String> refs = new ArrayList<>();
        property(schemas, "StructuredQuery", "having").path("oneOf").forEach(member -> refs.add(member.path("$ref").asString()));
        assertThat(refs).containsExactlyInAnyOrder("#/components/schemas/ComparisonNode", "#/components/schemas/LogicalNode");
        for (final String internal : List.of("SubqueryNode", "CompositeQuery", "EntityRelation", "JoinRelation", "ScalarSubqueryExpr")) {
            assertThat(schemas.has(internal)).as("internal model %s is not published", internal).isFalse();
        }
        final List<String> comparison = strings(ownMembers(schemas.path("ComparisonNode")).path("properties").path("op").path("enum"));
        final List<String> logical = strings(ownMembers(schemas.path("LogicalNode")).path("properties").path("op").path("enum"));
        assertThat(logical).containsExactlyInAnyOrder("and", "or", "not");
        assertThat(comparison).isNotEmpty().doesNotContainAnyElementsOf(logical);
    }

    /**
     * A body enum publishes what the service writes: lower case, the global enum spelling, unless the enum pins its own
     * token with {@code @JsonValue}. A request parameter publishes what its binder accepts: the constant name under
     * Spring's converter, the wire token where the handler binds it itself.
     */
    @Test
    void bodyEnumsPublishTheValuesTheServiceWrites() throws Exception {
        final JsonNode document = document();
        final JsonNode schemas = document.path("components").path("schemas");

        for (final String schema : List.of("CreateTransformRequest", "PatchTransformRequest", "PipelineTransformDto")) {
            assertThat(strings(schemas.path(schema).path("properties").path("preset").path("enum")))
                    .as("%s.preset", schema).containsExactly("chat_completion", "dial_app_route");
            assertThat(strings(schemas.path(schema).path("properties").path("type").path("enum")))
                    .as("%s.type", schema).containsExactly("llm", "sql");
        }
        assertThat(strings(schemas.path("SavedQueryDto").path("properties").path("result_view").path("enum"))).containsExactly("table", "chart");
        assertThat(strings(schemas.path("ImportEntry").path("properties").path("import_action").path("enum")))
                .as("an enum pinned by @JsonValue keeps its token").containsExactly("CREATE", "UPDATE", "SKIP", "FAIL");
        final List<JsonNode> policies = new ArrayList<>();
        operation(document, "post", "/v1/catalog/import").path("parameters").forEach(parameter -> {
            if ("resolution_policy".equals(parameter.path("name").asString())) {
                policies.add(parameter);
            }
        });
        assertThat(policies).as("POST /v1/catalog/import publishes resolution_policy").hasSize(1);
        assertThat(values(policies.get(0))).as("a request parameter bound by Spring's converter keeps the constant name")
                .containsExactly("FAIL_IF_EXISTS", "SKIP_IF_EXISTS", "OVERWRITE");
        assertThat(values(parameter(document, LIST_PATH, "kind"))).as("a request parameter its handler binds publishes the wire token")
                .containsExactly("aggregate", "enrich", "external");
    }

    /**
     * A {@code JsonNode} member publishes the type its {@code @Schema} declares (any value when it declares none, which
     * {@code WireFormatModelConverterTest} covers). The Jackson 3 node class is no model of its own: introspected as a
     * bean, it published the node's getters.
     */
    @Test
    void jsonNodeMembersPublishTheirDeclaredType() throws Exception {
        final JsonNode schemas = document().path("components").path("schemas");

        assertThat(schemas.has("JsonNode")).as("the JsonNode class is not published as a model").isFalse();
        assertThat(types(property(schemas, "DashboardRequestDto", "settings"))).containsExactly("object", "null");
        assertThat(types(property(schemas, "DashboardRequestDto", "generation"))).containsExactly("integer", "null");
        assertThat(types(property(schemas, "DashboardDto", "settings"))).containsExactly("object");
        assertThat(types(property(schemas, "WidgetRequestDto", "row_limit"))).containsExactly("integer");
        assertThat(types(property(schemas, "WidgetRequestDto", "settings"))).containsExactly("object", "null");
        assertThat(types(property(schemas, "LayoutRequestDto", "x"))).containsExactly("integer");
        final JsonNode generation = property(schemas, "PutAccessEntryRequest", "generation");
        assertThat(types(generation)).containsExactly("integer");
        assertThat(generation.path("format").asString()).isEqualTo("int64");
        assertThat(types(property(schemas, "DashboardWidget", "settings"))).containsExactly("object");
        for (final String schema : List.of("DashboardRequestDto", "DashboardDto", "WidgetRequestDto", "DashboardWidget")) {
            assertThat(property(schemas, schema, "settings").path("additionalProperties").asBoolean(false))
                    .as("%s.settings admits any members", schema).isTrue();
        }
    }

    /** Members the service accepts as {@code null} admit {@code null} in the document, so a generated client may send it. */
    @Test
    void nullableMembersAdmitNull() throws Exception {
        final JsonNode schemas = document().path("components").path("schemas");

        assertThat(types(property(schemas, "SavedQueryChart", "x_field"))).containsExactly("string", "null");
        assertThat(types(property(schemas, "SavedQueryChart", "type"))).containsExactly("string", "null");
        assertThat(types(property(schemas, "SavedQueryChart", "y_field"))).containsExactly("array", "null");
        assertNullableColumnPolicy(property(schemas, "PutAccessEntryRequest", "columns"), "PutAccessEntryRequest.columns");
        assertThat(types(property(schemas, "PutAccessEntryRequest", "privileges"))).containsExactly("array", "null");
        for (final String member : List.of("tag", "display_name", "description")) {
            assertThat(types(property(schemas, "ColumnMetadataUpdate", member))).as("ColumnMetadataUpdate.%s", member)
                    .containsExactly("string", "null");
        }
        for (final String member : List.of("sensitive", "heavy")) {
            assertThat(types(property(schemas, "ColumnMetadataUpdate", member))).as("ColumnMetadataUpdate.%s", member)
                    .containsExactly("boolean", "null");
        }
        assertThat(types(property(schemas, "UpdateTableRequest", "description"))).containsExactly("string", "null");
        assertThat(types(property(schemas, "UpdateTableRequest", "tag_order"))).containsExactly("array", "null");
        assertThat(types(ownMembers(schemas.path("ValueExpr")).path("properties").path("value"))).as("the literal of value_type null")
                .containsExactly("string", "null");
        assertNullableReference(property(schemas, "PutAccessEntryRequest", "rows"), "#/components/schemas/RowsDto", "PutAccessEntryRequest.rows");
        assertNullableReference(property(schemas, "PatchSchemaRequest", "ttl"), "#/components/schemas/TtlRequest", "PatchSchemaRequest.ttl");
        for (final String schema : List.of("SavedQueryRequestDto", "DashboardRequestDto")) {
            assertNullableReference(property(schemas, schema, "time"), "#/components/schemas/SavedQueryTime", schema + ".time");
        }
    }

    /**
     * Whole bodies the service reads, each validated against the request schema its operation publishes, under the
     * OpenAPI 3.1 dialect. A generated client's type checker reports one mismatch per body, so a mismatch hidden behind
     * another surfaces only once the first is fixed; validating whole bodies reports every one at once. Each body is also
     * read as the web layer reads a request body, unknown members refused, so the list cannot drift into bodies the
     * service would not read, such as a misspelt member the schema would let through.
     */
    @Test
    void bodiesTheServiceReadsMatchTheirPublishedRequestSchemas() throws Exception {
        final JsonNode document = document();
        final JsonMapper requestMapper = jsonMapper.rebuild().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        final Map<String, List<String>> violations = new TreeMap<>();

        for (final Body body : ACCEPTED_BODIES) {
            requestMapper.readValue(body.json(), body.type());
            final List<String> found = violations(document, body.operation(), body.json());
            if (!found.isEmpty()) {
                violations.put(body.operation() + " " + body.json().strip(), found);
            }
        }

        assertThat(violations).as("accepted bodies the published schema refuses").isEmpty();
    }

    /** The check above would pass on a validator that accepts everything: a body with a wrong member type must fail it. */
    @Test
    void publishedRequestSchemasRefuseWrongMemberTypes() throws Exception {
        final JsonNode document = document();

        assertThat(violations(document, "post /v1/dashboards", """
                {"name": "Weekly adoption", "settings": "dark", "widgets": []}"""))
                .as("settings must be an object").isNotEmpty();
        assertThat(violations(document, "put /v1/tables/{name}/access", """
                {"generation": 3, "rows": "none"}"""))
                .as("rows must be a row policy or null").isNotEmpty();
        assertThat(violations(document, "post /v1/queries/execute", """
                {"entity": "dial_usage_log", "mode": "row",
                 "filter": {"op": "eq", "args": [{"type": "field", "name": "chat_id"}, {"type": "value", "value_type": "string", "value": []}]}}"""))
                .as("a literal is a string or null").isNotEmpty();
    }

    /** A request body the service reads, for the operation named {@code "<method> <path>"}. */
    private record Body(String operation, Class<?> type, String json) {}

    /**
     * What a JSON Schema validator reports for a body against the JSON request schema its operation publishes. The schema
     * is the document itself with a root {@code $ref} to that schema, so every reference in it resolves.
     */
    private static List<String> violations(JsonNode document, String operation, String body) {
        final int space = operation.indexOf(' ');
        final String pointer = "#/paths/" + operation.substring(space + 1).replace("~", "~0").replace("/", "~1")
                + "/" + operation.substring(0, space) + "/requestBody/content/application~1json/schema";
        final ObjectNode root = (ObjectNode) document.deepCopy();
        root.put("$ref", pointer);
        assertThat(document.at(pointer.substring(1)).isObject()).as("%s publishes a JSON request schema", operation).isTrue();
        final Schema schema = SchemaRegistry.withDefaultDialect(Dialects.getOpenApi31()).getSchema(root);
        return schema.validate(body, InputFormat.JSON).stream().map(Object::toString).toList();
    }

    /**
     * Response members the service always writes, {@code null} included, admit {@code null}. A reference that admits it is
     * {@code oneOf} the reference and {@code null}: a sibling {@code type: null} beside a {@code $ref}, which is what the
     * generator publishes for it, would admit {@code null} only.
     */
    @Test
    void alwaysWrittenNullResponseMembersAdmitNull() throws Exception {
        final JsonNode document = document();
        final JsonNode schemas = document.path("components").path("schemas");

        for (final String schema : List.of("AccessEntryBodyDto", "AccessEntryDto", "AccessEntryReplacedDto", "BundleAccessEntry")) {
            assertNullableColumnPolicy(property(schemas, schema, "columns"), schema + ".columns");
            assertNullableReference(property(schemas, schema, "rows"), "#/components/schemas/RowsDto", schema + ".rows");
        }
        assertNullableReference(property(schemas, "AccessImportEntry", "prev"), "#/components/schemas/BundleAccessEntry", "AccessImportEntry.prev");
        final List<String> siblings = new ArrayList<>();
        forEachSchema(document, "", (path, schema) -> {
            if (schema.has("$ref") && schema.has("type")) {
                siblings.add(path);
            }
        });
        assertThat(siblings).as("references with a sibling type").isEmpty();
    }

    private static void assertNullableReference(JsonNode member, String ref, String name) {
        assertThat(shapes(member)).as(name).containsExactly(ref, "null");
    }

    /** A read-column policy member: a column list, a selector or {@code null}, with no sibling {@code type} narrowing it. */
    private static void assertNullableColumnPolicy(JsonNode member, String name) {
        assertThat(shapes(member)).as(name).containsExactly("array", "#/components/schemas/ColumnSelector", "null");
        assertThat(member.has("type")).as("%s has no sibling type", name).isFalse();
    }

    /** Each {@code oneOf} member of {@code member}, as its reference or its type. */
    private static List<String> shapes(JsonNode member) {
        final List<String> shapes = new ArrayList<>();
        member.path("oneOf").forEach(shape -> shapes.add(shape.has("$ref") ? shape.path("$ref").asString() : shape.path("type").asString()));
        return shapes;
    }

    /** The catalog import reads a required {@code file} part, so its multipart body is required. */
    @Test
    void catalogImportRequiresItsBody() throws Exception {
        final JsonNode document = document();

        for (final String path : List.of("/v1/catalog/import", "/v1/catalog/import/preview")) {
            final JsonNode body = operation(document, "post", path).path("requestBody");
            assertThat(body.path("required").asBoolean(false)).as("POST %s requires its body", path).isTrue();
            assertThat(strings(body.path("content").path("multipart/form-data").path("schema").path("required")))
                    .as("POST %s requires its file part", path).containsExactly("file");
        }
    }

    /** Where a subtype publishes its own members: the {@code allOf} item that is no reference. */
    private static JsonNode ownMembers(JsonNode subtype) {
        for (final JsonNode item : subtype.path("allOf")) {
            if (!item.has("$ref")) {
                return item;
            }
        }
        throw new AssertionError("a subtype is published as allOf its base and its own members: " + subtype);
    }

    private static String refSet(Collection<String> refs) {
        return refs.stream().distinct().sorted().toList().toString();
    }

    private static Map<String, String> stringMap(JsonNode object) {
        final Map<String, String> map = new HashMap<>();
        object.properties().forEach(entry -> map.put(entry.getKey(), entry.getValue().asString()));
        return map;
    }

    /** Every object node of the document, with its JSON path; a schema is any of them. */
    private static void forEachSchema(JsonNode node, String path, BiConsumer<String, JsonNode> action) {
        if (node.isObject()) {
            action.accept(path, node);
            node.properties().forEach(entry -> forEachSchema(entry.getValue(), path + "." + entry.getKey(), action));
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                forEachSchema(node.get(i), path + "[" + i + "]", action);
            }
        }
    }

    private static JsonNode property(JsonNode schemas, String schema, String property) {
        final JsonNode node = schemas.path(schema).path("properties").path(property);
        assertThat(node.isObject()).as("the document publishes %s.%s", schema, property).isTrue();
        return node;
    }

    /** A schema's {@code type}, which OpenAPI 3.1 publishes as one name or an array of names. */
    private static List<String> types(JsonNode schema) {
        final JsonNode type = schema.path("type");
        return type.isArray() ? strings(type) : type.isMissingNode() ? List.of() : List.of(type.asString());
    }

    /** Whether a {@code "<method> <path>"} operation name is under {@code /v1/queries/}. */
    private static boolean isQueryOperation(String name) {
        return name.substring(name.indexOf(' ') + 1).startsWith(QUERIES_PATH);
    }

    private static List<String> queryOperations(JsonNode document) {
        final List<String> operations = new ArrayList<>();
        forEachOperation(document, (name, op) -> {
            if (isQueryOperation(name)) {
                operations.add(name);
            }
        });
        return operations;
    }

    private static JsonNode operation(JsonNode document, String method, String path) {
        final JsonNode operation = document.path("paths").path(path).path(method);
        assertThat(operation.isObject()).as("the document publishes %s %s", method, path).isTrue();
        return operation;
    }

    private static List<String> strings(JsonNode array) {
        final List<String> strings = new ArrayList<>();
        array.forEach(value -> strings.add(value.asString()));
        return strings;
    }

    private static void forEachOperation(JsonNode document, BiConsumer<String, JsonNode> action) {
        final JsonNode paths = document.path("paths");
        for (final String path : paths.propertyNames()) {
            for (final String method : paths.get(path).propertyNames()) {
                if (OpenApiDocuments.HTTP_METHODS.contains(method)) {
                    action.accept(method + " " + path, paths.get(path).get(method));
                }
            }
        }
    }

    private JsonNode document() throws Exception {
        return OpenApiDocuments.served(mockMvc);
    }

    /** The named query parameter of a {@code GET}, failing with the ones that are published if it is absent. */
    private static JsonNode parameter(JsonNode document, String path, String name) {
        final JsonNode parameters = document.path("paths").path(path).path("get").path("parameters");
        final List<String> published = new ArrayList<>();

        for (final JsonNode parameter : parameters) {
            final String publishedName = parameter.path("name").asString();
            published.add(publishedName);
            if (name.equals(publishedName)) {
                return parameter;
            }
        }
        throw new AssertionError("GET " + path + " publishes no '" + name + "' parameter; it publishes " + published);
    }

    /** The parameter's published accepted values, in the order the document offers them. */
    private static List<String> values(JsonNode parameter) {
        final List<String> accepted = new ArrayList<>();
        parameter.path("schema").path("enum").forEach(value -> accepted.add(value.asString()));
        return accepted;
    }
}
