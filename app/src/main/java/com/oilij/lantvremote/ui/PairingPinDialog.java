package com.oilij.lantvremote.ui;

import android.app.Dialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputFilter;
import android.text.Spanned;
import android.text.TextWatcher;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.EditorInfo;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.crypto.PairingCrypto;
import com.oilij.lantvremote.databinding.DialogPairingPinBinding;

import java.util.Locale;

/**
 * Material 3 dialog for entering the 6-character hexadecimal pairing PIN shown on the TV.
 */
public class PairingPinDialog extends DialogFragment {

    public interface Listener {
        void onPinSubmitted(String hexPin);

        void onPairingCancelled();
    }

    public static final String TAG = "PairingPinDialog";
    private static final String ARG_IP = "arg_ip";
    private static final String ARG_TV_NAME = "arg_tv_name";

    private DialogPairingPinBinding binding;
    private AppSettings appSettings;
    @Nullable
    private Listener listener;
    private boolean pinPromptReady = false;
    private boolean dismissedBySuccess = false;
    private String targetIp = "";
    private String targetName = "";

    public static PairingPinDialog newInstance(String ip, @Nullable String tvName) {
        PairingPinDialog dialog = new PairingPinDialog();
        Bundle args = new Bundle();
        args.putString(ARG_IP, ip);
        args.putString(ARG_TV_NAME, tvName != null ? tvName : ip);
        dialog.setArguments(args);
        return dialog;
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    @NonNull
    @Override
    public Dialog onCreateDialog(@Nullable Bundle savedInstanceState) {
        Bundle args = getArguments();
        if (args != null) {
            targetIp = args.getString(ARG_IP, "");
            targetName = args.getString(ARG_TV_NAME, targetIp);
        }

        appSettings = new AppSettings(requireContext());
        binding = DialogPairingPinBinding.inflate(LayoutInflater.from(requireContext()));
        setupViews();

        return new MaterialAlertDialogBuilder(requireContext())
                .setView(binding.getRoot())
                .create();
    }

    private void setupViews() {
        updateHeaderText(targetName);
        binding.layoutPinConnecting.setVisibility(View.VISIBLE);
        binding.tvPinStatus.setText(getString(R.string.pin_dialog_connecting, targetName));
        binding.btnPinPair.setEnabled(false);

        binding.etPinCode.setFilters(new InputFilter[]{
                new InputFilter.AllCaps(),
                new InputFilter.LengthFilter(6),
                new HexInputFilter()
        });

        binding.etPinCode.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (binding != null) {
                    binding.inputLayoutPin.setError(null);
                    if (pinPromptReady) {
                        binding.btnPinPair.setEnabled(s != null && s.length() == 6);
                    }
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        binding.etPinCode.setOnEditorActionListener((textView, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitPin();
                return true;
            }
            return false;
        });

        binding.btnPinPair.setOnClickListener(v -> {
            if (appSettings == null || appSettings.isHapticsEnabled()) {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            }
            submitPin();
        });

        binding.btnPinCancel.setOnClickListener(v -> {
            if (appSettings == null || appSettings.isHapticsEnabled()) {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            }
            dismiss();
        });
    }

    public void onPinPromptReady(String resolvedTvName) {
        if (resolvedTvName != null && !resolvedTvName.trim().isEmpty()) {
            targetName = resolvedTvName.trim();
        }
        pinPromptReady = true;
        if (binding == null) {
            return;
        }
        updateHeaderText(targetName);
        binding.layoutPinConnecting.setVisibility(View.GONE);
        Editable current = binding.etPinCode.getText();
        binding.btnPinPair.setEnabled(current != null && current.length() == 6);
        binding.etPinCode.requestFocus();
    }

    public void showPinError(String message) {
        if (binding == null) {
            return;
        }
        binding.layoutPinConnecting.setVisibility(View.GONE);
        binding.inputLayoutPin.setError(message);
        if (pinPromptReady) {
            Editable current = binding.etPinCode.getText();
            binding.btnPinPair.setEnabled(current != null && current.length() == 6);
        }
    }

    public void showFatalError(String message) {
        pinPromptReady = false;
        if (binding == null) {
            return;
        }
        binding.layoutPinConnecting.setVisibility(View.GONE);
        binding.inputLayoutPin.setError(message);
        binding.btnPinPair.setEnabled(false);
    }

    public void markSucceededAndDismiss() {
        dismissedBySuccess = true;
        if (isAdded()) {
            dismissAllowingStateLoss();
        }
    }

    private void updateHeaderText(String name) {
        if (binding == null) {
            return;
        }
        String display = (targetIp != null && !targetIp.isEmpty() && !name.contains(targetIp))
                ? name + " (" + targetIp + ")"
                : name;
        binding.tvPinTargetTv.setText(display);
    }

    private void submitPin() {
        if (binding == null || !pinPromptReady) {
            return;
        }
        Editable editable = binding.etPinCode.getText();
        String pin = PairingCrypto.normalizeHexPin(editable != null ? editable.toString() : "");
        if (!PairingCrypto.isValidSixCharHexPin(pin)) {
            binding.inputLayoutPin.setError(getString(R.string.pin_error_length));
            return;
        }
        binding.inputLayoutPin.setError(null);
        binding.layoutPinConnecting.setVisibility(View.VISIBLE);
        binding.tvPinStatus.setText(R.string.pin_dialog_verifying);
        binding.btnPinPair.setEnabled(false);
        if (listener != null) {
            listener.onPinSubmitted(pin);
        }
    }

    @Override
    public void onDismiss(@NonNull DialogInterface dialog) {
        super.onDismiss(dialog);
        if (!dismissedBySuccess && getActivity() != null && !getActivity().isChangingConfigurations()) {
            if (listener != null) {
                listener.onPairingCancelled();
            }
        }
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }

    private static final class HexInputFilter implements InputFilter {
        @Override
        public CharSequence filter(
                CharSequence source,
                int start,
                int end,
                Spanned dest,
                int dstart,
                int dend
        ) {
            StringBuilder filtered = new StringBuilder(end - start);
            for (int i = start; i < end; i++) {
                char ch = source.charAt(i);
                if (Character.digit(ch, 16) != -1) {
                    filtered.append(Character.toUpperCase(ch));
                }
            }
            if (filtered.length() == (end - start) && source.toString().equals(source.toString().toUpperCase(Locale.ROOT))) {
                return null;
            }
            return filtered.toString();
        }
    }
}
