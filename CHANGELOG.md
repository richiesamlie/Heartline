# Changelog

All notable changes to Heartline. Each release's notes are written by the Build workflow when the
release is made, and the app shows them under *What's new* after an update.

## Unreleased

### New
- **Automatic sleep tracking:** Automatic sleep duration, naps (`>= 20 min`), awakenings (`> 5 min`), Sleep Maintenance Efficiency (`TST/SPT`), overnight vitals (HR dip %, HRV, SpO2, strictly prior-night skin temperature delta), circular bedtime/wake baselines, Sleep Regularity Index (`SRI`), 7-night wellness insights, CSV/AI export support, and a watch Sleep summary screen.
- **On-device sleep stage estimates:** Added low-power hardware-batched 20 Hz accelerometer + passive HR 30-second epoch collection on the watch (`SleepEpochCollector`), Room v16 `sleep_epochs` and `sleep_stages` storage, an on-device MS-TCN + BiGRU ONNX ensemble (`sleep_staging_tcn_bigru.onnx`) estimating Wake, Light, Deep, and REM stages inside completed exact main sleep bouts (with shadow sleep/wake GBDT logging), hypnogram and stage breakdown cards on the phone Sleep screen, and diagnostic `sleep/sleep_epochs.csv` / `sleep/sleep_stages.csv` exports. When `ACTIVITY_RECOGNITION` is denied on the watch, clock-schedule (`23:00–07:00`) HR minutes no longer generate synthetic sleep bouts or stages, `SleepEpochCollector` stays disarmed, and the watch Sleep screen surfaces an **Allow** prompt.
- **Standalone watch updater:** Wear OS GitHub builds can now check for, download, and install updates directly on the watch with channel selection (excluded from Google Play builds).
- **Fork builds & dev channel:** Pointed update checks and repository release/issue links to `richiesamlie/Heartline`, added a top-of-README fork notice routing issues to this repository, automated dev pre-releases on pushes to `main`, and made Google Play `.aab` bundles opt-in in the Build workflow.

