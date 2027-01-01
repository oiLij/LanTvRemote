package com.oilij.lantvremote.ui;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * SharedPreferences-backed JSON store for customizable TV app shortcuts with pre-seeded defaults.
 */
public final class AppShortcutStore {

    private static final String PREFS_NAME = "lantvremote_app_shortcuts";
    private static final String KEY_SHORTCUTS_JSON = "shortcuts_json";
    private static final String KEY_SEEDED = "defaults_seeded";

    private static final String FIELD_ID = "id";
    private static final String FIELD_LABEL = "label";
    private static final String FIELD_URI = "uri";

    private final SharedPreferences prefs;
    private final Object lock = new Object();

    public AppShortcutStore(Context context) {
        Context appContext = Objects.requireNonNull(context, "context must not be null")
                .getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public List<AppShortcut> getShortcuts() {
        synchronized (lock) {
            if (!prefs.getBoolean(KEY_SEEDED, false) && !prefs.contains(KEY_SHORTCUTS_JSON)) {
                List<AppShortcut> defaults = createDefaultShortcuts();
                writeShortcutsLocked(defaults);
                return defaults;
            }
            return readShortcutsLocked();
        }
    }

    public void saveShortcuts(List<AppShortcut> shortcuts) {
        Objects.requireNonNull(shortcuts, "shortcuts must not be null");
        synchronized (lock) {
            writeShortcutsLocked(shortcuts);
        }
    }

    public AppShortcut addShortcut(String label, String uri) {
        AppShortcut shortcut = new AppShortcut(UUID.randomUUID().toString(), label, uri);
        synchronized (lock) {
            List<AppShortcut> list = getShortcuts();
            list.add(shortcut);
            writeShortcutsLocked(list);
        }
        return shortcut;
    }

    public void addOrUpdateShortcut(AppShortcut shortcut) {
        Objects.requireNonNull(shortcut, "shortcut must not be null");
        String resolvedId = shortcut.getId().isEmpty()
                ? UUID.randomUUID().toString()
                : shortcut.getId();
        AppShortcut normalized = new AppShortcut(resolvedId, shortcut.getLabel(), shortcut.getUri());
        synchronized (lock) {
            List<AppShortcut> list = getShortcuts();
            int existingIdx = -1;
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).getId().equals(normalized.getId())) {
                    existingIdx = i;
                    break;
                }
            }
            if (existingIdx >= 0) {
                list.set(existingIdx, normalized);
            } else {
                list.add(normalized);
            }
            writeShortcutsLocked(list);
        }
    }

    public void deleteShortcut(String id) {
        if (id == null || id.trim().isEmpty()) {
            return;
        }
        synchronized (lock) {
            List<AppShortcut> list = getShortcuts();
            boolean changed = false;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (id.equals(list.get(i).getId())) {
                    list.remove(i);
                    changed = true;
                }
            }
            if (changed) {
                writeShortcutsLocked(list);
            }
        }
    }

    public List<AppShortcut> resetToDefaults() {
        synchronized (lock) {
            List<AppShortcut> defaults = createDefaultShortcuts();
            writeShortcutsLocked(defaults);
            return defaults;
        }
    }

    public static List<AppShortcut> createDefaultShortcuts() {
        List<AppShortcut> defaults = new ArrayList<>(4);
        defaults.add(new AppShortcut("default_youtube", "YouTube", "https://www.youtube.com"));
        defaults.add(new AppShortcut("default_vlc", "VLC", "vlc://"));
        defaults.add(new AppShortcut(
                "default_smarttube",
                "SmartTube",
                "market://launch?id=com.teamsmart.videomanager.tv"
        ));
        defaults.add(new AppShortcut(
                "default_jsplayer",
                "JSPlayer",
                "market://launch?id=com.oilij.jsplayer"
        ));
        return defaults;
    }

    private List<AppShortcut> readShortcutsLocked() {
        String raw = prefs.getString(KEY_SHORTCUTS_JSON, null);
        List<AppShortcut> list = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return list;
        }
        try {
            JSONArray array = new JSONArray(raw);
            for (int i = 0; i < array.length(); i++) {
                JSONObject obj = array.optJSONObject(i);
                if (obj == null) {
                    continue;
                }
                String id = obj.optString(FIELD_ID, "").trim();
                String label = obj.optString(FIELD_LABEL, "").trim();
                String uri = obj.optString(FIELD_URI, "").trim();
                if (id.isEmpty() || label.isEmpty() || uri.isEmpty()) {
                    continue;
                }
                list.add(new AppShortcut(id, label, uri));
            }
        } catch (JSONException ignored) {
            return createDefaultShortcuts();
        }
        return list;
    }

    private void writeShortcutsLocked(List<AppShortcut> shortcuts) {
        JSONArray array = new JSONArray();
        for (AppShortcut shortcut : shortcuts) {
            if (shortcut.getLabel().isEmpty() || shortcut.getUri().isEmpty()) {
                continue;
            }
            try {
                JSONObject obj = new JSONObject();
                obj.put(FIELD_ID, shortcut.getId().isEmpty()
                        ? UUID.randomUUID().toString()
                        : shortcut.getId());
                obj.put(FIELD_LABEL, shortcut.getLabel());
                obj.put(FIELD_URI, shortcut.getUri());
                array.put(obj);
            } catch (JSONException ignored) {
                // Standard strings cannot fail JSON serialization
            }
        }
        prefs.edit()
                .putBoolean(KEY_SEEDED, true)
                .putString(KEY_SHORTCUTS_JSON, array.toString())
                .apply();
    }
}
