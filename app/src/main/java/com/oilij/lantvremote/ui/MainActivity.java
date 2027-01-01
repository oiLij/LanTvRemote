package com.oilij.lantvremote.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;

import androidx.annotation.ColorRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.graphics.drawable.DrawableCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.chip.Chip;
import com.google.android.material.snackbar.Snackbar;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.crypto.Pkcs12IdentityStore;
import com.oilij.lantvremote.databinding.ActivityMainBinding;
import com.oilij.lantvremote.discovery.TvDevice;
import com.oilij.lantvremote.discovery.TvStore;
import com.oilij.lantvremote.proto.RemoteDirection;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.protocol.PairingClient;
import com.oilij.lantvremote.protocol.ProtoContract;
import com.oilij.lantvremote.protocol.TlsVerifyProbe;
import com.oilij.lantvremote.session.ConnectionState;
import com.oilij.lantvremote.session.ImeStateSnapshot;
import com.oilij.lantvremote.session.RemoteSessionListener;
import com.oilij.lantvremote.session.RemoteSessionManager;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main remote control shell wired to the live Protocol v2 control & IME session engine.
 */
public class MainActivity extends AppCompatActivity implements
        RemoteSessionListener,
        DevicePickerBottomSheet.Listener,
        PairingPinDialog.Listener,
        SettingsBottomSheet.Listener,
        AppShortcutEditorDialog.Listener,
        ManageShortcutsDialog.Listener {

    private static final long HARDWARE_VOLUME_HOLD_MS = 250L;

    private ActivityMainBinding binding;
    private AppSettings appSettings;
    private AppShortcutStore shortcutStore;
    private Pkcs12IdentityStore identityStore;
    private TvStore tvStore;
    private PairingClient pairingClient;
    private RemoteSessionManager sessionManager;

    private final ExecutorService backgroundExecutor = Executors.newSingleThreadExecutor();
    private final AtomicInteger manualProbeGeneration = new AtomicInteger(0);
    private final List<RemoteKeyTouchListener> holdTouchListeners = new ArrayList<>();
    private final Handler hwVolHandler = new Handler(Looper.getMainLooper());

    @Nullable
    private TouchpadTouchListener touchpadTouchListener;
    @Nullable
    private RemoteKeyCode activeHwVolKey = null;
    private boolean hwVolHolding = false;

    private final Runnable hwVolHoldRunnable = new Runnable() {
        @Override
        public void run() {
            if (activeHwVolKey != null && !hwVolHolding && sessionManager != null) {
                hwVolHolding = true;
                sessionManager.sendKey(activeHwVolKey, RemoteDirection.START_LONG);
            }
        }
    };

    private ConnectionState connectionState = ConnectionState.DISCONNECTED;
    @Nullable
    private TvDevice activeTvDevice;
    @Nullable
    private Snackbar activeSnackbar;
    @Nullable
    private ObjectAnimator statusDotAnimator;

    private boolean hasVolumeInfo = false;
    private int volumeLevel = 0;
    private int volumeMax = 0;
    private boolean volumeMuted = false;
    private boolean needsPairingSnackbarShown = false;
    private String currentForegroundPackage = "";

    public RemoteSessionManager getSessionManager() {
        return sessionManager;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        appSettings = new AppSettings(this);
        appSettings.applySavedThemeMode();
        super.onCreate(savedInstanceState);

        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        applyKeepScreenOnFlag();

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        shortcutStore = new AppShortcutStore(this);
        identityStore = new Pkcs12IdentityStore(this);
        tvStore = new TvStore(this);
        pairingClient = new PairingClient(identityStore, tvStore);
        sessionManager = new RemoteSessionManager(this, identityStore, tvStore);
        sessionManager.addListener(this);

        backgroundExecutor.execute(() -> {
            try {
                identityStore.ensureClientIdentity(Pkcs12IdentityStore.DEFAULT_COMMON_NAME);
            } catch (Exception ignored) {
                // Pairing or session handshake will surface any keystore error if needed
            }
        });

        applyEdgeToEdgeInsets();
        renderConnectionState();
        renderImeKeyboardHighlight(sessionManager.getImeStateSnapshot());
        bindTopBar();
        bindShortcuts();
        bindControlModeToggle();
        bindDpadAndTouchpad();
        bindNavigationRow();
        bindMediaRow();
        bindBottomActions();

        reattachFragmentListeners();
    }

    @Override
    protected void onStart() {
        super.onStart();
        TvDevice saved = tvStore.getLastDevice();
        activeTvDevice = saved;
        sessionManager.onForegroundResume(saved);
        connectionState = sessionManager.getState();
        if (sessionManager.getActiveDevice() != null) {
            activeTvDevice = sessionManager.getActiveDevice();
        }
        renderConnectionState();
        renderImeKeyboardHighlight(sessionManager.getImeStateSnapshot());
    }

    @Override
    protected void onPause() {
        releaseAnyHeldKeys();
        super.onPause();
    }

    @Override
    protected void onStop() {
        releaseAnyHeldKeys();
        if (sessionManager != null) {
            sessionManager.scheduleBackgroundDisconnect();
        }
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) {
            releaseAnyHeldKeys();
        }
    }

    @Override
    protected void onDestroy() {
        releaseAnyHeldKeys();
        stopStatusDotAnimation();
        if (pairingClient != null) {
            pairingClient.cancel();
        }
        if (sessionManager != null) {
            sessionManager.removeListener(this);
            sessionManager.shutdown();
        }
        backgroundExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int keyCode = event.getKeyCode();
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            RemoteKeyCode targetRemoteKey = keyCode == KeyEvent.KEYCODE_VOLUME_UP
                    ? RemoteKeyCode.KEYCODE_VOLUME_UP
                    : RemoteKeyCode.KEYCODE_VOLUME_DOWN;

            int action = event.getAction();
            if (action == KeyEvent.ACTION_DOWN) {
                if (!shouldInterceptHardwareVolume()) {
                    return super.dispatchKeyEvent(event);
                }
                if (event.getRepeatCount() == 0) {
                    if (activeHwVolKey != null && activeHwVolKey != targetRemoteKey) {
                        releaseHardwareVolumeKey();
                    }
                    activeHwVolKey = targetRemoteKey;
                    hwVolHolding = false;
                    if (binding != null) {
                        performHaptic(binding.rootContainer);
                    }
                    hwVolHandler.removeCallbacks(hwVolHoldRunnable);
                    hwVolHandler.postDelayed(hwVolHoldRunnable, HARDWARE_VOLUME_HOLD_MS);
                    return true;
                } else {
                    if (activeHwVolKey == targetRemoteKey && !hwVolHolding && sessionManager != null) {
                        hwVolHandler.removeCallbacks(hwVolHoldRunnable);
                        hwVolHolding = true;
                        sessionManager.sendKey(targetRemoteKey, RemoteDirection.START_LONG);
                    }
                    return true;
                }
            } else if (action == KeyEvent.ACTION_UP) {
                if (activeHwVolKey == targetRemoteKey) {
                    hwVolHandler.removeCallbacks(hwVolHoldRunnable);
                    boolean wasHolding = hwVolHolding;
                    activeHwVolKey = null;
                    hwVolHolding = false;
                    if (sessionManager != null) {
                        if (event.isCanceled()) {
                            if (wasHolding) {
                                sessionManager.sendKey(targetRemoteKey, RemoteDirection.END_LONG);
                            }
                        } else if (wasHolding) {
                            sessionManager.sendKey(targetRemoteKey, RemoteDirection.END_LONG);
                        } else {
                            sessionManager.sendKeyShort(targetRemoteKey);
                        }
                    }
                    return true;
                }
                if (shouldInterceptHardwareVolume()) {
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private boolean shouldInterceptHardwareVolume() {
        return appSettings != null
                && appSettings.isHardwareVolumeEnabled()
                && !isUrlKeyboardOpen()
                && sessionManager != null
                && sessionManager.isConnectedOrReconnecting();
    }

    private boolean isUrlKeyboardOpen() {
        Fragment fragment = getSupportFragmentManager().findFragmentByTag(UrlKeyboardBottomSheet.TAG);
        return fragment != null && fragment.isAdded() && !fragment.isRemoving();
    }

    private void reattachFragmentListeners() {
        Fragment keyboard = getSupportFragmentManager().findFragmentByTag(UrlKeyboardBottomSheet.TAG);
        if (keyboard instanceof UrlKeyboardBottomSheet) {
            ((UrlKeyboardBottomSheet) keyboard).setSessionManager(sessionManager);
        }
        Fragment picker = getSupportFragmentManager().findFragmentByTag(DevicePickerBottomSheet.TAG);
        if (picker instanceof DevicePickerBottomSheet) {
            ((DevicePickerBottomSheet) picker).setListener(this);
        }
        Fragment pinDialog = getSupportFragmentManager().findFragmentByTag(PairingPinDialog.TAG);
        if (pinDialog instanceof PairingPinDialog) {
            ((PairingPinDialog) pinDialog).setListener(this);
        }
        Fragment settings = getSupportFragmentManager().findFragmentByTag(SettingsBottomSheet.TAG);
        if (settings instanceof SettingsBottomSheet) {
            ((SettingsBottomSheet) settings).setListener(this);
        }
        Fragment shortcutEditor = getSupportFragmentManager().findFragmentByTag(AppShortcutEditorDialog.TAG);
        if (shortcutEditor instanceof AppShortcutEditorDialog) {
            ((AppShortcutEditorDialog) shortcutEditor).setListener(this);
        }
        Fragment manageShortcuts = getSupportFragmentManager().findFragmentByTag(ManageShortcutsDialog.TAG);
        if (manageShortcuts instanceof ManageShortcutsDialog) {
            ((ManageShortcutsDialog) manageShortcuts).setListener(this);
        }
    }

    private void applyKeepScreenOnFlag() {
        if (appSettings != null && appSettings.isKeepScreenOn()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    private void applyEdgeToEdgeInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer, (view, windowInsets) -> {
            Insets bars = windowInsets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout()
            );
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return WindowInsetsCompat.CONSUMED;
        });
    }

    private void renderConnectionState() {
        @ColorRes int dotColorRes;
        boolean animateDot = false;

        switch (connectionState) {
            case DISCOVERING:
            case CONNECTING_TCP:
            case TLS_HANDSHAKE:
            case CONFIGURING:
                binding.tvConnectionStatus.setText(R.string.status_connecting);
                dotColorRes = R.color.status_pairing_required;
                animateDot = true;
                break;
            case READY:
                if (activeTvDevice != null) {
                    String tvName = activeTvDevice.getName();
                    if (hasVolumeInfo) {
                        if (volumeMuted) {
                            binding.tvConnectionStatus.setText(
                                    getString(R.string.status_ready_muted_format, tvName)
                            );
                        } else {
                            binding.tvConnectionStatus.setText(
                                    getString(R.string.status_ready_volume_format, tvName, volumeLevel)
                            );
                        }
                    } else {
                        binding.tvConnectionStatus.setText(tvName);
                    }
                } else {
                    binding.tvConnectionStatus.setText(R.string.status_disconnected);
                }
                dotColorRes = R.color.status_connected;
                break;
            case NEEDS_PAIRING:
                binding.tvConnectionStatus.setText(R.string.status_tap_to_pair);
                dotColorRes = R.color.status_pairing_required;
                break;
            case DISCONNECTED:
            default:
                binding.tvConnectionStatus.setText(R.string.status_disconnected);
                dotColorRes = R.color.status_disconnected;
                break;
        }

        Drawable background = binding.viewStatusDot.getBackground();
        if (background != null) {
            Drawable wrapped = DrawableCompat.wrap(background.mutate());
            DrawableCompat.setTint(wrapped, ContextCompat.getColor(this, dotColorRes));
            binding.viewStatusDot.setBackground(wrapped);
        }

        if (animateDot) {
            startStatusDotAnimation();
        } else {
            stopStatusDotAnimation();
        }
    }

    private void startStatusDotAnimation() {
        if (statusDotAnimator != null && statusDotAnimator.isRunning()) {
            return;
        }
        statusDotAnimator = ObjectAnimator.ofFloat(binding.viewStatusDot, View.ALPHA, 1f, 0.35f);
        statusDotAnimator.setDuration(650L);
        statusDotAnimator.setRepeatCount(ValueAnimator.INFINITE);
        statusDotAnimator.setRepeatMode(ValueAnimator.REVERSE);
        statusDotAnimator.start();
    }

    private void stopStatusDotAnimation() {
        if (statusDotAnimator != null) {
            statusDotAnimator.cancel();
            statusDotAnimator = null;
        }
        if (binding != null) {
            binding.viewStatusDot.setAlpha(1f);
        }
    }

    private void renderImeKeyboardHighlight(ImeStateSnapshot snapshot) {
        if (snapshot != null && snapshot.hasLiveField) {
            binding.btnKeyboard.setText(R.string.action_keyboard_ready);
            binding.btnKeyboard.setStrokeColor(
                    ColorStateList.valueOf(ContextCompat.getColor(this, R.color.status_connected))
            );
            binding.btnKeyboard.setStrokeWidth(dpToPx(2));
        } else {
            binding.btnKeyboard.setText(R.string.action_keyboard);
            binding.btnKeyboard.setStrokeWidth(0);
        }
    }

    private void pulseKeyboardButton() {
        binding.btnKeyboard.animate().cancel();
        binding.btnKeyboard.setScaleX(1f);
        binding.btnKeyboard.setScaleY(1f);
        binding.btnKeyboard.animate()
                .scaleX(1.05f)
                .scaleY(1.05f)
                .setDuration(130L)
                .withEndAction(() -> {
                    if (binding != null) {
                        binding.btnKeyboard.animate()
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(150L)
                                .start();
                    }
                })
                .start();
    }

    private void bindTopBar() {
        binding.cardConnectionStatus.setOnClickListener(v -> {
            performHaptic(v);
            if (connectionState == ConnectionState.NEEDS_PAIRING && activeTvDevice != null) {
                startPairingFlow(activeTvDevice.getIp(), activeTvDevice.getName());
            } else {
                openDevicePicker();
            }
        });

        binding.btnPower.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_POWER));
        binding.btnSettings.setOnClickListener(v -> {
            performHaptic(v);
            openSettingsSheet();
        });
    }

    private void openSettingsSheet() {
        Fragment existing = getSupportFragmentManager().findFragmentByTag(SettingsBottomSheet.TAG);
        if (existing instanceof SettingsBottomSheet) {
            ((SettingsBottomSheet) existing).setListener(this);
            return;
        }
        SettingsBottomSheet sheet = new SettingsBottomSheet();
        sheet.setListener(this);
        sheet.show(getSupportFragmentManager(), SettingsBottomSheet.TAG);
    }

    private void openDevicePicker() {
        Fragment existing = getSupportFragmentManager().findFragmentByTag(DevicePickerBottomSheet.TAG);
        if (existing instanceof DevicePickerBottomSheet) {
            ((DevicePickerBottomSheet) existing).setListener(this);
            return;
        }
        DevicePickerBottomSheet picker = new DevicePickerBottomSheet();
        picker.setListener(this);
        picker.show(getSupportFragmentManager(), DevicePickerBottomSheet.TAG);
    }

    private void showPairPromptSnackbar(String ip, String name) {
        if (activeSnackbar != null) {
            activeSnackbar.dismiss();
        }
        activeSnackbar = Snackbar.make(
                binding.rootContainer,
                getString(R.string.feedback_tv_needs_pairing, name),
                Snackbar.LENGTH_LONG
        );
        activeSnackbar.setAction(R.string.feedback_action_pair, v -> startPairingFlow(ip, name));
        activeSnackbar.show();
    }

    private void startPairingFlow(String ip, @Nullable String name) {
        manualProbeGeneration.incrementAndGet();
        needsPairingSnackbarShown = false;
        sessionManager.disconnect();

        connectionState = ConnectionState.TLS_HANDSHAKE;
        renderConnectionState();

        Fragment existing = getSupportFragmentManager().findFragmentByTag(PairingPinDialog.TAG);
        if (existing instanceof PairingPinDialog) {
            ((PairingPinDialog) existing).dismissAllowingStateLoss();
        }

        PairingPinDialog dialog = PairingPinDialog.newInstance(ip, name);
        dialog.setListener(this);
        dialog.show(getSupportFragmentManager(), PairingPinDialog.TAG);

        pairingClient.startPairing(ip, name, new PairingClient.Listener() {
            @Override
            public void onPinRequired(String tvName) {
                PairingPinDialog activeDialog = findPinDialog();
                if (activeDialog != null) {
                    activeDialog.onPinPromptReady(tvName);
                }
            }

            @Override
            public void onInvalidPinLocal(String message) {
                PairingPinDialog activeDialog = findPinDialog();
                if (activeDialog != null) {
                    activeDialog.showPinError(message);
                }
            }

            @Override
            public void onPairingSuccess(TvDevice pairedDevice) {
                PairingPinDialog activeDialog = findPinDialog();
                if (activeDialog != null) {
                    activeDialog.markSucceededAndDismiss();
                }
                activeTvDevice = pairedDevice;
                hasVolumeInfo = false;
                showFeedback(getString(R.string.feedback_paired_success, pairedDevice.getName()));
                sessionManager.connect(pairedDevice);
            }

            @Override
            public void onPairingError(String message) {
                PairingPinDialog activeDialog = findPinDialog();
                if (activeDialog != null) {
                    activeDialog.showFatalError(message);
                }
                connectionState = ConnectionState.NEEDS_PAIRING;
                renderConnectionState();
            }
        });
    }

    @Nullable
    private PairingPinDialog findPinDialog() {
        Fragment fragment = getSupportFragmentManager().findFragmentByTag(PairingPinDialog.TAG);
        return fragment instanceof PairingPinDialog ? (PairingPinDialog) fragment : null;
    }

    @Override
    public void onStateChanged(
            ConnectionState state,
            @Nullable TvDevice device,
            @Nullable String detail
    ) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        connectionState = state;
        if (device != null) {
            activeTvDevice = device;
        }
        if (state == ConnectionState.READY) {
            needsPairingSnackbarShown = false;
        } else if (state == ConnectionState.DISCONNECTED) {
            hasVolumeInfo = false;
            currentForegroundPackage = "";
            renderShortcutChips();
        }
        renderConnectionState();

        if (state == ConnectionState.NEEDS_PAIRING
                && activeTvDevice != null
                && !needsPairingSnackbarShown) {
            needsPairingSnackbarShown = true;
            showPairPromptSnackbar(activeTvDevice.getIp(), activeTvDevice.getName());
        }
    }

    @Override
    public void onPowerStateChanged(boolean poweredOn) {
        if (binding == null || isFinishing() || isDestroyed()) {
            return;
        }
        int tintColor = ContextCompat.getColor(
                this,
                poweredOn ? R.color.power_accent : R.color.text_secondary
        );
        binding.btnPower.setIconTint(ColorStateList.valueOf(tintColor));
    }

    @Override
    public void onVolumeChanged(int level, int max, boolean muted) {
        if (binding == null || isFinishing() || isDestroyed()) {
            return;
        }
        hasVolumeInfo = true;
        volumeLevel = level;
        volumeMax = max;
        volumeMuted = muted;

        int muteTint = ContextCompat.getColor(
                this,
                muted ? R.color.power_accent : R.color.text_primary
        );
        binding.btnMute.setIconTint(ColorStateList.valueOf(muteTint));
        renderConnectionState();
    }

    @Override
    public void onForegroundAppChanged(String appPackage, String appLabel) {
        if (binding == null || isFinishing() || isDestroyed()) {
            return;
        }
        String normalized = appPackage != null ? appPackage.trim() : "";
        if (!normalized.equals(currentForegroundPackage)) {
            currentForegroundPackage = normalized;
            renderShortcutChips();
        }
    }

    @Override
    public void onImeStateChanged(ImeStateSnapshot snapshot) {
        if (binding == null || isFinishing() || isDestroyed()) {
            return;
        }
        renderImeKeyboardHighlight(snapshot);
    }

    @Override
    public void onImeShowRequested(ImeStateSnapshot snapshot) {
        if (binding == null || isFinishing() || isDestroyed()) {
            return;
        }
        renderImeKeyboardHighlight(snapshot);
        pulseKeyboardButton();
    }

    @Override
    public void onRemoteError(String message) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (message != null && !message.isEmpty()) {
            showFeedback(message);
        }
    }

    @Override
    public void onSavedDeviceSelected(TvDevice device) {
        manualProbeGeneration.incrementAndGet();
        needsPairingSnackbarShown = false;
        hasVolumeInfo = false;
        tvStore.setLastDeviceId(device.getId());
        activeTvDevice = device;
        sessionManager.connect(device);
    }

    @Override
    public void onPairDeviceRequested(String ip, @Nullable String name) {
        startPairingFlow(ip, name);
    }

    @Override
    public void onManualIpEntered(String ip) {
        final int generation = manualProbeGeneration.incrementAndGet();
        needsPairingSnackbarShown = false;
        sessionManager.disconnect();

        connectionState = ConnectionState.DISCOVERING;
        renderConnectionState();

        TlsVerifyProbe.probeAsync(identityStore, ip, ProtoContract.REMOTE_PORT, null, result -> {
            if (generation != manualProbeGeneration.get() || isFinishing() || isDestroyed()) {
                return;
            }
            if (result.getStatus() == TlsVerifyProbe.Status.REACHABLE_PAIRED) {
                String fp = result.getObservedFingerprint();
                TvDevice matched = findSavedByFingerprint(fp);
                String id = (fp != null && !fp.isEmpty()) ? fp : ip;
                String name = matched != null ? matched.getName() : "Android TV (" + ip + ")";
                TvDevice paired = new TvDevice(
                        id,
                        name,
                        ip,
                        ProtoContract.REMOTE_PORT,
                        fp,
                        System.currentTimeMillis()
                );
                tvStore.saveOrUpdateDevice(paired);
                activeTvDevice = paired;
                showFeedback(getString(R.string.feedback_paired_success, paired.getName()));
                sessionManager.connect(paired);
            } else if (result.getStatus() == TlsVerifyProbe.Status.NEEDS_PAIRING) {
                startPairingFlow(ip, null);
            } else {
                connectionState = ConnectionState.DISCONNECTED;
                renderConnectionState();
                showFeedback(getString(R.string.feedback_tv_unreachable, ip));
            }
        });
    }

    @Override
    public void onDeviceForgotten(TvDevice device) {
        if (activeTvDevice != null && activeTvDevice.getId().equals(device.getId())) {
            manualProbeGeneration.incrementAndGet();
            sessionManager.disconnect();
            hasVolumeInfo = false;
            activeTvDevice = tvStore.getLastDevice();
            connectionState = ConnectionState.DISCONNECTED;
            renderConnectionState();
        }
        showFeedback(getString(R.string.feedback_tv_forgotten, device.getName()));
    }

    @Override
    public void onPinSubmitted(String hexPin) {
        pairingClient.submitPin(hexPin);
    }

    @Override
    public void onPairingCancelled() {
        pairingClient.cancel();
        TvDevice saved = tvStore.getLastDevice();
        activeTvDevice = saved;
        connectionState = ConnectionState.DISCONNECTED;
        renderConnectionState();
        if (saved != null) {
            sessionManager.connect(saved);
        }
    }

    @Override
    public void onKeepScreenOnChanged(boolean keepScreenOn) {
        applyKeepScreenOnFlag();
    }

    @Override
    public void onManageShortcutsRequested() {
        openManageShortcutsDialog();
    }

    @Override
    public void onShortcutsChanged(@Nullable String feedbackMessage) {
        renderShortcutChips();
        Fragment manageFrag = getSupportFragmentManager().findFragmentByTag(ManageShortcutsDialog.TAG);
        if (manageFrag instanceof ManageShortcutsDialog) {
            ((ManageShortcutsDialog) manageFrag).refreshList();
        }
        if (feedbackMessage != null && !feedbackMessage.isEmpty()) {
            showFeedback(feedbackMessage);
        }
    }

    @Override
    public void onEditShortcutRequested(@Nullable AppShortcut shortcut) {
        openShortcutEditor(shortcut);
    }

    @Nullable
    private TvDevice findSavedByFingerprint(@Nullable String fingerprint) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return null;
        }
        for (TvDevice saved : tvStore.getSavedDevices()) {
            if (fingerprint.equalsIgnoreCase(saved.getCertFingerprint())) {
                return saved;
            }
        }
        return null;
    }

    private void bindShortcuts() {
        renderShortcutChips();
    }

    private void renderShortcutChips() {
        if (binding == null) {
            return;
        }
        LayoutInflater inflater = LayoutInflater.from(this);
        binding.chipGroupShortcuts.removeAllViews();

        List<AppShortcut> shortcuts = shortcutStore.getShortcuts();
        String lowerPkg = currentForegroundPackage.toLowerCase(Locale.ROOT);

        for (AppShortcut shortcut : shortcuts) {
            Chip chip = (Chip) inflater.inflate(
                    R.layout.item_shortcut_chip,
                    binding.chipGroupShortcuts,
                    false
            );
            chip.setId(View.generateViewId());
            chip.setText(shortcut.getLabel());

            boolean isForegroundMatch = !lowerPkg.isEmpty()
                    && shortcut.getUri().toLowerCase(Locale.ROOT).contains(lowerPkg);
            chip.setChipStrokeColor(ColorStateList.valueOf(ContextCompat.getColor(
                    this,
                    isForegroundMatch ? R.color.brand_primary : R.color.surface_outline
            )));
            chip.setChipStrokeWidth(dpToPx(isForegroundMatch ? 2 : 1));

            chip.setOnClickListener(v ->
                    launchShortcut(v, shortcut.getLabel(), shortcut.getUri()));
            chip.setOnLongClickListener(v -> {
                performHaptic(v, HapticFeedbackConstants.LONG_PRESS);
                openShortcutEditor(shortcut);
                return true;
            });

            binding.chipGroupShortcuts.addView(chip);
        }

        Chip addChip = (Chip) inflater.inflate(
                R.layout.item_shortcut_chip,
                binding.chipGroupShortcuts,
                false
        );
        addChip.setId(View.generateViewId());
        addChip.setText(R.string.shortcut_add_chip);
        addChip.setContentDescription(getString(R.string.shortcut_add_cd));
        addChip.setChipIconResource(R.drawable.ic_add);
        addChip.setChipIconTint(ColorStateList.valueOf(ContextCompat.getColor(this, R.color.text_secondary)));
        addChip.setChipIconSize(dpToPx(16));
        addChip.setOnClickListener(v -> {
            performHaptic(v);
            openShortcutEditor(null);
        });
        addChip.setOnLongClickListener(v -> {
            performHaptic(v, HapticFeedbackConstants.LONG_PRESS);
            openManageShortcutsDialog();
            return true;
        });
        binding.chipGroupShortcuts.addView(addChip);
    }

    private void openShortcutEditor(@Nullable AppShortcut shortcut) {
        Fragment existing = getSupportFragmentManager().findFragmentByTag(AppShortcutEditorDialog.TAG);
        if (existing instanceof AppShortcutEditorDialog) {
            ((AppShortcutEditorDialog) existing).dismissAllowingStateLoss();
        }
        AppShortcutEditorDialog dialog = shortcut != null
                ? AppShortcutEditorDialog.newInstanceForEdit(shortcut)
                : AppShortcutEditorDialog.newInstanceForAdd();
        dialog.setListener(this);
        dialog.show(getSupportFragmentManager(), AppShortcutEditorDialog.TAG);
    }

    private void openManageShortcutsDialog() {
        Fragment existing = getSupportFragmentManager().findFragmentByTag(ManageShortcutsDialog.TAG);
        if (existing instanceof ManageShortcutsDialog) {
            ((ManageShortcutsDialog) existing).setListener(this);
            return;
        }
        ManageShortcutsDialog dialog = new ManageShortcutsDialog();
        dialog.setListener(this);
        dialog.show(getSupportFragmentManager(), ManageShortcutsDialog.TAG);
    }

    private void launchShortcut(View view, String label, String appLink) {
        performHaptic(view);
        if (connectionState == ConnectionState.DISCONNECTED
                || connectionState == ConnectionState.NEEDS_PAIRING) {
            showFeedback(getString(R.string.feedback_app_link_not_connected, label));
            return;
        }
        sessionManager.launchAppLink(appLink);
    }

    private void bindControlModeToggle() {
        boolean initialTouchpad = appSettings.isTouchpadMode();
        binding.toggleControlMode.check(
                initialTouchpad ? R.id.btnModeTouchpad : R.id.btnModeDpad
        );
        applyControlSurfaceVisibility(initialTouchpad);

        binding.toggleControlMode.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) {
                return;
            }
            boolean touchpadMode = checkedId == R.id.btnModeTouchpad;
            if (appSettings.isTouchpadMode() != touchpadMode) {
                appSettings.setTouchpadMode(touchpadMode);
                performHaptic(group);
            }
            applyControlSurfaceVisibility(touchpadMode);
            releaseAnyHeldKeys();
        });
    }

    private void applyControlSurfaceVisibility(boolean touchpadMode) {
        binding.dpadContainer.setVisibility(touchpadMode ? View.GONE : View.VISIBLE);
        binding.touchpadSurface.setVisibility(touchpadMode ? View.VISIBLE : View.GONE);
    }

    private void bindDpadAndTouchpad() {
        registerHoldKey(binding.btnDpadUp, RemoteKeyCode.KEYCODE_DPAD_UP);
        registerHoldKey(binding.btnDpadDown, RemoteKeyCode.KEYCODE_DPAD_DOWN);
        registerHoldKey(binding.btnDpadLeft, RemoteKeyCode.KEYCODE_DPAD_LEFT);
        registerHoldKey(binding.btnDpadRight, RemoteKeyCode.KEYCODE_DPAD_RIGHT);

        binding.btnDpadOk.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_DPAD_CENTER));

        touchpadTouchListener = TouchpadTouchListener.attach(
                binding.touchpadSurface,
                sessionManager,
                appSettings,
                this::pulseTouchpadArrow
        );
    }

    private void pulseTouchpadArrow(@NonNull RemoteKeyCode directionKey) {
        if (binding == null) {
            return;
        }
        View target;
        switch (directionKey) {
            case KEYCODE_DPAD_UP:
                target = binding.ivTouchpadArrowUp;
                break;
            case KEYCODE_DPAD_DOWN:
                target = binding.ivTouchpadArrowDown;
                break;
            case KEYCODE_DPAD_LEFT:
                target = binding.ivTouchpadArrowLeft;
                break;
            case KEYCODE_DPAD_RIGHT:
                target = binding.ivTouchpadArrowRight;
                break;
            default:
                return;
        }
        target.animate().cancel();
        target.setAlpha(0.95f);
        target.animate()
                .alpha(0.35f)
                .setDuration(220L)
                .start();
    }

    private void bindNavigationRow() {
        binding.btnBack.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_BACK));
        binding.btnHome.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_HOME));
        binding.btnMenu.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_MENU));
    }

    private void bindMediaRow() {
        registerHoldKey(binding.btnRewind, RemoteKeyCode.KEYCODE_MEDIA_REWIND);
        binding.btnPlayPause.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_MEDIA_PLAY_PAUSE));
        registerHoldKey(binding.btnFastForward, RemoteKeyCode.KEYCODE_MEDIA_FAST_FORWARD);
        binding.btnCaptions.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_CAPTIONS));
        binding.btnAudioTrack.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_MEDIA_AUDIO_TRACK));
    }

    private void bindBottomActions() {
        registerHoldKey(binding.btnVolDown, RemoteKeyCode.KEYCODE_VOLUME_DOWN);
        binding.btnMute.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_VOLUME_MUTE));
        registerHoldKey(binding.btnVolUp, RemoteKeyCode.KEYCODE_VOLUME_UP);

        binding.btnKeyboard.setOnClickListener(v -> {
            performHaptic(v);
            Fragment existing = getSupportFragmentManager().findFragmentByTag(UrlKeyboardBottomSheet.TAG);
            if (existing instanceof UrlKeyboardBottomSheet) {
                ((UrlKeyboardBottomSheet) existing).setSessionManager(sessionManager);
                return;
            }
            UrlKeyboardBottomSheet sheet = new UrlKeyboardBottomSheet();
            sheet.setSessionManager(sessionManager);
            sheet.show(getSupportFragmentManager(), UrlKeyboardBottomSheet.TAG);
        });
    }

    private void registerHoldKey(View view, RemoteKeyCode keyCode) {
        holdTouchListeners.add(RemoteKeyTouchListener.attach(view, keyCode, sessionManager, appSettings));
    }

    private void releaseAnyHeldKeys() {
        for (RemoteKeyTouchListener listener : holdTouchListeners) {
            listener.releaseHold();
        }
        if (touchpadTouchListener != null) {
            touchpadTouchListener.releaseHold();
        }
        releaseHardwareVolumeKey();
    }

    private void releaseHardwareVolumeKey() {
        hwVolHandler.removeCallbacks(hwVolHoldRunnable);
        RemoteKeyCode held = activeHwVolKey;
        boolean wasHolding = hwVolHolding;
        activeHwVolKey = null;
        hwVolHolding = false;
        if (wasHolding && held != null && sessionManager != null) {
            sessionManager.sendKey(held, RemoteDirection.END_LONG);
        }
    }

    private void sendShortKey(View view, RemoteKeyCode keyCode) {
        performHaptic(view);
        sessionManager.sendKeyShort(keyCode);
    }

    private void performHaptic(View view) {
        performHaptic(view, HapticFeedbackConstants.VIRTUAL_KEY);
    }

    private void performHaptic(View view, int feedbackConstant) {
        if (appSettings == null || appSettings.isHapticsEnabled()) {
            view.performHapticFeedback(feedbackConstant);
        }
    }

    private int dpToPx(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    private void showFeedback(String message) {
        if (binding == null) {
            return;
        }
        if (activeSnackbar != null) {
            activeSnackbar.dismiss();
        }
        activeSnackbar = Snackbar.make(binding.rootContainer, message, Snackbar.LENGTH_SHORT);
        activeSnackbar.show();
    }
}
