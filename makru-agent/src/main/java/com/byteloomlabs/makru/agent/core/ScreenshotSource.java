package com.byteloomlabs.makru.agent.core;

/**
 * Hook for the {@code screenshot_preview} tool.
 *
 * <p>The UI layer (step 2 worker C / preview host) implements this, e.g. by rendering
 * the Makru live-preview {@code PreviewScreen} to a bitmap and PNG-encoding it.
 * This module stays pure Java: it only ever sees the base64 string.
 *
 * <p>Wiring: {@code agentLoop.setScreenshotSource(source)}. Only then does the loop
 * advertise the {@code screenshot_preview} tool to the model. When the model calls
 * it, the loop captures one image and attaches it to the next user message
 * ({@code ChatMessage.imageBase64Png}); providers that cannot send images should
 * ignore that field (worker A decides per provider).
 */
public interface ScreenshotSource {

    /** Returns a base64-encoded PNG of the current preview, no data: prefix,
     *  or null when no screenshot exists (the loop reports an ERROR then). */
    String captureBase64Png() throws Exception;

    /** When the returned screenshot was taken (epoch millis), 0 if unknown.
     *  Lets the loop warn when the image predates the current run. */
    default long lastCaptureMillis() {
        return 0L;
    }
}
