package com.byteloomlabs.makru.agent.provider;

import com.byteloomlabs.makru.agent.model.ChatRequest;
import com.byteloomlabs.makru.agent.model.ChatResponse;
import com.byteloomlabs.makru.agent.model.ProviderConfig;

/**
 * Settings entry only: on-device model inference is not part of this build.
 * chat() always throws with an explanatory message so the UI can show it
 * instead of failing silently.
 */
public class LocalProvider implements AiProvider {
    static final String NOT_AVAILABLE_MESSAGE =
            "লোকাল মডেল এই বিল্ডে নেই — এখনো যোগ করা হয়নি। "
                    + "Settings থেকে OpenAI / Claude / Gemini / OpenRouter-এর মতো "
                    + "একটি ক্লাউড প্রোভাইডার বেছে API key দিন। "
                    + "(Local on-device model inference is not included in this build; "
                    + "please choose a cloud provider in Settings.)";

    @SuppressWarnings("unused")
    private final ProviderConfig cfg;

    public LocalProvider(ProviderConfig cfg) {
        this.cfg = cfg;
    }

    @Override
    public ChatResponse chat(ChatRequest req) throws Exception {
        throw new Exception(NOT_AVAILABLE_MESSAGE);
    }

    @Override
    public String testConnection() {
        return NOT_AVAILABLE_MESSAGE;
    }

    @Override
    public boolean supportsToolCalling() {
        return false;
    }
}
