package io.github.obelisk121.trimodel.model;

import java.util.List;
import java.util.Locale;

/**
 * Estimates per-stage and per-run API token cost in USD across Claude, ChatGPT, and Gemini,
 * accounting for discounted prompt-cache read tokens (5% on Anthropic Claude, 10% on OpenAI/Gemini).
 */
public final class ModelCostEstimator {

    public record RateCard(double inputPerMillionUsd, double cachedInputPerMillionUsd, double outputPerMillionUsd) {
    }

    private ModelCostEstimator() {
    }

    public static RateCard rateCardFor(ModelProviderType provider, String modelId) {
        String id = modelId == null ? "" : modelId.trim().toLowerCase(Locale.ROOT);
        if (provider == ModelProviderType.CLAUDE || id.contains("claude")) {
            if (id.contains("opus")) {
                return new RateCard(15.00, 0.75, 75.00);
            }
            if (id.contains("haiku")) {
                return new RateCard(1.00, 0.08, 5.00);
            }
            // Claude Sonnet 5.6 / 5.5 / 4.6 (cached read is 5% of base input rate on Sonnet 5.6)
            return new RateCard(3.00, 0.15, 15.00);
        }
        if (provider == ModelProviderType.CHATGPT || id.contains("gpt") || id.contains("codex")) {
            if (id.contains("mini") || id.contains("nano")) {
                return new RateCard(0.30, 0.03, 1.20);
            }
            if (id.contains("pro") || id.contains("astra")) {
                return new RateCard(5.00, 0.50, 20.00);
            }
            // Flagship GPT-6.2-sol / Codex tier
            return new RateCard(2.50, 0.25, 10.00);
        }
        // Gemini
        if (id.contains("flash") || id.contains("helium") || id.contains("lite")) {
            return new RateCard(0.30, 0.03, 2.50);
        }
        // Gemini Pro / Neon / Carbon tier
        return new RateCard(1.25, 0.125, 10.00);
    }

    public static double estimateResponseCostUsd(ModelResponse response) {
        if (response == null) {
            return 0.0;
        }
        long totalIn = Math.max(0L, response.inputTokens());
        long cachedIn = Math.min(totalIn, Math.max(0L, response.cachedInputTokens()));
        long uncachedIn = Math.max(0L, totalIn - cachedIn);
        long totalOut = Math.max(0L, response.outputTokens());
        if (totalIn == 0L && totalOut == 0L) {
            return 0.0;
        }
        RateCard rate = rateCardFor(response.provider(), response.modelId());
        double cost = (uncachedIn / 1_000_000.0) * rate.inputPerMillionUsd()
                + (cachedIn / 1_000_000.0) * rate.cachedInputPerMillionUsd()
                + (totalOut / 1_000_000.0) * rate.outputPerMillionUsd();
        return Math.max(0.0, cost);
    }

    public static double estimateTotalCostUsd(List<StageResult> stages) {
        if (stages == null || stages.isEmpty()) {
            return 0.0;
        }
        double sum = 0.0;
        for (StageResult s : stages) {
            if (s != null && s.response() != null) {
                sum += estimateResponseCostUsd(s.response());
            }
        }
        return sum;
    }

    public static String formatUsd(double costUsd) {
        if (costUsd <= 0.0) {
            return "$0.00";
        }
        if (costUsd < 0.01) {
            return String.format(Locale.US, "~$%.4f", costUsd);
        }
        return String.format(Locale.US, "~$%.3f", costUsd);
    }
}
