package com.byteloomlabs.makru.agent.provider;

import com.byteloomlabs.makru.agent.model.ProviderConfig;

import java.util.Locale;

/** Creates the AiProvider implementation for a ProviderConfig.type. */
public class ProviderFactory {
    private ProviderFactory() {
    }

    public static AiProvider create(ProviderConfig cfg) {
        if (cfg == null) {
            throw new IllegalArgumentException("ProviderConfig is null");
        }
        String type = cfg.type == null ? "" : cfg.type.trim().toLowerCase(Locale.US);
        if ("openai".equals(type) || "openrouter".equals(type)
                || "cloudflare".equals(type) || "custom".equals(type)) {
            return new OpenAiCompatibleProvider(cfg);
        }
        if ("anthropic".equals(type)) {
            return new AnthropicProvider(cfg);
        }
        if ("gemini".equals(type)) {
            return new GeminiProvider(cfg);
        }
        if ("local".equals(type)) {
            return new LocalProvider(cfg);
        }
        throw new IllegalArgumentException("Unknown provider type: " + cfg.type
                + " (expected one of openai, openrouter, cloudflare, custom,"
                + " anthropic, gemini, local)");
    }
}
