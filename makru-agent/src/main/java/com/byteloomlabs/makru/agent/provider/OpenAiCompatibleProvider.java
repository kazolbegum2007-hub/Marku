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
 * OpenAI Chat Completions API shape, used for type "openai", "openrouter",
 * "cloudflare" (Workers AI OpenAI-compatible endpoint) and "custom"
 * (any OpenAI-compatible server, e.g. a self-hosted gateway).
 *
 * POST {baseUrl}/chat/completions with a Bearer key when one is set
 * (custom local servers often need no key). Tools are sent as function
 * tools; screenshots as image_url data URIs.
 */
public class OpenAiCompatibleProvider implements AiProvider {
    private final ProviderConfig cfg;
    private final String label;

    public OpenAiCompatibleProvider(ProviderConfig cfg) {
        this.cfg = cfg;
        this.label = ProviderConfig.displayName(cfg.type);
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
                ProviderConfig.defaultModel(cfg.type));
        if (HttpUtil.isEmpty(model)) {
            throw new Exception(label + ": কোনো মডেল সেট করা হয়নি "
                    + "(no model configured; set a model name in Settings)");
        }
        JSONObject body = buildRequestJson(req, model, cfg.type);
        HttpUtil.Result r = HttpUtil.postJson(
                baseUrl + "/chat/completions", headers(), body);
        HttpUtil.checkOk(r, label, cfg.apiKey);
        return parseResponseJson(HttpUtil.parseJsonObject(r.body, label, cfg.apiKey),
                cfg.apiKey);
    }

    @Override
    public String testConnection() throws Exception {
        // Tiny real chat against the configured model for every type:
        // /models existing does not prove key+model work together.
        String model = HttpUtil.resolveModel(
                null, cfg.model, ProviderConfig.defaultModel(cfg.type));
        ChatRequest tiny = new ChatRequest();
        tiny.messages.add(ChatMessage.user("Reply with the single word OK."));
        tiny.maxTokens = 256;
        ChatResponse resp = chat(tiny);
        return "OK — " + label + " model '" + model + "' answered a tiny chat"
                + " (\"" + HttpUtil.excerpt(resp.text, cfg.apiKey) + "\")."
                + " Tool calling: this API shape supports it; this tiny chat"
                + " did not verify this model actually calls tools.";
    }

    private String requireBaseUrl() throws Exception {
        String baseUrl = HttpUtil.normalizeBaseUrl(cfg.type,
                HttpUtil.isEmpty(cfg.baseUrl)
                        ? ProviderConfig.defaultBaseUrl(cfg.type) : cfg.baseUrl);
        if (baseUrl.isEmpty()) {
            throw new Exception(label + ": Base URL সেট করা হয়নি "
                    + "(set the base URL in Settings, e.g. https://api.example.com/v1)");
        }
        if (baseUrl.contains("{account_id}")) {
            throw new Exception(label + ": Base URL-এ {account_id}-এর জায়গায় "
                    + "আপনার Cloudflare account ID বসান "
                    + "(replace {account_id} in the base URL with your Cloudflare account ID)");
        }
        String type = cfg.type == null ? "" : cfg.type.trim().toLowerCase(java.util.Locale.US);
        if (!"custom".equals(type) && HttpUtil.isEmpty(cfg.apiKey)) {
            throw new Exception(label + ": API key সেট করা হয়নি "
                    + "(set your API key in Settings)");
        }
        return baseUrl;
    }

    private Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        if (!HttpUtil.isEmpty(cfg.apiKey)) {
            h.put("Authorization", "Bearer " + cfg.apiKey.trim());
        }
        String type = cfg.type == null ? "" : cfg.type.trim().toLowerCase(java.util.Locale.US);
        if ("openrouter".equals(type)) {
            h.put("X-Title", "Makru");
        }
        return h;
    }

    // ---- request building / response parsing (static, network-free) ----

    static JSONObject buildRequestJson(ChatRequest req, String model) throws Exception {
        return buildRequestJson(req, model, "");
    }

    /**
     * OpenAI's own API (and OpenRouter's openai/* reasoning models) reject
     * max_tokens and require max_completion_tokens; Cloudflare/custom and
     * other OpenRouter models keep max_tokens.
     */
    static boolean useMaxCompletionTokens(String type, String model) {
        String t = type == null ? "" : type.trim().toLowerCase(java.util.Locale.US);
        String m = model == null ? "" : model.trim().toLowerCase(java.util.Locale.US);
        if ("openai".equals(t)) {
            return true;
        }
        if ("openrouter".equals(t) && m.startsWith("openai/")) {
            String id = m.substring("openai/".length());
            return id.startsWith("o1") || id.startsWith("o3") || id.startsWith("o4")
                    || id.startsWith("gpt-5");
        }
        return false;
    }

    static JSONObject buildRequestJson(ChatRequest req, String model, String type)
            throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        JSONArray messages = new JSONArray();
        if (req != null && req.messages != null) {
            for (ChatMessage m : req.messages) {
                if (m != null) {
                    messages.put(buildMessageJson(m));
                }
            }
        }
        body.put("messages", messages);
        if (req != null && req.tools != null && !req.tools.isEmpty()) {
            JSONArray tools = new JSONArray();
            for (ToolDef t : req.tools) {
                if (t == null || HttpUtil.isEmpty(t.name)) {
                    continue;
                }
                JSONObject fn = new JSONObject();
                fn.put("name", t.name);
                fn.put("description", t.description == null ? "" : t.description);
                fn.put("parameters", HttpUtil.parseSchema(t.parametersJson));
                JSONObject tool = new JSONObject();
                tool.put("type", "function");
                tool.put("function", fn);
                tools.put(tool);
            }
            if (tools.length() > 0) {
                body.put("tools", tools);
                body.put("tool_choice", "auto");
            }
        }
        int maxTokens = req == null ? 4096 : req.maxTokens;
        if (maxTokens > 0) {
            body.put(useMaxCompletionTokens(type, model)
                    ? "max_completion_tokens" : "max_tokens", maxTokens);
        }
        return body;
    }

    private static JSONObject buildMessageJson(ChatMessage m) throws Exception {
        JSONObject o = new JSONObject();
        String role = HttpUtil.isEmpty(m.role) ? "user" : m.role;
        o.put("role", role);
        if ("tool".equals(role)) {
            o.put("tool_call_id", m.toolCallId == null ? "" : m.toolCallId);
            o.put("content", m.content == null ? "" : m.content);
            return o;
        }
        if ("assistant".equals(role) && m.toolCalls != null && !m.toolCalls.isEmpty()) {
            if (HttpUtil.isEmpty(m.content)) {
                o.put("content", JSONObject.NULL);
            } else {
                o.put("content", m.content);
            }
            JSONArray calls = new JSONArray();
            for (ToolCall tc : m.toolCalls) {
                JSONObject fn = new JSONObject();
                fn.put("name", tc.name == null ? "" : tc.name);
                fn.put("arguments",
                        HttpUtil.isEmpty(tc.argumentsJson) ? "{}" : tc.argumentsJson);
                JSONObject call = new JSONObject();
                call.put("id", tc.id == null ? "" : tc.id);
                call.put("type", "function");
                call.put("function", fn);
                calls.put(call);
            }
            o.put("tool_calls", calls);
            return o;
        }
        if (!HttpUtil.isEmpty(m.imageBase64Png)) {
            JSONArray parts = new JSONArray();
            JSONObject text = new JSONObject();
            text.put("type", "text");
            text.put("text", m.content == null ? "" : m.content);
            parts.put(text);
            JSONObject imageUrl = new JSONObject();
            imageUrl.put("url", "data:image/png;base64," + m.imageBase64Png);
            JSONObject image = new JSONObject();
            image.put("type", "image_url");
            image.put("image_url", imageUrl);
            parts.put(image);
            o.put("content", parts);
            return o;
        }
        o.put("content", m.content == null ? "" : m.content);
        return o;
    }

    static ChatResponse parseResponseJson(JSONObject root) throws Exception {
        return parseResponseJson(root, null);
    }

    static ChatResponse parseResponseJson(JSONObject root, String secret)
            throws Exception {
        if (root == null) {
            throw new Exception("Empty response from provider");
        }
        Object error = root.opt("error");
        if (error != null && error != JSONObject.NULL) {
            throw new Exception("Provider error: "
                    + HttpUtil.excerpt(String.valueOf(error), secret));
        }
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0
                || choices.optJSONObject(0) == null) {
            throw new Exception("Provider returned no choices: "
                    + HttpUtil.excerpt(root.toString(), secret));
        }
        JSONObject message = choices.optJSONObject(0).optJSONObject("message");
        if (message == null) {
            // Some compatible servers return choices[0].text instead.
            message = new JSONObject();
            message.put("content", choices.optJSONObject(0).optString("text", ""));
        }
        ChatResponse resp = new ChatResponse();
        resp.supportsTools = true;
        resp.finishReason = choices.optJSONObject(0).optString("finish_reason", "");
        resp.text = extractText(message.opt("content"));
        JSONArray calls = message.optJSONArray("tool_calls");
        if (calls != null) {
            for (int i = 0; i < calls.length(); i++) {
                JSONObject call = calls.optJSONObject(i);
                if (call == null) {
                    continue;
                }
                JSONObject fn = call.optJSONObject("function");
                String name = fn == null ? call.optString("name", "")
                        : fn.optString("name", "");
                if (name.isEmpty()) {
                    continue;
                }
                Object args = fn == null ? null : fn.opt("arguments");
                String argsJson;
                if (args == null || args == JSONObject.NULL) {
                    argsJson = "{}";
                } else if (args instanceof JSONObject) {
                    // Some compatible providers send arguments as an object.
                    argsJson = args.toString();
                } else {
                    argsJson = String.valueOf(args);
                }
                String id = call.optString("id", "");
                if (id.isEmpty()) {
                    id = "call_" + i;
                }
                resp.toolCalls.add(new ToolCall(id, name, argsJson));
            }
        }
        JSONObject usage = root.optJSONObject("usage");
        if (usage != null) {
            resp.inputTokens = usage.optLong("prompt_tokens", 0);
            resp.outputTokens = usage.optLong("completion_tokens", 0);
        }
        if (!resp.isTruncated() && resp.text.trim().isEmpty()
                && resp.toolCalls.isEmpty()) {
            throw new Exception("Provider returned an empty reply"
                    + (resp.finishReason.isEmpty()
                            ? "" : " (finish_reason=" + resp.finishReason + ")")
                    + ": " + HttpUtil.excerpt(root.toString(), secret));
        }
        return resp;
    }

    private static String extractText(Object content) {
        if (content == null || content == JSONObject.NULL) {
            return "";
        }
        if (content instanceof JSONArray) {
            StringBuilder sb = new StringBuilder();
            JSONArray parts = (JSONArray) content;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part != null) {
                    sb.append(part.optString("text", ""));
                }
            }
            return sb.toString();
        }
        return String.valueOf(content);
    }
}
