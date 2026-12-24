package io.github.obelisk121.trimodel.model;

import java.util.List;

/**
 * Aggregated result of a full multi-model orchestration run.
 */
public record OrchestrationResult(
        OrchestrationMode mode,
        String userPrompt,
        List<StageResult> stages,
        String finalOutput,
        List<ProposedFileChange> proposedChanges,
        long totalLatencyMs,
        long totalInputTokens,
        long totalOutputTokens,
        long totalCachedInputTokens,
        double estimatedCostUsd,
        boolean cancelled,
        String errorSummary
) {
    public OrchestrationResult {
        stages = stages == null ? List.of() : List.copyOf(stages);
        finalOutput = finalOutput == null ? "" : finalOutput;
        proposedChanges = proposedChanges == null ? List.of() : List.copyOf(proposedChanges);
        totalCachedInputTokens = Math.max(0L, totalCachedInputTokens);
        estimatedCostUsd = Math.max(0.0, estimatedCostUsd);
        errorSummary = errorSummary == null ? "" : errorSummary;
    }

    public OrchestrationResult(
            OrchestrationMode mode,
            String userPrompt,
            List<StageResult> stages,
            String finalOutput,
            List<ProposedFileChange> proposedChanges,
            long totalLatencyMs,
            long totalInputTokens,
            long totalOutputTokens,
            boolean cancelled,
            String errorSummary
    ) {
        this(
                mode,
                userPrompt,
                stages,
                finalOutput,
                proposedChanges,
                totalLatencyMs,
                totalInputTokens,
                totalOutputTokens,
                sumCachedTokens(stages),
                ModelCostEstimator.estimateTotalCostUsd(stages),
                cancelled,
                errorSummary
        );
    }

    private static long sumCachedTokens(List<StageResult> stages) {
        if (stages == null) return 0L;
        long sum = 0L;
        for (StageResult s : stages) {
            if (s != null && s.response() != null) {
                sum += Math.max(0L, s.response().cachedInputTokens());
            }
        }
        return sum;
    }

    public boolean hasErrors() {
        return !errorSummary.isBlank();
    }

    public String formattedCostSummary() {
        return ModelCostEstimator.formatUsd(estimatedCostUsd);
    }

    public List<StageResult> stagesForProvider(ModelProviderType provider) {
        return stages.stream().filter(s -> s.provider() == provider).toList();
    }
}
