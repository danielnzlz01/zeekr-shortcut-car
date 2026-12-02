# Zeekr Shortcut (Modified Fork) — Feature & Bridge Guide

This document tracks every feature added on top of upstream [`dts88/zeekr-shortcut-car`](https://github.com/dts88/zeekr-shortcut-car) in `danielnzlz01/zeekr-shortcut-car`, how it pairs with [`danielnzlz01/openzeekr`](https://github.com/danielnzlz01/openzeekr) over `ntfy`, and where each setting lives on the head unit.

---

## 1. Architecture Overview

- **Phone (`OpenZeekr`) is the single source of truth** for synced automations and remote commands.
- **Head unit (`Zeekr Shortcut`)** stays awake while driving or recording in Sentry Mode, executes local ECARX hardware controls (sunshade, climate, drive mode, exterior/cabin audio, doors/windows/locks, lights), and runs **100% offline** when parked underground with no LTE.
- **Transport:** User-owned `ntfy` topic:
  - Car → Phone: `<topic>` (Sentry alerts, snapshots, live status JSON, command ACKs, offline Valet alerts)
  - Phone → Car: `<topic>-cmd` (versioned config sync, remote snapshot/action commands)

---

## 2. Two-Way ntfy Bridge Commands (`SnapshotCommands`)

| Command (`cmd`) | Direction | What it does on the head unit | Reply tags on `<topic>` |
|---|---|---|---|
| `car_cfg` | Phone → Car | Atomically persists versioned settings into `CarConfigStore` and mirrors Auto Sunshade toggle/offsets/fallback coords into `AutoSunshadeStore` | `car,cfg,ack,req_<id>,v_<ver>,ok` |
| `status` | Phone → Car | Reads live ECARX sensors directly via `Readings` + `CarAccess.sensor()`/`read()` (cabin/outside/battery °C, SoC, range, odometer, speed, gear, Sentry tier, drive mode, sunshade %, central lock, doors/trunk/frunk/charge-port mask, valet state) | `car,status,req_<id>` |
| `snap` / `enhance` / `event` | Phone → Car | Captures live surround/single-camera JPEG (All 4 / Front / Rear / Left / Right; Quick / Standard / High), re-encodes recent capture at higher quality within 15 min, or recovers USB event frame | `car,snap,...` / `car,enhance,...` |
| `sunshade` | Phone → Car | Opens or closes the sunroof shade locally over ECARX (works in Drive `D`, with 90 s wake catch-up) | `car,sunshade,ack,...` |
| `climate_handoff` | Phone → Car | Arms or clears a Smart Heat/Cool HVAC handoff target (°C + mode + expiry) | — |
| `secure_all` | Phone → Car | Closes all windows, doors/trunk, and triggers central lock (plus optional Sentry arm) | `car,secure,ack,req_<id>,ok\|error` |
| `find_lights` | Phone → Car | Flashes exterior lights / rear fog light to locate the car in dark lots | `car,find,ack,req_<id>,ok\|error` |
| `warn` / `warn_audio` | Phone → Car | Plays exterior speaker warning (bundled Spanish/English WAV presets or HTTPS-uploaded custom phone TTS WAV) + optional exterior chime + light flash | `car,warn,ack,req_<id>,ok\|error` |

---

## 3. Offline Car-Side Automations

### Auto Sunshade (BT + Solar) — `AutoSunshade` & `AutoSunshadeStore`
- **Source of truth:** Managed by OpenZeekr on the phone (`car_cfg`); toggle and sunrise/sunset offsets (`-120` to `+120 min`) are **read-only** in **Settings → Automation → Auto Sunshade (BT + Sunset)**.
- **Behavior:** Opens once per night when your phone connects over Bluetooth after sunset (or when sunset passes while driving); closes once after sunrise only if it opened the previous night.
- **Coordinates:** Continuously auto-refreshed from ECARX Telemetry GPS, with a 60 s Android `LocationManager` fallback across trips and phone fallback coordinates from `car_cfg`. Tap **Sunrise / Sunset coordinates** on the head unit to force an immediate GPS refresh.
- **Local head-unit controls kept:** Target Bluetooth phone picker and **Test: Open / Close sunshade now**.

### Smart Ready-to-Drive — `ReadyToDrive`
- **Default Comfort Mode:** When the driver enters / powers on, switches drive mode to **Comfort** automatically if enabled in OpenZeekr.
- **Smart Climate Handoff:** When you pre-conditioned via OpenZeekr Smart Heat/Cool and get into the car before the handoff expires, locks in your target HVAC temperature on the car so climate stays comfortable for your drive instead of shutting off at the pre-conditioning timer.

### Autonomous Sentry Deterrence & Remote Warn — `SentryDeterrence` & `CarVoicePlayer`
- **Multi-bus 48 kHz Audio (`CarVoicePlayer`):** Resamples bundled 16 kHz / 48 kHz WAVs (`app/src/main/res/raw/`) and phone-synthesized custom TTS WAVs for exterior speaker playback (`AUDIO_BUS_EXTERIOR` / AVAS + cabin fallback where appropriate).
- **Tier-4 Offline Deterrence:** When Sentry triggers a high-risk **Alarm** (tier 4, or optionally tier 3 Warning), the car autonomously plays the configured Spanish/English deterrence voice warning, exterior warning chime, and flashes lights/rear fog — even with zero cell signal.
- **Remote Warn:** Trigger presets (`step_back`, `owner_watching`, `sentry_active`) or send custom spoken TTS audio directly from OpenZeekr.

### Offline Valet Guard — `ValetGuard`
- Synced from OpenZeekr when Valet Mode is armed (with automatic expiry) and runs **100% locally** even in underground parking garages:
  - **Speed monitor:** Alerts + plays cabin voice reminder (`"Por favor, maneja con cuidado"` / English equivalent) if speed exceeds threshold (default `30 km/h`).
  - **Trunk / Frunk & Extra-Seat monitor:** Detects unauthorized trunk/frunk opening or passenger/rear seat occupancy and plays cabin deterrence voice warnings.
  - **Comfort mode lock:** Keeps drive mode in Comfort while Valet Guard is active.
  - **Underground auto-secure:** After configurable idle minutes with no movement (default `5 min`), automatically closes windows/doors, locks the car, and arms Sentry Mode.
  - **Offline alert queue:** Queues `car,valet` ntfy alerts locally and flushes them as soon as LTE returns.

---

## 4. Visual Sync Confirmation on the Head Unit

Open **Settings → Automation → OpenZeekr Synced Settings (Read-Only)** to inspect the exact parameters currently active on the car:
- **Last Sync:** Config version (`v<N>`) and timestamp of the last confirmed `car_cfg` sync.
- **Ready-to-Drive:** Comfort default On/Off · Smart Climate handoff On/Off (plus active target °C when armed).
- **Sentry Deterrence:** Alarm/Alert triggers · Voice / Chime / Lights · Voice language (`ES` / `EN`).
- **Offline Valet Guard:** Active / Standby · Max speed (km/h) · Idle auto-lock (min) · Comfort lock · Cabin voice warnings.

---

## 5. Fork Releases, In-Car OTA & Upstream Sync CI

- **In-car OTA (`GithubReleases`):** Points directly to `danielnzlz01/zeekr-shortcut-car` releases (Alpha builds enabled by default).
- **4-Part Fork Versioning (`vX.Y.Z.N-alpha`):** Fork releases increment the 4th segment (`v4.25.5.1-alpha`, `v4.25.5.2-alpha`, …) so they never collide with `dts88`'s 3-part tags (`v4.25.2-alpha`, `v4.26.0-alpha`).
- **Automated Upstream Sync (`.github/workflows/sync-upstream.yml`):**
  - Runs daily (`17 8 * * *` UTC) and via `workflow_dispatch`.
  - Fetches `dts88/zeekr-shortcut-car` tags into an isolated `refs/tags/upstream/v*` namespace and checks **`git merge-base --is-ancestor`** on the latest upstream tag so upstream releases are never skipped regardless of fork version numbers.
  - Runs unit tests + builds a signed release APK + publishes a non-draft GitHub Release automatically.
