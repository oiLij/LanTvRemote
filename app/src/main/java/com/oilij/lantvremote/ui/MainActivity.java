package com.oilij.lantvremote.ui;

import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.ColorRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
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
import com.oilij.lantvremote.discovery.TvDiscoveryManager;
import com.oilij.lantvremote.discovery.TvStore;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.protocol.PairingClient;
import com.oilij.lantvremote.protocol.ProtoContract;
import com.oilij.lantvremote.protocol.TlsVerifyProbe;
import com.oilij.lantvremote.session.ConnectionState;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main remote control shell launching directly into the primary TV control deck.
 */
public class MainActivity extends AppCompatActivity implements
        UrlKeyboardBottomSheet.Listener,
        DevicePickerBottomSheet.Listener,
        PairingPinDialog.Listener {

    private static final float SWIPE_THRESHOLD_PX = 64f;
    private static final float SWIPE_VELOCITY_THRESHOLD = 100f;
    private static final int RELOCATION_PORT_TIMEOUT_MS = 300;
    private static final int RELOCATION_TLS_TIMEOUT_MS = 900;

    private ActivityMainBinding binding;
    private Pkcs12IdentityStore identityStore;
    private TvStore tvStore;
    private PairingClient pairingClient;

    private final ExecutorService backgroundExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicInteger verifyGeneration = new AtomicInteger(0);

    private ConnectionState connectionState = ConnectionState.DISCONNECTED;
    @Nullable
    private TvDevice activeTvDevice;
    @Nullable
    private Snackbar activeSnackbar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        identityStore = new Pkcs12IdentityStore(this);
        tvStore = new TvStore(this);
        pairingClient = new PairingClient(identityStore, tvStore);

        backgroundExecutor.execute(() -> {
            try {
                identityStore.ensureClientIdentity(Pkcs12IdentityStore.DEFAULT_COMMON_NAME);
            } catch (Exception ignored) {
                // Pairing or probe will surface any keystore failure cleanly if needed
            }
        });

        applyEdgeToEdgeInsets();
        renderConnectionState();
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
        if (saved != null) {
            activeTvDevice = saved;
            connectionState = ConnectionState.DISCOVERING;
            renderConnectionState();
            verifySavedTvAsync(saved, true);
        } else {
            activeTvDevice = null;
            connectionState = ConnectionState.DISCONNECTED;
            renderConnectionState();
        }
    }

    @Override
    protected void onDestroy() {
        if (pairingClient != null) {
            pairingClient.cancel();
        }
        backgroundExecutor.shutdownNow();
        super.onDestroy();
    }

    private void reattachFragmentListeners() {
        Fragment keyboard = getSupportFragmentManager().findFragmentByTag(UrlKeyboardBottomSheet.TAG);
        if (keyboard instanceof UrlKeyboardBottomSheet) {
            ((UrlKeyboardBottomSheet) keyboard).setListener(this);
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
        switch (connectionState) {
            case DISCOVERING:
            case CONNECTING_TCP:
            case TLS_HANDSHAKE:
            case CONFIGURING:
                binding.tvConnectionStatus.setText(R.string.status_searching);
                dotColorRes = R.color.status_searching;
                break;
            case READY:
                if (activeTvDevice != null) {
                    binding.tvConnectionStatus.setText(
                            getString(R.string.status_paired_format, activeTvDevice.getName())
                    );
                } else {
                    binding.tvConnectionStatus.setText(R.string.status_not_connected);
                }
                dotColorRes = R.color.status_connected;
                break;
            case NEEDS_PAIRING:
                binding.tvConnectionStatus.setText(R.string.status_pairing_required);
                dotColorRes = R.color.status_pairing_required;
                break;
            case DISCONNECTED:
            default:
                binding.tvConnectionStatus.setText(R.string.status_not_connected);
                dotColorRes = R.color.status_disconnected;
                break;
        }

        Drawable background = binding.viewStatusDot.getBackground();
        if (background != null) {
            Drawable wrapped = DrawableCompat.wrap(background.mutate());
            DrawableCompat.setTint(wrapped, ContextCompat.getColor(this, dotColorRes));
            binding.viewStatusDot.setBackground(wrapped);
        }
    }

    private void bindTopBar() {
        binding.cardConnectionStatus.setOnClickListener(v -> {
            performHaptic(v);
            openDevicePicker();
        });

        binding.btnPower.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_power), RemoteKeyCode.KEYCODE_POWER));

        binding.btnSettings.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_settings), RemoteKeyCode.KEYCODE_SETTINGS));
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

    private void verifySavedTvAsync(TvDevice device, boolean allowHotspotRelocation) {
        final int generation = verifyGeneration.incrementAndGet();
        backgroundExecutor.execute(() -> {
            TlsVerifyProbe.ProbeResult result = TlsVerifyProbe.probeSync(
                    identityStore,
                    device.getIp(),
                    device.getPort(),
                    device.getCertFingerprint(),
                    1200
            );

            if (generation != verifyGeneration.get()) {
                return;
            }

            if (result.getStatus() == TlsVerifyProbe.Status.REACHABLE_PAIRED) {
                TvDevice updated = device.withLastConnectedAt(System.currentTimeMillis());
                tvStore.saveOrUpdateDevice(updated);
                mainHandler.post(() -> {
                    if (generation != verifyGeneration.get() || isFinishing() || isDestroyed()) {
                        return;
                    }
                    activeTvDevice = updated;
                    connectionState = ConnectionState.READY;
                    renderConnectionState();
                });
                return;
            }

            if (result.getStatus() == TlsVerifyProbe.Status.NEEDS_PAIRING
                    || result.getStatus() == TlsVerifyProbe.Status.CERT_MISMATCH) {
                mainHandler.post(() -> {
                    if (generation != verifyGeneration.get() || isFinishing() || isDestroyed()) {
                        return;
                    }
                    activeTvDevice = device;
                    connectionState = ConnectionState.NEEDS_PAIRING;
                    renderConnectionState();
                    if (!allowHotspotRelocation) {
                        showPairPromptSnackbar(device.getIp(), device.getName());
                    }
                });
                return;
            }

            // Last-known IP is unreachable: if enabled, sweep hotspot/LAN /24 for pinned cert
            if (allowHotspotRelocation && device.isPaired()) {
                List<String> reachableIps = TvDiscoveryManager.findReachablePort6466Ips(
                        RELOCATION_PORT_TIMEOUT_MS,
                        device.getIp()
                );
                for (String candidateIp : reachableIps) {
                    if (generation != verifyGeneration.get()) {
                        return;
                    }
                    TlsVerifyProbe.ProbeResult relocatedResult = TlsVerifyProbe.probeSync(
                            identityStore,
                            candidateIp,
                            device.getPort(),
                            device.getCertFingerprint(),
                            RELOCATION_TLS_TIMEOUT_MS
                    );
                    if (relocatedResult.getStatus() == TlsVerifyProbe.Status.REACHABLE_PAIRED) {
                        tvStore.updateDeviceIp(device.getId(), candidateIp);
                        TvDevice relocated = device
                                .withIp(candidateIp)
                                .withLastConnectedAt(System.currentTimeMillis());
                        mainHandler.post(() -> {
                            if (generation != verifyGeneration.get() || isFinishing() || isDestroyed()) {
                                return;
                            }
                            activeTvDevice = relocated;
                            connectionState = ConnectionState.READY;
                            renderConnectionState();
                            showFeedback(getString(
                                    R.string.feedback_relocated_tv,
                                    relocated.getName(),
                                    candidateIp
                            ));
                        });
                        return;
                    }
                }
            }

            mainHandler.post(() -> {
                if (generation != verifyGeneration.get() || isFinishing() || isDestroyed()) {
                    return;
                }
                activeTvDevice = device;
                connectionState = ConnectionState.DISCONNECTED;
                renderConnectionState();
                if (!allowHotspotRelocation) {
                    showFeedback(getString(R.string.feedback_tv_unreachable, device.getIp()));
                }
            });
        });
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
        verifyGeneration.incrementAndGet();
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
                connectionState = ConnectionState.READY;
                renderConnectionState();
                showFeedback(getString(R.string.feedback_paired_success, pairedDevice.getName()));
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
    public void onSavedDeviceSelected(TvDevice device) {
        tvStore.setLastDeviceId(device.getId());
        activeTvDevice = device;
        connectionState = ConnectionState.DISCOVERING;
        renderConnectionState();
        verifySavedTvAsync(device, false);
    }

    @Override
    public void onPairDeviceRequested(String ip, @Nullable String name) {
        startPairingFlow(ip, name);
    }

    @Override
    public void onManualIpEntered(String ip) {
        final int generation = verifyGeneration.incrementAndGet();
        connectionState = ConnectionState.DISCOVERING;
        renderConnectionState();

        TlsVerifyProbe.probeAsync(identityStore, ip, ProtoContract.REMOTE_PORT, null, result -> {
            if (generation != verifyGeneration.get() || isFinishing() || isDestroyed()) {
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
                connectionState = ConnectionState.READY;
                renderConnectionState();
                showFeedback(getString(R.string.feedback_paired_success, paired.getName()));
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
            verifyGeneration.incrementAndGet();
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
        if (saved != null) {
            activeTvDevice = saved;
            connectionState = ConnectionState.DISCONNECTED;
        } else {
            activeTvDevice = null;
            connectionState = ConnectionState.DISCONNECTED;
        }
        renderConnectionState();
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
                handleStubAction(v, getString(R.string.shortcut_jsplayer)));
        binding.chipSmartTube.setOnClickListener(v ->
                handleStubAction(v, getString(R.string.shortcut_smarttube)));
        binding.chipVlc.setOnClickListener(v ->
                handleStubAction(v, getString(R.string.shortcut_vlc)));
        binding.chipYouTube.setOnClickListener(v ->
                handleStubAction(v, getString(R.string.shortcut_youtube)));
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
        });
    }

    private void bindDpadAndTouchpad() {
        binding.btnDpadUp.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_dpad_up), RemoteKeyCode.KEYCODE_DPAD_UP));
        binding.btnDpadDown.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_dpad_down), RemoteKeyCode.KEYCODE_DPAD_DOWN));
        binding.btnDpadLeft.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_dpad_left), RemoteKeyCode.KEYCODE_DPAD_LEFT));
        binding.btnDpadRight.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_dpad_right), RemoteKeyCode.KEYCODE_DPAD_RIGHT));
        binding.btnDpadOk.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.dpad_ok), RemoteKeyCode.KEYCODE_DPAD_CENTER));

        GestureDetector gestureDetector = new GestureDetector(
                this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(@NonNull MotionEvent e) {
                        return true;
                    }

                    @Override
                    public boolean onSingleTapUp(@NonNull MotionEvent e) {
                        handleStubKey(
                                binding.touchpadSurface,
                                getString(R.string.dpad_ok),
                                RemoteKeyCode.KEYCODE_DPAD_CENTER
                        );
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
                                if (diffX > 0) {
                                    handleStubKey(
                                            binding.touchpadSurface,
                                            getString(R.string.cd_dpad_right),
                                            RemoteKeyCode.KEYCODE_DPAD_RIGHT
                                    );
                                } else {
                                    handleStubKey(
                                            binding.touchpadSurface,
                                            getString(R.string.cd_dpad_left),
                                            RemoteKeyCode.KEYCODE_DPAD_LEFT
                                    );
                                }
                                return true;
                            }
                        } else if (Math.abs(diffY) > SWIPE_THRESHOLD_PX
                                && Math.abs(velocityY) > SWIPE_VELOCITY_THRESHOLD) {
                            if (diffY > 0) {
                                handleStubKey(
                                        binding.touchpadSurface,
                                        getString(R.string.cd_dpad_down),
                                        RemoteKeyCode.KEYCODE_DPAD_DOWN
                                );
                            } else {
                                handleStubKey(
                                        binding.touchpadSurface,
                                        getString(R.string.cd_dpad_up),
                                        RemoteKeyCode.KEYCODE_DPAD_UP
                                );
                            }
                            return true;
                        }
                        return false;
                    }
                }
        );

        binding.touchpadSurface.setOnTouchListener((v, event) -> gestureDetector.onTouchEvent(event));
    }

    private void bindNavigationRow() {
        binding.btnBack.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.nav_back), RemoteKeyCode.KEYCODE_BACK));
        binding.btnHome.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.nav_home), RemoteKeyCode.KEYCODE_HOME));
        binding.btnMenu.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.nav_menu), RemoteKeyCode.KEYCODE_MENU));
    }

    private void bindMediaRow() {
        binding.btnRewind.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_rewind), RemoteKeyCode.KEYCODE_MEDIA_REWIND));
        binding.btnPlayPause.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_play_pause), RemoteKeyCode.KEYCODE_MEDIA_PLAY_PAUSE));
        binding.btnFastForward.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_fast_forward), RemoteKeyCode.KEYCODE_MEDIA_FAST_FORWARD));
        binding.btnCaptions.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.media_cc), RemoteKeyCode.KEYCODE_CAPTIONS));
        binding.btnAudioTrack.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_audio_track), RemoteKeyCode.KEYCODE_MEDIA_AUDIO_TRACK));
    }

    private void bindBottomActions() {
        binding.btnVolDown.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_volume_down), RemoteKeyCode.KEYCODE_VOLUME_DOWN));
        binding.btnMute.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_volume_mute), RemoteKeyCode.KEYCODE_VOLUME_MUTE));
        binding.btnVolUp.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_volume_up), RemoteKeyCode.KEYCODE_VOLUME_UP));

        binding.btnKeyboard.setOnClickListener(v -> {
            performHaptic(v);
            UrlKeyboardBottomSheet sheet = new UrlKeyboardBottomSheet();
            sheet.setListener(this);
            sheet.show(getSupportFragmentManager(), UrlKeyboardBottomSheet.TAG);
        });
    }

    private void handleStubKey(View view, String label, RemoteKeyCode keyCode) {
        performHaptic(view);
        // Verify Protobuf message assembly in MVP shell without active socket
        ProtoContract.buildShortKey(keyCode);
        showFeedback(getString(R.string.feedback_mvp_shell, label));
    }

    private void handleStubAction(View view, String label) {
        performHaptic(view);
        showFeedback(getString(R.string.feedback_mvp_shell, label));
    }

    private void performHaptic(View view) {
        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    private void showFeedback(@StringRes int resId) {
        showFeedback(getString(resId));
    }

    private void showFeedback(String message) {
        if (activeSnackbar != null) {
            activeSnackbar.dismiss();
        }
        activeSnackbar = Snackbar.make(binding.rootContainer, message, Snackbar.LENGTH_SHORT);
        activeSnackbar.show();
    }

    @Override
    public void onTextSubmitted(String text) {
        ProtoContract.buildImeBatchEdit(0, 0, 0, 0, text);
        showFeedback(getString(R.string.feedback_text_sent, text));
    }

    @Override
    public void onBackspaceRequested() {
        ProtoContract.buildShortKey(RemoteKeyCode.KEYCODE_DEL);
        showFeedback(getString(R.string.feedback_mvp_shell, getString(R.string.cd_backspace)));
    }
}
