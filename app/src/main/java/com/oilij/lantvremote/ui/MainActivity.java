package com.oilij.lantvremote.ui;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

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

import com.google.android.material.snackbar.Snackbar;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.crypto.Pkcs12IdentityStore;
import com.oilij.lantvremote.databinding.ActivityMainBinding;
import com.oilij.lantvremote.discovery.TvDevice;
import com.oilij.lantvremote.discovery.TvStore;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main remote control shell wired to the live Protocol v2 control & IME session engine.
 */
public class MainActivity extends AppCompatActivity implements
        RemoteSessionListener,
        DevicePickerBottomSheet.Listener,
        PairingPinDialog.Listener {

    private static final float SWIPE_THRESHOLD_PX = 64f;
    private static final float SWIPE_VELOCITY_THRESHOLD = 100f;

    private static final String DEFAULT_APP_LINK_JSPLAYER = "jsplayer://";
    private static final String DEFAULT_APP_LINK_SMARTTUBE = "https://youtu.be/";
    private static final String DEFAULT_APP_LINK_VLC = "vlc://";
    private static final String DEFAULT_APP_LINK_YOUTUBE = "https://www.youtube.com";

    private ActivityMainBinding binding;
    private Pkcs12IdentityStore identityStore;
    private TvStore tvStore;
    private PairingClient pairingClient;
    private RemoteSessionManager sessionManager;

    private final ExecutorService backgroundExecutor = Executors.newSingleThreadExecutor();
    private final AtomicInteger manualProbeGeneration = new AtomicInteger(0);
    private final List<RemoteKeyTouchListener> holdTouchListeners = new ArrayList<>();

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

    public RemoteSessionManager getSessionManager() {
        return sessionManager;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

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
        binding.btnSettings.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_SETTINGS));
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
        // Available for Branch 4 app shortcut highlighting if desired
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
        binding.chipJsPlayer.setOnClickListener(v ->
                launchShortcut(v, getString(R.string.shortcut_jsplayer), DEFAULT_APP_LINK_JSPLAYER));
        binding.chipSmartTube.setOnClickListener(v ->
                launchShortcut(v, getString(R.string.shortcut_smarttube), DEFAULT_APP_LINK_SMARTTUBE));
        binding.chipVlc.setOnClickListener(v ->
                launchShortcut(v, getString(R.string.shortcut_vlc), DEFAULT_APP_LINK_VLC));
        binding.chipYouTube.setOnClickListener(v ->
                launchShortcut(v, getString(R.string.shortcut_youtube), DEFAULT_APP_LINK_YOUTUBE));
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
        binding.toggleControlMode.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) {
                return;
            }
            performHaptic(group);
            boolean touchpadMode = checkedId == R.id.btnModeTouchpad;
            binding.dpadContainer.setVisibility(touchpadMode ? View.GONE : View.VISIBLE);
            binding.touchpadSurface.setVisibility(touchpadMode ? View.VISIBLE : View.GONE);
            if (touchpadMode) {
                releaseAnyHeldKeys();
            }
        });
    }

    private void bindDpadAndTouchpad() {
        registerHoldKey(binding.btnDpadUp, RemoteKeyCode.KEYCODE_DPAD_UP);
        registerHoldKey(binding.btnDpadDown, RemoteKeyCode.KEYCODE_DPAD_DOWN);
        registerHoldKey(binding.btnDpadLeft, RemoteKeyCode.KEYCODE_DPAD_LEFT);
        registerHoldKey(binding.btnDpadRight, RemoteKeyCode.KEYCODE_DPAD_RIGHT);

        binding.btnDpadOk.setOnClickListener(v -> sendShortKey(v, RemoteKeyCode.KEYCODE_DPAD_CENTER));

        GestureDetector gestureDetector = new GestureDetector(
                this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(@NonNull MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onSingleTapUp(@NonNull MotionEvent e) {
                        sendShortKey(binding.touchpadSurface, RemoteKeyCode.KEYCODE_DPAD_CENTER);
                        return true;
                    }

                    @Override
                    public boolean onFling(
                            MotionEvent e1,
                            @NonNull MotionEvent e2,
                            float velocityX,
                            float velocityY
                    ) {
                        if (e1 == null) {
                            return false;
                        }
                        float diffX = e2.getX() - e1.getX();
                        float diffY = e2.getY() - e1.getY();
                        if (Math.abs(diffX) > Math.abs(diffY)) {
                            if (Math.abs(diffX) > SWIPE_THRESHOLD_PX
                                    && Math.abs(velocityX) > SWIPE_VELOCITY_THRESHOLD) {
                                sendShortKey(
                                        binding.touchpadSurface,
                                        diffX > 0
                                                ? RemoteKeyCode.KEYCODE_DPAD_RIGHT
                                                : RemoteKeyCode.KEYCODE_DPAD_LEFT
                                );
                                return true;
                            }
                        } else if (Math.abs(diffY) > SWIPE_THRESHOLD_PX
                                && Math.abs(velocityY) > SWIPE_VELOCITY_THRESHOLD) {
                            sendShortKey(
                                    binding.touchpadSurface,
                                    diffY > 0
                                            ? RemoteKeyCode.KEYCODE_DPAD_DOWN
                                            : RemoteKeyCode.KEYCODE_DPAD_UP
                            );
                            return true;
                        }
                        return false;
                    }
                }
        );

        binding.touchpadSurface.setOnTouchListener((v, event) -> gestureDetector.onTouchEvent(event));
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
        holdTouchListeners.add(RemoteKeyTouchListener.attach(view, keyCode, sessionManager));
    }

    private void releaseAnyHeldKeys() {
        for (RemoteKeyTouchListener listener : holdTouchListeners) {
            listener.releaseHold();
        }
    }

    private void sendShortKey(View view, RemoteKeyCode keyCode) {
        performHaptic(view);
        sessionManager.sendKeyShort(keyCode);
    }

    private void performHaptic(View view) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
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
