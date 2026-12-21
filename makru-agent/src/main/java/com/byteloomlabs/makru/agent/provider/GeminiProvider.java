package com.byteloomlabs.makru.agent.provider;

import com.byteloomlabs.makru.agent.model.ChatMessage;
import com.byteloomlabs.makru.agent.model.ChatRequest;
import com.byteloomlabs.makru.agent.model.ChatResponse;
import com.byteloomlabs.makru.agent.model.ProviderConfig;
import com.byteloomlabs.makru.agent.model.ToolCall;
import com.byteloomlabs.makru.agent.model.ToolDef;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Google Gemini generateContent API.
 * POST {baseUrl}/models/{model}:generateContent with the API key in the
 * x-goog-api-key header (never in the URL, where it would leak into logs).
 * Tools are functionDeclarations, assistant tool requests are functionCall
 * parts and tool results are functionResponse parts. Screenshots are
 * inlineData parts.
 *
 * Parsed tool calls keep our internal id "fc_<name>_<index>" for result
 * linkage, plus the provider's functionCall.id and the part's
 * thoughtSignature in ToolCall.providerCallId/thoughtSignature; both are
 * echoed back verbatim on rebuild (Gemini 3 rejects a missing signature),
 * and functionResponse carries name + id.
 */
public class GeminiProvider implements AiProvider {
    private final ProviderConfig cfg;

    public GeminiProvider(ProviderConfig cfg) {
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
        String model = normalizeModelName(HttpUtil.resolveModel(
                req == null ? null : req.model, cfg.model,
                ProviderConfig.defaultModel("gemini")));
        JSONObject body = buildRequestJson(req);
        String url = baseUrl + "/models/" + encodePathSegment(model)
                + ":generateContent";
        HttpUtil.Result r = HttpUtil.postJson(url, headers(), body);
        HttpUtil.checkOk(r, "Google Gemini", cfg.apiKey);
        return parseResponseJson(
                HttpUtil.parseJsonObject(r.body, "Google Gemini", cfg.apiKey),
                cfg.apiKey);
    }

    @Override
    public String testConnection() throws Exception {
        // Tiny real chat against the configured model: proves key + model
        // together, which a /models listing does not.
        String model = normalizeModelName(HttpUtil.resolveModel(
                null, cfg.model, ProviderConfig.defaultModel("gemini")));
        ChatRequest tiny = new ChatRequest();
        tiny.messages.add(ChatMessage.user("Reply with the single word OK."));
        tiny.maxTokens = 256;
        ChatResponse resp = chat(tiny);
        return "OK — Google Gemini model '" + model + "' answered a tiny chat"
                + " (\"" + HttpUtil.excerpt(resp.text, cfg.apiKey) + "\")."
                + " Tool calling: the Gemini API supports it; this tiny chat"
                + " did not verify this model actually calls tools.";
    }

    private String requireBaseUrl() throws Exception {
        if (HttpUtil.isEmpty(cfg.apiKey)) {
            throw new Exception("Google Gemini: API key সেট করা হয়নি "
                    + "(set your API key in Settings)");
        }
        return HttpUtil.normalizeBaseUrl("gemini",
                HttpUtil.isEmpty(cfg.baseUrl)
                        ? ProviderConfig.defaultBaseUrl("gemini") : cfg.baseUrl);
    }

