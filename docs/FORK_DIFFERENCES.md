# How This Fork Differs from the Original Heartline

> [!IMPORTANT]
> **Wellness reminder:** Like the original Heartline app, this fork is a **general wellness tool, not a medical device**. It does not diagnose, treat, or prevent any medical condition, and blood pressure numbers are estimates. If you think you are having a medical emergency, call your local emergency services. See the [Medical Disclaimer](../legal/MEDICAL_DISCLAIMER.md).

> [!NOTE]
> **Where to send bug reports:** If you install builds from this repository (`richiesamlie/Heartline`), please report any bugs, device issues, or questions to **[this repository's GitHub Issues](https://github.com/richiesamlie/Heartline/issues/new/choose)** — **not** the original Heartline repository. Because this fork changes how measurements, syncing, and updates work, problems here may not exist in the original app.

---

## What Is This Document?

In software, a **fork** is an independent copy of a project that starts from the original author's work and adds its own improvements, fixes, and updates.

This fork (`richiesamlie/Heartline`) is built on top of the original **[Heartline](https://github.com/selin2005/heartline)** created by **Selin** and upstream contributors, to whom all credit goes for creating the app and its core science.

- **Where this fork split from the original:** Version `0.0.2.282-beta.1` (commit `e5dc83b`, October 25, 2026)
- **Current upstream sync point:** Synced through upstream commit `95e7d2a` (December 31, 2026), automatic development release base `0.0.2.577`. Features added upstream up to that point are already included here, so **this document only describes where this fork differs from or improves upon current upstream Heartline**.

You do **not** need to be a programmer or technician to read this guide. Every section starts in plain, everyday language explaining **what changed** and **what you will actually notice** on your watch and phone. Whenever there is deeper math or code detail, it is tucked neatly inside an optional **"Behind the scenes"** dropdown so you can skip it or open it whenever you want.

---

## Table of Contents

- [At a Glance: Original vs. This Fork](#at-a-glance-original-vs-this-fork)
- [1. Installing, Updating & Getting New Builds](#1-installing-updating--getting-new-builds)
- [2. Blood Pressure Estimates (Upgraded to Algorithm 7)](#2-blood-pressure-estimates-upgraded-to-algorithm-7)
- [3. ECG Recordings & Phone AI "Second Opinion"](#3-ecg-recordings--phone-ai-second-opinion)
- [4. All-Day Heart Monitoring, Irregular Rhythm & "After Getting Up"](#4-all-day-heart-monitoring-irregular-rhythm--after-getting-up)
- [5. Stress, Blood Oxygen (SpO₂), Skin Temperature & Body Composition](#5-stress-blood-oxygen-spo-skin-temperature--body-composition)
- [6. Automatic Sleep Tracking & On-Device Sleep Stages](#6-automatic-sleep-tracking--on-device-sleep-stages)
- [7. Watch Battery Life & Smoother Performance](#7-watch-battery-life--smoother-performance)
- [8. Watch ↔ Phone Sync & Remote Measurements](#8-watch--phone-sync--remote-measurements)
- [9. Privacy, Security & Language Polish](#9-privacy-security--language-polish)
- [10. Behind the Scenes: Architecture, Quality Checks & Windows Support](#10-behind-the-scenes-architecture-quality-checks--windows-support)
- [11. What Stayed the Same](#11-what-stayed-the-same)
- [12. Plain-English Glossary](#12-plain-english-glossary)

---

## At a Glance: Original vs. This Fork

| Area | Original Heartline (through `95e7d2a`) | This Fork (`0.0.2.577` dev base) |
|---|---|---|
| **Watch App Updates** | Updated via phone / `adb`; no standalone watch self-updater | **Watch can check, download, and install its own updates** directly from GitHub Releases (Stable / Beta / Dev), with ETag/Atom fallback, strict HTTPS GitHub-host allowlist, and full APK identity verification on download, cache reuse, and install |
| **Where Builds Come From** | Points to `selin2005/heartline` (with Telegram link); builds Google Play `.aab` bundles too | Points to **`richiesamlie/Heartline`** (no Telegram link), distributes via **GitHub Releases only** (Play bundles off by default), and publishes automatic **Dev** builds on every `main` update |
| **Blood Pressure (BP)** | Algorithm **6.6**; channels fused independently; personal phone model blocked for Alg. 6 watches | Algorithm **7**; calmer wrist wave priors, correlated-sensor GLS math, strict contact timeouts, **fixed & upgraded personal phone AI**, multi-second gap cap in `PapageiInput`, stricter safety confirmations, fixed calibration race & post-recording `LOST` timeout |
| **ECG & Phone AI** | Algorithm 4 watch models + ECGFounder phone second opinion | **All 4 watch models & phone AI retrained** without voltage/length shortcuts, polarity mismatch & `mitdb_232` relabeling fixed, per-short-DB AFib bound enforced, pacemaker guard & multi-second gap cap on phone AI, **90%** pooled phone-AI AFib sensitivity (`86%` watch) with **0–2%** noise AFib (`0%` at `6–24` dB) |
| **Background Heart & Irregular Rhythm** | Irregular rhythm **Rule 2**; some overlapping batches or brief wakeups could distort windows | Irregular rhythm **Rule 3** (ignores isolated missed beats & patterned extra-beat clusters), cleaner batch merging, **14-day** baseline window during pregnancy |
| **After Getting Up (Postural Rise)** | Excluded `≥ 100` steps/min; used fixed window checks | Groups adjacent step bursts, excludes brisk walking (`≥ 85` or sustained `≥ 60` steps/min), requires `≥ 5 min` true rest first, respects quiet hours |
| **Stress, SpO₂, Temp & Body Comp** | Low-HRV users could get stuck never learning a baseline; failed SpO₂ tries weren't retried | **Fixed stress learning deadlock**, added beta-blocker / rate-lowering medicine weighting, retries noisy SpO₂ tries & prevents duplicate runs, fixes Fahrenheit temp deltas, adds strict sensor sanity ranges |
| **Sleep Tracking & Stages** | No dedicated sleep tracking, stage estimation, or Sleep reports | **Automatic sleep, naps, regularity (SRI), overnight vitals, watch Sleep screen, and on-device phone Wake/Light/Deep/REM estimates**, deeply integrated across Home, History, visual PDF Reports, AI prompts, and privacy erasure |
| **Watch Battery Life** | Checked logs every 2 s even when idle; kept live HR running in ambient mode; bundled `material-icons-extended` | **On-demand log saving**, pauses live HR in ambient mode, coalesces passive HR Bluetooth syncs, defers log offloads, **PowerGuard** throttles optional work below 15% battery or in Power Saver, and lightweight `:bubbles` icons |
| **Watch ↔ Phone Sync & Reliability** | Remote phone measurements could stall at **99%**; DataStore `1.2.1` concurrent update race; terminal Wear states could precede busy-flag release | **Fixed 99% remote stall**, `Features.REMOTE_CALIBRATION`, fixed Play Services binding, >64 KB `ChannelClient` streams, **WorkManager** phone AI, **DataStore `1.3.0`** (fixes `b/431787506` & `b/203087070`), and atomic busy-flag release before terminal Wear states |
| **Privacy, Security & Localization** | Hardcoded English/Persian strings in Trusted Contact Alerts & Setup; basic diagnostic redaction | **100% EN + `zh-rCN` localization** (`locales_config.xml`, per-contact `smsLanguage`, locale-independent Wear help wire codes), Android 12+ backup/transfer exclusion, HTTPS-only downloads, JSON-safe & CJK log redaction, and `WatchErasure` preserving `WatchUpdater` |
| **Android Health Connect** | Not supported | **Optional, off-by-default on-device Health Connect sync** (`Settings → Health Connect`) for HR, HRV, BP estimates, SpO₂, skin temperature, sleep & stages, body composition, and non-zero steps, plus optional weight/height profile import and mirrored erasure |
| **Code Health & Windows Dev** | No CI architecture boundary check; `WeightConfirmScreen` clipped on small watches; no Windows `.exe`/`.bat` lookup in `check-apks.py` | Enforced module boundaries in CI (`check-boundaries.py`), illustrated architecture docs, compact small-watch weight layout, Windows `.exe`/`.bat` support in `check-apks.py`, and Windows-safe atomic screenshot writes + parallel `oxipng` in `sync.py` |

---

## 1. Installing, Updating & Getting New Builds

### Your Watch Can Now Update Itself
- **Before:** Updating the watch app meant using a computer (`adb`) or waiting for phone-assisted steps.
- **In this fork:** GitHub builds of the watch app now include a **standalone watch updater**. Your Galaxy Watch can check GitHub Releases for new versions, choose an update channel (**Stable**, **Beta**, or **Development**), download the APK over the network, verify its digital integrity (`SHA-256` checksum, package identity, and signing certificate), and install it right on the watch.
- *(Note: Just like on the phone, updater permissions are automatically left out if someone builds the special `play` build flavor.)*

### Fork-Specific Releases & Automatic Dev Builds
- **Separate release home:** Update checks, "What's new" links, and issue links inside the app point to **`richiesamlie/Heartline`** instead of the original repository, and upstream Telegram community links are omitted.
- **GitHub Releases only:** This fork distributes exclusively through **GitHub Releases**. Building Google Play Store `.aab` bundles is turned off by default (`play_bundles: false`) so releases focus on direct APK installs.
- **Fresh Development builds:** Whenever improvements land on the `main` branch, an automated GitHub workflow builds fresh phone and watch APKs, generates `SHA256SUMS` checksum files, and publishes a development pre-release (currently on the `0.0.2.577` dev base). The README's "dev" badge also sorts by date so it always points to the newest development tag.

### Safer, Rate-Limit-Resilient Download Verification
- Both phone and watch share a hardened download client (`GitHubReleaseClient`) that restricts downloads and redirects strictly to **HTTPS GitHub hosts**, caches responses with **ETags** and falls back to GitHub's **Atom feed** when anonymous API rate limits are hit, rejects backslash/NUL-byte asset names, checks file sizes and `SHA-256` hashes, and validates **APK filename, package name, and signing certificate** on download, cached reuse, and install.
- **Hardened phone & watch installers:** `Updater.download` runs file I/O on `Dispatchers.IO`, `cleanUp` preserves active `.part` downloads, and both `Updater.install` and `WatchUpdater.install` enforce `readyFile() == apk` and cleanly abandon failed `PackageInstaller` sessions (including `openSession` failures) instead of leaving stale sessions behind.

<details>
<summary>Behind the scenes: updater & release workflow details</summary>

- Watch self-updater implemented in `wear/src/main/kotlin/com/heartline/wear/update/WatchUpdater.kt` using Android `PackageInstaller`, backed by shared `GitHubReleaseClient` in `:shared` (ETag caching + Atom feed fallback).
- Both `Updater.kt` and `WatchUpdater.kt` validate `safeApkName`, checksum, package name, and signing certificate via `verifyOrDiscard` on download, `readyFile` cache reuse, and `install`, while `GitHubReleaseClient.safeAssetName` rejects path traversal, backslashes, and NUL bytes without restricting git tags to `.apk`.
- `.github/workflows/release-main.yml` publishes automatic dev pre-releases reading `--min-base` from `tools/release/min-base.txt` (`0.0.2.577`), falling back to `keystore/debug.keystore` if release signing secrets are unset.
- Deprecated Java `URL` constructors in `GitHubReleaseClient` and `UpdateTest` were replaced with `URI` conversions to eliminate Java 21 deprecation warnings.
- See [Releasing documentation](RELEASING.md) for full channel, signing, and `-Pheartline.allowDebugSigning=true` rules.

</details>

---

## 2. Blood Pressure Estimates (Upgraded to Algorithm 7)

Heartline estimates blood pressure (BP) from the optical pulse wave on your wrist (**PPG**) after you calibrate it against your own upper-arm cuff. This fork upgrades the watch estimator from **Algorithm 6.6** to **Algorithm 7** and repairs several issues in how the phone refines those estimates.

### Cleaner Pulse Readings from Your Wrist
- **Fixes light jumps before filling gaps:** Optical wrist sensors occasionally jump in brightness (a "gain step") or drop a fraction of a second of data. Previously, tiny gaps were filled *before* fixing brightness jumps, which could distort the pulse shape. Now the app fixes brightness jumps **first**, then fills tiny gaps smoothly.
- **Cleaner wave edges:** Improved filter padding (`even-mirror`) removes artificial edge wobbles at the start and end of each recording window, and the pulse-shape acceleration checks (`apgBa`, `apgDa`) stay strictly away from noisy edges.
- **No false "huge change" when a small wave notch is missing:** Some wrists naturally don't show a sharp secondary dip (the *dicrotic notch*) in every green-light recording. Previously, a missing notch (`0.0 ms`) could trick the math into thinking your blood pressure had shifted dramatically since calibration. Now a missing notch is safely ignored instead of distorting your estimate or warning you unnecessarily.

### Calmer, Less Jumpy Estimates
- **Toned-down noisy shape guesses:** On a watch worn in daily life, tiny variations in how tightly the band sits can wobble detailed curve-shape measurements (like `apgBa`, `apgDa`, and `areaRatio`). In the original algorithm, those noisy features had relatively aggressive default weights, which could amplify small wrist jitter into bigger BP swings.
- **In this fork:** Those population guesses ("priors") are damped down and decoupled from their uncertainty bounds—checked offline against external surgical/monitoring data (**VitalDB**) and a **One-Month Wrist PPG** dataset (external datasets not bundled in this repository)—so noisy wrist jitter stays calm instead of drifting your estimate.

### Smarter Combination of Multiple Sensors (Algorithm 7)
When you take a **Precise** reading (holding your finger on the watch button and briefly raising your arm) or when your watch captures both green and infrared light, Heartline gets multiple clues about your blood pressure.
- **No more double-counting:** Before, the app could combine **PAT** (time from heartbeat to wrist pulse) and **ECG-PTT** (true arterial transit time, which equals PAT minus the heart's pre-ejection delay). Because ECG-PTT already *contains* PAT, using both meant counting the same timing errors twice. Algorithm 7 excludes `PAT` whenever `ECG-PTT` is available.
- **Honest "correlated noise" math (GLS):** Green light and infrared light look at the same wrist tissue, so when your wrist twitches, both tend to be noisy together. Instead of pretending every sensor is completely independent, Algorithm 7 uses **Generalized Least Squares (GLS)** that accounts for shared noise between green/infrared (`0.7` correlation) and between ECG/motion transit times (`0.65` correlation).
- **More honest `±` uncertainty range:** Your reading's `±` range now comes from the full posterior uncertainty matrix rather than a simplified diagonal guess, and transit-time baselines anchor to your recent cuff checks (with a 5-day half-life) while clamping physiological slopes so noisy data cannot flip a timing slope upside down.

### Stronger Contact & Motion Guards (No Endless Hanging or Guessed Numbers)
- **Quick mode stops cleanly if not worn:** If you start a quick BP reading and the watch gets no valid wrist contact within **15 seconds**, it now stops cleanly with *"poor signal"* instead of sitting there indefinitely.
- **Strict contact & fail-closed behavior:** Quick and precise sessions require genuine optical contact (`status == 0`) and refuse to produce a number if green PPG is unrepairably corrupted or windows contain invalid (`NaN`/flat) data.
- **Aligned Precise-mode touch rules:** Waiting before you first touch the watch key still has no timeout (so you can get comfortable). Once started, brief accidental finger lifts under **300 milliseconds** are tolerated just like ECG recordings, longer lifts restart the 34-second maneuver, and **10 seconds** of continuous lost contact ends cleanly with *"poor signal"*.
- **Real arm-raise detection only:** In Precise mode (where you raise your arm), if the watch's motion sensors didn't actually see your arm go up, the old fallback guessed based on the timer schedule. This fork removes that unreliable fallback and requires a clean, contiguous arm raise (`|pitch| > 45°`), while saving your watch's learned arm orientation (`armSign`).
- **No bridging across dropped beats:** When calculating Pulse Arrival Time, any heartbeat spanning more than **4 consecutive missing PPG samples** is dropped rather than guessed across the gap.

### Stricter Safety Alerts & Auto-Clearing Calibration Warnings
- **Watch & phone agree on crisis thresholds:** Both watch and phone now use the exact same high-BP alert threshold (`≥ 180` systolic or `≥ 120` diastolic mmHg).
- **Stricter double-check before alerting:** When Heartline asks you to re-measure within 10 minutes to confirm a `VERY_HIGH` or `LOW` reading, both readings must now share the exact same safety level, neither can have wrong posture or an unusually wide `±` range, systolic values must be within `20 mmHg`, and diastolic values within `12 mmHg`.
- **Clearer "beyond calibration" flags:** Estimates outside safe calibration deltas (`|ΔS| > 20`, `|ΔD| > 14`, clamped values, or well outside your min/max calibrated range) are clearly flagged rather than treated as routine readings.
- **Drift alerts can clear themselves:** If Heartline previously warned you to recalibrate because watch readings drifted from your cuff, **3 consecutive accurate cuff checks** now automatically clear that warning.

### Fixed & Upgraded Personal AI BP Model on the Phone
Heartline's phone app includes a personal machine-learning model (`BpRefiner` + `HybridBpModel` + Nokia Bell Labs' **PaPaGei-S** pulse-wave AI) that learns from your cuff check-ins and refines watch BP estimates when it proves it can beat the watch alone.
- **Fixed a major upstream bug:** In the original code, watch readings from **Algorithm 6** were accidentally blocked behind an unreachable check in `BpRefiner`, meaning the personal phone refinement never ran for them. That gate is now fixed (`maxOf(watchAlgorithm, 4)`), and refined readings keep your original watch numbers (`watchSystolic`/`watchDiastolic`) intact.
- **Cleaner training data & gap protection:** Unsteady readings, range-only cuff checks, and checks taken *before* your current calibration are excluded so bad entries cannot poison your personal model. Repeated runs no longer overwrite your original watch anchor numbers, historical checks are evaluated **causally** (each past check is only allowed to see cuff checks recorded before it), and `PapageiInput.segments` rejects segments with multi-second non-finite gaps before forward-filling instead of hallucinating a flat wave (applying to non-finite inputs and direct replay callers; watch-synced waves are pre-repaired by `PpgRepair.repair` after watch quality/contact gating).
- **Upgraded math & independent diastolic check:**
  - Switched to **trace-normalized dual ridge regression** with decoupled intercept shrinkage, making competition fair between the app's 53-number pulse-shape description and PaPaGei-S's 512-number AI embedding.
  - Systolic and diastolic tuning are now evaluated independently via nested leave-one-out testing—so if the personal AI improves your **systolic** number but not your **diastolic** number, systolic refinement still runs while diastolic safely stays at zero adjustment.
  - Added **Out-of-Distribution (`oodShrink`) protection:** if a new pulse wave looks very different from everything you trained on, the AI automatically dials down its adjustment instead of making a wild guess.

<details>
<summary>Behind the scenes: Blood Pressure technical constants & files</summary>

- **Spec & code:** `docs/algorithms/BP_ALGORITHM.md` (updated to Algorithm 7), `shared/.../bp/BloodPressure.kt`, `BpPipeline.kt`, `Fusion.kt`, `BpSafety.kt`, `HybridBpModel.kt`, `PpgFeatures.kt` (`VERSION = 6`, `MAX_AC_DC = 0.05`, same-channel green/IR perfusion ratios with majority-valid seated calibration rounds), `PulseArrival.kt`, `wear/.../bp/BpSessionRunner.kt`, `phone/.../bp/BpRefiner.kt`, `phone/.../bp/PapageiEmbedder.kt` (`PapageiInput.segments` multi-second non-finite gap cap), `phone/.../ui/bp/BpModels.kt` (unused standing calibration step removed from UI).
- **Priors & Ridge:** `BpEstimator` `priorSys` damped from `(0.45, -0.12, -0.06, 6.0, 15.0, -5.0, -0.04)` to `(0.30, -0.05, -0.025, 0.5, 1.0, -0.5, -0.02)` with decoupled `priorSdSys`/`priorSdDia`; `HybridBpModel` `BIAS_LAMBDA = 1.0`, `OOD_NORM_TOLERANCE = 1.5`, λ grid `{0.03, 0.1, 0.3, 1, 3, 10, 30, 100}`, `DIA_RATIO` clamped to `[0.15, 0.85]`.
- **Timeouts & Guards:** `NO_CONTACT_TIMEOUT_MS = 15_000`, `LIFT_DEBOUNCE_MS = 300`, `MAX_PRECISE_LEAD_OFF_SECONDS = 10`, `PulseArrival.MAX_SUBSAMPLE_GAP = 4`, `ImuStreams.MAX_RAISED_GAP_NS = 500 ms`.
- **Offline ML tools:** `tools/ml/bp-ml/evaluate_embedders.py` aligned with 53-dim morphology embedder, `padtype="even"`, sample-rate propagation, and independent diastolic gate.

</details>

---

## 3. ECG Recordings & Phone AI "Second Opinion"

On the watch, Heartline runs four lightweight pure-Kotlin AI models to detect signs of AFib, identify upper/lower-chamber extra beats, check if sinus rhythm hides beneath extra beats, and flag a longer PR interval. On the phone, it runs a much larger foundation AI (**ECGFounder**, trained on 10.8 million ECGs) to give a **"Second opinion (phone AI)"** right next to the watch's result.

### All 4 Watch AI Models Retrained Without Hidden Shortcuts
- **Why retraining mattered:** Earlier models saw two hidden clues in hospital datasets: raw voltage loudness (`amplitude_mv`, since chest electrodes produce stronger signals than a wrist watch) and exact recording duration (`intervals`, 10 s vs 30 s vs 60 s). Relying on those clues is a shortcut that does not reflect real smartwatch wear.
- **In this fork:** Those two shortcut inputs were dropped (moving from 37 to **35 scale- and duration-invariant features**). The four watch models (`beat_model.json`, `rhythm_model.json`, `sinus_beneath_model.json`, `long_pr_model.json`) were retrained using strict **patient-grouped nested 5-fold cross-validation** across all six public ECG databases (MIT-BIH with records 201/202 merged, SVDB, INCART grouped into 32 patients, AFDB, CPSC 2021, and LTAFDB), with partial-AFib clips cleanly excluded from training as "other" and probabilities calibrated with temperature scaling.
- **Amplitude scale-invariance check:** When testing the shipped watch model **in-sample** at **`0.3×` wrist voltage** (scaling signal and noise together to test amplitude scale-invariance rather than wrist dry-electrode SNR/P-wave loss), CinC 2017 and MIT-BIH stay identical to full scale (`91%`–`100%` AFib sensitivity, `100%`–`92%` specificity), whereas strict patient-grouped nested CV is `78%` CinC / `97%` MIT-BIH / `86%` pooled.

| ECG Benchmark (Watch Algorithm 4) | Original | This Fork (Nested CV, No Shortcuts) |
|---|---|---|
| **AFib detected (all 6 datasets pooled)** | 85% | **86%** |
| **AFib detected: MIT-BIH / AFDB / LTAFDB** | 93% / 89% / 82% | **97% / 91% / 85%** |
| **Normal → labeled Sinus Rhythm (CinC / MIT-BIH)** | 89% / 90% | **91%** (short pooled) |
| **Extra-beat recordings clearly named** | 38–39% | **44%** pooled |
| **Extra-beat recordings left "inconclusive"** | 55% / 37% | **35%** pooled |
| **All recordings left "inconclusive"** | 22% | **17%** |
| **Ventricular beat precision (PPV)** | 67% | **84.2%** |
| **Supraventricular beat precision (PPV)** | 29% | **66.2%** |

### Cleaner Heartbeat Detection, Pauses & Waveform Handling
- **Fast heartbeats & real pauses:** Heartbeat detectors (`RPeakDetector` and `GradientQrsDetector`) now track rapid rhythms up to **~175 bpm** without skipping every other beat, suppress tall T-waves, and recover cleanly after pauses longer than **2.5 seconds** without inventing phantom beats inside noise.
- **Motion cannot fake a cardiac pause:** Brief movement artifacts no longer trigger false pause notes, and recordings rated `POOR_RECORDING` suppress summary numbers instead of showing unreliable figures.
- **Cleaner PR intervals & upright beat templates:** The exported average beat shape (`EcgAnalysis.template`) is always oriented upright, and the PR-interval search lookback is capped (`0.45 × medianRR`) so fast heart rates do not accidentally grab the previous beat's T wave.
- **Smoother watch recording checks:** Finger-contact verification is throttled to ~4 times per second instead of re-running on every 20 ms data packet, saving CPU; slow/fast sinus labeling requires at least 3 clean intervals covering ≥ 50% of intervals; and paired PPG samples stay aligned across occasional dropped ECG packets while logging sample-rate drift above 5%.

### Upgraded Phone AI "Second Opinion" (ECGFounder)
- **Fixed upside-down polarity bug:** Depending on how a watch is worn or how a recording starts, an ECG wave can be upright or inverted. This fork fixes a mismatch where the offline training script did not flip inverted waves the same way the phone app did at runtime, and retrains `second_opinion_model.json` across all six 30-second datasets (185 inputs: 35 app features + 150 ECGFounder probabilities).
- **Clean waveforms always get a second opinion (with gap guards):** Previously, if the watch's rhythm model gave up (`POOR_RECORDING`) even though the physical signal was actually clean (`signalReason == NONE`), the phone AI skipped running. That short-circuit was removed, so clean waves still get a phone second opinion (with `sinus_beneath` gated cleanly), while `EcgFounderInput.windows` rejects multi-second non-finite gaps before forward-filling so corrupted segments cannot generate a bogus classification.
- **No more erased symptoms or notes:** When the phone AI finishes analyzing your ECG in the background, saving the second opinion no longer overwrites any symptoms or personal notes you already typed in.
- **Accuracy with Phone AI & pacemaker guard:** Pooled AFib detection reaches **90%** (**100%** on MIT-BIH, **95%** on INCART, **93%** on AFDB, **91%** on CPSC 2021, **87%** on LTAFDB, **84%** on CinC), with **0–2% false AFib alarms** on NSTDB (`0%` across `6–24` dB and `-6` dB, `2%` at `0` dB). Because held-out paced recordings trigger false AFib at `23%` on phone AI vs `6%` on watch, the phone skips the ECGFounder second opinion when pacemaker/ICD is indicated in health answers or BP profile.

<details>
<summary>Behind the scenes: ECG model files & training details</summary>

- Watch GBDT models in `shared/src/main/resources/ecg/` (`~2.9 MB` total): `beat_model.json` (S/V thresholds `0.56 / 0.82`), `rhythm_model.json` (`af=0.27`, `noisy=0.05`, `normal=0.50`, `temp=1.167`, with per-short-DB `<= 1%` false-AFib cap in `train_rhythm.py` and `mitdb_232` ectopic-before-SB fix in `convert.py`), `sinus_beneath_model.json` (`0.94`, `beneath_temp=1.209`), and retrained `long_pr_model.json` (`76%` sensitivity at `95.0%` specificity).
- Phone model: `phone/src/main/assets/ecg/second_opinion_model.json` (`185` inputs, `af=0.10`, `temp=1.309`) + `ecgfounder_1lead_fp16.onnx` (`62 MB`), with multi-second non-finite gap capping in `EcgFounderInput.windows`.
- Updated `EcgDatasetReport.kt` to export `inverted` flags, `ecgfounder_features.py` with `--inverted`, `AtrialActivity.of` Welch PSD scaling, and `EcgSessionRunner.kt` (`MIN_VALID_SHARE`, > 5% drift log).
- See [ECG Algorithm](algorithms/ECG_ALGORITHM.md) and [ECG ML README](../tools/ml/ecg-ml/README.md).

</details>

---

## 4. All-Day Heart Monitoring, Irregular Rhythm & "After Getting Up"

### Irregular Rhythm Alerts (Upgraded from Rule 2 → Rule 3)
Heartline periodically checks 60–75 second quiet background heart-rate windows on your watch to look for signs of an irregular rhythm (such as possible AFib) and notifies you if 5 out of 6 recent readable windows look irregular.
- **Ignores single missed sensor beats:** If the optical sensor misses one heartbeat (leaving an interval roughly `1.75–2.25×` the surrounding beats), Rule 3 drops that isolated gap before scoring irregularity so a single hiccup doesn't look like AFib.
- **Filters out harmless patterned extra beats:** Rule 3 checks both positive and negative beat-to-beat correlation (`|r| < 0.25`) and rejects rhythms whose beats fall into 2–3 tight clusters (such as alternating bigeminy) using a shared Lorenz pattern check.
- **Prevents double-counting & stale windows:** Beat coverage must fall within **85–115%** (preventing overlapping sensor batches from counting twice), counted windows must be spaced at least **5 minutes** apart, future-dated timestamps and windows collected during cooldown are ignored, and an alert only fires when the **newest** window is irregular.
- **Respects your latest ECG:** A regular follow-up ECG still raises the bar for the next alert—and now, if a subsequent ECG is *not* regular, it properly clears the earlier regular-ECG suppression.
- **Smarter movement & active-state checks:** Rhythm windows now skip right away if you are currently `ACTIVE` or in `EXERCISE`, and wrist-movement detection uses a time-aware (`dt`-aware) 3-axis gravity filter so turning your wrist slowly doesn't look like shaking your arm.

### All-Day Heart Rate & Personal Baselines
- **Clean merging of overlapping batches:** When the watch delivers overlapping packed heart-rate batches, they are unpacked, deduplicated, and merged cleanly—weighting average BPM by sample count, keeping HRV (`RMSSD`), widest min/max, highest step count, and most specific activity (`EXERCISE > SLEEP > ACTIVE > REST`), while dropping impossible heart rates outside **25–230 bpm**.
- **Pregnancy-aware baseline window:** When pregnancy is indicated in your health setup, resting/sleeping heart-rate trend comparisons automatically use a **14-day** baseline instead of 28 days so your body's natural shifts aren't flagged against last month.
- **No mixing sleep and awake rest:** "Held" high/low heart-rate alerts must stay within the same calm state (`REST` or `SLEEP`) rather than bridging across waking up.
- **Evening sleep & quiet hours:** Evening sleep minutes (`18:00–23:59`) are included properly in today's baseline, and daily resting-trend notices wait until outside your quiet hours.

### Heart Rate "After Getting Up" (Postural Rise)
Heartline watches for sharp, repeated heart-rate jumps when you stand up from resting (which can be a helpful wellness check-in to discuss with a doctor).
- **Won't confuse brisk walking with standing up:** The watch groups step bursts separated by ≤ 30 seconds into walking bouts and excludes activity with **≥ 85 steps/min** or **2+ minutes at ≥ 60 steps/min** (tighter than the previous `100 steps/min` cutoff), so walking up stairs or briskly down the hall isn't misclassified as standing still.
- **Requires true prior rest & complete data:** Now requires at least **5 full minutes** of resting span beforehand (preventing sparse dots from pretending you were resting), requires at least **15 good on-wrist readings** per watch probe slice, and waits until the full 10-minute post-stand window has passed before scoring.
- **Consistent schedule, charts & symptom wording:** Respects quiet hours, uses consistent local timezone rules, queries 31 days so the 30-day chart is always complete, and fixes the `SHORTNESS_OF_BREATH` symptom saving key.

<details>
<summary>Behind the scenes: Heart monitoring & postural rise files</summary>

- `shared/.../hr/HeartMonitor.kt`, `RrFeatures.kt` (`isLorenzPatterned`), `IbiWindowQuality.kt` (`dropMissedPeaks`), `BackgroundWindow.kt` (`unpack`), `MinuteAggregator.kt`, `Orthostatic.kt`.
- `shared/.../irn/IrnThresholds.kt` (`RULE = 3`, `MIN_WINDOW_GAP_MS`, coverage `85–115%`, `|r| < 0.25`), `IrnState.kt` (`withEcg`).
- `wear/.../monitor/IrnWindowWorker.kt`, `MotionMonitor.kt` (`GRAVITY_TAU_S = 0.5 s`), `StandProbes.kt`.
- `phone/.../heart/PosturalAlertEvaluator.kt`, `phone/.../ui/heart/PosturalModels.kt`.
- See [Heart Monitoring](algorithms/HEART_MONITORING.md) and [Postural Rise](algorithms/POSTURAL_RISE.md).

</details>

---

## 5. Stress, Blood Oxygen (SpO₂), Skin Temperature & Body Composition

### Stress Monitoring & Fixing the "Stuck Baseline" Deadlock
- **Fixed the baseline-learning deadlock:** In the original app, Heartline refused to learn from "high stress" windows (`score ≥ 67`) so stressful periods wouldn't skew your normal. However, if a new user naturally had slightly lower resting HRV than the population average, *every* early reading scored ≥ 67, meaning **no windows were ever learned** and the watch stayed stuck forever on the generic guess. Now, skipping high windows only turns on **after at least 60 windows** have built your personal baseline, and resting manual stress checks also feed your baseline.
- **Better daytime cold-start numbers:** Recalibrated the starting cold-start HRV norms to realistic daytime resting levels (**12–62 ms**).
- **Rate-lowering medication support:** If you report taking a heart-rate-lowering medication (such as a beta blocker) in your health setup, the stress score shifts its weighting from `60% HRV / 40% HR` to **`85% HRV / 15% HR`**, because beta blockers blunt heart-rate spikes that would otherwise signal stress.
- **Faster qualification & safer edge cases:** Background windows now qualify with **25** trusted beat pairs (down from 40, while breaking runs strictly on movement/gaps); manual 1-minute stress fast-fails cleanly when AFib or a pacemaker makes HRV unreadable; non-finite HRV or skin-conductance (`EDA`) values are safely guarded; illness exclusions respect pregnancy and temperature-notice settings; and daily summaries carry an `asOfDay` stamp so stale numbers aren't shown on a new day.

### Blood Oxygen (SpO₂), Skin Temperature & Body Composition
- **Strict bounds & age rules:** SpO₂ readings must fall strictly within **`1–100%`**, your profile age is properly passed to the nightly baseline, and minimum profile age was raised to **18**.
- **Retries for noisy SpO₂ tries (without duplicate runs):** If a scheduled background SpO₂ measurement is rejected or gets no signal (`REJECTED` / `NO_SIGNAL`), the watch now retries **10 minutes later** (up to 2 retries per hour) instead of silently giving up for the night. `VitalsWorker` also re-checks schedules after acquiring the sensor lock so two concurrent SpO₂ or temperature workers never duplicate a measurement. Low-SpO₂ 2-minute rechecks use a bounded wake lock and abort safely if deep sleep stretches past 6 minutes.
- **Brief nighttime wakeups don't reset sleep warm-up:** Waking briefly during the night (for up to **20 minutes**) no longer resets the 1-hour sleep stabilization timer before nightly temperature counts.
- **Cleaner temperature & Fahrenheit fixes:** Rejected skin-temperature readings no longer overwrite the `lastAmbientC` reference used to detect sudden room changes (like stepping into a shower). If you use **Fahrenheit**, nightly temperatures, baselines, and changes (`+1.8 °F`) now convert properly (scaling *differences* by `9/5` without erroneously adding `32`).
- **Sanity limits on manual checks & body composition:** Manual skin temperature rejects impossible readings outside `20–45 °C` skin or `-20–70 °C` ambient; body composition (`BIA`) filters body fat outside `2–75%` and keeps sex-specific composition reference ranges hidden if sex is unset.
- **Combined night notice:** When both sleeping temperature and sleeping heart rate rise together (`COMBINED`), pregnancy's 14-day heart baseline is respected and the night is marked unusual immediately.

<details>
<summary>Behind the scenes: Stress, Vitals & Body Composition files</summary>

- `shared/.../stress/Stress.kt` (`HRV_WEIGHT_RATE_LOWERING = 0.85`, `HR_WEIGHT_RATE_LOWERING = 0.15`, `StressLimits.asOfDay`), `StressMonitor.kt` (`MIN_SKIP_LEARN_WINDOWS = 60`), `wear/.../monitor/StressWindows.kt`, `wear/.../sensor/QuickSources.kt` (`StressSource`, `SdkSkinTempSource`, `SdkBiaSource`).
- `shared/.../vitals/Vitals.kt` (`SLEEP_GAP_MS = 20 min`, `VitalsLimits.asOfDay`), `shared/.../body/BodyComposition.kt`, `wear/.../monitor/VitalsWorker.kt` (`MAX_REJECTED_RETRIES = 2`, `MAX_RECHECK_ELAPSED_MS = 6 min`, post-lock schedule re-check).
- See [Stress Monitoring](algorithms/STRESS_MONITORING.md) and [Vitals Monitoring](algorithms/VITALS_MONITORING.md).

</details>

---

## 6. Automatic Sleep Tracking & On-Device Sleep Stages

Heartline now tracks sleep automatically on both your watch and phone—no nightly manual "start sleep" button required—and weaves sleep cleanly into Home, History, PDF Reports, AI sharing, and privacy controls.

### Sleep Duration, Naps, Regularity & Overnight Vitals
- **Automatic sleep & naps:** Uses the watch's Health Services passive activity transitions (`ASLEEP` / `PASSIVE`) to group consolidated main sleep bouts and shorter daytime naps (`≥ 20 minutes`), counting awakenings (`> 5 minutes`) and Sleep Maintenance Efficiency ("asleep share" `TST / SPT`). When `ACTIVITY_RECOGNITION` permission is denied on the watch, clock-schedule HR minutes never generate fake sleep bouts and the watch Sleep screen prompts you to allow permission.
- **Overnight physiology:** Each night's main sleep pairs with overnight heart rate (plus dipping % compared against your daytime resting median), HRV (`RMSSD`), SpO₂, and skin temperature deltas compared strictly against prior nights (never diluting a fever against itself).
- **Circular baselines & Sleep Regularity Index (SRI):** Bedtime and wake schedules use circular clock math (handling midnight crossovers and shift schedules cleanly) alongside a 0–100 **SRI** score and 7-night wellness insights.

### On-Device Phone Sleep Stage Estimates (Wake, Light, Deep, REM)
- **Low-power 24h watch collector:** `SleepEpochCollector` batches 20 Hz accelerometer and passive heart rate into 30-second motion/HR summaries using a 10-minute non-wakeup hardware FIFO (`maxReportLatencyUs = 600 s`), automatically disarming on the charger, during workouts, in Power Saver / low battery, or when off-wrist, and piggybacking onto regular `HrBatch` syncs with zero extra Bluetooth wakeups.
- **Local ONNX hypnogram on the phone:** After a completed main sleep bout clears a 10-minute grace window (or triggers early morning wake detection) with sufficient motion and HR coverage (`>= 25%` valid motion after discarding single-sample spikes, `>= 50%` HR), the phone extracts 95 orientation-invariant, gap-aware features (`SleepHrNormMode.NIGHT`) and runs a 4-member MS-TCN + BiGRU ONNX ensemble (`sleep_staging_tcn_bigru.onnx`, trained with Watch4 blockwise motion dropout + Z-flip augmentation) to estimate Wake, Light, Deep, and REM stages, push compact summaries back to the watch, and log shadow sleep/wake GBDT comparisons (`v2:` persisted staging signature upgrades existing nights cleanly).

### Integrated Across Home, History, Reports & Privacy
- **Unified navigation & history:** Sleep appears as its own Home tile and as a filterable category in unified History, tapping directly into the Sleep detail view for that night.
- **Visual PDF Reports & AI sharing:** Multi-metric Portrait A4 PDF reports include a Sleep toggle, cover summary and sparkline, detailed sleep section, and Sleep-only export; "Share with AI" prompts include sleep summaries and guidance.
- **Settings & privacy:** Your personal **Sleep goal** setting is preserved across phone–watch settings merges, and full privacy erasure wipes sleep data on both phone and watch cleanly.

<details>
<summary>Behind the scenes: Sleep tracking & Track 2 ML files</summary>

- **Shared core:** `shared/.../sleep/Sleep.kt` (`SleepAnalyzer`, circular stats, SRI), `SleepEpoch.kt` (`SleepEpochAccumulator`), `SleepMlFeatures.kt` (95 orientation-invariant, gap-aware staging features), `SleepMlModels.kt` (`SleepStage`, `SleepWakeClassifier`), verified against Python fixtures in `SleepMlParityTest`.
- **Watch & phone:** `wear/.../monitor/SleepEpochCollector.kt`, `WatchSleepScreen.kt`, `phone/.../sleep/OnnxSleepStager.kt`, `SleepMlEvaluator.kt`, Room tables (`activity_changes`, `sleep_epochs`, `sleep_stages`), `RecordDao.previousReading` unioning sleep records, `ReportDocument` sleep section, `HealthPromptBuilder`, `PrivacyManager`/`WatchErasure` cleanup, and `PhoneLogExporter` (`sleep/sleep_epochs.csv`, `sleep/sleep_stages.csv`).
- See [Sleep Tracking](algorithms/SLEEP_TRACKING.md) and [`tools/ml/sleep-ml/`](../tools/ml/sleep-ml/README.md).

</details>

---

## 7. Watch Battery Life & Smoother Performance

A major focus of this fork is making the Galaxy Watch last longer between charges without sacrificing monitoring accuracy:

- **No more waking the watch every 2 seconds when idle:** Previously, the diagnostic logger polled every 2 seconds to check if logs needed saving to disk. Now it writes on demand only when something actually needs flushing.
- **Pauses live heart-rate streaming when your wrist screen dims:** Entering Wear OS Ambient Mode pauses unnecessary live heart-rate streaming until you wake the screen again.
- **Batched routine Bluetooth syncs & deferred log offloads:** Routine passive heart-rate syncs coalesce over a **10-minute** window (`SyncWorker.enqueueDeferred`) instead of waking the radio every batch—while keeping alerts, vitals, stress, stand probes, HRV, and sleep transitions immediate. Diagnostic logs and raw capture archives wait to offload until the watch is charging or reaches safe local thresholds (`10 MB` raw / `5 MB` logs / `50` files).
- **Targeted tile & complication refreshes:** Heart-rate ticks only refresh the **Heart Card** and **Heart Rate Complication** instead of poking unrelated watch surfaces.
- **Skips idle sensor locks & unnecessary motion listeners:** When neither SpO₂ nor skin temperature is due, background checks skip acquiring sensor locks and wake locks completely. Unneeded accelerometer/gyroscope listeners are skipped, and motion/wake locks are released during the 2-minute SpO₂ recheck wait.
- **New `PowerGuard` battery saver:** When your watch is in **Power Saver** mode or drops below **15% battery**, `PowerGuard` automatically throttles optional background workers and uncharged log uploads while preserving core monitoring and safety alerts.
- **Less sensor fighting, lighter UI icons & faster math:** Competing background sensor sessions on the watch are cleanly serialized so two checks never fight over the optical sensor at once; the heavy `material-icons-extended` library was replaced with curated vector icons in `:bubbles`; and heavy DSP/UI hot paths were optimized to use less CPU and memory.

<details>
<summary>Behind the scenes: Battery & performance changes</summary>

- Extracted `:logging` (`HLog`) with on-demand flush scheduling; added `PowerGuard`, `SyncWorker.enqueueDeferred`, deferred log offload thresholds, and serialized `BackgroundSensors.lock` in `:wear`.
- Tightened partial wake locks on `StandProbeWorker` and `IrnWindowWorker` (`WindowAlarm`), and reduced `WristState` IMU registrations.
- Replaced `material-icons-extended` with lightweight vector icons in `:bubbles`, and removed unnecessary memory allocations across `Biquad`, `PpgFeatures`, `HeartBaseline`, `StressBaseline`, and Compose UI lists.

</details>

---

## 8. Watch ↔ Phone Sync & Remote Measurements

### Fixed Remote Measurements Getting Stuck at 99% & Calibration Races
If you tap **"Measure"** on your phone app, a home-screen widget, or a Quick Settings tile to start a measurement or BP calibration on your watch:
- **Before:** When a measurement finished, the final result could get stuck behind routine background sync retry timers—leaving your phone screen hanging at **99%**—or slow `.hlbp` session writes after BP recording could trip the phone's 15-second `LOST` watchdog. Phone-initiated BP calibration could also trigger a dual-launch `BUSY` race, `RemoteActivityHelper` could stall opening watch screens, and a finishing Wear measurement could report completion before releasing its `coordinator.busy` flag.
- **In this fork:**
  - Interactive progress updates, cancels, and final `MeasureResult` messages use an **immediate priority lane** (`sendImmediate`) that bypasses routine retry backoff (while still saving a backup copy in the watch outbox so nothing can ever be lost).
  - Cancelling an operation (`CancellationException`) no longer tricks the sync engine into thinking the watch disconnected and triggering a backoff wait.
  - Background `SyncWorker` jobs coalesce cleanly instead of cancelling each other mid-transfer, deduplicate `measure/result` replays, and wait for the phone's `RECORD_ACK` confirmation before retrying.
  - Buffered `BpSessionLog` gzip I/O, added a post-recording heartbeat and immediate `sync.schedule()` in `BpSessionRunner`, and suppressed throwaway `RawCapture` duplication during BP sessions so BP saves never trip the `LOST` watchdog.
  - Coordinated phone-initiated BP calibration via `captureId` and `Features.REMOTE_CALIBRATION`, added an 8-second timeout and `/hl/v1/open` Data Layer fallback to `RemoteOpener`, released the Wear `RemoteMeasureCoordinator` busy flag **before** publishing terminal measurement states across all four Wear measurement ViewModels, and guarded `LogOffload` against deleting active log files during exports.

### Reliable Bluetooth/Data Layer Binding & Faster Handshakes
- **Fixed Google Play Services binding:** Removed a restrictive `BIND_LISTENER` permission attribute on `PhoneSyncService` and `WatchSyncService` that could prevent Google Play Services from binding and delivering watch–phone messages on some devices.
- **Handshakes never wait behind large files:** Narrowed internal locks, reset `PeerBackoff` on `CAPABILITY_CHANGED`, serialized `WatchSyncService` channel handling, and promoted BP calibration and `> 64 KB` outbox messages to `ChannelClient` streams so `HELLO` status checks and live measurement updates never stall behind large waveform or log file uploads.
- **Clock-jump & restart safe:** Peer retry backoffs are saved across watch restarts and handle device clock changes safely, while queued messages keep strict first-in, first-out (FIFO) order.

### Durable Background Phone AI & Safer Storage
- **Phone AI survives closing the app:** Previously, phone-side AI work (refining BP or running ECGFounder second opinion) happened in transient tasks. Now it runs through Android **WorkManager** (`RecordEnrichmentWorker`) with serialized ONNX Runtime access (`OnnxRuntimeLock`), so even if you swipe the app closed right after syncing, the AI finishes reliably.
- **No dropped preference updates (`DataStore 1.3.0`):** Upgraded `androidx.datastore:datastore-preferences` from `1.2.1` to stable `1.3.0` across all phone preference stores to fix the concurrent `DataStore.data` / `updateData` dropped-update race (`b/431787506`) and temp-file rename failure (`b/203087070`).
- **No memory spikes during sync:** Large waveforms and diagnostic logs stream in chunks instead of loading everything into memory at once.
- **Upgraded databases with deletion memory & sleep storage:** Both databases include performance indices and fork-specific tables—`WatchDatabase` (`v2 → v3`) and `HeartlineDatabase` (`v18`, adding `deleted_records` tombstones plus `activity_changes`, `sleep_epochs`, and `sleep_stages` alongside upstream's alert/emergency tables).

<details>
<summary>Behind the scenes: Sync protocol, storage & ViewModel changes</summary>

- `datalayer/.../DataLayerTransport.kt` & `RemoteOpener.kt`: `sendImmediate`, `CancellationException` propagation, persisted `PeerBackoff`, 8 s launch timeout, and `/hl/v1/open` fallback.
- `shared/.../sync/`: `Protocol.isSafeId`, bounded `WaveCodec` (`HLW1`) and buffered `BpSessionLog` (`HLBP`), `PhoneSyncSender` split from `PhoneSyncEngine`, `SyncMessageQueue` FIFO ordering, and `Features.REMOTE_CALIBRATION`.
- `wear/.../ui/`: `BpMeasureViewModel`, `EcgMeasureViewModel`, `HeartRateCheckViewModel`, and `QuickMeasureViewModel` mark `activeRelease` `@Volatile` and release `RemoteMeasureCoordinator.recording(false, ...)` before emitting terminal `StateFlow` values.
- `phone/.../ml/`: `RecordEnrichmentWorker`, `OnnxSupport` (`OnnxRuntimeLock`, `OnnxInferenceDispatcher`, atomic `extractModelAsset`).
- `gradle/libs.versions.toml`: `androidx.datastore:datastore-preferences:1.3.0`.
- See [System Architecture](architecture/ARCHITECTURE.md) and [Sync Protocol](architecture/PROTOCOL.md).

</details>

---

## 9. Privacy, Security & Language Polish

- **Full localization (zero hardcoded English or Persian strings):** Replaced upstream's hardcoded English and Persian strings in Trusted Contact Alerts, floating countdowns, and redesigned setup with 100% English (`values/`) and Simplified Chinese (`values-zh-rCN/`) XML resources with complete key and format-specifier parity across `:datalayer`, `:phone`, and `:wear`. Added Android 13+ per-app language support (`locales_config.xml` for `en` and `zh-CN`), per-contact `smsLanguage` (`auto` / `en` / `zh-CN`) so alert SMS follows your active app language by default, and locale-independent typed wire codes on `/hl/v1/help` so watch help notifications, errors, and dialer fallbacks always render in the watch's own language.
- **Explicitly blocks Android 12+ cloud backups & device transfers:** Added `data_extraction_rules.xml` on the phone to explicitly exclude all Heartline databases, waveform files, logs, and preferences from Android Auto Backup and cable/wireless phone-to-phone transfers—keeping your health data strictly on the devices you recorded it on.
- **HTTPS-only network rule:** Added `network_security_config.xml` forbidding any unencrypted HTTP traffic (`cleartextTrafficPermitted="false"`).
- **Private lock-screen notifications:** Health notifications default to private visibility on the lock screen so sensitive readings aren't displayed publicly before you unlock your phone.
- **Safer, CJK- & JSON-aware log redaction:** Diagnostic log redaction (`Redactor`) strips Chinese/Japanese/Korean (CJK) names alongside Latin names; `PhoneLogExporter` preserves valid JSON even when a redacted name matches JSON keywords (such as `"True"` or `"Null"`) and redacts every recovered line of truncated gzip log segments; diagnostic CSVs keep locale-safe numeric formatting (`Locale.US`); and strict path-ID validation prevents malformed filenames (`Protocol.isSafeId`).
- **Watch privacy erasure preserves self-updater:** `WatchErasure` wipes watch sleep and help state on full reset while preserving `WatchUpdater`.
- **No synthetic or demo data in app builds:** Simulated sensor (`fakeSensors`) and demo data (`demoData`) build flags and main-source generators are removed completely, with CI boundary checks and release APK DEX denylists preventing any test/fake/demo/synthetic classes from entering app artifacts.
- **Wellness wording & copy polish:** Non-diagnostic wellness phrasing in both English and Simplified Chinese, corrected `"History"` navigation spelling, and enriched "Share with AI" and report summaries.

---

## 10. Behind the Scenes: Architecture, Quality Checks & Windows Support

Even if you never open a single line of code, these structural upgrades matter because they **prevent accidental bugs** when new features are added and make every build safer:

- **Clear "walls" between app layers:**
  - All logging lives in its own `:logging` module (`HLog`), and direct `android.util.Log` calls are forbidden by automated checks.
  - All Samsung Watch SDK code is locked inside one folder (`wear/sensor/sdk/`), separated from measurement logic and UI.
  - Database tables/queries are confined to `data/` packages (including `EmergencyRepository`), and UI screens talk cleanly through ViewModels (no direct `koinInject` or `KoinPlatform` shortcuts inside Compose screens).
  - Non-UI managers stay decoupled from UI packages (`CountdownOverlay` and `EmergencyIntents.openHelpFactory` wired inside `PhoneModule`; `WatchHelpStore` kept outside `wear/ui/`).
  - Heavy coordinators were split into clean single-purpose classes (`EcgSessionRunner`, `BpSessionRunner`, `RecordIngestionCoordinator`, `HeartIngestionCoordinator`, `PhoneSyncSender`, `BpRefiner`, `BpDatasetExporter`, `PosturalAlertEvaluator`), verified by automated dependency-injection graph tests.
- **Automated guardrails (`CI`) on every change:**
  - Added `tools/ci/check-boundaries.py` to enforce the architectural walls above automatically.
  - Expanded `tools/ci/check-apks.py` to verify that phone and watch APKs share matching signing keys, app IDs, versions, bundled AI models, and un-obfuscated SDK/Data Layer classes.
  - Added an illustrated [System Architecture guide](architecture/ARCHITECTURE.md) (`docs/architecture/architecture-flow.png`) and synchronized all algorithm, protocol, and ML documentation.
  - Organized all Python ML scripts cleanly under `tools/ml/` (`ecg-eval`, `ecg-ml`, `bp-ml`, `sleep-ml`) and mirrored unit test folders to match app features.
- **Small-watch UI & Windows developer support:**
  - Refined `WeightConfirmScreen` (`34.dp` buttons + `labelSmall` hint) so 192 dp small round watches display cleanly without clipping or squishing.
  - Added Windows `.exe`/`.bat` tool discovery in `check-apks.py` and Windows-safe atomic writes + parallel `oxipng` in `tools/screenshots/sync.py` (upstream merged Windows Room migration and screenshot ordering fixes in `1484ddf` / `3e9a149` / `74ae34c`).
  - Eliminated compiler warnings, fixed resource/file-stream/ONNX/CloseGuard leaks, deduplicated Gradle setup, and isolated Paparazzi screenshot tests so automated checks run faster.

---

## 11. What Stayed the Same

Despite all the upgrades under the hood, Heartline's core identity, promises, and shared upstream capabilities remain unchanged:
- **Free & Open Source:** Still licensed under **AGPL-3.0** with full attribution to Selin and upstream Heartline contributors (see [README](../README.md) and [CHANGELOG](../CHANGELOG.md)).
- **Zero cloud, zero accounts, zero ads:** Your health data stays solely on your watch and phone unless you explicitly export or share it. The only network connection is the optional update check to GitHub.
- **Same supported devices:** Still built for **Samsung Galaxy Watch4 or newer** (Wear OS) paired with an **Android 8.0+ phone**.
- **Full shared feature set:** AMOLED dark and high-contrast light themes, 4-tab navigation, unified History with filters, Portrait A4 ECG and multi-metric visual PDF reports, cuff-calibrated Blood Pressure, all-day Heart Rate & HRV, SpO₂, Skin Temperature, Stress, Body Composition, "After Getting Up" postural reports, opt-in Trusted Contact Alerts with floating countdowns and Wear OS help/tile support, redesigned story onboarding, Watch Tiles & Complications, Phone Home Widgets, Quick Settings Tiles, CSV/PDF exports, truncated log export recovery, and "Share with AI" templates.

---

## 12. Plain-English Glossary

| Term | Plain-English Meaning |
|---|---|
| **Fork** | A separate copy of an open-source project maintained independently from the original creator's repository. |
| **Upstream / Original** | The original `selin2005/heartline` project that this fork started from (`0.0.2.282-beta.1`) and currently syncs through (`95e7d2a`). |
| **APK** | The installation file format for Android phone and Wear OS watch apps (like `.exe` on Windows). |
| **ECG (Electrocardiogram)** | An electrical recording of your heartbeat made by holding your finger on the watch button for 30 seconds. |
| **PPG (Photoplethysmogram)** | The optical pulse wave measured by shining green, red, or infrared LEDs from the bottom of the watch into your wrist. |
| **AFib (Atrial Fibrillation)** | An irregular, often rapid heart rhythm originating in the heart's upper chambers. Heartline looks for *signs* of it for wellness awareness, not medical diagnosis. |
| **Extra Beats (Upper / Lower)** | Early beats outside the main steady rhythm—either *supraventricular* (from the upper chambers) or *ventricular* (from the lower chambers). |
| **PR Interval** | The brief electrical pause between the heart's upper chambers squeezing and the lower chambers squeezing. |
| **HRV / RMSSD** | *Heart Rate Variability*—the tiny natural millisecond variations between consecutive heartbeats, used for stress and rhythm tracking. |
| **SpO₂** | An optical estimate of blood oxygen saturation (percentage of oxygen-carrying hemoglobin). |
| **Calibration & Baseline** | Comparing watch readings against your own upper-arm BP cuff (calibration) or your own multi-week usual resting levels (baseline) so the app adapts to *your* body. |
| **Prior** | A starting population "best guess" used by the math before you add enough personal measurements of your own. |
| **Second Opinion AI** | Large neural-network models running locally on your phone (**ECGFounder** for ECG, **PaPaGei-S** for BP, and **MS-TCN + BiGRU** for sleep stages) that double-check watch recordings without sending data to the internet. |
| **SRI (Sleep Regularity Index)** | A 0–100 score measuring how consistently you are asleep or awake at the same clock times across consecutive 24-hour days. |
| **Outbox / Sync / Backoff** | The watch's safe local waiting folder (*outbox*) that holds measurements until Bluetooth transfers them (*sync*) to your phone, pausing briefly between retries (*backoff*) if the phone is out of reach. |
| **CI (Automated Checks)** | Automated tests and safety verifiers that run on GitHub every time code changes, ensuring builds, algorithms, and privacy rules don't break. |

---

*Related reading: [README](../README.md) · [Full Changelog](../CHANGELOG.md) · [System Architecture](architecture/ARCHITECTURE.md) · [BP Algorithm](algorithms/BP_ALGORITHM.md) · [ECG Algorithm](algorithms/ECG_ALGORITHM.md) · [Heart Monitoring](algorithms/HEART_MONITORING.md) · [Postural Rise](algorithms/POSTURAL_RISE.md) · [Sleep Tracking](algorithms/SLEEP_TRACKING.md) · [Stress Monitoring](algorithms/STRESS_MONITORING.md) · [Vitals Monitoring](algorithms/VITALS_MONITORING.md)*
