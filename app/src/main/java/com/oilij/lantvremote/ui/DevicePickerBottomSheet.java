package com.oilij.lantvremote.ui;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.HapticFeedbackConstants;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.PopupMenu;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.material.bottomsheet.BottomSheetDialogFragment;
import com.oilij.lantvremote.R;
import com.oilij.lantvremote.databinding.DialogDevicePickerBinding;
import com.oilij.lantvremote.databinding.ItemTvDeviceBinding;
import com.oilij.lantvremote.discovery.TvDevice;
import com.oilij.lantvremote.discovery.TvDiscoveryManager;
import com.oilij.lantvremote.discovery.TvStore;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Material 3 bottom sheet for selecting a saved TV, scanning nearby hotspot/LAN TVs,
 * or entering a TV IP address manually.
 */
public class DevicePickerBottomSheet extends BottomSheetDialogFragment
        implements TvDiscoveryManager.DiscoveryListener {

    public interface Listener {
        void onSavedDeviceSelected(TvDevice device);

        void onPairDeviceRequested(String ip, @Nullable String name);

        void onManualIpEntered(String ip);

        void onDeviceForgotten(TvDevice device);
    }

    public static final String TAG = "DevicePickerBottomSheet";

    private static final Pattern IPV4_PATTERN = Pattern.compile(
            "^((25[0-5]|2[0-4]\\d|[01]?\\d\\d?)\\.){3}(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)$"
    );

    private DialogDevicePickerBinding binding;
    private TvStore tvStore;
    private TvDiscoveryManager discoveryManager;
    private AppSettings appSettings;
    @Nullable
    private Listener listener;

    private final Map<String, TvDevice> discoveredByIp = new LinkedHashMap<>();
    private final Set<String> onlineIps = new HashSet<>();
    private boolean scanning = false;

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
        binding = DialogDevicePickerBinding.inflate(inflater, container, false);
        return binding.getRoot();
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        tvStore = new TvStore(requireContext());
        discoveryManager = new TvDiscoveryManager(requireContext(), tvStore);
        appSettings = new AppSettings(requireContext());

        binding.btnRescan.setOnClickListener(v -> {
            performHaptic(v, HapticFeedbackConstants.VIRTUAL_KEY);
            startNearbyScan();
        });

        binding.btnManualConnect.setOnClickListener(v -> {
            performHaptic(v, HapticFeedbackConstants.VIRTUAL_KEY);
            submitManualIp();
        });

        binding.etManualIp.setOnEditorActionListener((textView, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitManualIp();
                return true;
            }
            return false;
        });

        binding.etManualIp.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (binding != null) {
                    binding.inputLayoutManualIp.setError(null);
                }
            }

            @Override
            public void afterTextChanged(Editable s) {
            }
        });

        renderLists();
    }

    @Override
    public void onStart() {
        super.onStart();
        startNearbyScan();
    }

    @Override
    public void onStop() {
        super.onStop();
        if (discoveryManager != null) {
            discoveryManager.stopDiscovery();
        }
        scanning = false;
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        if (discoveryManager != null) {
            discoveryManager.stopDiscovery();
        }
        binding = null;
    }

    private void startNearbyScan() {
        if (discoveryManager == null || binding == null) {
            return;
        }
        discoveredByIp.clear();
        onlineIps.clear();
        scanning = true;
        renderLists();
        discoveryManager.startDiscovery(this);
    }

    @Override
    public void onDeviceFound(TvDevice device) {
        if (binding == null || !isAdded()) {
            return;
        }
        onlineIps.add(device.getIp());
        discoveredByIp.put(device.getIp(), device);
        renderLists();
    }

    @Override
    public void onScanFinished() {
        if (binding == null || !isAdded()) {
            return;
        }
        scanning = false;
        renderLists();
    }

    private void renderLists() {
        if (binding == null || !isAdded()) {
            return;
        }

        LayoutInflater inflater = LayoutInflater.from(requireContext());
        List<TvDevice> savedDevices = tvStore.getSavedDevices();
        Set<String> savedIps = new HashSet<>();

        binding.containerSavedDevices.removeAllViews();
        if (savedDevices.isEmpty()) {
            binding.tvSavedEmpty.setVisibility(View.VISIBLE);
        } else {
            binding.tvSavedEmpty.setVisibility(View.GONE);
            for (TvDevice saved : savedDevices) {
                savedIps.add(saved.getIp());
                ItemTvDeviceBinding item = ItemTvDeviceBinding.inflate(
                        inflater,
                        binding.containerSavedDevices,
                        false
                );
                item.tvDeviceName.setText(saved.getName());
                item.tvDeviceIp.setText(saved.getIp() + ":" + saved.getPort());
                item.tvPairedBadge.setVisibility(saved.isPaired() ? View.VISIBLE : View.GONE);
                item.tvOnlineBadge.setVisibility(
                        onlineIps.contains(saved.getIp()) ? View.VISIBLE : View.GONE
                );
                item.btnDeviceOptions.setVisibility(View.VISIBLE);

                item.cardDeviceItem.setOnClickListener(v -> {
                    performHaptic(v, HapticFeedbackConstants.VIRTUAL_KEY);
                    if (listener != null) {
                        listener.onSavedDeviceSelected(saved);
                    }
                    dismiss();
                });

                View.OnClickListener menuTrigger = v -> showSavedDeviceMenu(v, saved);
                item.btnDeviceOptions.setOnClickListener(menuTrigger);
                item.cardDeviceItem.setOnLongClickListener(v -> {
                    performHaptic(v, HapticFeedbackConstants.LONG_PRESS);
                    showSavedDeviceMenu(item.btnDeviceOptions, saved);
                    return true;
                });

                binding.containerSavedDevices.addView(item.getRoot());
            }
        }

        // Nearby devices: auto-hide any device already shown by IP in Saved list
        List<TvDevice> nearbyList = new ArrayList<>();
        for (TvDevice found : discoveredByIp.values()) {
            if (!savedIps.contains(found.getIp())) {
                nearbyList.add(found);
            }
        }

        binding.progressNearbyScan.setVisibility(scanning ? View.VISIBLE : View.GONE);
        binding.btnRescan.setEnabled(!scanning);

        binding.containerNearbyDevices.removeAllViews();
        if (nearbyList.isEmpty()) {
            binding.tvNearbyEmpty.setVisibility(View.VISIBLE);
            binding.tvNearbyEmpty.setText(
                    scanning ? R.string.picker_nearby_scanning : R.string.picker_nearby_empty
            );
        } else {
            binding.tvNearbyEmpty.setVisibility(View.GONE);
            for (TvDevice nearby : nearbyList) {
                ItemTvDeviceBinding item = ItemTvDeviceBinding.inflate(
                        inflater,
                        binding.containerNearbyDevices,
                        false
                );
                item.tvDeviceName.setText(nearby.getName());
                item.tvDeviceIp.setText(nearby.getIp() + ":" + nearby.getPort());
                item.tvPairedBadge.setVisibility(View.GONE);
                item.tvOnlineBadge.setVisibility(View.VISIBLE);
                item.btnDeviceOptions.setVisibility(View.GONE);

                item.cardDeviceItem.setOnClickListener(v -> {
                    performHaptic(v, HapticFeedbackConstants.VIRTUAL_KEY);
                    if (listener != null) {
                        listener.onPairDeviceRequested(nearby.getIp(), nearby.getName());
                    }
                    dismiss();
                });

                binding.containerNearbyDevices.addView(item.getRoot());
            }
        }
    }

    private void performHaptic(View view, int feedbackConstant) {
        if (appSettings == null || appSettings.isHapticsEnabled()) {
            view.performHapticFeedback(feedbackConstant);
        }
    }

    private void showSavedDeviceMenu(View anchor, TvDevice device) {
        PopupMenu menu = new PopupMenu(requireContext(), anchor);
        menu.getMenu().add(0, 1, 0, R.string.picker_action_verify);
        menu.getMenu().add(0, 2, 1, R.string.picker_action_repair);
        menu.getMenu().add(0, 3, 2, R.string.picker_action_forget);
        menu.setOnMenuItemClickListener(menuItem -> {
            int itemId = menuItem.getItemId();
            if (itemId == 1) {
                if (listener != null) {
                    listener.onSavedDeviceSelected(device);
                }
                dismiss();
                return true;
            } else if (itemId == 2) {
                if (listener != null) {
                    listener.onPairDeviceRequested(device.getIp(), device.getName());
                }
                dismiss();
                return true;
            } else if (itemId == 3) {
                tvStore.removeDevice(device.getId());
                if (listener != null) {
                    listener.onDeviceForgotten(device);
                }
                renderLists();
                return true;
            }
            return false;
        });
        menu.show();
    }

    private void submitManualIp() {
        if (binding == null) {
            return;
        }
        Editable editable = binding.etManualIp.getText();
        String ip = editable != null ? editable.toString().trim() : "";
        if (!IPV4_PATTERN.matcher(ip).matches()) {
            binding.inputLayoutManualIp.setError(getString(R.string.picker_manual_ip_invalid));
            return;
        }
        binding.inputLayoutManualIp.setError(null);
        if (listener != null) {
            listener.onManualIpEntered(ip);
        }
        dismiss();
    }
}
