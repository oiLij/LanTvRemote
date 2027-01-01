package com.oilij.lantvremote.discovery;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.oilij.lantvremote.protocol.ProtoContract;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 3-tier TV discovery optimized for Android 5 GHz phone hotspots (no router) and standard LANs:
 * 1) Saved IP fast TCP probe (350 ms)
 * 2) Hotspot & LAN /24 subnet sweep on port 6466 with 32 threads (300 ms)
 * 3) Concurrent mDNS (_androidtvremote2._tcp.) resolution via NsdManager
 */
public final class TvDiscoveryManager {

    public interface DiscoveryListener {
        void onDeviceFound(TvDevice device);

        void onScanFinished();
    }

    public static final String MDNS_SERVICE_TYPE = "_androidtvremote2._tcp.";
    private static final int SAVED_IP_TIMEOUT_MS = 350;
    private static final int SUBNET_PROBE_TIMEOUT_MS = 300;
    private static final int PROBE_THREAD_COUNT = 32;
    private static final long MDNS_GRACE_WINDOW_MS = 2500L;

    private final Context appContext;
    private final TvStore tvStore;
    @Nullable
    private final NsdManager nsdManager;
    @Nullable
    private final WifiManager wifiManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Object stateLock = new Object();
    private final AtomicBoolean cancelled = new AtomicBoolean(true);
    private final ConcurrentHashMap<String, TvDevice> discoveredByIp = new ConcurrentHashMap<>();
    private final Queue<NsdServiceInfo> pendingResolves = new ArrayDeque<>();
    private boolean isResolvingMdns = false;
    private boolean nsdDiscoveryActive = false;

    @Nullable
    private DiscoveryListener activeListener;
    @Nullable
    private ExecutorService probeExecutor;
    @Nullable
    private Thread coordinatorThread;
    @Nullable
    private NsdManager.DiscoveryListener nsdDiscoveryListener;
    @Nullable
    private WifiManager.MulticastLock multicastLock;
    @Nullable
    private volatile Runnable finishTimeoutRunnable;

    public TvDiscoveryManager(Context context, TvStore tvStore) {
        this.appContext = Objects.requireNonNull(context, "context must not be null").getApplicationContext();
        this.tvStore = Objects.requireNonNull(tvStore, "tvStore must not be null");
        this.nsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
        this.wifiManager = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
    }

    public void startDiscovery(DiscoveryListener listener) {
        Objects.requireNonNull(listener, "listener must not be null");
        stopDiscovery();

        synchronized (stateLock) {
            cancelled.set(false);
            discoveredByIp.clear();
            pendingResolves.clear();
            isResolvingMdns = false;
            activeListener = listener;
            probeExecutor = Executors.newFixedThreadPool(PROBE_THREAD_COUNT);
        }

        acquireMulticastLock();
        startMdnsDiscovery();

        ExecutorService executor;
        synchronized (stateLock) {
            executor = probeExecutor;
        }

        coordinatorThread = new Thread(() -> runTcpTiers(executor), "tv-discovery-coordinator");
        coordinatorThread.start();
    }

    public void stopDiscovery() {
        cancelled.set(true);

        if (finishTimeoutRunnable != null) {
            mainHandler.removeCallbacks(finishTimeoutRunnable);
            finishTimeoutRunnable = null;
        }

        ExecutorService executorToShutdown;
        Thread threadToInterrupt;
        NsdManager.DiscoveryListener listenerToStop;
        boolean shouldStopNsd;

        synchronized (stateLock) {
            activeListener = null;
            executorToShutdown = probeExecutor;
            probeExecutor = null;
            threadToInterrupt = coordinatorThread;
            coordinatorThread = null;
            listenerToStop = nsdDiscoveryListener;
            nsdDiscoveryListener = null;
            shouldStopNsd = nsdDiscoveryActive;
            nsdDiscoveryActive = false;
            pendingResolves.clear();
            isResolvingMdns = false;
        }

        if (threadToInterrupt != null) {
            threadToInterrupt.interrupt();
        }
        if (executorToShutdown != null) {
            executorToShutdown.shutdownNow();
        }
        if (nsdManager != null && listenerToStop != null && shouldStopNsd) {
            try {
                nsdManager.stopServiceDiscovery(listenerToStop);
            } catch (IllegalArgumentException | IllegalStateException ignored) {
                // Listener may already have stopped or failed to start
            }
        }
        releaseMulticastLock();
    }

