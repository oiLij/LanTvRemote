package com.oilij.lantvremote.ui;

import android.app.Dialog;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.inputmethod.EditorInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.databinding.DialogAppShortcutEditorBinding;

/**
 * Material 3 dialog for adding, editing, deleting, or resetting customizable TV app shortcuts.
 */
public class AppShortcutEditorDialog extends DialogFragment {

    public interface Listener {
        void onShortcutsChanged(@Nullable String feedbackMessage);
    }

    public static final String TAG = "AppShortcutEditorDialog";
    private static final String ARG_ID = "arg_id";
    private static final String ARG_LABEL = "arg_label";
    private static final String ARG_URI = "arg_uri";

    private DialogAppShortcutEditorBinding binding;
    private AppShortcutStore shortcutStore;
    private AppSettings appSettings;
    @Nullable
    private Listener listener;

    @Nullable
    private String editingId;

    public static AppShortcutEditorDialog newInstanceForAdd() {
        return new AppShortcutEditorDialog();
    }

    public static AppShortcutEditorDialog newInstanceForEdit(@NonNull AppShortcut shortcut) {
        AppShortcutEditorDialog dialog = new AppShortcutEditorDialog();
        Bundle args = new Bundle();
        args.putString(ARG_ID, shortcut.getId());
        args.putString(ARG_LABEL, shortcut.getLabel());
        args.putString(ARG_URI, shortcut.getUri());
        dialog.setArguments(args);
        return dialog;
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        shortcutStore = new AppShortcutStore(requireContext());
        appSettings = new AppSettings(requireContext());
        resolveListenerIfNeeded();

        binding = DialogAppShortcutEditorBinding.inflate(LayoutInflater.from(requireContext()));
        setupViews();

        return new MaterialAlertDialogBuilder(requireContext())
                .setView(binding.getRoot())
                .create();
    }

    private void setupViews() {
        Bundle args = getArguments();
        String initialLabel = "";
        String initialUri = "";
        if (args != null) {
            editingId = args.getString(ARG_ID, null);
            initialLabel = args.getString(ARG_LABEL, "");
            initialUri = args.getString(ARG_URI, "");
        }

        boolean isEditMode = editingId != null && !editingId.isEmpty();
        binding.tvShortcutEditorTitle.setText(
                isEditMode ? R.string.shortcut_editor_title_edit : R.string.shortcut_editor_title_add
        );
        binding.etShortcutLabel.setText(initialLabel);
        binding.etShortcutUri.setText(initialUri);

        if (isEditMode) {
            binding.btnShortcutSecondaryAction.setText(R.string.shortcut_editor_delete);
            binding.btnShortcutSecondaryAction.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.power_accent)
            );
            binding.btnShortcutSecondaryAction.setOnClickListener(v -> {
                performHaptic(v);
                shortcutStore.deleteShortcut(editingId);
                notifyChanged(getString(R.string.feedback_shortcut_deleted,
                        binding.etShortcutLabel.getText() != null
                                ? binding.etShortcutLabel.getText().toString().trim()
                                : ""));
                dismiss();
            });
        } else {
            binding.btnShortcutSecondaryAction.setText(R.string.shortcut_editor_reset);
            binding.btnShortcutSecondaryAction.setTextColor(
                    ContextCompat.getColor(requireContext(), R.color.text_secondary)
            );
            binding.btnShortcutSecondaryAction.setOnClickListener(v -> {
                performHaptic(v);
                shortcutStore.resetToDefaults();
                notifyChanged(getString(R.string.feedback_shortcuts_reset));
                dismiss();
            });
        }

        binding.etShortcutLabel.addTextChangedListener(new SimpleClearErrorWatcher(() -> {
            if (binding != null) {
                binding.inputLayoutShortcutLabel.setError(null);
            }
        }));
        binding.etShortcutUri.addTextChangedListener(new SimpleClearErrorWatcher(() -> {
            if (binding != null) {
                binding.inputLayoutShortcutUri.setError(null);
            }
        }));

        binding.etShortcutUri.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                saveShortcut();
                return true;
            }
            return false;
        });

        binding.btnShortcutCancel.setOnClickListener(v -> {
            performHaptic(v);
            dismiss();
        });

        binding.btnShortcutSave.setOnClickListener(v -> {
            performHaptic(v);
            saveShortcut();
        });
    }

    private void saveShortcut() {
        if (binding == null) {
            return;
        }
        Editable labelEditable = binding.etShortcutLabel.getText();
        Editable uriEditable = binding.etShortcutUri.getText();
        String label = labelEditable != null ? labelEditable.toString().trim() : "";
        String uri = uriEditable != null ? uriEditable.toString().trim() : "";

        boolean hasError = false;
        if (label.isEmpty()) {
            binding.inputLayoutShortcutLabel.setError(getString(R.string.shortcut_editor_error_label));
            hasError = true;
        }
        if (uri.isEmpty()) {
            binding.inputLayoutShortcutUri.setError(getString(R.string.shortcut_editor_error_uri));
            hasError = true;
        }
        if (hasError) {
            return;
        }

        if (editingId != null && !editingId.isEmpty()) {
            shortcutStore.addOrUpdateShortcut(new AppShortcut(editingId, label, uri));
        } else {
            shortcutStore.addShortcut(label, uri);
        }
        notifyChanged(null);
        dismiss();
    }

    private void notifyChanged(@Nullable String feedbackMessage) {
        resolveListenerIfNeeded();
        if (listener != null) {
            listener.onShortcutsChanged(feedbackMessage);
        }
    }

    private void resolveListenerIfNeeded() {
        if (listener == null && getActivity() instanceof Listener) {
            listener = (Listener) getActivity();
        }
    }

    private void performHaptic(android.view.View view) {
        if (appSettings != null && appSettings.isHapticsEnabled()) {
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        }
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }

    private static final class SimpleClearErrorWatcher implements TextWatcher {
        private final Runnable onChanged;

        SimpleClearErrorWatcher(Runnable onChanged) {
            this.onChanged = onChanged;
        }

        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
            onChanged.run();
        }

        @Override
        public void afterTextChanged(Editable s) {
        }
    }
}
