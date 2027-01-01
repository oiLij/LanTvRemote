package com.oilij.lantvremote.ui;

import android.os.Bundle;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatDelegate;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.oilij.lantvremote.BuildConfig;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.databinding.DialogSettingsBinding;

/**
 * Material 3 settings sheet for hardware volume key routing, haptics, keep-screen-on,
 * theme selection, app shortcut management, and app version display.
 */
public class SettingsBottomSheet extends BottomSheetDialogFragment {

    public interface Listener {
        void onKeepScreenOnChanged(boolean keepScreenOn);

        void onManageShortcutsRequested();
    }

    public static final String TAG = "SettingsBottomSheet";

    private DialogSettingsBinding binding;
    private AppSettings appSettings;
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
        binding = DialogSettingsBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        appSettings = new AppSettings(requireContext());
        resolveListenerIfNeeded();

        binding.switchHardwareVolume.setChecked(appSettings.isHardwareVolumeEnabled());
        binding.switchHaptics.setChecked(appSettings.isHapticsEnabled());
        binding.switchKeepScreenOn.setChecked(appSettings.isKeepScreenOn());

        int themeMode = appSettings.getThemeMode();
        if (themeMode == AppCompatDelegate.MODE_NIGHT_YES) {
            binding.toggleThemeMode.check(R.id.btnThemeDark);
        } else if (themeMode == AppCompatDelegate.MODE_NIGHT_NO) {
            binding.toggleThemeMode.check(R.id.btnThemeLight);
        } else {
            binding.toggleThemeMode.check(R.id.btnThemeSystem);
        }

        binding.tvVersionFooter.setText(
                getString(R.string.settings_version_format, BuildConfig.VERSION_NAME)
        );

        binding.rowSettingHardwareVolume.setOnClickListener(v -> binding.switchHardwareVolume.toggle());
        binding.rowSettingHaptics.setOnClickListener(v -> binding.switchHaptics.toggle());
        binding.rowSettingKeepScreenOn.setOnClickListener(v -> binding.switchKeepScreenOn.toggle());

        binding.switchHardwareVolume.setOnCheckedChangeListener((buttonView, isChecked) -> {
            appSettings.setHardwareVolumeEnabled(isChecked);
            performHapticIfEnabled(buttonView);
        });

        binding.switchHaptics.setOnCheckedChangeListener((buttonView, isChecked) -> {
            appSettings.setHapticsEnabled(isChecked);
            if (isChecked) {
                buttonView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            }
        });

        binding.switchKeepScreenOn.setOnCheckedChangeListener((buttonView, isChecked) -> {
            appSettings.setKeepScreenOn(isChecked);
            performHapticIfEnabled(buttonView);
            resolveListenerIfNeeded();
            if (listener != null) {
                listener.onKeepScreenOnChanged(isChecked);
            }
        });

        binding.toggleThemeMode.addOnButtonCheckedListener((group, checkedId, isChecked) -> {
            if (!isChecked) {
                return;
            }
            performHapticIfEnabled(group);
            int selectedMode;
            if (checkedId == R.id.btnThemeDark) {
                selectedMode = AppCompatDelegate.MODE_NIGHT_YES;
            } else if (checkedId == R.id.btnThemeLight) {
                selectedMode = AppCompatDelegate.MODE_NIGHT_NO;
            } else {
                selectedMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM;
            }
            if (appSettings.getThemeMode() != selectedMode) {
                appSettings.setThemeMode(selectedMode);
                AppCompatDelegate.setDefaultNightMode(selectedMode);
            }
        });

        binding.btnManageShortcuts.setOnClickListener(v -> {
            performHapticIfEnabled(v);
            resolveListenerIfNeeded();
            dismiss();
            if (listener != null) {
                listener.onManageShortcutsRequested();
            }
        });
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        binding = null;
    }

    private void resolveListenerIfNeeded() {
        if (listener == null && getActivity() instanceof Listener) {
            listener = (Listener) getActivity();
        }
    }

    private void performHapticIfEnabled(View view) {
        if (appSettings != null && appSettings.isHapticsEnabled()) {
            view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
        }
    }
}
