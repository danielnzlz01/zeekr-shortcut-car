/*
 * Zeekr Shortcut - https://github.com/dts88/zeekr-shortcut-car
 * Copyright (C) 2026 dts88
 * SPDX-License-Identifier: GPL-3.0-only
 * Additional terms under GPL-3.0 section 7 apply to dts88's code; see NOTICE.md.
 */

package com.kooo.evcam.settings;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.preference.Preference;
import androidx.preference.PreferenceFragmentCompat;
import androidx.preference.SwitchPreferenceCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.kooo.evcam.R;
import com.kooo.evcam.automation.AutoSunshade;
import com.kooo.evcam.automation.AutoSunshadeStore;
import com.kooo.evcam.automation.SolarTimes;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.ui.CamDialogs;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

/**
 * Settings -> Automation -> "Auto Sunshade (BT + Sunset)" rows:
 * enable switch, paired phone picker, GPS/manual coords, and instant Open/Close hardware tests.
 */
final class AutoSunshadeRows {

    static final String KEY_ENABLED = "pref_auto_sunshade_enabled";
    static final String KEY_PHONE = "pref_auto_sunshade_phone";
    static final String KEY_LOCATION = "pref_auto_sunshade_location";
    static final String KEY_SUNRISE_OFFSET = "pref_auto_sunshade_sunrise_offset";
    static final String KEY_SUNSET_OFFSET = "pref_auto_sunshade_sunset_offset";
    static final String KEY_TEST_OPEN = "pref_auto_sunshade_test_open";
    static final String KEY_TEST_CLOSE = "pref_auto_sunshade_test_close";

    private static final int[] OFFSET_OPTIONS_MIN = {
            -120, -90, -60, -45, -30, -15, 0, 15, 30, 45, 60, 90, 120
    };

    private final PreferenceFragmentCompat fragment;
    private final Handler main = new Handler(Looper.getMainLooper());

    AutoSunshadeRows(PreferenceFragmentCompat fragment) {
        this.fragment = fragment;
    }

    void bind() {
        Context context = fragment.getContext();
        SwitchPreferenceCompat toggle = fragment.findPreference(KEY_ENABLED);
        if (context == null || toggle == null) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        toggle.setChecked(store.enabled());
        toggle.setOnPreferenceChangeListener((pref, newValue) -> {
            boolean on = Boolean.TRUE.equals(newValue);
            store.setEnabled(on);
            AutoSunshade.settingsChanged(context);
            refresh();
            return true;
        });

        Preference phone = fragment.findPreference(KEY_PHONE);
        if (phone != null) {
            phone.setOnPreferenceClickListener(pref -> {
                showPhonePicker(context);
                return true;
            });
        }

        Preference location = fragment.findPreference(KEY_LOCATION);
        if (location != null) {
            location.setOnPreferenceClickListener(pref -> {
                showCoordsDialog(context);
                return true;
            });
        }

        Preference riseOffset = fragment.findPreference(KEY_SUNRISE_OFFSET);
        if (riseOffset != null) {
            riseOffset.setOnPreferenceClickListener(pref -> {
                showOffsetPicker(context, true);
                return true;
            });
        }

        Preference setOffset = fragment.findPreference(KEY_SUNSET_OFFSET);
        if (setOffset != null) {
            setOffset.setOnPreferenceClickListener(pref -> {
                showOffsetPicker(context, false);
                return true;
            });
        }

        Preference testOpen = fragment.findPreference(KEY_TEST_OPEN);
        if (testOpen != null) {
            testOpen.setOnPreferenceClickListener(pref -> {
                runTest(context, true);
                return true;
            });
        }

        Preference testClose = fragment.findPreference(KEY_TEST_CLOSE);
        if (testClose != null) {
            testClose.setOnPreferenceClickListener(pref -> {
                runTest(context, false);
                return true;
            });
        }

        refresh();
    }

