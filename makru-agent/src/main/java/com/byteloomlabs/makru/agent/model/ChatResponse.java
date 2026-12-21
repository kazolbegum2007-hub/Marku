package com.byteloomlabs.makru.agent.model;

import java.util.ArrayList;
import java.util.List;

/**
 * One chat completion response. toolCalls is never null; when it is
 * non-empty the caller must execute the tools, append "tool" messages
 * with the matching toolCallId, and call the provider again — UNLESS
 * finishReason says the turn was truncated, in which case the tool
 * calls may be incomplete and must not be executed.
 * Token counts are 0 when the provider does not report usage.
 */
public class ChatResponse {
    public String text = "";
    public List<ToolCall> toolCalls = new ArrayList<ToolCall>();
    public long inputTokens;
    public long outputTokens;
    public boolean supportsTools;
    /** Provider stop/finish reason verbatim (e.g. "tool_use", "MAX_TOKENS"). */
    public String finishReason = "";
    /** Verbatim content array JSON when it holds blocks we must replay
     *  exactly (Anthropic thinking); null otherwise. */
    public String rawContentJson;

    /** True when the model was cut off mid-turn; tool calls are unsafe. */
    public boolean isTruncated() {
        if (finishReason == null) return false;
        String f = finishReason.trim();
        return f.equalsIgnoreCase("max_tokens") || f.equalsIgnoreCase("MAX_TOKENS")
                || f.equalsIgnoreCase("length");
    }
}
