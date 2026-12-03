# tools/ml/sleep-ml: Offline v2 ML sleep pipeline & validation gate

Research, dataset preparation, subject-grouped training, and [de Zambotti et al. (2019, 2024)](#validation-gate-de-zambotti-et-al-2019-2024) validation scripts for Heartline's future v2 ML sleep models.

## Architecture (Track 2: Continuous IBI + Accelerometer)

Verified open-access datasets that require **no Data Use Agreement (DUA)** provide **heart rate / beat-to-beat intervals (IBI) + 3-axis wrist accelerometry** (not raw wrist PPG). Samsung Health Sensor SDK 1.4.1 already exposes `HEART_RATE_CONTINUOUS` (HR + IBI) and `ACCELEROMETER_CONTINUOUS`, avoiding the heavy battery cost of continuous raw `PPG_CONTINUOUS` while remaining compatible with optional `papagei_s_int8.onnx` embeddings later:

1. **Free-living 24 h sleep/wake & nap refinement:** pure-Kotlin JSON GBDT exported to `shared/src/main/resources/` (matching `shared/src/main/resources/ecg/*.json`), grounded in van Hees et al. (2018) and Walch et al. (2019).
2. **4-class sleep staging (Wake / Light / Deep / REM):** lightweight TCN / BiGRU ONNX model on the phone (alongside `EcgSecondOpinion` and `BpRefiner`), informed by Radha et al. (2019, IBI LSTM for ultradian cycles), Sridhar et al. (2020, dilated CNN on IHR), Walch et al. (2019, circadian phase feature), and Altini & Kinnunen (2021), using **per-user rolling 14–28 night median/MAD normalization** (no personal PSG labels needed).

## Open-access no-DUA datasets

Datasets are stored **outside** this git repository (for example `D:\heartline-sleep-work`). DUA-gated cohorts (`DREAMT`, `MESA`, `SHHS`) are excluded unless model-weight redistribution terms under AGPL-3.0-or-later are explicitly cleared.

| Key | Dataset | Licence | Compressed | Signals & reference labels |
|---|---|---|---|---|
| `mmash` | MMASH 1.0.0 | ODC-By 1.0 | 22.7 MB | 24 h continuous IBI + 3-axis accel + sleep diary (22 adults) |
| `sleep-accel` | Sleep-Accel 1.0.0 | ODC-By 1.0 | 550.1 MB | Apple Watch HR + 3-axis accel + polysomnography (31 adults) |
| `newcastle` | Newcastle PSG + Accel 1.0 | CC-BY 4.0 | 918.2 MB | Dual-wrist accelerometry + PSG (28 participants) |
| `bidsleep` | bidsleep-dataset 1.0.1 | ODC-By 1.0 | ~5.92 GB | Multi-night Apple Watch IHR + accel + Dreem 2 EEG stages (47 adults, 253 nights) |
| `capture24` | CAPTURE-24 | CC-BY 4.0 | ~6.4 GB | Free-living 100 Hz wrist accel + camera/diaries (151 adults; quiet-sitting FP guard) |

## Setup and download

Reuse the existing ML virtualenv (e.g., `D:\heartline-ecg-work\.venv`) or create one from `requirements.txt`:

```powershell
& "D:\heartline-ecg-work\.venv\Scripts\python.exe" tools/ml/sleep-ml/download_datasets.py `
  --work-dir "D:\heartline-sleep-work" --datasets all --extract compact --workers 3
```

Run tests for `metrics.py`, `datasets.py`, and `features.py`:

```powershell
& "D:\heartline-ecg-work\.venv\Scripts\python.exe" -m unittest discover -s tools/ml/sleep-ml -p "test_*.py" -v
```

Preprocess datasets, run the Track 2 sleep/wake GBDT benchmark ([results/sleep-wake-cv.md](results/sleep-wake-cv.md), including zero-shot Newcastle evaluation), and train/export the 4-class TCN+BiGRU sleep staging model ([results/staging-cv.md](results/staging-cv.md)):

```powershell
& "D:\heartline-sleep-work\.venv\Scripts\python.exe" tools/ml/sleep-ml/preprocess.py --work-dir "D:\heartline-sleep-work" --datasets all --workers 6
& "D:\heartline-sleep-work\.venv\Scripts\python.exe" tools/ml/sleep-ml/train_sleep_wake.py --work-dir "D:\heartline-sleep-work"
& "D:\heartline-sleep-work\.venv\Scripts\python.exe" tools/ml/sleep-ml/train_staging_seq.py --work-dir "D:\heartline-sleep-work"
```

## Validation gate (de Zambotti et al. 2019, 2024)

No ML sleep model may ship into `shared/` or `phone/` until every criterion passes and results are saved under [`results/`](results/README.md):

1. **Strict subject-grouped CV:** zero nights from the same participant across train/validation/test folds (`assign_subject_folds`).
2. **Epoch-by-Epoch (EBE) agreement** on held-out PSG/EEG subjects (`Sleep-Accel` + `bidsleep-dataset`): Sensitivity, Specificity, macro-F1, and Cohen's kappa (targets: sleep/wake accuracy `>= 88%` with wake specificity `> 50%`; 4-class staging `kappa >= 0.55`, clearly outperforming the non-ML baseline).
3. **Bland-Altman macro agreement** for `TST`, `WASO`, and `Efficiency`: mean bias, 95% Limits of Agreement (`bias ± 1.96 × SD`), and proportional bias slope (never correlation alone).
4. **Free-living false-positive check** on `CAPTURE-24`: daytime quiet sitting must not trigger false sleep or naps.
5. **On-device replay & battery check:** real multi-night Galaxy Watch sensor replay and battery verification before enabling.
