package com.oilij.lantvremote.discovery;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.Nullable;

import com.oilij.lantvremote.protocol.ProtoContract;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * SharedPreferences-backed JSON persistence for paired Android TV devices.
 */
public final class TvStore {

    private static final String PREFS_NAME = "lantvremote_tv_store";
    private static final String KEY_DEVICES_JSON = "saved_devices_json";
    private static final String KEY_LAST_DEVICE_ID = "last_device_id";

    private static final String FIELD_ID = "id";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_IP = "ip";
    private static final String FIELD_PORT = "port";
    private static final String FIELD_CERT_FINGERPRINT = "certFingerprint";
    private static final String FIELD_LAST_CONNECTED_AT = "lastConnectedAt";

    private final SharedPreferences prefs;
    private final Object lock = new Object();

    public TvStore(Context context) {
        Context appContext = Objects.requireNonNull(context, "context must not be null").getApplicationContext();
        this.prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public List<TvDevice> getSavedDevices() {
        synchronized (lock) {
            List<TvDevice> devices = readDevicesLocked();
            String lastId = prefs.getString(KEY_LAST_DEVICE_ID, null);
            Collections.sort(devices, (a, b) -> {
                if (lastId != null) {
                    boolean aIsLast = lastId.equals(a.getId());
                    boolean bIsLast = lastId.equals(b.getId());
                    if (aIsLast != bIsLast) {
                        return aIsLast ? -1 : 1;
                    }
                }
                return Long.compare(b.getLastConnectedAt(), a.getLastConnectedAt());
            });
            return devices;
        }
    }

    @Nullable
    public TvDevice getLastDevice() {
        synchronized (lock) {
            List<TvDevice> devices = readDevicesLocked();
            if (devices.isEmpty()) {
                return null;
            }
            String lastId = prefs.getString(KEY_LAST_DEVICE_ID, null);
            if (lastId != null) {
                for (TvDevice device : devices) {
                    if (lastId.equals(device.getId())) {
                        return device;
                    }
                }
            }
            TvDevice best = devices.get(0);
            for (TvDevice device : devices) {
                if (device.getLastConnectedAt() > best.getLastConnectedAt()) {
                    best = device;
                }
            }
            return best;
        }
    }

    public void saveOrUpdateDevice(TvDevice device) {
        Objects.requireNonNull(device, "device must not be null");
        long timestamp = device.getLastConnectedAt() > 0
                ? device.getLastConnectedAt()
                : System.currentTimeMillis();
        TvDevice normalized = new TvDevice(
                device.getId(),
                device.getName(),
                device.getIp(),
                device.getPort() > 0 ? device.getPort() : ProtoContract.REMOTE_PORT,
                device.getCertFingerprint(),
                timestamp
        );

        synchronized (lock) {
            List<TvDevice> devices = readDevicesLocked();
            int existingIdx = -1;
            for (int i = 0; i < devices.size(); i++) {
                TvDevice existing = devices.get(i);
                if (existing.getId().equals(normalized.getId())
                        || (normalized.getCertFingerprint() != null
                        && normalized.getCertFingerprint().equals(existing.getCertFingerprint()))) {
                    existingIdx = i;
                    break;
                }
            }
            if (existingIdx >= 0) {
                devices.set(existingIdx, normalized);
            } else {
                devices.add(normalized);
            }
            writeDevicesLocked(devices);
            prefs.edit().putString(KEY_LAST_DEVICE_ID, normalized.getId()).apply();
        }
    }

    public void updateDeviceIp(String id, String newIp) {
        if (id == null || newIp == null || newIp.trim().isEmpty()) {
            return;
        }
        String trimmedIp = newIp.trim();
        synchronized (lock) {
            List<TvDevice> devices = readDevicesLocked();
            boolean updated = false;
            for (int i = 0; i < devices.size(); i++) {
                TvDevice device = devices.get(i);
                if (id.equals(device.getId())) {
                    devices.set(i, device.withIp(trimmedIp).withLastConnectedAt(System.currentTimeMillis()));
                    updated = true;
                    break;
                }
            }
            if (updated) {
                writeDevicesLocked(devices);
            }
        }
    }

    public void removeDevice(String id) {
        if (id == null) {
            return;
        }
        synchronized (lock) {
            List<TvDevice> devices = readDevicesLocked();
            boolean removed = false;
            for (int i = devices.size() - 1; i >= 0; i--) {
                if (id.equals(devices.get(i).getId())) {
                    devices.remove(i);
                    removed = true;
                }
            }
            if (removed) {
                writeDevicesLocked(devices);
            }
            String lastId = prefs.getString(KEY_LAST_DEVICE_ID, null);
            if (id.equals(lastId)) {
                prefs.edit().remove(KEY_LAST_DEVICE_ID).apply();
            }
        }
    }

    public void setLastDeviceId(String id) {
        synchronized (lock) {
            if (id == null) {
                prefs.edit().remove(KEY_LAST_DEVICE_ID).apply();
            } else {
                prefs.edit().putString(KEY_LAST_DEVICE_ID, id).apply();
            }
        }
    }

    @Nullable
    public TvDevice findByIp(String ip) {
        if (ip == null) {
            return null;
        }
        synchronized (lock) {
            for (TvDevice device : readDevicesLocked()) {
                if (ip.equals(device.getIp())) {
                    return device;
                }
            }
            return null;
        }
    }

    private List<TvDevice> readDevicesLocked() {
        String raw = prefs.getString(KEY_DEVICES_JSON, null);
        List<TvDevice> list = new ArrayList<>();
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
                String id = obj.optString(FIELD_ID, "");
                String name = obj.optString(FIELD_NAME, "");
                String ip = obj.optString(FIELD_IP, "");
                if (id.isEmpty() || ip.isEmpty()) {
                    continue;
                }
                int port = obj.optInt(FIELD_PORT, ProtoContract.REMOTE_PORT);
                String fp = obj.isNull(FIELD_CERT_FINGERPRINT)
                        ? null
                        : obj.optString(FIELD_CERT_FINGERPRINT, null);
                long lastConnectedAt = obj.optLong(FIELD_LAST_CONNECTED_AT, 0L);
                list.add(new TvDevice(
                        id,
                        name.isEmpty() ? ip : name,
                        ip,
                        port > 0 ? port : ProtoContract.REMOTE_PORT,
                        fp,
                        lastConnectedAt
                ));
            }
        } catch (JSONException ignored) {
            // Corrupt JSON falls back to empty list rather than crashing startup
        }
        return list;
    }

    private void writeDevicesLocked(List<TvDevice> devices) {
        JSONArray array = new JSONArray();
        for (TvDevice device : devices) {
            try {
                JSONObject obj = new JSONObject();
                obj.put(FIELD_ID, device.getId());
                obj.put(FIELD_NAME, device.getName());
                obj.put(FIELD_IP, device.getIp());
                obj.put(FIELD_PORT, device.getPort());
                if (device.getCertFingerprint() != null) {
                    obj.put(FIELD_CERT_FINGERPRINT, device.getCertFingerprint());
                } else {
                    obj.put(FIELD_CERT_FINGERPRINT, JSONObject.NULL);
                }
                obj.put(FIELD_LAST_CONNECTED_AT, device.getLastConnectedAt());
                array.put(obj);
            } catch (JSONException ignored) {
                // Standard primitives cannot fail JSON serialization
            }
        }
        prefs.edit().putString(KEY_DEVICES_JSON, array.toString()).apply();
    }
}