### Improved
- **BP optical perfusion validation & calibration cleanup:** Tightened `MAX_AC_DC` to `0.05` in `PpgFeatures`, required majority-valid seated calibration rounds with same-channel green/IR perfusion ratios in `referencePerfusionIndex()` / `BpPipeline` so missing or noisy green optical offsets cannot poison IR fallback ratios, and removed the unused 4th standing calibration round from the phone UI (`BpModels`).
- **ECG pacemaker guard & retrained rhythm models:** Skipped the phone ECGFounder second opinion when pacemaker/ICD is indicated in health answers or BP profile, fixed `mitdb_232` ectopic-before-bradycardia labeling in `tools/ml/ecg-eval/convert.py`, enforced per-short-database `<= 1%` normal AFib bounds in `limited_threshold`, and retrained both watch (`rhythm_model.json`, `sinus_beneath_model.json`) and phone (`second_opinion_model.json`) models.
- **Watch4 sleep staging, early wake & watch summary sync:** Switched Track 2 sleep staging and overnight GBDT normalization to within-night HR (`SleepHrNormMode.NIGHT`), sanitized single-sample accelerometer spikes (`nMot <= 1`), preserved sub-BPM passive HR precision as `Double`, lowered `MIN_MOT_COVERAGE` to `0.25` and `EARLY_WAKE_MIN_TRAILING_MOT_RATIO` to `0.30` for sparse Watch4 AP-suspend mornings, added `MODEL_SIGNATURE_VERSION = 2` (`v2:`) staging signatures for automatic upgrade re-staging, retrained all three sleep models (`sleep_staging_tcn_bigru.onnx`, `overnight_motion_hr_gbdt.json`, `freeliving_motion_gbdt.json`) with 95 orientation-invariant gap-aware features and Watch4-sparse augmentation, added early morning wake detection (`detectEarlyWakeEndMs`), and synced compact `StagedSleepSummary` updates back to the watch.
- **Blood pressure classical prior damping & benchmark alignment:** Damped `BpEstimator` population priors and decoupled per-feature prior standard deviations to prevent noisy APG/`areaRatio` calibration jitter from amplifying drift (checked offline against external VitalDB and One-Month Wrist PPG datasets, not bundled in this repository), and aligned `tools/ml/bp-ml/evaluate_embedders.py` with the Kotlin 53-dim morphology embedder and independent diastolic gate.
- **Blood pressure, ECG, and monitoring algorithms:** Upgraded blood pressure (including algorithm 7), ECG/ECGFounder, irregular-rhythm notification rule 3 and heart-rate merging, postural rise, stress, vitals, and body composition logic, retrained the `long_pr` model, and synchronized algorithm and ML documentation.
- **Watch battery life:** Replaced idle 2-second log polling with on-demand flushes, narrowed wake locks and sensor holds, paused live heart-rate streaming in ambient mode, limited tick refreshes to heart-rate surfaces, throttled optional background work in Power Saver or below 15% battery, coalesced routine passive HR Bluetooth syncs over a `10 min` deferred window (`SyncWorker.enqueueDeferred`) while keeping alerts, vitals, stress, stand probes, HRV, and activity/sleep transitions immediate, deferred diagnostic `HLog`/`RawCapture` archive offloads until charging or safe local buffer thresholds (`10 MB` raw / `5 MB` logs / `50` files), and re-checked `VitalsWorker` schedules after acquiring `BackgroundSensors.lock` to prevent duplicate concurrent SpO2 and temperature runs.
- **Signal & safety guardrails:** Required strict sensor contact, signal quality, and numeric validity checks across ECG, PPG, SpO2, and blood pressure so unreliable readings fail closed instead of guessing; aligned phone–watch blood pressure range thresholds (`>= 180 / >= 120`), ECG second-opinion settings, and minimum profile age (18); and improved Chinese translations, wellness wording, and CJK name redaction in logs.
- **Stress & HRV calibration:** Adjusted cold-start stress bounds to daytime resting norms (12–62 ms) and fixed a baseline-learning deadlock so personal baselines update from both background and resting manual checks.
- **Performance:** Serialized competing background sensor sessions on the watch and reduced hot-path work across DSP, caching, and UI updates.
- **Architecture & code organization:** Enforced layered module boundaries across `:shared`, `:logging`, `:datalayer`, `:phone`, and `:wear` by extracting `HLog` into `:logging`, confining Room entities and DAOs to `data/` packages, isolating Samsung SDK adapters in `wear/sensor/sdk/`, extracting session runners and ingestion/evaluation coordinators, removing upward UI imports and `koinInject` calls from main Compose sources in favor of ViewModels, reorganizing ML tools under `tools/ml/` and UI/test packages by feature, and adding phone/wear DI graph tests.
- **On-device ML & phone enrichment:** Added durable WorkManager processing (`RecordEnrichmentWorker`), serialized ONNX Runtime inference and model extraction (`OnnxSupport`), blood pressure embedding and trained-model caching, non-overwriting ECG second-opinion updates, and a stale remote-session watchdog guard.
- **Retrained ECG & phone second-opinion models:** Retrained the watch beat, rhythm, sinus-beneath, and long-PR models with patient-grouped nested cross-validation, shared patient folds, calibrated output probabilities, and scale/duration-invariant rhythm features (preserving CinC/MIT-BIH performance at 0.3× wrist voltage while improving beat PPV and early-beat reporting); upgraded the phone's ECGFounder second-opinion model to full algorithm 4 inputs across all six datasets with nested CV and logit calibration.
- **Updates, CI & documentation:** Consolidated phone and watch GitHub update downloads into shared `GitHubReleaseClient`, added `If-None-Match` (`ETag`) caching and automatic `github.com/releases.atom` + `SHA256SUMS` rate-limit fallback (HTTP `403`/`429`) in `GitHubReleaseClient` and `Releases` for both phone and watch updaters, deduplicated Gradle build configuration and pruned unused catalog entries, expanded CI boundary, APK, and release checks, and aligned `CONTRIBUTING.md`, `docs/architecture/PROTOCOL.md`, and `docs/architecture/ARCHITECTURE.md`.

