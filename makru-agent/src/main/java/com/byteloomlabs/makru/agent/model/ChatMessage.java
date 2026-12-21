package com.byteloomlabs.makru.agent.model;

import java.util.List;

/**
 * One message in an agent conversation.
 *
 * role is one of "system", "user", "assistant", "tool".
 * toolCalls is set on assistant messages that requested tool execution.
 * toolCallId is set on "tool" messages and refers to ToolCall.id.
 * imageBase64Png is an optional base64-encoded PNG screenshot attached to a
 * user message (no data: URI prefix, raw base64 only).
 */
public class ChatMessage {
    public String role;
    public String content;
    public List<ToolCall> toolCalls;
    public String toolCallId;
    public String imageBase64Png;
    /** Tool name + provider call id on "tool" messages (Gemini functionResponse). */
    public String toolName;
    public String toolProviderId;
    /** Verbatim provider content array JSON on assistant messages (Anthropic
     *  thinking blocks must be replayed exactly); null when not captured. */
    public String rawContentJson;

    public ChatMessage(String role, String content) {
        this(role, content, null, null, null);
    }

    public ChatMessage(String role, String content, List<ToolCall> toolCalls,
                       String toolCallId, String imageBase64Png) {
        this.role = role;
        this.content = content;
        this.toolCalls = toolCalls;
        this.toolCallId = toolCallId;
        this.imageBase64Png = imageBase64Png;
    }

    public static ChatMessage system(String content) {
        return new ChatMessage("system", content);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage("user", content);
    }

    public static ChatMessage userWithImage(String content, String imageBase64Png) {
        return new ChatMessage("user", content, null, null, imageBase64Png);
    }

    public static ChatMessage assistant(String content, List<ToolCall> toolCalls) {
        return new ChatMessage("assistant", content, toolCalls, null, null);
    }

    public static ChatMessage toolResult(String toolCallId, String content) {
        return new ChatMessage("tool", content, null, toolCallId, null);
    }
}
