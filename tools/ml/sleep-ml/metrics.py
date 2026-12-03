#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Subject-grouped CV and de Zambotti et al. (2019, 2024) EBE + Bland-Altman evaluation metrics."""

from __future__ import annotations

import numpy as np
from scipy import stats
from sklearn.metrics import cohen_kappa_score, f1_score, precision_recall_fscore_support
from sklearn.model_selection import GroupKFold, StratifiedGroupKFold


def assign_subject_folds(subjects, y, n_splits: int = 5, seed: int = 0) -> np.ndarray:
    """Assigns integer fold IDs with strictly disjoint subjects across every train/test split."""
    subj_arr = np.asarray([str(s) for s in subjects])
    y_arr = np.asarray(y, dtype=int)
    unique_subjects = np.unique(subj_arr)
    if len(unique_subjects) < n_splits:
        raise ValueError(f"Need at least {n_splits} unique subjects, got {len(unique_subjects)}")

    fold_ids = np.full(len(subj_arr), -1, dtype=int)
    try:
        splitter = StratifiedGroupKFold(n_splits=n_splits, shuffle=True, random_state=seed)
        splits = list(splitter.split(np.zeros((len(subj_arr), 1)), y_arr, subj_arr))
    except ValueError:
        splitter = GroupKFold(n_splits=n_splits)
        splits = list(splitter.split(np.zeros((len(subj_arr), 1)), y_arr, subj_arr))

    for fold_idx, (tr, te) in enumerate(splits):
        overlap = set(subj_arr[tr]).intersection(set(subj_arr[te]))
        if overlap:
            raise AssertionError(f"Subject leakage detected across fold {fold_idx}: {overlap}")
        fold_ids[te] = fold_idx

    if (fold_ids < 0).any():
        raise AssertionError("Some samples were not assigned to any fold")
    return fold_ids


def ebe_metrics(y_true, y_pred, labels: list[int] | None = None, wake_label: int = 0) -> dict:
    """Computes epoch-by-epoch (EBE) accuracy, sensitivity, wake specificity, macro-F1, and Cohen's kappa."""
    yt = np.asarray(y_true, dtype=int)
    yp = np.asarray(y_pred, dtype=int)
    if yt.shape != yp.shape or yt.size == 0:
        raise ValueError("y_true and y_pred must be non-empty arrays of matching shape")

    used_labels = list(labels) if labels is not None else sorted(set(yt.tolist()) | set(yp.tolist()))
    accuracy = float(np.mean(yt == yp))
    kappa = float(cohen_kappa_score(yt, yp, labels=used_labels))
    macro_f1 = float(f1_score(yt, yp, labels=used_labels, average="macro", zero_division=0))

    prec, rec, f1, support = precision_recall_fscore_support(yt, yp, labels=used_labels, zero_division=0)
    per_class = {
        int(lbl): {
            "precision": float(prec[i]),
            "recall": float(rec[i]),
            "f1": float(f1[i]),
            "support": int(support[i]),
        }
        for i, lbl in enumerate(used_labels)
    }

    is_sleep_true = yt != wake_label
    is_sleep_pred = yp != wake_label
    sleep_total = int(np.sum(is_sleep_true))
    wake_total = int(np.sum(~is_sleep_true))
    sleep_sensitivity = float(np.sum(is_sleep_true & is_sleep_pred) / sleep_total) if sleep_total > 0 else float("nan")
    wake_specificity = float(np.sum((~is_sleep_true) & (~is_sleep_pred)) / wake_total) if wake_total > 0 else float("nan")

    return {
        "n_epochs": int(yt.size),
        "accuracy": accuracy,
        "kappa": kappa,
        "macro_f1": macro_f1,
        "sleep_sensitivity": sleep_sensitivity,
        "wake_specificity": wake_specificity,
        "per_class": per_class,
    }


