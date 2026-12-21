package com.byteloomlabs.makru.agent.provider;

import com.byteloomlabs.makru.agent.model.ChatMessage;
import com.byteloomlabs.makru.agent.model.ChatRequest;
import com.byteloomlabs.makru.agent.model.ChatResponse;
import com.byteloomlabs.makru.agent.model.ProviderConfig;
import com.byteloomlabs.makru.agent.model.ToolCall;
import com.byteloomlabs.makru.agent.model.ToolDef;

import org.json.JSONArray;
import org.json.JSONObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * JUnit4 tests (no network) for the providers' request building and
 * response parsing. Also runnable as a plain main() harness.
 *
 * Run with a desktop org.json jar (android.jar's org.json is a stub that
 * throws at runtime), e.g.:
 *   javac -cp json.jar -d out $(find makru-agent/src -name '*.java')
 *   java  -cp out:json.jar \
 *     com.byteloomlabs.makru.agent.provider.ProviderParseTest
 * Exits non-zero on the first failed check.
 */
public class ProviderParseTest {
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        ProviderParseTest t = new ProviderParseTest();
        t.testOpenAiParse();
        t.testOpenAiBuild();
        t.testAnthropicParse();
        t.testAnthropicBuild();
        t.testGeminiParse();
        t.testGeminiBuild();
        t.testDefaultsAndFactory();
        t.testGeminiThoughtSignatureAndId();
        t.testMaxCompletionTokens();
        t.testBaseUrlNormalizer();
        t.testFinishReasonsAndEmpty();
        System.out.println("ProviderParseTest: " + passed + " checks passed");
    }

    private static ChatRequest sampleRequest() {
        ChatRequest req = new ChatRequest();
        req.messages.add(ChatMessage.system("You are Makru."));
        req.messages.add(ChatMessage.userWithImage("what is this?", "aGVsbG8="));
        List<ToolCall> calls = new ArrayList<ToolCall>();
        calls.add(new ToolCall("call_1", "read_file", "{\"path\":\"Main.java\"}"));
        req.messages.add(ChatMessage.assistant("", calls));
        req.messages.add(ChatMessage.toolResult("call_1", "file contents here"));
        req.tools.add(new ToolDef("read_file", "Read a file",
                "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}},"
                        + "\"required\":[\"path\"],\"additionalProperties\":false}"));
        return req;
    }

    @Test
    public void testOpenAiParse() throws Exception {
        String json = "{\"choices\":[{\"message\":{\"role\":\"assistant\","
                + "\"content\":null,\"tool_calls\":[{\"id\":\"call_9\",\"type\":\"function\","
                + "\"function\":{\"name\":\"read_file\","
                + "\"arguments\":\"{\\\"path\\\":\\\"A.java\\\"}\"}}]}}],"
                + "\"usage\":{\"prompt_tokens\":120,\"completion_tokens\":30}}";
        ChatResponse r = OpenAiCompatibleProvider.parseResponseJson(new JSONObject(json));
        check(r.toolCalls.size() == 1, "openai tool call count");
        check("call_9".equals(r.toolCalls.get(0).id), "openai tool call id");
        check("read_file".equals(r.toolCalls.get(0).name), "openai tool call name");
        check(r.toolCalls.get(0).argumentsJson.contains("A.java"), "openai arguments");
        check(r.inputTokens == 120 && r.outputTokens == 30, "openai usage");
        check(r.supportsTools, "openai supportsTools");

        String textJson = "{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}";
        ChatResponse t = OpenAiCompatibleProvider.parseResponseJson(new JSONObject(textJson));
        check("hello".equals(t.text) && t.toolCalls.isEmpty(), "openai text reply");
    }

    @Test
    public void testOpenAiBuild() throws Exception {
        JSONObject body = OpenAiCompatibleProvider.buildRequestJson(sampleRequest(), "m1");
        check("m1".equals(body.optString("model")), "openai build model");
        check(body.optInt("max_tokens") == 4096, "openai build max_tokens default");
        JSONArray messages = body.optJSONArray("messages");
        check(messages != null && messages.length() == 4, "openai build message count");
        // user message with image -> content array with data URI
        JSONArray parts = messages.optJSONObject(1).optJSONArray("content");
        check(parts != null && parts.length() == 2, "openai image parts");
        String url = parts.optJSONObject(1).optJSONObject("image_url").optString("url");
        check("data:image/png;base64,aGVsbG8=".equals(url), "openai image data uri");
        // assistant tool_calls + tool result linkage
        JSONArray calls = messages.optJSONObject(2).optJSONArray("tool_calls");
        check(calls != null && "read_file".equals(
                calls.optJSONObject(0).optJSONObject("function").optString("name")),
                "openai build tool_calls");
        check("tool".equals(messages.optJSONObject(3).optString("role"))
                && "call_1".equals(messages.optJSONObject(3).optString("tool_call_id")),
                "openai build tool result");
        JSONArray tools = body.optJSONArray("tools");
        check(tools != null && "function".equals(tools.optJSONObject(0).optString("type")),
                "openai build tools");
    }

    @Test
    public void testAnthropicParse() throws Exception {
        String json = "{\"type\":\"message\",\"content\":["
                + "{\"type\":\"text\",\"text\":\"Reading it.\"},"
                + "{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"read_file\","
                + "\"input\":{\"path\":\"B.java\"}}],"
                + "\"usage\":{\"input_tokens\":200,\"output_tokens\":40}}";
        ChatResponse r = AnthropicProvider.parseResponseJson(new JSONObject(json));
        check("Reading it.".equals(r.text), "anthropic text");
        check(r.toolCalls.size() == 1 && "toolu_1".equals(r.toolCalls.get(0).id),
                "anthropic tool_use");
        check(r.toolCalls.get(0).argumentsJson.contains("B.java"), "anthropic input json");
        check(r.inputTokens == 200 && r.outputTokens == 40, "anthropic usage");
    }

    @Test
    public void testAnthropicBuild() throws Exception {
        JSONObject body = AnthropicProvider.buildRequestJson(sampleRequest(), "claude-x");
        check("You are Makru.".equals(body.optString("system")),
                "anthropic system separate");
        check(body.optInt("max_tokens") == 4096, "anthropic max_tokens");
        JSONArray messages = body.optJSONArray("messages");
        // system removed; user(image) + assistant(tool_use) + user(tool_result)
        check(messages != null && messages.length() == 3, "anthropic message count");
        JSONArray userParts = messages.optJSONObject(0).optJSONArray("content");
        check("image".equals(userParts.optJSONObject(0).optString("type"))
                && "image/png".equals(userParts.optJSONObject(0)
                        .optJSONObject("source").optString("media_type")),
                "anthropic image block");
        JSONArray assistantParts = messages.optJSONObject(1).optJSONArray("content");
        check("tool_use".equals(assistantParts.optJSONObject(0).optString("type")),
                "anthropic tool_use block");
        JSONArray resultParts = messages.optJSONObject(2).optJSONArray("content");
        check("user".equals(messages.optJSONObject(2).optString("role"))
                && "tool_result".equals(resultParts.optJSONObject(0).optString("type"))
                && "call_1".equals(resultParts.optJSONObject(0).optString("tool_use_id")),
                "anthropic tool_result block");
        JSONObject tool = body.optJSONArray("tools").optJSONObject(0);
        check(tool.optJSONObject("input_schema") != null, "anthropic input_schema");
    }

    @Test
    public void testGeminiParse() throws Exception {
        String json = "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":["
                + "{\"text\":\"One moment.\"},"
                + "{\"functionCall\":{\"name\":\"read_file\","
                + "\"args\":{\"path\":\"C.java\"}}}]}}],"
                + "\"usageMetadata\":{\"promptTokenCount\":90,\"candidatesTokenCount\":25}}";
        ChatResponse r = GeminiProvider.parseResponseJson(new JSONObject(json));
        check("One moment.".equals(r.text), "gemini text");
        check(r.toolCalls.size() == 1, "gemini functionCall count");
        check("fc_read_file_0".equals(r.toolCalls.get(0).id), "gemini synthetic id");
        check(r.toolCalls.get(0).argumentsJson.contains("C.java"), "gemini args");
        check(r.inputTokens == 90 && r.outputTokens == 25, "gemini usage");
        check("read_file".equals(
                GeminiProvider.functionNameFromToolCallId(r.toolCalls.get(0).id)),
                "gemini name recovered from id");
    }

    @Test
    public void testGeminiBuild() throws Exception {
        ChatRequest req = sampleRequest();
        // Gemini tool result must carry the function name via the synthetic id.
        req.messages.set(3, ChatMessage.toolResult("fc_read_file_0", "{\"ok\":true}"));
        JSONObject body = GeminiProvider.buildRequestJson(req);
        JSONObject system = body.optJSONObject("systemInstruction");
        check(system != null && "You are Makru.".equals(
                system.optJSONArray("parts").optJSONObject(0).optString("text")),
                "gemini systemInstruction");
        JSONArray contents = body.optJSONArray("contents");
        check(contents != null && contents.length() == 3, "gemini contents count");
        JSONArray userParts = contents.optJSONObject(0).optJSONArray("parts");
        check("image/png".equals(userParts.optJSONObject(0)
                .optJSONObject("inlineData").optString("mimeType")), "gemini inlineData");
        check("model".equals(contents.optJSONObject(1).optString("role")),
                "gemini assistant role is model");
        JSONObject fnResponse = contents.optJSONObject(2).optJSONArray("parts")
                .optJSONObject(0).optJSONObject("functionResponse");
        check("read_file".equals(fnResponse.optString("name")),
                "gemini functionResponse name");
        check(fnResponse.optJSONObject("response").optBoolean("ok"),
                "gemini functionResponse json passthrough");
        JSONObject decl = body.optJSONArray("tools").optJSONObject(0)
                .optJSONArray("functionDeclarations").optJSONObject(0);
        check(!decl.optJSONObject("parameters").has("additionalProperties"),
                "gemini schema sanitized");
    }

    @Test
    public void testDefaultsAndFactory() throws Exception {
        check(Arrays.asList(ProviderConfig.TYPES).containsAll(Arrays.asList(
                "openai", "openrouter", "cloudflare", "custom",
                "anthropic", "gemini", "local")), "provider types");
        for (String type : ProviderConfig.TYPES) {
            check(ProviderConfig.displayName(type).length() > 0,
                    "displayName " + type);
            AiProvider p = ProviderFactory.create(ProviderConfig.withDefaults(type));
            check(p != null, "factory " + type);
            check(p.supportsToolCalling() == !"local".equals(type),
                    "supportsToolCalling " + type);
        }
        check(ProviderConfig.defaultBaseUrl("openai").startsWith("https://"),
                "openai default base url");
        check("gemini-3.5-flash-lite".equals(ProviderConfig.defaultModel("gemini")),
                "gemini default model");
        check("claude-sonnet-5-5".equals(ProviderConfig.defaultModel("anthropic")),
                "anthropic default model");
        check("@cf/zai-org/glm-4.7-flash".equals(ProviderConfig.defaultModel("cloudflare")),
                "cloudflare default model");
        String localMsg = ProviderFactory.create(
                ProviderConfig.withDefaults("local")).testConnection();
        check(localMsg.contains("Local"), "local testConnection message");
        boolean threw = false;
        try {
            ProviderFactory.create(new ProviderConfig("nope", "", "", ""));
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check(threw, "factory rejects unknown type");
    }

    @Test
    public void testGeminiThoughtSignatureAndId() throws Exception {
        String json = "{\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"role\":\"model\",\"parts\":["
                + "{\"functionCall\":{\"id\":\"call-42\",\"name\":\"read_file\","
                + "\"args\":{\"path\":\"C.java\"}},\"thoughtSignature\":\"SIG123\"}]}},"
                + "\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":5,"
                + "\"thoughtsTokenCount\":7}}";
        ChatResponse r = GeminiProvider.parseResponseJson(new JSONObject(json));
        check("call-42".equals(r.toolCalls.get(0).providerCallId), "gemini functionCall.id kept");
        check("SIG123".equals(r.toolCalls.get(0).thoughtSignature), "gemini thoughtSignature kept");
        check(r.outputTokens == 12, "gemini thoughts tokens counted");

        // Rebuild: signature + id echoed; two tool results merge into one
        // user content; following screenshot folds into the same turn.
        ChatRequest req = new ChatRequest();
        req.messages.add(ChatMessage.assistant("", r.toolCalls));
        ChatMessage t1 = ChatMessage.toolResult(r.toolCalls.get(0).id, "contents");
        t1.toolName = "read_file";
        t1.toolProviderId = "call-42";
        req.messages.add(t1);
        ChatMessage t2 = ChatMessage.toolResult("fc_list_files_1", "listing");
        t2.toolName = "list_files";
        req.messages.add(t2);
        req.messages.add(ChatMessage.userWithImage("screenshot", "aGVsbG8="));
        JSONArray contents = GeminiProvider.buildRequestJson(req).optJSONArray("contents");
        check(contents.length() == 2, "gemini tool results+screenshot merged, got "
                + contents.length());
        JSONObject part0 = contents.optJSONObject(0).optJSONArray("parts").optJSONObject(0);
        check("SIG123".equals(part0.optString("thoughtSignature")), "gemini signature re-emitted");
        check("call-42".equals(part0.optJSONObject("functionCall").optString("id")),
                "gemini functionCall.id re-emitted");
        JSONArray merged = contents.optJSONObject(1).optJSONArray("parts");
        check(merged.length() == 4, "gemini merged parts (2 fnResponse+image+text), got "
                + merged.length());
        JSONObject fr = merged.optJSONObject(0).optJSONObject("functionResponse");
        check("read_file".equals(fr.optString("name")) && "call-42".equals(fr.optString("id")),
                "gemini functionResponse name+id");
    }

    @Test
    public void testMaxCompletionTokens() throws Exception {
        ChatRequest req = sampleRequest();
        JSONObject openai = OpenAiCompatibleProvider.buildRequestJson(req, "gpt-4o-mini", "openai");
        check(openai.has("max_completion_tokens") && !openai.has("max_tokens"),
                "openai uses max_completion_tokens");
        JSONObject orReasoning = OpenAiCompatibleProvider.buildRequestJson(
                req, "openai/o3-mini", "openrouter");
        check(orReasoning.has("max_completion_tokens"), "openrouter openai reasoning");
        JSONObject orPlain = OpenAiCompatibleProvider.buildRequestJson(
                req, "openai/gpt-4o-mini", "openrouter");
        check(orPlain.has("max_tokens") && !orPlain.has("max_completion_tokens"),
                "openrouter openai non-reasoning keeps max_tokens");
        JSONObject cf = OpenAiCompatibleProvider.buildRequestJson(
                req, "@cf/zai-org/glm-4.7-flash", "cloudflare");
        check(cf.has("max_tokens"), "cloudflare keeps max_tokens");
        JSONObject custom = OpenAiCompatibleProvider.buildRequestJson(req, "m", "custom");
        check(custom.has("max_tokens"), "custom keeps max_tokens");
    }

    @Test
    public void testBaseUrlNormalizer() {
        check("https://api.openai.com/v1".equals(
                HttpUtil.normalizeBaseUrl("openai", " https://api.openai.com/ ")),
                "normalize openai bare host");
        check("https://api.openai.com/v1".equals(HttpUtil.normalizeBaseUrl(
                "openai", "https://api.openai.com/v1/chat/completions")),
                "normalize strips /chat/completions");
        check("https://api.anthropic.com/v1".equals(HttpUtil.normalizeBaseUrl(
                "anthropic", "https://api.anthropic.com/v1/messages")),
                "normalize strips /messages");
        check("https://generativelanguage.googleapis.com/v1beta".equals(
                HttpUtil.normalizeBaseUrl("gemini",
                        "https://generativelanguage.googleapis.com")),
                "normalize gemini appends v1beta");
        check("https://generativelanguage.googleapis.com/v1beta".equals(
                HttpUtil.normalizeBaseUrl("gemini",
                        "https://generativelanguage.googleapis.com/v1beta/models")),
                "normalize gemini strips /models");
        check("https://example.com/my/path".equals(HttpUtil.normalizeBaseUrl(
                "custom", "https://example.com/my/path/")),
                "normalize custom keeps arbitrary path");
        check("https://openrouter.ai/api/v1".equals(HttpUtil.normalizeBaseUrl(
                "openrouter", "https://openrouter.ai/api")),
                "normalize openrouter appends v1");
    }

    @Test
    public void testFinishReasonsAndEmpty() throws Exception {
        ChatResponse trunc = OpenAiCompatibleProvider.parseResponseJson(new JSONObject(
                "{\"choices\":[{\"finish_reason\":\"length\",\"message\":{\"content\":\"part\"}}]}"));
        check(trunc.isTruncated(), "openai length is truncated");
        ChatResponse ant = AnthropicProvider.parseResponseJson(new JSONObject(
                "{\"type\":\"message\",\"stop_reason\":\"max_tokens\",\"content\":["
                + "{\"type\":\"thinking\",\"thinking\":\"hmm\",\"signature\":\"S\"},"
                + "{\"type\":\"text\",\"text\":\"hi\"}],"
                + "\"usage\":{\"input_tokens\":10,\"cache_read_input_tokens\":5,"
                + "\"cache_creation_input_tokens\":2,\"output_tokens\":3}}"));
        check(ant.isTruncated() && ant.inputTokens == 17, "anthropic stop+cache tokens");
        check(ant.rawContentJson != null && ant.rawContentJson.contains("thinking"),
                "anthropic thinking preserved verbatim");
        // Replay verbatim in next request.
        ChatRequest req = new ChatRequest();
        ChatMessage assistant = ChatMessage.assistant("hi", ant.toolCalls);
        assistant.rawContentJson = ant.rawContentJson;
        req.messages.add(assistant);
        JSONArray msgs = AnthropicProvider.buildRequestJson(req, "m").optJSONArray("messages");
        check("thinking".equals(msgs.optJSONObject(0).optJSONArray("content")
                .optJSONObject(0).optString("type")), "anthropic thinking replayed");
        boolean threw = false;
        try {
            AnthropicProvider.parseResponseJson(new JSONObject(
                    "{\"type\":\"message\",\"stop_reason\":\"end_turn\",\"content\":[]}"));
        } catch (Exception expected) {
            threw = true;
        }
        check(threw, "anthropic empty content throws");
        threw = false;
        try {
            GeminiProvider.parseResponseJson(new JSONObject(
                    "{\"candidates\":[{\"finishReason\":\"SAFETY\",\"content\":{\"parts\":[]}}]}"));
        } catch (Exception expected) {
            threw = true;
        }
        check(threw, "gemini SAFETY throws");
        ChatResponse gemTrunc = GeminiProvider.parseResponseJson(new JSONObject(
                "{\"candidates\":[{\"finishReason\":\"MAX_TOKENS\",\"content\":"
                + "{\"parts\":[{\"text\":\"part\"}]}}]}"));
        check(gemTrunc.isTruncated(), "gemini MAX_TOKENS truncated, not thrown");
    }

    private static void check(boolean condition, String name) {
        if (!condition) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
    }
}
