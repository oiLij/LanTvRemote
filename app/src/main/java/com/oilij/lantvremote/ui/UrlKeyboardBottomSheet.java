package com.oilij.lantvremote.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.databinding.DialogUrlKeyboardBinding;
import com.oilij.lantvremote.discovery.TvDevice;
import com.oilij.lantvremote.proto.RemoteKeyCode;
import com.oilij.lantvremote.session.ConnectionState;
import com.oilij.lantvremote.session.ImeStateSnapshot;
import com.oilij.lantvremote.session.RemoteSessionListener;
import com.oilij.lantvremote.session.RemoteSessionManager;

/**
 * Live-synced bottom sheet for TV text/URL entry, 1-tap clipboard paste replace,
 * 1-tap clear, hold-to-repeat backspace, and enter/send.
 */
public class UrlKeyboardBottomSheet extends BottomSheetDialogFragment
        implements RemoteSessionListener {

    public static final String TAG = "UrlKeyboardBottomSheet";

    private DialogUrlKeyboardBinding binding;
    @Nullable
    private RemoteSessionManager sessionManager;
    @Nullable
    private RemoteKeyTouchListener backspaceTouchListener;
    @Nullable
    private AppSettings appSettings;

    private ImeStateSnapshot lastSnapshot = ImeStateSnapshot.EMPTY;
    private boolean isProgrammaticUpdate = false;

    public void setSessionManager(@Nullable RemoteSessionManager sessionManager) {
        this.sessionManager = sessionManager;
    }

    @Nullable
    @Override
    public View onCreateView(
            @NonNull LayoutInflater inflater,
            @Nullable ViewGroup container,
            @Nullable Bundle savedInstanceState
    ) {
        binding = DialogUrlKeyboardBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        appSettings = new AppSettings(requireContext());
        resolveSessionManagerIfNeeded();

        binding.etUrlText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                if (isProgrammaticUpdate) {
                    return;
                }
                if (sessionManager != null && lastSnapshot.hasLiveField) {
                    sessionManager.syncDesiredText(s != null ? s.toString() : "");
                }
            }
        });

        binding.btnPasteReplace.setOnClickListener(v -> {
            performHaptic(v);
            pasteReplaceFromClipboard();
        });

        binding.btnClearText.setOnClickListener(v -> {
            performHaptic(v);
            clearAllText();
        });

        if (sessionManager != null) {
            backspaceTouchListener = RemoteKeyTouchListener.attach(
                    binding.btnBackspace,
                    RemoteKeyCode.KEYCODE_DEL,
                    sessionManager,
                    appSettings
            );
        }

        binding.btnEnterSend.setOnClickListener(v -> {
            performHaptic(v);
            submitOrSendEnter();
        });

        binding.etUrlText.setOnEditorActionListener((textView, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitOrSendEnter();
                return true;
            }
            return false;
        });
    }

    @Override
    public void onStart() {
        super.onStart();
        if (getDialog() instanceof com.google.android.material.bottomsheet.BottomSheetDialog) {
            com.google.android.material.bottomsheet.BottomSheetDialog dialog =
                    (com.google.android.material.bottomsheet.BottomSheetDialog) getDialog();
            View sheet = dialog.findViewById(com.google.android.material.R.id.design_bottom_sheet);
            if (sheet != null) {
                com.google.android.material.bottomsheet.BottomSheetBehavior<View> behavior =
                        com.google.android.material.bottomsheet.BottomSheetBehavior.from(sheet);
                behavior.setSkipCollapsed(true);
                behavior.setState(com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED);
            }
        }
        resolveSessionManagerIfNeeded();
        if (sessionManager != null) {
            if (backspaceTouchListener == null && binding != null) {
                backspaceTouchListener = RemoteKeyTouchListener.attach(
                        binding.btnBackspace,
                        RemoteKeyCode.KEYCODE_DEL,
                        sessionManager,
                        appSettings != null ? appSettings : new AppSettings(requireContext())
                );
            }
            sessionManager.addListener(this);
            applySnapshot(sessionManager.getImeStateSnapshot(), true);
        } else {
            applySnapshot(ImeStateSnapshot.EMPTY, true);
        }
    }

    private void performHaptic(View view) {
        if (appSettings == null || appSettings.isHapticsEnabled()) {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        }
    }

    @Override
    public void onStop() {
        super.onStop();
        if (backspaceTouchListener != null) {
            backspaceTouchListener.releaseHold();
        }
        if (sessionManager != null) {
            sessionManager.removeListener(this);
        }
    }

    @Override
    public void onDestroyView() {
        if (backspaceTouchListener != null) {
            backspaceTouchListener.releaseHold();
            backspaceTouchListener = null;
        }
        super.onDestroyView();
        binding = null;
    }

    private void resolveSessionManagerIfNeeded() {
        if (sessionManager == null && getActivity() instanceof MainActivity) {
            sessionManager = ((MainActivity) getActivity()).getSessionManager();
        }
    }

    private void applySnapshot(ImeStateSnapshot snapshot, boolean isInitialOpen) {
        if (binding == null || !isAdded()) {
            return;
        }

        boolean wasLive = lastSnapshot.hasLiveField;
        String prevPackage = lastSnapshot.appPackage;
        String prevLabel = lastSnapshot.fieldLabel;
        lastSnapshot = snapshot;

        if (snapshot.hasLiveField) {
            binding.tvImeStatus.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.status_connected)
            );
            if (!snapshot.fieldLabel.isEmpty()) {
                binding.tvImeStatus.setText(
                        getString(R.string.ime_mode_live_label, snapshot.fieldLabel)
                );
            } else {
                binding.tvImeStatus.setText(R.string.ime_mode_live);
            }
        } else {
            binding.tvImeStatus.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.text_secondary)
            );
            binding.tvImeStatus.setText(R.string.ime_mode_direct);
        }

        boolean openedFreshField = (!wasLive && snapshot.hasLiveField)
                || (snapshot.hasLiveField
                && (!snapshot.appPackage.equals(prevPackage)
                || !snapshot.fieldLabel.equals(prevLabel)));

        boolean shouldUpdateEditText;
        if (isInitialOpen) {
            shouldUpdateEditText = snapshot.hasLiveField || !snapshot.text.isEmpty();
        } else {
            shouldUpdateEditText = snapshot.hasLiveField
                    && (!snapshot.editInFlight || openedFreshField);
        }

        if (shouldUpdateEditText) {
            Editable currentEditable = binding.etUrlText.getText();
            String currentText = currentEditable != null ? currentEditable.toString() : "";
            if (!TextUtils.equals(currentText, snapshot.text)) {
                isProgrammaticUpdate = true;
                binding.etUrlText.setText(snapshot.text);
                int len = snapshot.text.length();
                int selEnd = (snapshot.selectionEnd >= 0 && snapshot.selectionEnd <= len)
                        ? snapshot.selectionEnd
                        : len;
                int selStart = (snapshot.selectionStart >= 0 && snapshot.selectionStart <= selEnd)
                        ? snapshot.selectionStart
                        : selEnd;
                binding.etUrlText.setSelection(selStart, selEnd);
                isProgrammaticUpdate = false;
            }
        }
    }

    private void pasteReplaceFromClipboard() {
        Context context = getContext();
        if (context == null || binding == null) {
            return;
        }
        ClipboardManager clipboard =
                (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (clipboard == null || !clipboard.hasPrimaryClip()) {
            Toast.makeText(context, R.string.clipboard_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        ClipData clip = clipboard.getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            Toast.makeText(context, R.string.clipboard_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        CharSequence clipText = clip.getItemAt(0).coerceToText(context);
        if (TextUtils.isEmpty(clipText)) {
            Toast.makeText(context, R.string.clipboard_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        String pasted = clipText.toString();
        isProgrammaticUpdate = true;
        binding.etUrlText.setText(pasted);
        binding.etUrlText.setSelection(pasted.length());
        isProgrammaticUpdate = false;

        if (sessionManager != null) {
            sessionManager.replaceAllText(pasted);
        }
    }

    private void clearAllText() {
        if (binding == null) {
            return;
        }
        isProgrammaticUpdate = true;
        binding.etUrlText.setText("");
        isProgrammaticUpdate = false;

        if (sessionManager != null) {
            sessionManager.replaceAllText("");
        }
    }

    private void submitOrSendEnter() {
        if (binding == null) {
            return;
        }
        Editable editable = binding.etUrlText.getText();
        String text = editable != null ? editable.toString() : "";

        if (sessionManager != null) {
            if (!lastSnapshot.hasLiveField && !text.trim().isEmpty()) {
                sessionManager.replaceAllText(text.trim());
            }
            sessionManager.sendEnterKey();
        }
        dismiss();
    }

    @Override
    public void onStateChanged(
            ConnectionState state,
            @Nullable TvDevice device,
            @Nullable String detail
    ) {
        // Handled by MainActivity
    }

    @Override
    public void onPowerStateChanged(boolean poweredOn) {
    }

    @Override
    public void onVolumeChanged(int level, int max, boolean muted) {
    }

    @Override
    public void onForegroundAppChanged(String appPackage, String appLabel) {
    }

    @Override
    public void onImeStateChanged(ImeStateSnapshot snapshot) {
        applySnapshot(snapshot, false);
    }

    @Override
    public void onRemoteError(String message) {
    }

    @Override
    public void onImeShowRequested(ImeStateSnapshot snapshot) {
        applySnapshot(snapshot, false);
    }
}
