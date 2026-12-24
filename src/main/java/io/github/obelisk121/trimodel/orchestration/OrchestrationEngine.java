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

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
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
 * topic-by-topic verification, structured verdict parsing, and contradiction guards.
 */
public final class OrchestrationEngine {

    private static final Pattern VERDICT_PATTERN = Pattern.compile("(?im)^\\s*(?:\\*\\*)?VERDICT(?:\\*\\*)?\\s*:\\s*`?(APPROVE|REVISE)`?\\b");
    private static final Pattern UNRESOLVED_DEFECT_PATTERN = Pattern.compile("\\[(CRITICAL|MAJOR|DISPUTED)\\]");
    private static final Pattern NEGATED_DEFECT_CLAUSE_PATTERN = Pattern.compile(
            "(?i)\\b(?:no|zero|0|without(?:\\s+any)?|none\\s+of(?:\\s+the)?|free\\s+of|resolved\\s+all|fixed\\s+all)"
                    + "(?:\\s+(?:remaining|unresolved|open|new|further))?"
                    + "(?:\\s+\\[(?:CRITICAL|MAJOR|MINOR|SUGGESTION|DISPUTED)\\](?:\\s*(?:,|/|or|and)\\s*\\[(?:CRITICAL|MAJOR|MINOR|SUGGESTION|DISPUTED)\\])*)"
    );
    private static final Pattern JSON_FENCE_BLOCK_PATTERN = Pattern.compile(
            "(?is)```(?:json)?\\s*(\\{[\\s\\S]*?\"verdict\"[\\s\\S]*?\\})\\s*```"
    );
    private static final Pattern ANY_FENCE_BLOCK_PATTERN = Pattern.compile("(?s)```.*?```");
    private static final Pattern TABLE_DISPUTED_CELL_PATTERN = Pattern.compile("(?m)\\|\\s*\\[DISPUTED\\]\\s*\\|");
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
            String workspaceSummaryMarkdown,
            String verificationCommand,
            double maxRunCostUsd
    ) {
        public RunOptions {
            mode = mode == null ? OrchestrationMode.PIPELINE : mode;
            roles = roles == null ? new RoleAssignment() : roles.copy();
            attachments = attachments == null ? List.of() : List.copyOf(attachments);
            history = history == null ? List.of() : List.copyOf(history);
            maxReviewRounds = Math.max(1, Math.min(4, maxReviewRounds));
            maxOutputTokens = maxOutputTokens <= 0 ? 24576 : maxOutputTokens;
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
            verificationCommand = verificationCommand == null ? "" : verificationCommand.trim();
            maxRunCostUsd = Math.max(0.0, maxRunCostUsd);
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
                AgentSkillConfig agentSkills,
                String workingDirectory,
                List<String> authorizedDirectories,
                String workspaceSummaryMarkdown
        ) {
            this(mode, roles, attachments, history, maxReviewRounds, councilCrossCritique,
                    maxOutputTokens, timeoutSeconds, customSystemInstructions, agentSkills,
                    workingDirectory, authorizedDirectories, workspaceSummaryMarkdown, "", 0.0);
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
                    "", List.of(), "", "", 0.0);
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
                    "", List.of(), "", "", 0.0);
        }

        public RunOptions withVerificationCommand(String command) {
            return new RunOptions(
                    mode, roles, attachments, history, maxReviewRounds, councilCrossCritique,
                    maxOutputTokens, timeoutSeconds, customSystemInstructions, agentSkills,
                    workingDirectory, authorizedDirectories, workspaceSummaryMarkdown, command, maxRunCostUsd
            );
        }

        public RunOptions withMaxRunCostUsd(double budgetUsd) {
            return new RunOptions(
                    mode, roles, attachments, history, maxReviewRounds, councilCrossCritique,
                    maxOutputTokens, timeoutSeconds, customSystemInstructions, agentSkills,
                    workingDirectory, authorizedDirectories, workspaceSummaryMarkdown, verificationCommand, budgetUsd
            );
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

        WorkspaceTestVerifier.VerificationReport pipelineTestReport = runTestVerificationStage(
                "pipeline-2b-verify",
                "2b. Automated Test Verification",
                s2.response().content(),
                s2.provider(),
                options,
                stages,
                cb,
                cancel
        );
        if (cancel.getAsBoolean()) return cancelledSummary(stages);

        // Stage 3: Independent Reviewer (blind peer labels when enabled; Coder excluded from failover)
        String coderLabel = peerLabel(s2.provider(), "Prior Agent (Coder)", skills);
        String reviewPrompt = basePromptWithContext
                + (s1.isSuccess() ? "\n\n## Architecture Blueprint (" + archLabel + ")\n" + s1.response().content() + "\n" : "")
                + approvalNotesBlock
                + "\n\n## Proposed Implementation (" + coderLabel + ")\n"
                + s2.response().content()
                + pipelineTestReport.formatForReviewerPrompt();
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
                cancel,
                false,
                null,
                Set.of(s2.provider())
        );
        if (cancel.getAsBoolean()) return cancelledSummary(stages);

        // Stage 4: Independent Finalizer / Arbiter
        String reviewerLabel = peerLabel(s3.provider(), "Prior Agent (Reviewer)", skills);
        String finalizerPrompt = basePromptWithContext
                + (s1.isSuccess() ? "\n\n## Architecture Blueprint (" + archLabel + ")\n" + s1.response().content() + "\n" : "")
                + approvalNotesBlock
                + "\n\n## Implementation (" + coderLabel + ")\n" + s2.response().content() + "\n"
                + pipelineTestReport.formatForReviewerPrompt()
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
        Set<ModelProviderType> excludedFromReviewFailover = new LinkedHashSet<>();
        excludedFromReviewFailover.add(coder.getProviderType());
        for (ModelClient rev : reviewers) {
            excludedFromReviewFailover.add(rev.getProviderType());
        }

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

            WorkspaceTestVerifier.VerificationReport testReport = runTestVerificationStage(
                    "loop-r" + currentRound + "-verify",
                    "Round " + currentRound + ": Automated Test Verification",
                    codeSnapshot,
                    coder.getProviderType(),
                    options,
                    stages,
                    cb,
                    cancel
            );
            if (cancel.getAsBoolean()) return cancelledSummary(stages);
            final String testPromptSection = testReport.formatForReviewerPrompt();

            // Parallel dual review by the other two models (blind to each other and to model brand; Coder excluded from failover)
            List<CompletableFuture<StageResult>> reviewFutures = new ArrayList<>();
            for (int idx = 0; idx < reviewers.size(); idx++) {
                ModelClient revClient = reviewers.get(idx);
                String focus = (idx == 0)
                        ? "Functional Correctness, Boundary Conditions, Edge Cases, Typing & Tests"
                        : "Security, Concurrency, Error Handling, Architecture & Algorithmic Performance";
                String stageId = "loop-r" + currentRound + "-review-" + (idx + 1);
                String stageName = "Round " + currentRound + ": Independent Review (" + (idx == 0 ? "Correctness" : "Security & Arch") + ")";
                String reviewInput = basePromptWithContext
                        + "\n\n## Implementation Under Review (Round " + currentRound + ")\n" + codeSnapshot
                        + testPromptSection;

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
                        cancel,
                        false,
                        null,
                        excludedFromReviewFailover
                ), pool));
            }

            List<StageResult> roundReviews = new ArrayList<>();
            for (CompletableFuture<StageResult> f : reviewFutures) {
                roundReviews.add(f.join());
            }

            if (cancel.getAsBoolean()) return cancelledSummary(stages);

            boolean needsRevision = testReport.executed() && !testReport.passed();
            if (needsRevision) {
                cb.onLog("Automated verification command failed in Round " + round + " (exit code "
                        + testReport.exitCode() + ") — enforcing refinement pass.");
            }
            int failedReviews = 0;
            int missingVerdictReviews = 0;
            int explicitIndependentApprovals = 0;
            int explicitSelfApprovals = 0;

            for (StageResult r : roundReviews) {
                if (!r.isSuccess()) {
                    failedReviews++;
                    continue;
                }
                if ("REVISE".equalsIgnoreCase(r.verdict())) {
                    needsRevision = true;
                } else if (skills.noBlindAgreement && hasUnresolvedDefects(r.response().content())) {
                    // Anti-rubber-stamp guard: reviewer flagged CRITICAL/MAJOR/DISPUTED defects yet wrote APPROVE
                    needsRevision = true;
                    cb.onLog("Anti-sycophancy guard: " + r.provider().getShortName()
                            + " flagged [CRITICAL]/[MAJOR]/[DISPUTED] findings despite APPROVE — enforcing refinement pass.");
                } else if ("APPROVE".equalsIgnoreCase(r.verdict())) {
                    if (r.provider() != coder.getProviderType()) {
                        explicitIndependentApprovals++;
                    } else {
                        explicitSelfApprovals++;
                    }
                } else {
                    // Blank/missing verdict never counts as approval
                    missingVerdictReviews++;
                }
            }

            if (!needsRevision) {
                if (failedReviews == 0 && missingVerdictReviews == 0
                        && explicitIndependentApprovals == roundReviews.size() && !roundReviews.isEmpty()) {
                    cb.onLog("All independent reviewers verified and approved implementation after Round " + round + ".");
                    return buildApprovedLoopSummary(currentCode, roundReviews, round);
                }
                if (failedReviews == 0 && missingVerdictReviews == 0
                        && explicitSelfApprovals == roundReviews.size() && !roundReviews.isEmpty()) {
                    cb.onLog("Single-provider self-review completed in Round " + round + " (no independent model configured).");
                    return buildSelfReviewedLoopSummary(currentCode, roundReviews, round);
                }
                cb.onLog("Review incomplete in Round " + round + " (" + explicitIndependentApprovals + "/"
                        + roundReviews.size() + " explicit independent approvals, " + failedReviews
                        + " failed, " + missingVerdictReviews + " without explicit verdict).");
                return buildIncompleteReviewLoopSummary(
                        currentCode, roundReviews, round, failedReviews, missingVerdictReviews);
            }

            if (round >= maxRounds) {
                cb.onLog("Reached max review rounds (" + maxRounds + "); performing final refinement pass (not re-reviewed).");
            } else {
                cb.onLog("Independent reviewers flagged issues in Round " + round + "; running refinement...");
            }

            StringBuilder refinePrompt = new StringBuilder();
            refinePrompt.append(basePromptWithContext).append("\n\n");
            refinePrompt.append("## Your Previous Implementation (Round ").append(round).append(")\n")
                    .append(currentCode).append("\n\n");
            if (testReport.executed()) {
                refinePrompt.append(testPromptSection).append("\n");
            }
            refinePrompt.append("## Independent Peer Reviews (Evaluate Each Finding Critically — Accept Valid Fixes, Reject False Positives)\n");
            for (int rIdx = 0; rIdx < roundReviews.size(); rIdx++) {
                StageResult r = roundReviews.get(rIdx);
                if (r.isSuccess()) {
                    String revLabel = peerLabel(r.provider(), "Peer Reviewer " + (rIdx + 1), skills);
                    String verdictLabel = r.verdict().isBlank() ? "NO EXPLICIT VERDICT" : r.verdict();
                    refinePrompt.append("### ").append(r.stageName())
                            .append(" [").append(revLabel).append(" - ").append(verdictLabel).append("]\n")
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

        return buildUnreviewedFinalRevisionSummary(currentCode, maxRounds);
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
                peerBundle.append(basePromptWithContext).append("\n\n");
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
        synthesisInput.append(basePromptWithContext).append("\n\n");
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
        synthPrompt.append(basePromptWithContext).append("\n\n");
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

    private WorkspaceTestVerifier.VerificationReport runTestVerificationStage(
            String stageId,
            String stageName,
            String coderMarkdownOutput,
            ModelProviderType coderProvider,
            RunOptions options,
            List<StageResult> stages,
            OrchestrationListener cb,
            BooleanSupplier cancel
    ) {
        if (options.verificationCommand().isBlank() || options.workingDirectory().isBlank()) {
            return WorkspaceTestVerifier.VerificationReport.skipped("Not configured");
        }
        cb.onLog("Running verification command in isolated sandbox: `" + options.verificationCommand() + "`...");
        cb.onStageStarted(stageId, stageName, coderProvider, "sandbox-verifier");
        WorkspaceTestVerifier.VerificationReport report = WorkspaceTestVerifier.verifyProposedCode(
                options.workingDirectory(),
                options.verificationCommand(),
                coderMarkdownOutput,
                options.timeoutSeconds(),
                cancel
        );
        if (!report.executed()) {
            return report;
        }
        String summaryContent = (report.passed() ? "Verification command PASSED (exit 0)" : "Verification command FAILED (exit " + report.exitCode() + ")")
                + " for `" + report.command() + "`\n\n```text\n" + report.output() + "\n```";
        ModelResponse verifyResp = new ModelResponse(
                coderProvider,
                "sandbox-verifier",
                summaryContent,
                "",
                0L,
                0L,
                report.durationMs(),
                true,
                ""
        );
        StageResult sr = new StageResult(
                stageId,
                stageName,
                "Isolated worktree build/test check: `" + report.command() + "`",
                coderProvider,
                "sandbox-verifier",
                StageResult.Status.COMPLETED,
                verifyResp,
                report.passed() ? "APPROVE" : "REVISE"
        );
        stages.add(sr);
        cb.onStageCompleted(sr);
        return report;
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
                null,
                Set.of()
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
                allowDirectWorkspaceEdits,
                progressListener,
                Set.of()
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
            Consumer<ModelProgressEvent> progressListener,
            Set<ModelProviderType> excludedFailoverProviders
    ) {
        cb.onStageStarted(stageId, stageName, client.getProviderType(), client.getModelId());
        if (options.maxRunCostUsd() > 0.0) {
            List<StageResult> currentSnapshot;
            synchronized (stages) {
                currentSnapshot = new ArrayList<>(stages);
            }
            double spentUsd = io.github.obelisk121.trimodel.model.ModelCostEstimator.estimateTotalCostUsd(currentSnapshot);
            if (spentUsd >= options.maxRunCostUsd()) {
                String budgetErr = String.format(Locale.US,
                        "Run spending limit reached ($%.4f >= $%.4f cap) — skipping remaining stage '%s'.",
                        spentUsd, options.maxRunCostUsd(), stageName);
                cb.onLog(budgetErr);
                ModelResponse budgetResp = ModelResponse.error(
                        client.getProviderType(), client.getModelId(), budgetErr, 0L);
                StageResult skipped = new StageResult(
                        stageId, stageName, roleDescription + " [Budget cap reached]",
                        client.getProviderType(), client.getModelId(),
                        StageResult.Status.FAILED, budgetResp, "");
                stages.add(skipped);
                cb.onStageCompleted(skipped);
                return skipped;
            }
        }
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
                excludedFailoverProviders,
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

    private static JsonObject tryExtractStructuredVerdictJson(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String trimmed = content.trim();
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                JsonElement el = JsonParser.parseString(trimmed);
                if (el.isJsonObject() && el.getAsJsonObject().has("verdict")) {
                    return el.getAsJsonObject();
                }
            } catch (Exception ignored) {
            }
        }
        Matcher m = JSON_FENCE_BLOCK_PATTERN.matcher(content);
        JsonObject lastValid = null;
        while (m.find()) {
            try {
                JsonElement el = JsonParser.parseString(m.group(1));
                if (el.isJsonObject() && el.getAsJsonObject().has("verdict")) {
                    lastValid = el.getAsJsonObject();
                }
            } catch (Exception ignored) {
            }
        }
        return lastValid;
    }

    private static String stripFencesAndBlockquotes(String content) {
        if (content == null || content.isBlank()) {
            return "";
        }
        String withoutFences = ANY_FENCE_BLOCK_PATTERN.matcher(content).replaceAll("\n");
        StringBuilder sb = new StringBuilder();
        for (String line : withoutFences.split("\\r?\\n")) {
            if (line.stripLeading().startsWith(">")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    public static boolean hasUnresolvedDefects(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        // 1. Check Markdown topic-audit table for explicit [DISPUTED] status cell
        String unquoted = stripFencesAndBlockquotes(content);
        if (TABLE_DISPUTED_CELL_PATTERN.matcher(unquoted).find()) {
            return true;
        }
        // 2. Prefer structured JSON findings array when present
        JsonObject structured = tryExtractStructuredVerdictJson(content);
        if (structured != null && structured.has("findings") && structured.get("findings").isJsonArray()) {
            JsonArray findings = structured.getAsJsonArray("findings");
            for (JsonElement el : findings) {
                if (!el.isJsonObject()) continue;
                JsonObject f = el.getAsJsonObject();
                String sev = f.has("severity") && !f.get("severity").isJsonNull()
                        ? f.get("severity").getAsString().trim().toUpperCase(Locale.ROOT)
                        : "";
                if ("CRITICAL".equals(sev) || "MAJOR".equals(sev) || "DISPUTED".equals(sev)) {
                    return true;
                }
            }
            return false;
        }
        // 3. Negation-safe, quote-safe prose check (e.g. "no [CRITICAL] issues" does NOT trigger false revision)
        String withoutNegations = NEGATED_DEFECT_CLAUSE_PATTERN.matcher(unquoted).replaceAll(" ");
        return UNRESOLVED_DEFECT_PATTERN.matcher(withoutNegations).find();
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

    public static String parseVerdict(String content) {
        if (content == null || content.isBlank()) return "";
        JsonObject structured = tryExtractStructuredVerdictJson(content);
        if (structured != null && structured.has("verdict") && !structured.get("verdict").isJsonNull()) {
            String raw = structured.get("verdict").getAsString().trim().toUpperCase(Locale.ROOT);
            if ("APPROVE".equals(raw) || "REVISE".equals(raw)) {
                return raw;
            }
        }
        String sanitized = stripFencesAndBlockquotes(content);
        Matcher m = VERDICT_PATTERN.matcher(sanitized);
        String found = "";
        while (m.find()) {
            found = m.group(1).toUpperCase(Locale.ROOT);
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

    static String buildBaseUserPrompt(String userPrompt, String contextBlock) {
        if (contextBlock == null || contextBlock.isBlank()) {
            return userPrompt.trim();
        }
        return contextBlock.trim()
                + "\n\n## Task\n" + userPrompt.trim()
                + "\n<!-- TRIMODEL_SHARED_CONTEXT_END -->";
    }

    private static String buildApprovedLoopSummary(String code, List<StageResult> reviews, int round) {
        StringBuilder sb = new StringBuilder();
        sb.append("> **Consensus Reached in Round ").append(round).append(":** All independent reviewers verified and approved the implementation.\n\n");
        sb.append(code).append("\n\n---\n\n### Reviewer Sign-Off Notes\n");
        for (StageResult r : reviews) {
            if (r.isSuccess()) {
                sb.append("- **").append(r.provider().getFullName()).append("** (")
                        .append(r.roleDescription()).append("): `")
                        .append(r.verdict()).append("`\n");
            }
        }
        return sb.toString();
    }

    private static String buildSelfReviewedLoopSummary(String code, List<StageResult> reviews, int round) {
        StringBuilder sb = new StringBuilder();
        sb.append("> **Not Independently Reviewed (Single-Model Self-Review in Round ").append(round)
                .append("):** Only one AI provider is configured; no independent second model verified this implementation.\n\n");
        sb.append(code).append("\n\n---\n\n### Self-Review Notes\n");
        for (StageResult r : reviews) {
            sb.append("- **").append(r.provider().getFullName()).append("** (")
                    .append(r.roleDescription()).append("): `")
                    .append(r.isSuccess() ? (r.verdict().isBlank() ? "NO VERDICT" : r.verdict()) : "FAILED")
                    .append("`\n");
        }
        return sb.toString();
    }

    private static String buildIncompleteReviewLoopSummary(
            String code,
            List<StageResult> reviews,
            int round,
            int failedCount,
            int missingVerdictCount
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("> **Not Fully Reviewed (Round ").append(round).append("):** ")
                .append("Independent consensus was not established (")
                .append(failedCount).append(" reviewer stage(s) failed, ")
                .append(missingVerdictCount).append(" omitted an explicit verdict).\n\n");
        sb.append(code).append("\n\n---\n\n### Reviewer Status\n");
        for (StageResult r : reviews) {
            String status = !r.isSuccess()
                    ? "FAILED (" + (r.response() != null ? r.response().errorMessage() : "error") + ")"
                    : (r.verdict().isBlank() ? "NO EXPLICIT VERDICT" : r.verdict());
            sb.append("- **").append(r.provider().getFullName()).append("** (")
                    .append(r.roleDescription()).append("): `").append(status).append("`\n");
        }
        return sb.toString();
    }

    private static String buildUnreviewedFinalRevisionSummary(String code, int maxRounds) {
        return "> **Not Fully Reviewed (Max Review Rounds Reached — Round " + (maxRounds + 1)
                + " Final Revision Unverified):** The Coder applied reviewer feedback from Round " + maxRounds
                + ", but this final revision has not undergone an additional independent review pass.\n\n"
                + code;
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
