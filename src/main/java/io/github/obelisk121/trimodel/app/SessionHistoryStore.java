package io.github.obelisk121.trimodel.app;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializer;
import io.github.obelisk121.trimodel.model.ChatMessage;
import io.github.obelisk121.trimodel.model.ModelProviderType;
import io.github.obelisk121.trimodel.model.ModelResponse;
import io.github.obelisk121.trimodel.model.OrchestrationMode;
import io.github.obelisk121.trimodel.model.OrchestrationResult;
import io.github.obelisk121.trimodel.model.ProposedFileChange;
import io.github.obelisk121.trimodel.model.StageResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Thread-safe persistent session & chat history store for Tri-Model AI Studio.
 * Automatically persists conversation threads, draft prompts, in-progress stage checkpoints,
 * completed multi-model syntheses, per-provider outputs, and extracted code changes to
 * {@code ~/.tri-model-orchestrator/chat-sessions.json} so chat history is never lost on restart or timeout.
 */
public final class SessionHistoryStore {

    private static final Gson GSON = new GsonBuilder()
            .registerTypeAdapter(Instant.class, (JsonSerializer<Instant>) (src, typeOfSrc, ctx) ->
                    new JsonPrimitive(src == null ? Instant.now().toEpochMilli() : src.toEpochMilli()))
            .registerTypeAdapter(Instant.class, (JsonDeserializer<Instant>) (json, typeOfT, ctx) -> {
                try {
                    if (json != null && json.isJsonPrimitive()) {
                        if (json.getAsJsonPrimitive().isNumber()) {
                            return Instant.ofEpochMilli(json.getAsLong());
                        }
                        return Instant.parse(json.getAsString());
                    }
                } catch (Exception ignored) {
                }
                return Instant.now();
            })
            .create();
    private static final int MAX_SESSIONS = 25;
    private static final int MAX_TURNS_PER_SESSION = 15;
    private static final int MAX_TEXT_FIELD_CHARS = 64_000;
    private static final DateTimeFormatter SHORT_TIME_FMT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    public static final class PersistedHistoryRoot {
        public int schemaVersion = 1;
        public String activeSessionId = "";
        public List<SavedSession> sessions = new ArrayList<>();
    }

    public static final class SavedSession {
        public String id = "";
        public String title = "New Session";
        public String workspaceRoot = "";
        public OrchestrationMode lastMode = OrchestrationMode.PIPELINE;
        public long createdAtMs = System.currentTimeMillis();
        public long updatedAtMs = System.currentTimeMillis();
        public String draftPrompt = "";
        public List<ChatMessage> conversationHistory = new ArrayList<>();
        public List<SavedTurn> turns = new ArrayList<>();

        public String displayLabel() {
            String ts = SHORT_TIME_FMT.format(Instant.ofEpochMilli(updatedAtMs));
            String cleanTitle = (title == null || title.isBlank()) ? "New Session" : title.trim();
            if (cleanTitle.length() > 36) {
                cleanTitle = cleanTitle.substring(0, 35) + "…";
            }
            String wsSuffix = "";
            if (workspaceRoot != null && !workspaceRoot.isBlank()) {
                Path p = Path.of(workspaceRoot);
                String name = p.getFileName() != null ? p.getFileName().toString() : "";
                if (!name.isEmpty()) {
                    wsSuffix = " [" + name + "]";
                }
            }
            int turnCount = turns == null ? 0 : turns.size();
            return "[" + ts + "] " + cleanTitle + wsSuffix + " (" + turnCount + (turnCount == 1 ? " run)" : " runs)");
        }
    }

    public static final class SavedTurn {
        public String turnId = "";
        public String prompt = "";
        public OrchestrationMode mode = OrchestrationMode.PIPELINE;
        public long timestampMs = System.currentTimeMillis();
        public long latencyMs = 0L;
        public long inputTokens = 0L;
        public long outputTokens = 0L;
        public String status = "COMPLETED";
        public String finalMarkdown = "";
        public Map<ModelProviderType, String> providerMarkdown = new EnumMap<>(ModelProviderType.class);
        public List<SavedStageRecord> stages = new ArrayList<>();
        public List<ProposedFileChange> proposedChanges = new ArrayList<>();
        public String errorSummary = "";

