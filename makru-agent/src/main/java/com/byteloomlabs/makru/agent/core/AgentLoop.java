package com.byteloomlabs.makru.agent.core;

import com.byteloomlabs.makru.agent.model.ChatMessage;
import com.byteloomlabs.makru.agent.model.ChatRequest;
import com.byteloomlabs.makru.agent.model.ChatResponse;
import com.byteloomlabs.makru.agent.model.ToolCall;
import com.byteloomlabs.makru.agent.model.ToolDef;
import com.byteloomlabs.makru.agent.provider.AiProvider;
import com.byteloomlabs.makru.agent.tools.ProjectTools;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Plan-first tool-calling loop for the Makru agent. Pure Java; the UI only
 * supplies an {@link AiProvider}, {@link ProjectTools} and a {@link Listener}.
 *
 * <p>Flow of {@link #run(String)}:
 * <ol>
 *   <li>If the provider/model cannot do tool calling: one plain chat answer,
 *       clearly labelled, no file is touched.</li>
 *   <li>Otherwise: first request WITHOUT tools asks for a short plan;
 *       {@link Listener#approvePlan(String)} gates execution. Denied = stop.</li>
 *   <li>Then up to {@value #MAX_TOOL_ROUNDS} tool rounds: model calls tools,
 *       results go back as tool messages. Failed {@code run_build} calls are
 *       counted; after {@value #MAX_FAILED_BUILDS} failed builds the loop stops
 *       and reports instead of burning more tokens. Token usage
 *       (input+output, as reported by the provider) is accumulated and the loop
 *       stops when it exceeds the constructor's cost limit (if &gt; 0).</li>
 * </ol>
 *
 * <p>One run at a time process-wide (static guard, so a second Activity
 * instance cannot start a concurrent run). {@code run} blocks (network +
 * builds), so call it off the UI thread. {@link #cancel()} aborts between
 * rounds/tools and disconnects the in-flight provider request.
 */
public class AgentLoop {

    public interface Listener {
        /** UI log hook. Types: plan, info, tool, tool_result, build, error, usage, final. */
        void onEvent(String type, String text);

        /**
         * Shows the plan to the user and blocks until they decide.
         * Return true to execute, false to abort before any file is touched.
         */
        boolean approvePlan(String planText);
    }

    static final int MAX_TOOL_ROUNDS = 40;
    static final int MAX_FAILED_BUILDS = 5;
    static final int MAX_CALLS_PER_ROUND = 10;
    private static final java.util.concurrent.atomic.AtomicBoolean RUNNING =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final int PLAN_MAX_TOKENS = 2048;
    private static final int ROUND_MAX_TOKENS = 8192;

    /** Internal marker: screenshot tool execution returns this, loop swaps in the image. */
    static final String SCREENSHOT_MARKER = "__MAKRU_SCREENSHOT__";

    private final AiProvider provider;
    private final ProjectTools tools;
    private final String model;
    private final long costLimitTokens;
    private final Listener listener;

    private ScreenshotSource screenshotSource;
    private long totalTokens;
    private int failedBuilds;
    private volatile boolean cancelled;
    private boolean checkpointSucceeded;
    private boolean usageEstimateWarned;
    private long runStartedMillis;

    /**
     * @param costLimitTokens stop after this many total (input+output) tokens;
     *                        0 or negative means no limit
     * @param listener required: it is the plan-approval gate, so a null
     *                 listener throws instead of silently auto-approving
     */
    public AgentLoop(AiProvider provider, ProjectTools tools, String model,
                     long costLimitTokens, Listener listener) {
        if (provider == null) throw new IllegalArgumentException("provider == null");
        if (tools == null) throw new IllegalArgumentException("tools == null");
        if (listener == null) throw new IllegalArgumentException(
                "listener == null (plan approval gate is required)");
        this.provider = provider;
        this.tools = tools;
        this.model = model;
        this.costLimitTokens = costLimitTokens;
        this.listener = listener;
    }

    /** Optional: enables the screenshot_preview tool. See {@link ScreenshotSource}. */
    public void setScreenshotSource(ScreenshotSource screenshotSource) {
        this.screenshotSource = screenshotSource;
    }

    public long getTotalTokens() {
        return totalTokens;
    }

    public int getFailedBuilds() {
        return failedBuilds;
    }

    public boolean isCancelled() {
        return cancelled;
    }

    /** Aborts the run: checked per round/tool, disconnects HTTP, kills build. */
    public void cancel() {
        cancelled = true;
        try {
            provider.cancel();
        } catch (Exception ignored) {
        }
        tools.cancelCurrentProcess();
    }

    private String cancelledReport(String lastText) {
        String report = "Cancelled by user; stopped."
                + (lastText == null || lastText.isEmpty()
                        ? "" : "\n\nLast model message:\n" + lastText);
        event("error", report);
        return report + usageSuffix();
    }

    public String run(String userInstruction) throws Exception {
        if (!RUNNING.compareAndSet(false, true)) {
            return "ERROR: another Makru agent run is already in progress;"
                    + " wait for it or stop it first.";
        }
        try {
            return runInternal(userInstruction);
        } catch (Exception e) {
            if (cancelled) {
                return cancelledReport("");
            }
            throw e;
        } finally {
            RUNNING.set(false);
        }
    }

    private String runInternal(String userInstruction) throws Exception {
        totalTokens = 0;
        failedBuilds = 0;
        cancelled = false;
        checkpointSucceeded = false;
        usageEstimateWarned = false;
        runStartedMillis = System.currentTimeMillis();
        String instruction = userInstruction == null ? "" : userInstruction.trim();
        if (instruction.isEmpty()) return "ERROR: empty instruction";

        List<ChatMessage> messages = new ArrayList<>();
        messages.add(new ChatMessage("system", systemPrompt()));
        messages.add(new ChatMessage("user", instruction));

        if (!provider.supportsToolCalling()) {
            return runWithoutTools(messages);
        }

        // ---- 1. Plan (no tools), gated by user approval ----
        List<ChatMessage> planMessages = new ArrayList<>(messages);
        String memory = safeReadMemory();
        if (memory != null) {
            planMessages.add(new ChatMessage("user",
                    "Project memory from earlier sessions:\n" + memory));
        }
        planMessages.add(new ChatMessage("user",
                "First reply with ONLY a short plan (numbered steps, files you will touch, "
                        + "how you will verify). No code yet, do not call tools. "
                        + "Write the plan in the same language as my instruction "
                        + "(Bengali instruction = Bengali plan is fine)."));
        ChatResponse planResponse = chat(planMessages, Collections.emptyList(), PLAN_MAX_TOKENS);
        if (cancelled) return cancelledReport("");
        if (planResponse.isTruncated()) {
            String report = "Stopped: the plan reply was truncated (finish reason "
                    + planResponse.finishReason + "); nothing was executed.";
            event("error", report);
            return report + usageSuffix();
        }
        String plan = planResponse.text == null ? "" : planResponse.text.trim();
        if (plan.isEmpty()) plan = "(model returned an empty plan)";
        event("plan", plan);

        if (!listener.approvePlan(plan)) {
            event("info", "Plan denied by user; nothing was changed.");
            return "Plan was not approved, so nothing was changed.\n\nPlan was:\n" + plan;
        }
        if (cancelled) return cancelledReport(plan);
        if (overCostLimit()) return costLimitReport(plan);

        // ---- 2. Tool rounds ----
        messages.add(new ChatMessage("assistant", plan));
        messages.add(new ChatMessage("user",
                "Plan approved. Execute it now using the tools. "
                        + "Start with git_checkpoint, read files before writing them, "
                        + "run_build after edits and fix any errors, "
                        + "and finish with update_memory plus a short summary."));

        List<ToolDef> defs = toolDefinitions();
        String lastText = "";
        String lastBuildOutput = "";

        for (int round = 1; round <= MAX_TOOL_ROUNDS; round++) {
            if (cancelled) return cancelledReport(lastText);
            ChatResponse response = chat(messages, defs, ROUND_MAX_TOKENS);
            if (cancelled) return cancelledReport(lastText);
            if (response.isTruncated()) {
                String report = "Stopped: model reply was truncated (finish reason "
                        + response.finishReason + "); its tool calls were NOT"
                        + " executed because they may be incomplete."
                        + (response.text == null || response.text.trim().isEmpty()
                                ? "" : "\n\nPartial reply:\n" + response.text.trim());
                event("error", report);
                return report + usageSuffix();
            }
            if (response.text != null && !response.text.trim().isEmpty()) {
                lastText = response.text.trim();
                event("info", lastText);
            }
            List<ToolCall> calls = response.toolCalls == null
                    ? Collections.emptyList() : response.toolCalls;

            if (calls.isEmpty()) {
                String summary = lastText.isEmpty()
                        ? "(model finished without a summary)" : lastText;
                event("final", summary);
                return summary + usageSuffix();
            }

            ChatMessage assistant = new ChatMessage("assistant",
                    response.text == null ? "" : response.text);
            assistant.toolCalls = new ArrayList<>(calls);
            assistant.rawContentJson = response.rawContentJson;
            messages.add(assistant);

            String pendingScreenshotBase64 = null;
            int callIndex = 0;
            for (ToolCall call : calls) {
                callIndex++;
                String result;
                String skipReason = null;
                if (callIndex > MAX_CALLS_PER_ROUND) {
                    skipReason = "batch cap of " + MAX_CALLS_PER_ROUND
                            + " tool calls per round exceeded";
                } else if (cancelled) {
                    skipReason = "cancelled by user";
                } else if (failedBuilds >= MAX_FAILED_BUILDS) {
                    skipReason = "failed-build limit (" + MAX_FAILED_BUILDS
                            + ") already reached";
                } else if (overCostLimit()) {
                    skipReason = "token cost limit already exceeded";
                }
                if (skipReason != null) {
                    result = "ERROR: tool call skipped (" + skipReason + ")";
                    event("error", call.name + ": " + result);
                } else {
                    try {
                        event("tool", call.name + " " + truncate(call.argumentsJson, 300));
                        result = executeTool(call);
                    } catch (Exception e) {
                        result = "ERROR: " + e.getMessage();
                        event("error", call.name + ": " + e.getMessage());
                    }
                }

                if (SCREENSHOT_MARKER.equals(result)) {
                    // Swap the marker for a real capture; image rides the next user message.
                    try {
                        pendingScreenshotBase64 = screenshotSource.captureBase64Png();
                        if (pendingScreenshotBase64 == null
                                || pendingScreenshotBase64.trim().isEmpty()) {
                            pendingScreenshotBase64 = null;
                            result = "ERROR: no preview screenshot exists yet - take one"
                                    + " with the Screenshot button in Makru Live Preview,"
                                    + " then call screenshot_preview again.";
                        } else {
                            long capturedAt = screenshotSource.lastCaptureMillis();
                            if (capturedAt > 0) {
                                long ageSeconds = Math.max(0,
                                        (System.currentTimeMillis() - capturedAt) / 1000);
                                result = "Screenshot of the live preview captured at "
                                        + new java.util.Date(capturedAt)
                                        + " (" + ageSeconds + "s old); the image is"
                                        + " attached to the next message."
                                        + (capturedAt < runStartedMillis
                                                ? " WARNING: this screenshot predates the"
                                                        + " current run and may be stale."
                                                : "");
                            } else {
                                result = "Screenshot of the live preview captured; "
                                        + "the image is attached to the next message.";
                            }
                        }
                    } catch (Exception e) {
                        result = "ERROR: screenshot failed: " + e.getMessage();
                    }
                }

                if ("run_build".equals(call.name) && skipReason == null) {
                    lastBuildOutput = result;
                    if (isBuildFailure(result)) {
                        failedBuilds++;
                        event("build", "Build failed (" + failedBuilds + "/"
                                + MAX_FAILED_BUILDS + " allowed failures)");
                    } else {
                        event("build", "Build succeeded");
                    }
                }
                if ("git_checkpoint".equals(call.name) && skipReason == null
                        && result != null && !result.startsWith("ERROR")) {
                    checkpointSucceeded = true;
                }

                event("tool_result", call.name + " -> " + truncate(result, 500));
                ChatMessage toolMessage = new ChatMessage("tool", result);
                toolMessage.toolCallId = call.id;
                toolMessage.toolName = call.name;
                toolMessage.toolProviderId = call.providerCallId;
                messages.add(toolMessage);
            }
            if (cancelled) return cancelledReport(lastText);

            if (pendingScreenshotBase64 != null) {
                ChatMessage imageMessage = new ChatMessage("user",
                        "Here is the current live-preview screenshot. "
                                + "Check the layout against the instruction and continue.");
                imageMessage.imageBase64Png = pendingScreenshotBase64;
                messages.add(imageMessage);
            }

            if (failedBuilds >= MAX_FAILED_BUILDS) {
                String report = "Stopped: build failed " + failedBuilds
                        + " times (limit " + MAX_FAILED_BUILDS + "). "
                        + "Fix the remaining error manually or give a new instruction; "
                        + "git_undo can restore the checkpoint.\n\nLast build output:\n"
                        + truncate(lastBuildOutput, 4000);
                event("error", report);
                return report + usageSuffix();
            }
            if (overCostLimit()) return costLimitReport(lastText);
        }

        String report = "Stopped: reached the maximum of " + MAX_TOOL_ROUNDS
                + " tool rounds without finishing."
                + (lastText.isEmpty() ? "" : "\n\nLast model message:\n" + lastText);
        event("error", report);
        return report + usageSuffix();
    }

    // -------------------------------------------------------------- internals

    private String runWithoutTools(List<ChatMessage> messages) throws Exception {
        event("info", "Provider/model does not support tool calling; answering in chat only.");
        ChatResponse response = chat(messages, Collections.emptyList(), ROUND_MAX_TOKENS);
        if (cancelled) return cancelledReport("");
        String text = response.text == null ? "" : response.text.trim();
        if (response.isTruncated()) {
            text = text + "\n\n[reply truncated: finish reason "
                    + response.finishReason + "]";
        }
        String note = "[Note: this provider/model does not support tool calling, "
                + "so the agent could not read or edit project files or run a build. "
                + "Pick a tool-calling model to let it work on the project.]\n\n";
        event("final", text);
        return note + text + usageSuffix();
    }

    private ChatResponse chat(List<ChatMessage> messages, List<ToolDef> defs, int maxTokens)
            throws Exception {
        // Worker A's ChatRequest is (model, messages, tools) + a maxTokens field.
        ChatRequest request = new ChatRequest(model, new ArrayList<>(messages), defs);
        request.maxTokens = maxTokens;
        if (cancelled) throw new IllegalStateException("cancelled by user");
        ChatResponse response = provider.chat(request);
        if (response == null) throw new IllegalStateException("provider returned null response");
        long reported = Math.max(0, response.inputTokens)
                + Math.max(0, response.outputTokens);
        if (reported == 0) {
            long chars = response.text == null ? 0 : response.text.length();
            for (ChatMessage m : messages) {
                chars += m.content == null ? 0 : m.content.length();
            }
            if (response.toolCalls != null) {
                for (ToolCall tc : response.toolCalls) {
                    chars += tc.argumentsJson == null ? 0 : tc.argumentsJson.length();
                }
            }
            reported = Math.max(1, chars / 4);
            if (!usageEstimateWarned) {
                usageEstimateWarned = true;
                event("usage", "provider reported no token usage; estimating"
                        + " tokens as chars/4 for the cost limit");
            }
        }
        totalTokens += reported;
        event("usage", "tokens so far: " + totalTokens
                + (costLimitTokens > 0 ? " / limit " + costLimitTokens : ""));
        return response;
    }

    private List<ToolDef> toolDefinitions() {
        List<ToolDef> defs = new ArrayList<>(tools.definitions());
        if (screenshotSource != null) {
            defs.add(new ToolDef("screenshot_preview",
                    "Capture a screenshot of the Makru live preview (PreviewScreen) and look at it. "
                            + "Use after UI edits to check the layout visually.",
                    "{\"type\":\"object\",\"properties\":{},\"required\":[]}"));
        }
        return defs;
    }

    private String executeTool(ToolCall call) throws Exception {
        if (("write_file".equals(call.name) || "git_undo".equals(call.name))
                && !checkpointSucceeded) {
            return "ERROR: " + call.name + " refused - no successful"
                    + " git_checkpoint yet in this run. Call git_checkpoint first.";
        }
        if ("screenshot_preview".equals(call.name)) {
            if (screenshotSource == null) {
                return "ERROR: screenshot_preview is not available (no preview attached)";
            }
            return SCREENSHOT_MARKER;
        }
        return tools.execute(call.name, call.argumentsJson);
    }

    /** run_build results start with "exit_code: N" (see ProjectTools). */
    private static boolean isBuildFailure(String result) {
        if (result == null) return true;
        String firstLine = result.split("\n", 2)[0].trim();
        if (!firstLine.startsWith("exit_code:")) return result.startsWith("ERROR");
        try {
            return Integer.parseInt(firstLine.substring("exit_code:".length()).trim()) != 0;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    private String safeReadMemory() {
        try {
            String memory = tools.execute("read_memory", "{}");
            if (memory == null || memory.startsWith("(no project memory")) return null;
            return memory.length() <= 4000 ? memory
                    : "... [older memory omitted]\n"
                            + memory.substring(memory.length() - 4000);
        } catch (Exception e) {
            return null;
        }
    }

    private boolean overCostLimit() {
        return costLimitTokens > 0 && totalTokens > costLimitTokens;
    }

    private String costLimitReport(String lastText) {
        String report = "Stopped: token usage " + totalTokens
                + " exceeded the limit of " + costLimitTokens + " tokens."
                + (lastText == null || lastText.isEmpty()
                        ? "" : "\n\nLast model message:\n" + lastText);
        event("error", report);
        return report;
    }

    private String usageSuffix() {
        return "\n\n[tokens used: " + totalTokens
                + (costLimitTokens > 0 ? " / limit " + costLimitTokens : "")
                + ", failed builds: " + failedBuilds + "]";
    }

    private void event(String type, String text) {
        listener.onEvent(type, text == null ? "" : text);
    }

    private static String truncate(String text, int maxChars) {
        if (text == null) return "";
        return text.length() <= maxChars ? text : text.substring(0, maxChars) + "...";
    }

    private String systemPrompt() {
        return "You are the Makru coding agent inside an Android IDE on the user's phone. "
                + "You work on ONE Android project through tools; you cannot see files unless "
                + "you call list_files/read_file/search_files.\n"
                + "Language: reply in the user's language. Bengali (Bangla) instructions are "
                + "normal; answer in Bengali then, keeping code and file paths in English.\n"
                + "Workflow: plan first (the user approves the plan before you edit), then "
                + "git_checkpoint before edits, read before write, small complete-file writes "
                + "with write_file, run_build after edits, read the build errors and fix them, "
                + "git_diff to review, update_memory at the end with what changed and any gotchas. "
                + "If a change goes wrong, git_undo restores the checkpoint.\n"
                + "Live preview note: Makru's preview renders a PreviewScreen (a virtual, "
                + "click-able frame) - it is NOT a full running Activity, so do not rely on "
                + "Activity lifecycle, intents, or system services behaving as on a real launch. "
                + "If screenshot_preview is available, use it after UI edits to check layout.\n"
                + "Limits: paths must stay inside the project; write_file caps at 512KB and "
                + "read_file returns at most 64KB. Builds are slow on a phone - batch your edits "
                + "before run_build instead of building after every small change.\n"
                + "Be honest: if a tool fails or you are unsure, say so plainly instead of "
                + "claiming success. Never invent file contents you have not read.";
    }
}