    private void runTcpTiers(@Nullable ExecutorService executor) {
        if (executor == null || cancelled.get()) {
            return;
        }

        // Tier 1: Saved IP fast probe (350 ms)
        List<TvDevice> savedDevices = tvStore.getSavedDevices();
        Set<String> tier1Ips = new HashSet<>();
        List<CountDownLatch> tier1Latches = new ArrayList<>();
        for (TvDevice saved : savedDevices) {
            if (cancelled.get()) {
                return;
            }
            String ip = saved.getIp();
            if (!tier1Ips.add(ip)) {
                continue;
            }
            CountDownLatch latch = new CountDownLatch(1);
            tier1Latches.add(latch);
            try {
                executor.execute(() -> {
                    try {
                        if (!cancelled.get() && isTcpPortOpen(ip, saved.getPort(), SAVED_IP_TIMEOUT_MS)) {
                            emitDiscoveredDevice(saved, false);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            } catch (RuntimeException rejected) {
                latch.countDown();
            }
        }

        for (CountDownLatch latch : tier1Latches) {
            if (cancelled.get()) {
                return;
            }
            try {
                latch.await(SAVED_IP_TIMEOUT_MS + 150L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        // Tier 2: Hotspot & LAN /24 subnet sweep (300 ms per socket across 32 threads)
        List<String> candidateIps = enumeratePrioritizedSubnetIps(tier1Ips);
        if (!candidateIps.isEmpty() && !cancelled.get()) {
            CountDownLatch tier2Latch = new CountDownLatch(candidateIps.size());
            for (String ip : candidateIps) {
                if (cancelled.get()) {
                    return;
                }
                try {
                    executor.execute(() -> {
                        try {
                            if (!cancelled.get() && isTcpPortOpen(ip, ProtoContract.REMOTE_PORT, SUBNET_PROBE_TIMEOUT_MS)) {
                                TvDevice saved = tvStore.findByIp(ip);
                                if (saved != null) {
                                    emitDiscoveredDevice(saved, false);
                                } else {
                                    TvDevice discovered = new TvDevice(
                                            ip,
                                            "Android TV (" + ip + ")",
                                            ip,
                                            ProtoContract.REMOTE_PORT,
                                            null
                                    );
                                    emitDiscoveredDevice(discovered, false);
                                }
                            }
                        } finally {
                            tier2Latch.countDown();
                        }
                    });
                } catch (RuntimeException rejected) {
                    tier2Latch.countDown();
                }
            }
            try {
                tier2Latch.await(8L, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }

        if (cancelled.get()) {
            return;
        }

        // Allow a short mDNS grace window for router networks to deliver friendly names
        mainHandler.post(() -> {
            if (cancelled.get()) {
                return;
            }
            finishTimeoutRunnable = () -> {
                if (cancelled.get()) {
                    return;
                }
                DiscoveryListener listener;
                synchronized (stateLock) {
                    listener = activeListener;
                }
                stopDiscovery();
                if (listener != null) {
                    listener.onScanFinished();
                }
            };
            mainHandler.postDelayed(finishTimeoutRunnable, MDNS_GRACE_WINDOW_MS);
        });
    }

    private void startMdnsDiscovery() {
        if (nsdManager == null) {
            return;
        }
        NsdManager.DiscoveryListener listener = new NsdManager.DiscoveryListener() {
            @Override
            public void onDiscoveryStarted(String regType) {
                synchronized (stateLock) {
                    if (cancelled.get()) {
                        try {
                            nsdManager.stopServiceDiscovery(this);
                        } catch (IllegalArgumentException | IllegalStateException ignored) {
                        }
                        return;
                    }
                    nsdDiscoveryActive = true;
                }
            }

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (cancelled.get()) {
                    return;
                }
                String type = serviceInfo.getServiceType();
                if (type == null || !type.contains("_androidtvremote2")) {
                    return;
                }
                enqueueResolve(serviceInfo);
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {
                // Keep discovered devices visible during the active picker session
            }

            @Override
            public void onDiscoveryStopped(String serviceType) {
                synchronized (stateLock) {
                    nsdDiscoveryActive = false;
                }
            }

            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                synchronized (stateLock) {
                    nsdDiscoveryActive = false;
                }
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                synchronized (stateLock) {
                    nsdDiscoveryActive = false;
                }
            }
        };

        synchronized (stateLock) {
            nsdDiscoveryListener = listener;
        }

        try {
            nsdManager.discoverServices(MDNS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener);
        } catch (IllegalArgumentException | IllegalStateException ignored) {
            synchronized (stateLock) {
                nsdDiscoveryListener = null;
                nsdDiscoveryActive = false;
            }
        }
    }

    private void enqueueResolve(NsdServiceInfo serviceInfo) {
        synchronized (stateLock) {
            if (cancelled.get()) {
                return;
            }
            pendingResolves.add(serviceInfo);
            if (!isResolvingMdns) {
                resolveNextLocked();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void resolveNextLocked() {
        if (cancelled.get() || nsdManager == null) {
            isResolvingMdns = false;
            pendingResolves.clear();
            return;
        }
        NsdServiceInfo next = pendingResolves.poll();
        if (next == null) {
            isResolvingMdns = false;
            return;
        }
        isResolvingMdns = true;
        try {
            nsdManager.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                    synchronized (stateLock) {
                        resolveNextLocked();
                    }
                }

                @Override
                public void onServiceResolved(NsdServiceInfo resolvedInfo) {
                    try {
                        if (!cancelled.get()) {
                            handleResolvedMdnsService(resolvedInfo);
                        }
                    } finally {
                        synchronized (stateLock) {
                            resolveNextLocked();
                        }
                    }
                }
            });
        } catch (IllegalArgumentException | IllegalStateException e) {
            resolveNextLocked();
        }
    }

    @SuppressWarnings("deprecation")
    private void handleResolvedMdnsService(NsdServiceInfo resolvedInfo) {
        InetAddress host = resolvedInfo.getHost();
        if (!(host instanceof Inet4Address)) {
            return;
        }
        String ip = host.getHostAddress();
        if (ip == null || ip.isEmpty()) {
            return;
        }
        String rawName = resolvedInfo.getServiceName();
        String friendlyName = (rawName != null && !rawName.trim().isEmpty())
                ? rawName.trim()
                : "Android TV (" + ip + ")";
        int port = resolvedInfo.getPort() > 0 ? resolvedInfo.getPort() : ProtoContract.REMOTE_PORT;

        TvDevice saved = tvStore.findByIp(ip);
        TvDevice device;
        if (saved != null) {
            device = saved;
        } else {
            device = new TvDevice(ip, friendlyName, ip, port, null);
        }
        emitDiscoveredDevice(device, true);
    }

    private void emitDiscoveredDevice(TvDevice candidate, boolean preferIncomingName) {
        if (cancelled.get()) {
            return;
        }
        String ip = candidate.getIp();
        TvDevice merged = discoveredByIp.compute(ip, (key, existing) -> {
            if (existing == null) {
                return candidate;
            }
            if (existing.isPaired() && !candidate.isPaired()) {
                return existing;
            }
            if (!existing.isPaired() && candidate.isPaired()) {
                return candidate;
            }
            if (preferIncomingName && !candidate.getName().startsWith("Android TV (")) {
                return existing.withName(candidate.getName());
            }
            return existing;
        });

        if (merged == null) {
            return;
        }
        mainHandler.post(() -> {
            if (cancelled.get()) {
                return;
            }
            DiscoveryListener listener;
            synchronized (stateLock) {
                listener = activeListener;
            }
            if (listener != null) {
                listener.onDeviceFound(merged);
            }
        });
    }

    /**
     * Enumerates candidate `/24` target IPs ordered by interface priority:
     * ap*, swlan*, wlan1/wlan2, rndis*, then wlan0 / other LAN interfaces.
     */
    public static List<String> enumeratePrioritizedSubnetIps(Set<String> excludeIps) {
        List<InterfacePrefix> prefixes = new ArrayList<>();
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface iface : interfaces) {
                if (!iface.isUp() || iface.isLoopback() || iface.isPointToPoint()) {
                    continue;
                }
                String name = iface.getName() == null ? "" : iface.getName().toLowerCase(Locale.ROOT);
                if (isExcludedInterfaceName(name)) {
                    continue;
                }
                int priority = interfacePriority(name);
                for (InetAddress addr : Collections.list(iface.getInetAddresses())) {
                    if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) {
                        continue;
                    }
                    byte[] raw = addr.getAddress();
                    if (raw.length != 4) {
                        continue;
                    }
                    String subnetPrefix = (raw[0] & 0xFF) + "."
                            + (raw[1] & 0xFF) + "."
                            + (raw[2] & 0xFF) + ".";
                    int selfOctet = raw[3] & 0xFF;
                    prefixes.add(new InterfacePrefix(priority, subnetPrefix, selfOctet));
                }
            }
        } catch (Exception ignored) {
            return Collections.emptyList();
        }

        prefixes.sort(Comparator.comparingInt(p -> p.priority));
        Map<String, Integer> uniquePrefixes = new LinkedHashMap<>();
        for (InterfacePrefix item : prefixes) {
            uniquePrefixes.putIfAbsent(item.prefix, item.selfOctet);
        }

        List<String> targets = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : uniquePrefixes.entrySet()) {
            String prefix = entry.getKey();
            int selfOctet = entry.getValue();
            for (int host = 1; host <= 254; host++) {
                if (host == selfOctet) {
                    continue;
                }
                String candidateIp = prefix + host;
                if (excludeIps == null || !excludeIps.contains(candidateIp)) {
                    targets.add(candidateIp);
                }
            }
        }
        return targets;
    }

    /**
     * Quick synchronous scan of active hotspot/LAN `/24` subnets for devices listening on port 6466.
     */
    public static List<String> findReachablePort6466Ips(int timeoutMs, @Nullable String skipIp) {
        Set<String> excluded = skipIp == null ? Collections.emptySet() : Collections.singleton(skipIp);
        List<String> candidates = enumeratePrioritizedSubnetIps(excluded);
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }
        ExecutorService executor = Executors.newFixedThreadPool(PROBE_THREAD_COUNT);
        List<String> reachable = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch latch = new CountDownLatch(candidates.size());
        for (String ip : candidates) {
            executor.execute(() -> {
                try {
                    if (isTcpPortOpen(ip, ProtoContract.REMOTE_PORT, timeoutMs)) {
                        reachable.add(ip);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            latch.await(6L, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            executor.shutdownNow();
        }
        return new ArrayList<>(reachable);
    }

    public static boolean isTcpPortOpen(String ip, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean isExcludedInterfaceName(String lowerName) {
        return lowerName.startsWith("lo")
                || lowerName.startsWith("tun")
                || lowerName.startsWith("tap")
                || lowerName.startsWith("ppp")
                || lowerName.startsWith("rmnet")
                || lowerName.startsWith("v4-rmnet")
                || lowerName.startsWith("ccmni")
                || lowerName.startsWith("dummy");
    }

    private static int interfacePriority(String lowerName) {
        if (lowerName.startsWith("ap")) {
            return 0;
        }
        if (lowerName.startsWith("swlan")) {
            return 1;
        }
        if (lowerName.equals("wlan1") || lowerName.equals("wlan2")) {
            return 2;
        }
        if (lowerName.startsWith("rndis")) {
            return 3;
        }
        if (lowerName.startsWith("wlan0")) {
            return 4;
        }
        if (lowerName.startsWith("eth")) {
            return 5;
        }
        return 6;
    }

    private void acquireMulticastLock() {
        if (wifiManager == null) {
            return;
        }
        try {
            WifiManager.MulticastLock lock = wifiManager.createMulticastLock("LanTvRemoteMdns");
            lock.setReferenceCounted(false);
            lock.acquire();
            multicastLock = lock;
        } catch (RuntimeException ignored) {
            multicastLock = null;
        }
    }

    private void releaseMulticastLock() {
        WifiManager.MulticastLock lock = multicastLock;
        multicastLock = null;
        if (lock != null && lock.isHeld()) {
            try {
                lock.release();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static final class InterfacePrefix {
        final int priority;
        final String prefix;
        final int selfOctet;

        InterfacePrefix(int priority, String prefix, int selfOctet) {
            this.priority = priority;
            this.prefix = prefix;
            this.selfOctet = selfOctet;
        }
    }
}