        public List<StageResult> toStageResults() {
            if (stages == null || stages.isEmpty()) {
                return List.of();
            }
            List<StageResult> out = new ArrayList<>(stages.size());
            for (SavedStageRecord r : stages) {
                if (r != null) {
                    out.add(r.toStageResult());
                }
            }
            return out;
        }
    }

    public static final class SavedStageRecord {
        public String stageId = "";
        public String stageName = "";
        public String roleDescription = "";
        public ModelProviderType provider = ModelProviderType.CLAUDE;
        public String modelId = "";
        public StageResult.Status status = StageResult.Status.COMPLETED;
        public boolean responseSuccess = true;
        public String content = "";
        public String thinking = "";
        public long inputTokens = 0L;
        public long outputTokens = 0L;
        public long latencyMs = 0L;
        public String errorMessage = "";
        public String verdict = "";

        public static SavedStageRecord fromStageResult(StageResult sr) {
            SavedStageRecord rec = new SavedStageRecord();
            rec.stageId = sr.stageId();
            rec.stageName = sr.stageName();
            rec.roleDescription = sr.roleDescription();
            rec.provider = sr.provider();
            rec.modelId = sr.modelId();
            rec.status = sr.status();
            rec.verdict = sr.verdict();
            if (sr.response() != null) {
                ModelResponse resp = sr.response();
                rec.responseSuccess = resp.success();
                rec.content = clip(resp.content(), MAX_TEXT_FIELD_CHARS);
                rec.thinking = clip(resp.thinking(), 24_000);
                rec.inputTokens = resp.inputTokens();
                rec.outputTokens = resp.outputTokens();
                rec.latencyMs = resp.latencyMs();
                rec.errorMessage = clip(resp.errorMessage(), 2_000);
            } else {
                rec.responseSuccess = sr.status() == StageResult.Status.COMPLETED;
            }
            return rec;
        }

        public StageResult toStageResult() {
            ModelResponse resp = null;
            if (status != StageResult.Status.RUNNING) {
                if (responseSuccess) {
                    resp = ModelResponse.ok(
                            provider,
                            modelId == null ? "" : modelId,
                            content == null ? "" : content,
                            thinking == null ? "" : thinking,
                            inputTokens,
                            outputTokens,
                            latencyMs
                    );
                } else {
                    resp = ModelResponse.error(
                            provider,
                            modelId == null ? "" : modelId,
                            errorMessage == null || errorMessage.isBlank() ? "Stage failed" : errorMessage,
                            latencyMs
                    );
                }
            }
            return new StageResult(
                    stageId == null ? "" : stageId,
                    stageName == null ? "" : stageName,
                    roleDescription == null ? "" : roleDescription,
                    provider == null ? ModelProviderType.CLAUDE : provider,
                    modelId == null ? "" : modelId,
                    status == null ? StageResult.Status.COMPLETED : status,
                    resp,
                    verdict == null ? "" : verdict
            );
        }
    }

    private final Path historyFile;
    private PersistedHistoryRoot root = new PersistedHistoryRoot();

    public SessionHistoryStore(Path historyFile) {
        this.historyFile = historyFile;
        loadFromDisk();
    }

    public synchronized void loadFromDisk() {
        if (historyFile != null && Files.isRegularFile(historyFile)) {
            try (var reader = Files.newBufferedReader(historyFile, StandardCharsets.UTF_8)) {
                PersistedHistoryRoot parsed = GSON.fromJson(reader, PersistedHistoryRoot.class);
                if (parsed != null && parsed.sessions != null) {
                    this.root = parsed;
                }
            } catch (Exception ignored) {
            }
        }
        sanitizeRoot();
    }

