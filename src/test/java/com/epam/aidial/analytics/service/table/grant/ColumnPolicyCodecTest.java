package com.epam.aidial.analytics.service.table.grant;

import com.epam.aidial.analytics.configuration.JsonMapperConfiguration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ColumnPolicyCodec}: deterministic output, a selector kept as written, decoded values independent of how the
 * stored text is spelled, and the strict binding of {@link ColumnPolicy}.
 */
class ColumnPolicyCodecTest {

    private final JsonMapper jsonMapper = new JsonMapperConfiguration().jsonMapper();
    private final ColumnPolicyCodec codec = new ColumnPolicyCodec(jsonMapper);

    @Test
    void writesRolesAndNamesSortedAndDeduplicatedAndSelectorsAsObjects() {
        final Map<String, ColumnPolicy> policies = new LinkedHashMap<>();
        policies.put("z", new ColumnPolicy(null, List.of("b", "a", "b")));
        policies.put("m", ColumnPolicy.NON_SENSITIVE_COLUMNS);
        policies.put("a", ColumnPolicy.list(List.of("c")));

        assertThat(codec.write(policies))
                .isEqualTo("{\"a\":[\"c\"],\"m\":{\"selector\":\"non_sensitive\"},\"z\":[\"a\",\"b\"]}");
    }

    @Test
    void readsReserialisedTextToTheSameValue() {
        assertThat(codec.read("{\"z\": [\"b\", \"a\"], \"a\": [\"c\"], \"s\": {\"selector\": \"all\"}}"))
                .isEqualTo(codec.read(codec.write(Map.of("a", ColumnPolicy.list(List.of("c")),
                        "z", ColumnPolicy.list(List.of("a", "b")), "s", ColumnPolicy.ALL_COLUMNS))))
                .containsExactly(Map.entry("a", ColumnPolicy.list(List.of("c"))), Map.entry("s", ColumnPolicy.ALL_COLUMNS),
                        Map.entry("z", ColumnPolicy.list(List.of("a", "b"))));
    }

    @Test
    void blankAndEmptyDocumentsReadAsNoPolicies() {
        assertThat(codec.read(null)).isEmpty();
        assertThat(codec.read(" ")).isEmpty();
        assertThat(codec.read("{}")).isEmpty();
    }

    @Test
    void unreadableDocumentIsServerError() {
        assertThatThrownBy(() -> codec.read("{not json")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void bindingTakesAnArrayOfStringsOrSelectorObjectAndNothingElse() {
        assertThat(jsonMapper.readValue("{\"selector\":\"non_sensitive\"}", ColumnPolicy.class)).isEqualTo(ColumnPolicy.NON_SENSITIVE_COLUMNS);
        assertThat(jsonMapper.readValue("[\"b\",\"a\"]", ColumnPolicy.class).names()).containsExactly("b", "a");
        assertThat(jsonMapper.readValue("{}", ColumnPolicy.class).selector()).as("judged by the service, not at binding").isEmpty();
        for (final String malformed : List.of("\"all\"", "7", "[[\"a\"]]", "[1]", "{\"selector\":1}", "{\"selector\":\"all\",\"x\":1}")) {
            assertThatThrownBy(() -> jsonMapper.readValue(malformed, ColumnPolicy.class)).as(malformed)
                    .isInstanceOf(tools.jackson.core.JacksonException.class);
        }
    }

    @Test
    void selectorsAdmitByClassificationAndListsByName() {
        assertThat(ColumnPolicy.ALL_COLUMNS.admits("ssn", true)).isTrue();
        assertThat(ColumnPolicy.NON_SENSITIVE_COLUMNS.admits("ssn", true)).isFalse();
        assertThat(ColumnPolicy.NON_SENSITIVE_COLUMNS.admits("id", false)).isTrue();
        assertThat(ColumnPolicy.list(List.of("ssn")).admits("ssn", true)).isTrue();
        assertThat(ColumnPolicy.list(List.of("ssn")).admits("id", false)).isFalse();
    }
}