    void refresh() {
        Context context = fragment.getContext();
        if (context == null) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        boolean enabled = store.enabled();

        SwitchPreferenceCompat toggle = fragment.findPreference(KEY_ENABLED);
        if (toggle != null) {
            toggle.setChecked(enabled);
            if (enabled) {
                SolarTimes.Evaluation solar = SolarTimes.evaluate(
                        System.currentTimeMillis(),
                        store.lat(),
                        store.lon(),
                        TimeZone.getDefault(),
                        store.sunriseOffsetMin(),
                        store.sunsetOffsetMin());
                TimeZone tz = TimeZone.getDefault();
                String rise = SolarTimes.formatTime(solar.todaySunriseMs, tz);
                String set = SolarTimes.formatTime(solar.todaySunsetMs, tz);
                String status = store.lastStatus();
                if (status != null && !status.isEmpty()) {
                    toggle.setSummary(context.getString(R.string.auto_sunshade_summary_on_status, rise, set, status));
                } else {
                    toggle.setSummary(context.getString(R.string.auto_sunshade_summary_on, rise, set));
                }
            } else {
                toggle.setSummary(R.string.auto_sunshade_summary_off);
            }
        }

        Preference phone = fragment.findPreference(KEY_PHONE);
        if (phone != null) {
            phone.setVisible(enabled);
            String mac = store.phoneMac();
            String name = store.phoneName();
            if (mac.isEmpty()) {
                phone.setSummary(R.string.auto_sunshade_phone_any);
            } else {
                phone.setSummary(name.isEmpty() ? mac : (name + " (" + mac + ")"));
            }
        }

        Preference location = fragment.findPreference(KEY_LOCATION);
        if (location != null) {
            location.setVisible(enabled);
            if (store.hasCoords()) {
                location.setSummary(AutoSunshade.describeCoords(store.lat(), store.lon()));
            } else {
                location.setSummary(R.string.auto_sunshade_location_none);
            }
        }

        Preference riseOffset = fragment.findPreference(KEY_SUNRISE_OFFSET);
        if (riseOffset != null) {
            riseOffset.setVisible(enabled);
            riseOffset.setSummary(formatOffset(store.sunriseOffsetMin()));
        }

        Preference setOffset = fragment.findPreference(KEY_SUNSET_OFFSET);
        if (setOffset != null) {
            setOffset.setVisible(enabled);
            setOffset.setSummary(formatOffset(store.sunsetOffsetMin()));
        }
    }

