package com.byteloomlabs.makru.agent.provider;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Minimal HttpURLConnection helper shared by all providers.
 * Connect timeout 60s, read timeout 180s (model replies can be slow).
 * HTTP error statuses are returned, not thrown, so callers can decide
 * (e.g. fall back when /models is not implemented). 429/5xx are retried
 * up to 3 attempts total with backoff (Retry-After honoured, capped).
 * Response bodies are capped at 8MB so a broken endpoint cannot OOM us.
 */
final class HttpUtil {
    private HttpUtil() {
    }

    static final class Result {
        final int status;
        final String body;

        Result(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }

        boolean isOk() {
            return status >= 200 && status < 300;
        }
    }

    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_BODY_BYTES = 8 * 1024 * 1024;
    private static volatile HttpURLConnection activeConnection;
    private static volatile boolean abortRequested;

    /** Disconnects the in-flight request, if any (Stop button). */
    static void disconnectActive() {
        abortRequested = true;
        HttpURLConnection conn = activeConnection;
        if (conn != null) {
            conn.disconnect();
        }
    }

    static Result get(String url, Map<String, String> headers) throws IOException {
        return request("GET", url, headers, null);
    }

    static Result postJson(String url, Map<String, String> headers, JSONObject body)
            throws IOException {
        return request("POST", url, headers, body == null ? "{}" : body.toString());
    }