    public synchronized void saveToDisk() {
        sanitizeRoot();
        if (historyFile == null) {
            return;
        }
        try {
            Path parent = historyFile.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = historyFile.resolveSibling(historyFile.getFileName() + ".tmp");
            try (var writer = Files.newBufferedWriter(tmp, StandardCharsets.UTF_8)) {
                GSON.toJson(root, writer);
            }
            try {
                Files.setPosixFilePermissions(tmp, Set.of(
                        PosixFilePermission.OWNER_READ,
                        PosixFilePermission.OWNER_WRITE
                ));
            } catch (UnsupportedOperationException ignored) {
            }
            Files.move(tmp, historyFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {
        }
    }

    public synchronized List<SavedSession> listSessions() {
        return List.copyOf(root.sessions);
    }

    public synchronized SavedSession getOrCreateActiveSession(String currentWorkspaceRoot) {
        for (SavedSession s : root.sessions) {
            if (s.id.equals(root.activeSessionId)) {
                return s;
            }
        }
        if (!root.sessions.isEmpty()) {
            SavedSession first = root.sessions.get(0);
            root.activeSessionId = first.id;
            return first;
        }
        return createNewSession(currentWorkspaceRoot);
    }

    public synchronized SavedSession createNewSession(String workspaceRoot) {
        SavedSession s = new SavedSession();
        s.id = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        s.title = "New Session";
        s.workspaceRoot = workspaceRoot == null ? "" : workspaceRoot.trim();
        s.createdAtMs = System.currentTimeMillis();
        s.updatedAtMs = s.createdAtMs;
        root.sessions.add(0, s);
        while (root.sessions.size() > MAX_SESSIONS) {
            root.sessions.remove(root.sessions.size() - 1);
        }
        root.activeSessionId = s.id;
        saveToDisk();
        return s;
    }

    public synchronized SavedSession selectSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return getOrCreateActiveSession("");
        }
        for (SavedSession s : root.sessions) {
            if (sessionId.equals(s.id)) {
                root.activeSessionId = s.id;
                saveToDisk();
                return s;
            }
        }
        return getOrCreateActiveSession("");
    }

    public synchronized SavedSession deleteSession(String sessionId, String fallbackWorkspaceRoot) {
        if (sessionId != null) {
            root.sessions.removeIf(s -> sessionId.equals(s.id));
        }
        if (root.sessions.isEmpty()) {
            return createNewSession(fallbackWorkspaceRoot);
        }
        if (sessionId != null && sessionId.equals(root.activeSessionId)) {
            root.activeSessionId = root.sessions.get(0).id;
        }
        saveToDisk();
        return getOrCreateActiveSession(fallbackWorkspaceRoot);
    }

    public synchronized void updateDraftPrompt(String draftPrompt, String workspaceRoot) {
        SavedSession active = getOrCreateActiveSession(workspaceRoot);
        String cleanDraft = draftPrompt == null ? "" : draftPrompt;
        if (cleanDraft.equals(active.draftPrompt)) {
            return;
        }
        active.draftPrompt = clip(cleanDraft, 32_000);
        if (workspaceRoot != null && !workspaceRoot.isBlank() && active.workspaceRoot.isBlank()) {
            active.workspaceRoot = workspaceRoot.trim();
        }
        saveToDisk();
    }

    /**
     * Immediately persists an in-progress turn right when an orchestration run starts so the user's
     * prompt and active progress are never lost even if the application is closed mid-run.
     */
    public synchronized String beginInProgressTurn(
            String prompt,
            OrchestrationMode mode,
            String workspaceRoot
    ) {
        SavedSession active = getOrCreateActiveSession(workspaceRoot);
        if ("New Session".equals(active.title) || active.title.isBlank()) {
            active.title = deriveSessionTitle(prompt);
        }
        if (workspaceRoot != null && !workspaceRoot.isBlank()) {
            active.workspaceRoot = workspaceRoot.trim();
        }
        active.lastMode = mode == null ? OrchestrationMode.PIPELINE : mode;
        active.draftPrompt = prompt == null ? "" : prompt;
        active.updatedAtMs = System.currentTimeMillis();

        SavedTurn turn = new SavedTurn();
        turn.turnId = "turn-" + UUID.randomUUID().toString().substring(0, 8);
        turn.prompt = clip(prompt, 32_000);
        turn.mode = active.lastMode;
        turn.timestampMs = active.updatedAtMs;
        turn.status = "RUNNING";

        active.turns.add(turn);
        while (active.turns.size() > MAX_TURNS_PER_SESSION) {
            active.turns.remove(0);
        }
        promoteSessionToTop(active);
        saveToDisk();
        return turn.turnId;
    }

