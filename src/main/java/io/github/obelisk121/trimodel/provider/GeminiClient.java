package io.github.obelisk121.trimodel.provider;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.obelisk121.trimodel.model.ChatMessage;
import io.github.obelisk121.trimodel.model.GeminiApiStyle;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.ModelRequest;
import io.github.obelisk121.trimodel.model.ModelResponse;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Google Gemini API client supporting both the modern Interactions API (/v1beta/interactions,
 * with steps[] and legacy outputs[] response support) and classic generateContent API.
 */
public final class GeminiClient implements ModelClient {
    public static final String INTERACTIONS_API_REVISION = "2026-05-20";
    public static final int MIN_THINKING_MAX_OUTPUT_TOKENS = 32_768;
    private static final int MAX_SYNCHRONOUS_OUTPUT_TOKENS = 65_536;
    private static final Gson GSON = new Gson();

    private final String baseUrl;
    private final String apiKey;
    private final String modelId;
    private final GeminiApiStyle apiStyle;
    private final boolean useBearerAuth;
    private final HttpTransport.PostFunction transport;

    public GeminiClient(String baseUrl, String apiKey, String modelId, GeminiApiStyle apiStyle) {
        this(baseUrl, apiKey, modelId, apiStyle, false, HttpTransport::postJson);
    }

    public GeminiClient(
            String baseUrl,
            String apiKey,
            String modelId,
            GeminiApiStyle apiStyle,
            HttpTransport.PostFunction transport
    ) {
        this(baseUrl, apiKey, modelId, apiStyle, false, transport);
    }

    public GeminiClient(
            String baseUrl,
            String apiKey,
            String modelId,
            GeminiApiStyle apiStyle,
            boolean useBearerAuth,
            HttpTransport.PostFunction transport
    ) {
        this.baseUrl = trimTrailingSlashes(baseUrl == null || baseUrl.isBlank()
                ? ModelProviderType.GEMINI.getDefaultBaseUrl() : baseUrl);
        this.apiKey = apiKey == null ? "" : apiKey.trim();
        String rawModel = (modelId == null || modelId.isBlank())
                ? ModelProviderType.GEMINI.getDefaultModel() : modelId.trim();
        this.modelId = normalizeGeminiModelId(rawModel);
        this.apiStyle = apiStyle == null ? GeminiApiStyle.INTERACTIONS : apiStyle;
        this.useBearerAuth = useBearerAuth;
        this.transport = transport == null ? HttpTransport::postJson : transport;
    }

    @Override
    public ModelProviderType getProviderType() {
        return ModelProviderType.GEMINI;
    }

    @Override
    public String getModelId() {
        return modelId;
    }

    @Override
    public ModelResponse generate(ModelRequest request, BooleanSupplier isCancelled) {
        if (apiKey.isBlank()) {
            String msg = useBearerAuth
                    ? "Gemini browser OAuth session is not active or has expired. Click 'Authorize in Browser' in Settings or the Tool Window."
                    : "Gemini API key is not configured. Add it in Settings -> Tools -> Tri-Model AI Orchestrator or set GEMINI_API_KEY.";
            return ModelResponse.error(ModelProviderType.GEMINI, modelId, msg, 0);
        }
        if (modelId.isBlank() || ModelDiscoveryService.AUTO_MODEL_ID.equalsIgnoreCase(modelId)) {
            return ModelResponse.error(ModelProviderType.GEMINI, "",
                    "No Gemini model selected. Open Sign In or Settings and click Refresh Models to load available models from the Gemini API.", 0);
        }

        Map<String, String> headers = new LinkedHashMap<>();
        if (useBearerAuth) {
            headers.put("Authorization", "Bearer " + apiKey);
        } else {
            headers.put("x-goog-api-key", apiKey);
        }
        if (apiStyle == GeminiApiStyle.INTERACTIONS) {
            headers.put("Api-Revision", INTERACTIONS_API_REVISION);
        }

        String endpoint = apiStyle == GeminiApiStyle.INTERACTIONS
                ? buildInteractionsEndpoint(baseUrl)
                : buildGenerateContentEndpoint(baseUrl, modelId);

        JsonObject payload = apiStyle == GeminiApiStyle.INTERACTIONS
                ? buildInteractionsPayload(request)
                : buildGenerateContentPayload(request);

        HttpTransport.HttpResult result = transport.post(
                endpoint, headers, GSON.toJson(payload), request.timeoutSeconds(), isCancelled);

        if (result.cancelled()) {
            return ModelResponse.error(ModelProviderType.GEMINI, modelId, "Cancelled", result.latencyMs());
        }
        if (result.transportError() != null) {
            return ModelResponse.error(ModelProviderType.GEMINI, modelId, result.transportError(), result.latencyMs());
        }
        if (!result.is2xx()) {
            return ModelResponse.error(ModelProviderType.GEMINI, modelId,
                    HttpTransport.extractErrorDetail(result.statusCode(), result.body()), result.latencyMs());
        }

        return apiStyle == GeminiApiStyle.INTERACTIONS
                ? parseInteractionsOutput(result.body(), result.latencyMs())
                : parseGenerateContentOutput(result.body(), result.latencyMs());
    }