### Fixed
- **No synthetic or unmeasured fallback data in app builds:** Removed `demoData` and `fakeSensors` build flags and moved synthetic waveform generators and fake sensor doubles to `test`/`testFixtures`, kept legacy demo cleanup and added case-insensitive `demo-` ingestion rejection and `bp_validations` / watch calibration purging, eliminated clock-schedule sleep fallbacks on the watch and unmeasured SpO2/heart-rate population priors in UI, removed the `WidgetConfigActivity` sample fallback and synthetic watch `HeartRateScreen` waveform, hardened missing-input fallbacks across BP/body/stress/sleep/notifications, and added static (`check-boundaries.py`) and DEX (`check-apks.py`) denylists.
- **BP post-recording sync & capture overhead:** Buffered `BpSessionLog` gzip encode/decode I/O, added a post-recording heartbeat and immediate `sync.schedule()` after saving BP records in `BpSessionRunner` so slow `.hlbp` persistence cannot trip the phone's 15 s `LOST` watchdog, suppressed throwaway `RawCapture` sample recording during BP sessions, and stopped logging `"watch screen hidden, still measuring"` after remote sessions finish.
- **Watch–phone link, BP calibration & log export reliability:** Fixed phone-initiated blood pressure calibration dual-trigger `BUSY` races by coordinating calibration launches via `captureId` and `Features.REMOTE_CALIBRATION`; added timeouts and Data Layer `openOnWatch` fallback when `RemoteActivityHelper` stalls; reset sync peer backoff on `CAPABILITY_CHANGED` and deduplicated `measure/result` replays; routed blood pressure calibration and >64 KB outbox messages over `ChannelClient`; prevented `LogOffload` from deleting active log files during export and skipped duplicate BP session BLE transfers.
- **Phone updater hardening, passive HR bounds & fork hygiene:** Moved phone `Updater.download` file operations onto `Dispatchers.IO`, abandoned failed `PackageInstaller` sessions in `Updater.install`, aligned `PassiveHeartRateService` heart-rate bounds (`25..230` bpm) with `HeartBaseline`, updated bundled legal notices, and synchronized algorithm/architecture docs and fork workflow/issue links.
- **ECG second-opinion inverted polarity & Windows APK verification:** Exported `inverted` flags in `EcgDatasetReport`, added `--inverted` alignment to `tools/ml/ecg-ml/ecgfounder_features.py` so training matches runtime `EcgSecondOpinion` polarity handling, retrained `second_opinion_model.json`, and updated `tools/ci/check-apks.py` to find `.exe`/`.bat` Android build tools on Windows.
- **ECG rhythm gating & template export:** Required clean-interval share bounds in `RhythmFeatures.sinusLike`, exported upright ECG morphology templates in `EcgAnalysis.template` to match runtime polarity, and added regression coverage across blood pressure, ECG, heart, postural rise, stress, vitals, and body composition checks.
- **Blood pressure personal model & ECG second-opinion gating:** Fixed `BpRefiner` blocking algorithm 6 watch readings behind an unreachable gate, leaking non-steady/range-only cuff checks into personal training, and overwriting original watch anchors across repeated checks; updated `HybridBpModel` to trace-normalized dual ridge with decoupled bias and independent nested-LOO systolic/diastolic regularization; and removed the `POOR_RECORDING` short-circuit in `EcgSecondOpinion` so clean waveforms still receive a phone second opinion (with `sinus_beneath` gated properly).
- **Watch–phone sync:** Fixed `PhoneSyncService` and `WatchSyncService` binding with Google Play Services, stopped retry backoffs and `HELLO` handshakes from stalling behind file uploads, and persisted sync peer backoff across restarts.
- **Remote measurement sync:** Fixed remote measurement completion stalling at 99% on watch sync by sending interactive state updates, cancels, and `MeasureResult` immediately past routine peer backoff (while still persisting results to the outbox), propagating `CancellationException` without triggering backoff, coalescing in-flight `SyncWorker` runs while awaiting async `RECORD_ACK` deliveries, and ignoring late launches for already-cancelled sessions.
- **Sensor contact & beat-gap guards:** Added a 15-second no-contact timeout to stop quick blood pressure sessions from hanging off-wrist, aligned precise blood pressure lift debounce (300 ms) and post-start lead-off timeout (10 s) with ECG contact rules while preserving indefinite pre-touch wait and recording `precise.startNs` for replay, paired ECG and PPG per valid sample across minor dropped batches, and excluded PAT beats spanning > 4 consecutive missing PPG samples instead of interpolating across gaps.
- **Updater & resource reliability:** Restricted in-app update downloads and redirects to HTTPS GitHub hosts with package verification, serialized concurrent measurement starts, and closed Data Layer, file stream, and ONNX resource leaks.
- **CI, docs & Windows development:** Fixed Room migration tests and screenshot sync ordering on Windows, fixed the README dev release badge label and `*-dev*` tag sorting, resolved compiler warnings and test CloseGuard leaks, added CI architecture boundary checks (`tools/ci/check-boundaries.py`), updated blood pressure algorithm docs (`docs/algorithms/BP_ALGORITHM.md`), and sped up CI and Paparazzi checks.
- **Security & privacy hardening:** Enforced safe path-segment ID checks (`Protocol.isSafeId`), bounded waveform and BP session codecs, locale-safe formatting, Android 12+ backup and device-transfer exclusion rules (`data_extraction_rules.xml`), private lock-screen notification defaults, and log and CSV redaction.
- **Watch sensors & monitoring reliability:** Hardened `SdkSensorGateway` lifecycle teardown, thread-safe sensor adapters, background monitoring preemption and alarm/retry handling, accurate remote measurement recording state, and resilient tiles and complications.
- **Sync, persistence & logging durability:** Streamed outbox waveforms and logs without unbounded buffering, added Room migrations (`WatchDatabase` v3 and `HeartlineDatabase` v14 with indices and `deleted_records` tombstones), preserved FIFO sync queue ordering, handled clock jumps in peer backoff, and made settings, session writes, and segmented logging thread-safe.

