> [!IMPORTANT]
> **This is an unofficial fork** of **[Heartline](https://github.com/selin2005/heartline)** by **Selin** (diverging after `0.0.2.282-beta.1`).
>
> **Send all bug reports here:** If you use builds from this repository, report all bugs, device reports, and issues at **[richiesamlie/Heartline Issues](https://github.com/richiesamlie/Heartline/issues/new/choose)**, never on the original repository.
>
> Full credit and thanks go to **Selin** and the upstream contributors for creating Heartline. Looking for the official app? Visit **[selin2005/heartline](https://github.com/selin2005/heartline)**.

<div align="center">

<img src="docs/brand/heartline-poster.png" alt="Heartline: heart health on your Galaxy Watch" width="100%">

# Heartline (Unofficial Fork)

**ECG, blood pressure estimates, automatic sleep tracking, and heart monitoring on Galaxy Watch4 and newer, with all history kept privately on your phone.**

[![Fork of selin2005/heartline](https://img.shields.io/badge/fork%20of-selin2005%2Fheartline-2f363d)](https://github.com/selin2005/heartline)
[![Latest stable](https://img.shields.io/github/v/release/richiesamlie/Heartline?label=stable)](https://github.com/richiesamlie/Heartline/releases/latest)
[![Latest dev](https://img.shields.io/github/v/tag/richiesamlie/Heartline?sort=date&filter=*-dev*&label=dev)](https://github.com/richiesamlie/Heartline/releases)
[![Fork issues](https://img.shields.io/github/issues/richiesamlie/Heartline?label=fork%20issues)](https://github.com/richiesamlie/Heartline/issues/new/choose)
[![License: AGPL-3.0](https://img.shields.io/badge/license-AGPL--3.0-blue)](LICENSE)

<img src="docs/screenshots/phone/home/home_light.png" width="170" alt="Phone home screen">
<img src="docs/screenshots/phone/ecg/ecg_detail_sinus_dark.png" width="170" alt="ECG recording on the phone">
<img src="docs/screenshots/phone/sleep/sleep_light.png" width="170" alt="Sleep tracking on the phone">
<img src="docs/brand/ecg-on-watch.gif" width="155" alt="Recording an ECG on the watch">
<img src="docs/screenshots/wear/tiles/heart_large.png" width="155" alt="Heart rate card on the watch">

</div>

> [!WARNING]
> **Heartline is not a medical device.** It is a general wellness app for adults (18+). It does not diagnose, treat, or prevent any condition, and cannot detect a heart attack, stroke, or other emergency. ECG labels, blood pressure numbers, and sleep stages are estimates. In an emergency, call your local emergency number. See the [medical disclaimer](legal/MEDICAL_DISCLAIMER.md).

Independent open-source project, not affiliated with Samsung or Google. Samsung, Galaxy, Galaxy Watch, Samsung Health, and Samsung Health Monitor are trademarks of Samsung Electronics Co., Ltd.; Wear OS is a trademark of Google LLC.

## What Heartline does

- **ECG:** 30-second single-lead recording on your watch with rhythm labels, PDF paper reports, and an on-device phone second opinion.
- **Blood pressure:** Cuff-calibrated quick and precise optical estimates on the watch, with trends, cuff checks, and personal phone refinement.
- **Heart rate and rhythm:** All-day heart rate, HRV, resting baselines, irregular rhythm notices, and "After getting up" rise checks.
- **Sleep:** Automatic sleep, nap, and regularity tracking with overnight vitals and estimated Wake, Light, Deep, and REM stages.
- **More vitals and surfaces:** SpO2, skin temperature, stress with guided breathing, body composition, watch tiles and complications, phone home widgets, Quick Settings tiles, and remote measurements from the phone.

Browse all screens in [Screenshots](docs/screenshots/README.md).

## What changed in this fork

Built on top of **Selin's** original [Heartline](https://github.com/selin2005/heartline) (`0.0.2.282-beta.1`), this fork adds:

- **Watch self-updater:** Watch GitHub builds can check, verify, and install updates directly on the watch, with automatic dev builds published from `main`.
- **Automatic sleep tracking:** Sleep duration, naps, regularity, overnight vitals, and on-device phone sleep stage estimates.
- **Upgraded algorithms and models:** Blood pressure Algorithm 7 with fixed personal phone refinement, retrained ECG watch and phone models, and cleaner irregular rhythm, stress, and postural-rise checks.
- **Better battery, sync, and privacy:** Lower idle watch battery use, fixed remote measurement and calibration sync stalls, Android 12+ cloud backup opt-out, HTTPS-only downloads, and private lock-screen notifications.
- **Real measurements only:** Removed simulated sensor, demo data, and unmeasured fallback modes from app builds, enforced by CI and APK checks.

For the full plain-English breakdown, see [How This Fork Differs from the Original Heartline](docs/FORK_DIFFERENCES.md) and [CHANGELOG.md](CHANGELOG.md).

## Install

**Requirements:** A **Galaxy Watch4 or newer** (Wear OS) paired with an **Android 8.0+ phone**, with matching builds installed on both devices ([tested devices](docs/TESTED_DEVICES.md)).

1. Download matching `Heartline-phone-<version>.apk` and `Heartline-watch-<version>.apk` files from [Releases](https://github.com/richiesamlie/Heartline/releases) (GitHub Releases only; no Google Play build is planned).
2. Install the phone APK on your phone and the watch APK via `adb`. Full guide: [Installing on a device](docs/DEVICE_TESTING.md).
3. Turn on **Developer mode** in the watch's **Health Sensor Service** app (**Health Platform** on older watches). The phone app's Help screen shows how.

If you previously installed builds from the official `selin2005/heartline` repo, export any data you want to keep and uninstall both apps first (this fork uses a different signing key).

Once installed, both the phone and watch apps check `richiesamlie/Heartline` for updates under **Settings → Updates** (Stable, Beta, or Development channels) with SHA-256 verification.

## Bug reports and support

**All bug reports for this fork go here, not upstream.** Please do not open issues on `selin2005/heartline` for builds from this repository.

- **Bugs, device reports, and ideas:** Open an issue in [richiesamlie/Heartline Issues](https://github.com/richiesamlie/Heartline/issues/new/choose).
- **Logs:** Export redacted phone and watch logs from **Settings → Help & diagnostics → Export logs** (`heartline-logs-*.zip`). Never attach personal health exports.
- **Security:** Report vulnerabilities privately via [GitHub Security Advisories](https://github.com/richiesamlie/Heartline/security/advisories/new) ([SECURITY.md](SECURITY.md)).

## Emergency contacts

Open **Settings → Notifications → Emergency contacts** to configure up to three trusted people.
Choose which details and language (Automatic, English, or Simplified Chinese) each person receives,
and try the simulation before enabling alerts. On supported GitHub builds, you can opt into direct
SMS from the default SIM; automatic requests give you 60 seconds to cancel. The Play edition opens
separate drafts for you to send. SMS can incur charges and delivery is never guaranteed. Call local
emergency services directly in an emergency.

## Privacy

There is no account, no server, no analytics, and no ads. Health data stays on your watch and phone unless you export or share it, and Android cloud backup is disabled. The only network request is the optional GitHub update check. See the [Privacy Policy](legal/PRIVACY_POLICY.md) and [Terms of Use](legal/TERMS_OF_USE.md).

## Build from source

Requires **JDK 21** and the **Android SDK (compile SDK 37)**.

```bash
./gradlew :phone:assembleDebug :wear:assembleDebug          # debug APKs
./gradlew test verifyPaparazziDebug                         # unit and screenshot tests
./gradlew ktlintCheck                                       # lint
```

Architecture, algorithms, sync protocol, and release docs live in [docs/](docs/README.md).

## Credits, contributing, and license

Heartline was created by **Selin** and upstream contributors at **[selin2005/heartline](https://github.com/selin2005/heartline)**. All credit for the original app, its local-first design, and its open-source release belongs to them. If you want the official builds or upstream community ([Telegram](https://t.me/HeartlineCommunity)), head to **[selin2005/heartline](https://github.com/selin2005/heartline)**.

- **Contributing:** Send pull requests for this fork to [richiesamlie/Heartline](https://github.com/richiesamlie/Heartline) (no CLA required; see [CONTRIBUTING.md](CONTRIBUTING.md) and [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)). For changes aimed at the official app, contribute upstream to [selin2005/heartline](https://github.com/selin2005/heartline) ([CLA.md](CLA.md)).
- **License:** Free software under **[AGPL-3.0-or-later](LICENSE)** with [LICENSE-EXCEPTION.md](LICENSE-EXCEPTION.md) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
- **Trademarks:** The Heartline name, logo, and icon belong to Selin and the official project and are not covered by the AGPL license. See [TRADEMARK.md](TRADEMARK.md).

Copyright © 2026 Selin and Heartline contributors.
