package com.oilij.lantvremote.discovery;

import java.util.Objects;

/**
 * Represents a discovered or saved Android TV device reachable over LAN.
 */
public final class TvDevice {

    private final String id;
    private final String name;
    private final String ip;
    private final int port;
    private final String certFingerprint;

    public TvDevice(String id, String name, String ip, int port, String certFingerprint) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.name = Objects.requireNonNull(name, "name must not be null");
        this.ip = Objects.requireNonNull(ip, "ip must not be null");
        this.port = port;
        this.certFingerprint = certFingerprint;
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

    public String getCertFingerprint() {
        return certFingerprint;
    }

    public TvDevice withCertFingerprint(String newFingerprint) {
        return new TvDevice(id, name, ip, port, newFingerprint);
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
                && Objects.equals(id, other.id)
                && Objects.equals(name, other.name)
                && Objects.equals(ip, other.ip)
                && Objects.equals(certFingerprint, other.certFingerprint);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, name, ip, port, certFingerprint);
    }

    @Override
    public String toString() {
        return "TvDevice{"
                + "id='" + id + '\''
                + ", name='" + name + '\''
                + ", ip='" + ip + '\''
                + ", port=" + port
                + ", certFingerprint='" + certFingerprint + '\''
                + '}';
    }
}
