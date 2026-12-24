package io.github.obelisk121.trimodel.settings;

import io.github.obelisk121.trimodel.model.ModelProviderType;

/**
 * Shared IDE-agnostic configuration contract implemented by both JetBrains IDE
 * {@code TriModelSettings} and the standalone {@code StudioConfigStore}.
 */
public interface OrchestratorSettingsView {
    ProviderConfig getProviderConfig(ModelProviderType type);

    void setProviderConfig(ModelProviderType type, ProviderConfig config);

    void setAutoDetectedOnce(boolean autoDetectedOnce);

    default void notifySettingsChanged() {
    }
}
