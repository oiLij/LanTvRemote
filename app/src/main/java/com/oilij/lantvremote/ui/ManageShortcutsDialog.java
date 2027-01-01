package com.oilij.lantvremote.ui;

import android.app.Dialog;
import android.os.Bundle;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.databinding.DialogManageShortcutsBinding;
import com.oilij.lantvremote.databinding.ItemAppShortcutBinding;

import java.util.List;

/**
 * Material 3 dialog for listing, editing, deleting, adding, and resetting TV app shortcuts.
 */
public class ManageShortcutsDialog extends DialogFragment {

    public interface Listener {
        void onShortcutsChanged(@Nullable String feedbackMessage);

        void onEditShortcutRequested(@Nullable AppShortcut shortcut);
    }

    public static final String TAG = "ManageShortcutsDialog";

    private DialogManageShortcutsBinding binding;
    private AppShortcutStore shortcutStore;
    private AppSettings appSettings;
    @Nullable
    private Listener listener;

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        shortcutStore = new AppShortcutStore(requireContext());
        appSettings = new AppSettings(requireContext());
        resolveListenerIfNeeded();

        binding = DialogManageShortcutsBinding.inflate(LayoutInflater.from(requireContext()));
        setupViews();

        return new MaterialAlertDialogBuilder(requireContext())
                .setView(binding.getRoot())
                .create();
    }

    private void setupViews() {
        binding.btnAddNewShortcut.setOnClickListener(v -> {
            performHaptic(v);
            resolveListenerIfNeeded();
            if (listener != null) {
                listener.onEditShortcutRequested(null);
            }
        });

        binding.btnResetShortcutDefaults.setOnClickListener(v -> {
            performHaptic(v);
            shortcutStore.resetToDefaults();
            refreshList();
            resolveListenerIfNeeded();
            if (listener != null) {
                listener.onShortcutsChanged(getString(R.string.feedback_shortcuts_reset));
            }
        });

        binding.btnManageShortcutsDone.setOnClickListener(v -> {
            performHaptic(v);
            dismiss();
        });

        refreshList();
    }

    public void refreshList() {
        if (binding == null || !isAdded()) {
            return;
        }
        List<AppShortcut> shortcuts = shortcutStore.getShortcuts();
        binding.containerShortcutsList.removeAllViews();

        if (shortcuts.isEmpty()) {
            binding.tvShortcutsEmpty.setVisibility(View.VISIBLE);
            return;
        }

        binding.tvShortcutsEmpty.setVisibility(View.GONE);
        LayoutInflater inflater = LayoutInflater.from(requireContext());
        for (AppShortcut shortcut : shortcuts) {
            ItemAppShortcutBinding item = ItemAppShortcutBinding.inflate(
                    inflater,
                    binding.containerShortcutsList,
                    false
            );
            item.tvShortcutItemLabel.setText(shortcut.getLabel());
            item.tvShortcutItemUri.setText(shortcut.getUri());

            item.cardShortcutItem.setOnClickListener(v -> {
                performHaptic(v);
                resolveListenerIfNeeded();
                if (listener != null) {
                    listener.onEditShortcutRequested(shortcut);
                }
            });

            item.btnDeleteShortcutItem.setOnClickListener(v -> {
                performHaptic(v);
                shortcutStore.deleteShortcut(shortcut.getId());
                refreshList();
                resolveListenerIfNeeded();
                if (listener != null) {
                    listener.onShortcutsChanged(
                            getString(R.string.feedback_shortcut_deleted, shortcut.getLabel())
                    );
                }
            });

            binding.containerShortcutsList.addView(item.getRoot());
        }
    }

    private void resolveListenerIfNeeded() {
        if (listener == null && getActivity() instanceof Listener) {
            listener = (Listener) getActivity();
        }
    }

    private void performHaptic(View view) {
        if (appSettings != null && appSettings.isHapticsEnabled()) {
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        }
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }
}