    /**
     * Checkpoints a completed stage into the active turn on disk while the overall workflow is still running.
     */
    public synchronized void checkpointStage(String turnId, StageResult stageResult, Map<ModelProviderType, String> liveProviderMd) {
        if (turnId == null || stageResult == null) return;
        SavedSession active = getOrCreateActiveSession("");
        SavedTurn turn = findTurn(active, turnId);
        if (turn == null) return;

        SavedStageRecord rec = SavedStageRecord.fromStageResult(stageResult);
        int idx = -1;
        for (int i = 0; i < turn.stages.size(); i++) {
            if (turn.stages.get(i).stageId.equals(rec.stageId)) {
                idx = i;
                break;
            }
        }
        if (idx >= 0) {
            turn.stages.set(idx, rec);
        } else {
            turn.stages.add(rec);
        }
        if (turn.stages.isEmpty() && liveProviderMd != null) {
            turn.providerMarkdown.clear();
            for (Map.Entry<ModelProviderType, String> e : liveProviderMd.entrySet()) {
                turn.providerMarkdown.put(e.getKey(), clip(e.getValue(), MAX_TEXT_FIELD_CHARS));
            }
        } else {
            turn.providerMarkdown.clear();
        }
        active.updatedAtMs = System.currentTimeMillis();
        saveToDisk();
    }

    /**
     * Finalizes a completed (or cancelled/failed) turn and persists the updated multi-turn conversation history.
     */
    public synchronized void finalizeTurn(
            String turnId,
            OrchestrationResult result,
            Map<ModelProviderType, String> providerMd,
            List<ChatMessage> updatedConversationHistory
    ) {
        if (result == null) return;
        SavedSession active = getOrCreateActiveSession("");
        SavedTurn turn = findTurn(active, turnId);
        if (turn == null) {
            turn = new SavedTurn();
            turn.turnId = (turnId == null || turnId.isBlank())
                    ? "turn-" + UUID.randomUUID().toString().substring(0, 8)
                    : turnId;
            turn.prompt = clip(result.userPrompt(), 32_000);
            turn.mode = result.mode();
            turn.timestampMs = System.currentTimeMillis();
            active.turns.add(turn);
        }

        boolean anySelfHealed = result.stages().stream()
                .anyMatch(s -> s.roleDescription() != null && s.roleDescription().contains("[Self-healed"));
        if (result.cancelled()) {
            turn.status = "CANCELLED";
        } else if (result.hasErrors() && result.finalOutput().isBlank()) {
            turn.status = "FAILED";
        } else if (anySelfHealed) {
            turn.status = "SELF_HEALED";
        } else {
            turn.status = "COMPLETED";
        }

        turn.latencyMs = result.totalLatencyMs();
        turn.inputTokens = result.totalInputTokens();
        turn.outputTokens = result.totalOutputTokens();
        turn.finalMarkdown = clip(result.finalOutput(), MAX_TEXT_FIELD_CHARS);
        turn.errorSummary = clip(result.errorSummary(), 4_000);

        turn.stages.clear();
        for (StageResult sr : result.stages()) {
            turn.stages.add(SavedStageRecord.fromStageResult(sr));
        }

        // Only store providerMarkdown separately if stages list is empty (avoids 2x storage in RAM & JSON)
        turn.providerMarkdown.clear();
        if (turn.stages.isEmpty() && providerMd != null) {
            for (Map.Entry<ModelProviderType, String> e : providerMd.entrySet()) {
                turn.providerMarkdown.put(e.getKey(), clip(e.getValue(), MAX_TEXT_FIELD_CHARS));
            }
        }

        turn.proposedChanges.clear();
        if (result.proposedChanges() != null) {
            for (ProposedFileChange ch : result.proposedChanges()) {
                if (ch != null && ch.code().length() <= MAX_TEXT_FIELD_CHARS) {
                    turn.proposedChanges.add(ch);
                }
            }
        }

        if (updatedConversationHistory != null) {
            active.conversationHistory.clear();
            for (ChatMessage msg : updatedConversationHistory) {
                if (msg != null) {
                    active.conversationHistory.add(new ChatMessage(
                            msg.role(),
                            clip(msg.content(), 24_000),
                            msg.timestamp() != null ? msg.timestamp() : Instant.now()
                    ));
                }
            }
        }
        if ("New Session".equals(active.title) && !turn.prompt.isBlank()) {
            active.title = deriveSessionTitle(turn.prompt);
        }
        active.updatedAtMs = System.currentTimeMillis();
        promoteSessionToTop(active);
        saveToDisk();
    }

