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

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.kooo.evcam.R;
import com.kooo.evcam.automation.AutoSunshade;
import com.kooo.evcam.automation.AutoSunshadeStore;
import com.kooo.evcam.automation.CarConfigStore;
import com.kooo.evcam.automation.SolarTimes;
import com.kooo.evcam.button.CarMoves;
import com.kooo.evcam.ui.CamDialogs;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

/**
 * Settings -> Automation -> "Auto Sunshade (BT + Sunset)" & "OpenZeekr Synced Settings" rows:
 * OpenZeekr on the phone is the single source of truth for Auto Sunshade toggle/offsets,
 * Smart Ready-to-Drive, Sentry Deterrence, and Offline Valet Guard; these rows show live
 * read-only confirmation on the head unit alongside local BT phone picker and hardware tests.
 */
final class AutoSunshadeRows {

    static final String KEY_ENABLED = "pref_auto_sunshade_enabled";
    static final String KEY_PHONE = "pref_auto_sunshade_phone";
    static final String KEY_LOCATION = "pref_auto_sunshade_location";
    static final String KEY_SUNRISE_OFFSET = "pref_auto_sunshade_sunrise_offset";
    static final String KEY_SUNSET_OFFSET = "pref_auto_sunshade_sunset_offset";
    static final String KEY_TEST_OPEN = "pref_auto_sunshade_test_open";
    static final String KEY_TEST_CLOSE = "pref_auto_sunshade_test_close";

    static final String KEY_OZ_STATUS = "pref_oz_sync_status";
    static final String KEY_OZ_RTD = "pref_oz_sync_rtd";
    static final String KEY_OZ_DETER = "pref_oz_sync_deter";
    static final String KEY_OZ_VALET = "pref_oz_sync_valet";

    private final PreferenceFragmentCompat fragment;
    private final Handler main = new Handler(Looper.getMainLooper());

    AutoSunshadeRows(PreferenceFragmentCompat fragment) {
        this.fragment = fragment;
    }

