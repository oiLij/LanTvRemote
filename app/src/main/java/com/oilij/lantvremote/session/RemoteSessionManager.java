package com.oilij.lantvremote.session;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.oilij.lantvremote.BuildConfig;
import com.oilij.lantvremote.crypto.Pkcs12IdentityStore;
import com.oilij.lantvremote.discovery.TvDevice;
import com.oilij.lantvremote.discovery.TvDiscoveryManager;
import com.oilij.lantvremote.discovery.TvStore;
import com.oilij.lantvremote.proto.RemoteConfigure;
import com.oilij.lantvremote.proto.RemoteDirection;
import com.oilij.lantvremote.proto.RemoteError;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.proto.RemoteMessage;
import com.oilij.lantvremote.proto.RemoteSetVolumeLevel;
import com.oilij.lantvremote.protocol.ProtoContract;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * Single-owner Protocol v2 control session engine managing port-6466 mutual TLS,
 * dual-thread Reader/Writer I/O, priority ping responses, 600 ms wake tap buffering,
 * 20 s background disconnect timer, and live IME synchronization.
 */
public final class RemoteSessionManager {

    private static final int DIRECT_CONNECT_TIMEOUT_MS = 2500;
    private static final int RELOCATION_PORT_TIMEOUT_MS = 300;
    private static final int RELOCATION_CONNECT_TIMEOUT_MS = 1500;
    private static final int SOCKET_READ_TIMEOUT_MS = 12_000;
    private static final long BACKGROUND_DISCONNECT_DELAY_MS = 20_000L;
    private static final long WAKE_BUFFER_MAX_AGE_MS = 600L;
    private static final int WAKE_BUFFER_MAX_ITEMS = 8;
    private static final long[] RECONNECT_BACKOFF_MS = {300L, 800L, 1500L};
    private static final int MAX_FOREGROUND_RECONNECT_ATTEMPTS = 5;

    private final Context appContext;
    private final Pkcs12IdentityStore identityStore;
    private final TvStore tvStore;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<RemoteSessionListener> listeners = new CopyOnWriteArrayList<>();

    private final Object stateLock = new Object();
    private final AtomicLong sessionGeneration = new AtomicLong(0L);
    private final AtomicLong outboundSequence = new AtomicLong(0L);
    private final ArrayDeque<BufferedCommand> wakeTapBuffer = new ArrayDeque<>(WAKE_BUFFER_MAX_ITEMS);

    private final ImeSyncController imeSyncController;

    private ConnectionState currentState = ConnectionState.DISCONNECTED;
    @Nullable
    private TvDevice activeDevice;
    private boolean inForeground = false;
    private int reconnectAttempt = 0;

    @Nullable
    private Socket activeTcpSocket;
    @Nullable
    private SSLSocket activeSslSocket;
    @Nullable
    private Thread activeReaderThread;
    @Nullable
    private Thread activeWriterThread;
    @Nullable
    private PriorityBlockingQueue<OutboundMessage> activeWriterQueue;

    @Nullable
    private Runnable backgroundDisconnectRunnable;
    @Nullable
    private Runnable pendingReconnectRunnable;

    private boolean lastPoweredOn = true;
    private int lastVolumeLevel = -1;
    private int lastVolumeMax = 0;
    private boolean lastVolumeMuted = false;
    private String lastAppPackage = "";
    private String lastAppLabel = "";

    public RemoteSessionManager(
            Context context,
            Pkcs12IdentityStore identityStore,
            TvStore tvStore
    ) {
        this.appContext = Objects.requireNonNull(context, "context must not be null").getApplicationContext();
        this.identityStore = Objects.requireNonNull(identityStore, "identityStore must not be null");
        this.tvStore = Objects.requireNonNull(tvStore, "tvStore must not be null");
        this.imeSyncController = new ImeSyncController(new ImeSyncController.Transport() {
            @Override
            public void sendRemoteMessage(RemoteMessage message) {
                enqueueNormalMessage(message);
            }

            @Override
            public void onImeSnapshotChanged(ImeStateSnapshot snapshot) {
                dispatchImeStateChanged(snapshot);
            }

            @Override
            public void onForegroundAppChanged(String appPackage, String appLabel) {
                synchronized (stateLock) {
                    lastAppPackage = appPackage != null ? appPackage : "";
                    lastAppLabel = appLabel != null ? appLabel : "";
                }
                dispatchForegroundAppChanged(appPackage != null ? appPackage : "", appLabel != null ? appLabel : "");
            }

            @Override
            public void onImeShowRequested(ImeStateSnapshot snapshot) {
                dispatchImeShowRequested(snapshot);
            }
        });
    }

