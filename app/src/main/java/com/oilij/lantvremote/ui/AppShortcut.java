package com.oilij.lantvremote.ui;

import androidx.annotation.NonNull;

import java.util.Objects;

/**
 * Immutable model representing a customizable TV app shortcut chip.
 */
public final class AppShortcut {

    private final String id;
    private final String label;
    private final String uri;

    public AppShortcut(@NonNull String id, @NonNull String label, @NonNull String uri) {
        this.id = Objects.requireNonNull(id, "id must not be null").trim();
        this.label = Objects.requireNonNull(label, "label must not be null").trim();
        this.uri = Objects.requireNonNull(uri, "uri must not be null").trim();
    }

    @NonNull
    public String getId() {
        return id;
    }

    @NonNull
    public String getLabel() {
        return label;
    }

    @NonNull
    public String getUri() {
        return uri;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof AppShortcut)) {
            return false;
        }
        AppShortcut that = (AppShortcut) o;
        return id.equals(that.id) && label.equals(that.label) && uri.equals(that.uri);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, label, uri);
    }
}
