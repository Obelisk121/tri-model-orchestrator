package io.github.obelisk121.trimodel.orchestration;

import io.github.obelisk121.trimodel.model.AgentSkillConfig;
import io.github.obelisk121.trimodel.model.ChatMessage;
import io.github.obelisk121.trimodel.model.ContextAttachment;
import io.github.obelisk121.trimodel.model.ModelProgressEvent;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.ModelRequest;
import io.github.obelisk121.trimodel.model.ModelResponse;
import io.github.obelisk121.trimodel.model.OrchestrationListener;
import io.github.obelisk121.trimodel.model.OrchestrationMode;
import io.github.obelisk121.trimodel.model.OrchestrationResult;
import io.github.obelisk121.trimodel.model.ProposedFileChange;
import io.github.obelisk121.trimodel.model.RoleAssignment;
import io.github.obelisk121.trimodel.model.StageResult;
import io.github.obelisk121.trimodel.provider.CliModelClient;
import io.github.obelisk121.trimodel.provider.ModelClient;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-model orchestration engine coordinating Claude, ChatGPT, and Gemini across
 * sequential pipelines, iterative dual-review loops, parallel councils, deep audits,
 * and side-by-side comparisons — with anti-sycophancy, blind peer handoffs,
 * topic-by-topic verification, and contradiction guards.
 */
public final class OrchestrationEngine {

    private static final Pattern VERDICT_PATTERN = Pattern.compile("(?im)^\\s*VERDICT\\s*:\\s*(APPROVE|REVISE)\\b");
    private static final Pattern UNRESOLVED_DEFECT_PATTERN = Pattern.compile("\\[(CRITICAL|MAJOR|DISPUTED)\\]");
    private static final int MAX_PEER_HANDOFF_CHARS = 32_000;

    public record RunOptions(
            OrchestrationMode mode,
            RoleAssignment roles,
            List<ContextAttachment> attachments,
            List<ChatMessage> history,
            int maxReviewRounds,
            boolean councilCrossCritique,
            int maxOutputTokens,
            int timeoutSeconds,
            String customSystemInstructions,
            AgentSkillConfig agentSkills,
            String workingDirectory,
            List<String> authorizedDirectories,
            String workspaceSummaryMarkdown
    ) {
        public RunOptions {
            mode = mode == null ? OrchestrationMode.PIPELINE : mode;
            roles = roles == null ? new RoleAssignment() : roles.copy();
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            history = history == null ? List.of() : List.copyOf(history);
            maxReviewRounds = Math.max(1, Math.min(4, maxReviewRounds));
            maxOutputTokens = maxOutputTokens <= 0 ? 8192 : maxOutputTokens;
            timeoutSeconds = timeoutSeconds <= 0 ? 120 : timeoutSeconds;
            customSystemInstructions = customSystemInstructions == null ? "" : customSystemInstructions;
            agentSkills = agentSkills == null
                    ? AgentSkillConfig.forPreset(AgentSkillConfig.Preset.INDEPENDENT_PRECISE)
                    : agentSkills.copy();
            workingDirectory = workingDirectory == null ? "" : workingDirectory.trim();
            Set<String> dirs = new LinkedHashSet<>();
            if (!workingDirectory.isBlank()) {
                dirs.add(workingDirectory);
            }
            if (authorizedDirectories != null) {
                for (String d : authorizedDirectories) {
                    if (d != null && !d.isBlank()) {
                        dirs.add(d.trim());
                    }
                }
            }
            if (workingDirectory.isBlank() && !dirs.isEmpty()) {
                workingDirectory = dirs.iterator().next();
            }
            authorizedDirectories = List.copyOf(dirs);
            workspaceSummaryMarkdown = workspaceSummaryMarkdown == null ? "" : workspaceSummaryMarkdown;
        }

        public RunOptions(
                OrchestrationMode mode,
                RoleAssignment roles,
                List<ContextAttachment> attachments,
                List<ChatMessage> history,
                int maxReviewRounds,
                boolean councilCrossCritique,
                int maxOutputTokens,
                int timeoutSeconds,
                String customSystemInstructions,
                AgentSkillConfig agentSkills
        ) {
            this(mode, roles, attachments, history, maxReviewRounds, councilCrossCritique,
                    maxOutputTokens, timeoutSeconds, customSystemInstructions, agentSkills,
                    "", List.of(), "");
        }

        public RunOptions(
                OrchestrationMode mode,
                RoleAssignment roles,
                List<ContextAttachment> attachments,
                List<ChatMessage> history,
                int maxReviewRounds,
                boolean councilCrossCritique,
                int maxOutputTokens,
                int timeoutSeconds,
                String customSystemInstructions
        ) {
            this(mode, roles, attachments, history, maxReviewRounds, councilCrossCritique,
                    maxOutputTokens, timeoutSeconds, customSystemInstructions,
                    AgentSkillConfig.forPreset(AgentSkillConfig.Preset.INDEPENDENT_PRECISE),
                    "", List.of(), "");
        }
    }

    public record ApprovalDecision(boolean approved, String developerNotes) {
        public ApprovalDecision {
            developerNotes = developerNotes == null ? "" : developerNotes.trim();
        }

        public static ApprovalDecision approve(String notes) {
            return new ApprovalDecision(true, notes);
        }

        public static ApprovalDecision reject() {
            return new ApprovalDecision(false, "");
        }
    }

    @FunctionalInterface
    public interface ApprovalGate {
        ApprovalDecision awaitApproval(String gateTitle, StageResult planStage, String planMarkdown);
    }

    private final Map<ModelProviderType, ModelClient> clients;
    private final int maxSelfHealSameProviderAttempts;
    private final long selfHealBackoffMs;
    private volatile SelfHealingSupervisor activeSupervisor;

