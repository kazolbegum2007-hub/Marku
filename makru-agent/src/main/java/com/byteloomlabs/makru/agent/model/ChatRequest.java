package com.byteloomlabs.makru.agent.model;

import java.util.ArrayList;
import java.util.List;

/**
 * One chat completion request. If model is null/empty the provider falls
 * back to ProviderConfig.model, then to ProviderConfig.defaultModel(type).
 */
public class ChatRequest {
    public String model;
    public List<ChatMessage> messages = new ArrayList<ChatMessage>();
    public List<ToolDef> tools = new ArrayList<ToolDef>();
    public int maxTokens = 4096;

    public ChatRequest() {
    }

    public ChatRequest(String model, List<ChatMessage> messages, List<ToolDef> tools) {
        this.model = model;
        if (messages != null) {
            this.messages = messages;
        }
        if (tools != null) {
            this.tools = tools;
        }
    }
}
