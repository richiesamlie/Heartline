# Track 2 Sleep/Wake Model Validation Report (Subject-Grouped CV)

- **Runtime:** 2116.8 s
- **Overnight cohorts:** `Sleep-Accel` (31 subj / 31 nights) + `bidsleep-dataset` (47 subj / 253 nights) = **78 subjects, 284 nights** (242,687 labeled 30 s epochs)
- **Free-living cohort:** `CAPTURE-24` (**151 adults**, 307,604 labeled 30 s epochs, 110,010 quiet-sitting epochs)
- **Candidate JSON export parity vs. sklearn:** overnight motion+HR max diff `1.07e-07`, free-living motion max diff `1.44e-07` (pass `< 1e-5`).

## 1. Epoch-by-Epoch (EBE) Sleep/Wake Comparison

| Model & Evaluation Scope | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Threshold |
|---|---:|---:|---:|---:|---:|---:|
| **HDCZA non-ML baseline** (PSG/EEG pooled, 78 subj) | 86.9% | 0.201 | 94.8% | 22.3% | 0.599 | heuristic |
| **Overnight Motion+HR GBDT** (raw nested OOF, 78 subj) | 90.5% | 0.525 | 94.3% | 59.8% | 0.762 | 0.31 |
| **Overnight Motion+HR GBDT** (+20m bout filter, 78 subj) | **90.8%** | **0.532** | 94.6% | **59.6%** | 0.766 | 0.31 |
| — `Sleep-Accel` subset (31 subj, PSG) | 91.5% | 0.454 | 96.0% | 46.6% | 0.727 | 0.31 |
| — `bidsleep` subset (47 subj / 253 nights, EEG) | 90.7% | 0.539 | 94.4% | 60.9% | 0.769 | 0.31 |
| **Free-Living Motion GBDT** (PSG/EEG OOF, 78 subj) | 88.6% | 0.470 | 92.0% | 60.4% | 0.734 | 0.76 |
| **Free-Living Motion GBDT** (`CAPTURE-24` OOF, 151 subj) | 98.0% | 0.958 | 95.4% | 99.6% | 0.979 | 0.76 |

### Cross-dataset transfer & causal prior-night HR ablation

- Train `bidsleep` -> test `Sleep-Accel` (Motion+HR): acc=92.8%, kappa=0.481, sens=97.8%, wake_spec=42.7%, F1=0.740
- Train `Sleep-Accel` -> test `bidsleep` (Motion+HR): acc=86.6%, kappa=0.418, sens=90.1%, wake_spec=58.8%, F1=0.708
- `bidsleep` nights 2–7 within-night HR norm (raw OOF): acc=90.4%, kappa=0.537, sens=94.0%, wake_spec=61.8%, F1=0.768
- `bidsleep` nights 2–7 **strictly causal prior-night HR norm** (raw OOF): acc=90.0%, kappa=0.519, sens=93.7%, wake_spec=60.6%, F1=0.759

## 2. Overnight Bland-Altman Macro Agreement (de Zambotti et al. 2019, 2024)

| Endpoint (Overnight Motion+HR GBDT) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |
|---|---:|---:|---:|---:|---:|---:|
| TST (min) | 284 | -1.96 | 33.89 | [-68.4, +64.5] | 21.76 | +0.043 (p=0.125) |
| WASO (min) | 284 | +3.55 | 30.02 | [-55.3, +62.4] | 16.78 | +0.851 (p=1.25e-27) |
| Sleep Efficiency TST/TIB (%) | 284 | -0.44 | 7.83 | [-15.8, +14.9] | 5.07 | +0.302 (p=1.17e-05) |
| Sleep Maintenance TST/SPT (%) | 284 | -0.86 | 7.22 | [-15.0, +13.3] | 4.15 | +0.854 (p=1.98e-28) |

Comparison vs. **HDCZA non-ML baseline** on same nights:

| Endpoint (HDCZA non-ML) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |
|---|---:|---:|---:|---:|---:|---:|
| TST (min) | 284 | +15.99 | 64.57 | [-110.6, +142.5] | 42.48 | +0.209 (p=7e-05) |
| WASO (min) | 284 | -10.36 | 22.14 | [-53.8, +33.0] | 16.25 | -0.066 (p=0.531) |
| Sleep Efficiency TST/TIB (%) | 284 | +4.05 | 14.79 | [-24.9, +33.0] | 9.93 | +1.138 (p=1.61e-29) |

## 3. CAPTURE-24 Free-Living False-Positive Check (151 adults)

| Model on CAPTURE-24 | Waking FP (epoch) | Quiet Sitting FP (epoch) | Other Sedentary FP | False >=20m Wake Bouts / 24h | Subjects w/ >=1 False Bout |
|---|---:|---:|---:|---:|---:|
| HDCZA non-ML baseline | 19.23% | 32.01% | 5.56% | 3.66 | 73.5% |
| Overnight Motion-Only GBDT (zero-shot) | 0.34% | 0.56% | 0.00% | 0.12 | 5.3% |
| **Free-Living Motion GBDT** (5-fold OOF) | **0.43%** | **0.76%** | 0.00% | **0.12** | **5.3%** |

## 4. Zero-Shot Clinical External Test on Newcastle (28 patients, GENEActiv 85.7 Hz)

| Zero-Shot Model on Newcastle | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Threshold |
|---|---:|---:|---:|---:|---:|---:|
| **HDCZA non-ML baseline** | 69.4% | 0.283 | 79.7% | 47.9% | 0.641 | heuristic |
| **Overnight Motion-Only GBDT** (Apple Watch -> GENEActiv) | 67.3% | 0.339 | 63.7% | 74.7% | 0.660 | 0.50 |
| **Free-Living Motion GBDT** (Apple Watch + CAPTURE-24 -> GENEActiv) | **76.6%** | **0.439** | 86.9% | **55.0%** | 0.718 | 0.76 |

| Newcastle Bland-Altman (Free-Living Motion GBDT) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |
|---|---:|---:|---:|---:|---:|---:|
| TST (min) | 28 | +32.73 | 115.23 | [-193.1, +258.6] | 73.38 | +0.412 (p=0.00738) |
| WASO (min) | 28 | -67.89 | 100.47 | [-264.8, +129.0] | 75.64 | -0.387 (p=0.109) |
| Sleep Efficiency TST/TIB (%) | 28 | +5.26 | 16.27 | [-26.6, +37.1] | 11.51 | +0.296 (p=0.0226) |
| HDCZA TST (min) | 28 | +17.55 | 162.90 | [-301.7, +336.8] | 119.98 | +0.589 (p=0.00647) |

## 5. de Zambotti Release Gate Check

- **Overnight Motion+HR GBDT (`sleep_wake_accuracy >= 88%` & `wake_specificity > 50%`):** `PASS` ({'sleep_wake_accuracy_ge_0.88': True, 'wake_specificity_gt_0.50': True})
- **Free-Living Motion GBDT (`PSG/EEG gate` & `CAPTURE-24 sitting FP <= 5%`):** `PASS` ({'sleep_wake_accuracy_ge_0.88': True, 'wake_specificity_gt_0.50': True, 'capture24_quiet_sitting_fp_low': True})
