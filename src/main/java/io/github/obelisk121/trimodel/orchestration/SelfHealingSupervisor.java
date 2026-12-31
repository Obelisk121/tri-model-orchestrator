package io.github.obelisk121.trimodel.orchestration;

import io.github.obelisk121.trimodel.ide.WorkspacePathService;
import io.github.obelisk121.trimodel.model.ContextAttachment;
import io.github.obelisk121.trimodel.model.ModelProgressEvent;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.ModelRequest;
import io.github.obelisk121.trimodel.model.ModelResponse;
import io.github.obelisk121.trimodel.model.OrchestrationListener;
import io.github.obelisk121.trimodel.provider.ModelClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Supervises every model request across orchestration stages with:
 * 1. Real-time request delivery, session acknowledgment (ACK), and live heartbeat tracking
 * 2. Automatic self-healing retries with compact anti-crawl prompt adaptation on timeouts/stalls
 * 3. Per-run circuit-breaker health tracking and automatic failover to healthy peer models
 * 4. Manual per-stage "Heal Now" trigger so a developer can recover one sluggish stage live without aborting parallel models
 */
public final class SelfHealingSupervisor {

    public enum DeliveryPhase {
        DISPATCHING,
        DELIVERED,
        ACKNOWLEDGED,
        ACTIVE,
        SELF_HEALING,
        FAILOVER,
        COMPLETED,
        FAILED
    }

    public enum FailureClass {
        USER_CANCELLED,
        MANUAL_HEAL,
        AUTH_OR_MISSING_CLI,
        RATE_LIMIT_OR_OVERLOAD,
        TIMEOUT_OR_STALL,
        TRANSIENT_OR_EMPTY
    }

    public record StageFlightSnapshot(
            String stageId,
            String stageName,
            ModelProviderType assignedProvider,
            ModelProviderType activeProvider,
            String activeModelId,
            DeliveryPhase phase,
            int attempt,
            int maxAttempts,
            long startedAtMs,
            long lastHeartbeatMs,
            long charsReceived,
            String latestActivity,
            String streamPreview,
            boolean selfHealed,
            boolean failedOver
    ) {
        public boolean isFinished() {
            return phase == DeliveryPhase.COMPLETED || phase == DeliveryPhase.FAILED;
        }

        public long elapsedSeconds() {
            return Math.max(0L, (System.currentTimeMillis() - startedAtMs) / 1000L);
        }

        public long secondsSinceHeartbeat() {
            return Math.max(0L, (System.currentTimeMillis() - lastHeartbeatMs) / 1000L);
        }
    }

    public record SupervisedOutcome(
            ModelResponse response,
            ModelProviderType effectiveProvider,
            String effectiveModelId,
            int attemptsUsed,
            boolean selfHealed,
            boolean failedOver,
            String healingSummary
    ) {
    }

    public static final class StageFlightHandle {
        private final String stageId;
        private final String stageName;
        private final ModelProviderType assignedProvider;
        private volatile ModelProviderType activeProvider;
        private volatile String activeModelId;
        private volatile DeliveryPhase phase = DeliveryPhase.DISPATCHING;
        private volatile int attempt = 1;
        private volatile int maxAttempts = 2;
        private final long startedAtMs = System.currentTimeMillis();
        private volatile long lastHeartbeatMs = startedAtMs;
        private volatile long charsReceived = 0L;
        private volatile String latestActivity = "Dispatching request...";
        private final StringBuilder streamPreview = new StringBuilder();
        private volatile boolean selfHealed = false;
        private volatile boolean failedOver = false;
        private final AtomicBoolean manualHealSignal = new AtomicBoolean(false);

        StageFlightHandle(
                String stageId,
                String stageName,
                ModelProviderType assignedProvider,
                String modelId,
                int maxAttempts
        ) {
            this.stageId = stageId;
            this.stageName = stageName;
            this.assignedProvider = assignedProvider;
            this.activeProvider = assignedProvider;
            this.activeModelId = modelId == null ? "" : modelId;
            this.maxAttempts = Math.max(1, maxAttempts);
        }

        public String stageId() {
            return stageId;
        }

