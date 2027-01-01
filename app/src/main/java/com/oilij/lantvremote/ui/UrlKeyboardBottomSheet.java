package com.oilij.lantvremote.ui;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.databinding.DialogUrlKeyboardBinding;

/**
 * Bottom sheet shell for TV text/URL entry, 1-tap clipboard paste, clear, backspace, and send.
 */
public class UrlKeyboardBottomSheet extends BottomSheetDialogFragment {

    public interface Listener {
        void onTextSubmitted(String text);

        void onBackspaceRequested();
    }

    public static final String TAG = "UrlKeyboardBottomSheet";

    private DialogUrlKeyboardBinding binding;
    @Nullable
    private Listener listener;

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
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

        binding.btnPasteReplace.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            pasteReplaceFromClipboard();
        });

        binding.btnClearText.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            binding.etUrlText.setText("");
        });

        binding.btnBackspace.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            handleBackspace();
        });

        binding.btnEnterSend.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            submitText();
        });

        binding.etUrlText.setOnEditorActionListener((textView, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                submitText();
                return true;
            }
            return false;
        });
    }

    private void pasteReplaceFromClipboard() {
        Context context = getContext();
        if (context == null) {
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
        binding.etUrlText.setText(pasted);
        binding.etUrlText.setSelection(pasted.length());
    }

    private void handleBackspace() {
        Editable editable = binding.etUrlText.getText();
        if (editable != null && editable.length() > 0) {
            int start = Math.max(binding.etUrlText.getSelectionStart(), 0);
            int end = Math.max(binding.etUrlText.getSelectionEnd(), 0);
            if (start != end) {
                editable.delete(Math.min(start, end), Math.max(start, end));
            } else if (start > 0) {
                editable.delete(start - 1, start);
            }
        } else if (listener != null) {
            listener.onBackspaceRequested();
        }
    }

    private void submitText() {
        Editable editable = binding.etUrlText.getText();
        String text = editable != null ? editable.toString().trim() : "";
        if (TextUtils.isEmpty(text)) {
            Context context = getContext();
            if (context != null) {
                Toast.makeText(context, R.string.feedback_text_empty, Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (listener != null) {
            listener.onTextSubmitted(text);
        }
        dismiss();
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }
}