    public synchronized void clearActiveSessionTurns() {
        SavedSession active = getOrCreateActiveSession("");
        active.conversationHistory.clear();
        active.turns.clear();
        active.title = "New Session";
        active.updatedAtMs = System.currentTimeMillis();
        saveToDisk();
    }

    private void promoteSessionToTop(SavedSession session) {
        root.sessions.removeIf(s -> s.id.equals(session.id));
        root.sessions.add(0, session);
        root.activeSessionId = session.id;
    }

    private static SavedTurn findTurn(SavedSession session, String turnId) {
        if (session == null || session.turns == null || turnId == null) return null;
        for (int i = session.turns.size() - 1; i >= 0; i--) {
            SavedTurn t = session.turns.get(i);
            if (turnId.equals(t.turnId)) {
                return t;
            }
        }
        return null;
    }

    private void sanitizeRoot() {
        if (root == null) {
            root = new PersistedHistoryRoot();
        }
        if (root.sessions == null) {
            root.sessions = new ArrayList<>();
        }
        root.sessions.removeIf(s -> s == null || s.id == null || s.id.isBlank());
        while (root.sessions.size() > MAX_SESSIONS) {
            root.sessions.remove(root.sessions.size() - 1);
        }
        for (SavedSession s : root.sessions) {
            if (s.conversationHistory == null) s.conversationHistory = new ArrayList<>();
            if (s.turns == null) s.turns = new ArrayList<>();
            while (s.turns.size() > MAX_TURNS_PER_SESSION) {
                s.turns.remove(0);
            }
            if (s.title == null || s.title.isBlank()) s.title = "Session";
            boolean isActive = s.id.equals(root.activeSessionId);
            for (int ti = 0; ti < s.turns.size(); ti++) {
                SavedTurn t = s.turns.get(ti);
                if (t.providerMarkdown == null) t.providerMarkdown = new EnumMap<>(ModelProviderType.class);
                if (t.stages == null) t.stages = new ArrayList<>();
                if (t.proposedChanges == null) t.proposedChanges = new ArrayList<>();
                if (!t.stages.isEmpty() && !t.providerMarkdown.isEmpty()) {
                    t.providerMarkdown.clear();
                }
                // Trim bulky thinking traces on older non-active turns to keep RAM & disk footprint lean
                if (!isActive && ti < s.turns.size() - 2) {
                    for (SavedStageRecord sr : t.stages) {
                        if (sr != null && sr.thinking != null && sr.thinking.length() > 1_500) {
                            sr.thinking = clip(sr.thinking, 1_500);
                        }
                    }
                }
            }
        }
    }

    public synchronized void markStaleRunningTurnsInterrupted() {
        boolean changed = false;
        for (SavedSession s : root.sessions) {
            for (SavedTurn t : s.turns) {
                if ("RUNNING".equals(t.status)) {
                    t.status = "INTERRUPTED";
                    changed = true;
                }
            }
        }
        if (changed) {
            saveToDisk();
        }
    }

    static String deriveSessionTitle(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            return "New Session";
        }
        String firstLine = prompt.trim().split("\\R")[0].trim();
        firstLine = firstLine.replaceAll("\\s+", " ");
        if (firstLine.isEmpty()) {
            return "New Session";
        }
        return firstLine.length() <= 54 ? firstLine : firstLine.substring(0, 53) + "…";
    }

    private static String clip(String text, int maxChars) {
        if (text == null) return "";
        if (text.length() <= maxChars) return text;
        return text.substring(0, maxChars) + "\n...[truncated for history storage]";
    }
}
