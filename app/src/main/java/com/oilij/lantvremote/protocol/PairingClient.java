package com.oilij.lantvremote.protocol;

import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.google.protobuf.ByteString;
import com.oilij.lantvremote.crypto.PairingCrypto;
import com.oilij.lantvremote.crypto.Pkcs12IdentityStore;
import com.oilij.lantvremote.discovery.TvDevice;
import com.oilij.lantvremote.discovery.TvStore;
import com.oilij.lantvremote.proto.PairingConfiguration;
import com.oilij.lantvremote.proto.PairingEncoding;
import com.oilij.lantvremote.proto.PairingMessage;
import com.oilij.lantvremote.proto.PairingOption;
import com.oilij.lantvremote.proto.PairingRequest;
import com.oilij.lantvremote.proto.PairingSecret;
import com.oilij.lantvremote.proto.RoleType;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.interfaces.RSAPublicKey;
import java.util.Objects;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;

/**
 * Android TV Remote Protocol v2 pairing client operating on TCP port 6467 over mutual TLS.
 */
public final class PairingClient {

    public interface Listener {
        void onPinRequired(String tvName);

        void onInvalidPinLocal(String message);

        void onPairingSuccess(TvDevice pairedDevice);

        void onPairingError(String message);
    }

    public static final String PAIRING_SERVICE_NAME = "com.oilij.lantvremote";
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int HANDSHAKE_IO_TIMEOUT_MS = 15000;
    private static final int HEX_PIN_LENGTH = 6;
    private static final String LOCAL_MISMATCH_MESSAGE =
            "Code doesn't match. Check the 6 characters on your TV.";

    private final Pkcs12IdentityStore identityStore;
    private final TvStore tvStore;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final BlockingQueue<byte[]> pendingSecretQueue = new LinkedBlockingQueue<>(1);

    private final Object socketLock = new Object();
    @Nullable
    private Socket tcpSocket;
    @Nullable
    private SSLSocket sslSocket;
    @Nullable
    private Thread workerThread;

    @Nullable
    private volatile Listener activeListener;
    @Nullable
    private volatile RSAPublicKey clientPublicKey;
    @Nullable
    private volatile RSAPublicKey serverPublicKey;
    private volatile boolean awaitingPin = false;

    public PairingClient(Pkcs12IdentityStore identityStore, TvStore tvStore) {
        this.identityStore = Objects.requireNonNull(identityStore, "identityStore must not be null");
        this.tvStore = Objects.requireNonNull(tvStore, "tvStore must not be null");
    }

    public void startPairing(String ip, @Nullable String fallbackName, Listener listener) {
        Objects.requireNonNull(ip, "ip must not be null");
        Objects.requireNonNull(listener, "listener must not be null");
        cancel();

        cancelled.set(false);
        pendingSecretQueue.clear();
        awaitingPin = false;
        clientPublicKey = null;
        serverPublicKey = null;
        activeListener = listener;

        String targetIp = ip.trim();
        String defaultName = (fallbackName != null && !fallbackName.trim().isEmpty())
                ? fallbackName.trim()
                : "Android TV (" + targetIp + ")";

        Thread thread = new Thread(
                () -> runPairingSession(targetIp, defaultName),
                "pairing-client-worker"
        );
        synchronized (socketLock) {
            workerThread = thread;
        }
        thread.start();
    }

    public void submitPin(String hexPin) {
        if (cancelled.get()) {
            return;
        }
        Listener listener = activeListener;
        if (!awaitingPin || clientPublicKey == null || serverPublicKey == null) {
            if (listener != null) {
                mainHandler.post(() -> listener.onPairingError("Pairing session is not ready for PIN."));
            }
            return;
        }

        String normalized = PairingCrypto.normalizeHexPin(hexPin);
        if (!PairingCrypto.isValidSixCharHexPin(normalized)) {
            if (listener != null) {
                mainHandler.post(() -> listener.onInvalidPinLocal(LOCAL_MISMATCH_MESSAGE));
            }
            return;
        }

        PairingCrypto.PairingHashResult result = PairingCrypto.computePairingDigest(
                clientPublicKey,
                serverPublicKey,
                normalized
        );
        if (!result.matchesFirstByte()) {
            // Keep socket open so the user can correct typos immediately
            if (listener != null) {
                mainHandler.post(() -> listener.onInvalidPinLocal(LOCAL_MISMATCH_MESSAGE));
            }
            return;
        }

        awaitingPin = false;
        pendingSecretQueue.clear();
        pendingSecretQueue.offer(result.getDigest());
    }

