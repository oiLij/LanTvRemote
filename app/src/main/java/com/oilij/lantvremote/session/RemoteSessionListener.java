package com.oilij.lantvremote.session;

import androidx.annotation.Nullable;

import com.oilij.lantvremote.discovery.TvDevice;

/**
 * Listener for live Android TV Remote Protocol v2 control session events.
 * All callbacks are dispatched on the Android main thread.
 */
public interface RemoteSessionListener {

    void onStateChanged(ConnectionState state, @Nullable TvDevice device, @Nullable String detail);

    void onPowerStateChanged(boolean poweredOn);

    void onVolumeChanged(int level, int max, boolean muted);

    void onForegroundAppChanged(String appPackage, String appLabel);

    void onImeStateChanged(ImeStateSnapshot snapshot);

    void onRemoteError(String message);

    default void onImeShowRequested(ImeStateSnapshot snapshot) {
        // Optional signal when TV explicitly asks to open/focus the IME input
    }
}