        public void triggerImmediateSelfHeal() {
            manualHealSignal.set(true);
            lastHeartbeatMs = System.currentTimeMillis();
            latestActivity = "Manual self-heal requested — recovering stage...";
        }

        void appendStreamDelta(String delta) {
            if (delta == null || delta.isEmpty()) return;
            synchronized (streamPreview) {
                streamPreview.append(delta);
                if (streamPreview.length() > 8_000) {
                    streamPreview.delete(0, streamPreview.length() - 6_000);
                }
            }
        }

        void clearStreamPreview() {
            synchronized (streamPreview) {
                streamPreview.setLength(0);
                streamPreview.trimToSize();
            }
        }

        public StageFlightSnapshot snapshot() {
            String preview;
            synchronized (streamPreview) {
                preview = streamPreview.toString();
            }
            return new StageFlightSnapshot(
                    stageId,
                    stageName,
                    assignedProvider,
                    activeProvider,
                    activeModelId,
                    phase,
                    attempt,
                    maxAttempts,
                    startedAtMs,
                    lastHeartbeatMs,
                    charsReceived,
                    latestActivity,
                    preview,
                    selfHealed,
                    failedOver
            );
        }
    }

    private final Map<ModelProviderType, ModelClient> allClients;
    private final Set<ModelProviderType> healthyVerifiedProviders = ConcurrentHashMap.newKeySet();
    private final Set<ModelProviderType> degradedProviders = ConcurrentHashMap.newKeySet();
    private final Map<String, StageFlightHandle> activeHandles = new ConcurrentHashMap<>();
    private final List<String> handleOrder = new CopyOnWriteArrayList<>();
    private final int maxSameProviderAttempts;
    private final long baseRetryBackoffMs;

    public SelfHealingSupervisor(Map<ModelProviderType, ModelClient> allClients) {
        this(allClients, 2, 1400L);
    }

    public SelfHealingSupervisor(
            Map<ModelProviderType, ModelClient> allClients,
            int maxSameProviderAttempts,
            long baseRetryBackoffMs
    ) {
        this.allClients = allClients == null ? Map.of() : Map.copyOf(allClients);
        this.maxSameProviderAttempts = Math.max(1, Math.min(3, maxSameProviderAttempts));
        this.baseRetryBackoffMs = Math.max(0L, baseRetryBackoffMs);
    }

    public List<StageFlightSnapshot> snapshotAllStages() {
        List<StageFlightSnapshot> out = new ArrayList<>(handleOrder.size());
        for (String id : handleOrder) {
            StageFlightHandle h = activeHandles.get(id);
            if (h != null) {
                out.add(h.snapshot());
            }
        }
        return out;
    }

    public boolean triggerManualHeal(String stageId) {
        if (stageId == null) return false;
        StageFlightHandle h = activeHandles.get(stageId);
        if (h != null && !h.snapshot().isFinished()) {
            h.triggerImmediateSelfHeal();
            return true;
        }
        return false;
    }

    public Set<ModelProviderType> getDegradedProviders() {
        return Set.copyOf(degradedProviders);
    }

    public SupervisedOutcome executeSupervised(
            String stageId,
            String stageName,
            ModelClient preferredClient,
            ModelRequest baseRequest,
            boolean allowPeerFailover,
            OrchestrationListener listener,
            Consumer<ModelProgressEvent> extraProgressListener,
            BooleanSupplier globalCancel
    ) {
        return executeSupervised(
                stageId,
                stageName,
                preferredClient,
                baseRequest,
                allowPeerFailover,
                Set.of(),
                listener,
                extraProgressListener,
                globalCancel
        );
    }

