# Track 2 4-Class Sleep Staging Validation Report (MS-TCN/BiGRU 4-Member Ensemble, Subject-Grouped CV)

- **Device / Runtime:** `NVIDIA GeForce RTX 2060` (3389.3 s)
- **Dataset & Features:** `Sleep-Accel` (31 subj / 31 nights) + `bidsleep-dataset` (47 subj / 253 nights) = **78 subjects, 284 nights** (242,687 4-class 30 s epochs, 96 device-invariant features)
- **ONNX Ensemble Artifact (`sleep_staging_tcn_bigru.onnx`, bundled at `phone/src/main/assets/sleep/sleep_staging_tcn_bigru.onnx`):** `3.334 MB` (4 members), CPU latency `78.0 ms` (900 epochs / 7.5h night), ORT max diff `2.98e-07`.

## 1. 4-Class & Binary Sleep/Wake EBE Performance

| Model & Evaluation Scope | Accuracy | Kappa | Macro-F1 | Wake Spec (binary) | Sleep Sens (binary) |
|---|---:|---:|---:|---:|---:|
| **4-Class Per-Epoch GBDT Baseline** (pooled OOF, 78 subj) | 62.5% | 0.464 | 0.624 | — | — |
| **MS-TCN+BiGRU Ensemble Raw ONNX (4-class OOF, 78 subj)** | **70.3%** | **0.563** | **0.695** | — | — |
| — `Sleep-Accel` subset (31 subj, PSG) | 70.6% | 0.543 | 0.673 | — | — |
| — `bidsleep` subset (47 subj / 253 nights, EEG) | 70.3% | 0.565 | 0.697 | — | — |
| **MS-TCN+BiGRU + Inner-OOF Viterbi Ablation** (4-class OOF) | 70.3% | 0.563 | 0.695 | — | — |
| **Marginalized Sleep/Wake (`P(sleep)=1-P(Wake) >= 0.5`)** | **93.6%** | **0.622** | **0.810** | **56.7%** | **98.0%** |
| **4-Class Consistent Sleep/Wake (`stage4_pred > 0`)** | 93.2% | 0.621 | 0.810 | 60.6% | 97.1% |

### Per-stage metrics (pooled 4-class OOF)

| Stage | Precision | Recall | F1 | Support |
|---|---:|---:|---:|---:|
| Wake | 72.0% | 60.6% | 0.658 | 26,279 |
| Light | 71.3% | 71.8% | 0.716 | 111,070 |
| Deep | 69.8% | 72.8% | 0.713 | 43,593 |
| REM | 68.5% | 70.0% | 0.693 | 61,745 |

### Confusion matrix (rows = true, cols = predicted)

| True \ Pred | Wake | Light | Deep | REM |
|---|---:|---:|---:|---:|
| **Wake (true)** | 15,933 | 6,468 | 1,593 | 2,285 |
| **Light (true)** | 4,344 | 79,802 | 10,366 | 16,558 |
| **Deep (true)** | 718 | 10,120 | 31,751 | 1,004 |
| **REM (true)** | 1,134 | 15,595 | 1,801 | 43,215 |

## 2. Causal Ablation & Cross-Dataset Zero-Shot Transfer

- `bidsleep` nights 2–7 within-night HR + full time features (4-member ensemble): acc=70.1%, kappa=0.564, F1=0.696
- `bidsleep` nights 2–7 **strictly causal prior-night HR/motion + causal time only** (3-member ensemble, no future night / no end time): acc=69.7%, kappa=0.559, F1=0.694
- Cross-dataset transfer (`bidsleep` 47 subj -> `Sleep-Accel` 31 PSG subj, 3-member): acc=68.1%, kappa=0.516, F1=0.651
- Cross-dataset transfer (`Sleep-Accel` 31 subj -> `bidsleep` 47 EEG subj, 3-member): acc=57.7%, kappa=0.388, F1=0.557

## 3. Night-Level Bland-Altman Agreement (MS-TCN+BiGRU Ensemble, 284 nights)

| Endpoint | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |
|---|---:|---:|---:|---:|---:|---:|
| TST (min) | 284 | +7.31 | 25.71 | [-43.1, +57.7] | 17.75 | +0.027 (p=0.205) |
| WASO (min) | 284 | -7.80 | 18.30 | [-43.7, +28.1] | 13.69 | +0.125 (p=0.078) |
| Sleep Efficiency TST/TIB (%) | 284 | +1.67 | 6.12 | [-10.3, +13.7] | 4.16 | +0.046 (p=0.435) |
| Sleep Maintenance TST/SPT (%) | 284 | +1.96 | 4.73 | [-7.3, +11.2] | 3.41 | +0.278 (p=8.59e-05) |
| Deep % of Sleep | 284 | +0.61 | 8.73 | [-16.5, +17.7] | 6.86 | -0.398 (p=1.28e-05) |
| REM % of Sleep | 284 | +0.07 | 9.33 | [-18.2, +18.4] | 7.10 | -0.493 (p=1.21e-07) |

## 4. de Zambotti Release Gate Check

- **4-Class Staging + Marginalized Sleep/Wake Gate:** `PASS` ({'sleep_wake_accuracy_ge_0.88': True, 'wake_specificity_gt_0.50': True, 'staging_kappa_ge_0.55': True})
