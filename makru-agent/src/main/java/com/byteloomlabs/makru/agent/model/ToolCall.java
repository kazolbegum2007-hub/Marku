package com.byteloomlabs.makru.agent.model;

/**
 * A tool invocation requested by the model.
 * argumentsJson is a JSON object string, e.g. {"path":"Main.java"}.
 * providerCallId / thoughtSignature carry provider-specific opaque values
 * that must be echoed back verbatim (Gemini functionCall.id and the part's
 * thoughtSignature; dropping the signature makes Gemini 3 reject the next
 * turn). id stays our internal linkage id for tool results.
 */
public class ToolCall {
    public String id;
    public String name;
    public String argumentsJson;
    public String providerCallId;
    public String thoughtSignature;

    public ToolCall(String id, String name, String argumentsJson) {
        this(id, name, argumentsJson, null, null);
    }

    public ToolCall(String id, String name, String argumentsJson,
                    String providerCallId, String thoughtSignature) {
        this.id = id;
        this.name = name;
        this.argumentsJson = argumentsJson;
        this.providerCallId = providerCallId;
        this.thoughtSignature = thoughtSignature;
    }
}
