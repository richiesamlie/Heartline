# Track 2 4-Class Sleep Staging Validation Report (MS-TCN/BiGRU 4-Member Ensemble, Subject-Grouped CV)

- **Device / Runtime:** `NVIDIA GeForce RTX 2060` (4008.1 s)
- **Dataset & Features:** `Sleep-Accel` (31 subj / 31 nights) + `bidsleep-dataset` (47 subj / 253 nights) = **78 subjects, 284 nights** (242,687 4-class 30 s epochs, 95 device-invariant features)
- **ONNX Ensemble Artifact (`sleep_staging_tcn_bigru.onnx`, bundled at `phone/src/main/assets/sleep/sleep_staging_tcn_bigru.onnx`):** `3.333 MB` (4 members), CPU latency `78.0 ms` (900 epochs / 7.5h night), ORT max diff `2.38e-07`.

## 1. 4-Class & Binary Sleep/Wake EBE Performance

| Model & Evaluation Scope | Accuracy | Kappa | Macro-F1 | Wake Spec (binary) | Sleep Sens (binary) |
|---|---:|---:|---:|---:|---:|
| **4-Class Per-Epoch GBDT Baseline** (pooled OOF, 78 subj) | 62.5% | 0.465 | 0.625 | — | — |
| **MS-TCN+BiGRU Ensemble Raw ONNX (4-class OOF, 78 subj)** | **70.4%** | **0.564** | **0.697** | — | — |
| **MS-TCN+BiGRU Ensemble ONNX (Watch4-sparse ~60% dropout, 78 subj)** | 70.2% | 0.561 | 0.694 | 56.5% | 98.0% |
| — `Sleep-Accel` subset (31 subj, PSG) | 71.0% | 0.551 | 0.680 | — | — |
| — `bidsleep` subset (47 subj / 253 nights, EEG) | 70.3% | 0.566 | 0.698 | — | — |
| **MS-TCN+BiGRU + Inner-OOF Viterbi Ablation** (4-class OOF) | 70.4% | 0.564 | 0.697 | — | — |
| **Marginalized Sleep/Wake (`P(sleep)=1-P(Wake) >= 0.5`)** | **93.6%** | **0.627** | **0.813** | **57.6%** | **98.0%** |
| **4-Class Consistent Sleep/Wake (`stage4_pred > 0`)** | 93.3% | 0.628 | 0.814 | 61.7% | 97.1% |

### Per-stage metrics (pooled 4-class OOF)

| Stage | Precision | Recall | F1 | Support |
|---|---:|---:|---:|---:|
| Wake | 72.0% | 61.7% | 0.665 | 26,279 |
| Light | 71.4% | 71.4% | 0.714 | 111,070 |
| Deep | 69.7% | 73.9% | 0.717 | 43,593 |
| REM | 68.4% | 69.6% | 0.690 | 61,745 |

### Confusion matrix (rows = true, cols = predicted)

| True \ Pred | Wake | Light | Deep | REM |
|---|---:|---:|---:|---:|
| **Wake (true)** | 16,223 | 6,134 | 1,402 | 2,520 |
| **Light (true)** | 4,642 | 79,355 | 10,707 | 16,366 |
| **Deep (true)** | 736 | 9,700 | 32,213 | 944 |
| **REM (true)** | 917 | 15,954 | 1,883 | 42,991 |

## 2. Causal Ablation & Cross-Dataset Zero-Shot Transfer

- `bidsleep` nights 2–7 within-night HR + full time features (4-member ensemble): acc=70.2%, kappa=0.565, F1=0.698
- `bidsleep` nights 2–7 **strictly causal prior-night HR/motion + causal time only** (3-member ensemble, no future night / no end time): acc=69.6%, kappa=0.557, F1=0.691
- Cross-dataset transfer (`bidsleep` 47 subj -> `Sleep-Accel` 31 PSG subj, 3-member): acc=68.7%, kappa=0.530, F1=0.662
- Cross-dataset transfer (`Sleep-Accel` 31 subj -> `bidsleep` 47 EEG subj, 3-member): acc=58.1%, kappa=0.391, F1=0.559

## 3. Night-Level Bland-Altman Agreement (MS-TCN+BiGRU Ensemble, 284 nights)

| Endpoint | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |
|---|---:|---:|---:|---:|---:|---:|
| TST (min) | 284 | +6.62 | 24.34 | [-41.1, +54.3] | 17.13 | +0.008 (p=0.677) |
| WASO (min) | 284 | -8.68 | 18.05 | [-44.1, +26.7] | 14.16 | +0.031 (p=0.675) |
| Sleep Efficiency TST/TIB (%) | 284 | +1.54 | 5.80 | [-9.8, +12.9] | 4.02 | -0.008 (p=0.883) |
| Sleep Maintenance TST/SPT (%) | 284 | +2.18 | 4.64 | [-6.9, +11.3] | 3.51 | +0.186 (p=0.0115) |
| Deep % of Sleep | 284 | +1.01 | 8.86 | [-16.4, +18.4] | 6.94 | -0.335 (p=0.000246) |
| REM % of Sleep | 284 | -0.09 | 9.18 | [-18.1, +17.9] | 6.91 | -0.420 (p=2.59e-06) |

## 4. de Zambotti Release Gate Check

- **4-Class Staging + Marginalized Sleep/Wake Gate:** `PASS` ({'sleep_wake_accuracy_ge_0.88': True, 'wake_specificity_gt_0.50': True, 'staging_kappa_ge_0.55': True})
