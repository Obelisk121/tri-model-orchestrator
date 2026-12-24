package io.github.obelisk121.trimodel.model;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Provider-agnostic model generation request, including optional user-authorized workspace paths,
 * isolated worktree direct-edit permission, and real-time progress listener callbacks.
 */
public record ModelRequest(
        String systemPrompt,
        String userPrompt,
        List<ChatMessage> history,
        int maxOutputTokens,
        int timeoutSeconds,
        String workingDirectory,
        List<String> authorizedDirectories,
        boolean allowDirectWorkspaceEdits,
        Consumer<ModelProgressEvent> progressListener
) {
    public ModelRequest {
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        userPrompt = userPrompt == null ? "" : userPrompt;
        history = history == null ? List.of() : List.copyOf(history);
        maxOutputTokens = maxOutputTokens <= 0 ? 24576 : maxOutputTokens;
        timeoutSeconds = timeoutSeconds <= 0 ? 120 : timeoutSeconds;
        workingDirectory = workingDirectory == null ? "" : workingDirectory.trim();

        Set<String> normalizedDirs = new LinkedHashSet<>();
        if (!workingDirectory.isBlank()) {
            normalizedDirs.add(workingDirectory);
        }
        if (authorizedDirectories != null) {
            for (String dir : authorizedDirectories) {
                if (dir != null && !dir.isBlank()) {
                    normalizedDirs.add(dir.trim());
                }
            }
        }
        if (workingDirectory.isBlank() && !normalizedDirs.isEmpty()) {
            workingDirectory = normalizedDirs.iterator().next();
        }
        authorizedDirectories = List.copyOf(normalizedDirs);
    }

    public ModelRequest(
            String systemPrompt,
            String userPrompt,
            List<ChatMessage> history,
            int maxOutputTokens,
            int timeoutSeconds,
            String workingDirectory,
            List<String> authorizedDirectories
    ) {
        this(systemPrompt, userPrompt, history, maxOutputTokens, timeoutSeconds,
                workingDirectory, authorizedDirectories, false, null);
    }

    public ModelRequest(
            String systemPrompt,
            String userPrompt,
            List<ChatMessage> history,
            int maxOutputTokens,
            int timeoutSeconds
    ) {
        this(systemPrompt, userPrompt, history, maxOutputTokens, timeoutSeconds, "", List.of(), false, null);
    }

    public static ModelRequest simple(String systemPrompt, String userPrompt) {
        return new ModelRequest(systemPrompt, userPrompt, List.of(), 24576, 120, "", List.of(), false, null);
    }

    public ModelRequest withWorkspace(String workingDir, List<String> authorizedDirs) {
        return new ModelRequest(
                systemPrompt,
                userPrompt,
                history,
                maxOutputTokens,
                timeoutSeconds,
                workingDir,
                authorizedDirs,
                allowDirectWorkspaceEdits,
                progressListener
        );
    }

    public ModelRequest withExecutionControls(
            boolean allowDirectEdits,
            Consumer<ModelProgressEvent> listener
    ) {
        return new ModelRequest(
                systemPrompt,
                userPrompt,
                history,
                maxOutputTokens,
                timeoutSeconds,
                workingDirectory,
                authorizedDirectories,
                allowDirectEdits,
                listener
        );
    }
}
