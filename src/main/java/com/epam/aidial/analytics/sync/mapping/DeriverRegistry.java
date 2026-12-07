package com.epam.aidial.analytics.sync.mapping;

import com.epam.aidial.analytics.sync.CoreRoute;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The closed, name-keyed set of derivers a mapping may reference. Like {@link TransformRegistry},
 * derivers are added in code, by name — never user-scriptable. A derived column referencing a name
 * absent from this registry is a fatal configuration error at load time.
 *
 * <p>A deriver computes a column value from the {@link JsonNode}s resolved at the column's
 * {@code sources} paths plus its static {@code args}. The registered set is exactly what the events
 * column structure needs:
 * <ul>
 *   <li>{@code hash-uuid} — deterministic UUIDv5 over the concatenated source texts (e.g. {@code event_id}).</li>
 *   <li>{@code classify-event-kind} — classify a request URI into {@code llm_call}/{@code embedding}/{@code mcp}/{@code route}
 *       by substring, else into {@code count_tokens}/{@code llm_call}/{@code rate} by DIAL Core path.</li>
 *   <li>{@code json-extract-string} / {@code json-extract-uint} — re-parse a source value that is itself a JSON
 *       string (or read it directly when already structured) and read {@code args.path} as the scalar's verbatim
 *       text (a boolean reads as {@code true}/{@code false}) / as a non-negative integer, where a present value that is
 *       not one is a counted {@link Coercion#FAILED}.</li>
 *   <li>{@code json-extract-rate} — read {@code args.path} as a normalized signed rating (integer as-is, {@code true}→1, {@code false}→0,
 *       absent or blank null, anything else a counted {@link Coercion#FAILED}).</li>
 *   <li>{@code json-array-length} — length of the array at {@code args.path} within a (possibly string-encoded) JSON source.</li>
 *   <li>{@code byte-length} — UTF-8 byte length of a source string.</li>
 *   <li>{@code success-from-status} — whether an HTTP status is in {@code 200..299}; {@code false} when absent, a counted
 *       {@link Coercion#FAILED} when present but not an integer.</li>
 *   <li>{@code mcp-call} — read {@code args.field} ({@code method} or {@code tool}) of the producer's reported {@code mcp}
 *       object (first source), or, only for a record without one, derive it from the request body (second source).</li>
 * </ul>
 */
@Component
public class DeriverRegistry {

    /**
     * Fixed namespace for the deterministic {@code hash-uuid} deriver (UUIDv5 name hashing).
     *
     * <p>DO NOT CHANGE — fixed forever. This value seeds every historical {@code event_id}; changing it
     * silently re-keys all existing events, so re-ingested records would no longer collapse with the rows
     * already stored under the old namespace. It is an arbitrary-but-permanent constant.
     */
    private static final UUID NAMESPACE = UUID.fromString("2a8b6f4e-1c3d-4e5f-8a9b-0c1d2e3f4a5b");

    /** Separator joining multiple sources before hashing (matches the events design's {@code ‖}). */
    private static final String HASH_SEPARATOR = "‖";

    private static final String MCP_CALL = "mcp-call";
    private static final String MCP_FIELD_METHOD = "method";
    private static final String MCP_FIELD_TOOL = "tool";
    private static final String MCP_TOOLS_CALL = "tools/call";
    private static final String MCP_SOURCE = "mcp";

    /** The JSON-extraction derivers, which read {@code args.path}. */
    private static final Set<String> PATH_DERIVERS = Set.of("json-extract-string", "json-extract-uint", "json-extract-rate",
            "json-array-length");

    private final Map<String, Deriver> derivers = new LinkedHashMap<>();
    private final JsonMapper jsonMapper;

    public DeriverRegistry(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
        derivers.put("hash-uuid", DeriverRegistry::hashUuid);
        derivers.put("classify-event-kind", DeriverRegistry::classifyEventKind);
        derivers.put("json-extract-string", this::jsonExtractString);
        derivers.put("json-extract-uint", this::jsonExtractUint);
        derivers.put("json-extract-rate", this::jsonExtractRate);
        derivers.put("json-array-length", this::jsonArrayLength);
        derivers.put("byte-length", DeriverRegistry::byteLength);
        derivers.put("success-from-status", DeriverRegistry::successFromStatus);
        derivers.put(MCP_CALL, this::mcpCall);
    }

    /**
     * Resolves a deriver by name.
     *
     * @param name the deriver name from the mapping
     * @return the deriver, or {@code null} if no deriver is registered under that name
     */
    public Deriver get(String name) {
        return derivers.get(name);
    }

    /**
     * Whether a deriver is registered under the given name.
     *
     * @param name the deriver name from the mapping
     * @return {@code true} if the name is known
     */
    public boolean contains(String name) {
        return derivers.containsKey(name);
    }

    /**
     * Checks a derived column's static {@code sources} and {@code args} at load time, so a malformed column fails the mapping
     * load instead of every row: {@code mcp-call} needs {@code args.field} {@code method} or {@code tool} and exactly two
     * sources, the {@code mcp} object first, and the JSON-extraction derivers need {@code args.path}.
     *
     * @param name    the deriver name from the mapping
     * @param sources the column's source paths (never {@code null})
     * @param args    the column's static arguments (never {@code null})
     * @throws IllegalArgumentException if the sources or arguments are not valid for the deriver
     */
    public void checkArgs(String name, List<String> sources, Map<String, Object> args) {
        if (MCP_CALL.equals(name)) {
            Object field = args.get("field");
            if (!MCP_FIELD_METHOD.equals(field) && !MCP_FIELD_TOOL.equals(field)) {
                throw new IllegalArgumentException("deriver '" + MCP_CALL + "' requires 'args.field' to be '"
                        + MCP_FIELD_METHOD + "' or '" + MCP_FIELD_TOOL + "', got " + (field == null ? "none" : "'" + field + "'"));
            }
            if (sources.size() != 2 || !MCP_SOURCE.equals(sources.getFirst())) {
                throw new IllegalArgumentException("deriver '" + MCP_CALL + "' requires 'sources' to be ['" + MCP_SOURCE
                        + "', <request body>], got " + sources);
            }
        } else if (PATH_DERIVERS.contains(name) && args.get("path") == null) {
            throw new IllegalArgumentException("deriver '" + name + "' requires 'args.path'");
        }
    }

    /** The known deriver names (for diagnostics). */
    public List<String> names() {
        return List.copyOf(derivers.keySet());
    }

    // --- derivers -------------------------------------------------------------------------------

    /** Deterministic UUIDv5 over the joined source texts; stable across re-ingests, never null. */
    private static Object hashUuid(List<JsonNode> sources, Map<String, Object> args) {
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < sources.size(); i++) {
            if (i > 0) {
                name.append(HASH_SEPARATOR);
            }
            String text = text(sources.get(i));
            name.append(text == null ? "" : text);
        }
        return uuidV5(NAMESPACE, name.toString()).toString();
    }

    /**
     * Classifies a request URI (first source) into the event kind; {@code ""} when none match.
     *
     * <p>The four substring rules come first and are unchanged, so a URI they match keeps its kind. Only a URI none
     * of them matches is tried against the DIAL Core paths of the provider-native APIs and of rating, whole path,
     * query string ignored (see {@link CoreRoute}). The rules and their order are pinned by the data-sync spec.
     */
    private static Object classifyEventKind(List<JsonNode> sources, Map<String, Object> args) {
        String uri = sources.isEmpty() ? null : text(sources.getFirst());
        if (uri == null) {
            return "";
        }
        String lower = uri.toLowerCase(Locale.ROOT);
        if (lower.contains("/chat/completions")) {
            return "llm_call";
        }
        if (lower.contains("/embeddings")) {
            return "embedding";
        }
        if (lower.contains("/mcp")) {
            return "mcp";
        }
        if (lower.contains("/route/")) {
            return "route";
        }
        CoreRoute.Match match = CoreRoute.match(uri);
        if (match == null) {
            return "";
        }
        return switch (match.route()) {
            case LLM_MESSAGES_API_COUNT_TOKENS -> "count_tokens";
            case LLM_MESSAGES_API, LLM_RESPONSES_API, LLM_RESPONSES_API_UNVERSIONED -> "llm_call";
            case RATE_RESPONSE -> "rate";
            // Legacy text completions; every other route here is one a substring rule already caught.
            case POST_DEPLOYMENT, LLM_CHAT_COMPLETIONS_API, TOOL_SET_MCP_PROXY, APPLICATION_MCP_PROXY -> "";
        };
    }

    /**
     * Reads {@code args.path} as a string from the first source that parses and has it; null otherwise.
     *
     * <p><b>It reads any scalar, not only a JSON string.</b> {@code asString("")} yields {@code "true"} /
     * {@code "false"} for a boolean and the literal digits for a number, so the deriver returns the
     * member's <em>submitted form</em> verbatim. That is incidental to most callers ({@code id}, {@code responseId},
     * {@code comment} all resolve to strings) but
     * load-bearing for one: {@code rate_analytics.rate_raw} exists precisely to keep a boolean
     * {@code false} distinguishable from a numeric {@code 0}, both of which {@link #jsonExtractRate}
     * normalizes to {@code 0}. Changing the coercion here would silently re-introduce that ambiguity, so
     * the behaviour is pinned by the data-sync spec and by {@code DeriverRegistryTest}.
     *
     * <p>If the resolved node is itself an object or array (not a scalar), {@code asString("")} returns
     * {@code ""} (not the node's JSON text), which the engine's absent/blank fallback then turns into null
     * for a nullable column. A future path needing the node's JSON text would need a different deriver
     * that serializes it.
     */
    private Object jsonExtractString(List<JsonNode> sources, Map<String, Object> args) {
        JsonNode node = extract(sources, path(args));
        return node == null ? null : node.asString("");
    }

    /**
     * Reads {@code args.path} as a non-negative integer (as a long); null when absent, so the column's fallback applies.
     * A present value that is not one — a negative number included, which an unsigned column cannot hold — is
     * {@link Coercion#FAILED}, counted against the column, rather than an invented or wrapped value.
     */
    private Object jsonExtractUint(List<JsonNode> sources, Map<String, Object> args) {
        JsonNode node = extract(sources, path(args));
        if (node == null) {
            return null;
        }
        Object value = Coercion.toLong(node);
        return value instanceof Long number && number < 0 ? Coercion.FAILED : value;
    }

    /**
     * Reads {@code args.path} as a normalized signed rating: an integral value is returned as its integer
     * value; boolean {@code true} maps to 1 and {@code false} to 0; an absent or blank value yields null (so the
     * column's nullability fallback applies); any other value — a fractional number, unparseable text, a container —
     * is {@link Coercion#FAILED}, which takes the same fallback and is counted. Used for {@code rate_analytics.rate},
     * whose source `rate` field is polymorphic across boolean and integer forms in what producers send.
     */
    private Object jsonExtractRate(List<JsonNode> sources, Map<String, Object> args) {
        JsonNode node = extract(sources, path(args));
        if (node == null) {
            return null;
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? 1L : 0L;
        }
        return Coercion.toLong(node);
    }

    /** Length of the array at {@code args.path} within the first parseable source; 0 otherwise. */
    private Object jsonArrayLength(List<JsonNode> sources, Map<String, Object> args) {
        JsonNode node = extract(sources, path(args));
        return (node != null && node.isArray()) ? (long) node.size() : 0L;
    }

    /** UTF-8 byte length of the (first) source string; 0 when absent or blank. */
    private static Object byteLength(List<JsonNode> sources, Map<String, Object> args) {
        String text = sources.isEmpty() ? null : text(sources.getFirst());
        return text == null ? 0L : (long) text.getBytes(StandardCharsets.UTF_8).length;
    }

    /** Whether {@code response.status} (first source) is an HTTP success (200..299). */
    private static Object successFromStatus(List<JsonNode> sources, Map<String, Object> args) {
        JsonNode node = sources.isEmpty() ? null : sources.getFirst();
        if (node == null || node.isMissingNode() || node.isNull()) {
            return false;
        }
        Object status = Coercion.toLong(node);
        if (status instanceof Long code) {
            return code >= 200 && code <= 299;
        }
        return status == null ? Boolean.FALSE : status;
    }

    /**
     * Reads the MCP call's {@code args.field} ({@code method} or {@code tool}) for {@code mcp_method} and
     * {@code mcp_tool_call_name}.
     *
     * <p>When the record has the producer's {@code mcp} object (first source), the value is read from it alone, and the
     * request body is not read even when the object lacks the member: the producer applies its own rule there, such as
     * no {@code tool} for a method other than {@code tools/call}. Only for a record without the object (a producer
     * predating it) is the value derived from the request body (second source): {@code method}, or {@code params.name}
     * when that {@code method} is {@code tools/call}, compared case-insensitively, so both paths give the column one
     * meaning. The rule is pinned by the data-sync spec ("Reported MCP call is persisted").
     */
    private Object mcpCall(List<JsonNode> sources, Map<String, Object> args) {
        boolean tool = MCP_FIELD_TOOL.equals(args.get("field"));
        JsonNode reported = sources.isEmpty() ? null : sources.getFirst();
        if (reported != null && reported.isObject()) {
            return scalarText(reported.get(tool ? MCP_FIELD_TOOL : MCP_FIELD_METHOD));
        }
        JsonNode body = sources.size() < 2 ? null : asDocument(sources.get(1));
        if (body == null || !body.isObject()) {
            return null;
        }
        String method = scalarText(body.get(MCP_FIELD_METHOD));
        if (!tool) {
            return method;
        }
        return MCP_TOOLS_CALL.equalsIgnoreCase(method) ? scalarText(JsonPaths.walk(body, "params.name")) : null;
    }

    // --- helpers --------------------------------------------------------------------------------

    /** The verbatim text of a scalar node, as {@link #jsonExtractString} reads it; null when absent, null or a container. */
    private static String scalarText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull() || node.isContainer()) {
            return null;
        }
        return node.asString("");
    }

    /**
     * Resolves {@code path} within the first source that yields a JSON document and has a present,
     * non-null value there. A source may already be a structured node or a JSON-encoded string.
     */
    private JsonNode extract(List<JsonNode> sources, String path) {
        for (JsonNode source : sources) {
            JsonNode document = asDocument(source);
            if (document == null) {
                continue;
            }
            JsonNode found = JsonPaths.walk(document, path);
            if (found != null && !found.isMissingNode() && !found.isNull()) {
                return found;
            }
        }
        return null;
    }

    /** Returns a source as a JSON document: structured nodes as-is, textual nodes parsed; null otherwise. */
    private JsonNode asDocument(JsonNode source) {
        if (source == null || source.isMissingNode() || source.isNull()) {
            return null;
        }
        if (source.isObject() || source.isArray()) {
            return source;
        }
        String text = source.asString("");
        if (text.isBlank()) {
            return null;
        }
        try {
            return jsonMapper.readTree(text);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static String path(Map<String, Object> args) {
        Object value = args == null ? null : args.get("path");
        if (value == null) {
            throw new IllegalArgumentException("JSON-extraction deriver requires 'args.path'");
        }
        return value.toString();
    }

    private static String text(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return node.asString("");
    }

    /** Name-based UUIDv5 (SHA-1) over namespace + name, per RFC 4122. */
    private static UUID uuidV5(UUID namespace, String name) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-1");
            digest.update(toBytes(namespace));
            digest.update(name.getBytes(StandardCharsets.UTF_8));
            byte[] hash = digest.digest();
            hash[6] = (byte) ((hash[6] & 0x0f) | 0x50); // version 5
            hash[8] = (byte) ((hash[8] & 0x3f) | 0x80); // variant RFC 4122
            long msb = 0;
            long lsb = 0;
            for (int i = 0; i < 8; i++) {
                msb = (msb << 8) | (hash[i] & 0xff);
            }
            for (int i = 8; i < 16; i++) {
                lsb = (lsb << 8) | (hash[i] & 0xff);
            }
            return new UUID(msb, lsb);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-1 is required for deterministic event ids but is unavailable", ex);
        }
    }

    private static byte[] toBytes(UUID uuid) {
        byte[] out = new byte[16];
        long msb = uuid.getMostSignificantBits();
        long lsb = uuid.getLeastSignificantBits();
        for (int i = 0; i < 8; i++) {
            out[i] = (byte) (msb >>> (8 * (7 - i)));
        }
        for (int i = 8; i < 16; i++) {
            out[i] = (byte) (lsb >>> (8 * (15 - i)));
        }
        return out;
    }
}