    /**
     * Resolves an effective max_output_tokens limit for Gemini models.
     * On Gemini reasoning models (Gemini 4, Helium, Gemini 3, Gemini 2.5), max_output_tokens caps
     * thought + output tokens combined; limits below 32,768 starve reasoning and yield status="incomplete"
     * or finishReason="MAX_TOKENS" with empty/truncated output. Returns 0 when max_output_tokens must be omitted
     * (e.g. Nano Banana image models).
     */
    public static int resolveEffectiveMaxOutputTokens(String model, int requestedMaxTokens) {
        String normalized = normalizeGeminiModelId(model).toLowerCase(java.util.Locale.ROOT);
        if (normalized.contains("nano-banana") || normalized.endsWith("-image") || normalized.contains("-image-")) {
            return 0;
        }
        int base = requestedMaxTokens <= 0 ? 8192 : requestedMaxTokens;
        boolean isThinkingModel = normalized.startsWith("gemini-")
                && !normalized.startsWith("gemini-1.")
                && !normalized.startsWith("gemini-1-")
                && !normalized.startsWith("gemini-2.0");
        if (!isThinkingModel) {
            return base;
        }
        int withFloor = Math.max(MIN_THINKING_MAX_OUTPUT_TOKENS, base);
        if (normalized.startsWith("gemini-4-carbon") || normalized.startsWith("gemini-4-argon")) {
            return Math.min(MIN_THINKING_MAX_OUTPUT_TOKENS, withFloor);
        }
        return Math.min(MAX_SYNCHRONOUS_OUTPUT_TOKENS, withFloor);
    }

    public static String normalizeGeminiModelId(String rawModelId) {
        if (rawModelId == null) {
            return "";
        }
        String trimmed = rawModelId.trim();
        if (trimmed.regionMatches(true, 0, "models/", 0, "models/".length())) {
            return trimmed.substring("models/".length()).trim();
        }
        return trimmed;
    }

    public JsonObject buildInteractionsPayload(ModelRequest request) {
        JsonObject root = new JsonObject();
        root.addProperty("model", modelId);
        root.addProperty("store", false);

        if (!request.systemPrompt().isBlank()) {
            root.addProperty("system_instruction", request.systemPrompt());
        }

        int effectiveMaxTokens = resolveEffectiveMaxOutputTokens(modelId, request.maxOutputTokens());
        if (effectiveMaxTokens > 0) {
            JsonObject genConfig = new JsonObject();
            genConfig.addProperty("max_output_tokens", effectiveMaxTokens);
            root.add("generation_config", genConfig);
        }

        if (request.history().isEmpty()) {
            root.addProperty("input", request.userPrompt());
        } else {
            // Modern Interactions API (May 2026+): stateless multi-turn history passes Step[] (user_input / model_output)
            JsonArray steps = new JsonArray();
            for (ChatMessage msg : request.history()) {
                if (msg.content() == null || msg.content().isBlank()) continue;
                boolean isModel = "assistant".equalsIgnoreCase(msg.role()) || "model".equalsIgnoreCase(msg.role());
                steps.add(buildInteractionStep(isModel ? "model_output" : "user_input", msg.content()));
            }
            steps.add(buildInteractionStep("user_input", request.userPrompt()));
            root.add("input", steps);
        }
        return root;
    }

