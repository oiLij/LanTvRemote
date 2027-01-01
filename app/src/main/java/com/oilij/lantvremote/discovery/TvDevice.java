package com.oilij.lantvremote.discovery;

import androidx.annotation.Nullable;

import com.oilij.lantvremote.protocol.ProtoContract;

import java.util.Objects;

/**
 * Represents a discovered or saved Android TV device reachable over LAN or phone hotspot.
 */
public final class TvDevice {

    private final String id;
    private final String name;
    private final String ip;
    private final int port;
    @Nullable
    private final String certFingerprint;
    private final long lastConnectedAt;

    public TvDevice(
            String id,
            String name,
            String ip,
            int port,
            @Nullable String certFingerprint
    ) {
        this(id, name, ip, port, certFingerprint, 0L);
    }

    public TvDevice(
            String id,
            String name,
            String ip,
            int port,
            @Nullable String certFingerprint,
            long lastConnectedAt
    ) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.ip = Objects.requireNonNull(ip, "ip must not be null");
        this.port = port > 0 ? port : ProtoContract.REMOTE_PORT;
        this.certFingerprint = certFingerprint;
        this.lastConnectedAt = lastConnectedAt;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getIp() {
        return ip;
    }

    public int getPort() {
        return port;
    }

    @Nullable
    public String getCertFingerprint() {
        return certFingerprint;
    }

    public long getLastConnectedAt() {
        return lastConnectedAt;
    }

    public boolean isPaired() {
        return certFingerprint != null && !certFingerprint.isEmpty();
    }

    public TvDevice withCertFingerprint(@Nullable String newFingerprint) {
        return new TvDevice(id, name, ip, port, newFingerprint, lastConnectedAt);
    }

    public TvDevice withIp(String newIp) {
        return new TvDevice(id, name, newIp, port, certFingerprint, lastConnectedAt);
    }

    public TvDevice withName(String newName) {
        return new TvDevice(id, newName, ip, port, certFingerprint, lastConnectedAt);
    }

    public TvDevice withLastConnectedAt(long timestamp) {
        return new TvDevice(id, name, ip, port, certFingerprint, timestamp);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof TvDevice)) {
            return false;
        }
        TvDevice other = (TvDevice) o;
        return port == other.port
                && lastConnectedAt == other.lastConnectedAt
                && Objects.equals(id, other.id)
                && Objects.equals(name, other.name)
                && Objects.equals(ip, other.ip)
                && Objects.equals(certFingerprint, other.certFingerprint);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, ip, port, certFingerprint, lastConnectedAt);
    }

    @Override
    public String toString() {
        return "TvDevice{"
                + "id='" + id + '\''
                + ", name='" + name + '\''
                + ", ip='" + ip + '\''
                + ", port=" + port
                + ", certFingerprint='" + certFingerprint + '\''
                + ", lastConnectedAt=" + lastConnectedAt
                + '}';
    }
}