def macro_sleep_summary(epochs, epoch_sec: int = 30, wake_label: int = 0) -> dict:
    """Computes overnight macro endpoints (TIB, SPT, TST, WASO, SOL, TST/TIB, TST/SPT) from ordered epochs."""
    ep = np.asarray(epochs, dtype=int)
    if ep.size == 0:
        raise ValueError("epochs cannot be empty")

    min_per_epoch = epoch_sec / 60.0
    sleep_idx = np.flatnonzero(ep != wake_label)
    tib_min = float(ep.size * min_per_epoch)
    if sleep_idx.size == 0:
        return {
            "tib_min": tib_min,
            "spt_min": 0.0,
            "tst_min": 0.0,
            "waso_min": 0.0,
            "sol_min": tib_min,
            "efficiency_pct": 0.0,
            "maintenance_efficiency_pct": 0.0,
        }

    onset = int(sleep_idx[0])
    final_wake = int(sleep_idx[-1])
    spt_slice = ep[onset : final_wake + 1]
    sol_min = float(onset * min_per_epoch)
    spt_min = float(spt_slice.size * min_per_epoch)
    tst_min = float(np.sum(spt_slice != wake_label) * min_per_epoch)
    waso_min = float(np.sum(spt_slice == wake_label) * min_per_epoch)

    return {
        "tib_min": tib_min,
        "spt_min": spt_min,
        "tst_min": tst_min,
        "waso_min": waso_min,
        "sol_min": sol_min,
        "efficiency_pct": 100.0 * tst_min / tib_min if tib_min > 0 else 0.0,
        "maintenance_efficiency_pct": 100.0 * tst_min / spt_min if spt_min > 0 else 0.0,
    }


def bland_altman(ref, est) -> dict:
    """Computes Bland-Altman macro agreement (bias = est - ref, 95% LoA, MAE, RMSE, proportional slope)."""
    r = np.asarray(ref, dtype=np.float64)
    e = np.asarray(est, dtype=np.float64)
    if r.shape != e.shape or r.size < 2:
        raise ValueError("ref and est must match in shape and contain >= 2 nights")

    diff = e - r
    mean_vals = 0.5 * (e + r)
    bias = float(np.mean(diff))
    sd = float(np.std(diff, ddof=1))
    loa_lower = bias - 1.96 * sd
    loa_upper = bias + 1.96 * sd
    mae = float(np.mean(np.abs(diff)))
    rmse = float(np.sqrt(np.mean(diff ** 2)))

    if np.ptp(mean_vals) > 1e-12:
        reg = stats.linregress(mean_vals, diff)
        prop_slope = float(reg.slope)
        prop_p = float(reg.pvalue)
    else:
        prop_slope = 0.0
        prop_p = 1.0

    return {
        "n": int(r.size),
        "bias": bias,
        "sd": sd,
        "loa_lower": loa_lower,
        "loa_upper": loa_upper,
        "mae": mae,
        "rmse": rmse,
        "proportional_slope": prop_slope,
        "proportional_p": prop_p,
    }


def evaluate_release_gate(
    sleep_wake_ebe: dict | None = None,
    staging_ebe: dict | None = None,
    capture24_fp_rate: float | None = None,
    capture24_max_fp_rate: float = 0.02,
) -> dict:
    """Checks candidate metrics against Heartline's Section 2 ML release gate targets."""
    checks: dict[str, bool] = {}
    if sleep_wake_ebe is not None:
        checks["sleep_wake_accuracy_ge_0.88"] = sleep_wake_ebe["accuracy"] >= 0.88
        checks["wake_specificity_gt_0.50"] = sleep_wake_ebe["wake_specificity"] > 0.50
    if staging_ebe is not None:
        checks["staging_kappa_ge_0.55"] = staging_ebe["kappa"] >= 0.55
    if capture24_fp_rate is not None:
        checks["capture24_quiet_sitting_fp_low"] = capture24_fp_rate <= capture24_max_fp_rate

    return {
        "passed": bool(checks) and all(checks.values()),
        "checks": checks,
    }
