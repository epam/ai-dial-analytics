package com.epam.aidial.analytics.sync.mapping;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises each registered {@link Deriver} in isolation: deterministic UUID hashing, event-kind
 * classification, JSON sub-document extraction (string/uint/array-length, with source fallback and
 * both string-encoded and structured inputs), byte length, and the HTTP-success predicate.
 */
class DeriverRegistryTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final DeriverRegistry registry = new DeriverRegistry(json);

    private Object derive(String name, List<JsonNode> sources, Map<String, Object> args) {
        return registry.get(name).derive(sources, args);
    }

    private JsonNode str(String value) {
        return json.valueToTree(value);
    }

    private JsonNode num(long value) {
        return json.valueToTree(value);
    }

    private JsonNode obj(String rawJson) {
        return json.readTree(rawJson);
    }

    private JsonNode missing() {
        return json.readTree("{}").path("absent");
    }

    @Test
    void registryExposesTheClosedSet() {
        assertThat(registry.contains("hash-uuid")).isTrue();
        assertThat(registry.contains("no-such-deriver")).isFalse();
        assertThat(registry.names()).contains(
                "hash-uuid", "classify-event-kind", "json-extract-string", "json-extract-uint",
                "json-extract-rate", "json-array-length", "byte-length", "success-from-status", "mcp-call");
    }

    @Test
    void mcpCallReadsTheReportedObjectAlone() {
        JsonNode reported = obj("{\"method\":\"tools/call\",\"tool\":\"search\",\"outcome\":\"success\"}");
        JsonNode body = str("{\"method\":\"tools/call\",\"params\":{\"name\":\"search-full-name\"}}");
        assertThat(derive("mcp-call", List.of(reported, body), Map.of("field", "method"))).isEqualTo("tools/call");
        assertThat(derive("mcp-call", List.of(reported, body), Map.of("field", "tool"))).isEqualTo("search");

        // The object has no tool for another method: the body's params.name is not read.
        JsonNode prompt = obj("{\"method\":\"prompts/get\"}");
        JsonNode promptBody = str("{\"method\":\"prompts/get\",\"params\":{\"name\":\"summary\"}}");
        assertThat(derive("mcp-call", List.of(prompt, promptBody), Map.of("field", "method"))).isEqualTo("prompts/get");
        assertThat(derive("mcp-call", List.of(prompt, promptBody), Map.of("field", "tool"))).isNull();

        // Not even for a tools/call object without a tool.
        JsonNode toolless = obj("{\"method\":\"tools/call\"}");
        assertThat(derive("mcp-call", List.of(toolless, body), Map.of("field", "tool"))).isNull();
    }

    @Test
    void mcpCallFallsBackToTheBodyWithoutTheObject() {
        JsonNode body = str("{\"method\":\"tools/call\",\"params\":{\"name\":\"search\"}}");
        assertThat(derive("mcp-call", List.of(missing(), body), Map.of("field", "method"))).isEqualTo("tools/call");
        assertThat(derive("mcp-call", List.of(missing(), body), Map.of("field", "tool"))).isEqualTo("search");

        // The method is compared case-insensitively, and an already structured body reads the same.
        JsonNode upper = obj("{\"method\":\"TOOLS/CALL\",\"params\":{\"name\":\"search\"}}");
        assertThat(derive("mcp-call", List.of(missing(), upper), Map.of("field", "tool"))).isEqualTo("search");

        // params.name of another method is not a tool name.
        JsonNode prompt = str("{\"method\":\"prompts/get\",\"params\":{\"name\":\"summary\"}}");
        assertThat(derive("mcp-call", List.of(missing(), prompt), Map.of("field", "method"))).isEqualTo("prompts/get");
        assertThat(derive("mcp-call", List.of(missing(), prompt), Map.of("field", "tool"))).isNull();
    }

    @Test
    void mcpCallYieldsNothingForNonMcpOrMissingBody() {
        JsonNode chat = str("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}");
        assertThat(derive("mcp-call", List.of(missing(), chat), Map.of("field", "method"))).isNull();
        assertThat(derive("mcp-call", List.of(missing(), chat), Map.of("field", "tool"))).isNull();
        assertThat(derive("mcp-call", List.of(missing(), missing()), Map.of("field", "method"))).isNull();
        assertThat(derive("mcp-call", List.of(missing(), str("data: not json")), Map.of("field", "tool"))).isNull();
    }

    @Test
    void mcpCallArgsAreCheckedUpFront() {
        List<String> sources = List.of("mcp", "request.body");
        registry.checkArgs("mcp-call", sources, Map.of("field", "method"));
        registry.checkArgs("mcp-call", sources, Map.of("field", "tool"));
        assertThatThrownBy(() -> registry.checkArgs("mcp-call", sources, Map.of("field", "outcome")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'outcome'");
        assertThatThrownBy(() -> registry.checkArgs("mcp-call", sources, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("none");
    }

    @Test
    void mcpCallSourcesAreCheckedUpFront() {
        Map<String, Object> args = Map.of("field", "tool");
        assertThatThrownBy(() -> registry.checkArgs("mcp-call", List.of("request.body"), args))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'sources'");
        assertThatThrownBy(() -> registry.checkArgs("mcp-call", List.of("request.body", "mcp"), args))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'sources'");
        assertThatThrownBy(() -> registry.checkArgs("mcp-call", List.of("mcp", "request.body", "response.body"), args))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'sources'");
    }

    @Test
    void jsonExtractionDeriversRequirePathUpFront() {
        for (String deriver : List.of("json-extract-string", "json-extract-uint", "json-extract-rate", "json-array-length")) {
            registry.checkArgs(deriver, List.of("request.body"), Map.of("path", "id"));
            assertThatThrownBy(() -> registry.checkArgs(deriver, List.of("request.body"), Map.of()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining(deriver)
                    .hasMessageContaining("args.path");
        }
        // Derivers without static arguments are not checked.
        registry.checkArgs("byte-length", List.of("request.body"), Map.of());
    }

    @Test
    void jsonExtractRateNormalizesNumbersBooleansAndAbsence() {
        // Numbers pass through as their integer value (including negatives).
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":1}")), Map.of("path", "rate")))
                .isEqualTo(1L);
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":-1}")), Map.of("path", "rate")))
                .isEqualTo(-1L);
        // Booleans normalize: true -> 1, false -> 0.
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":true}")), Map.of("path", "rate")))
                .isEqualTo(1L);
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":false}")), Map.of("path", "rate")))
                .isEqualTo(0L);
        // Absent or blank -> null (so the column's nullability fallback applies).
        assertThat(derive("json-extract-rate", List.of(str("{\"other\":1}")), Map.of("path", "rate")))
                .isNull();
        assertThat(derive("json-extract-rate", List.of(missing()), Map.of("path", "rate")))
                .isNull();
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":\" \"}")), Map.of("path", "rate")))
                .isNull();
        // Present but unreadable -> a coercion failure, which takes the same fallback and is counted.
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":\"nope\"}")), Map.of("path", "rate")))
                .isSameAs(Coercion.FAILED);
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":0.5}")), Map.of("path", "rate")))
                .isSameAs(Coercion.FAILED);
        // Numeric text is read as the number.
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":\"-1\"}")), Map.of("path", "rate")))
                .isEqualTo(-1L);
    }

    @Test
    void hashUuidIsDeterministicVersion5AndKeyed() {
        Object first = derive("hash-uuid", List.of(str("t1"), str("s1")), Map.of());
        Object again = derive("hash-uuid", List.of(str("t1"), str("s1")), Map.of());
        assertThat(first).isEqualTo(again);
        assertThat(UUID.fromString((String) first).version()).isEqualTo(5);

        Object other = derive("hash-uuid", List.of(str("t1"), str("s2")), Map.of());
        assertThat(other).isNotEqualTo(first);
    }

    /** One case per URI shape of the data-sync spec's event-kind table: the substring rules, then the Core path rules. */
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', emptyValue = "", textBlock = """
            /openai/deployments/gpt-x/chat/completions?api-version=2024-10-21 | llm_call
            /openai/v1/chat/completions                                       | llm_call
            /openai/deployments/embed-a/embeddings                            | embedding
            /v1/deployments/server-a/mcp                                      | mcp
            /v1/toolset/toolsets/public/set-a__1.0.0/mcp                      | mcp
            /v1/route/foo                                                     | route
            /v1/deployments/app-a/route/search                                | route
            /v1/deployments/app-a/route/x/chat/completions                    | llm_call
            /v1/deployments/app-a/route/x/rate                                | route
            /v1/applications/public/mcp-app__1.0.0/rate                       | mcp
            /openai/v1/responses?callback=/mcp/x                              | mcp
            /anthropic/v1/messages                                            | llm_call
            /anthropic/v1/messages?beta=true                                  | llm_call
            //anthropic/v1/messages                                           | llm_call
            /openai/v1/responses                                              | llm_call
            /openai/v1/responses?beta=true                                    | llm_call
            /openai/v1/responses?api-version=2025-01-01-preview               | llm_call
            /openai/responses                                                 | llm_call
            /anthropic/v1/messages/count_tokens                               | count_tokens
            /anthropic/v1/messages/count_tokens?beta=true                     | count_tokens
            /v1/applications/public/app-a__1.0.0/rate                         | rate
            /v1/deployments/model-a/rate                                      | rate
            /v1/applications/public/app%20a__1.0.0/rate                       | rate
            /claude_code_router/v1/messages?beta=true                         | ''
            /claude_code_router/v1/messages/count_tokens                      | ''
            /openai/v1/responses/resp_1                                       | ''
            /openai/v1/responses/resp_1/cancel                                | ''
            /anthropic/v1/messages/extra                                      | ''
            /ANTHROPIC/v1/messages                                            | ''
            /v1/messages                                                      | ''
            /openai/deployments/model-a/messages                              | ''
            /openai/deployments/gpt-x/completions                             | ''
            /v1/health                                                        | ''
            """)
    void classifyEventKindMatchesUriPatterns(String uri, String expected) {
        assertThat(derive("classify-event-kind", List.of(str(uri)), Map.of())).isEqualTo(expected);
    }

    @Test
    void classifyEventKindIsBlankForBlankOrAbsentUri() {
        assertThat(derive("classify-event-kind", List.of(str("")), Map.of())).isEqualTo("");
        assertThat(derive("classify-event-kind", List.of(missing()), Map.of())).isEqualTo("");
        assertThat(derive("classify-event-kind", List.of(), Map.of())).isEqualTo("");
    }

    @Test
    void jsonExtractStringHandlesStringEncodedAndStructuredSourcesAndFallback() {
        assertThat(derive("json-extract-string", List.of(str("{\"id\":\"chatcmpl-1\"}")), Map.of("path", "id")))
                .isEqualTo("chatcmpl-1");
        assertThat(derive("json-extract-string", List.of(obj("{\"id\":\"x\"}")), Map.of("path", "id")))
                .isEqualTo("x");
        // First source absent, second carries the value.
        assertThat(derive("json-extract-string", List.of(missing(), str("{\"id\":\"y\"}")), Map.of("path", "id")))
                .isEqualTo("y");
        // Path absent everywhere -> null (so the column's fallback applies).
        assertThat(derive("json-extract-string", List.of(str("{\"nope\":1}")), Map.of("path", "id")))
                .isNull();
    }

    /**
     * The string extractor reads ANY scalar's verbatim text, not only a JSON string. Incidental to most
     * callers, load-bearing for {@code rate_analytics.rate_raw} — see the pairing test below.
     */
    @Test
    void jsonExtractStringReadsAnyScalarAsItsVerbatimText() {
        // Booleans read as their literal spelling, which is what keeps a boolean submission
        // distinguishable from the integer the rate normalizer maps it to.
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":true}")), Map.of("path", "rate")))
                .isEqualTo("true");
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":false}")), Map.of("path", "rate")))
                .isEqualTo("false");
        // Numbers read as their literal digits, negatives and fractions included.
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":0}")), Map.of("path", "rate")))
                .isEqualTo("0");
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":-1}")), Map.of("path", "rate")))
                .isEqualTo("-1");
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":1.5}")), Map.of("path", "rate")))
                .isEqualTo("1.5");
        // A JSON string reads as its unquoted content.
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":\"1\"}")), Map.of("path", "rate")))
                .isEqualTo("1");
        // Absent -> null; blank -> "" (the engine's absent/blank fallback then nulls it on a nullable
        // column, which MappingEngineTest covers end to end).
        assertThat(derive("json-extract-string", List.of(str("{}")), Map.of("path", "rate")))
                .isNull();
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":\"\"}")), Map.of("path", "rate")))
                .isEqualTo("");
    }

    /**
     * A non-scalar yields the empty default rather than the node's JSON text, so a nullable column takes
     * its blank fallback instead of storing a serialized document.
     */
    @Test
    void jsonExtractStringYieldsBlankForObjectAndArrayMembers() {
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":{\"a\":1}}")), Map.of("path", "rate")))
                .isEqualTo("");
        assertThat(derive("json-extract-string", List.of(str("{\"rate\":[1,2]}")), Map.of("path", "rate")))
                .isEqualTo("");
    }

    /**
     * The pairing the {@code rate}/{@code rate_raw} column pair exists for: both derivers read the same
     * node, the normalizer collapses boolean {@code false} and numeric {@code 0} onto the same value, and
     * only the raw text separates them. Asserted here because neither deriver's own test states the
     * relationship, and it is the relationship — not either column — that answers "how much negative
     * feedback is there?".
     */
    @Test
    void rateAndRawRateTogetherSeparateBooleanFalseFromNumericZero() {
        final Map<String, Object> path = Map.of("path", "rate");
        final List<JsonNode> booleanFalse = List.of(str("{\"rate\":false}"));
        final List<JsonNode> numericZero = List.of(str("{\"rate\":0}"));

        // Indistinguishable through the normalized column...
        assertThat(derive("json-extract-rate", booleanFalse, path)).isEqualTo(0L);
        assertThat(derive("json-extract-rate", numericZero, path)).isEqualTo(0L);
        // ...and separated by the raw one.
        assertThat(derive("json-extract-string", booleanFalse, path)).isEqualTo("false");
        assertThat(derive("json-extract-string", numericZero, path)).isEqualTo("0");
    }

    @Test
    void jsonExtractUintReadsNestedPath() {
        assertThat(derive("json-extract-uint",
                List.of(str("{\"usage\":{\"cache_creation_input_tokens\":7}}")),
                Map.of("path", "usage.cache_creation_input_tokens"))).isEqualTo(7L);
        assertThat(derive("json-extract-uint", List.of(str("{\"usage\":{}}")), Map.of("path", "usage.x")))
                .isNull();
    }

    /** It fills unsigned columns, so a negative number is refused rather than wrapped by the column type. */
    @Test
    void jsonExtractUintRefusesNegativeAndUnreadableValues() {
        assertThat(derive("json-extract-uint", List.of(str("{\"n\":-1}")), Map.of("path", "n"))).isSameAs(Coercion.FAILED);
        assertThat(derive("json-extract-uint", List.of(str("{\"n\":\"n/a\"}")), Map.of("path", "n"))).isSameAs(Coercion.FAILED);
        assertThat(derive("json-extract-uint", List.of(str("{\"n\":1e400}")), Map.of("path", "n"))).isSameAs(Coercion.FAILED);
        assertThat(derive("json-extract-uint", List.of(str("{\"n\":\"12\"}")), Map.of("path", "n"))).isEqualTo(12L);
    }

    /** A caller-controlled rate that no number fits fails the field instead of throwing out of the record. */
    @Test
    void jsonExtractRateRefusesNonFiniteRatesWithoutThrowing() {
        assertThat(derive("json-extract-rate", List.of(str("{\"rate\":1e400}")), Map.of("path", "rate"))).isSameAs(Coercion.FAILED);
    }

    @Test
    void jsonArrayLengthCountsElements() {
        assertThat(derive("json-array-length", List.of(str("{\"messages\":[{},{},{}]}")), Map.of("path", "messages")))
                .isEqualTo(3L);
        assertThat(derive("json-array-length", List.of(str("{\"messages\":\"notarray\"}")), Map.of("path", "messages")))
                .isEqualTo(0L);
        assertThat(derive("json-array-length", List.of(missing()), Map.of("path", "messages")))
                .isEqualTo(0L);
    }

    @Test
    void byteLengthUsesUtf8() {
        assertThat(derive("byte-length", List.of(str("RAWRESP")), Map.of())).isEqualTo(7L);
        assertThat(derive("byte-length", List.of(str("é")), Map.of())).isEqualTo(2L); // 2 UTF-8 bytes
        assertThat(derive("byte-length", List.of(missing()), Map.of())).isEqualTo(0L);
    }

    @Test
    void successFromStatusCoversBoundaries() {
        assertThat(derive("success-from-status", List.of(num(200)), Map.of())).isEqualTo(true);
        assertThat(derive("success-from-status", List.of(num(299)), Map.of())).isEqualTo(true);
        assertThat(derive("success-from-status", List.of(str("200")), Map.of())).isEqualTo(true);
        assertThat(derive("success-from-status", List.of(num(199)), Map.of())).isEqualTo(false);
        assertThat(derive("success-from-status", List.of(num(500)), Map.of())).isEqualTo(false);
        assertThat(derive("success-from-status", List.of(missing()), Map.of())).isEqualTo(false);
    }
}
