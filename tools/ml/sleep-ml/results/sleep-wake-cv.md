# Track 2 Sleep/Wake Model Validation Report (Subject-Grouped CV)

- **Runtime:** 1503.8 s
- **Overnight cohorts:** `Sleep-Accel` (31 subj / 31 nights) + `bidsleep-dataset` (47 subj / 253 nights) = **78 subjects, 284 nights** (242,687 labeled 30 s epochs)
- **Free-living cohort:** `CAPTURE-24` (**151 adults**, 307,604 labeled 30 s epochs, 110,010 quiet-sitting epochs)
- **Candidate JSON export parity vs. sklearn:** overnight motion+HR max diff `1.09e-07`, free-living motion max diff `9.43e-08` (pass `< 1e-5`).

## 1. Epoch-by-Epoch (EBE) Sleep/Wake Comparison

| Model & Evaluation Scope | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Threshold |
|---|---:|---:|---:|---:|---:|---:|
| **HDCZA non-ML baseline** (PSG/EEG pooled, 78 subj) | 86.9% | 0.201 | 94.8% | 22.3% | 0.599 | heuristic |
| **Overnight Motion+HR GBDT** (raw nested OOF, 78 subj) | 90.5% | 0.530 | 94.1% | 61.0% | 0.765 | 0.32 |
| **Overnight Motion+HR GBDT** (+20m bout filter, 78 subj) | **90.8%** | **0.538** | 94.5% | **60.8%** | 0.769 | 0.32 |
| — `Sleep-Accel` subset (31 subj, PSG) | 93.4% | 0.518 | 98.2% | 45.1% | 0.758 | 0.32 |
| — `bidsleep` subset (47 subj / 253 nights, EEG) | 90.5% | 0.539 | 94.0% | 62.4% | 0.770 | 0.32 |
| **Free-Living Motion GBDT** (PSG/EEG OOF, 78 subj) | 88.6% | 0.479 | 91.7% | 62.6% | 0.739 | 0.79 |
| **Free-Living Motion GBDT** (`CAPTURE-24` OOF, 151 subj) | 97.9% | 0.953 | 94.9% | 99.6% | 0.977 | 0.79 |

### Cross-dataset transfer & causal prior-night HR ablation

- Train `bidsleep` -> test `Sleep-Accel` (Motion+HR): acc=92.6%, kappa=0.467, sens=97.7%, wake_spec=41.7%, F1=0.732
- Train `Sleep-Accel` -> test `bidsleep` (Motion+HR): acc=85.8%, kappa=0.402, sens=89.0%, wake_spec=59.6%, F1=0.699
- `bidsleep` nights 2–7 within-night HR norm (raw OOF): acc=90.2%, kappa=0.534, sens=93.6%, wake_spec=63.2%, F1=0.767
- `bidsleep` nights 2–7 **strictly causal prior-night HR norm** (raw OOF): acc=90.2%, kappa=0.528, sens=93.9%, wake_spec=61.2%, F1=0.764

## 2. Overnight Bland-Altman Macro Agreement (de Zambotti et al. 2019, 2024)

| Endpoint (Overnight Motion+HR GBDT) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |
|---|---:|---:|---:|---:|---:|---:|
| TST (min) | 284 | -2.85 | 31.34 | [-64.3, +58.6] | 21.17 | +0.025 (p=0.349) |
| WASO (min) | 284 | +3.26 | 24.35 | [-44.5, +51.0] | 15.68 | +0.619 (p=1.61e-18) |
| Sleep Efficiency TST/TIB (%) | 284 | -0.68 | 7.28 | [-15.0, +13.6] | 4.93 | +0.178 (p=0.00889) |
| Sleep Maintenance TST/SPT (%) | 284 | -0.74 | 6.07 | [-12.6, +11.2] | 3.89 | +0.656 (p=1.11e-19) |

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
| Overnight Motion-Only GBDT (zero-shot) | 0.38% | 0.63% | 0.00% | 0.12 | 5.3% |
| **Free-Living Motion GBDT** (5-fold OOF) | **0.40%** | **0.70%** | 0.00% | **0.13** | **5.3%** |

## 4. Zero-Shot Clinical External Test on Newcastle (28 patients, GENEActiv 85.7 Hz)

| Zero-Shot Model on Newcastle | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Threshold |
|---|---:|---:|---:|---:|---:|---:|
| **HDCZA non-ML baseline** | 69.4% | 0.283 | 79.7% | 47.9% | 0.641 | heuristic |
| **Overnight Motion-Only GBDT** (Apple Watch -> GENEActiv) | 68.0% | 0.347 | 65.4% | 73.5% | 0.666 | 0.50 |
| **Free-Living Motion GBDT** (Apple Watch + CAPTURE-24 -> GENEActiv) | **76.1%** | **0.416** | 87.9% | **51.2%** | 0.706 | 0.79 |

| Newcastle Bland-Altman (Free-Living Motion GBDT) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |
|---|---:|---:|---:|---:|---:|---:|
| TST (min) | 28 | +43.70 | 113.95 | [-179.6, +267.0] | 72.45 | +0.350 (p=0.0319) |
| WASO (min) | 28 | -61.79 | 104.00 | [-265.6, +142.1] | 78.07 | -0.253 (p=0.3) |
| Sleep Efficiency TST/TIB (%) | 28 | +6.03 | 16.10 | [-25.5, +37.6] | 11.29 | +0.168 (p=0.245) |
| HDCZA TST (min) | 28 | +17.55 | 162.90 | [-301.7, +336.8] | 119.98 | +0.589 (p=0.00647) |

## 5. Watch4-Sparse (~60% Blockwise Motion Dropout) Robustness

| Model & Evaluation Scope (Watch4-sparse + 50% Z-flip) | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Sitting FP |
|---|---:|---:|---:|---:|---:|---:|
| Overnight Motion+HR GBDT (+20m bout filter, 78 subj) | 90.8% | 0.527 | 94.7% | 58.4% | 0.764 | n/a |
| Free-Living Motion GBDT (PSG/EEG OOF, 78 subj) | 88.1% | 0.444 | 91.8% | 57.4% | 0.722 | n/a |
| Free-Living Motion GBDT (`CAPTURE-24` OOF, 151 subj) | 97.7% | 0.949 | 94.4% | 99.6% | 0.975 | 0.78% |
| Zero-shot Newcastle Free-Living GBDT (Watch4-sparse, 28 subj) | 76.0% | 0.405 | 89.3% | 48.0% | 0.699 | n/a |

- Watch4-sparse CAPTURE-24 false bouts / 24h wake: `0.12` (`4.6%` subjects).

## 6. de Zambotti Release Gate Check

- **Overnight Motion+HR GBDT (`sleep_wake_accuracy >= 88%` & `wake_specificity > 50%`):** `PASS` ({'sleep_wake_accuracy_ge_0.88': True, 'wake_specificity_gt_0.50': True})
- **Free-Living Motion GBDT (`PSG/EEG gate` & `CAPTURE-24 sitting FP <= 5%`):** `PASS` ({'sleep_wake_accuracy_ge_0.88': True, 'wake_specificity_gt_0.50': True, 'capture24_quiet_sitting_fp_low': True})
