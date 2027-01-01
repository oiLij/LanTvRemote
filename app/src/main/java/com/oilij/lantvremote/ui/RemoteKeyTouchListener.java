package com.oilij.lantvremote.ui;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.oilij.lantvremote.proto.RemoteDirection;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.session.RemoteSessionManager;

import java.util.Objects;

/**
 * Hold-to-repeat touch handler for Protocol v2 directional, volume, media seek, and backspace keys.
 * Guarantees sending {@link RemoteDirection#END_LONG} on release, cancel, view detach, or window
 * focus loss whenever {@link RemoteDirection#START_LONG} was triggered.
 */
public final class RemoteKeyTouchListener implements
        View.OnTouchListener,
        View.OnAttachStateChangeListener {

    private static final long HOLD_THRESHOLD_MS = 250L;

    private final RemoteKeyCode keyCode;
    private final RemoteSessionManager sessionManager;
    private final AppSettings appSettings;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean isPressed = false;
    private boolean isHolding = false;
    @Nullable
    private View activeView;

    private final Runnable holdStartRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isPressed || isHolding) {
                return;
            }
            isHolding = true;
            sessionManager.sendKey(keyCode, RemoteDirection.START_LONG);
        }
    };

    public RemoteKeyTouchListener(
            RemoteKeyCode keyCode,
            RemoteSessionManager sessionManager,
            AppSettings appSettings
    ) {
        this.keyCode = Objects.requireNonNull(keyCode, "keyCode must not be null");
        this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager must not be null");
        this.appSettings = Objects.requireNonNull(appSettings, "appSettings must not be null");
    }

    public static RemoteKeyTouchListener attach(
            View view,
            RemoteKeyCode keyCode,
            RemoteSessionManager sessionManager
    ) {
        Objects.requireNonNull(view, "view must not be null");
        return attach(view, keyCode, sessionManager, new AppSettings(view.getContext()));
    }

    public static RemoteKeyTouchListener attach(
            View view,
            RemoteKeyCode keyCode,
            RemoteSessionManager sessionManager,
            AppSettings appSettings
    ) {
        Objects.requireNonNull(view, "view must not be null");
        RemoteKeyTouchListener listener = new RemoteKeyTouchListener(keyCode, sessionManager, appSettings);
        view.setOnTouchListener(listener);
        view.addOnAttachStateChangeListener(listener);
        return listener;
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouch(View v, MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                activeView = v;
                if (!isPressed) {
                    isPressed = true;
                    isHolding = false;
                    v.setPressed(true);
                    if (appSettings.isHapticsEnabled()) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
                    }
                    mainHandler.removeCallbacks(holdStartRunnable);
                    mainHandler.postDelayed(holdStartRunnable, HOLD_THRESHOLD_MS);
                }
                return true;

            case MotionEvent.ACTION_UP:
                mainHandler.removeCallbacks(holdStartRunnable);
                v.setPressed(false);
                if (isPressed) {
                    boolean wasHolding = isHolding;
                    isPressed = false;
                    isHolding = false;
                    if (wasHolding) {
                        sessionManager.sendKey(keyCode, RemoteDirection.END_LONG);
                    } else {
                        sessionManager.sendKey(keyCode, RemoteDirection.SHORT);
                        v.performClick();
                    }
                }
                return true;

            case MotionEvent.ACTION_CANCEL:
                releaseHold();
                return true;

            default:
                return false;
        }
    }

    @Override
    public void onViewAttachedToWindow(@NonNull View v) {
        activeView = v;
    }

    @Override
    public void onViewDetachedFromWindow(@NonNull View v) {
        releaseHold();
        if (activeView == v) {
            activeView = null;
        }
    }

    /**
     * Releases any pending tap or active long-hold, guaranteeing {@link RemoteDirection#END_LONG}
     * if {@link RemoteDirection#START_LONG} was already sent.
     */
    public void releaseHold() {
        mainHandler.removeCallbacks(holdStartRunnable);
        if (activeView != null) {
            activeView.setPressed(false);
        }
        boolean wasHolding = isHolding;
        isPressed = false;
        isHolding = false;
        if (wasHolding) {
            sessionManager.sendKey(keyCode, RemoteDirection.END_LONG);
        }
    }
}
