# Automatic sleep tracking

Heartline tracks sleep automatically with **no extra battery** by reusing the watch's Health Services passive activity recognition (`USER_ACTIVITY_ASLEEP` / `PASSIVE` / `EXERCISE`) alongside overnight background heart rate, HRV, blood oxygen, skin temperature, and stress.

Heartline is a wellness app, not a medical device. Sleep metrics, regularity indices, and insights never diagnose sleep disorders or clinical insomnia.

Code:
- `shared/.../sleep/Sleep.kt`: bout segmentation, awakening criteria, `18:00–18:00` day attribution, overnight vitals alignment, circular bedtime/wake baseline, Sleep Regularity Index (`SRI`), and 7-night wellness insights (`SleepAnalyzer`).
- `wear/.../monitor/`: `PassiveHeartRateService` records `ActivityChange` transitions in `WatchSettingsStore` and flushes sleep-boundary transitions promptly to the phone via `HrBatch.activities`; `WatchSleepScreen` renders a lightweight read-only summary on the watch.
- `phone/.../data/HeartData.kt` (`activity_changes`, Room v15), `phone/.../ui/sleep/` (`SleepViewModel`, `SleepScreen`), `DataExporter`, `ResultSummary`, and `Reminders`.

Settings and the monitoring setup are described in [HEART_MONITORING.md section 7](HEART_MONITORING.md#7-settings-a-recording-switch-a-monitoring-switch-and-its-parts-monitorsettings).

## 1. Research and key numbers

| Source | Finding | Used for |
|---|---|---|
| Watson et al. 2015 (*Sleep*, AASM/SRS) | Adults should sleep **≥ 7 hours** regularly for optimal health | Default goal range and `RECOMMENDED_MIN_SLEEP_MINUTES = 7 h` floor for chronic short-sleep insights |
| Hirshkowitz et al. 2015 (*Sleep Health*, NSF) | Recommended sleep: **7–9 h** (adults 18–64), **7–8 h** (65+) | Goal slider bounds (`5–12 h`, default `8 h`) and non-diagnostic reference framing |
| Ohayon et al. 2017 (*Sleep Health*, NSF consensus) | Strong consensus for duration, WASO (**≤ 20 min** adults / **≤ 30 min** older adults), awakenings (**> 5 min**, **≤ 1/night**), and Sleep Efficiency (**≥ 85%** `TST / TIB`); weak consensus for exact stage %s as public sleep-quality metrics | Counting `wakeupCount` strictly at `> 5 min` (`MIN_AWAKENING_MS`), excluding sleep-stage guesses in v1, and clarifying Sleep Maintenance Efficiency (`TST / SPT`) |
| van Hees et al. 2015 (*PLoS ONE*), 2018 (*Sci Rep*, GGIR/HDCZA) | Free-living multi-night sleep window extraction validates bridging sustained inactivity blocks across `< 60 min` wake gaps and selecting the longest consolidated block per 24 h as main SPT; 15–20 min floor rejects brief sedentary periods | `MAX_WAKE_GAP_MS = 60 min`, `MIN_BOUT_ASLEEP_MS = 20 min`, longest consolidated bout per day as `SleepDay.main`, shorter bouts as `SleepDay.naps` |
| Phillips et al. 2017 (*Sci Rep*); Fischer, Klerman & Phillips 2021 (*Sleep*) | **Sleep Regularity Index (SRI, 0–100)**: probability that any two timepoints 24 hours apart have the same sleep/wake state (`200 × P(match) − 100`), capturing circadian variability across fragmented nights, shift schedules, and naps without normality or single-bout assumptions | `SleepAnalyzer.sri` over minute-level asleep/awake grids across trailing consecutive 24 h pairs |
| Windred et al. 2024 (*Sleep*, UK Biobank, *n* = 60,977) | Population median SRI **81.0** (IQR **73.8–86.3**); more regular ~1 h day-to-day sleep timing is associated with 20–48% lower all-cause mortality | Grounding `SRI_LOW_THRESHOLD = 72` (below UK Biobank Q1) and `SRI_STEADY_THRESHOLD = 75` |
| Ben-Dov et al. 2007 (*Arch Intern Med*); Eguchi et al. 2009 (*J Hypertens*); Quer et al. 2020 (*PLoS ONE*, *n* = 92,457) | Normal nocturnal HR dip is **≥ 10%** (typical ~12.7% vs. awake daytime rest); `< 10%` defines nondipping/blunted nocturnal dipping | `hrDipPercent` comparing sleeping mean BPM against **median** awake daytime `REST` BPM |
| Stein & Pu 2012 (*Sleep Med Rev*); Shaffer & Ginsberg 2017 (*Front Public Health*) | Nocturnal parasympathetic dominance elevates RMSSD in sleep; ultra-short vagal HRV is invalid during AFib or paced rhythms | Overnight RMSSD median across sleep windows, suppressed when `hrvUnreadable` is true |
| Altini & Kinnunen 2021 (*Sensors*); Smarr et al. 2020 (*Sci Rep*); Mishra et al. 2020; Alavi et al. 2022 | Multi-sensor nocturnal HR, HRV, SpO2, and wrist skin temperature deltas relative to trailing prior personal baseline detect acute physiological strain and illness early | `SleepNightVitals` computing `skinTempDeltaC` strictly against `< day` prior nights |
| Chinoy et al. 2021 (*Sleep*); de Zambotti et al. 2019, 2024 (*Sleep*) | Consumer wearables achieve high sleep sensitivity (**≥ 93%**) but low wake specificity (**18–54%**), systematically underestimating WASO and degrading on disrupted nights; epoch-by-epoch (EBE) + Bland-Altman evaluation is mandatory before trusting automated algorithms | Transparent Known Limits section for Health Services v1 and mandatory EBE + Bland-Altman validation gate for any future v2 ML model |

## 2. Signals and sync (no extra battery)

1. **Exact transitions (`ActivityChange`).** When `PassiveHeartRateService` receives `UserActivityInfo` from Health Services Passive Monitoring, it stores `(atMs, WatchActivity)` in `ActivityTimeline` (48 h rolling retention on the watch). Every `HrBatch` carries recent `activities`, and transitions into or out of `ASLEEP` immediately enqueue a lightweight `HrBatch` so bedtime and wake-up sync promptly without keeping a dedicated sleep sensor running.
2. **Phone persistence (`activity_changes`).** Room v15 (`MIGRATION_14_15`) stores `ActivityChangeEntity(atMs PK, activity)` idempotently.
3. **Historical fallback (`HrMinute`).** For nights recorded before watch/phone v15 (outside the `[minAtMs − 1 h, maxAtMs + 1 h]` exact transition coverage window), `SleepAnalyzer.extractBouts` falls back to `HrContext.SLEEP` minutes in `hr_minutes`, bridging 5–10 minute passive polling intervals up to `HR_MINUTE_CONTIGUOUS_GAP_MS = 20 min` and tagging those bouts `SleepPrecision.APPROXIMATE`.

## 3. Bout segmentation, awakenings, and day attribution

- **Micro-blips dropped:** Any consolidated bout with total asleep duration under `MIN_BOUT_ASLEEP_MS = 20 min` is discarded to reject quiet seated periods or transient classifier false positives (van Hees et al. 2015, 2018).
- **Brief wakeups merged (`<= 60 min`):** Consecutive asleep intervals separated by `<= MAX_WAKE_GAP_MS = 60 min` are merged into one `SleepBout`, recording explicit `SleepSegment(kind = AWAKE)` intervals and summing all awake minutes into `awakeMs` (WASO). Gaps longer than 60 minutes split into separate bouts.
- **Awakening count threshold (`> 5 min`):** Following Ohayon et al. (2017), `SleepBout.wakeupCount` counts merged `AWAKE` segments strictly longer than `MIN_AWAKENING_MS = 5 min`, while `<= 5 min` arousals still appear on the timeline and count toward `awakeMs`.
- **Unclosed sleep:** An `ASLEEP` transition with no later `PASSIVE`/`EXERCISE` transition closes at the first subsequent non-`SLEEP` `HrMinute`, or at `nowMs` while `nowMs - startMs <= MAX_OPEN_SLEEP_MS = 16 h`.
- **Sleep Maintenance Efficiency (`TST / SPT`):** `SleepBout.efficiencyPercent = round(100 × asleepMs / totalSpanMs)` measures time asleep between watch-detected sleep onset and final wake (**Sleep Maintenance Efficiency** `TST / SPT`). Because passive wrist activity detection cannot observe waking time in bed before falling asleep (sleep-onset latency), this value runs systematically higher than clinical polysomnography Sleep Efficiency (`TST / TIB`, NSF `≥ 85%`) and is labeled *"asleep share"* in the UI.
- **18:00–18:00 night attribution:** Every bout belongs to `SleepAnalyzer.dayOf(endMs, zone)`: before `18:00` belongs to that calendar date, from `18:00` onward belongs to the next calendar date (matching `HeartHistory` and `VitalsBaseline`).
- **Main sleep vs. naps:** The longest bout (by `asleepMs`) on a day is `SleepDay.main`; shorter bouts on the same day are listed separately as `SleepDay.naps`.

## 4. Overnight physiology (`SleepNightVitals`)

For each day's `main` sleep window `win = [startMs, endMs]`:
- **Heart rate & nocturnal dip:** Mean and minimum `HrMinute` BPM inside `win`. `hrDipPercent` compares sleeping mean BPM against the **median** of awake `HrContext.REST` minutes within `±18 hours` excluding `win` (requiring `≥ 5` `REST` minutes):

  ```
  hrDipPercent = round(100 × (awakeRestMedian − sleepMeanBpm) / awakeRestMedian)
  ```

  Using the median rather than a lower tail percentile avoids systematically understating nocturnal dipping when daytime resting values span quiet sitting and post-movement recovery (Ben-Dov et al. 2007; Eguchi et al. 2009; Quer et al. 2020).
- **HRV:** Median `rmssdMs` across sleeping `HrMinute`s and `StressSample`s inside `win` (omitted when `HealthContext.hrvUnreadable` is true, e.g., AFib or pacemaker).
- **Blood oxygen:** Median and minimum `Spo2Sample` inside `win` (preferring primary readings over confirmation re-checks), plus count of primary readings `< 90%`.
- **Skin temperature (`skinTempDeltaC`):** Median of `counted` `TempSample`s inside `win` (requiring `≥ 4` readings) minus personal baseline (`VitalsLimits.tempBaseline` when available, or strictly **prior** nights in `(day − 28) until day`, requiring `≥ 3` prior nights). Because `nightTempMedians` excludes the night being evaluated (`< day`), a warm febrile night never dilutes its own baseline. Scaled by `9/5` without adding `32` when Fahrenheit is selected.

## 5. Circular baseline, Sleep Regularity Index (SRI), and weekly insights

### Circular clock statistics (`SleepAnalyzer.baseline`)
Naive arithmetic averaging or fixed hour shifts wrap across noon or midnight for late sleepers and shift workers. Over trailing `windowDays = 28` days (requiring `≥ 5` nights), `SleepAnalyzer.baseline` transforms every clock time $m \in [0, 1440)$ minutes into unit-circle angle $\theta = 2\pi m / 1440$:

1. Circular mean angle: $\bar{\theta} = \operatorname{atan2}\!\left(\sum \sin \theta_i,\; \sum \cos \theta_i\right) \mapsto \bar{m} \in [0, 1440)$.
2. Signed shortest-arc deviations $\delta_i \in [-720, +720)$ around $\bar{m}$.
3. Median clock time `(round(m̄ + median(δ)) mod 1440)` and robust circular spread `1.4826 × MAD(δ)` (in minutes).

This handles both midnight-spanning sleepers (`23:30` / `00:30` -> `00:00`) and daytime-sleeping shift workers (`11:30` / `12:30` -> `12:00`, `18:15` / `19:15` -> `18:45`) identically without hardcoded shifts.

### Sleep Regularity Index (`SleepAnalyzer.sri`)
Following Phillips et al. (2017) and Windred et al. (2024), for each consecutive pair of observed sleep days $(d, d + 1)$ in the trailing window (requiring `≥ 5` consecutive day pairs), Heartline builds minute-by-minute binary sleep/wake arrays `1440 min` wide across `[18:00_{d−1}, 18:00_d)` covering all asleep segments from both `main` and `naps`:

```
matchRate = matchingMinutesAcrossAllPairs / (pairCount × 1440)
SRI       = clamp(round(200 × matchRate − 100), 0, 100)
```

Exact identical schedules score `100`; random uncorrelated schedules score `0` (negative anti-correlated values `< 0` are clamped to `0` for display). Population norms from UK Biobank (*n* = 60,977, Windred et al. 2024): median `81.0`, IQR `73.8–86.3`.

### 7-night wellness insights (`SleepAnalyzer.insight`)
Requiring `≥ 4` recorded nights in the trailing 7 days (comparing against prior 28-night personal baseline `today − 7`, or against user goal when no prior baseline exists yet):
- **`SHORTER_WEEK`:** 7-night mean asleep duration is `≥ 45 min` below prior personal usual, OR `< 7 h` (`RECOMMENDED_MIN_SLEEP_MINUTES`) and `≥ 45 min` below user's Sleep goal (`comparedToGoal = true` catches chronic short sleepers even after their baseline adapts).
- **`IRREGULAR_SCHEDULE`:** Trailing 7-day `SRI < 72` (`SRI_LOW_THRESHOLD`) OR circular bedtime spread `> 60 min`.
- **`CONSISTENT_WEEK`:** Within `±30 min` of target, circular bedtime spread `<= 45 min`, and 7-day `SRI >= 75` (when `≥ 5` pairs exist).

## 6. Simulation (`SleepSimulationTest`)

**Method.** 60 days per sleeper through the full `SleepAnalyzer` pipeline (`extractBouts` -> `groupByDay` -> `attachVitals` -> `baseline` / `sri` / `insight`), including skewed daytime `REST` heart rate distributions, overnight skin temperature readings with a `+1.3 °C` febrile spell on days `45–47`, historical `HrMinute`-only fallback with unworn dropouts, micro-arousals (`<= 5 min`), > 5 min awakenings, and 12-min daytime sedentary blips.

**Results** (primary seed `7`, verified across `5` additional random histories per sleeper — `40` runs / `2,400` days total):

| Sleeper | Nights | Mean asleep | Share % | Wakeups/night | SRI | Med HR dip | Insights |
|---|---:|---:|---:|---:|---:|---:|---|
| Typical adult (`7h45m`, `23:00 ± 18m`) | 60 | 7h 44m | 100% | 0.0 | 94 | 21% | steady (57d) |
| Chronic short sleeper (`5h45m` vs `8h` goal) | 60 | 5h 45m | 100% | 0.0 | 94 | 21% | shorter (57d) |
| Acute short-sleep week (days `30–36` at `5h45m`) | 60 | 7h 31m | 100% | 0.0 | 94 | 21% | shorter (9d), steady (47d) |
| Irregular / social-jetlag sleeper | 60 | 6h 58m | 100% | 0.0 | 67 | 22% | shorter (34d), irregular (23d) |
| Shift worker (daytime `11:45–19:15`) | 60 | 7h 36m | 100% | 0.0 | 92 | 21% | steady (57d) |
| Fragmented high-WASO sleeper | 60 | 7h 17m | 91% | 2.0 | 87 | 21% | steady (49d) |
| Daytime napper (`+45m` nap, `12m` sedentary blip) | 60 | 7h 0m | 100% | 0.0 | 96 | 21% | shorter (8d), steady (49d) |
| HR fallback (`d0–24`), 15% dropouts & fever `d45–47` | 50 | 7h 37m | 100% | 0.0 | 96 | 21% | steady (56d) |

Key invariants verified across all seeds:
- **Typical & shift workers:** zero false `SHORTER_WEEK` or `IRREGULAR_SCHEDULE` notices; shift worker circular baseline landed at `11:42`–`19:15`, `SRI 92`.
- **Daytime napper:** `60/60` afternoon naps kept; `60/60` 12-min sedentary blips rejected (`8d` early shorter insight vs `8h` goal before baseline settled, then `49d` steady once `7h 0m` personal baseline satisfied Watson `>= 7h`).
- **Fragmented sleeper:** exact `2.0` awakenings/night (`> 5 min` rule properly excludes the 3-min arousal from `wakeupCount` while keeping it in `awakeMs` / share `%`).
- **Fever night 45 (without `skinTempBaselineC`):** strictly prior baseline yielded `+1.04 °C` without self-dilution (`0` duplicate days, `23` early approximate / `0` duplicate early exact bouts).

The report is written to `shared/build/reports/sleep-simulation.md`.

## 7. Tests

- `SleepTest` (`shared`): exact bout segmentation, `< 20 min` blip drop, `<= 60 min` merge, `> 5 min` awakening count vs. WASO, unclosed `ASLEEP` capping, `HrMinute` fallback without duplicating exact windows, `hrDipPercent` median-REST denominator, strictly prior skin temperature baseline, shift-worker circular statistics, minute-level `SRI` calculation (`100` steady vs. erratic schedules, `>= 5` pairs), and SRI-grounded insights.
- `SleepSimulationTest` (`shared`): section 6 (8 profiles × 60 days × multiple seeds).
- `WatchSleepTest` (`wear`): `HrBatch.activities` sync attachment and watch Sleep summary formatting.
- `HeartRepositoryTest`, `MigrationTest`, `CsvExportTest`, `SharingTest`, `PhoneModuleGraphTest`, `WearModuleGraphTest`, and Paparazzi light/dark screenshots (`sleep`, `sleep_trends`, `sleep_empty`, and watch Sleep tile).

## 8. Known limits

- **Proprietary Health Services classifier (`USER_ACTIVITY_ASLEEP`):** Samsung/Wear OS Health Services does not expose raw confidence or sleep stages; accuracy inherits the underlying OS motion/HR classifier.
- **Low wake specificity & WASO underestimation:** Consumer wrist classifiers typically achieve high sleep sensitivity (`>= 93%`) but low wake specificity (`18–54%`), meaning quiet wakefulness in bed is often scored as asleep, underestimating WASO and fragmenting severely disrupted nights less cleanly than PSG (Chinoy et al. 2021; de Zambotti et al. 2019).
- **Sleep Maintenance Efficiency (`TST / SPT`), not clinical Sleep Efficiency (`TST / TIB`):** Passive wrist detection starts at sleep onset rather than "lights out / got into bed", so pre-sleep latency is excluded.
- **No sleep stages in v1:** Samsung Health Sensor SDK 1.4.1 does not expose Light/Deep/REM sleep stages, and NSF consensus (Ohayon et al. 2017) cautions against relying on unvalidated consumer stage percentages. Any future v2 ML model using continuous IBI + accelerometer data must pass subject-grouped cross-validation, epoch-by-epoch Cohen's kappa and wake specificity checks, Bland-Altman macro agreement (TST, WASO, Efficiency), free-living quiet-sitting false-positive tests, and multi-night Galaxy Watch battery/replay validation (de Zambotti et al. 2019, 2024).
- **18:00 day boundary for late-afternoon sleepers:** A bout ending around `18:00` attributes to the day it ends; shift workers whose main sleep consistently ends right across `18:00` can have adjacent wakes fall on different sides of `18:00` if they drift earlier than `18:00`. `SleepBaseline` circular statistics remain immune to `18:00` wrapping.
- **All-day HR & permission dependency:** Nights with *All-day heart rate* disabled or without `ACTIVITY_RECOGNITION` permission on the watch produce no `ASLEEP` events.
- **Multi-night Galaxy Watch validation pending:** Unit and 60-day synthetic simulation checks pass; multi-night real Galaxy Watch device logs (`docs/DEVICE_TESTING.md`) remain required before releasing `feat/sleep-tracking`.

## References

- Watson NF et al. Recommended amount of sleep for a healthy adult: a joint consensus statement of the AASM and SRS. *Sleep* 2015.
- Hirshkowitz M et al. National Sleep Foundation's updated sleep duration recommendations. *Sleep Health* 2015.
- Ohayon M et al. National Sleep Foundation's sleep quality recommendations: first report. *Sleep Health* 2017.
- van Hees VT et al. A novel, open access method to assess sleep duration using a wrist-worn accelerometer. *PLoS ONE* 2015.
- van Hees VT et al. Estimating sleep parameters using an accelerometer without sleep diary. *Sci Rep* 2018.
- Phillips AJK et al. Irregular sleep/wake patterns are associated with poorer academic performance and delayed circadian and sleep/wake timing. *Sci Rep* 2017.
- Fischer D, Klerman EB, Phillips AJK. Measuring sleep regularity: theoretical properties and practical usage of existing metrics. *Sleep* 2021.
- Windred DP et al. Sleep regularity is a stronger predictor of mortality risk than sleep duration: a prospective cohort study. *Sleep* 2024.
- Ben-Dov IZ et al. Blunted sleep-time heart rate dipping predicts all-cause mortality. *Arch Intern Med* 2007.
- Eguchi K et al. Nocturnal nondipping of heart rate predicts cardiovascular events in hypertensive patients. *J Hypertens* 2009.
- Quer G et al. Inter- and intraindividual variability in daily resting heart rate and its associations with age, sex, sleep, BMI, and time of year. *PLoS ONE* 2020.
- Stein PK, Pu Y. Heart rate variability, sleep and sleep disorders. *Sleep Med Rev* 2012.
- Shaffer F, Ginsberg JP. An overview of heart rate variability metrics and norms. *Front Public Health* 2017.
- Altini M, Kinnunen H. The promise of sleep: a multi-sensor approach for accurate sleep stage detection using the Oura ring. *Sensors* 2021.
- Smarr BL et al. Feasibility of continuous fever monitoring using wearable devices. *Sci Rep* 2020.
- Mishra T et al. Pre-symptomatic detection of COVID-19 from smartwatch data. *Nat Biomed Eng* 2020.
- Alavi A et al. Real-time alerting system for COVID-19 and other stress events using wearable data. *Nat Med* 2022.
- Chinoy ED et al. Performance of seven consumer sleep-tracking devices compared with polysomnography. *Sleep* 2021.
- de Zambotti M et al. Wearable sleep technology in clinical and research settings. *Med Sci Sports Exerc* 2019; update *Sleep* 2024.