    private void showOffsetPicker(Context context, boolean isSunrise) {
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        int current = isSunrise ? store.sunriseOffsetMin() : store.sunsetOffsetMin();
        CharSequence[] items = new CharSequence[OFFSET_OPTIONS_MIN.length];
        int checked = 6; // 0 min
        int bestDist = Integer.MAX_VALUE;
        for (int i = 0; i < OFFSET_OPTIONS_MIN.length; i++) {
            int m = OFFSET_OPTIONS_MIN[i];
            items[i] = formatOffset(m);
            int dist = Math.abs(m - current);
            if (dist < bestDist) {
                bestDist = dist;
                checked = i;
            }
        }
        CamDialogs.show(new MaterialAlertDialogBuilder(context, R.style.Theme_Cam_MaterialAlertDialog)
                .setTitle(isSunrise ? R.string.auto_sunshade_sunrise_offset_title
                        : R.string.auto_sunshade_sunset_offset_title)
                .setSingleChoiceItems(items, checked, (dialog, which) -> {
                    int chosen = OFFSET_OPTIONS_MIN[which];
                    if (isSunrise) {
                        store.setOffsets(chosen, store.sunsetOffsetMin());
                    } else {
                        store.setOffsets(store.sunriseOffsetMin(), chosen);
                    }
                    AutoSunshade.settingsChanged(context);
                    refresh();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.action_cancel, null));
    }

    private static String formatOffset(int min) {
        if (min > 0) {
            return "+" + min + " min";
        }
        return min + " min";
    }

    private void showPhonePicker(Context context) {
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        List<String> labels = new ArrayList<>();
        List<String> macs = new ArrayList<>();
        List<String> names = new ArrayList<>();

        labels.add(context.getString(R.string.auto_sunshade_phone_any));
        macs.add("");
        names.add("");

        if (AutoSunshade.hasBluetoothConnect(context)) {
            BluetoothAdapter adapter = AutoSunshade.bluetoothAdapter(context);
            if (adapter != null) {
                Set<String> connected = AutoSunshade.connectedClassicMacs(adapter);
                try {
                    Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                    if (bonded != null) {
                        for (BluetoothDevice d : bonded) {
                            if (d.getType() == BluetoothDevice.DEVICE_TYPE_LE) {
                                continue;
                            }
                            String mac = d.getAddress();
                            if (mac == null || mac.isEmpty()) {
                                continue;
                            }
                            String name = d.getName();
                            if (name == null || name.trim().isEmpty()) {
                                name = mac;
                            }
                            boolean isConn = connected != null && connected.contains(mac);
                            String label = isConn
                                    ? context.getString(R.string.auto_sunshade_phone_item_connected, name, mac)
                                    : (name + " (" + mac + ")");
                            labels.add(label);
                            macs.add(mac);
                            names.add(name);
                        }
                    }
                } catch (SecurityException ignored) {
                    // Permission not granted
                }
            }
        }

        String currentMac = store.phoneMac();
        int checked = 0;
        for (int i = 1; i < macs.size(); i++) {
            if (macs.get(i).equalsIgnoreCase(currentMac)) {
                checked = i;
                break;
            }
        }

        CharSequence[] items = labels.toArray(new CharSequence[0]);
        CamDialogs.show(new MaterialAlertDialogBuilder(context, R.style.Theme_Cam_MaterialAlertDialog)
                .setTitle(R.string.auto_sunshade_phone_title)
                .setSingleChoiceItems(items, checked, (dialog, which) -> {
                    store.setPhone(macs.get(which), names.get(which));
                    AutoSunshade.settingsChanged(context);
                    refresh();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.action_cancel, null));
    }

    private void showCoordsDialog(Context context) {
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        EditText input = CamDialogs.input(context);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setHint("19.4326, -99.1332");
        if (store.hasCoords()) {
            input.setText(AutoSunshade.describeCoords(store.lat(), store.lon()));
        }

        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24f * context.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(CamDialogs.note(context, context.getString(R.string.auto_sunshade_location_hint)));
        box.addView(input);

        CamDialogs.show(new MaterialAlertDialogBuilder(context, R.style.Theme_Cam_MaterialAlertDialog)
                .setTitle(R.string.auto_sunshade_location_title)
                .setView(box)
                .setPositiveButton(R.string.action_save, (dialog, which) -> {
                    String raw = input.getText() == null ? "" : input.getText().toString().trim();
                    String[] parts = raw.split("[,\\s]+");
                    if (parts.length == 2) {
                        try {
                            double lat = Double.parseDouble(parts[0].trim());
                            double lon = Double.parseDouble(parts[1].trim());
                            if (SolarTimes.isValidCoordinate(lat, lon)) {
                                store.setCoords(lat, lon);
                                AutoSunshade.settingsChanged(context);
                                refresh();
                                return;
                            }
                        } catch (NumberFormatException ignored) {
                            // Fall through to toast
                        }
                    }
                    Toast.makeText(context, R.string.auto_sunshade_location_invalid, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(R.string.action_cancel, null));
    }

    private void runTest(Context context, boolean open) {
        Context app = context.getApplicationContext();
        Toast.makeText(context, open ? R.string.auto_sunshade_testing_open : R.string.auto_sunshade_testing_close,
                Toast.LENGTH_SHORT).show();
        CarMoves.runRemote(app, open ? "test_sunshade_open" : "test_sunshade_close", CarMoves.sunshade(open),
                (res, detail) -> main.post(() -> {
                    Context uiCtx = fragment.getContext();
                    Context textCtx = uiCtx != null ? uiCtx : app;
                    String msg = String.format(Locale.US, "%s: %s%s",
                            textCtx.getString(open ? R.string.smart_button_action_sunshade_open
                                    : R.string.smart_button_action_sunshade_close),
                            res.name(),
                            (detail == null || detail.isEmpty()) ? "" : (" (" + detail + ")"));
                    Toast.makeText(textCtx, msg, Toast.LENGTH_LONG).show();
                }));
    }
}
