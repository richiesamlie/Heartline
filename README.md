> [!IMPORTANT]
> **Unofficial Fork Notice:** This repository (`richiesamlie/Heartline`) is an **unofficial community fork** of **[Heartline](https://github.com/selin2005/heartline)** by **Selin**, diverging after upstream `0.0.2.282-beta.1` (October 25, 2026). It is maintained independently and is not affiliated with, endorsed by, or supported by the original author.
>
> **All bug reports go here:** If you use builds from this repository, send every bug report, crash, sync issue, device report, or question to **[this repository's GitHub Issues](https://github.com/richiesamlie/Heartline/issues/new/choose)**, never to the original `selin2005/heartline` repository. Because this fork changes algorithms, ML models, sleep tracking, sync behavior, and update flows, issues found here may not exist in the original app.
>
> Full credit and respect go to **Selin** and the upstream contributors for creating Heartline and sharing it as free software. Looking for the official upstream project? Visit **[selin2005/heartline](https://github.com/selin2005/heartline)**.

<div align="center">

<img src="docs/brand/heartline-poster.png" alt="Heartline: heart health on your Galaxy Watch" width="100%">

# Heartline (Unofficial Fork)

**Community fork of [selin2005/heartline](https://github.com/selin2005/heartline): ECG, cuff-calibrated blood pressure estimates, automatic sleep tracking, and all-day heart monitoring on Galaxy Watch4 and newer, with your history stored locally on your phone.**

[![Fork of selin2005/heartline](https://img.shields.io/badge/fork%20of-selin2005%2Fheartline-2f363d)](https://github.com/selin2005/heartline)
[![Latest stable](https://img.shields.io/github/v/release/richiesamlie/Heartline?label=stable)](https://github.com/richiesamlie/Heartline/releases/latest)
[![Latest dev](https://img.shields.io/github/v/tag/richiesamlie/Heartline?sort=date&filter=*-dev*&label=dev)](https://github.com/richiesamlie/Heartline/releases)
[![Fork issues](https://img.shields.io/github/issues/richiesamlie/Heartline?label=fork%20issues)](https://github.com/richiesamlie/Heartline/issues/new/choose)
[![License: AGPL-3.0](https://img.shields.io/badge/license-AGPL--3.0-blue)](LICENSE)
[![Wear OS](https://img.shields.io/badge/Wear%20OS-Galaxy%20Watch4%2B-4285F4)](#requirements)

<br>

<img src="docs/screenshots/phone/home/home_light.png" width="170" alt="Phone home screen">
<img src="docs/screenshots/phone/ecg/ecg_detail_sinus_dark.png" width="170" alt="ECG recording on the phone">
<img src="docs/screenshots/phone/sleep/sleep_light.png" width="170" alt="Sleep tracking on the phone">
<img src="docs/brand/ecg-on-watch.gif" width="155" alt="Recording an ECG on the watch">
<img src="docs/screenshots/wear/tiles/heart_large.png" width="155" alt="Heart rate card on the watch">

<p>
  <a href="#original-project-and-credits">Original Project</a> ·
  <a href="#fork-differences">Fork Differences</a> ·
  <a href="#features">Features</a> ·
  <a href="#install-and-updates">Install & Updates</a> ·
  <a href="#bug-reports-and-support">Bug Reports</a> ·
  <a href="#privacy-and-security">Privacy</a> ·
  <a href="#build-from-source">Build</a>
</p>

</div>

> [!WARNING]
> **Heartline is not a medical device.** It is a general wellness app for adults (18+). It does not diagnose, treat, cure, or prevent any condition, and it cannot detect a heart attack, stroke, or other emergency. ECG rhythm labels, blood pressure values, and sleep stage breakdowns are estimates that can be wrong. If you think you are having a medical emergency, call your local emergency number immediately. Read the full [medical disclaimer](legal/MEDICAL_DISCLAIMER.md).

Heartline is an independent open-source project and is not affiliated with, endorsed by, or sponsored by Samsung Electronics Co., Ltd. or Google LLC. Samsung, Galaxy, Galaxy Watch, Samsung Health, and Samsung Health Monitor are trademarks of Samsung Electronics Co., Ltd.; Wear OS is a trademark of Google LLC.

## Original project and credits

Heartline was created by **Selin** and upstream contributors at **[github.com/selin2005/heartline](https://github.com/selin2005/heartline)**.

This fork exists only because of the foundation Selin designed and built: the local-first privacy model, the Samsung Health Sensor SDK integration, the watch and phone interfaces, the ECG and blood pressure pipelines, the thorough technical documentation, and the choice to release the project under AGPL-3.0. Upstream contributors also provided translations (including Simplified Chinese) and real-device testing.

- **Official upstream repository:** [selin2005/heartline](https://github.com/selin2005/heartline). Visit and support the original repository if you want the official builds or want to follow Selin's work directly.
- **Upstream community:** The [Heartline community on Telegram](https://t.me/HeartlineCommunity) belongs to the upstream project. Please do not burden upstream's issue tracker or maintainer with bugs from builds distributed in this fork; file all reports for this fork in [richiesamlie/Heartline Issues](https://github.com/richiesamlie/Heartline/issues/new/choose).
- **Name and icon rights:** The Heartline name, logo, app icon, and visual identity belong to Selin and the official project and are not covered by the AGPL license. See [TRADEMARK.md](TRADEMARK.md).

## Fork differences

This repository forked from `selin2005/heartline` after `0.0.2.282-beta.1` (commit `e5dc83b`, October 25, 2026) and continues with independent changes across the watch app, phone app, on-device ML models, and build pipeline:

- **Standalone watch updater and GitHub-only releases:** GitHub watch builds can check `richiesamlie/Heartline` releases directly, verify SHA-256 checksums, and install updates on the watch across Stable, Beta, and Development channels. Pushes to `main` automatically publish dev pre-releases; Google Play `.aab` bundles are disabled by default.
- **Automatic sleep tracking and on-device sleep staging:** Tracks main sleep, naps (20 min or longer), awakenings (over 5 min), Sleep Regularity Index (SRI), circular bedtime and wake baselines, and overnight vitals (heart rate dip, HRV, SpO2, skin temperature) using passive watch activity, paired with an on-device phone ML model (`sleep_staging_tcn_bigru.onnx`) that estimates Wake, Light, Deep, and REM stages from wrist motion and heart rate. See [SLEEP_TRACKING.md](docs/algorithms/SLEEP_TRACKING.md).
- **Blood pressure Algorithm 7 and fixed personal phone refinement:** Upgrades watch BP estimation with correlated-noise Generalized Least Squares (GLS) sensor fusion, damped wrist-wave priors, strict contact and arm-raise checks, synchronized high-BP alert thresholds (`>= 180 / >= 120` mmHg), and a repaired personal phone AI refiner (`BpRefiner` + PaPaGei-S) using trace-normalized dual ridge regression and out-of-distribution shrinkage.
- **Retrained ECG watch models and aligned phone second opinion:** Retrains all four pure-Kotlin watch models on 35 scale- and duration-invariant features with patient-grouped nested cross-validation, fixes inverted-polarity alignment for the phone ECGFounder second-opinion model, removes the poor-rhythm short-circuit on clean waveforms, and runs phone enrichment durably via WorkManager without overwriting user notes or symptoms.
- **Refined monitoring and watch battery savings:** Upgrades background irregular rhythm checks to Rule 3 (ignoring isolated missed beats and patterned extra-beat clusters), tightens postural-rise ("After getting up") walking filters, fixes the stress baseline learning deadlock while adding rate-lowering medication weighting, adds retries for noisy SpO2 checks, replaces 2-second idle log polling with on-demand flushing, pauses live heart-rate streaming in ambient mode, and throttles optional work with `PowerGuard` below 15% battery or in Power Saver.
- **Sync, privacy, and architecture hardening:** Fixes remote measurements stalling at 99%, resolves phone-initiated BP calibration races and post-recording timeouts, explicitly excludes app data from Android 12+ cloud backups and device transfers (`data_extraction_rules.xml`), enforces HTTPS-only traffic (`network_security_config.xml`), defaults health notifications to private on the lock screen, redacts CJK names in logs, and enforces module boundaries in CI (`tools/ci/check-boundaries.py`).

Read [How This Fork Differs from the Original Heartline](docs/FORK_DIFFERENCES.md) for a plain-English walkthrough of the core fork changes, or check [CHANGELOG.md](CHANGELOG.md) and the [commit history](https://github.com/richiesamlie/Heartline/commits/main) for the latest additions.

## Features

| Area | On the watch | On the phone |
|---|---|---|
| **ECG** | 30-second single-lead recording, live waveform, rhythm labels (sinus rhythm, signs of AFib, frequent extra beats, high or low heart rate, inconclusive, poor recording), upper/lower-chamber extra-beat sorting, longer PR interval note | History, waveform on ECG paper grid, symptoms and notes, A4 PDF report, on-device ECGFounder second opinion |
| **Blood pressure** | PPG-based quick and precise (ECG + arm-raise) estimates after calibrating with your own cuff (Algorithm 7) | Calibration wizard, cuff accuracy checks, trends, averages, optional personal phone ML refinement (PaPaGei-S) |
| **Heart rate and rhythm** | Live heart rate, all-day passive tracking, background irregular rhythm (Rule 3) and high/low heart rate notices, "After getting up" postural-rise probes | Day, week, and month charts, resting heart rate, HRV, alert history, postural-rise report |
| **Sleep** | Automatic sleep detection via passive watch activity and wrist motion, last-night summary screen | Sleep duration, naps, awakenings, circular bedtime and wake baselines, Sleep Regularity Index (SRI), overnight vitals, and estimated Wake/Light/Deep/REM stage hypnogram |
| **Other vitals** | SpO2 (manual and background), skin temperature, stress with guided breathing, body composition (BIA) | History, personal ranges, daily check-ins, trends |
| **System surfaces** | 9 tiles/cards and heart-rate watch-face complications | 11 home-screen widgets, 3 Quick Settings tiles, remote measurement launch from the phone |
| **Your data** | Stored locally on the watch until delivered to the phone | Stored locally on your phone; export as PDF, image, or CSV, or share a summary with an installed AI app only when you choose |

Browse every screen, sorted by section: [Screenshots](docs/screenshots/README.md).

## Install and updates

### Requirements
- A **Galaxy Watch4 or newer** running Wear OS Powered by Samsung (One UI Watch)
- An **Android phone** (Android 8.0 or newer) paired with the watch through Galaxy Wearable
- Heartline installed on **both** devices from the **same release** (both APKs must share the same version and signing key for the Wearable Data Layer to connect)

See [Tested devices](docs/TESTED_DEVICES.md) for watches and phones reported so far.

### Install from GitHub Releases
1. Download matching `Heartline-phone-<version>.apk` and `Heartline-watch-<version>.apk` files from [this fork's Releases](https://github.com/richiesamlie/Heartline/releases) (verify with `SHA256SUMS` if desired).
2. Install the phone APK on your phone, and install the watch APK onto the watch with `adb` over Wireless debugging. Full step-by-step instructions: [Installing and testing on a device](docs/DEVICE_TESTING.md).
3. Turn on **Developer mode** in the watch's **Health Sensor Service** app (called **Health Platform** on older watches) so the Samsung Health Sensor SDK allows third-party sensor access. The phone app's Help screen shows how.

> [!NOTE]
> **Switching from upstream builds:** Builds from this fork are signed with a different key than official `selin2005/heartline` builds. If you already installed Heartline from upstream (or another fork), export any records you want to keep and uninstall the previous app from **both** your phone and watch before installing APKs from this repository.

This fork distributes through **GitHub Releases only**. No Google Play listing is planned (optional Play bundle build settings remain documented in [docs/RELEASING.md](docs/RELEASING.md)).

### In-app updates (phone and watch)
Both the phone app and GitHub watch builds can check `richiesamlie/Heartline` for new releases, verify SHA-256 checksums over HTTPS GitHub hosts, and install updates in-app under **Settings → Updates**.

Which releases are offered depends on your update channel, which starts at the type of build you installed:

| Channel | Releases offered |
|---|---|
| **Stable** | Stable releases only |
| **Beta** | Beta pre-releases and stable releases |
| **Development** | Every new build: automatic dev builds from `main`, betas, and stable releases |

- Channels stay sticky across updates: updating from a dev build to a beta or stable release keeps you on Development, and updating from a beta to a stable release keeps you on Beta.
- Beta and dev builds can change channels in **Settings → Updates → Update channel**. To move from a stable build to beta or dev, install a beta or dev APK from [Releases](https://github.com/richiesamlie/Heartline/releases) over it.
- After updating, **What's new** displays the release notes, and the phone alerts you if the watch app falls behind.

## Bug reports and support

> [!CAUTION]
> **Please report all fork issues here, not upstream.**
> If you installed builds from `richiesamlie/Heartline`, **do not** open issues on `selin2005/heartline`. Every bug report, crash, sync failure, device compatibility report, and feature request for this fork belongs in this repository.

- **Report a bug:** [Open a Bug report](https://github.com/richiesamlie/Heartline/issues/new?template=bug_report.yml) with your phone and watch app versions, device models, OS versions, and steps to reproduce.
- **Submit a tested watch or phone:** [Open a Device report](https://github.com/richiesamlie/Heartline/issues/new?template=device_report.yml) to add your hardware to [docs/TESTED_DEVICES.md](docs/TESTED_DEVICES.md).
- **Suggest a feature or fork improvement:** [Open a Feature request](https://github.com/richiesamlie/Heartline/issues/new?template=feature_request.yml) or browse [all issue forms](https://github.com/richiesamlie/Heartline/issues/new/choose).
- **Attach redacted logs:** On the phone, go to **Settings → Help & diagnostics → Export logs** to create a zip containing both phone and watch logs (`heartline-logs-*.zip`). Personal names and birth dates are redacted automatically, though you should still check before uploading and never attach raw personal health exports.
- **Report a security vulnerability privately:** Do not open a public issue. Use [GitHub private vulnerability reporting](https://github.com/richiesamlie/Heartline/security/advisories/new) as described in [SECURITY.md](SECURITY.md).

Neither GitHub Issues nor community chats provide medical advice. Talk to a qualified health professional for any health question.

## Privacy and security

Heartline runs without accounts, cloud servers, analytics, or ads. Your measurements stay on your watch until transferred over the Wearable Data Layer, then stay on your phone unless you explicitly export or share them.

- Explicitly opts out of Android 12+ cloud backups and device-to-device transfers (`phone/src/main/res/xml/data_extraction_rules.xml`).
- Enforces HTTPS-only network traffic (`phone/src/main/res/xml/network_security_config.xml`) and restricts update downloads to allowlisted GitHub HTTPS hosts with SHA-256 verification.
- Defaults health notifications to private on the lock screen and redacts personal identifiers (including CJK names) from diagnostic logs.
- The only network request made by the app is the GitHub Releases update check in GitHub builds, which can be turned off in **Settings → Updates**.

Read the [Privacy Policy](legal/PRIVACY_POLICY.md) and [Terms of Use](legal/TERMS_OF_USE.md). The app asks you to accept both on first launch.

## Build from source

Requirements: **JDK 21** and the **Android SDK (compile SDK 37)**.

```bash
./gradlew :phone:assembleDebug :wear:assembleDebug          # debug phone and watch APKs
./gradlew test                                              # JVM and Robolectric unit tests
./gradlew verifyPaparazziDebug                              # Paparazzi screenshot tests
./gradlew ktlintCheck                                       # Kotlin lint checks
./gradlew -Pheartline.fakeSensors=true :wear:assembleDebug  # watch APK with simulated sensors
./gradlew -Pheartline.demoData=true :phone:assembleDebug    # phone APK seeded with sample data
```

Repository hygiene checks run in CI:

```bash
python3 tools/ci/license-headers.py
python3 tools/ci/check-logging.py
python3 tools/ci/check-boundaries.py
```

| Module | Contents |
|---|---|
| `shared/` | Pure Kotlin/JVM models, sync protocol, ECG Algorithm 4 (4 JSON GBDTs), BP Algorithm 7 and `HybridBpModel`, heart/IRN/stress/vitals/postural-rise/sleep algorithms, `GitHubReleaseClient`, JVM tests, and `testFixtures` |
| `logging/` | Android library: ring-buffer structured file logger (`HLog`), log segmentation, and PII redaction |
| `datalayer/` | Android library: Wearable Data Layer transport (`MessageClient` / `ChannelClient`), peer backoff, and cross-device deep links |
| `bubbles/` | Android Compose library: shared `ParticleGlobe` measurement and waiting visuals |
| `phone/` | Phone app (Jetpack Compose, Material 3, Room, Koin, WorkManager, ONNX Runtime for ECGFounder, PaPaGei-S, and sleep staging, Glance widgets, Quick Settings tiles, PDF/CSV exports) |
| `wear/` | Watch app (Wear Compose, Samsung Health Sensor SDK 1.4.1, Health Services passive monitoring, Room, WorkManager, tiles/cards, complications, standalone `WatchUpdater`) |
| `tools/` | Offline ML training and evaluation (`tools/ml/ecg-eval`, `ecg-ml`, `bp-ml`, `sleep-ml`), CI guardrails, screenshot sync, replay, and release scripts |

Documentation index: [docs/README.md](docs/README.md), including [System Architecture](docs/architecture/ARCHITECTURE.md), [Sync Protocol](docs/architecture/PROTOCOL.md), [ECG Algorithm](docs/algorithms/ECG_ALGORITHM.md), [Blood Pressure Algorithm](docs/algorithms/BP_ALGORITHM.md), [Sleep Tracking](docs/algorithms/SLEEP_TRACKING.md), [Heart Monitoring](docs/algorithms/HEART_MONITORING.md), [Postural Rise](docs/algorithms/POSTURAL_RISE.md), [Vitals Monitoring](docs/algorithms/VITALS_MONITORING.md), [Stress Monitoring](docs/algorithms/STRESS_MONITORING.md), [Design System](docs/DESIGN.md), [Device Testing](docs/DEVICE_TESTING.md), and [Releasing](docs/RELEASING.md).

## Contributing

Contributions to this fork are welcome!

- **Fork improvements and fixes:** Open a pull request against [richiesamlie/Heartline](https://github.com/richiesamlie/Heartline). Pull requests to this fork do not require a Contributor License Agreement (CLA).
- **Upstream contributions:** If your change is intended for the official Heartline app, please submit it directly to [selin2005/heartline](https://github.com/selin2005/heartline), where the upstream [CLA](CLA.md) applies.

Read [CONTRIBUTING.md](CONTRIBUTING.md) before opening a pull request, follow the [Code of Conduct](CODE_OF_CONDUCT.md), and report security issues privately per [SECURITY.md](SECURITY.md).

## License and trademarks

Heartline is free software: you can redistribute it and/or modify it under the terms of the **[GNU Affero General Public License v3.0 or later](LICENSE)**, with the linking permission in [LICENSE-EXCEPTION.md](LICENSE-EXCEPTION.md). Any modified version you distribute must be released under the same license with its complete source code.

The **Heartline name, logo, and app icon are not covered by the AGPL license.** They identify the official project published by Selin at [selin2005/heartline](https://github.com/selin2005/heartline); see [TRADEMARK.md](TRADEMARK.md). Third-party components keep their own licenses in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

Copyright © 2026 Selin and Heartline contributors.
