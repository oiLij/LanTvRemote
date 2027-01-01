package com.oilij.lantvremote.protocol;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.oilij.lantvremote.crypto.Pkcs12IdentityStore;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Objects;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * Temporary Branch 2 verification probe on port 6466 that verifies mutual TLS trust and
 * pinned server certificate fingerprint without starting a full remote control session.
 */
public final class TlsVerifyProbe {

    public enum Status {
        REACHABLE_PAIRED,
        NEEDS_PAIRING,
        CERT_MISMATCH,
        UNREACHABLE
    }

    public static final class ProbeResult {
        private final Status status;
        private final String ip;
        @Nullable
        private final String observedFingerprint;
        @Nullable
        private final String detail;

        public ProbeResult(
                Status status,
                String ip,
                @Nullable String observedFingerprint,
                @Nullable String detail
        ) {
            this.status = Objects.requireNonNull(status, "status must not be null");
            this.ip = Objects.requireNonNull(ip, "ip must not be null");
            this.observedFingerprint = observedFingerprint;
            this.detail = detail;
        }

        public Status getStatus() {
            return status;
        }

        public String getIp() {
            return ip;
        }

        @Nullable
        public String getObservedFingerprint() {
            return observedFingerprint;
        }

        @Nullable
        public String getDetail() {
            return detail;
        }
    }

    public interface Callback {
        void onResult(ProbeResult result);
    }

    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 1200;
    private static final int POST_HANDSHAKE_PEEK_MS = 450;

    private TlsVerifyProbe() {
    }

    public static void probeAsync(
            Pkcs12IdentityStore identityStore,
            String ip,
            int port,
            @Nullable String expectedFingerprint,
            Callback callback
    ) {
        Objects.requireNonNull(identityStore, "identityStore must not be null");
        Objects.requireNonNull(ip, "ip must not be null");
        Objects.requireNonNull(callback, "callback must not be null");

        Handler mainHandler = new Handler(Looper.getMainLooper());
        new Thread(() -> {
            ProbeResult result = probeSync(
                    identityStore,
                    ip,
                    port > 0 ? port : ProtoContract.REMOTE_PORT,
                    expectedFingerprint,
                    DEFAULT_CONNECT_TIMEOUT_MS
            );
            mainHandler.post(() -> callback.onResult(result));
        }, "tls-verify-probe").start();
    }

    public static ProbeResult probeSync(
            Pkcs12IdentityStore identityStore,
            String ip,
            int port,
            @Nullable String expectedFingerprint,
            int timeoutMs
    ) {
        int resolvedPort = port > 0 ? port : ProtoContract.REMOTE_PORT;
        Socket tcpSocket = new Socket();
        SSLSocket sslSocket = null;
        try {
            tcpSocket.connect(new InetSocketAddress(ip, resolvedPort), timeoutMs);
            tcpSocket.setTcpNoDelay(true);
        } catch (IOException e) {
            closeQuietly(tcpSocket);
            return new ProbeResult(Status.UNREACHABLE, ip, null, e.getMessage());
        }

        try {
            identityStore.ensureClientIdentity(Pkcs12IdentityStore.DEFAULT_COMMON_NAME);
            Pkcs12IdentityStore.PeerCertCaptor captor = new Pkcs12IdentityStore.PeerCertCaptor();
            SSLContext sslContext = identityStore.createSslContext(captor);

            sslSocket = (SSLSocket) sslContext.getSocketFactory().createSocket(
                    tcpSocket,
                    ip,
                    resolvedPort,
                    true
            );
            sslSocket.setSoTimeout(timeoutMs);
            sslSocket.startHandshake();

            // In TLS 1.3 mutual TLS, client cert rejection arrives on the first read
            sslSocket.setSoTimeout(POST_HANDSHAKE_PEEK_MS);
            try {
                int firstByte = sslSocket.getInputStream().read();
                if (firstByte == -1) {
                    return new ProbeResult(
                            Status.NEEDS_PAIRING,
                            ip,
                            captor.getFingerprint(),
                            "TV closed TLS session immediately"
                    );
                }
            } catch (SocketTimeoutException timeoutOk) {
                // TV kept mutual TLS session open without rejecting client cert
            }

            String observed = captor.getFingerprint();
            if (expectedFingerprint != null && !expectedFingerprint.isEmpty()) {
                if (observed == null || !expectedFingerprint.equalsIgnoreCase(observed)) {
                    return new ProbeResult(
                            Status.CERT_MISMATCH,
                            ip,
                            observed,
                            "Pinned TV certificate fingerprint mismatch"
                    );
                }
            }
            return new ProbeResult(Status.REACHABLE_PAIRED, ip, observed, null);
        } catch (SSLException e) {
            return new ProbeResult(Status.NEEDS_PAIRING, ip, null, e.getMessage());
        } catch (Exception e) {
            return new ProbeResult(Status.UNREACHABLE, ip, null, e.getMessage());
        } finally {
            closeQuietly(sslSocket);
            closeQuietly(tcpSocket);
        }
    }

    private static void closeQuietly(@Nullable Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }
}