    private Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("x-goog-api-key", cfg.apiKey == null ? "" : cfg.apiKey.trim());
        return h;
    }

    private static String normalizeModelName(String model) {
        if (model == null) {
            return "";
        }
        String m = model.trim();
        if (m.startsWith("models/")) {
            m = m.substring("models/".length());
        }
        return m;
    }

    private static String encodePathSegment(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }

    // ---- request building / response parsing (static, network-free) ----

    static JSONObject buildRequestJson(ChatRequest req) throws Exception {
        JSONObject body = new JSONObject();
        StringBuilder system = new StringBuilder();
        JSONArray contents = new JSONArray();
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
                    appendToolResultPart(contents, m);
                } else if ("assistant".equals(role)) {
                    contents.put(buildModelJson(m));
                } else {
                    appendUserContent(contents, m);
                }
            }
        }
        if (system.length() > 0) {
            JSONArray parts = new JSONArray();
            JSONObject part = new JSONObject();
            part.put("text", system.toString());
            parts.put(part);
            JSONObject systemInstruction = new JSONObject();
            systemInstruction.put("parts", parts);
            body.put("systemInstruction", systemInstruction);
        }
        body.put("contents", contents);

        if (req != null && req.tools != null && !req.tools.isEmpty()) {
            JSONArray declarations = new JSONArray();
            for (ToolDef t : req.tools) {
                if (t == null || HttpUtil.isEmpty(t.name)) {
                    continue;
                }
                JSONObject decl = new JSONObject();
                decl.put("name", t.name);
                decl.put("description", t.description == null ? "" : t.description);
                decl.put("parameters",
                        sanitizeSchema(HttpUtil.parseSchema(t.parametersJson)));
                declarations.put(decl);
            }
            if (declarations.length() > 0) {
                JSONObject tool = new JSONObject();
                tool.put("functionDeclarations", declarations);
                JSONArray tools = new JSONArray();
                tools.put(tool);
                body.put("tools", tools);
            }
        }

        int maxTokens = req == null ? 4096 : req.maxTokens;
        if (maxTokens > 0) {
            JSONObject generationConfig = new JSONObject();
            generationConfig.put("maxOutputTokens", maxTokens);
            body.put("generationConfig", generationConfig);
        }
        return body;
    }

    private static JSONObject buildUserJson(ChatMessage m) throws Exception {
        JSONArray parts = new JSONArray();
        if (!HttpUtil.isEmpty(m.imageBase64Png)) {
            JSONObject inlineData = new JSONObject();
            inlineData.put("mimeType", "image/png");
            inlineData.put("data", m.imageBase64Png);
            JSONObject imagePart = new JSONObject();
            imagePart.put("inlineData", inlineData);
            parts.put(imagePart);
        }
        JSONObject textPart = new JSONObject();
        textPart.put("text", m.content == null ? "" : m.content);
        parts.put(textPart);
        JSONObject content = new JSONObject();
        content.put("role", "user");
        content.put("parts", parts);
        return content;
    }

    private static JSONObject buildModelJson(ChatMessage m) throws Exception {
        JSONArray parts = new JSONArray();
        if (!HttpUtil.isEmpty(m.content)) {
            JSONObject textPart = new JSONObject();
            textPart.put("text", m.content);
            parts.put(textPart);
        }
        if (m.toolCalls != null) {
            for (ToolCall tc : m.toolCalls) {
                JSONObject call = new JSONObject();
                if (!HttpUtil.isEmpty(tc.providerCallId)) {
                    call.put("id", tc.providerCallId);
                }
                call.put("name", tc.name == null ? "" : tc.name);
                call.put("args", parseArgumentsObject(tc.argumentsJson));
                JSONObject part = new JSONObject();
                part.put("functionCall", call);
                if (!HttpUtil.isEmpty(tc.thoughtSignature)) {
                    part.put("thoughtSignature", tc.thoughtSignature);
                }
                parts.put(part);
            }
        }
        if (parts.length() == 0) {
            JSONObject textPart = new JSONObject();
            textPart.put("text", "");
            parts.put(textPart);
        }
        JSONObject content = new JSONObject();
        content.put("role", "model");
        content.put("parts", parts);
        return content;
    }

    /**
     * Consecutive tool results merge into ONE user content (Gemini expects
     * all functionResponses for a turn together), and a following user
     * message (the screenshot turn) folds into that same content instead
     * of becoming a second consecutive user turn.
     */
    private static void appendToolResultPart(JSONArray contents, ChatMessage m)
            throws Exception {
        JSONObject response;
        String content = m.content == null ? "" : m.content;
        try {
            response = new JSONObject(content);
        } catch (Exception e) {
            response = new JSONObject();
            response.put("result", content);
        }
        JSONObject functionResponse = new JSONObject();
        functionResponse.put("name", HttpUtil.isEmpty(m.toolName)
                ? functionNameFromToolCallId(m.toolCallId) : m.toolName);
        if (!HttpUtil.isEmpty(m.toolProviderId)) {
            functionResponse.put("id", m.toolProviderId);
        }
        functionResponse.put("response", response);
        JSONObject part = new JSONObject();
        part.put("functionResponse", functionResponse);
        JSONArray parts = lastUserPartsIfToolResults(contents);
        if (parts != null) {
            parts.put(part);
            return;
        }
        parts = new JSONArray();
        parts.put(part);
        JSONObject out = new JSONObject();
        out.put("role", "user");
        out.put("parts", parts);
        contents.put(out);
    }

    private static JSONArray lastUserPartsIfToolResults(JSONArray contents) {
        if (contents.length() == 0) {
            return null;
        }
        JSONObject last = contents.optJSONObject(contents.length() - 1);
        if (last == null || !"user".equals(last.optString("role"))) {
            return null;
        }
        JSONArray parts = last.optJSONArray("parts");
        if (parts == null || parts.length() == 0) {
            return null;
        }
        for (int i = 0; i < parts.length(); i++) {
            JSONObject part = parts.optJSONObject(i);
            if (part != null && part.has("functionResponse")) {
                return parts;
            }
        }
        return null;
    }

    private static void appendUserContent(JSONArray contents, ChatMessage m)
            throws Exception {
        JSONArray toolParts = lastUserPartsIfToolResults(contents);
        if (toolParts == null) {
            contents.put(buildUserJson(m));
            return;
        }
        // Fold into the tool-result turn (screenshot after tool results).
        JSONArray extra = buildUserJson(m).optJSONArray("parts");
        for (int i = 0; extra != null && i < extra.length(); i++) {
            toolParts.put(extra.opt(i));
        }
    }

    /** Inverse of the "fc_<name>_<index>" id made in parseResponseJson. */
    static String functionNameFromToolCallId(String toolCallId) {
        if (HttpUtil.isEmpty(toolCallId)) {
            return "";
        }
        String id = toolCallId.trim();
        if (id.startsWith("fc_")) {
            String rest = id.substring(3);
            int lastUnderscore = rest.lastIndexOf('_');
            if (lastUnderscore > 0) {
                String suffix = rest.substring(lastUnderscore + 1);
                boolean numeric = true;
                for (int i = 0; i < suffix.length(); i++) {
                    if (!Character.isDigit(suffix.charAt(i))) {
                        numeric = false;
                        break;
                    }
                }
                if (numeric) {
                    return rest.substring(0, lastUnderscore);
                }
            }
            return rest;
        }
        return id;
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

    /**
     * Gemini accepts only an OpenAPI subset for parameters; keys such as
     * additionalProperties or $schema make it reject the whole request,
     * so strip them recursively.
     */
    static JSONObject sanitizeSchema(JSONObject schema) throws Exception {
        JSONObject out = new JSONObject();
        Iterator<String> keys = schema.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if ("additionalProperties".equals(key) || "$schema".equals(key)
                    || "$id".equals(key) || "$ref".equals(key)
                    || "examples".equals(key) || "default".equals(key)
                    || "strict".equals(key)) {
                continue;
            }
            Object value = schema.opt(key);
            if (value instanceof JSONObject) {
                out.put(key, sanitizeSchema((JSONObject) value));
            } else if (value instanceof JSONArray) {
                out.put(key, sanitizeSchemaArray((JSONArray) value));
            } else if (value != null) {
                out.put(key, value);
            }
        }
        return out;
    }

    private static JSONArray sanitizeSchemaArray(JSONArray array) throws Exception {
        JSONArray out = new JSONArray();
        for (int i = 0; i < array.length(); i++) {
            Object value = array.opt(i);
            if (value instanceof JSONObject) {
                out.put(sanitizeSchema((JSONObject) value));
            } else if (value instanceof JSONArray) {
                out.put(sanitizeSchemaArray((JSONArray) value));
            } else if (value != null) {
                out.put(value);
            }
        }
        return out;
    }

    static ChatResponse parseResponseJson(JSONObject root) throws Exception {
        return parseResponseJson(root, null);
    }

    static ChatResponse parseResponseJson(JSONObject root, String secret)
            throws Exception {
        if (root == null) {
            throw new Exception("Empty response from Google Gemini");
        }
        JSONObject error = root.optJSONObject("error");
        if (error != null) {
            throw new Exception("Google Gemini error: "
                    + HttpUtil.excerpt(error.toString(), secret));
        }
        JSONObject feedback = root.optJSONObject("promptFeedback");
        String blockReason = feedback == null
                ? "" : feedback.optString("blockReason", "");
        ChatResponse resp = new ChatResponse();
        resp.supportsTools = true;
        StringBuilder text = new StringBuilder();
        JSONArray candidates = root.optJSONArray("candidates");
        JSONObject candidate = candidates == null || candidates.length() == 0
                ? null : candidates.optJSONObject(0);
        if (candidate == null) {
            throw new Exception("Google Gemini returned no candidates"
                    + (blockReason.isEmpty() ? "" : " (prompt blocked: " + blockReason + ")")
                    + ": " + HttpUtil.excerpt(root.toString(), secret));
        }
        resp.finishReason = candidate.optString("finishReason", "");
        JSONObject content = candidate.optJSONObject("content");
        JSONArray parts = content == null ? null : content.optJSONArray("parts");
        if (parts != null) {
            int callIndex = 0;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null) {
                    continue;
                }
                if (part.has("text") && !part.optBoolean("thought", false)) {
                    text.append(part.optString("text", ""));
                }
                JSONObject call = part.optJSONObject("functionCall");
                if (call != null) {
                    String name = call.optString("name", "");
                    JSONObject args = call.optJSONObject("args");
                    String providerId = call.optString("id", "");
                    String signature = part.optString("thoughtSignature", "");
                    resp.toolCalls.add(new ToolCall(
                            "fc_" + name + "_" + callIndex, name,
                            args == null ? "{}" : args.toString(),
                            providerId.isEmpty() ? null : providerId,
                            signature.isEmpty() ? null : signature));
                    callIndex++;
                }
            }
        }
        resp.text = text.toString();
        JSONObject usage = root.optJSONObject("usageMetadata");
        if (usage != null) {
            resp.inputTokens = usage.optLong("promptTokenCount", 0);
            resp.outputTokens = usage.optLong("candidatesTokenCount", 0)
                    + usage.optLong("thoughtsTokenCount", 0);
        }
        String finish = resp.finishReason;
        if ("SAFETY".equals(finish) || "RECITATION".equals(finish)
                || "BLOCKLIST".equals(finish) || "PROHIBITED_CONTENT".equals(finish)
                || "SPII".equals(finish)) {
            throw new Exception("Google Gemini stopped the reply (" + finish + ")"
                    + (blockReason.isEmpty() ? "" : "; prompt block: " + blockReason));
        }
        if (!resp.isTruncated() && resp.text.trim().isEmpty()
                && resp.toolCalls.isEmpty()) {
            throw new Exception("Google Gemini returned an empty reply"
                    + (finish.isEmpty() ? "" : " (finishReason=" + finish + ")")
                    + (blockReason.isEmpty() ? "" : "; prompt block: " + blockReason));
        }
        return resp;
    }
}
