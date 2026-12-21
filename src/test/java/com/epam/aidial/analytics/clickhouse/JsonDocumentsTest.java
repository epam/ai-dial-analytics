package com.epam.aidial.analytics.clickhouse;

import com.clickhouse.client.api.data_formats.internal.BinaryStreamReader;
import com.clickhouse.client.api.metadata.TableSchema;
import com.clickhouse.client.api.query.GenericRecord;
import com.clickhouse.data.ClickHouseColumn;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

class JsonDocumentsTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void dottedPathsNestIntoTheDocument() {
        final Map<String, Object> paths = new HashMap<>();
        paths.put("ctx.tags", List.of("a"));
        paths.put("ctx.depth.level", 2L);
        paths.put("sub", "user-1");

        assertThat(json(JsonDocuments.document(paths))).isEqualTo("{\"ctx\":{\"depth\":{\"level\":2},\"tags\":[\"a\"]},\"sub\":\"user-1\"}");
    }

    @Test
    void membersAreInKeyOrderAtEveryLevel() {
        final Map<String, Object> paths = new LinkedHashMap<>();
        paths.put("b", 1L);
        paths.put("a.d", 2L);
        paths.put("a.c", 3L);

        assertThat(json(JsonDocuments.document(paths))).isEqualTo("{\"a\":{\"c\":3,\"d\":2},\"b\":1}");
    }

    @Test
    void objectsInsideArraysNestAtAnyDepth() {
        final BinaryStreamReader.ArrayValue items = new BinaryStreamReader.ArrayValue(Object.class, 2);
        items.set(0, Map.of("meta.id", 1L));
        items.set(1, Map.of("meta.id", 2L, "meta.tags", List.of("x")));
        final Map<String, Object> paths = new HashMap<>();
        paths.put("items", items);
        paths.put("deep.grid", List.of(List.of(Map.of("x.y", 1L))));

        assertThat(json(JsonDocuments.document(paths))).isEqualTo(
                "{\"deep\":{\"grid\":[[{\"x\":{\"y\":1}}]]},\"items\":[{\"meta\":{\"id\":1}},{\"meta\":{\"id\":2,\"tags\":[\"x\"]}}]}");
    }

    @Test
    void arrayOfScalarsBecomesPlainList() {
        final BinaryStreamReader.ArrayValue roles = new BinaryStreamReader.ArrayValue(Object.class, 2);
        roles.set(0, "admin");
        roles.set(1, null);

        assertThat(JsonDocuments.document(Map.of("roles", roles))).isEqualTo(Map.of("roles", Arrays.asList("admin", null)));
    }

    @Test
    void valueAtShorterPathKeepsLongerPathWhole() {
        final Map<String, Object> paths = new HashMap<>();
        paths.put("a", 1L);
        paths.put("a.b", 2L);
        paths.put("a.b.c", 3L);
        paths.put("x.y", 4L);
        paths.put("x.y.z", 5L);

        assertThat(json(JsonDocuments.document(paths))).isEqualTo("{\"a\":1,\"a.b\":2,\"a.b.c\":3,\"x\":{\"y\":4,\"y.z\":5}}");
    }

    @Test
    void urlKeyIsKeptWholeFromItsSchemeOn() {
        final Map<String, Object> paths = new HashMap<>();
        paths.put("https://example.com/roles", List.of("a"));
        // A member stored under a URL key keeps its full path: the dot after the host is as likely the URL's own.
        paths.put("https://example.com/app_metadata.plan", "x");
        paths.put("ctx.https://example.com/tags", List.of("t"));
        paths.put("svn+ssh://host.example/repo", 1L);
        paths.put("realm_access.roles", List.of("r"));

        assertThat(json(JsonDocuments.document(paths))).isEqualTo("{\"ctx\":{\"https://example.com/tags\":[\"t\"]},"
                + "\"https://example.com/app_metadata.plan\":\"x\",\"https://example.com/roles\":[\"a\"],"
                + "\"realm_access\":{\"roles\":[\"r\"]},\"svn+ssh://host.example/repo\":1}");
    }

    @Test
    void keyThatOnlyLooksLikeUrlStillNests() {
        final Map<String, Object> paths = new HashMap<>();
        paths.put("a:b.c", 1L);
        paths.put("1x://y.z", 2L);
        paths.put("p.q://r.s", 3L);
        paths.put("note:https://x.y", 4L);

        // No "://" after a scheme, a scheme starting with a digit, a dot before "://" (not a scheme character), and a
        // URL inside a key rather than at its start.
        assertThat(json(JsonDocuments.document(paths)))
                .isEqualTo("{\"1x://y\":{\"z\":2},\"a:b\":{\"c\":1},\"note:https://x\":{\"y\":4},\"p\":{\"q://r.s\":3}}");
    }

    @Test
    void valueAtShorterPathKeepsUrlPathWhole() {
        final Map<String, Object> paths = new HashMap<>();
        paths.put("a", 1L);
        paths.put("a.https://example.com/roles", 2L);

        assertThat(json(JsonDocuments.document(paths))).isEqualTo("{\"a\":1,\"a.https://example.com/roles\":2}");
    }

    @Test
    void emptySegmentsAreKept() {
        final Map<String, Object> paths = new HashMap<>();
        paths.put("a..b", 1L);
        paths.put("c.", 2L);
        paths.put("", 3L);

        assertThat(json(JsonDocuments.document(paths))).isEqualTo("{\"\":3,\"a\":{\"\":{\"b\":1}},\"c\":{\"\":2}}");
    }

    @Test
    void emptyNullAndScalarCellsAreThemselves() {
        assertThat(json(JsonDocuments.document(Map.of()))).isEqualTo("{}");
        assertThat(JsonDocuments.document(null)).isNull();
        assertThat(JsonDocuments.document("text")).isEqualTo("text");
        assertThat(JsonDocuments.document(5L)).isEqualTo(5L);
    }

    @Test
    void onlyJsonTypedColumnsAreDocuments() {
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "JSON"))).isTrue();
        // A composite statement's outer join under join_use_nulls, and a JSON value read back with its parameters.
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "Nullable(JSON)"))).isTrue();
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "JSON(max_dynamic_types=16, max_dynamic_paths=256)"))).isTrue();
        // group_uniq_array over an object field, and an array of those.
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "Array(JSON)"))).isTrue();
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "Array(Array(JSON))"))).isTrue();
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "Array(String)"))).isFalse();
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "Map(String, String)"))).isFalse();
        assertThat(JsonDocuments.isDocument(ClickHouseColumn.of("c", "String"))).isFalse();
    }

    @Test
    void arrayOfDocumentsRebuildsEachElement() {
        final BinaryStreamReader.ArrayValue claims = new BinaryStreamReader.ArrayValue(Object.class, 2);
        claims.set(0, Map.of("ctx.tags", List.of("a")));
        claims.set(1, Map.of());
        final GenericRecord record = record(Map.of("claims", claims), new TableSchema(List.of(ClickHouseColumn.of("claims", "Array(JSON)"))));

        assertThat(json(JsonDocuments.values(record).get("claims"))).isEqualTo("[{\"ctx\":{\"tags\":[\"a\"]}},{}]");
    }

    @Test
    void mapAmongTheValuesIsKeptAsValue() {
        // A leaf that is itself a map is a value like any other: a longer path that meets it keeps the rest of its path
        // whole beside it rather than being merged into it.
        final Map<String, Object> paths = new HashMap<>();
        paths.put("a", Map.of("x", 1L));
        paths.put("a.y", 2L);

        assertThat(json(JsonDocuments.document(paths))).isEqualTo("{\"a\":{\"x\":1},\"a.y\":2}");
    }

    @Test
    void recordJsonColumnsAreRebuiltAndMapColumnsKeepTheirKeys() {
        final Map<String, String> attributes = Map.of("http.method", "GET");
        final Map<String, Object> values = new LinkedHashMap<>();
        values.put("claims", Map.of("ctx.tags", List.of("a")));
        values.put("attributes", attributes);
        values.put("project_id", "p1");
        final GenericRecord record = record(values, new TableSchema(List.of(ClickHouseColumn.of("claims", "JSON"),
                ClickHouseColumn.of("attributes", "Map(String, String)"), ClickHouseColumn.of("project_id", "String"))));

        final Map<String, Object> rebuilt = JsonDocuments.values(record);

        assertThat(json(rebuilt.get("claims"))).isEqualTo("{\"ctx\":{\"tags\":[\"a\"]}}");
        assertThat(rebuilt.get("attributes")).isSameAs(attributes);
        assertThat(rebuilt.get("project_id")).isEqualTo("p1");
        assertThat(rebuilt).containsOnlyKeys("claims", "attributes", "project_id");
        // The record's own map is not modified.
        assertThat(values.get("claims")).isEqualTo(Map.of("ctx.tags", List.of("a")));
    }

    @Test
    void recordWithNoDocumentIsReturnedAsItIs() {
        final Map<String, Object> values = Map.of("project_id", "p1");

        assertThat(JsonDocuments.values(record(values, null))).isSameAs(values);
        assertThat(JsonDocuments.values(record(values, new TableSchema(List.of(ClickHouseColumn.of("project_id", "String"))))))
                .isSameAs(values);
    }

    private static GenericRecord record(Map<String, Object> values, TableSchema schema) {
        final GenericRecord record = mock(GenericRecord.class);
        given(record.getValues()).willReturn(values);
        given(record.getSchema()).willReturn(schema);
        return record;
    }

    private static String json(Object value) {
        return JSON.writeValueAsString(value);
    }
}
