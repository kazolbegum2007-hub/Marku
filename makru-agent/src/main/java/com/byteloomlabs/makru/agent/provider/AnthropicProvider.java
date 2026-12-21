package com.byteloomlabs.makru.agent.provider;

import com.byteloomlabs.makru.agent.model.ChatMessage;
import com.byteloomlabs.makru.agent.model.ChatRequest;
import com.byteloomlabs.makru.agent.model.ChatResponse;
import com.byteloomlabs.makru.agent.model.ProviderConfig;
import com.byteloomlabs.makru.agent.model.ToolCall;
import com.byteloomlabs.makru.agent.model.ToolDef;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Anthropic Messages API.
 * POST {baseUrl}/messages with x-api-key and anthropic-version headers.
 * The system prompt is a separate top-level field, tools use input_schema,
 * assistant tool requests are tool_use blocks and tool results are
 * tool_result blocks inside a user message. Screenshots are base64 image
 * blocks.
 */
public class AnthropicProvider implements AiProvider {
    private static final String API_VERSION = "2023-06-01";

    private final ProviderConfig cfg;

    public AnthropicProvider(ProviderConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public boolean supportsToolCalling() {
        return true;
    }

    @Override
    public void cancel() {
        HttpUtil.disconnectActive();
    }

    @Override
    public ChatResponse chat(ChatRequest req) throws Exception {
        String baseUrl = requireBaseUrl();
        String model = HttpUtil.resolveModel(
                req == null ? null : req.model, cfg.model,
                ProviderConfig.defaultModel("anthropic"));
        JSONObject body = buildRequestJson(req, model);
        HttpUtil.Result r = HttpUtil.postJson(baseUrl + "/messages", headers(), body);
        HttpUtil.checkOk(r, "Anthropic Claude", cfg.apiKey);
        return parseResponseJson(
                HttpUtil.parseJsonObject(r.body, "Anthropic Claude", cfg.apiKey),
                cfg.apiKey);
    }

    @Override
    public String testConnection() throws Exception {
        // Tiny real chat against the configured model (a /models listing
        // would not prove this model answers with this key).
        String model = HttpUtil.resolveModel(
                null, cfg.model, ProviderConfig.defaultModel("anthropic"));
        ChatRequest tiny = new ChatRequest();
        tiny.messages.add(ChatMessage.user("Reply with the single word OK."));
        tiny.maxTokens = 256;
        ChatResponse resp = chat(tiny);
        return "OK — Anthropic Claude model '" + model + "' answered a tiny chat"
                + " (\"" + HttpUtil.excerpt(resp.text, cfg.apiKey) + "\")."
                + " Tool calling: the Anthropic API supports it; this tiny chat"
                + " did not verify this model actually calls tools.";
    }

    private String requireBaseUrl() throws Exception {
        if (HttpUtil.isEmpty(cfg.apiKey)) {
            throw new Exception("Anthropic Claude: API key সেট করা হয়নি "
                    + "(set your API key in Settings)");
        }
        return HttpUtil.normalizeBaseUrl("anthropic",
                HttpUtil.isEmpty(cfg.baseUrl)
                        ? ProviderConfig.defaultBaseUrl("anthropic") : cfg.baseUrl);
    }

    private Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("x-api-key", cfg.apiKey == null ? "" : cfg.apiKey.trim());
        h.put("anthropic-version", API_VERSION);
        return h;
    }

    // ---- request building / response parsing (static, network-free) ----

    static JSONObject buildRequestJson(ChatRequest req, String model) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        int maxTokens = req == null ? 4096 : req.maxTokens;
        body.put("max_tokens", maxTokens > 0 ? maxTokens : 4096);

        StringBuilder system = new StringBuilder();
        JSONArray messages = new JSONArray();
        if (req != null && req.messages != null) {
            for (ChatMessage m : req.messages) {
                if (m == null) {
                    continue;
                }
                String role = HttpUtil.isEmpty(m.role) ? "user" : m.role;
                if ("system".equals(role)) {
                    if (!HttpUtil.isEmpty(m.content)) {
                        if (system.length() > 0) {
                            system.append("\n\n");
                        }
                        system.append(m.content);
                    }
                } else if ("tool".equals(role)) {
                    appendToolResult(messages, m);
                } else if ("assistant".equals(role)) {
                    messages.put(buildAssistantJson(m));
                } else {
                    messages.put(buildUserJson(m));
                }
            }
        }
        if (system.length() > 0) {
            body.put("system", system.toString());
        }
        body.put("messages", messages);