    public void cancel() {
        cancelled.set(true);
        awaitingPin = false;
        activeListener = null;
        pendingSecretQueue.clear();

        Socket tcpToClose;
        SSLSocket sslToClose;
        Thread threadToInterrupt;
        synchronized (socketLock) {
            sslToClose = sslSocket;
            sslSocket = null;
            tcpToClose = tcpSocket;
            tcpSocket = null;
            threadToInterrupt = workerThread;
            workerThread = null;
        }

        closeQuietly(sslToClose);
        closeQuietly(tcpToClose);
        if (threadToInterrupt != null) {
            threadToInterrupt.interrupt();
        }
    }

    private void runPairingSession(String ip, String defaultName) {
        try {
            identityStore.ensureClientIdentity(Pkcs12IdentityStore.DEFAULT_COMMON_NAME);
            RSAPublicKey localPub = identityStore.getClientRsaPublicKey();
            if (localPub == null) {
                throw new IllegalStateException("Client RSA public key unavailable");
            }
            this.clientPublicKey = localPub;

            Pkcs12IdentityStore.PeerCertCaptor certCaptor = new Pkcs12IdentityStore.PeerCertCaptor();
            SSLContext sslContext = identityStore.createSslContext(certCaptor);

            Socket plain = new Socket();
            synchronized (socketLock) {
                if (cancelled.get()) {
                    closeQuietly(plain);
                    return;
                }
                tcpSocket = plain;
            }
            plain.connect(new InetSocketAddress(ip, ProtoContract.PAIRING_PORT), CONNECT_TIMEOUT_MS);
            plain.setTcpNoDelay(true);
            plain.setSoTimeout(HANDSHAKE_IO_TIMEOUT_MS);

            SSLSocket ssl = (SSLSocket) sslContext.getSocketFactory().createSocket(
                    plain,
                    ip,
                    ProtoContract.PAIRING_PORT,
                    true
            );
            synchronized (socketLock) {
                if (cancelled.get()) {
                    closeQuietly(ssl);
                    return;
                }
                sslSocket = ssl;
            }
            ssl.setTcpNoDelay(true);
            ssl.setSoTimeout(HANDSHAKE_IO_TIMEOUT_MS);
            ssl.startHandshake();

            RSAPublicKey remotePub = certCaptor.getServerPublicKey();
            String serverFingerprint = certCaptor.getFingerprint();
            if (remotePub == null || serverFingerprint == null || serverFingerprint.isEmpty()) {
                throw new IOException("TV did not provide a valid RSA certificate");
            }
            this.serverPublicKey = remotePub;

            OutputStream out = ssl.getOutputStream();
            InputStream in = ssl.getInputStream();

            // 1. Send PairingRequest -> 2. Read PairingRequestAck
            String clientName = (Build.MODEL != null && !Build.MODEL.trim().isEmpty())
                    ? Build.MODEL.trim()
                    : Pkcs12IdentityStore.DEFAULT_COMMON_NAME;
            PairingMessage requestMsg = PairingMessage.newBuilder()
                    .setProtocolVersion(ProtoContract.PROTOCOL_VERSION)
                    .setStatus(PairingMessage.Status.STATUS_OK)
                    .setPairingRequest(
                            PairingRequest.newBuilder()
                                    .setServiceName(PAIRING_SERVICE_NAME)
                                    .setClientName(clientName)
                                    .build()
                    )
                    .build();
            sendMessage(out, requestMsg);

            PairingMessage requestAck = readRequiredMessage(in, "PairingRequestAck");
            if (!requestAck.hasPairingRequestAck()) {
                throw new IOException("Expected PairingRequestAck from TV");
            }
            String serverName = requestAck.getPairingRequestAck().getServerName();
            String resolvedName = (serverName != null && !serverName.trim().isEmpty())
                    ? serverName.trim()
                    : defaultName;

            // 3. Send PairingOption -> 4. Read PairingOption
            PairingEncoding hexEncoding = PairingEncoding.newBuilder()
                    .setType(PairingEncoding.EncodingType.ENCODING_TYPE_HEXADECIMAL)
                    .setSymbolLength(HEX_PIN_LENGTH)
                    .build();
            PairingMessage optionMsg = PairingMessage.newBuilder()
                    .setProtocolVersion(ProtoContract.PROTOCOL_VERSION)
                    .setStatus(PairingMessage.Status.STATUS_OK)
                    .setPairingOption(
                            PairingOption.newBuilder()
                                    .addInputEncodings(hexEncoding)
                                    .setPreferredRole(RoleType.ROLE_TYPE_INPUT)
                                    .build()
                    )
                    .build();
            sendMessage(out, optionMsg);

            PairingMessage serverOption = readRequiredMessage(in, "PairingOption");
            if (!serverOption.hasPairingOption()) {
                throw new IOException("Expected PairingOption from TV");
            }

            // 5. Send PairingConfiguration -> 6. Read PairingConfigurationAck
            PairingMessage configMsg = PairingMessage.newBuilder()
                    .setProtocolVersion(ProtoContract.PROTOCOL_VERSION)
                    .setStatus(PairingMessage.Status.STATUS_OK)
                    .setPairingConfiguration(
                            PairingConfiguration.newBuilder()
                                    .setEncoding(hexEncoding)
                                    .setClientRole(RoleType.ROLE_TYPE_INPUT)
                                    .build()
                    )
                    .build();
            sendMessage(out, configMsg);

            PairingMessage configAck = readRequiredMessage(in, "PairingConfigurationAck");
            if (!configAck.hasPairingConfigurationAck()) {
                throw new IOException("Expected PairingConfigurationAck from TV");
            }

            // TV is now displaying the 6-character hex code on screen
            awaitingPin = true;
            notifyPinRequired(resolvedName);

            // Wait for valid local digest from submitPin()
            byte[] secretDigest = pendingSecretQueue.take();
            if (cancelled.get()) {
                return;
            }

            ssl.setSoTimeout(HANDSHAKE_IO_TIMEOUT_MS);
            PairingMessage secretMsg = PairingMessage.newBuilder()
                    .setProtocolVersion(ProtoContract.PROTOCOL_VERSION)
                    .setStatus(PairingMessage.Status.STATUS_OK)
                    .setPairingSecret(
                            PairingSecret.newBuilder()
                                    .setSecret(ByteString.copyFrom(secretDigest))
                                    .build()
                    )
                    .build();
            sendMessage(out, secretMsg);

            PairingMessage secretAck = readRequiredMessage(in, "PairingSecretAck");
            if (!secretAck.hasPairingSecretAck()) {
                throw new IOException("Expected PairingSecretAck from TV");
            }

            TvDevice pairedDevice = new TvDevice(
                    serverFingerprint,
                    resolvedName,
                    ip,
                    ProtoContract.REMOTE_PORT,
                    serverFingerprint,
                    System.currentTimeMillis()
            );
            tvStore.saveOrUpdateDevice(pairedDevice);
            identityStore.saveTrustedFingerprint(pairedDevice.getId(), serverFingerprint);
            notifyPairingSuccess(pairedDevice);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!cancelled.get()) {
                String msg = e.getMessage();
                notifyPairingError((msg != null && !msg.isEmpty())
                        ? msg
                        : "Pairing failed with TV at " + ip);
            }
        } finally {
            closeSessionSocketsOnly();
        }
    }

    private void sendMessage(OutputStream out, PairingMessage message) throws IOException {
        message.writeDelimitedTo(out);
        out.flush();
    }

    private PairingMessage readRequiredMessage(InputStream in, String stepName) throws IOException {
        PairingMessage message = PairingMessage.parseDelimitedFrom(in);
        if (message == null) {
            throw new IOException("TV closed connection while waiting for " + stepName);
        }
        if (message.getStatus() != PairingMessage.Status.STATUS_OK) {
            throw new IOException("TV returned error status " + message.getStatus() + " at " + stepName);
        }
        return message;
    }

    private void notifyPinRequired(String tvName) {
        mainHandler.post(() -> {
            Listener listener = activeListener;
            if (!cancelled.get() && listener != null) {
                listener.onPinRequired(tvName);
            }
        });
    }

    private void notifyPairingSuccess(TvDevice device) {
        mainHandler.post(() -> {
            Listener listener = activeListener;
            if (!cancelled.get() && listener != null) {
                listener.onPairingSuccess(device);
            }
        });
    }

    private void notifyPairingError(String message) {
        mainHandler.post(() -> {
            Listener listener = activeListener;
            if (!cancelled.get() && listener != null) {
                listener.onPairingError(message);
            }
        });
    }

    private void closeSessionSocketsOnly() {
        Socket tcpToClose;
        SSLSocket sslToClose;
        synchronized (socketLock) {
            sslToClose = sslSocket;
            sslSocket = null;
            tcpToClose = tcpSocket;
            tcpSocket = null;
        }
        closeQuietly(sslToClose);
        closeQuietly(tcpToClose);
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
