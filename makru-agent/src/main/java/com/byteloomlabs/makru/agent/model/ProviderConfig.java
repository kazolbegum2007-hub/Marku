package com.byteloomlabs.makru.agent.model;

/**
 * User-configured provider settings. apiKey is supplied by the user at
 * runtime (settings storage owned by another layer); never hardcode a key.
 *
 * type is one of: "openai", "openrouter", "cloudflare", "custom",
 * "anthropic", "gemini", "local".
 * baseUrl may be null/empty to use defaultBaseUrl(type). For Cloudflare the
 * default contains an {account_id} placeholder the user must replace.
 */
public class ProviderConfig {
    public static final String[] TYPES = new String[]{
            "openai", "openrouter", "cloudflare", "custom",
            "anthropic", "gemini", "local"
    };

    public String type;
    public String baseUrl;
    public String apiKey;
    public String model;

    public ProviderConfig() {
    }

    public ProviderConfig(String type, String baseUrl, String apiKey, String model) {
        this.type = type;
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.model = model;
    }

    /** Config pre-filled with the defaults for a type; apiKey left empty. */
    public static ProviderConfig withDefaults(String type) {
        return new ProviderConfig(type, defaultBaseUrl(type), "", defaultModel(type));
    }

    public static String defaultBaseUrl(String type) {
        String t = normalize(type);
        if ("openai".equals(t)) {
            return "https://api.openai.com/v1";
        }
        if ("openrouter".equals(t)) {
            return "https://openrouter.ai/api/v1";
        }
        if ("cloudflare".equals(t)) {
            // Workers AI OpenAI-compatible endpoint; user replaces {account_id}.
            return "https://api.cloudflare.com/client/v4/accounts/{account_id}/ai/v1";
        }
        if ("anthropic".equals(t)) {
            return "https://api.anthropic.com/v1";
        }
        if ("gemini".equals(t)) {
            return "https://generativelanguage.googleapis.com/v1beta";
        }
        // "custom" and "local" have no sensible default endpoint.
        return "";
    }

    public static String defaultModel(String type) {
        String t = normalize(type);
        if ("openai".equals(t)) {
            return "gpt-4o-mini";
        }
        if ("openrouter".equals(t)) {
            return "openai/gpt-4o-mini";
        }
        if ("cloudflare".equals(t)) {
            return "@cf/zai-org/glm-4.7-flash";
        }
        if ("anthropic".equals(t)) {
            return "claude-sonnet-5-5";
        }
        if ("gemini".equals(t)) {
            return "gemini-3.5-flash-lite";
        }
        return "";
    }

    public static String displayName(String type) {
        String t = normalize(type);
        if ("openai".equals(t)) {
            return "OpenAI";
        }
        if ("openrouter".equals(t)) {
            return "OpenRouter";
        }
        if ("cloudflare".equals(t)) {
            return "Cloudflare Workers AI";
        }
        if ("custom".equals(t)) {
            return "Custom (OpenAI-compatible)";
        }
        if ("anthropic".equals(t)) {
            return "Anthropic Claude";
        }
        if ("gemini".equals(t)) {
            return "Google Gemini";
        }
        if ("local".equals(t)) {
            return "Local (on-device)";
        }
        return type == null ? "" : type;
    }

    static String normalize(String type) {
        return type == null ? "" : type.trim().toLowerCase(java.util.Locale.US);
    }
}
