package com.oilij.lantvremote.session;

import android.os.Handler;
import android.os.Looper;

import androidx.annotation.Nullable;

import com.oilij.lantvremote.proto.RemoteAppInfo;
import com.oilij.lantvremote.proto.RemoteImeKeyInject;
import com.oilij.lantvremote.proto.RemoteImeShowRequest;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.proto.RemoteMessage;
import com.oilij.lantvremote.proto.RemoteTextFieldStatus;
import com.oilij.lantvremote.protocol.ProtoContract;

import java.util.Objects;

/**
 * Bulletproof Protocol v2 IME / URL synchronization engine.
 * <p>
 * Guarantees:
 * - Always sets {@code insert = 1} in {@code RemoteEditInfo} (never 0).
 * - Atomic 1-packet full-range replacement for 1-Tap Paste and 1-Tap Clear.
 * - Coalesced single-in-flight diff typing and fast backspace with a 750 ms safety timeout.
 * - Clean reset on disconnect, session teardown, or foreground app switch.
 */
public final class ImeSyncController {

    public interface Transport {
        void sendRemoteMessage(RemoteMessage message);

        void onImeSnapshotChanged(ImeStateSnapshot snapshot);

        void onForegroundAppChanged(String appPackage, String appLabel);

        void onImeShowRequested(ImeStateSnapshot snapshot);
    }

    static final long IN_FLIGHT_TIMEOUT_MS = 750L;

    private final Transport transport;
    private final Handler timeoutHandler = new Handler(Looper.getMainLooper());
    private final Object lock = new Object();

    private boolean hasLiveField = false;
    private int imeCounter = 0;
    private int fieldCounter = 0;
    private String confirmedText = "";
    private int selectionStart = 0;
    private int selectionEnd = 0;
    private String fieldLabel = "";
    private String appPackage = "";
    private String appLabel = "";

    private boolean editInFlight = false;
    @Nullable
    private String pendingDesiredText = null;
    private long sessionGeneration = 0L;
    private long inFlightEditSeq = 0L;
    @Nullable
    private Runnable activeTimeoutRunnable = null;

    public ImeSyncController(Transport transport) {
        this.transport = Objects.requireNonNull(transport, "transport must not be null");
    }

    public ImeStateSnapshot getSnapshot() {
        synchronized (lock) {
            return buildSnapshotLocked();
        }
    }

    public void reset() {
        ImeStateSnapshot snapshot;
        synchronized (lock) {
            cancelTimeoutLocked();
            sessionGeneration++;
            hasLiveField = false;
            imeCounter = 0;
            fieldCounter = 0;
            confirmedText = "";
            selectionStart = 0;
            selectionEnd = 0;
            fieldLabel = "";
            appPackage = "";
            appLabel = "";
            editInFlight = false;
            pendingDesiredText = null;
            snapshot = buildSnapshotLocked();
        }
        transport.onImeSnapshotChanged(snapshot);
    }

    public void onImeKeyInject(RemoteImeKeyInject inject) {
        if (inject == null) {
            return;
        }
        boolean notifyAppChanged = false;
        String changedPkg = "";
        String changedLabel = "";
        RemoteMessage followUpMessage = null;
        ImeStateSnapshot snapshot = null;

        synchronized (lock) {
            if (inject.hasAppInfo()) {
                RemoteAppInfo info = inject.getAppInfo();
                imeCounter = info.getCounter();
                String newPkg = nonNull(info.getAppPackage());
                String newLabel = nonNull(info.getLabel());
                if (!newPkg.equals(appPackage)) {
                    if (!appPackage.isEmpty()) {
                        resetLiveFieldLocked();
                    }
                    appPackage = newPkg;
                    appLabel = newLabel;
                    notifyAppChanged = true;
                    changedPkg = appPackage;
                    changedLabel = appLabel;
                } else if (!newLabel.equals(appLabel)) {
                    appLabel = newLabel;
                    notifyAppChanged = true;
                    changedPkg = appPackage;
                    changedLabel = appLabel;
                }
            }

            if (inject.hasTextFieldStatus()) {
                followUpMessage = applyTextFieldStatusLocked(inject.getTextFieldStatus());
                snapshot = buildSnapshotLocked();
            } else if (notifyAppChanged) {
                snapshot = buildSnapshotLocked();
            }
        }

        if (notifyAppChanged) {
            transport.onForegroundAppChanged(changedPkg, changedLabel);
        }
        if (followUpMessage != null) {
            transport.sendRemoteMessage(followUpMessage);
        }
        if (snapshot != null) {
            transport.onImeSnapshotChanged(snapshot);
        }
    }