    private static JsonObject buildInteractionStep(String stepType, String text) {
        JsonObject step = new JsonObject();
        step.addProperty("type", stepType);
        JsonArray content = new JsonArray();
        JsonObject textPart = new JsonObject();
        textPart.addProperty("type", "text");
        textPart.addProperty("text", text);
        content.add(textPart);
        step.add("content", content);
        return step;
    }

    public JsonObject buildGenerateContentPayload(ModelRequest request) {
        JsonObject root = new JsonObject();

        if (!request.systemPrompt().isBlank()) {
            JsonObject sysInstruction = new JsonObject();
            JsonArray sysParts = new JsonArray();
            JsonObject sysText = new JsonObject();
            sysText.addProperty("text", request.systemPrompt());
            sysParts.add(sysText);
            sysInstruction.add("parts", sysParts);
            root.add("systemInstruction", sysInstruction);
        }

        JsonArray contents = new JsonArray();
        String lastRole = null;
        for (ChatMessage msg : request.history()) {
            if (msg.content() == null || msg.content().isBlank()) continue;
            String role = ("assistant".equalsIgnoreCase(msg.role()) || "model".equalsIgnoreCase(msg.role()))
                    ? "model" : "user";
            if (contents.isEmpty() && "model".equals(role)) {
                continue;
            }
            appendOrMergeContentTurn(contents, role, msg.content(), lastRole);
            lastRole = role;
        }
        appendOrMergeContentTurn(contents, "user", request.userPrompt(), lastRole);
        root.add("contents", contents);

        int effectiveMaxTokens = resolveEffectiveMaxOutputTokens(modelId, request.maxOutputTokens());
        if (effectiveMaxTokens > 0) {
            JsonObject genConfig = new JsonObject();
            genConfig.addProperty("maxOutputTokens", effectiveMaxTokens);
            root.add("generationConfig", genConfig);
        }
        return root;
    }

    private static void appendOrMergeContentTurn(JsonArray contents, String role, String text, String lastRole) {
        if (role.equals(lastRole) && !contents.isEmpty()) {
            JsonObject prev = contents.get(contents.size() - 1).getAsJsonObject();
            JsonArray parts = prev.getAsJsonArray("parts");
            JsonObject lastPart = parts.get(parts.size() - 1).getAsJsonObject();
            String merged = HttpTransport.getString(lastPart, "text") + "\n\n" + text;
            lastPart.addProperty("text", merged);
        } else {
            contents.add(buildContentTurn(role, text));
        }
    }

    private static JsonObject buildContentTurn(String role, String text) {
        JsonObject turn = new JsonObject();
        turn.addProperty("role", role);
        JsonArray parts = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("text", text);
        parts.add(part);
        turn.add("parts", parts);
        return turn;
    }