        if (req != null && req.tools != null && !req.tools.isEmpty()) {
            JSONArray tools = new JSONArray();
            for (ToolDef t : req.tools) {
                if (t == null || HttpUtil.isEmpty(t.name)) {
                    continue;
                }
                JSONObject tool = new JSONObject();
                tool.put("name", t.name);
                tool.put("description", t.description == null ? "" : t.description);
                tool.put("input_schema", HttpUtil.parseSchema(t.parametersJson));
                tools.put(tool);
            }
            if (tools.length() > 0) {
                body.put("tools", tools);
            }
        }
        return body;
    }

    /**
     * Tool results go in a user message as tool_result blocks. Consecutive
     * tool messages are merged into one user message, as the API expects
     * all results for one assistant turn together.
     */
    private static void appendToolResult(JSONArray messages, ChatMessage m)
            throws Exception {
        JSONObject block = new JSONObject();
        block.put("type", "tool_result");
        block.put("tool_use_id", m.toolCallId == null ? "" : m.toolCallId);
        block.put("content", m.content == null ? "" : m.content);

        JSONObject last = messages.length() == 0
                ? null : messages.optJSONObject(messages.length() - 1);
        JSONArray lastContent = last == null ? null : last.optJSONArray("content");
        boolean lastIsToolResults = last != null
                && "user".equals(last.optString("role"))
                && lastContent != null && lastContent.length() > 0
                && lastContent.optJSONObject(0) != null
                && "tool_result".equals(lastContent.optJSONObject(0).optString("type"));
        if (lastIsToolResults) {
            lastContent.put(block);
        } else {
            JSONArray content = new JSONArray();
            content.put(block);
            JSONObject msg = new JSONObject();
            msg.put("role", "user");
            msg.put("content", content);
            messages.put(msg);
        }
    }

    private static JSONObject buildAssistantJson(ChatMessage m) throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("role", "assistant");
        if (!HttpUtil.isEmpty(m.rawContentJson)) {
            // Verbatim replay: thinking blocks (with signatures) must go
            // back exactly as received or the API rejects the turn.
            try {
                msg.put("content", new JSONArray(m.rawContentJson));
                return msg;
            } catch (Exception ignored) {
                // Fall through to rebuilding from text + tool calls.
            }
        }
        if (m.toolCalls == null || m.toolCalls.isEmpty()) {
            msg.put("content", m.content == null ? "" : m.content);
            return msg;
        }
        JSONArray content = new JSONArray();
        if (!HttpUtil.isEmpty(m.content)) {
            JSONObject text = new JSONObject();
            text.put("type", "text");
            text.put("text", m.content);
            content.put(text);
        }
        for (ToolCall tc : m.toolCalls) {
            JSONObject block = new JSONObject();
            block.put("type", "tool_use");
            block.put("id", tc.id == null ? "" : tc.id);
            block.put("name", tc.name == null ? "" : tc.name);
            block.put("input", parseArgumentsObject(tc.argumentsJson));
            content.put(block);
        }
        msg.put("content", content);
        return msg;
    }

    private static JSONObject buildUserJson(ChatMessage m) throws Exception {
        JSONObject msg = new JSONObject();
        msg.put("role", "user");
        if (HttpUtil.isEmpty(m.imageBase64Png)) {
            msg.put("content", m.content == null ? "" : m.content);
            return msg;
        }
        JSONArray content = new JSONArray();
        JSONObject source = new JSONObject();
        source.put("type", "base64");
        source.put("media_type", "image/png");
        source.put("data", m.imageBase64Png);
        JSONObject image = new JSONObject();
        image.put("type", "image");
        image.put("source", source);
        content.put(image);
        JSONObject text = new JSONObject();
        text.put("type", "text");
        text.put("text", m.content == null ? "" : m.content);
        content.put(text);
        msg.put("content", content);
        return msg;
    }

    private static JSONObject parseArgumentsObject(String argumentsJson) {
        if (HttpUtil.isEmpty(argumentsJson)) {
            return new JSONObject();
        }
        try {
            return new JSONObject(argumentsJson);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    static ChatResponse parseResponseJson(JSONObject root) throws Exception {
        return parseResponseJson(root, null);
    }

    static ChatResponse parseResponseJson(JSONObject root, String secret)
            throws Exception {
        if (root == null) {
            throw new Exception("Empty response from Anthropic Claude");
        }
        if ("error".equals(root.optString("type"))) {
            throw new Exception("Anthropic Claude error: "
                    + HttpUtil.excerpt(root.optJSONObject("error") == null
                            ? root.toString() : root.optJSONObject("error").toString(),
                            secret));
        }
        ChatResponse resp = new ChatResponse();
        resp.supportsTools = true;
        resp.finishReason = root.optString("stop_reason", "");
        StringBuilder text = new StringBuilder();
        JSONArray content = root.optJSONArray("content");
        if (content == null || content.length() == 0) {
            if (resp.isTruncated()) {
                resp.text = "";
                return resp;
            }
            throw new Exception("Anthropic Claude returned an empty content array"
                    + (resp.finishReason.isEmpty()
                            ? "" : " (stop_reason=" + resp.finishReason + ")")
                    + ": " + HttpUtil.excerpt(root.toString(), secret));
        }
        boolean hasThinking = false;
        for (int i = 0; i < content.length(); i++) {
            JSONObject block = content.optJSONObject(i);
            if (block == null) {
                continue;
            }
            String type = block.optString("type", "");
            if ("text".equals(type)) {
                text.append(block.optString("text", ""));
            } else if ("thinking".equals(type) || "redacted_thinking".equals(type)) {
                hasThinking = true;
            } else if ("tool_use".equals(type)) {
                JSONObject input = block.optJSONObject("input");
                String id = block.optString("id", "");
                if (id.isEmpty()) {
                    id = "toolu_" + i;
                }
                resp.toolCalls.add(new ToolCall(id, block.optString("name", ""),
                        input == null ? "{}" : input.toString()));
            }
        }
        if (hasThinking) {
            resp.rawContentJson = content.toString();
        }
        resp.text = text.toString();
        JSONObject usage = root.optJSONObject("usage");
        if (usage != null) {
            resp.inputTokens = usage.optLong("input_tokens", 0)
                    + usage.optLong("cache_creation_input_tokens", 0)
                    + usage.optLong("cache_read_input_tokens", 0);
            resp.outputTokens = usage.optLong("output_tokens", 0);
        }
        if (!resp.isTruncated() && resp.text.trim().isEmpty()
                && resp.toolCalls.isEmpty()) {
            throw new Exception("Anthropic Claude returned no text or tool calls"
                    + (resp.finishReason.isEmpty()
                            ? "" : " (stop_reason=" + resp.finishReason + ")"));
        }
        return resp;
    }
}