    public OrchestrationEngine(Map<ModelProviderType, ModelClient> clients) {
        this(clients, 2, 1400L);
    }

    public OrchestrationEngine(
            Map<ModelProviderType, ModelClient> clients,
            int maxSelfHealSameProviderAttempts,
            long selfHealBackoffMs
    ) {
        this.clients = new EnumMap<>(ModelProviderType.class);
        if (clients != null) {
            this.clients.putAll(clients);
        }
        this.maxSelfHealSameProviderAttempts = Math.max(1, maxSelfHealSameProviderAttempts);
        this.selfHealBackoffMs = Math.max(0L, selfHealBackoffMs);
        this.activeSupervisor = new SelfHealingSupervisor(
                this.clients, this.maxSelfHealSameProviderAttempts, this.selfHealBackoffMs);
    }

    public SelfHealingSupervisor getActiveSupervisor() {
        return activeSupervisor;
    }

    public OrchestrationResult execute(
            String userPrompt,
            RunOptions options,
            OrchestrationListener listener,
            BooleanSupplier isCancelled
    ) {
        return execute(userPrompt, options, listener, isCancelled, null);
    }

    public OrchestrationResult execute(
            String userPrompt,
            RunOptions options,
            OrchestrationListener listener,
            BooleanSupplier isCancelled,
            ApprovalGate approvalGate
    ) {
        OrchestrationListener cb = listener == null ? OrchestrationListener.NO_OP : listener;
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        long startNanos = System.nanoTime();

        if (userPrompt == null || userPrompt.isBlank()) {
            String err = "Prompt cannot be empty.";
            cb.onFailed(err);
            return emptyError(options.mode(), "", err, 0);
        }

        if (clients.isEmpty()) {
            String err = "No AI models are configured and enabled. Open Sign In or Settings -> Tools -> Tri-Model AI Orchestrator "
                    + "to connect Claude, ChatGPT, and Gemini.";
            cb.onFailed(err);
            return emptyError(options.mode(), userPrompt, err, 0);
        }

        this.activeSupervisor = new SelfHealingSupervisor(
                this.clients, this.maxSelfHealSameProviderAttempts, this.selfHealBackoffMs);

        List<StageResult> stages = Collections.synchronizedList(new ArrayList<>());
        String contextBlock = fullContextBlock(options);
        String basePromptWithContext = buildBaseUserPrompt(userPrompt, contextBlock);

        ExecutorService pool = Executors.newFixedThreadPool(Math.min(3, Math.max(1, clients.size())), r -> {
            Thread t = new Thread(r, "TriModel-Worker");
            t.setDaemon(true);
            return t;
        });

        try {
            String finalOutput = switch (options.mode()) {
                case PIPELINE -> runPipeline(userPrompt, basePromptWithContext, options, stages, cb, cancel, approvalGate);
                case ITERATIVE_LOOP -> runIterativeLoop(userPrompt, basePromptWithContext, options, stages, cb, cancel, pool);
                case PARALLEL_COUNCIL -> runParallelCouncil(userPrompt, basePromptWithContext, options, stages, cb, cancel, pool);
                case DEEP_ANALYSIS -> runDeepAnalysis(userPrompt, basePromptWithContext, options, stages, cb, cancel, pool);
                case SIDE_BY_SIDE -> runSideBySide(basePromptWithContext, options, stages, cb, cancel, pool);
            };

            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            long totalIn = 0;
            long totalOut = 0;
            List<String> errors = new ArrayList<>();
            List<StageResult> snapshot;
            synchronized (stages) {
                snapshot = new ArrayList<>(stages);
            }
            for (StageResult s : snapshot) {
                if (s.response() != null) {
                    totalIn += s.response().inputTokens();
                    totalOut += s.response().outputTokens();
                    if (!s.response().success() && !s.response().errorMessage().isBlank()) {
                        errors.add(s.stageName() + " (" + s.provider().getShortName() + "): " + s.response().errorMessage());
                    }
                }
            }

            List<ProposedFileChange> proposedChanges = extractChangesFromResult(finalOutput, snapshot);
            boolean wasCancelled = cancel.getAsBoolean();
            String errorSummary = errors.isEmpty() ? "" : String.join("\n", errors);

            OrchestrationResult result = new OrchestrationResult(
                    options.mode(),
                    userPrompt,
                    snapshot,
                    finalOutput,
                    proposedChanges,
                    elapsedMs,
                    totalIn,
                    totalOut,
                    wasCancelled,
                    errorSummary
            );
            cb.onCompleted(result);
            return result;
        } catch (Exception e) {
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            String msg = "Orchestration error: " + e.getMessage();
            cb.onFailed(msg);
            return emptyError(options.mode(), userPrompt, msg, elapsedMs);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Executes an explicit developer-approved Coder implementation pass on any reviewed plan, audit,
     * council synthesis, or stage output, producing complete ready-to-apply file changes.
     */
    public OrchestrationResult executeApprovedCoderPass(
            String originalTaskPrompt,
            String approvedOutputMarkdown,
            String developerApprovalNotes,
            RunOptions options,
            OrchestrationListener listener,
            BooleanSupplier isCancelled
    ) {
        return executeApprovedCoderPass(
                originalTaskPrompt,
                approvedOutputMarkdown,
                developerApprovalNotes,
                options,
                listener,
                isCancelled,
                false,
                null
        );
    }

    /**
     * Executes an explicit developer-approved Coder implementation pass, optionally operating directly
     * inside an isolated Git worktree with real-time file/tool progress event streaming.
     */
    public OrchestrationResult executeApprovedCoderPass(
            String originalTaskPrompt,
            String approvedOutputMarkdown,
            String developerApprovalNotes,
            RunOptions options,
            OrchestrationListener listener,
            BooleanSupplier isCancelled,
            boolean allowDirectWorktreeEdits,
            Consumer<ModelProgressEvent> progressListener
    ) {
        OrchestrationListener cb = listener == null ? OrchestrationListener.NO_OP : listener;
        BooleanSupplier cancel = isCancelled == null ? () -> false : isCancelled;
        long startNanos = System.nanoTime();

        if (approvedOutputMarkdown == null || approvedOutputMarkdown.isBlank()) {
            String err = "Approved output is empty — nothing for Coder to implement.";
            cb.onFailed(err);
            return emptyError(options.mode(), originalTaskPrompt == null ? "" : originalTaskPrompt, err, 0);
        }
        if (clients.isEmpty()) {
            String err = "No AI models are configured and enabled.";
            cb.onFailed(err);
            return emptyError(options.mode(), originalTaskPrompt == null ? "" : originalTaskPrompt, err, 0);
        }

        this.activeSupervisor = new SelfHealingSupervisor(
                this.clients, this.maxSelfHealSameProviderAttempts, this.selfHealBackoffMs);

        List<StageResult> stages = Collections.synchronizedList(new ArrayList<>());
        ModelClient coder = resolveClient(options.roles().getCoder(), "Approved Coder", cb);
        boolean cliDirectEdits = allowDirectWorktreeEdits
                && (coder instanceof CliModelClient)
                && !coder.getModelId().startsWith("cli:agy")
                && !options.workingDirectory().isBlank();

        StringBuilder prompt = new StringBuilder();
        if (originalTaskPrompt != null && !originalTaskPrompt.isBlank()) {
            prompt.append("## Original Developer Task\n").append(originalTaskPrompt.trim()).append("\n\n");
        }
        String ctx = PromptTemplates.buildFullContextBlock(
                options.attachments(),
                options.workingDirectory(),
                options.authorizedDirectories(),
                options.workspaceSummaryMarkdown(),
                cliDirectEdits
        );
        if (!ctx.isBlank()) {
            prompt.append(ctx.trim()).append("\n\n");
        }
        prompt.append("## Developer-Approved Output / Specification to Implement\n")
                .append(compactPeerHandoff(approvedOutputMarkdown.trim()))
                .append("\n");
        if (developerApprovalNotes != null && !developerApprovalNotes.isBlank()) {
            prompt.append("\n## Additional Developer Approval Instructions\n")
                    .append(developerApprovalNotes.trim())
                    .append("\n");
        }

        String sysPrompt = cliDirectEdits
                ? PromptTemplates.approvedCoderWorktreeImplementationSystem(
                options.agentSkills(), options.customSystemInstructions())
                : PromptTemplates.approvedCoderImplementationSystem(
                options.agentSkills(), options.customSystemInstructions());

        StageResult coderStage = runStage(
                "approved-coder-impl",
                "Approved Output -> Coder Implementation",
                cliDirectEdits
                        ? "Applies surgical edits directly inside isolated Git worktree"
                        : "Implements developer-approved changes across workspace files",
                coder,
                sysPrompt,
                prompt.toString(),
                options.history(),
                options,
                stages,
                cb,
                cancel,
                cliDirectEdits,
                progressListener
        );

        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        long totalIn = coderStage.response() != null ? coderStage.response().inputTokens() : 0L;
        long totalOut = coderStage.response() != null ? coderStage.response().outputTokens() : 0L;
        String finalOut = coderStage.isSuccess() ? coderStage.response().content() : "";
        String errSummary = (!coderStage.isSuccess() && coderStage.response() != null)
                ? coderStage.response().errorMessage()
                : "";
        List<StageResult> snapshot = new ArrayList<>(stages);
        List<ProposedFileChange> changes = extractChangesFromResult(finalOut, snapshot);

        OrchestrationResult result = new OrchestrationResult(
                options.mode(),
                originalTaskPrompt == null ? "Implement approved output" : originalTaskPrompt,
                snapshot,
                finalOut,
                changes,
                elapsedMs,
                totalIn,
                totalOut,
                cancel.getAsBoolean(),
                errSummary
        );
        cb.onCompleted(result);
        return result;
    }

    private String runPipeline(
            String rawPrompt,
            String basePromptWithContext,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel,
            ApprovalGate approvalGate
    ) {
        RoleAssignment roles = options.roles();
        AgentSkillConfig skills = options.agentSkills();
        ModelClient architect = resolveClient(roles.getArchitect(), "Architect", cb);
        ModelClient coder = resolveClient(roles.getCoder(), "Coder", cb);
        ModelClient reviewer = resolveClient(roles.getReviewer(), "Reviewer", cb);
        ModelClient finalizer = resolveClient(roles.getSynthesizer(), "Finalizer", cb);

        // Stage 1: Architect
        StageResult s1 = runStage(
                "pipeline-1-architect",
                "1. Architecture & Plan",
                "Independently analyzes requirements & designs blueprint",
                architect,
                PromptTemplates.architectSystem(skills, options.customSystemInstructions()),
                basePromptWithContext,
                options.history(),
                options,
                stages,
                cb,
                cancel
        );
        if (cancel.getAsBoolean()) return cancelledSummary(stages);

        String approvalNotesBlock = "";
        if (approvalGate != null && s1.isSuccess()) {
            cb.onLog("Waiting for developer approval of Architecture & Plan before Coder modifies code...");
            ApprovalDecision decision = approvalGate.awaitApproval(
                    "Approve Architecture & Plan before Coder writes code",
                    s1,
                    s1.response().content()
            );
            if (cancel.getAsBoolean()) {
                return cancelledSummary(stages);
            }
            if (decision == null || !decision.approved()) {
                cb.onLog("Developer paused/declined Coder stage at approval gate.");
                return "## Architecture & Plan (Paused Before Coder Implementation)\n\n" + s1.response().content();
            }
            cb.onLog("Developer approved plan — dispatching to Coder (" + coder.getProviderType().getShortName() + ")...");
            if (!decision.developerNotes().isBlank()) {
                approvalNotesBlock = "\n\n## Developer Approval Directives for Coder\n" + decision.developerNotes();
            }
        }

        // Stage 2: Coder (audits Architect's blueprint independently before coding)
        String archLabel = peerLabel(s1.provider(), "Prior Agent (Architect)", skills);
        String coderPrompt = basePromptWithContext
                + (s1.isSuccess() ? "\n\n## Architecture Blueprint (from " + archLabel + " — approved for implementation)\n"
                + s1.response().content() : "")
                + approvalNotesBlock;
        StageResult s2 = runStage(
                "pipeline-2-coder",
                "2. Independent Verification & Implementation",
                "Audits blueprint topics & writes complete code",
                coder,
                PromptTemplates.coderSystem(skills, s1.isSuccess(), options.customSystemInstructions()),
                coderPrompt,
                options.history(),
                options,
                stages,
                cb,
                cancel
        );
        if (cancel.getAsBoolean()) return cancelledSummary(stages);
        if (!s2.isSuccess()) {
            return s1.isSuccess()
                    ? "Coder stage failed (" + s2.response().errorMessage() + "). Architecture plan:\n\n" + s1.response().content()
                    : "Pipeline failed during Architecture and Implementation stages.";
        }

        // Stage 3: Independent Reviewer (blind peer labels when enabled)
        String coderLabel = peerLabel(s2.provider(), "Prior Agent (Coder)", skills);
        String reviewPrompt = "## Original Developer Request\n" + rawPrompt + "\n\n"
                + fullContextBlock(options)
                + (s1.isSuccess() ? "\n## Architecture Blueprint (" + archLabel + ")\n" + s1.response().content() + "\n" : "")
                + approvalNotesBlock
                + "\n## Proposed Implementation (" + coderLabel + ")\n"
                + s2.response().content();
        StageResult s3 = runStage(
                "pipeline-3-reviewer",
                "3. Independent Adversarial Review",
                "Audits every topic for bugs, edge cases, security & precision",
                reviewer,
                PromptTemplates.reviewerSystem(skills, options.customSystemInstructions()),
                reviewPrompt,
                List.of(),
                options,
                stages,
                cb,
                cancel
        );
        if (cancel.getAsBoolean()) return cancelledSummary(stages);

        // Stage 4: Independent Finalizer / Arbiter
        String reviewerLabel = peerLabel(s3.provider(), "Prior Agent (Reviewer)", skills);
        String finalizerPrompt = "## Original Developer Request\n" + rawPrompt + "\n\n"
                + fullContextBlock(options)
                + (s1.isSuccess() ? "\n## Architecture Blueprint (" + archLabel + ")\n" + s1.response().content() + "\n" : "")
                + approvalNotesBlock
                + "\n## Implementation (" + coderLabel + ")\n" + s2.response().content() + "\n"
                + (s3.isSuccess() ? "\n## Independent Review (" + reviewerLabel + ")\n" + s3.response().content() : "");
        StageResult s4 = runStage(
                "pipeline-4-finalizer",
                "4. Final Adjudication & Verified Code",
                "Independently resolves disagreements & produces final code",
                finalizer,
                PromptTemplates.finalizerSystem(skills, options.customSystemInstructions()),
                finalizerPrompt,
                List.of(),
                options,
                stages,
                cb,
                cancel
        );

        return s4.isSuccess() ? s4.response().content() : s2.response().content();
    }

    private String runIterativeLoop(
            String rawPrompt,
            String basePromptWithContext,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel,
            ExecutorService pool
    ) {
        AgentSkillConfig skills = options.agentSkills();
        ModelClient coder = resolveClient(options.roles().getCoder(), "Coder", cb);
        List<ModelClient> reviewers = pickReviewersExcluding(coder.getProviderType(), cb);

        // Round 1: Initial Implementation
        StageResult codeStage = runStage(
                "loop-r1-code",
                "Round 1: Implementation",
                "Initial code authoring",
                coder,
                PromptTemplates.coderSystem(skills, false, options.customSystemInstructions()),
                basePromptWithContext,
                options.history(),
                options,
                stages,
                cb,
                cancel
        );
        if (cancel.getAsBoolean() || !codeStage.isSuccess()) {
            return codeStage.isSuccess() ? codeStage.response().content() : cancelledSummary(stages);
        }

        String currentCode = codeStage.response().content();
        int maxRounds = options.maxReviewRounds();

        for (int round = 1; round <= maxRounds; round++) {
            if (cancel.getAsBoolean()) return cancelledSummary(stages);

            final int currentRound = round;
            final String codeSnapshot = currentCode;

            // Parallel dual review by the other two models (blind to each other and to model brand)
            List<CompletableFuture<StageResult>> reviewFutures = new ArrayList<>();
            for (int idx = 0; idx < reviewers.size(); idx++) {
                ModelClient revClient = reviewers.get(idx);
                String focus = (idx == 0)
                        ? "Functional Correctness, Boundary Conditions, Edge Cases, Typing & Tests"
                        : "Security, Concurrency, Error Handling, Architecture & Algorithmic Performance";
                String stageId = "loop-r" + currentRound + "-review-" + (idx + 1);
                String stageName = "Round " + currentRound + ": Independent Review (" + (idx == 0 ? "Correctness" : "Security & Arch") + ")";
                String reviewInput = "## Developer Request\n" + rawPrompt + "\n\n"
                        + fullContextBlock(options)
                        + "\n## Implementation Under Review (Round " + currentRound + ")\n" + codeSnapshot;

                reviewFutures.add(CompletableFuture.supplyAsync(() -> runStage(
                        stageId,
                        stageName,
                        focus,
                        revClient,
                        PromptTemplates.dualReviewerSystem(focus, skills, options.customSystemInstructions()),
                        reviewInput,
                        List.of(),
                        options,
                        stages,
                        cb,
                        cancel
                ), pool));
            }

            List<StageResult> roundReviews = new ArrayList<>();
            for (CompletableFuture<StageResult> f : reviewFutures) {
                roundReviews.add(f.join());
            }

            if (cancel.getAsBoolean()) return cancelledSummary(stages);

            boolean needsRevision = false;
            for (StageResult r : roundReviews) {
                if (!r.isSuccess()) continue;
                if ("REVISE".equalsIgnoreCase(r.verdict())) {
                    needsRevision = true;
                } else if (skills.noBlindAgreement && hasUnresolvedDefects(r.response().content())) {
                    // Anti-rubber-stamp guard: reviewer flagged CRITICAL/MAJOR/DISPUTED defects yet wrote APPROVE
                    needsRevision = true;
                    cb.onLog("Anti-sycophancy guard: " + r.provider().getShortName()
                            + " flagged [CRITICAL]/[MAJOR]/[DISPUTED] findings despite APPROVE — enforcing refinement pass.");
                }
            }

            if (!needsRevision) {
                cb.onLog("All independent reviewers verified and approved implementation after Round " + round + ".");
                return buildApprovedLoopSummary(currentCode, roundReviews, round);
            }

            if (round >= maxRounds) {
                cb.onLog("Reached max review rounds (" + maxRounds + "); performing final refinement pass.");
            } else {
                cb.onLog("Independent reviewers flagged issues in Round " + round + "; running refinement...");
            }

            StringBuilder refinePrompt = new StringBuilder();
            refinePrompt.append("## Developer Request\n").append(rawPrompt).append("\n\n");
            refinePrompt.append(fullContextBlock(options));
            refinePrompt.append("\n## Your Previous Implementation (Round ").append(round).append(")\n")
                    .append(currentCode).append("\n\n");
            refinePrompt.append("## Independent Peer Reviews (Evaluate Each Finding Critically — Accept Valid Fixes, Reject False Positives)\n");
            for (int rIdx = 0; rIdx < roundReviews.size(); rIdx++) {
                StageResult r = roundReviews.get(rIdx);
                if (r.isSuccess()) {
                    String revLabel = peerLabel(r.provider(), "Peer Reviewer " + (rIdx + 1), skills);
                    refinePrompt.append("### ").append(r.stageName())
                            .append(" [").append(revLabel).append(" - ").append(r.verdict()).append("]\n")
                            .append(r.response().content()).append("\n\n");
                }
            }

            StageResult refined = runStage(
                    "loop-r" + (round + 1) + "-refine",
                    "Round " + (round + 1) + ": Critical Refinement",
                    "Independently adjudicates & fixes dual-reviewer findings",
                    coder,
                    PromptTemplates.coderRefinementSystem(skills, options.customSystemInstructions()),
                    refinePrompt.toString(),
                    List.of(),
                    options,
                    stages,
                    cb,
                    cancel
            );
            if (refined.isSuccess()) {
                currentCode = refined.response().content();
            }
        }

        return currentCode;
    }

    private String runParallelCouncil(
            String rawPrompt,
            String basePromptWithContext,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel,
            ExecutorService pool
    ) {
        AgentSkillConfig skills = options.agentSkills();
        List<ModelClient> members = new ArrayList<>(clients.values());

        // Round 1: All configured models answer strictly independently in parallel
        List<CompletableFuture<StageResult>> round1Futures = new ArrayList<>();
        for (ModelClient client : members) {
            round1Futures.add(CompletableFuture.supplyAsync(() -> runStage(
                    "council-r1-" + client.getProviderType().name().toLowerCase(),
                    "Council Proposal: " + client.getProviderType().getShortName(),
                    "Independent first-principles proposal",
                    client,
                    PromptTemplates.councilMemberSystem(client.getProviderType().getFullName(), skills, options.customSystemInstructions()),
                    basePromptWithContext,
                    options.history(),
                    options,
                    stages,
                    cb,
                    cancel
            ), pool));
        }

        Map<ModelProviderType, StageResult> proposals = new LinkedHashMap<>();
        for (CompletableFuture<StageResult> f : round1Futures) {
            StageResult sr = f.join();
            proposals.put(sr.provider(), sr);
        }

        if (cancel.getAsBoolean()) return cancelledSummary(stages);

        long successfulProposals = proposals.values().stream().filter(StageResult::isSuccess).count();
        if (successfulProposals == 0) {
            return "All council models failed. Check the Timeline tab and Sign In / Settings -> Test Connection.";
        }

        // Assign stable blind labels (Proposal A, Proposal B, Proposal C) across Round 2 & Round 3
        Map<ModelProviderType, String> blindAliases = assignBlindAliases(proposals.keySet(), "Proposal");

        // Round 2 (optional): Parallel Adversarial Cross-Critique with anonymized peer labels
        Map<ModelProviderType, StageResult> critiques = new LinkedHashMap<>();
        if (options.councilCrossCritique() && successfulProposals >= 2) {
            List<CompletableFuture<StageResult>> round2Futures = new ArrayList<>();
            for (ModelClient client : members) {
                StageResult own = proposals.get(client.getProviderType());
                if (own == null || !own.isSuccess()) continue;

                StringBuilder peerBundle = new StringBuilder();
                peerBundle.append("## Original Developer Request\n").append(rawPrompt).append("\n\n");
                peerBundle.append(fullContextBlock(options)).append("\n");
                peerBundle.append("## Your Initial Proposal (")
                        .append(peerLabel(client.getProviderType(), blindAliases.get(client.getProviderType()), skills))
                        .append(")\n").append(own.response().content()).append("\n\n");
                peerBundle.append("## Independent Peer Proposals to Scrutinize Topic-by-Topic\n");
                for (StageResult other : proposals.values()) {
                    if (other.provider() != client.getProviderType() && other.isSuccess()) {
                        String otherLabel = peerLabel(other.provider(), blindAliases.get(other.provider()), skills);
                        peerBundle.append("### ").append(otherLabel).append("\n")
                                .append(other.response().content()).append("\n\n");
                    }
                }

                round2Futures.add(CompletableFuture.supplyAsync(() -> runStage(
                        "council-r2-" + client.getProviderType().name().toLowerCase(),
                        "Adversarial Critique: " + client.getProviderType().getShortName(),
                        "Audits each peer topic independently & challenges flaws",
                        client,
                        PromptTemplates.councilCritiqueSystem(client.getProviderType().getFullName(), skills, options.customSystemInstructions()),
                        peerBundle.toString(),
                        List.of(),
                        options,
                        stages,
                        cb,
                        cancel
                ), pool));
            }
            for (CompletableFuture<StageResult> f : round2Futures) {
                StageResult sr = f.join();
                critiques.put(sr.provider(), sr);
            }
        }

        if (cancel.getAsBoolean()) return cancelledSummary(stages);

        // Round 3: Chair Adjudication (blind labels when enabled)
        ModelClient chair = resolveClient(options.roles().getSynthesizer(), "Council Chair", cb);
        StringBuilder synthesisInput = new StringBuilder();
        synthesisInput.append("## Original Developer Request\n").append(rawPrompt).append("\n\n");
        synthesisInput.append(fullContextBlock(options)).append("\n");
        synthesisInput.append("## Round 1 Independent Proposals\n");
        for (StageResult prop : proposals.values()) {
            if (prop.isSuccess()) {
                String label = skills.anonymizedBlindReview
                        ? blindAliases.get(prop.provider())
                        : prop.provider().getFullName() + " (" + prop.modelId() + ")";
                synthesisInput.append("### ").append(label).append("\n")
                        .append(prop.response().content()).append("\n\n");
            }
        }
        if (!critiques.isEmpty()) {
            synthesisInput.append("## Round 2 Independent Cross-Critiques\n");
            for (StageResult crit : critiques.values()) {
                if (crit.isSuccess()) {
                    String label = skills.anonymizedBlindReview
                            ? "Critique by Author of " + blindAliases.get(crit.provider())
                            : "Critique by " + crit.provider().getFullName();
                    synthesisInput.append("### ").append(label).append("\n")
                            .append(crit.response().content()).append("\n\n");
                }
            }
        }

        StageResult chairStage = runStage(
                "council-r3-chair",
                "Chair Adjudication (" + chair.getProviderType().getShortName() + ")",
                "Adjudicates every contested topic & builds verified code",
                chair,
                PromptTemplates.councilChairSystem(skills, options.customSystemInstructions()),
                synthesisInput.toString(),
                List.of(),
                options,
                stages,
                cb,
                cancel
        );

        if (chairStage.isSuccess()) {
            return chairStage.response().content();
        }
        return proposals.values().stream()
                .filter(StageResult::isSuccess)
                .map(s -> s.response().content())
                .findFirst()
                .orElse("Council synthesis failed.");
    }

    private String runDeepAnalysis(
            String rawPrompt,
            String basePromptWithContext,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel,
            ExecutorService pool
    ) {
        AgentSkillConfig skills = options.agentSkills();
        List<ModelClient> active = new ArrayList<>(clients.values());
        String[][] lenses = new String[][]{
                {
                        "Correctness, Bugs & Type Safety",
                        "- Logic bugs, boundary conditions, None/null hazards, off-by-one errors\n"
                                + "- Type safety, schema/API contract mismatches, broken invariants\n"
                                + "- Subtle Python/runtime pitfalls (mutable defaults, late binding, encoding)"
                },
                {
                        "Security, Reliability & Error Handling",
                        "- Injection, unsafe deserialization, path traversal, auth/secret leaks\n"
                                + "- Exception handling, resource leaks, timeouts, retry safety\n"
                                + "- Concurrency, async race conditions, transaction/data integrity"
                },
                {
                        "Architecture, Performance & Maintainability",
                        "- Algorithmic complexity, N+1 queries, memory spikes, I/O bottlenecks\n"
                                + "- Modularity, coupling, cohesion, API ergonomics, readability\n"
                                + "- Testability gaps and concrete refactoring opportunities"
                }
        };

        List<CompletableFuture<StageResult>> futures = new ArrayList<>();
        for (int i = 0; i < lenses.length; i++) {
            final int lensIdx = i;
            ModelClient assigned = active.get(lensIdx % active.size());
            String lensTitle = lenses[lensIdx][0];
            String lensChecks = lenses[lensIdx][1];

            futures.add(CompletableFuture.supplyAsync(() -> runStage(
                    "audit-lens-" + (lensIdx + 1),
                    "Audit: " + lensTitle,
                    lensTitle,
                    assigned,
                    PromptTemplates.deepAuditLensSystem(lensTitle, lensChecks, skills, options.customSystemInstructions()),
                    basePromptWithContext,
                    options.history(),
                    options,
                    stages,
                    cb,
                    cancel
            ), pool));
        }

        List<StageResult> audits = new ArrayList<>();
        for (CompletableFuture<StageResult> f : futures) {
            audits.add(f.join());
        }

        if (cancel.getAsBoolean()) return cancelledSummary(stages);

        long successfulAudits = audits.stream().filter(StageResult::isSuccess).count();
        if (successfulAudits == 0) {
            return "All audit models failed or timed out. Check the Timeline tab for details.";
        }

        ModelClient synth = resolveClient(options.roles().getSynthesizer(), "Audit Synthesizer", cb);
        StringBuilder synthPrompt = new StringBuilder();
        synthPrompt.append("## Analysis Request\n").append(rawPrompt).append("\n\n");
        synthPrompt.append(fullContextBlock(options)).append("\n");
        synthPrompt.append("## Independent Audits to Cross-Verify Against the Source Code\n");
        for (int idx = 0; idx < audits.size(); idx++) {
            StageResult a = audits.get(idx);
            if (a.isSuccess()) {
                String auditorLabel = peerLabel(a.provider(), "Independent Auditor " + (char) ('A' + idx), skills);
                synthPrompt.append("### ").append(a.stageName())
                        .append(" [").append(auditorLabel).append("]\n")
                        .append(compactPeerHandoff(a.response().content())).append("\n\n");
            }
        }

        StageResult report = runStage(
                "audit-synthesis",
                "Verified Tri-Model Audit Report",
                "Cross-checks auditor claims, filters false positives & prioritizes fixes",
                synth,
                PromptTemplates.deepAuditSynthesizerSystem(skills, options.customSystemInstructions()),
                synthPrompt.toString(),
                List.of(),
                options,
                stages,
                cb,
                cancel
        );

        if (report.isSuccess()) {
            return report.response().content();
        }
        StringBuilder fallback = new StringBuilder();
        for (StageResult a : audits) {
            if (a.isSuccess()) {
                fallback.append("## ").append(a.stageName()).append(" (").append(a.provider().getShortName()).append(")\n\n")
                        .append(a.response().content()).append("\n\n");
            }
        }
        return fallback.toString();
    }

    private String runSideBySide(
            String basePromptWithContext,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel,
            ExecutorService pool
    ) {
        AgentSkillConfig skills = options.agentSkills();
        List<CompletableFuture<StageResult>> futures = new ArrayList<>();
        for (ModelClient client : clients.values()) {
            futures.add(CompletableFuture.supplyAsync(() -> runStage(
                    "compare-" + client.getProviderType().name().toLowerCase(),
                    client.getProviderType().getFullName(),
                    "Parallel independent response",
                    client,
                    PromptTemplates.directCompareSystem(skills, options.customSystemInstructions()),
                    basePromptWithContext,
                    options.history(),
                    options,
                    stages,
                    cb,
                    cancel
            ), pool));
        }

        List<StageResult> results = new ArrayList<>();
        for (CompletableFuture<StageResult> f : futures) {
            results.add(f.join());
        }

        StringBuilder sb = new StringBuilder();
        sb.append("# Side-by-Side Comparison\n\n");
        sb.append("| Model | Status | Latency | Tokens |\n");
        sb.append("| :--- | :--- | :--- | :--- |\n");
        for (StageResult sr : results) {
            String status = sr.isSuccess() ? "OK" : "FAILED";
            String latency = sr.response() != null ? sr.response().latencyMs() + " ms" : "-";
            String tokens = sr.response() != null ? sr.response().totalTokens() + "" : "-";
            sb.append("| **").append(sr.provider().getFullName()).append("** (`").append(sr.modelId()).append("`) | ")
                    .append(status).append(" | ").append(latency).append(" | ").append(tokens).append(" |\n");
        }
        sb.append("\n---\n\n");
        for (StageResult sr : results) {
            sb.append("## ").append(sr.provider().getFullName()).append(" (`").append(sr.modelId()).append("`)\n\n");
            if (sr.isSuccess()) {
                sb.append(sr.response().content()).append("\n\n");
            } else {
                sb.append("> **Error:** ").append(sr.response() != null ? sr.response().errorMessage() : "Unknown error").append("\n\n");
            }
        }
        return sb.toString();
    }

    private StageResult runStage(
            String stageId,
            String stageName,
            String roleDescription,
            ModelClient client,
            String systemPrompt,
            String userPrompt,
            List<ChatMessage> history,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel
    ) {
        return runStage(
                stageId,
                stageName,
                roleDescription,
                client,
                systemPrompt,
                userPrompt,
                history,
                options,
                stages,
                cb,
                cancel,
                false,
                null
        );
    }

    private StageResult runStage(
            String stageId,
            String stageName,
            String roleDescription,
            ModelClient client,
            String systemPrompt,
            String userPrompt,
            List<ChatMessage> history,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel,
            boolean allowDirectWorkspaceEdits,
            Consumer<ModelProgressEvent> progressListener
    ) {
        cb.onStageStarted(stageId, stageName, client.getProviderType(), client.getModelId());
        ModelRequest req = new ModelRequest(
                systemPrompt,
                userPrompt,
                history,
                options.maxOutputTokens(),
                options.timeoutSeconds(),
                options.workingDirectory(),
                options.authorizedDirectories(),
                allowDirectWorkspaceEdits,
                progressListener
        );

        SelfHealingSupervisor sup = this.activeSupervisor;
        if (sup == null) {
            sup = new SelfHealingSupervisor(this.clients, this.maxSelfHealSameProviderAttempts, this.selfHealBackoffMs);
            this.activeSupervisor = sup;
        }
        boolean allowPeerFailover = options.mode() != OrchestrationMode.SIDE_BY_SIDE;
        SelfHealingSupervisor.SupervisedOutcome supervised = sup.executeSupervised(
                stageId,
                stageName,
                client,
                req,
                allowPeerFailover,
                cb,
                progressListener,
                cancel
        );

        ModelResponse resp = supervised.response();
        String verdict = resp.success() ? parseVerdict(resp.content()) : "";
        StageResult.Status status = resp.success() ? StageResult.Status.COMPLETED : StageResult.Status.FAILED;

        String effectiveRoleDesc = roleDescription;
        if (supervised.failedOver()) {
            effectiveRoleDesc = roleDescription + " [Self-healed via " + supervised.effectiveProvider().getShortName() + "]";
        } else if (supervised.selfHealed()) {
            effectiveRoleDesc = roleDescription + " [Self-healed on retry " + supervised.attemptsUsed() + "]";
        }

        StageResult result = new StageResult(
                stageId,
                stageName,
                effectiveRoleDesc,
                supervised.effectiveProvider(),
                supervised.effectiveModelId(),
                status,
                resp,
                verdict
        );
        stages.add(result);
        cb.onStageCompleted(result);
        return result;
    }

    private static String peerLabel(ModelProviderType provider, String blindAlias, AgentSkillConfig skills) {
        if (skills != null && skills.anonymizedBlindReview) {
            return blindAlias;
        }
        return provider.getFullName();
    }

    private static Map<ModelProviderType, String> assignBlindAliases(
            Iterable<ModelProviderType> providers,
            String prefix
    ) {
        Map<ModelProviderType, String> map = new EnumMap<>(ModelProviderType.class);
        char letter = 'A';
        for (ModelProviderType p : providers) {
            map.put(p, prefix + " " + letter);
            letter++;
        }
        return map;
    }

    public static boolean hasUnresolvedDefects(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        return UNRESOLVED_DEFECT_PATTERN.matcher(content).find();
    }

    private ModelClient resolveClient(ModelProviderType preferred, String roleName, OrchestrationListener cb) {
        ModelClient direct = clients.get(preferred);
        if (direct != null) {
            return direct;
        }
        ModelClient fallback = clients.values().iterator().next();
        cb.onLog("Note: " + preferred.getShortName() + " is not ready for role '" + roleName
                + "'; falling back to " + fallback.getProviderType().getShortName() + ".");
        return fallback;
    }

    private List<ModelClient> pickReviewersExcluding(ModelProviderType coderProvider, OrchestrationListener cb) {
        List<ModelClient> others = new ArrayList<>();
        for (ModelProviderType type : ModelProviderType.values()) {
            if (type != coderProvider && clients.containsKey(type)) {
                others.add(clients.get(type));
            }
        }
        if (others.isEmpty()) {
            ModelClient self = clients.get(coderProvider);
            cb.onLog("Only one provider configured; using " + self.getProviderType().getShortName() + " for self-review.");
            others.add(self);
        }
        return others;
    }

    private static List<ProposedFileChange> extractChangesFromResult(String finalOutput, List<StageResult> stages) {
        List<ProposedFileChange> primary = CodeChangeExtractor.extract(finalOutput, "Final Output");
        if (!primary.isEmpty()) {
            return primary;
        }
        for (int i = stages.size() - 1; i >= 0; i--) {
            StageResult sr = stages.get(i);
            if (sr.isSuccess()) {
                List<ProposedFileChange> found = CodeChangeExtractor.extract(
                        sr.response().content(),
                        sr.stageName() + " (" + sr.provider().getShortName() + ")"
                );
                if (!found.isEmpty()) {
                    return found;
                }
            }
        }
        return List.of();
    }

    static String parseVerdict(String content) {
        if (content == null || content.isBlank()) return "";
        Matcher m = VERDICT_PATTERN.matcher(content);
        String found = "";
        while (m.find()) {
            found = m.group(1).toUpperCase();
        }
        return found;
    }

    private static String compactPeerHandoff(String text) {
        if (text == null) return "";
        if (text.length() <= MAX_PEER_HANDOFF_CHARS) {
            return text;
        }
        return text.substring(0, MAX_PEER_HANDOFF_CHARS) + "\n...[truncated peer handoff for synthesis performance]...";
    }

    private static String fullContextBlock(RunOptions options) {
        return PromptTemplates.buildFullContextBlock(
                options.attachments(),
                options.workingDirectory(),
                options.authorizedDirectories(),
                options.workspaceSummaryMarkdown()
        );
    }

    private static String buildBaseUserPrompt(String userPrompt, String contextBlock) {
        if (contextBlock == null || contextBlock.isBlank()) {
            return userPrompt.trim();
        }
        return "## Task\n" + userPrompt.trim() + "\n\n" + contextBlock;
    }

    private static String buildApprovedLoopSummary(String code, List<StageResult> reviews, int round) {
        StringBuilder sb = new StringBuilder();
        sb.append("> **Consensus Reached in Round ").append(round).append(":** All independent reviewers verified and approved the implementation.\n\n");
        sb.append(code).append("\n\n---\n\n### Reviewer Sign-Off Notes\n");
        for (StageResult r : reviews) {
            if (r.isSuccess()) {
                sb.append("- **").append(r.provider().getFullName()).append("** (")
                        .append(r.roleDescription()).append("): `")
                        .append(r.verdict().isBlank() ? "APPROVED" : r.verdict()).append("`\n");
            }
        }
        return sb.toString();
    }

    private static String cancelledSummary(List<StageResult> stages) {
        for (int i = stages.size() - 1; i >= 0; i--) {
            StageResult s = stages.get(i);
            if (s.isSuccess()) {
                return "*Orchestration cancelled before completion. Showing latest completed stage ("
                        + s.stageName() + "):*\n\n" + s.response().content();
            }
        }
        return "*Orchestration cancelled by user.*";
    }

    private static OrchestrationResult emptyError(OrchestrationMode mode, String prompt, String error, long latencyMs) {
        return new OrchestrationResult(mode, prompt, List.of(), "", List.of(), latencyMs, 0, 0, false, error);
    }
}
