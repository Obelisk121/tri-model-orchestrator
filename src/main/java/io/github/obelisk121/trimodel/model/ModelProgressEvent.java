package io.github.obelisk121.trimodel.model;

/**
 * Real-time execution progress event emitted by model clients (especially local CLI agents
 * such as Claude Code, Codex, and Antigravity) while inspecting files, reasoning, or editing code.
 */
public record ModelProgressEvent(
        Kind kind,
        String message,
        String filePath,
        String streamDelta,
        long charsReceived
) {
    public enum Kind {
        CONNECTED,
        DELIVERED,
        ACKNOWLEDGED,
        THINKING,
        SEARCHING,
        READING_FILE,
        EDITING_FILE,
        WRITING_OUTPUT,
        SELF_HEALING,
        FAILOVER,
        HEARTBEAT
    }

    public ModelProgressEvent {
        kind = kind == null ? Kind.HEARTBEAT : kind;
        message = message == null ? "" : message.trim();
        filePath = filePath == null ? "" : filePath.trim();
        streamDelta = streamDelta == null ? "" : streamDelta;
        charsReceived = Math.max(0L, charsReceived);
    }

    public static ModelProgressEvent of(Kind kind, String message, String filePath, long charsReceived) {
        return new ModelProgressEvent(kind, message, filePath, "", charsReceived);
    }

    public static ModelProgressEvent withStreamDelta(
            Kind kind,
            String message,
            String filePath,
            String streamDelta,
            long charsReceived
    ) {
        return new ModelProgressEvent(kind, message, filePath, streamDelta, charsReceived);
    }

    public static ModelProgressEvent heartbeat(long charsReceived) {
        return new ModelProgressEvent(Kind.HEARTBEAT, "", "", "", charsReceived);
    }
}