    public void onImeShowRequest(RemoteImeShowRequest showRequest) {
        if (showRequest == null) {
            return;
        }
        RemoteMessage followUpMessage = null;
        ImeStateSnapshot snapshot;
        boolean updatedStatus = false;

        synchronized (lock) {
            if (showRequest.hasRemoteTextFieldStatus()) {
                followUpMessage = applyTextFieldStatusLocked(showRequest.getRemoteTextFieldStatus());
                updatedStatus = true;
            }
            snapshot = buildSnapshotLocked();
        }

        if (followUpMessage != null) {
            transport.sendRemoteMessage(followUpMessage);
        }
        if (updatedStatus) {
            transport.onImeSnapshotChanged(snapshot);
        }
        transport.onImeShowRequested(snapshot);
    }

    public void replaceAll(@Nullable String newText) {
        String safeNew = nonNull(newText);
        RemoteMessage message;
        ImeStateSnapshot snapshot;

        synchronized (lock) {
            cancelTimeoutLocked();
            pendingDesiredText = null;

            if (hasLiveField) {
                message = ProtoContract.buildImeBatchEdit(
                        imeCounter,
                        fieldCounter,
                        0,
                        confirmedText.length(),
                        safeNew
                );
                editInFlight = true;
                inFlightEditSeq++;
                scheduleTimeoutLocked(sessionGeneration, inFlightEditSeq);
            } else if (safeNew.isEmpty()) {
                editInFlight = false;
                message = ProtoContract.buildShortKey(RemoteKeyCode.KEYCODE_CLEAR);
            } else {
                editInFlight = false;
                message = ProtoContract.buildImeBatchEdit(
                        imeCounter,
                        fieldCounter,
                        0,
                        0,
                        safeNew
                );
            }
            snapshot = buildSnapshotLocked();
        }

        transport.sendRemoteMessage(message);
        transport.onImeSnapshotChanged(snapshot);
    }

    public void clearAll() {
        replaceAll("");
    }

    public void syncDesiredText(@Nullable String desiredText) {
        String safeDesired = nonNull(desiredText);
        RemoteMessage messageToSend = null;
        ImeStateSnapshot snapshotToEmit = null;

        synchronized (lock) {
            if (!hasLiveField) {
                return;
            }
            if (editInFlight) {
                pendingDesiredText = safeDesired;
                return;
            }
            if (safeDesired.equals(confirmedText)) {
                pendingDesiredText = null;
                return;
            }

            pendingDesiredText = null;
            messageToSend = buildMinimalDiffBatchLocked(confirmedText, safeDesired);
            if (messageToSend != null) {
                editInFlight = true;
                inFlightEditSeq++;
                scheduleTimeoutLocked(sessionGeneration, inFlightEditSeq);
                snapshotToEmit = buildSnapshotLocked();
            }
        }

        if (messageToSend != null) {
            transport.sendRemoteMessage(messageToSend);
            transport.onImeSnapshotChanged(snapshotToEmit);
        }
    }

    @Nullable
    private RemoteMessage applyTextFieldStatusLocked(RemoteTextFieldStatus status) {
        cancelTimeoutLocked();

        fieldCounter = status.getCounterField();
        confirmedText = nonNull(status.getValue());
        selectionStart = status.getStart();
        selectionEnd = status.getEnd();
        fieldLabel = nonNull(status.getLabel());
        hasLiveField = true;
        editInFlight = false;

        if (pendingDesiredText != null) {
            String queued = pendingDesiredText;
            pendingDesiredText = null;
            if (!queued.equals(confirmedText)) {
                RemoteMessage nextEdit = buildMinimalDiffBatchLocked(confirmedText, queued);
                if (nextEdit != null) {
                    editInFlight = true;
                    inFlightEditSeq++;
                    scheduleTimeoutLocked(sessionGeneration, inFlightEditSeq);
                    return nextEdit;
                }
            }
        }
        return null;
    }

