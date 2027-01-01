package com.oilij.lantvremote.ui;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.appcompat.app.AppCompatDelegate;

import java.util.Objects;

/**
 * SharedPreferences-backed user preferences for hardware volume keys, haptics,
 * keep-screen-on, control mode (D-Pad vs Touchpad), and Material 3 theme mode.
 */
public final class AppSettings {

    private static final String PREFS_NAME = "lantvremote_app_settings";
    private static final String KEY_HARDWARE_VOLUME_ENABLED = "hardware_volume_enabled";
    private static final String KEY_HAPTICS_ENABLED = "haptics_enabled";
    private static final String KEY_KEEP_SCREEN_ON = "keep_screen_on";
    private static final String KEY_TOUCHPAD_MODE = "touchpad_mode";
    private static final String KEY_THEME_MODE = "theme_mode";

    private final SharedPreferences prefs;

    public AppSettings(Context context) {
        Context appContext = Objects.requireNonNull(context, "context must not be null")
                .getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public boolean isHardwareVolumeEnabled() {
        return prefs.getBoolean(KEY_HARDWARE_VOLUME_ENABLED, true);
    }

    public void setHardwareVolumeEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_HARDWARE_VOLUME_ENABLED, enabled).apply();
    }

    public boolean isHapticsEnabled() {
        return prefs.getBoolean(KEY_HAPTICS_ENABLED, true);
    }

    public void setHapticsEnabled(boolean enabled) {
        prefs.edit().putBoolean(KEY_HAPTICS_ENABLED, enabled).apply();
    }

    public boolean isKeepScreenOn() {
        return prefs.getBoolean(KEY_KEEP_SCREEN_ON, false);
    }

    public void setKeepScreenOn(boolean enabled) {
        prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, enabled).apply();
    }

    public boolean isTouchpadMode() {
        return prefs.getBoolean(KEY_TOUCHPAD_MODE, false);
    }

    public void setTouchpadMode(boolean enabled) {
        prefs.edit().putBoolean(KEY_TOUCHPAD_MODE, enabled).apply();
    }

    public int getThemeMode() {
        int mode = prefs.getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
        return sanitizeThemeMode(mode);
    }

    public void setThemeMode(int mode) {
        int sanitized = sanitizeThemeMode(mode);
        prefs.edit().putInt(KEY_THEME_MODE, sanitized).apply();
    }

    public void applySavedThemeMode() {
        AppCompatDelegate.setDefaultNightMode(getThemeMode());
    }

    private static int sanitizeThemeMode(int mode) {
        if (mode == AppCompatDelegate.MODE_NIGHT_YES || mode == AppCompatDelegate.MODE_NIGHT_NO) {
            return mode;
        }
        return AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
    }
}
