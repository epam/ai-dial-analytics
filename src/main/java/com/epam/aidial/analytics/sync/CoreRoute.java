package com.epam.aidial.analytics.sync;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The DIAL Core request paths ingest recognizes, matched the way Core matches them.
 *
 * <p>Core picks a controller by matching the request path against the anchored regexes of its {@code RouteTemplate}
 * enum, tried in {@code ControllerSelector}'s registration order, first match wins. The constants below carry Core's
 * template names and copies of their regexes, declared in that order. Keep them in step with Core: a path Core adds
 * later is simply not recognized here until it is copied in.
 *
 * <p>Every other path, a global route whose path an operator chose ({@code /claude_code_router/v1/messages}) among
 * them, matches no constant. Matching is on the raw path (percent-encoding kept, as Core matches it),
 * case-sensitive, with the query string removed. Two readers share this table: the inline-files API classifier and
 * the {@code classify-event-kind} deriver.
 */
public enum CoreRoute {

    /** The deployment id is lazy and may span '/', exactly as in Core; {@link Match#action()} names the action. */
    POST_DEPLOYMENT("^/+openai/deployments/(?<id>.+?)/(?<action>completions|chat/completions|embeddings)$"),
    LLM_CHAT_COMPLETIONS_API("^/+openai/v1/chat/completions$"),
    LLM_RESPONSES_API("^/+openai/v1/responses$"),
    LLM_RESPONSES_API_UNVERSIONED("^/+openai/responses$"),
    LLM_MESSAGES_API_COUNT_TOKENS("^/+anthropic/v1/messages/count_tokens$"),
    LLM_MESSAGES_API("^/+anthropic/v1/messages$"),
    RATE_RESPONSE("^/+v1/(?<id>.+?)/rate$"),
    TOOL_SET_MCP_PROXY("^/v1/toolset/(?<id>.+?)/mcp$"),
    /**
     * Also matches {@code /v1/deployments/{id}/route/.../mcp}, because {@code {id}} spans '/': Core registers this
     * ahead of the deployment routes, so it serves that path as MCP too.
     */
    APPLICATION_MCP_PROXY("^/v1/deployments/(?<id>.+?)/mcp$");

    /**
     * A matched path.
     *
     * @param route  the Core route the path matched
     * @param action the {@link #POST_DEPLOYMENT} action ({@code completions}, {@code chat/completions} or
     *               {@code embeddings}); {@code null} for every other route
     */
    public record Match(CoreRoute route, String action) {
    }

    private final Pattern pattern;

    CoreRoute(String regex) {
        this.pattern = Pattern.compile(regex);
    }

    /**
     * Matches a request URI against Core's routes, in Core's order.
     *
     * @param uri the record's request URI, path plus optional query string; may be {@code null}
     * @return the first route whose pattern matches the whole path, or {@code null} when none does
     */
    public static Match match(String uri) {
        if (uri == null || uri.isEmpty()) {
            return null;
        }
        int query = uri.indexOf('?');
        String path = query < 0 ? uri : uri.substring(0, query);
        for (CoreRoute route : values()) {
            Matcher matcher = route.pattern.matcher(path);
            if (matcher.matches()) {
                return new Match(route, route == POST_DEPLOYMENT ? matcher.group("action") : null);
            }
        }
        return null;
    }
}