    @Nullable
    private RemoteMessage buildMinimalDiffBatchLocked(String oldText, String newText) {
        TextDiff diff = computeMinimalDiff(oldText, newText);
        if (diff == null) {
            return null;
        }
        return ProtoContract.buildImeBatchEdit(
                imeCounter,
                fieldCounter,
                diff.start,
                diff.end,
                diff.insertValue
        );
    }

    private void resetLiveFieldLocked() {
        cancelTimeoutLocked();
        sessionGeneration++;
        hasLiveField = false;
        fieldCounter = 0;
        confirmedText = "";
        selectionStart = 0;
        selectionEnd = 0;
        fieldLabel = "";
        editInFlight = false;
        pendingDesiredText = null;
    }

    private void scheduleTimeoutLocked(long expectedGen, long expectedSeq) {
        Runnable runnable = () -> handleInFlightTimeout(expectedGen, expectedSeq);
        activeTimeoutRunnable = runnable;
        timeoutHandler.postDelayed(runnable, IN_FLIGHT_TIMEOUT_MS);
    }

    private void cancelTimeoutLocked() {
        if (activeTimeoutRunnable != null) {
            timeoutHandler.removeCallbacks(activeTimeoutRunnable);
            activeTimeoutRunnable = null;
        }
    }

    private void handleInFlightTimeout(long expectedGen, long expectedSeq) {
        RemoteMessage nextMessage = null;
        ImeStateSnapshot snapshot = null;

        synchronized (lock) {
            if (expectedGen != sessionGeneration
                    || !editInFlight
                    || expectedSeq != inFlightEditSeq) {
                return;
            }
            activeTimeoutRunnable = null;
            editInFlight = false;

            if (pendingDesiredText != null && hasLiveField) {
                String queued = pendingDesiredText;
                pendingDesiredText = null;
                if (!queued.equals(confirmedText)) {
                    nextMessage = buildMinimalDiffBatchLocked(confirmedText, queued);
                    if (nextMessage != null) {
                        editInFlight = true;
                        inFlightEditSeq++;
                        scheduleTimeoutLocked(sessionGeneration, inFlightEditSeq);
                    }
                }
            } else {
                pendingDesiredText = null;
            }
            snapshot = buildSnapshotLocked();
        }

        if (nextMessage != null) {
            transport.sendRemoteMessage(nextMessage);
        }
        transport.onImeSnapshotChanged(snapshot);
    }

    private ImeStateSnapshot buildSnapshotLocked() {
        return new ImeStateSnapshot(
                hasLiveField,
                imeCounter,
                fieldCounter,
                confirmedText,
                selectionStart,
                selectionEnd,
                fieldLabel,
                appPackage,
                editInFlight
        );
    }

    @Nullable
    static TextDiff computeMinimalDiff(String oldText, String newText) {
        if (oldText.equals(newText)) {
            return null;
        }
        int oldLen = oldText.length();
        int newLen = newText.length();
        int minLen = Math.min(oldLen, newLen);

        int prefix = 0;
        while (prefix < minLen && oldText.charAt(prefix) == newText.charAt(prefix)) {
            prefix++;
        }
        if (prefix > 0 && Character.isHighSurrogate(oldText.charAt(prefix - 1))) {
            prefix--;
        }

        int oldRem = oldLen - prefix;
        int newRem = newLen - prefix;
        int maxSuffix = Math.min(oldRem, newRem);

        int suffix = 0;
        while (suffix < maxSuffix
                && oldText.charAt(oldLen - 1 - suffix) == newText.charAt(newLen - 1 - suffix)) {
            suffix++;
        }
        if (suffix > 0
                && (Character.isLowSurrogate(oldText.charAt(oldLen - suffix))
                || Character.isLowSurrogate(newText.charAt(newLen - suffix)))) {
            suffix--;
        }

        int start = prefix;
        int end = oldLen - suffix;
        String insertValue = newText.substring(prefix, newLen - suffix);
        return new TextDiff(start, end, insertValue);
    }

    private static String nonNull(@Nullable String value) {
        return value != null ? value : "";
    }

    static final class TextDiff {
        final int start;
        final int end;
        final String insertValue;

        TextDiff(int start, int end, String insertValue) {
            this.start = start;
            this.end = end;
            this.insertValue = insertValue;
        }
    }
}