    public SupervisedOutcome executeSupervised(
            String stageId,
            String stageName,
            ModelClient preferredClient,
            ModelRequest baseRequest,
            boolean allowPeerFailover,
            Set<ModelProviderType> excludedFailoverProviders,
            OrchestrationListener listener,
            Consumer<ModelProgressEvent> extraProgressListener,
            BooleanSupplier globalCancel
    ) {
        OrchestrationListener cb = listener == null ? OrchestrationListener.NO_OP : listener;
        BooleanSupplier isGlobalCancelled = globalCancel == null ? () -> false : globalCancel;
        Set<ModelProviderType> excluded = excludedFailoverProviders == null ? Set.of() : Set.copyOf(excludedFailoverProviders);

        ModelClient initialClient = preferredClient;
        boolean circuitSwitchedAtStart = false;
        StringBuilder healLog = new StringBuilder();

        // Proactive circuit-breaker: if preferred provider already failed all retries earlier in this run
        // and a verified healthy peer is available, route directly to the healthy peer instead of hanging again!
        if (allowPeerFailover && degradedProviders.contains(preferredClient.getProviderType())) {
            ModelClient healthyPeer = pickBestFallbackPeer(preferredClient.getProviderType(), excluded);
            if (healthyPeer != null) {
                initialClient = healthyPeer;
                circuitSwitchedAtStart = true;
                String note = "Self-Heal Circuit Breaker: " + preferredClient.getProviderType().getShortName()
                        + " timed out/failed earlier in this run — routing '" + stageName + "' directly to healthy peer "
                        + healthyPeer.getProviderType().getShortName() + " (" + healthyPeer.getModelId() + ").";
                healLog.append(note);
                cb.onLog(note);
            }
        }

        ModelClient fallbackPeerCandidate = allowPeerFailover
                ? pickBestFallbackPeer(initialClient.getProviderType(), excluded)
                : null;
        int totalBudgetAttempts = maxSameProviderAttempts + (fallbackPeerCandidate != null ? 1 : 0);

        StageFlightHandle handle = new StageFlightHandle(
                stageId,
                stageName,
                preferredClient.getProviderType(),
                initialClient.getModelId(),
                totalBudgetAttempts
        );
        handle.activeProvider = initialClient.getProviderType();
        if (circuitSwitchedAtStart) {
            handle.selfHealed = true;
            handle.failedOver = true;
            handle.phase = DeliveryPhase.FAILOVER;
            handle.latestActivity = "Routed to healthy peer " + initialClient.getProviderType().getShortName();
        }
        activeHandles.put(stageId, handle);
        if (!handleOrder.contains(stageId)) {
            handleOrder.add(stageId);
        }

        Consumer<ModelProgressEvent> combinedProgress = event -> {
            if (event == null) return;
            handle.lastHeartbeatMs = System.currentTimeMillis();
            if (event.charsReceived() > 0) {
                handle.charsReceived = Math.max(handle.charsReceived, event.charsReceived());
            }
            switch (event.kind()) {
                case CONNECTED -> {
                    if (handle.phase == DeliveryPhase.DISPATCHING) {
                        handle.latestActivity = event.message();
                    }
                }
                case DELIVERED -> {
                    if (handle.phase == DeliveryPhase.DISPATCHING || handle.phase == DeliveryPhase.SELF_HEALING
                            || handle.phase == DeliveryPhase.FAILOVER) {
                        handle.phase = DeliveryPhase.DELIVERED;
                    }
                    if (!event.message().isEmpty()) {
                        handle.latestActivity = event.message();
                    }
                }
                case ACKNOWLEDGED -> {
                    handle.phase = DeliveryPhase.ACKNOWLEDGED;
                    if (!event.message().isEmpty()) {
                        handle.latestActivity = event.message();
                    }
                }
                case THINKING, SEARCHING, READING_FILE, EDITING_FILE, WRITING_OUTPUT -> {
                    handle.phase = DeliveryPhase.ACTIVE;
                    if (!event.message().isEmpty()) {
                        handle.latestActivity = event.message();
                    }
                }
                case SELF_HEALING -> {
                    handle.phase = DeliveryPhase.SELF_HEALING;
                    if (!event.message().isEmpty()) {
                        handle.latestActivity = event.message();
                    }
                }
                case FAILOVER -> {
                    handle.phase = DeliveryPhase.FAILOVER;
                    if (!event.message().isEmpty()) {
                        handle.latestActivity = event.message();
                    }
                }
                case HEARTBEAT -> {
                    if (handle.phase == DeliveryPhase.DELIVERED) {
                        handle.phase = DeliveryPhase.ACKNOWLEDGED;
                    }
                }
            }
            if (!event.streamDelta().isEmpty()) {
                handle.appendStreamDelta(event.streamDelta());
            }
            cb.onStageProgress(stageId, stageName, handle.activeProvider, handle.activeModelId, event);
            if (extraProgressListener != null) {
                try {
                    extraProgressListener.accept(event);
                } catch (Throwable ignored) {
                }
            }
        };

        ModelClient currentClient = initialClient;
        ModelRequest currentRequest = attachListener(baseRequest, combinedProgress);
        ModelResponse lastResponse = null;
        int attemptsUsed = 0;

        for (int attempt = 1; attempt <= maxSameProviderAttempts; attempt++) {
            if (isGlobalCancelled.getAsBoolean()) {
                handle.phase = DeliveryPhase.FAILED;
                handle.latestActivity = "Cancelled by user";
                ModelResponse cancelled = ModelResponse.error(
                        currentClient.getProviderType(), currentClient.getModelId(), "Cancelled", 0);
                return new SupervisedOutcome(cancelled, currentClient.getProviderType(), currentClient.getModelId(),
                        Math.max(1, attemptsUsed), handle.selfHealed, handle.failedOver, healLog.toString());
            }

            attemptsUsed++;
            handle.attempt = attempt;
            handle.activeProvider = currentClient.getProviderType();
            handle.activeModelId = currentClient.getModelId();
            handle.manualHealSignal.set(false);
            if (attempt == 1 && !circuitSwitchedAtStart) {
                handle.phase = DeliveryPhase.DISPATCHING;
                handle.latestActivity = "Dispatching to " + currentClient.getProviderType().getShortName() + "...";
            }
            if (!(currentClient instanceof io.github.obelisk121.trimodel.provider.CliModelClient)) {
                combinedProgress.accept(ModelProgressEvent.of(
                        ModelProgressEvent.Kind.DELIVERED,
                        String.format(Locale.US, "Delivered %.1f KB to %s (%s) — awaiting response...",
                                (currentRequest.systemPrompt().length() + currentRequest.userPrompt().length()) / 1024.0,
                                currentClient.getProviderType().getShortName(),
                                currentClient.getModelId()),
                        "",
                        0L
                ));
            }

            BooleanSupplier attemptCancel = () -> isGlobalCancelled.getAsBoolean() || handle.manualHealSignal.get();
            lastResponse = currentClient.generate(currentRequest, attemptCancel);
            boolean manualTriggered = handle.manualHealSignal.getAndSet(false);

            if (lastResponse.success() && !manualTriggered) {
                healthyVerifiedProviders.add(currentClient.getProviderType());
                degradedProviders.remove(currentClient.getProviderType());
                handle.phase = DeliveryPhase.COMPLETED;
                handle.latestActivity = "Completed in " + String.format(Locale.US, "%.1fs", lastResponse.latencyMs() / 1000.0);
                handle.clearStreamPreview();
                return new SupervisedOutcome(
                        lastResponse,
                        currentClient.getProviderType(),
                        lastResponse.modelId().isBlank() ? currentClient.getModelId() : lastResponse.modelId(),
                        attemptsUsed,
                        handle.selfHealed,
                        handle.failedOver,
                        healLog.toString()
                );
            }

            FailureClass failureClass = classifyFailure(lastResponse, isGlobalCancelled.getAsBoolean(), manualTriggered);
            if (failureClass == FailureClass.USER_CANCELLED) {
                handle.phase = DeliveryPhase.FAILED;
                handle.latestActivity = "Cancelled by user";
                handle.clearStreamPreview();
                return new SupervisedOutcome(lastResponse, currentClient.getProviderType(), currentClient.getModelId(),
                        attemptsUsed, handle.selfHealed, handle.failedOver, healLog.toString());
            }

            // Do not retry permanent auth / missing-binary errors on the same provider
            if (failureClass == FailureClass.AUTH_OR_MISSING_CLI) {
                break;
            }

            // If we have another same-provider retry available (and user didn't force immediate peer failover on attempt 2)
            if (attempt < maxSameProviderAttempts) {
                handle.selfHealed = true;
                handle.phase = DeliveryPhase.SELF_HEALING;
                String reason = manualTriggered
                        ? "developer triggered manual self-heal"
                        : summarizeShortReason(lastResponse.errorMessage());
                String retryMsg = "Self-Healing '" + stageName + "' (" + currentClient.getProviderType().getShortName()
                        + "): " + reason + " -> retrying with compact anti-crawl request (Attempt "
                        + (attempt + 1) + "/" + totalBudgetAttempts + ")...";
                if (healLog.length() > 0) healLog.append(" | ");
                healLog.append(retryMsg);
                cb.onLog(retryMsg);
                combinedProgress.accept(ModelProgressEvent.withStreamDelta(
                        ModelProgressEvent.Kind.SELF_HEALING,
                        retryMsg,
                        "",
                        "\n[Self-Heal] " + retryMsg + "\n",
                        handle.charsReceived
                ));

                long sleepMs = failureClass == FailureClass.RATE_LIMIT_OR_OVERLOAD
                        ? baseRetryBackoffMs * 2L
                        : baseRetryBackoffMs;
                if (sleepMs > 0 && !manualTriggered) {
                    sleepInterruptibly(sleepMs, isGlobalCancelled);
                }
                currentRequest = attachListener(
                        buildCompactSelfHealedRequest(
                                baseRequest,
                                failureClass,
                                handle.snapshot().streamPreview(),
                                lastResponse != null ? lastResponse.errorMessage() : ""
                        ),
                        combinedProgress
                );
            }
        }

        // Same-provider attempts exhausted -> mark provider degraded for this run
        degradedProviders.add(currentClient.getProviderType());

        // Attempt automatic failover to a healthy peer model if enabled and available!
        if (allowPeerFailover && !isGlobalCancelled.getAsBoolean()) {
            ModelClient peer = pickBestFallbackPeer(currentClient.getProviderType(), excluded);
            if (peer != null) {
                attemptsUsed++;
                handle.selfHealed = true;
                handle.failedOver = true;
                handle.attempt = attemptsUsed;
                handle.activeProvider = peer.getProviderType();
                handle.activeModelId = peer.getModelId();
                handle.phase = DeliveryPhase.FAILOVER;

                String failReason = lastResponse != null ? summarizeShortReason(lastResponse.errorMessage()) : "unreachable";
                String failoverMsg = "Self-Healed via Healthy Peer: " + currentClient.getProviderType().getShortName()
                        + " failed (" + failReason + ") -> failing over '" + stageName + "' to "
                        + peer.getProviderType().getShortName() + " (" + peer.getModelId() + ")...";
                if (healLog.length() > 0) healLog.append(" | ");
                healLog.append(failoverMsg);
                cb.onLog(failoverMsg);
                combinedProgress.accept(ModelProgressEvent.withStreamDelta(
                        ModelProgressEvent.Kind.FAILOVER,
                        failoverMsg,
                        "",
                        "\n[Failover] " + failoverMsg + "\n",
                        handle.charsReceived
                ));

                handle.manualHealSignal.set(false);
                ModelRequest peerReq = attachListener(
                        buildCompactSelfHealedRequest(baseRequest, FailureClass.TIMEOUT_OR_STALL, ""),
                        combinedProgress
                );
                BooleanSupplier peerCancel = () -> isGlobalCancelled.getAsBoolean() || handle.manualHealSignal.get();
                ModelResponse peerResp = peer.generate(peerReq, peerCancel);
                if (peerResp.success()) {
                    healthyVerifiedProviders.add(peer.getProviderType());
                    handle.phase = DeliveryPhase.COMPLETED;
                    handle.latestActivity = "Self-healed via " + peer.getProviderType().getShortName()
                            + " (" + String.format(Locale.US, "%.1fs", peerResp.latencyMs() / 1000.0) + ")";
                    handle.clearStreamPreview();
                    return new SupervisedOutcome(
                            peerResp,
                            peer.getProviderType(),
                            peerResp.modelId().isBlank() ? peer.getModelId() : peerResp.modelId(),
                            attemptsUsed,
                            true,
                            true,
                            healLog.toString()
                    );
                }
                lastResponse = peerResp;
            }
        }

        handle.phase = DeliveryPhase.FAILED;
        String finalErr = lastResponse != null ? summarizeShortReason(lastResponse.errorMessage()) : "Request failed";
        handle.latestActivity = "Failed: " + finalErr;
        handle.clearStreamPreview();
        if (lastResponse == null) {
            lastResponse = ModelResponse.error(currentClient.getProviderType(), currentClient.getModelId(), finalErr, 0);
        }
        return new SupervisedOutcome(
                lastResponse,
                currentClient.getProviderType(),
                currentClient.getModelId(),
                Math.max(1, attemptsUsed),
                handle.selfHealed,
                handle.failedOver,
                healLog.toString()
        );
    }

