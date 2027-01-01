package com.oilij.lantvremote.ui;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.oilij.lantvremote.proto.RemoteDirection;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.session.RemoteSessionManager;

import java.util.Objects;

/**
 * Continuous-drag touchpad gesture handler for Android TV navigation:
 * - Continuous directional swipes (~52 dp step threshold, resetting anchor per step)
 * - Single tap -> DPAD_CENTER (SHORT)
 * - Long press (>300 ms without moving) -> DPAD_CENTER (START_LONG / END_LONG)
 * - Two-finger tap -> BACK (SHORT)
 */
public final class TouchpadTouchListener implements
        View.OnTouchListener,
        View.OnAttachStateChangeListener {

    public interface FeedbackCallback {
        void onDirectionalSwipe(@NonNull RemoteKeyCode directionKey);
    }

    private static final float STEP_THRESHOLD_DP = 52f;
    private static final long LONG_PRESS_DELAY_MS = 320L;
    private static final long TWO_FINGER_TAP_MAX_DURATION_MS = 380L;

    private final RemoteSessionManager sessionManager;
    private final AppSettings appSettings;
    @Nullable
    private final FeedbackCallback feedbackCallback;
    private final float stepThresholdPx;
    private final float tapSlopPx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private int primaryPointerId = MotionEvent.INVALID_POINTER_ID;
    private int secondaryPointerId = MotionEvent.INVALID_POINTER_ID;
    private float downX;
    private float downY;
    private float secondDownX;
    private float secondDownY;
    private float anchorX;
    private float anchorY;
    private long downTimeMs;

    private boolean isPressed = false;
    private boolean movedBeyondTapSlop = false;
    private boolean swiped = false;
    private boolean longPressHolding = false;
    private boolean multiTouchActive = false;
    private boolean twoFingerTapCandidate = false;

    @Nullable
    private View activeView;

    private final Runnable longPressRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isPressed || movedBeyondTapSlop || swiped || multiTouchActive || longPressHolding) {
                return;
            }
            longPressHolding = true;
            if (activeView != null) {
                performHaptic(activeView, HapticFeedbackConstants.LONG_PRESS);
            }
            sessionManager.sendKey(RemoteKeyCode.KEYCODE_DPAD_CENTER, RemoteDirection.START_LONG);
        }
    };

    public TouchpadTouchListener(
            @NonNull Context context,
            @NonNull RemoteSessionManager sessionManager,
            @NonNull AppSettings appSettings,
            @Nullable FeedbackCallback feedbackCallback
    ) {
        Context ctx = Objects.requireNonNull(context, "context must not be null");
        this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager must not be null");
        this.appSettings = Objects.requireNonNull(appSettings, "appSettings must not be null");
        this.feedbackCallback = feedbackCallback;

        float density = ctx.getResources().getDisplayMetrics().density;
        this.stepThresholdPx = STEP_THRESHOLD_DP * density;
        this.tapSlopPx = Math.max(
                ViewConfiguration.get(ctx).getScaledTouchSlop(),
                10f * density
        );
    }

    public static TouchpadTouchListener attach(
            @NonNull View view,
            @NonNull RemoteSessionManager sessionManager,
            @NonNull AppSettings appSettings,
            @Nullable FeedbackCallback feedbackCallback
    ) {
        Objects.requireNonNull(view, "view must not be null");
        TouchpadTouchListener listener = new TouchpadTouchListener(
                view.getContext(),
                sessionManager,
                appSettings,
                feedbackCallback
        );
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
                releaseHold();
                activeView = v;
                primaryPointerId = event.getPointerId(0);
                secondaryPointerId = MotionEvent.INVALID_POINTER_ID;
                downX = event.getX(0);
                downY = event.getY(0);
                anchorX = downX;
                anchorY = downY;
                downTimeMs = event.getEventTime();
                isPressed = true;
                movedBeyondTapSlop = false;
                swiped = false;
                longPressHolding = false;
                multiTouchActive = false;
                twoFingerTapCandidate = false;
                v.setPressed(true);
                mainHandler.postDelayed(longPressRunnable, LONG_PRESS_DELAY_MS);
                return true;

            case MotionEvent.ACTION_POINTER_DOWN:
                mainHandler.removeCallbacks(longPressRunnable);
                if (!longPressHolding
                        && !swiped
                        && !movedBeyondTapSlop
                        && !multiTouchActive
                        && event.getPointerCount() == 2) {
                    int idx = event.getActionIndex();
                    secondaryPointerId = event.getPointerId(idx);
                    secondDownX = event.getX(idx);
                    secondDownY = event.getY(idx);
                    multiTouchActive = true;
                    twoFingerTapCandidate = true;
                } else {
                    multiTouchActive = true;
                    twoFingerTapCandidate = false;
                }
                return true;

            case MotionEvent.ACTION_MOVE:
                if (multiTouchActive) {
                    if (twoFingerTapCandidate) {
                        if (hasPointerMovedBeyondSlop(event, primaryPointerId, downX, downY)
                                || hasPointerMovedBeyondSlop(event, secondaryPointerId, secondDownX, secondDownY)) {
                            twoFingerTapCandidate = false;
                        }
                    }
                    return true;
                }
                if (longPressHolding || !isPressed) {
                    return true;
                }
                int pIdx = event.findPointerIndex(primaryPointerId);
                if (pIdx < 0) {
                    return true;
                }
                float x = event.getX(pIdx);
                float y = event.getY(pIdx);

                if (!movedBeyondTapSlop) {
                    double distFromDown = Math.hypot(x - downX, y - downY);
                    if (distFromDown > tapSlopPx) {
                        movedBeyondTapSlop = true;
                        mainHandler.removeCallbacks(longPressRunnable);
                    }
                }

                float dx = x - anchorX;
                float dy = y - anchorY;
                float absDx = Math.abs(dx);
                float absDy = Math.abs(dy);

                if (absDx >= stepThresholdPx || absDy >= stepThresholdPx) {
                    mainHandler.removeCallbacks(longPressRunnable);
                    movedBeyondTapSlop = true;
                    swiped = true;

                    RemoteKeyCode directionKey;
                    if (absDx >= absDy) {
                        directionKey = dx > 0
                                ? RemoteKeyCode.KEYCODE_DPAD_RIGHT
                                : RemoteKeyCode.KEYCODE_DPAD_LEFT;
                    } else {
                        directionKey = dy > 0
                                ? RemoteKeyCode.KEYCODE_DPAD_DOWN
                                : RemoteKeyCode.KEYCODE_DPAD_UP;
                    }

                    anchorX = x;
                    anchorY = y;
                    performHaptic(v, HapticFeedbackConstants.CLOCK_TICK);
                    sessionManager.sendKeyShort(directionKey);
                    if (feedbackCallback != null) {
                        feedbackCallback.onDirectionalSwipe(directionKey);
                    }
                }
                return true;

            case MotionEvent.ACTION_POINTER_UP:
                if (twoFingerTapCandidate) {
                    long elapsed = event.getEventTime() - downTimeMs;
                    boolean withinSlop = !hasPointerMovedBeyondSlop(event, primaryPointerId, downX, downY)
                            && !hasPointerMovedBeyondSlop(event, secondaryPointerId, secondDownX, secondDownY);
                    if (elapsed <= TWO_FINGER_TAP_MAX_DURATION_MS && withinSlop) {
                        twoFingerTapCandidate = false;
                        performHaptic(v, HapticFeedbackConstants.KEYBOARD_TAP);
                        sessionManager.sendKeyShort(RemoteKeyCode.KEYCODE_BACK);
                    } else {
                        twoFingerTapCandidate = false;
                    }
                }
                return true;

            case MotionEvent.ACTION_UP:
                mainHandler.removeCallbacks(longPressRunnable);
                v.setPressed(false);
                boolean wasPressed = isPressed;
                boolean wasHolding = longPressHolding;
                boolean shouldSingleTap = wasPressed
                        && !wasHolding
                        && !multiTouchActive
                        && !swiped
                        && !movedBeyondTapSlop;

                resetGestureState();

                if (wasHolding) {
                    sessionManager.sendKey(RemoteKeyCode.KEYCODE_DPAD_CENTER, RemoteDirection.END_LONG);
                } else if (shouldSingleTap) {
                    performHaptic(v, HapticFeedbackConstants.KEYBOARD_TAP);
                    sessionManager.sendKeyShort(RemoteKeyCode.KEYCODE_DPAD_CENTER);
                    v.performClick();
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
     * Releases any pending tap/long-press gesture, guaranteeing {@link RemoteDirection#END_LONG}
     * if {@link RemoteDirection#START_LONG} was already emitted.
     */
    public void releaseHold() {
        mainHandler.removeCallbacks(longPressRunnable);
        if (activeView != null) {
            activeView.setPressed(false);
        }
        boolean wasHolding = longPressHolding;
        resetGestureState();
        if (wasHolding) {
            sessionManager.sendKey(RemoteKeyCode.KEYCODE_DPAD_CENTER, RemoteDirection.END_LONG);
        }
    }

    private void resetGestureState() {
        primaryPointerId = MotionEvent.INVALID_POINTER_ID;
        secondaryPointerId = MotionEvent.INVALID_POINTER_ID;
        isPressed = false;
        movedBeyondTapSlop = false;
        swiped = false;
        longPressHolding = false;
        multiTouchActive = false;
        twoFingerTapCandidate = false;
    }

    private boolean hasPointerMovedBeyondSlop(
            MotionEvent event,
            int pointerId,
            float startX,
            float startY
    ) {
        if (pointerId == MotionEvent.INVALID_POINTER_ID) {
            return false;
        }
        int idx = event.findPointerIndex(pointerId);
        if (idx < 0) {
            return false;
        }
        return Math.hypot(event.getX(idx) - startX, event.getY(idx) - startY) > tapSlopPx;
    }

    private void performHaptic(View view, int feedbackConstant) {
        if (appSettings.isHapticsEnabled()) {
            view.performHapticFeedback(feedbackConstant);
        }
    }
}