    void bind() {
        Context context = fragment.getContext();
        Preference enabledRow = fragment.findPreference(KEY_ENABLED);
        if (context == null || enabledRow == null) {
            return;
        }
        Preference.OnPreferenceClickListener managedHint = pref -> {
            Toast.makeText(context, R.string.oz_sync_managed_by_phone, Toast.LENGTH_SHORT).show();
            return true;
        };

        enabledRow.setOnPreferenceClickListener(managedHint);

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
                if (AutoSunshade.refreshGpsNow(context)) {
                    refresh();
                    Toast.makeText(context, R.string.auto_sunshade_location_refreshed, Toast.LENGTH_SHORT).show();
                } else {
                    showCoordsDialog(context);
                }
                return true;
            });
        }

        Preference riseOffset = fragment.findPreference(KEY_SUNRISE_OFFSET);
        if (riseOffset != null) {
            riseOffset.setOnPreferenceClickListener(managedHint);
        }

        Preference setOffset = fragment.findPreference(KEY_SUNSET_OFFSET);
        if (setOffset != null) {
            setOffset.setOnPreferenceClickListener(managedHint);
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

        for (String key : new String[]{KEY_OZ_STATUS, KEY_OZ_RTD, KEY_OZ_DETER, KEY_OZ_VALET}) {
            Preference p = fragment.findPreference(key);
            if (p != null) {
                p.setOnPreferenceClickListener(managedHint);
            }
        }

        refresh();
    }

    void refresh() {
        Context context = fragment.getContext();
        if (context == null) {
            return;
        }
        AutoSunshadeStore store = AutoSunshadeStore.of(context);
        CarConfigStore cfg = CarConfigStore.of(context);
        boolean enabled = store.enabled();
        String onText = context.getString(R.string.oz_sync_val_on);
        String offText = context.getString(R.string.oz_sync_val_off);

        Preference enabledRow = fragment.findPreference(KEY_ENABLED);
        if (enabledRow != null) {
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
                String base = (status != null && !status.isEmpty())
                        ? context.getString(R.string.auto_sunshade_summary_on_status, rise, set, status)
                        : context.getString(R.string.auto_sunshade_summary_on, rise, set);
                enabledRow.setSummary(onText + " · " + base);
            } else {
                enabledRow.setSummary(offText + " · " + context.getString(R.string.oz_sync_managed_by_phone));
            }
        }

        Preference phone = fragment.findPreference(KEY_PHONE);
        if (phone != null) {
            phone.setVisible(true);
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
            location.setVisible(true);
            if (store.hasCoords()) {
                location.setSummary(context.getString(
                        R.string.auto_sunshade_location_auto_fmt,
                        AutoSunshade.describeCoords(store.lat(), store.lon())));
            } else {
                location.setSummary(R.string.auto_sunshade_location_none);
            }
        }

        Preference riseOffset = fragment.findPreference(KEY_SUNRISE_OFFSET);
        if (riseOffset != null) {
            riseOffset.setVisible(true);
            riseOffset.setSummary(formatOffset(store.sunriseOffsetMin()));
        }

        Preference setOffset = fragment.findPreference(KEY_SUNSET_OFFSET);
        if (setOffset != null) {
            setOffset.setVisible(true);
            setOffset.setSummary(formatOffset(store.sunsetOffsetMin()));
        }

        Preference syncStatus = fragment.findPreference(KEY_OZ_STATUS);
        if (syncStatus != null) {
            long syncedAt = cfg.syncedAtMs();
            if (syncedAt > 0L) {
                String clock = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(new Date(syncedAt));
                syncStatus.setSummary(context.getString(R.string.oz_sync_status_synced, cfg.cfgVersion(), clock));
            } else {
                syncStatus.setSummary(R.string.oz_sync_status_never);
            }
        }

        Preference rtdRow = fragment.findPreference(KEY_OZ_RTD);
        if (rtdRow != null) {
            long nowSec = System.currentTimeMillis() / 1000L;
            String comfort = cfg.defaultComfortOnConnect() ? onText : offText;
            String handoff = cfg.preserveSmartClimateHandoff() ? onText : offText;
            if (cfg.hasActiveClimateHandoff(nowSec)) {
                handoff = String.format(Locale.US, "%s (%.1f°C)", handoff, cfg.handoffTempC());
            }
            rtdRow.setSummary(context.getString(R.string.oz_sync_rtd_summary, comfort, handoff));
        }

        Preference deterRow = fragment.findPreference(KEY_OZ_DETER);
        if (deterRow != null) {
            String lang = cfg.voiceLang().toUpperCase(Locale.US);
            String alarm = cfg.autoDeterOnAlarm() ? onText : offText;
            String alert = cfg.autoDeterOnAlert() ? onText : offText;
            String voice = cfg.deterVoiceEnabled() ? onText : offText;
            String chime = cfg.deterChimeEnabled() ? onText : offText;
            String lights = cfg.deterLightsEnabled() ? onText : offText;
            deterRow.setSummary(context.getString(
                    R.string.oz_sync_deter_summary, alarm, alert, voice, chime, lights, lang));
        }

        Preference valetRow = fragment.findPreference(KEY_OZ_VALET);
        if (valetRow != null) {
            long nowSec = System.currentTimeMillis() / 1000L;
            String state = cfg.valetActive(nowSec)
                    ? context.getString(R.string.oz_sync_valet_active)
                    : context.getString(R.string.oz_sync_valet_standby);
            String comfort = cfg.valetEnforceComfort() ? onText : offText;
            String cabin = cfg.valetCabinWarnings() ? onText : offText;
            int geoM = cfg.valetGeofenceRadiusM();
            String geoText = geoM > 0 ? (geoM + " m") : offText;
            valetRow.setSummary(context.getString(
                    R.string.oz_sync_valet_summary,
                    state,
                    cfg.valetMaxSpeedKmh(),
                    cfg.valetIdleLockMin(),
                    comfort,
                    cabin,
                    geoText));
        }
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
