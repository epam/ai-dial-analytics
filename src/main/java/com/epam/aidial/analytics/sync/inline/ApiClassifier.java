package com.epam.aidial.analytics.sync.inline;

import com.epam.aidial.analytics.sync.CoreRoute;

/**
 * Infers the API a usage-log record was served as from its request URI, the way DIAL Core decides it.
 *
 * <p>The path is matched against {@link CoreRoute}, the copies of Core's own route templates; a path Core adds later
 * is simply not scanned here until it is copied in there, which keeps more in the log, never less.
 *
 * <p>Every other path is a route — an application route ({@code /v1/deployments/{id}/route/...}) or a global
 * route whose path an operator chose ({@code /claude_code_router/v1/messages}) — and gets no API, whatever its
 * last segments look like: a route proxies an arbitrary upstream, so a JSON location means nothing there. A rating
 * ({@link CoreRoute#RATE_RESPONSE}) and legacy text completions carry no files, so they get no API either.
 */
public final class ApiClassifier {

    private ApiClassifier() {
    }

    /**
     * Classifies a request URI.
     *
     * @param uri the record's request URI, path plus optional query string; may be {@code null}
     * @return the API, or {@code null} when the path is not one on which Core serves a file-carrying API
     */
    public static Api classify(String uri) {
        CoreRoute.Match match = CoreRoute.match(uri);
        if (match == null) {
            return null;
        }
        return switch (match.route()) {
            case POST_DEPLOYMENT -> switch (match.action()) {
                case "chat/completions" -> Api.CHAT_COMPLETIONS;
                case "embeddings" -> Api.EMBEDDINGS;
                default -> null; // legacy text completions carry no files
            };
            case LLM_CHAT_COMPLETIONS_API -> Api.CHAT_COMPLETIONS;
            case LLM_RESPONSES_API, LLM_RESPONSES_API_UNVERSIONED -> Api.RESPONSES;
            case LLM_MESSAGES_API_COUNT_TOKENS, LLM_MESSAGES_API -> Api.ANTHROPIC_MESSAGES;
            case TOOL_SET_MCP_PROXY, APPLICATION_MCP_PROXY -> Api.MCP;
            case RATE_RESPONSE -> null;
        };
    }
}