## 0.0.2.305-beta.1 — 2026-12-18

### New
- **Automatic sleep tracking & sleep stages:** Tracks sleep duration, naps, awakenings, efficiency, overnight vitals, and regularity automatically, with on-device sleep stage estimates (Wake, Light, Deep, and REM), a phone hypnogram and stage breakdown, early morning wake detection, and a synced sleep summary on the watch.
- **Standalone watch updates:** Check for, download, and install Heartline updates directly from *Settings → Version* on Wear OS GitHub builds, with Stable, Beta, and Development update channels.

### Improved
- **Blood pressure, ECG, and monitoring accuracy:** Upgraded blood pressure estimation (Algorithm 7 with stabilized priors and stricter optical perfusion validation), retrained watch ECG rhythm/beat/long-PR models and the phone ECGFounder second-opinion model, added a pacemaker/ICD guard for phone ECG second opinions, and upgraded irregular-rhythm, postural rise, stress, and vitals monitoring.
- **Watch battery life & phone responsiveness:** Coalesced routine background heart-rate Bluetooth syncs, deferred diagnostic log offloads until charging or buffer limits, prevented duplicate concurrent SpO2 checks and redundant flash writes, bounded Home screen database queries, and reduced scroll and widget overhead on the phone.
- **Update reliability:** Added ETag caching and an automatic GitHub release-feed fallback so in-app update checks continue working smoothly even when GitHub's API rate-limits requests.
- **Stricter signal & safety checks:** Tightened wrist-contact, signal-quality, and numeric validity checks across ECG, PPG, SpO2, and blood pressure so unreliable readings fail safely instead of guessing, and removed the unused standing blood-pressure calibration step.
- **Documentation, terms, and policy updates.**

### Fixed
- **Watch–phone sync & remote measurements:** Fixed remote measurements stalling at 99%, prevented duplicate blood-pressure calibration races, routed larger transfers reliably over Data Layer channels, and improved reconnection recovery after Bluetooth drops.
- **No synthetic fallback data:** Removed test/demo fallbacks from app builds, stopped clock-schedule guesses when activity permission is denied, and added clean prompts when permissions are missing.
- **Sensor contact, SpO2, and stress reliability:** Fixed quick blood-pressure off-wrist hangs, improved ECG/PPG gap handling, fixed cold-start stress baseline learning, and improved updater download resume and installer session cleanup.