    public void addListener(RemoteSessionListener listener) {
        if (listener != null) {
            listeners.addIfAbsent(listener);
        }
    }

    public void removeListener(RemoteSessionListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public ConnectionState getState() {
        synchronized (stateLock) {
            return currentState;
        }
    }

    public boolean isConnectedOrReconnecting() {
        synchronized (stateLock) {
            return currentState == ConnectionState.READY
                    || isConnectingState(currentState)
                    || pendingReconnectRunnable != null;
        }
    }

    @Nullable
    public TvDevice getActiveDevice() {
        synchronized (stateLock) {
            return activeDevice;
        }
    }

    public ImeStateSnapshot getImeStateSnapshot() {
        return imeSyncController.getSnapshot();
    }

    public boolean isPoweredOn() {
        synchronized (stateLock) {
            return lastPoweredOn;
        }
    }

    public boolean hasVolumeInfo() {
        synchronized (stateLock) {
            return lastVolumeLevel >= 0;
        }
    }

    public int getLastVolumeLevel() {
        synchronized (stateLock) {
            return lastVolumeLevel;
        }
    }

    public int getLastVolumeMax() {
        synchronized (stateLock) {
            return lastVolumeMax;
        }
    }

    public boolean isLastVolumeMuted() {
        synchronized (stateLock) {
            return lastVolumeMuted;
        }
    }

    public void connect(TvDevice device) {
        Objects.requireNonNull(device, "device must not be null");
        synchronized (stateLock) {
            inForeground = true;
            cancelBackgroundDisconnectLocked();
            cancelPendingReconnectLocked();
            reconnectAttempt = 0;

            if (activeDevice != null && !activeDevice.getId().equals(device.getId())) {
                wakeTapBuffer.clear();
            }
        }
        startConnectionInternal(device, true);
    }

    public void onForegroundResume(@Nullable TvDevice savedDevice) {
        boolean shouldConnect = false;
        TvDevice targetDevice;

        synchronized (stateLock) {
            inForeground = true;
            cancelBackgroundDisconnectLocked();

            targetDevice = savedDevice != null ? savedDevice : activeDevice;
            if (targetDevice == null) {
                currentState = ConnectionState.DISCONNECTED;
                activeDevice = null;
                dispatchStateChanged(ConnectionState.DISCONNECTED, null, null);
                return;
            }

            boolean sameDevice = activeDevice != null && activeDevice.getId().equals(targetDevice.getId());
            if (sameDevice && currentState == ConnectionState.READY && isSocketConnectedLocked()) {
                // Already live and ready — zero reconnect needed
                return;
            }
            if (sameDevice && isConnectingState(currentState)) {
                return;
            }

            reconnectAttempt = 0;
            shouldConnect = true;
        }

        if (shouldConnect) {
            startConnectionInternal(targetDevice, true);
        }
    }

    public void scheduleBackgroundDisconnect() {
        synchronized (stateLock) {
            inForeground = false;
            cancelPendingReconnectLocked();
            cancelBackgroundDisconnectLocked();

            if (currentState == ConnectionState.DISCONNECTED) {
                return;
            }

            Runnable disconnectTask = () -> {
                boolean shouldTearDown;
                synchronized (stateLock) {
                    shouldTearDown = !inForeground;
                    backgroundDisconnectRunnable = null;
                }
                if (shouldTearDown) {
                    disconnectInternal(null);
                }
            };
            backgroundDisconnectRunnable = disconnectTask;
            mainHandler.postDelayed(disconnectTask, BACKGROUND_DISCONNECT_DELAY_MS);
        }
    }

    public void disconnect() {
        synchronized (stateLock) {
            cancelBackgroundDisconnectLocked();
            cancelPendingReconnectLocked();
        }
        disconnectInternal(null);
    }

    public void shutdown() {
        synchronized (stateLock) {
            inForeground = false;
            cancelBackgroundDisconnectLocked();
            cancelPendingReconnectLocked();
            wakeTapBuffer.clear();
        }
        disconnectInternal(null);
        listeners.clear();
    }

    public void sendKey(RemoteKeyCode keyCode, RemoteDirection direction) {
        if (keyCode == null || direction == null) {
            return;
        }
        RemoteMessage msg = ProtoContract.buildKeyInject(keyCode, direction);
        sendOrBufferControlMessage(msg);
    }

    public void sendKeyShort(RemoteKeyCode keyCode) {
        sendKey(keyCode, RemoteDirection.SHORT);
    }

    public void launchAppLink(String input) {
        String normalized = normalizeAppLink(input);
        if (normalized.isEmpty()) {
            return;
        }
        RemoteMessage msg = ProtoContract.buildAppLinkLaunch(normalized);
        sendOrBufferControlMessage(msg);
    }

    /**
     * Normalizes a bare Android package name (no {@code ://} scheme and not an {@code intent:} URI)
     * to {@code market://launch?id=<pkg>}, while passing full URIs verbatim.
     */
    public static String normalizeAppLink(@Nullable String input) {
        if (input == null) {
            return "";
        }
        String trimmed = input.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (trimmed.contains("://") || lower.startsWith("intent:") || lower.startsWith("market:")) {
            return trimmed;
        }
        return "market://launch?id=" + trimmed;
    }

    public void replaceAllText(String newText) {
        imeSyncController.replaceAll(newText);
    }

    public void syncDesiredText(String desiredText) {
        imeSyncController.syncDesiredText(desiredText);
    }

    public void sendBackspaceKey(RemoteDirection direction) {
        sendKey(RemoteKeyCode.KEYCODE_DEL, direction);
    }

    public void sendEnterKey() {
        sendKeyShort(RemoteKeyCode.KEYCODE_ENTER);
    }

    private void sendOrBufferControlMessage(RemoteMessage msg) {
        synchronized (stateLock) {
            if (currentState == ConnectionState.READY && activeWriterQueue != null) {
                activeWriterQueue.offer(OutboundMessage.normal(outboundSequence.incrementAndGet(), msg));
                return;
            }
            if (isConnectingState(currentState)) {
                if (wakeTapBuffer.size() >= WAKE_BUFFER_MAX_ITEMS) {
                    wakeTapBuffer.pollFirst();
                }
                wakeTapBuffer.offerLast(new BufferedCommand(msg, SystemClock.elapsedRealtime()));
            }
        }
    }

    private void enqueueNormalMessage(RemoteMessage msg) {
        synchronized (stateLock) {
            if (currentState == ConnectionState.READY && activeWriterQueue != null) {
                activeWriterQueue.offer(OutboundMessage.normal(outboundSequence.incrementAndGet(), msg));
            }
        }
    }

    private void startConnectionInternal(TvDevice device, boolean allowRelocation) {
        final long gen = sessionGeneration.incrementAndGet();
        closeActiveTransportLockedOrNot(true);
        imeSyncController.reset();

        synchronized (stateLock) {
            cancelPendingReconnectLocked();
            activeDevice = device;
            lastVolumeLevel = -1;
            lastVolumeMax = 0;
            lastVolumeMuted = false;
            currentState = ConnectionState.CONNECTING_TCP;
            dispatchStateChanged(ConnectionState.CONNECTING_TCP, device, null);
        }

        Thread sessionThread = new Thread(
                () -> runSessionLoop(gen, device, allowRelocation),
                "tv-control-session-" + gen
        );
        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                return;
            }
            activeReaderThread = sessionThread;
        }
        sessionThread.start();
    }

    private void disconnectInternal(@Nullable String detail) {
        sessionGeneration.incrementAndGet();
        closeActiveTransportLockedOrNot(true);
        imeSyncController.reset();

        TvDevice deviceSnapshot;
        synchronized (stateLock) {
            wakeTapBuffer.clear();
            currentState = ConnectionState.DISCONNECTED;
            deviceSnapshot = activeDevice;
        }
        dispatchStateChanged(ConnectionState.DISCONNECTED, deviceSnapshot, detail);
    }

    private void runSessionLoop(long gen, TvDevice initialDevice, boolean allowRelocation) {
        TvDevice currentDevice = initialDevice;
        Socket plainSocket = null;
        SSLSocket sslSocket = null;
        boolean reachedReady = false;

        try {
            if (isAborted(gen)) {
                return;
            }

            identityStore.ensureClientIdentity(Pkcs12IdentityStore.DEFAULT_COMMON_NAME);
            Pkcs12IdentityStore.PeerCertCaptor certCaptor = new Pkcs12IdentityStore.PeerCertCaptor();

            // 1. Direct TCP + TLS attempt, with optional hotspot /24 relocation fallback
            try {
                plainSocket = openTcpSocket(currentDevice.getIp(), currentDevice.getPort(), DIRECT_CONNECT_TIMEOUT_MS);
                registerTcpSocket(gen, plainSocket);

                updateStateIfCurrent(gen, ConnectionState.TLS_HANDSHAKE, currentDevice, null);
                sslSocket = wrapAndHandshakeTls(
                        plainSocket,
                        currentDevice.getIp(),
                        currentDevice.getPort(),
                        certCaptor
                );
                registerSslSocket(gen, sslSocket);
            } catch (SSLException sslEx) {
                throw sslEx;
            } catch (IOException connectEx) {
                closeQuietly(sslSocket);
                closeQuietly(plainSocket);
                sslSocket = null;
                plainSocket = null;

                if (!allowRelocation || !currentDevice.isPaired() || isAborted(gen)) {
                    throw connectEx;
                }

                updateStateIfCurrent(gen, ConnectionState.DISCOVERING, currentDevice, null);
                RelocationMatch match = relocateByFingerprint(gen, currentDevice);
                if (match == null) {
                    throw connectEx;
                }
                currentDevice = match.relocatedDevice;
                plainSocket = match.plainSocket;
                sslSocket = match.sslSocket;
                certCaptor = match.certCaptor;
                registerTcpSocket(gen, plainSocket);
                registerSslSocket(gen, sslSocket);
            }

            if (isAborted(gen)) {
                return;
            }

            // 2. Verify pinned server certificate fingerprint
            String observedFingerprint = certCaptor.getFingerprint();
            String expectedFingerprint = currentDevice.getCertFingerprint();
            if (expectedFingerprint != null && !expectedFingerprint.isEmpty()) {
                if (observedFingerprint == null || !expectedFingerprint.equalsIgnoreCase(observedFingerprint)) {
                    transitionToNeedsPairing(gen, currentDevice, "TV certificate fingerprint changed");
                    return;
                }
            } else if (observedFingerprint != null && !observedFingerprint.isEmpty()) {
                currentDevice = currentDevice
                        .withCertFingerprint(observedFingerprint)
                        .withLastConnectedAt(System.currentTimeMillis());
                tvStore.saveOrUpdateDevice(currentDevice);
                synchronized (stateLock) {
                    if (gen == sessionGeneration.get()) {
                        activeDevice = currentDevice;
                    }
                }
            }

            // 3. Protocol v2 Configuration Handshake
            updateStateIfCurrent(gen, ConnectionState.CONFIGURING, currentDevice, null);
            InputStream in = sslSocket.getInputStream();
            OutputStream out = sslSocket.getOutputStream();

            int serverCode1 = awaitServerConfigure(gen, in, out);
            int negotiatedCode1 = negotiateFeatures(serverCode1);

            RemoteMessage clientConfigure = ProtoContract.buildRemoteConfigure(
                    negotiatedCode1,
                    Build.MODEL,
                    Build.MANUFACTURER,
                    appContext.getPackageName(),
                    BuildConfig.VERSION_NAME
            );
            writeDirect(out, clientConfigure);

            boolean startedPowerOn = awaitSetActiveAndStart(gen, in, out, negotiatedCode1);
            if (isAborted(gen)) {
                return;
            }

            // 4. Persist fresh connection timestamp & enter READY dual-thread pipeline
            TvDevice readyDevice = currentDevice.withLastConnectedAt(System.currentTimeMillis());
            if (readyDevice.isPaired()) {
                tvStore.saveOrUpdateDevice(readyDevice);
            }

            PriorityBlockingQueue<OutboundMessage> writerQueue = new PriorityBlockingQueue<>();
            Thread writerThread = new Thread(
                    () -> runWriterLoop(gen, out, writerQueue),
                    "tv-control-writer-" + gen
            );

            synchronized (stateLock) {
                if (gen != sessionGeneration.get()) {
                    return;
                }
                activeDevice = readyDevice;
                activeWriterQueue = writerQueue;
                activeWriterThread = writerThread;
                reconnectAttempt = 0;
                lastPoweredOn = startedPowerOn;
                currentState = ConnectionState.READY;

                flushWakeTapBufferLocked(writerQueue);
            }

            reachedReady = true;
            writerThread.start();

            dispatchStateChanged(ConnectionState.READY, readyDevice, null);
            dispatchPowerStateChanged(startedPowerOn);

            // 5. Reader loop (runs on this dedicated session thread)
            runReaderLoop(gen, in, writerQueue);
        } catch (SSLException sslEx) {
            if (!isAborted(gen)) {
                if (!reachedReady) {
                    transitionToNeedsPairing(gen, currentDevice, sslEx.getMessage());
                } else {
                    handleSessionDrop(gen, currentDevice, sslEx.getMessage());
                }
            }
        } catch (IOException ioEx) {
            if (!isAborted(gen)) {
                handleSessionDrop(gen, currentDevice, ioEx.getMessage());
            }
        } catch (Exception e) {
            if (!isAborted(gen)) {
                handleSessionDrop(gen, currentDevice, e.getMessage());
            }
        } finally {
            closeQuietly(sslSocket);
            closeQuietly(plainSocket);
        }
    }

    private int awaitServerConfigure(long gen, InputStream in, OutputStream out) throws IOException {
        while (!isAborted(gen)) {
            RemoteMessage msg = RemoteMessage.parseDelimitedFrom(in);
            if (msg == null) {
                throw new EOFException("TV closed connection before RemoteConfigure");
            }
            if (msg.hasRemotePingRequest()) {
                writeDirect(out, ProtoContract.buildPingResponse(msg.getRemotePingRequest().getVal1()));
                continue;
            }
            if (msg.hasRemoteError()) {
                handleInboundError(msg.getRemoteError());
                continue;
            }
            if (msg.hasRemoteConfigure()) {
                RemoteConfigure configure = msg.getRemoteConfigure();
                return configure.getCode1();
            }
        }
        throw new EOFException("Session cancelled during RemoteConfigure");
    }

    private boolean awaitSetActiveAndStart(
            long gen,
            InputStream in,
            OutputStream out,
            int negotiatedCode1
    ) throws IOException {
        boolean sentSetActive = false;
        while (!isAborted(gen)) {
            RemoteMessage msg = RemoteMessage.parseDelimitedFrom(in);
            if (msg == null) {
                throw new EOFException("TV closed connection during session configuration");
            }
            if (msg.hasRemotePingRequest()) {
                writeDirect(out, ProtoContract.buildPingResponse(msg.getRemotePingRequest().getVal1()));
                continue;
            }
            if (msg.hasRemoteSetActive()) {
                if (!sentSetActive) {
                    writeDirect(out, ProtoContract.buildRemoteSetActive(negotiatedCode1));
                    sentSetActive = true;
                }
                continue;
            }
            if (msg.hasRemoteStart()) {
                return msg.getRemoteStart().getStarted();
            }
            if (msg.hasRemoteSetVolumeLevel()) {
                handleInboundVolume(msg.getRemoteSetVolumeLevel());
                continue;
            }
            if (msg.hasRemoteImeKeyInject()) {
                imeSyncController.onImeKeyInject(msg.getRemoteImeKeyInject());
                continue;
            }
            if (msg.hasRemoteImeShowRequest()) {
                imeSyncController.onImeShowRequest(msg.getRemoteImeShowRequest());
                continue;
            }
            if (msg.hasRemoteError()) {
                handleInboundError(msg.getRemoteError());
            }
        }
        throw new EOFException("Session cancelled during RemoteStart");
    }

    private void runReaderLoop(
            long gen,
            InputStream in,
            PriorityBlockingQueue<OutboundMessage> writerQueue
    ) throws IOException {
        while (!isAborted(gen)) {
            RemoteMessage msg = RemoteMessage.parseDelimitedFrom(in);
            if (msg == null) {
                throw new EOFException("TV closed control stream");
            }
            if (msg.hasRemotePingRequest()) {
                RemoteMessage pong = ProtoContract.buildPingResponse(msg.getRemotePingRequest().getVal1());
                writerQueue.offer(OutboundMessage.priority(outboundSequence.incrementAndGet(), pong));
                continue;
            }
            if (msg.hasRemoteStart()) {
                boolean started = msg.getRemoteStart().getStarted();
                synchronized (stateLock) {
                    lastPoweredOn = started;
                }
                dispatchPowerStateChanged(started);
                continue;
            }
            if (msg.hasRemoteSetVolumeLevel()) {
                handleInboundVolume(msg.getRemoteSetVolumeLevel());
                continue;
            }
            if (msg.hasRemoteImeKeyInject()) {
                imeSyncController.onImeKeyInject(msg.getRemoteImeKeyInject());
                continue;
            }
            if (msg.hasRemoteImeShowRequest()) {
                imeSyncController.onImeShowRequest(msg.getRemoteImeShowRequest());
                continue;
            }
            if (msg.hasRemoteError()) {
                handleInboundError(msg.getRemoteError());
            }
        }
    }

    private void runWriterLoop(
            long gen,
            OutputStream out,
            PriorityBlockingQueue<OutboundMessage> queue
    ) {
        try {
            while (!isAborted(gen) && !Thread.currentThread().isInterrupted()) {
                OutboundMessage item = queue.take();
                if (isAborted(gen)) {
                    break;
                }
                item.message.writeDelimitedTo(out);
                out.flush();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException ioEx) {
            if (!isAborted(gen)) {
                // Close active sockets so Reader unblocks immediately if stuck on read()
                closeActiveTransportLockedOrNot(false);
            }
        }
    }

    private void handleInboundVolume(RemoteSetVolumeLevel vol) {
        int level = vol.getVolumeLevel();
        int max = vol.getVolumeMax();
        boolean muted = vol.getVolumeMuted();
        synchronized (stateLock) {
            lastVolumeLevel = level;
            lastVolumeMax = max;
            lastVolumeMuted = muted;
        }
        dispatchVolumeChanged(level, max, muted);
    }

    private void handleInboundError(RemoteError error) {
        String detail = "TV reported remote error";
        if (error.hasMessage()) {
            RemoteMessage inner = error.getMessage();
            if (inner.hasRemoteKeyInject()) {
                detail = "TV rejected key command";
            } else if (inner.hasRemoteImeBatchEdit()) {
                detail = "TV rejected text edit";
            } else if (inner.hasRemoteAppLinkLaunchRequest()) {
                detail = "TV could not open app link";
            }
        }
        dispatchRemoteError(detail);
    }

    private void transitionToNeedsPairing(long gen, TvDevice device, @Nullable String detail) {
        closeActiveTransportLockedOrNot(true);
        imeSyncController.reset();
        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                return;
            }
            wakeTapBuffer.clear();
            cancelPendingReconnectLocked();
            currentState = ConnectionState.NEEDS_PAIRING;
            activeDevice = device;
        }
        dispatchStateChanged(ConnectionState.NEEDS_PAIRING, device, detail);
    }

    private void handleSessionDrop(long gen, TvDevice device, @Nullable String detail) {
        closeActiveTransportLockedOrNot(true);
        imeSyncController.reset();

        boolean shouldScheduleReconnect;
        long backoffDelayMs = 0L;

        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                return;
            }
            currentState = ConnectionState.DISCONNECTED;
            activeDevice = device;

            shouldScheduleReconnect = inForeground && reconnectAttempt < MAX_FOREGROUND_RECONNECT_ATTEMPTS;
            if (shouldScheduleReconnect) {
                int idx = Math.min(reconnectAttempt, RECONNECT_BACKOFF_MS.length - 1);
                backoffDelayMs = RECONNECT_BACKOFF_MS[idx];
                reconnectAttempt++;
                scheduleReconnectLocked(gen, device, backoffDelayMs);
            }
        }

        dispatchStateChanged(ConnectionState.DISCONNECTED, device, detail);
    }

    private void scheduleReconnectLocked(long expectedGen, TvDevice device, long delayMs) {
        cancelPendingReconnectLocked();
        Runnable reconnectTask = () -> {
            boolean proceed;
            synchronized (stateLock) {
                pendingReconnectRunnable = null;
                proceed = inForeground
                        && expectedGen == sessionGeneration.get()
                        && currentState == ConnectionState.DISCONNECTED;
            }
            if (proceed) {
                // Only sweep /24 on explicit connect or first resume, not on rapid backoff loops
                startConnectionInternal(device, false);
            }
        };
        pendingReconnectRunnable = reconnectTask;
        mainHandler.postDelayed(reconnectTask, delayMs);
    }

    @Nullable
    private RelocationMatch relocateByFingerprint(long gen, TvDevice device) {
        String expectedFp = device.getCertFingerprint();
        if (expectedFp == null || expectedFp.isEmpty()) {
            return null;
        }
        List<String> candidateIps = TvDiscoveryManager.findReachablePort6466Ips(
                RELOCATION_PORT_TIMEOUT_MS,
                device.getIp()
        );
        for (String candidateIp : candidateIps) {
            if (isAborted(gen)) {
                return null;
            }
            Socket candidateTcp = null;
            SSLSocket candidateSsl = null;
            try {
                candidateTcp = openTcpSocket(candidateIp, device.getPort(), RELOCATION_CONNECT_TIMEOUT_MS);
                Pkcs12IdentityStore.PeerCertCaptor captor = new Pkcs12IdentityStore.PeerCertCaptor();
                candidateSsl = wrapAndHandshakeTls(candidateTcp, candidateIp, device.getPort(), captor);
                String observedFp = captor.getFingerprint();
                if (observedFp != null && expectedFp.equalsIgnoreCase(observedFp)) {
                    tvStore.updateDeviceIp(device.getId(), candidateIp);
                    TvDevice relocated = device
                            .withIp(candidateIp)
                            .withLastConnectedAt(System.currentTimeMillis());
                    return new RelocationMatch(relocated, candidateTcp, candidateSsl, captor);
                }
            } catch (Exception ignored) {
                // Candidate is another device or rejected TLS; try next reachable IP
            }
            closeQuietly(candidateSsl);
            closeQuietly(candidateTcp);
        }
        return null;
    }

    private Socket openTcpSocket(String ip, int port, int connectTimeoutMs) throws IOException {
        int resolvedPort = port > 0 ? port : ProtoContract.REMOTE_PORT;
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress(ip, resolvedPort), connectTimeoutMs);
        socket.setTcpNoDelay(true);
        socket.setKeepAlive(true);
        socket.setSoTimeout(SOCKET_READ_TIMEOUT_MS);
        return socket;
    }

    private SSLSocket wrapAndHandshakeTls(
            Socket plainSocket,
            String ip,
            int port,
            Pkcs12IdentityStore.PeerCertCaptor captor
    ) throws Exception {
        int resolvedPort = port > 0 ? port : ProtoContract.REMOTE_PORT;
        SSLContext sslContext = identityStore.createSslContext(captor);
        SSLSocket sslSocket = (SSLSocket) sslContext.getSocketFactory().createSocket(
                plainSocket,
                ip,
                resolvedPort,
                true
        );
        sslSocket.setTcpNoDelay(true);
        sslSocket.setKeepAlive(true);
        sslSocket.setSoTimeout(SOCKET_READ_TIMEOUT_MS);
        sslSocket.startHandshake();
        return sslSocket;
    }

    private void flushWakeTapBufferLocked(PriorityBlockingQueue<OutboundMessage> writerQueue) {
        long now = SystemClock.elapsedRealtime();
        while (!wakeTapBuffer.isEmpty()) {
            BufferedCommand cmd = wakeTapBuffer.pollFirst();
            if (cmd != null && (now - cmd.enqueueTimestampMs) <= WAKE_BUFFER_MAX_AGE_MS) {
                writerQueue.offer(OutboundMessage.normal(outboundSequence.incrementAndGet(), cmd.message));
            }
        }
    }

    private void registerTcpSocket(long gen, Socket socket) throws IOException {
        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                closeQuietly(socket);
                throw new EOFException("Session superseded");
            }
            activeTcpSocket = socket;
        }
    }

    private void registerSslSocket(long gen, SSLSocket sslSocket) throws IOException {
        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                closeQuietly(sslSocket);
                throw new EOFException("Session superseded");
            }
            activeSslSocket = sslSocket;
        }
    }

    private void closeActiveTransportLockedOrNot(boolean clearReaderRef) {
        Socket tcpToClose;
        SSLSocket sslToClose;
        Thread writerToStop;
        Thread readerToStop = null;

        synchronized (stateLock) {
            sslToClose = activeSslSocket;
            activeSslSocket = null;
            tcpToClose = activeTcpSocket;
            activeTcpSocket = null;
            writerToStop = activeWriterThread;
            activeWriterThread = null;
            activeWriterQueue = null;
            if (clearReaderRef) {
                readerToStop = activeReaderThread;
                activeReaderThread = null;
            }
        }

        closeQuietly(sslToClose);
        closeQuietly(tcpToClose);
        if (writerToStop != null && writerToStop != Thread.currentThread()) {
            writerToStop.interrupt();
        }
        if (readerToStop != null && readerToStop != Thread.currentThread()) {
            readerToStop.interrupt();
        }
    }

    private boolean isSocketConnectedLocked() {
        return activeSslSocket != null
                && !activeSslSocket.isClosed()
                && activeSslSocket.isConnected();
    }

    private boolean isAborted(long gen) {
        return gen != sessionGeneration.get() || Thread.currentThread().isInterrupted();
    }

    private void updateStateIfCurrent(
            long gen,
            ConnectionState newState,
            TvDevice device,
            @Nullable String detail
    ) {
        synchronized (stateLock) {
            if (gen != sessionGeneration.get()) {
                return;
            }
            currentState = newState;
            activeDevice = device;
        }
        dispatchStateChanged(newState, device, detail);
    }

    private void cancelBackgroundDisconnectLocked() {
        if (backgroundDisconnectRunnable != null) {
            mainHandler.removeCallbacks(backgroundDisconnectRunnable);
            backgroundDisconnectRunnable = null;
        }
    }

    private void cancelPendingReconnectLocked() {
        if (pendingReconnectRunnable != null) {
            mainHandler.removeCallbacks(pendingReconnectRunnable);
            pendingReconnectRunnable = null;
        }
    }

    private void dispatchStateChanged(
            ConnectionState state,
            @Nullable TvDevice device,
            @Nullable String detail
    ) {
        mainHandler.post(() -> {
            for (RemoteSessionListener listener : listeners) {
                listener.onStateChanged(state, device, detail);
            }
        });
    }

    private void dispatchPowerStateChanged(boolean poweredOn) {
        mainHandler.post(() -> {
            for (RemoteSessionListener listener : listeners) {
                listener.onPowerStateChanged(poweredOn);
            }
        });
    }

    private void dispatchVolumeChanged(int level, int max, boolean muted) {
        mainHandler.post(() -> {
            for (RemoteSessionListener listener : listeners) {
                listener.onVolumeChanged(level, max, muted);
            }
        });
    }

    private void dispatchForegroundAppChanged(String appPackage, String appLabel) {
        mainHandler.post(() -> {
            for (RemoteSessionListener listener : listeners) {
                listener.onForegroundAppChanged(appPackage, appLabel);
            }
        });
    }

    private void dispatchImeStateChanged(ImeStateSnapshot snapshot) {
        mainHandler.post(() -> {
            for (RemoteSessionListener listener : listeners) {
                listener.onImeStateChanged(snapshot);
            }
        });
    }

    private void dispatchImeShowRequested(ImeStateSnapshot snapshot) {
        mainHandler.post(() -> {
            for (RemoteSessionListener listener : listeners) {
                listener.onImeShowRequested(snapshot);
            }
        });
    }

    private void dispatchRemoteError(String message) {
        mainHandler.post(() -> {
            for (RemoteSessionListener listener : listeners) {
                listener.onRemoteError(message);
            }
        });
    }

    private static int negotiateFeatures(int serverCode1) {
        if (serverCode1 > 0) {
            int masked = ProtoContract.DEFAULT_CLIENT_FEATURES & serverCode1;
            return masked != 0 ? masked : ProtoContract.DEFAULT_CLIENT_FEATURES;
        }
        return ProtoContract.DEFAULT_CLIENT_FEATURES;
    }

    private static boolean isConnectingState(ConnectionState state) {
        return state == ConnectionState.DISCOVERING
                || state == ConnectionState.CONNECTING_TCP
                || state == ConnectionState.TLS_HANDSHAKE
                || state == ConnectionState.CONFIGURING;
    }

    private static void writeDirect(OutputStream out, RemoteMessage msg) throws IOException {
        msg.writeDelimitedTo(out);
        out.flush();
    }

    private static void closeQuietly(@Nullable Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class BufferedCommand {
        final RemoteMessage message;
        final long enqueueTimestampMs;

        BufferedCommand(RemoteMessage message, long enqueueTimestampMs) {
            this.message = message;
            this.enqueueTimestampMs = enqueueTimestampMs;
        }
    }

    private static final class OutboundMessage implements Comparable<OutboundMessage> {
        final int priority;
        final long sequence;
        final RemoteMessage message;

        private OutboundMessage(int priority, long sequence, RemoteMessage message) {
            this.priority = priority;
            this.sequence = sequence;
            this.message = message;
        }

        static OutboundMessage priority(long seq, RemoteMessage msg) {
            return new OutboundMessage(0, seq, msg);
        }

        static OutboundMessage normal(long seq, RemoteMessage msg) {
            return new OutboundMessage(1, seq, msg);
        }

        @Override
        public int compareTo(@NonNull OutboundMessage other) {
            int cmp = Integer.compare(this.priority, other.priority);
            if (cmp != 0) {
                return cmp;
            }
            return Long.compare(this.sequence, other.sequence);
        }
    }

    private static final class RelocationMatch {
        final TvDevice relocatedDevice;
        final Socket plainSocket;
        final SSLSocket sslSocket;
        final Pkcs12IdentityStore.PeerCertCaptor certCaptor;

        RelocationMatch(
                TvDevice relocatedDevice,
                Socket plainSocket,
                SSLSocket sslSocket,
                Pkcs12IdentityStore.PeerCertCaptor certCaptor
        ) {
            this.relocatedDevice = relocatedDevice;
            this.plainSocket = plainSocket;
            this.sslSocket = sslSocket;
            this.certCaptor = certCaptor;
        }
    }
}