    private static Result request(String method, String url,
                                  Map<String, String> headers, String body)
            throws IOException {
        abortRequested = false;
        IOException lastError = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                activeConnection = conn;
                conn.setConnectTimeout(60000);
                conn.setReadTimeout(180000);
                conn.setRequestMethod(method);
                conn.setRequestProperty("Accept", "application/json");
                if (headers != null) {
                    for (Map.Entry<String, String> e : headers.entrySet()) {
                        if (e.getValue() != null) {
                            conn.setRequestProperty(e.getKey(), e.getValue());
                        }
                    }
                }
                if (body != null) {
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setFixedLengthStreamingMode(bytes.length);
                    OutputStream os = conn.getOutputStream();
                    try {
                        os.write(bytes);
                    } finally {
                        os.close();
                    }
                }
                int status = conn.getResponseCode();
                InputStream is = (status >= 200 && status < 300)
                        ? conn.getInputStream() : conn.getErrorStream();
                String text = is == null ? "" : readAll(is);
                boolean retryable = (status == 429 || status >= 500) && !abortRequested;
                if (!retryable || attempt == MAX_ATTEMPTS) {
                    return new Result(status, text);
                }
                sleepBeforeRetry(attempt, conn.getHeaderField("Retry-After"));
            } catch (IOException e) {
                // Includes disconnectActive() aborts; do not retry those
                // blindly more than the bounded attempts.
                lastError = e;
                if (abortRequested) {
                    throw new IOException("cancelled by user", e);
                }
                if (attempt == MAX_ATTEMPTS) {
                    throw e;
                }
                sleepBeforeRetry(attempt, null);
            } finally {
                if (activeConnection == conn) {
                    activeConnection = null;
                }
                if (conn != null) {
                    conn.disconnect();
                }
            }
        }
        throw lastError == null ? new IOException("request failed") : lastError;
    }

    private static void sleepBeforeRetry(int attempt, String retryAfter)
            throws IOException {
        long delayMs = attempt * 1000L;
        if (retryAfter != null) {
            try {
                long seconds = Long.parseLong(retryAfter.trim());
                if (seconds > 0) {
                    delayMs = Math.min(seconds * 1000L, 30000L);
                }
            } catch (NumberFormatException ignored) {
                // HTTP-date form: fall back to plain backoff.
            }
        }
        try {
            Thread.sleep(delayMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while retrying", e);
        }
    }

    private static String readAll(InputStream is) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) {
                if (out.size() + n > MAX_BODY_BYTES) {
                    throw new IOException("response body larger than "
                            + (MAX_BODY_BYTES / (1024 * 1024)) + "MB; refusing");
                }
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            is.close();
        }
    }

    /** Throws with HTTP status + body excerpt unless the result is 2xx. */
    static void checkOk(Result r, String label, String secret) throws Exception {
        if (!r.isOk()) {
            throw new Exception(label + " HTTP " + r.status + ": " + excerpt(r.body, secret));
        }
    }

    /** Body excerpt for error messages: secret redacted, max 500 chars. */
    static String excerpt(String body, String secret) {
        if (body == null) {
            return "";
        }
        String s = body;
        if (secret != null && secret.trim().length() >= 4) {
            s = s.replace(secret, "***").replace(secret.trim(), "***");
        }
        s = s.trim();
        if (s.length() > 500) {
            s = s.substring(0, 500) + "...";
        }
        return s;
    }

    static JSONObject parseJsonObject(String body, String label, String secret)
            throws Exception {
        try {
            return new JSONObject(body == null || body.trim().isEmpty() ? "{}" : body);
        } catch (JSONException e) {
            throw new Exception(label + " invalid JSON response: " + excerpt(body, secret));
        }
    }

    /**
     * Parses a tool parameters JSON Schema string. Falls back to an empty
     * object schema when the string is missing or invalid, and fills in
     * type/properties when absent (some providers reject schemas without
     * them).
     */
    static JSONObject parseSchema(String parametersJson) {
        try {
            JSONObject schema = (parametersJson == null || parametersJson.trim().isEmpty())
                    ? new JSONObject() : new JSONObject(parametersJson);
            if (!schema.has("type")) {
                schema.put("type", "object");
            }
            if ("object".equals(schema.optString("type")) && !schema.has("properties")) {
                schema.put("properties", new JSONObject());
            }
            return schema;
        } catch (Exception e) {
            try {
                JSONObject fallback = new JSONObject();
                fallback.put("type", "object");
                fallback.put("properties", new JSONObject());
                return fallback;
            } catch (JSONException impossible) {
                return new JSONObject();
            }
        }
    }

    static String stripTrailingSlash(String s) {
        if (s == null) {
            return "";
        }
        String out = s.trim();
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * Normalizes a user-typed base URL for a provider type: trims, strips
     * trailing slashes and a terminal endpoint suffix the user may have
     * pasted (/chat/completions, /messages, /models), then appends the
     * version segment for known provider types when missing (/v1, or
     * /v1beta for Gemini). Custom endpoints keep their arbitrary path:
     * only the known suffixes are stripped, nothing is appended.
     */
    static String normalizeBaseUrl(String type, String url) {
        String out = stripTrailingSlash(url == null ? "" : url);
        if (out.isEmpty()) {
            return out;
        }
        String[] suffixes = {"/chat/completions", "/messages", "/models"};
        boolean stripped = true;
        while (stripped) {
            stripped = false;
            for (String suffix : suffixes) {
                if (out.endsWith(suffix)) {
                    out = stripTrailingSlash(out.substring(0, out.length() - suffix.length()));
                    stripped = true;
                }
            }
        }
        String t = type == null ? "" : type.trim().toLowerCase(java.util.Locale.US);
        if ("gemini".equals(t)) {
            if (!out.endsWith("/v1beta") && !out.endsWith("/v1")) {
                out = out + "/v1beta";
            }
        } else if ("anthropic".equals(t) || "openai".equals(t)
                || "openrouter".equals(t) || "cloudflare".equals(t)) {
            if (!out.endsWith("/v1")) {
                out = out + "/v1";
            }
        }
        return out;
    }

    /** First non-empty of request model, config model, type default. */
    static String resolveModel(String requestModel, String configModel, String typeDefault) {
        if (!isEmpty(requestModel)) {
            return requestModel.trim();
        }
        if (!isEmpty(configModel)) {
            return configModel.trim();
        }
        return typeDefault == null ? "" : typeDefault;
    }
}