    public ModelResponse parseInteractionsOutput(String body, long latencyMs) {
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            String resolvedModel = normalizeGeminiModelId(HttpTransport.getString(root, "model"));
            if (resolvedModel.isBlank()) {
                resolvedModel = modelId;
            }
            String status = HttpTransport.getString(root, "status");

            StringBuilder textOut = new StringBuilder();
            StringBuilder thinkingOut = new StringBuilder();

            // Modern schema (May 2026+): steps[] containing model_output and thought entries
            if (root.has("steps") && root.get("steps").isJsonArray()) {
                for (JsonElement stepEl : root.getAsJsonArray("steps")) {
                    if (!stepEl.isJsonObject()) continue;
                    JsonObject step = stepEl.getAsJsonObject();
                    String type = HttpTransport.getString(step, "type");
                    if ("model_output".equals(type) && step.has("content") && step.get("content").isJsonArray()) {
                        StringBuilder stepText = new StringBuilder();
                        for (JsonElement blockEl : step.getAsJsonArray("content")) {
                            if (!blockEl.isJsonObject()) continue;
                            JsonObject block = blockEl.getAsJsonObject();
                            String blockType = HttpTransport.getString(block, "type");
                            if ("thought".equalsIgnoreCase(blockType)) {
                                appendThoughtLine(thinkingOut, HttpTransport.getString(block, "text"));
                            } else if ("text".equals(blockType) || (blockType.isBlank() && block.has("text"))) {
                                String t = HttpTransport.getString(block, "text");
                                if (!t.isEmpty()) {
                                    // Concatenate contiguous text parts inside a single model_output step directly
                                    stepText.append(t);
                                }
                            }
                        }
                        if (!stepText.isEmpty()) {
                            appendStepParagraph(textOut, stepText);
                        }
                    } else if ("thought".equals(type)) {
                        extractThoughtStepText(step, thinkingOut);
                    }
                }
            }

            // Legacy Interactions fallback: outputs[]
            if (textOut.isEmpty() && root.has("outputs") && root.get("outputs").isJsonArray()) {
                for (JsonElement outEl : root.getAsJsonArray("outputs")) {
                    if (!outEl.isJsonObject()) continue;
                    JsonObject outObj = outEl.getAsJsonObject();
                    String type = HttpTransport.getString(outObj, "type");
                    if ("thought".equalsIgnoreCase(type)) {
                        extractThoughtStepText(outObj, thinkingOut);
                    } else if ("text".equals(type) || outObj.has("text")) {
                        String t = HttpTransport.getString(outObj, "text");
                        if (!t.isEmpty()) {
                            textOut.append(t);
                        }
                    }
                }
            }

            // Top-level convenience field fallback
            if (textOut.isEmpty()) {
                String direct = HttpTransport.getString(root, "output_text");
                if (!direct.isBlank()) {
                    textOut.append(direct);
                }
            }

            long inputTokens = 0;
            long outputTokens = 0;
            long thoughtTokens = 0;
            if (root.has("usage") && root.get("usage").isJsonObject()) {
                JsonObject usage = root.getAsJsonObject("usage");
                inputTokens = firstNonZero(
                        HttpTransport.getLong(usage, "total_input_tokens"),
                        HttpTransport.getLong(usage, "input_tokens"),
                        HttpTransport.getLong(usage, "prompt_token_count")
                );
                long rawOutputTokens = firstNonZero(
                        HttpTransport.getLong(usage, "total_output_tokens"),
                        HttpTransport.getLong(usage, "output_tokens"),
                        HttpTransport.getLong(usage, "candidates_token_count")
                );
                thoughtTokens = firstNonZero(
                        HttpTransport.getLong(usage, "total_thought_tokens"),
                        HttpTransport.getLong(usage, "thought_tokens"),
                        HttpTransport.getLong(usage, "thoughts_token_count")
                );
                outputTokens = rawOutputTokens + Math.max(0L, thoughtTokens);
                if (outputTokens == 0L) {
                    long totalTokens = HttpTransport.getLong(usage, "total_tokens");
                    if (totalTokens > inputTokens) {
                        outputTokens = totalTokens - inputTokens;
                    }
                }
            }

            if (textOut.isEmpty()) {
                String errDetail = extractInteractionsErrorDetail(root);
                if (!errDetail.isBlank()) {
                    return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                            "Gemini Interactions API failed"
                                    + (status.isBlank() ? "" : " (" + status + ")") + ": " + errDetail,
                            latencyMs);
                }
                if ("incomplete".equalsIgnoreCase(status) || "requires_continuation".equalsIgnoreCase(status)) {
                    return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                            "Gemini Interactions API stopped before producing text output (status: " + status
                                    + (thoughtTokens > 0 ? ", thought_tokens=" + thoughtTokens : "")
                                    + "). Reasoning exhausted max_output_tokens.",
                            latencyMs);
                }
                if (!status.isBlank() && !"completed".equalsIgnoreCase(status) && !"done".equalsIgnoreCase(status)) {
                    return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                            "Gemini Interactions API finished without text output (status: " + status + ").",
                            latencyMs);
                }
                return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                        "Gemini Interactions API returned no text content.", latencyMs);
            }

            if ("incomplete".equalsIgnoreCase(status) || "requires_continuation".equalsIgnoreCase(status)) {
                return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                        "Gemini response reached max_output_tokens (status: " + status
                                + ") and was truncated before completion. Increase Max Output Tokens in Settings.",
                        latencyMs);
            }

            long cachedInteractionsTokens = 0;
            if (root.has("usage") && root.get("usage").isJsonObject()) {
                JsonObject u = root.getAsJsonObject("usage");
                cachedInteractionsTokens = Math.max(
                        HttpTransport.getLong(u, "total_cached_tokens"),
                        HttpTransport.getLong(u, "cached_content_token_count")
                );
            }

            return ModelResponse.ok(ModelProviderType.GEMINI, resolvedModel,
                    textOut.toString(), thinkingOut.toString(), inputTokens, outputTokens, cachedInteractionsTokens, latencyMs);
        } catch (Exception e) {
            return ModelResponse.error(ModelProviderType.GEMINI, modelId,
                    "Failed to parse Gemini Interactions response: " + e.getMessage(), latencyMs);
        }
    }

    public ModelResponse parseGenerateContentOutput(String body, long latencyMs) {
        try {
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();
            String resolvedModel = normalizeGeminiModelId(HttpTransport.getString(root, "modelVersion"));
            if (resolvedModel.isBlank()) {
                resolvedModel = modelId;
            }

            StringBuilder textOut = new StringBuilder();
            StringBuilder thinkingOut = new StringBuilder();
            String primaryFinishReason = "";
            String primaryFinishMessage = "";

            if (root.has("candidates") && root.get("candidates").isJsonArray()) {
                for (JsonElement candEl : root.getAsJsonArray("candidates")) {
                    if (!candEl.isJsonObject()) continue;
                    JsonObject cand = candEl.getAsJsonObject();
                    String candFinish = HttpTransport.getString(cand, "finishReason");
                    String candFinishMsg = HttpTransport.getString(cand, "finishMessage");
                    if (primaryFinishReason.isBlank() && !candFinish.isBlank()) {
                        primaryFinishReason = candFinish;
                        primaryFinishMessage = candFinishMsg;
                    }

                    StringBuilder candText = new StringBuilder();
                    if (cand.has("content") && cand.get("content").isJsonObject()) {
                        JsonObject content = cand.getAsJsonObject("content");
                        if (content.has("parts") && content.get("parts").isJsonArray()) {
                            for (JsonElement partEl : content.getAsJsonArray("parts")) {
                                if (!partEl.isJsonObject()) continue;
                                JsonObject part = partEl.getAsJsonObject();
                                String t = HttpTransport.getString(part, "text");
                                boolean isThought = part.has("thought")
                                        && part.get("thought").isJsonPrimitive()
                                        && part.get("thought").getAsBoolean();
                                if (!t.isEmpty()) {
                                    if (isThought) {
                                        appendThoughtLine(thinkingOut, t);
                                    } else {
                                        // Concatenate contiguous stream/chunk text parts directly without artificial newlines
                                        candText.append(t);
                                    }
                                }
                            }
                        }
                    }

                    if (!candText.isEmpty() && textOut.isEmpty()) {
                        textOut.append(candText);
                        if (!candFinish.isBlank()) {
                            primaryFinishReason = candFinish;
                            primaryFinishMessage = candFinishMsg;
                        }
                        break;
                    }
                }
            }

            long inputTokens = 0;
            long outputTokens = 0;
            long thoughtsTokens = 0;
            long cachedInputTokens = 0;
            if (root.has("usageMetadata") && root.get("usageMetadata").isJsonObject()) {
                JsonObject usage = root.getAsJsonObject("usageMetadata");
                inputTokens = HttpTransport.getLong(usage, "promptTokenCount");
                cachedInputTokens = HttpTransport.getLong(usage, "cachedContentTokenCount");
                long candidatesTokens = HttpTransport.getLong(usage, "candidatesTokenCount");
                thoughtsTokens = HttpTransport.getLong(usage, "thoughtsTokenCount");
                outputTokens = candidatesTokens + Math.max(0L, thoughtsTokens);
                if (outputTokens == 0L) {
                    long totalTokens = HttpTransport.getLong(usage, "totalTokenCount");
                    if (totalTokens > inputTokens) {
                        outputTokens = totalTokens - inputTokens;
                    }
                }
            }

            if (textOut.isEmpty()) {
                if (root.has("promptFeedback") && root.get("promptFeedback").isJsonObject()) {
                    JsonObject pf = root.getAsJsonObject("promptFeedback");
                    String blockReason = firstNonBlank(
                            HttpTransport.getString(pf, "blockReason"),
                            HttpTransport.getString(pf, "block_reason")
                    );
                    String blockMsg = firstNonBlank(
                            HttpTransport.getString(pf, "blockReasonMessage"),
                            HttpTransport.getString(pf, "block_reason_message")
                    );
                    if (!blockReason.isBlank()) {
                        return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                                "Gemini blocked prompt (blockReason: " + blockReason
                                        + (blockMsg.isBlank() ? "" : " — " + blockMsg) + ").",
                                latencyMs);
                    }
                }
                String apiErr = extractInteractionsErrorDetail(root);
                if (!apiErr.isBlank()) {
                    return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                            "Gemini generateContent failed: " + apiErr, latencyMs);
                }
                if (!primaryFinishReason.isBlank()
                        && !"STOP".equalsIgnoreCase(primaryFinishReason)
                        && !"FINISH_REASON_UNSPECIFIED".equalsIgnoreCase(primaryFinishReason)) {
                    if ("MAX_TOKENS".equalsIgnoreCase(primaryFinishReason)) {
                        return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                                "Gemini generateContent hit maxOutputTokens before emitting text (finishReason: MAX_TOKENS"
                                        + (thoughtsTokens > 0 ? ", thoughtsTokenCount=" + thoughtsTokens : "") + ").",
                                latencyMs);
                    }
                    return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                            "Gemini generateContent stopped without text output (finishReason: " + primaryFinishReason
                                    + (primaryFinishMessage.isBlank() ? "" : " — " + primaryFinishMessage) + ").",
                            latencyMs);
                }
                return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                        "Gemini generateContent returned no text content.", latencyMs);
            }

            if ("MAX_TOKENS".equalsIgnoreCase(primaryFinishReason) || "CONTINUATION".equalsIgnoreCase(primaryFinishReason)) {
                return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                        "Gemini generateContent output was truncated at maxOutputTokens (finishReason: "
                                + primaryFinishReason + "). Increase Max Output Tokens in Settings.",
                        latencyMs);
            }
            if ("SAFETY".equalsIgnoreCase(primaryFinishReason)
                    || "RECITATION".equalsIgnoreCase(primaryFinishReason)
                    || "BLOCKLIST".equalsIgnoreCase(primaryFinishReason)
                    || "PROHIBITED_CONTENT".equalsIgnoreCase(primaryFinishReason)
                    || "SPII".equalsIgnoreCase(primaryFinishReason)) {
                return ModelResponse.error(ModelProviderType.GEMINI, resolvedModel,
                        "Gemini halted generation (finishReason: " + primaryFinishReason + ").",
                        latencyMs);
            }

            return ModelResponse.ok(ModelProviderType.GEMINI, resolvedModel,
                    textOut.toString(), thinkingOut.toString(), inputTokens, outputTokens, cachedInputTokens, latencyMs);
        } catch (Exception e) {
            return ModelResponse.error(ModelProviderType.GEMINI, modelId,
                    "Failed to parse Gemini generateContent response: " + e.getMessage(), latencyMs);
        }
    }

    private static void extractThoughtStepText(JsonObject step, StringBuilder thinkingOut) {
        int beforeLen = thinkingOut.length();
        if (step.has("summary") && !step.get("summary").isJsonNull()) {
            JsonElement summaryEl = step.get("summary");
            if (summaryEl.isJsonArray()) {
                for (JsonElement sumItem : summaryEl.getAsJsonArray()) {
                    if (sumItem.isJsonObject()) {
                        appendThoughtLine(thinkingOut, HttpTransport.getString(sumItem.getAsJsonObject(), "text"));
                    } else if (sumItem.isJsonPrimitive()) {
                        appendThoughtLine(thinkingOut, sumItem.getAsString());
                    }
                }
            } else if (summaryEl.isJsonPrimitive()) {
                appendThoughtLine(thinkingOut, summaryEl.getAsString());
            } else if (summaryEl.isJsonObject()) {
                appendThoughtLine(thinkingOut, HttpTransport.getString(summaryEl.getAsJsonObject(), "text"));
            }
        }
        if (thinkingOut.length() == beforeLen && step.has("content") && step.get("content").isJsonArray()) {
            StringBuilder stepContentThought = new StringBuilder();
            for (JsonElement contentEl : step.getAsJsonArray("content")) {
                if (contentEl.isJsonObject()) {
                    stepContentThought.append(HttpTransport.getString(contentEl.getAsJsonObject(), "text"));
                } else if (contentEl.isJsonPrimitive()) {
                    stepContentThought.append(contentEl.getAsString());
                }
            }
            appendThoughtLine(thinkingOut, stepContentThought.toString());
        }
        if (thinkingOut.length() == beforeLen) {
            appendThoughtLine(thinkingOut, HttpTransport.getString(step, "text"));
        }
    }

    private static void appendThoughtLine(StringBuilder thinkingOut, String text) {
        if (text == null || text.isEmpty()) return;
        if (!thinkingOut.isEmpty()) {
            thinkingOut.append("\n");
        }
        thinkingOut.append(text);
    }

    private static void appendStepParagraph(StringBuilder target, CharSequence addition) {
        if (addition == null || addition.isEmpty()) return;
        if (!target.isEmpty()) {
            char prev = target.charAt(target.length() - 1);
            char next = addition.charAt(0);
            if (prev != '\n' && next != '\n') {
                target.append("\n\n");
            } else if (prev != '\n' || next != '\n') {
                target.append("\n");
            }
        }
        target.append(addition);
    }

    private static String extractInteractionsErrorDetail(JsonObject root) {
        if (root.has("errors") && root.get("errors").isJsonArray()) {
            StringBuilder sb = new StringBuilder();
            for (JsonElement errEl : root.getAsJsonArray("errors")) {
                if (!errEl.isJsonObject()) continue;
                JsonObject errObj = errEl.getAsJsonObject();
                String code = HttpTransport.getString(errObj, "code");
                String msg = HttpTransport.getString(errObj, "message");
                String entry = !msg.isBlank()
                        ? (code.isBlank() ? msg : "[" + code + "] " + msg)
                        : code;
                if (!entry.isBlank()) {
                    if (!sb.isEmpty()) sb.append("; ");
                    sb.append(entry);
                }
            }
            if (!sb.isEmpty()) {
                return sb.toString();
            }
        }
        if (root.has("error") && !root.get("error").isJsonNull()) {
            JsonElement err = root.get("error");
            if (err.isJsonPrimitive()) {
                return err.getAsString();
            }
            if (err.isJsonObject()) {
                JsonObject errObj = err.getAsJsonObject();
                String msg = HttpTransport.getString(errObj, "message");
                String code = firstNonBlank(
                        HttpTransport.getString(errObj, "status"),
                        HttpTransport.getString(errObj, "type"),
                        HttpTransport.getString(errObj, "code")
                );
                if (!msg.isBlank()) {
                    return code.isBlank() ? msg : "[" + code + "] " + msg;
                }
                return errObj.toString();
            }
        }
        return "";
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    private static long firstNonZero(long... vals) {
        for (long v : vals) {
            if (v > 0) return v;
        }
        return 0L;
    }

    private static String buildInteractionsEndpoint(String base) {
        if (base.endsWith("/interactions")) return base;
        if (base.endsWith("/v1beta") || base.endsWith("/v1")) return base + "/interactions";
        return base + "/v1beta/interactions";
    }

    private static String buildGenerateContentEndpoint(String base, String model) {
        String normalized = normalizeGeminiModelId(model);
        String encoded = URLEncoder.encode(normalized, StandardCharsets.UTF_8);
        if (base.endsWith("/models")) return base + "/" + encoded + ":generateContent";
        if (base.endsWith("/v1beta") || base.endsWith("/v1")) return base + "/models/" + encoded + ":generateContent";
        return base + "/v1beta/models/" + encoded + ":generateContent";
    }

    private static String trimTrailingSlashes(String s) {
        String res = s.trim();
        while (res.endsWith("/")) {
            res = res.substring(0, res.length() - 1);
        }
        return res;
    }
}