    private ModelClient pickBestFallbackPeer(ModelProviderType failedProvider, Set<ModelProviderType> excludedProviders) {
        Set<ModelProviderType> excluded = excludedProviders == null ? Set.of() : excludedProviders;
        Collection<ModelClient> candidates = allClients.values();
        // 1. Prefer a peer already verified healthy in this run
        for (ModelClient c : candidates) {
            if (c.getProviderType() != failedProvider
                    && !excluded.contains(c.getProviderType())
                    && healthyVerifiedProviders.contains(c.getProviderType())
                    && !degradedProviders.contains(c.getProviderType())) {
                return c;
            }
        }
        // 2. Otherwise any configured non-degraded peer
        for (ModelClient c : candidates) {
            if (c.getProviderType() != failedProvider
                    && !excluded.contains(c.getProviderType())
                    && !degradedProviders.contains(c.getProviderType())) {
                return c;
            }
        }
        return null;
    }

    public static FailureClass classifyFailure(
            ModelResponse resp,
            boolean globalCancelled,
            boolean manualHealTriggered
    ) {
        if (globalCancelled) {
            return FailureClass.USER_CANCELLED;
        }
        if (manualHealTriggered) {
            return FailureClass.MANUAL_HEAL;
        }
        String err = (resp == null || resp.errorMessage() == null)
                ? ""
                : resp.errorMessage().toLowerCase(Locale.ROOT);
        if (err.equals("cancelled") || err.equals("interrupted")) {
            return FailureClass.USER_CANCELLED;
        }
        if (err.contains("was not found") || err.contains("not installed")
                || err.contains("http 401") || err.contains("http 403")
                || err.contains("unauthorized") || err.contains("invalid x-api-key")
                || err.contains("invalid api key") || err.contains("sign in required")
                || err.contains("not logged in") || err.contains("api key is missing")) {
            return FailureClass.AUTH_OR_MISSING_CLI;
        }
        if (err.contains("429") || err.contains("529") || err.contains("rate limit")
                || err.contains("rate_limit") || err.contains("overloaded")
                || err.contains("too many requests") || err.contains("quota")
                || err.contains("resource_exhausted") || err.contains("capacity")) {
            return FailureClass.RATE_LIMIT_OR_OVERLOAD;
        }
        if (err.contains("timed out") || err.contains("startup stalled")
                || err.contains("max_turns") || err.contains("time limit")) {
            return FailureClass.TIMEOUT_OR_STALL;
        }
        return FailureClass.TRANSIENT_OR_EMPTY;
    }