## 0.0.2.282-beta.1 — 2026-10-25

### Fixed
- Fixed an issue where the app failed to install on some phones (such as ColorOS devices) due to how the installation package was signed.

## 0.0.2.281-beta.1 — 2026-10-24

### New
- Heartline is now available in Simplified Chinese, on both your phone and your watch.

### Thanks
- A big thank-you to @xiangshoujimo for translating the whole app into Simplified Chinese, for phone and watch alike!

## 0.0.2.279-beta.1 — 2026-10-19

### New

- Your watch now keeps an eye on your heart rate after you get up. If it jumps sharply from your resting level, Heartline takes note — and if that happens on 3 days within 2 weeks, you'll get a wellness notice to check in with how you're feeling. This runs as part of heart monitoring with no separate switch, and it stays off if AFib or a pacemaker has been detected.

### Improved

- ECG results are more descriptive: extra beats are now sorted by where they come from (upper or lower chambers), frequent extra beats are called out, rhythms with extra beats get clearer names, and a long PR interval gets its own note.
- Documentation, terms, and policy updates.

## 0.0.2.230-beta.1 — 2026-10-18

### Improved

- Large titles now sit right under the app bar and take up less room at the top of the screen, leaving more space for your content.
- When a reading doesn't look trustworthy — for example, if your wrist moved during it — the app now asks you to measure again or check your profile instead of showing the number.
- Your watch and phone now check in with each other less often in the background, and the watch tells the phone which measurements it supports.

### Fixed

- SpO2 measurements that end early now show the actual reason, like a weak signal, instead of always saying "Wear your watch."
- Background heart rate readings no longer lose beats that were wrongly thrown out, so your rhythm data has fewer gaps.
- Body composition exports now show the phase angle the same way the app does.
- A warm night now only counts as a sign of illness when there are at least four of your usual nights to compare it with, so stress tracking isn't held back as often.
- More background SpO2 readings make it through instead of being rejected by overly strict checks.
- Pulse arrival time is left out when the heartbeats disagree too much, instead of showing a number that can't be trusted — for ECG records and blood pressure estimates alike.
- Syncing no longer gets stuck when one stream stalls, and your watch eases off when your phone isn't nearby.
- Diagnostic exports no longer include your name, birth date, height, or weight.

## 0.0.2.221-beta.1 — 2026-10-10

### Changes
- Watch: opening a screen that is already open no longer restarts it
- Blood-pressure evaluation: compared with showing the calibration's mean
- Blood pressure: the diastolic ± keeps the calibration's own diastolic misfit
- Blood pressure on a watch without green: the infrared becomes the pulse wave
- Measuring from the phone: the watch no longer loses the request or stops when its screen goes off
- Documentation, terms and policy updates

## 0.0.2.220-beta.2 — 2026-10-10

### Changes
- Watch: curved guide text and a clearer globe, the ECG screen as before, crown scrolling

## 0.0.2.220-beta.1 — 2026-10-09

### Changes
- Measuring: percent instead of seconds, steady progress, a calm ECG and the globe on the phone
- Watch: the particle globe replaces the bubble on every measuring screen
- Phone: run measurements from the phone and follow them with the bubble
- Watch: measurements started from the phone, and bubbles on every measuring screen
- Protocol for measurements started from the phone
- Measuring bubbles: a glossy 3D bubble for every metric
- Large titles sit under the app bar; screens make room for the keyboard
- Daytime SpO2: finer stillness, stop at the first movement, one more start
- Rhythm windows: an alarm wakes the watch at 90 s to end the window
- Documentation, terms and policy updates

## 0.0.2.116-beta.3 — 2026-10-08

### Changes
- Blood oxygen by day: wait for a still arm instead of trying and failing
- Blood oxygen tries on the phone: "Today on your watch"
- Blood oxygen every 30 minutes for breathing conditions
- Blood oxygen by day too: retries that reset, low readings only when confirmed
- BackgroundWindow.endReason: wrap the off-wrist rule within the line limit (ktlint)
- No background sensor on the charger; rhythm windows end by their readings, not by timers

