package com.oilij.lantvremote.ui;

import android.os.Bundle;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.StringRes;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.snackbar.Snackbar;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.databinding.ActivityMainBinding;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.protocol.ProtoContract;
import com.oilij.lantvremote.session.ConnectionState;

/**
 * Main remote control shell launching directly into the primary TV control deck.
 */
public class MainActivity extends AppCompatActivity implements UrlKeyboardBottomSheet.Listener {

    private static final float SWIPE_THRESHOLD_PX = 64f;
    private static final float SWIPE_VELOCITY_THRESHOLD = 100f;

    private ActivityMainBinding binding;
    private ConnectionState connectionState = ConnectionState.DISCONNECTED;
    private Snackbar activeSnackbar;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        binding = ActivityMainBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        applyEdgeToEdgeInsets();
        renderConnectionState();
        bindTopBar();
        bindShortcuts();
        bindControlModeToggle();
        bindDpadAndTouchpad();
        bindNavigationRow();
        bindMediaRow();
        bindBottomActions();

        // Reattach listener if bottom sheet survived configuration change
        UrlKeyboardBottomSheet existingSheet = (UrlKeyboardBottomSheet)
                getSupportFragmentManager().findFragmentByTag(UrlKeyboardBottomSheet.TAG);
        if (existingSheet != null) {
            existingSheet.setListener(this);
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
        if (connectionState == ConnectionState.DISCONNECTED) {
            binding.tvConnectionStatus.setText(R.string.status_not_connected);
        }
    }

    private void bindTopBar() {
        binding.cardConnectionStatus.setOnClickListener(v -> {
            performHaptic(v);
            showFeedback(getString(R.string.feedback_picker_preview));
        });

        binding.btnPower.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_power), RemoteKeyCode.KEYCODE_POWER));

        binding.btnSettings.setOnClickListener(v ->
                handleStubKey(v, getString(R.string.cd_settings), RemoteKeyCode.KEYCODE_SETTINGS));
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