    /**
     * Adapts a failed/timed-out request into a fast, bounded self-healing request that prevents
     * runaway 20-turn CLI repository crawls and pre-attaches a compact workspace snapshot if needed.
     */
    public static ModelRequest buildCompactSelfHealedRequest(
            ModelRequest original,
            FailureClass reason,
            String partialStreamSoFar
    ) {
        return buildCompactSelfHealedRequest(original, reason, partialStreamSoFar, "");
    }

    public static ModelRequest buildCompactSelfHealedRequest(
            ModelRequest original,
            FailureClass reason,
            String partialStreamSoFar,
            String lastErrorMessage
    ) {
        String errLower = lastErrorMessage == null ? "" : lastErrorMessage.toLowerCase(Locale.ROOT);
        boolean headlessCommandBlocked = errLower.contains("permission that headless mode")
                || errLower.contains("\"command\" permission");

        StringBuilder healedPrompt = new StringBuilder();
        healedPrompt.append("[SELF-HEALING RECOVERY REQUEST]\n");
        if (headlessCommandBlocked) {
            healedPrompt.append("- Headless Permission Recovery: The previous attempt exited early because a tool requested interactive 'command' permission in headless mode.\n")
                    .append("- Strict Tool Rule: Do NOT invoke `run_command`, `Bash`, or any terminal/shell execution tool on this retry — rely strictly on built-in read-only file/search tools (`read_file` / `view_file` / `grep_search` / `find_by_name`) and the inline workspace snapshot below, then emit your complete response directly.\n\n");
        } else if (reason == FailureClass.TIMEOUT_OR_STALL || reason == FailureClass.MANUAL_HEAL) {
            healedPrompt.append("- Notice: The previous attempt timed out or stalled during workspace exploration.\n")
                    .append("- Strict Execution Budget: Do NOT perform broad repo crawls, recursive shell scans, or exhaustive file reads. ")
                    .append("Perform at most 2 targeted file reads if strictly needed, then emit your complete, high-precision response immediately.\n\n");
        } else {
            healedPrompt.append("- Notice: Recovering from a transient model/transport interruption. ")
                    .append("Keep tool usage minimal and produce your complete response directly.\n\n");
        }

        // If a workspace directory was authorized without inline file attachments, attach a compact local snapshot
        // so CLI/failover models already have the key repository files inline without needing multi-turn crawling!
        String workDir = original.workingDirectory();
        if (!workDir.isBlank() && !original.userPrompt().contains("## Attached PyCharm Workspace Context")) {
            try {
                Path p = Path.of(workDir);
                if (Files.isDirectory(p)) {
                    WorkspacePathService.DirectorySnapshot snap =
                            WorkspacePathService.collectDirectorySnapshot(p, 6, 26_000);
                    if (!snap.attachments().isEmpty()) {
                        healedPrompt.append("## Pre-Collected Workspace Snapshot (Inline for Fast Recovery)\n\n");
                        if (!snap.treeMarkdown().isBlank()) {
                            healedPrompt.append(snap.treeMarkdown()).append("\n\n");
                        }
                        for (ContextAttachment att : snap.attachments()) {
                            healedPrompt.append(att.formatForPrompt()).append("\n");
                        }
                        healedPrompt.append("\n");
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (partialStreamSoFar != null && partialStreamSoFar.trim().length() > 180) {
            String trimmedPartial = partialStreamSoFar.trim();
            if (trimmedPartial.length() > 4_000) {
                trimmedPartial = trimmedPartial.substring(trimmedPartial.length() - 4_000);
            }
            healedPrompt.append("## Partial Progress Captured From Prior Attempt (Continue / Complete Cleanly)\n```\n")
                    .append(trimmedPartial)
                    .append("\n```\n\n");
        }

        healedPrompt.append(original.userPrompt());

        return new ModelRequest(
                original.systemPrompt(),
                healedPrompt.toString(),
                original.history(),
                original.maxOutputTokens(),
                original.timeoutSeconds(),
                original.workingDirectory(),
                original.authorizedDirectories(),
                original.allowDirectWorkspaceEdits(),
                original.progressListener()
        );
    }

    private static ModelRequest attachListener(ModelRequest req, Consumer<ModelProgressEvent> listener) {
        return new ModelRequest(
                req.systemPrompt(),
                req.userPrompt(),
                req.history(),
                req.maxOutputTokens(),
                req.timeoutSeconds(),
                req.workingDirectory(),
                req.authorizedDirectories(),
                req.allowDirectWorkspaceEdits(),
                listener
        );
    }

    private static String summarizeShortReason(String err) {
        if (err == null || err.isBlank()) {
            return "empty response";
        }
        String oneLine = err.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.length() <= 120 ? oneLine : oneLine.substring(0, 117) + "...";
    }

    private static void sleepInterruptibly(long totalMs, BooleanSupplier isCancelled) {
        long end = System.currentTimeMillis() + totalMs;
        while (System.currentTimeMillis() < end) {
            if (isCancelled != null && isCancelled.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(Math.min(80L, Math.max(10L, end - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