## 0.0.2.116-beta.2 — 2026-10-06

### Changes
- Monitoring review: rhythm windows keep the personal limits, ECG notes kept, no sensor clashes
- No false irregular rhythm in a smooth sleeping rhythm; watch readings grouped by stretch

## 0.0.2.116-beta.1 — 2026-10-05

### Changes
- Read background windows by the readings' own time, and show the watch's readings everywhere
- BP algorithm 6.5: five corrections found by the full specification
- Write the complete blood-pressure algorithm specification
- BP algorithm 6.4: measured on real cuff checks, no forearm correction, coupled diastolic

## 0.0.2.115-beta.3 — 2026-10-03

### Changes
- Update downloads that survive leaving the screen and continue where they stopped
- Release notes in the app: hide comments, show quotes and italics
- Fix what a real watch log showed: temperature, window warm-up, alert logs
- No heart-rate notice compared with a usual that doesn't exist yet
- Stress monitoring, monitoring setup with health questions, and no rhythm card on Home
- Background blood oxygen and skin temperature monitoring
- All-day heart rate keeps recording when heart monitoring is off
- Personal heart-rate limits, one heart monitoring switch, and a 60-day simulation
- Heart alerts that know about exercise and sleep, and fewer false rhythm notifications
- Fix the Telegram group link, add the ECG GIF and a Samsung disclaimer
- Documentation, terms and policy updates

## 0.0.2.115-beta.2 — 2026-09-30

### Improved
- Blood pressure estimates now follow changes away from your last calibration and show a more honest ± range.
- Updated documentation, terms, and policy.

### Fixed
- Measurements stopped early or ended by an error no longer lose their data — everything recorded up to that point is saved and sent to your phone, with cuff readings kept alongside their sessions.

## 0.0.2.115-beta.1 — 2026-09-29

### Improved
- Diagnostic logs are now compressed and stored in segments, so weeks of logs fit on your watch and phone without filling them up — your existing logs are kept.
- Updated our documentation, terms, and privacy policy.

### Fixed
- Fixed blood pressure calibration on some watches (like the Galaxy Watch6) where the pulse wave could be read upside down, so you're no longer asked to calibrate again after every measurement.

## 0.0.2.112-beta.1 — 2026-09-29

### New

- ECG recordings with a rhythm result — clear illustrations show where to put your finger, and a built-in second opinion reviews each recording.
- Blood pressure estimates with a ± range, calibrated and refined with your own cuff readings.
- Heart rate, blood oxygen (SpO2) and stress measurements on the watch.
- Heart-rate range charts for a day, week or month.
- Body composition on the watch and phone: fat, muscle and more, with trends, ranges and your body type.
- Set today's weight with the rotating bezel — one click, one step.
- Live animations on every measuring screen, driven by the sensor data.
- A personal watch home screen: a greeting by name, today's check-ins and your metrics in the order you measure them.
- Watch tiles for heart rate, blood pressure, quick measure, wellness and stress, all updating live.
- Watch-face complications for every metric, plus an ECG shortcut.
- Confetti that bursts in from the round edge on your birthday and when all check-ins are done.
- Daily check-ins with a streak, results shown against your usual range, an accent colour, distinct vibrations and a weekly summary.
- Phone home-screen widgets: a health dashboard, one widget per metric and a one-tap measure button.
- Quick Settings tiles that start a measurement on the watch and show the latest reading.
- All settings sync between phone and watch, including heart-rate and irregular-rhythm alerts.
- Export results as an ECG PDF, CSV file or image, with an editable file name and an option to include your name.
- Share exports straight to AI apps — Claude, ChatGPT, Gemini and Grok have their own tiles.
- Export the phone's and watch's logs from Help & diagnostics, with personal details removed.
- In-app updates with a choice of stable, beta or dev channel, and a "What's new" note for each release.
- Links to the source code and the Telegram community.
- A new One UI-style app icon for phone and watch.

### Improved

- Documentation, Terms of Use and Privacy Policy updates.
