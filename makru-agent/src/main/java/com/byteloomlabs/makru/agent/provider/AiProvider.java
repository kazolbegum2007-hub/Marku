package com.byteloomlabs.makru.agent.provider;

import com.byteloomlabs.makru.agent.model.ChatRequest;
import com.byteloomlabs.makru.agent.model.ChatResponse;

/**
 * A chat model provider. Implementations do blocking network IO, so call
 * chat() and testConnection() from a background thread, never the UI thread.
 *
 * Errors are thrown as Exception with the HTTP status and a short excerpt
 * of the response body. The API key is never included in an error message.
 */
public interface AiProvider {
    ChatResponse chat(ChatRequest req) throws Exception;

    /** Returns a short human-readable OK summary, or throws on failure. */
    String testConnection() throws Exception;

    /**
     * Whether this provider TYPE's API supports tool calling. This is not a
     * guarantee about the configured model; UI must not claim otherwise.
     */
    boolean supportsToolCalling();

    /** Best-effort abort of an in-flight chat() (disconnects the socket). */
    default void cancel() {
    }
}
