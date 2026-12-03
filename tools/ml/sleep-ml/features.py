#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Zero-leakage per-recording feature extraction and HDCZA / bout post-processing utilities."""

from __future__ import annotations

import numpy as np
from scipy.ndimage import maximum_filter1d, median_filter, minimum_filter1d, uniform_filter1d

ROLLING_SCALES = (
    ("5m", 11),
    ("15m", 31),
    ("30m", 61),
    ("60m", 121),
)

MOTION_FEATURES: list[str] = [
    "mot_valid",
    "log_enmo",
    "log_enmo_p90",
    "log_enmo_max",
    "log_enmo_std",
    "vm_std",
    "mad_vm",
    "axis_std_sum",
    "anglez_mean",
    "anglez_std",
    "anglez_diff_abs",
    "lids_10m",
    "still_flag",
    "still_run_centered_min",
    "dist_to_active_min",
] + [
    f"{base}_{tag}"
    for tag, _ in ROLLING_SCALES
    for base in (
        "log_enmo_mean",
        "log_enmo_max",
        "axis_std_mean",
        "anglez_diff_mean",
        "anglez_flip5_frac",
        "anglez_mean_std",
    )
]

HR_FEATURES: list[str] = [
    "hr_valid",
    "hr_valid_frac_15m",
    "hr_rel_med",
    "hr_z_mad",
    "hr_above_p10",
    "hr_std",
    "hr_rmssd_proxy",
    "hr_z_mean_5m",
    "hr_z_mean_15m",
    "hr_z_mean_30m",
    "hr_z_mean_90m",
    "hr_z_minus_30m",
    "hr_z_minus_90m",
    "hr_rel_std_5m",
    "hr_rel_std_15m",
    "hr_slope_15m",
    "hr_min_rel_5m",
    "hr_max_rel_5m",
]


def _rolling_mean(arr: np.ndarray, win: int) -> np.ndarray:
    return uniform_filter1d(arr.astype(np.float64), size=win, mode="nearest")


def _rolling_std(arr: np.ndarray, win: int) -> np.ndarray:
    a = arr.astype(np.float64)
    m1 = _rolling_mean(a, win)
    m2 = _rolling_mean(a * a, win)
    return np.sqrt(np.maximum(0.0, m2 - m1 * m1))


def _still_run_minutes(still_bool: np.ndarray, cap_min: float = 180.0) -> np.ndarray:
    """Centered contiguous stillness run duration (tolerating 1-epoch micro-blips), in minutes."""
    n = still_bool.size
    if n == 0:
        return np.zeros(0, dtype=np.float32)
    # Bridge single-epoch non-still gaps flanked by still epochs.
    bridged = still_bool.copy()
    if n >= 3:
        bridged[1:-1] |= still_bool[:-2] & still_bool[2:]
    out = np.zeros(n, dtype=np.float32)
    i = 0
    while i < n:
        if not bridged[i]:
            i += 1
            continue
        j = i
        while j < n and bridged[j]:
            j += 1
        dur_min = min(cap_min, (j - i) * 0.5)
        out[i:j] = dur_min
        i = j
    return out


def _dist_to_active_minutes(active_bool: np.ndarray, cap_min: float = 120.0) -> np.ndarray:
    """Two-pass O(N) distance (in minutes, capped) to nearest active movement epoch."""
    n = active_bool.size
    inf = cap_min * 2.0 + 10.0
    dist_ep = np.full(n, inf, dtype=np.float64)
    last = -10**9
    for i in range(n):
        if active_bool[i]:
            last = i
        dist_ep[i] = min(dist_ep[i], float(i - last))
    nxt = 10**9
    for i in range(n - 1, -1, -1):
        if active_bool[i]:
            nxt = i
        dist_ep[i] = min(dist_ep[i], float(nxt - i))
    return np.minimum(cap_min, dist_ep * 0.5).astype(np.float32)


def _fill_short_hr_gaps(hr: np.ndarray, max_gap: int = 4) -> np.ndarray:
    """Linearly interpolates short NaN gaps up to [max_gap] epochs inside one recording."""
    out = hr.astype(np.float64, copy=True)
    valid = np.isfinite(out)
    idx_v = np.flatnonzero(valid)
    if idx_v.size < 2:
        return out
    for a, b in zip(idx_v[:-1], idx_v[1:]):
        gap = b - a - 1
        if 0 < gap <= max_gap:
            out[a + 1 : b] = np.linspace(out[a], out[b], gap + 2)[1:-1]
    return out


def _group_recordings(data: dict[str, np.ndarray]) -> list[tuple[str, int, slice]]:
    """Identifies contiguous recording slices by night_id without reordering caller rows."""
    night_ids = data["night_id"]
    subjs = data["subject_id"]
    orders = data["night_order"]
    n = night_ids.size
    slices: list[tuple[str, int, slice]] = []
    start = 0
    while start < n:
        nid = night_ids[start]
        end = start + 1
        while end < n and night_ids[end] == nid:
            end += 1
        slices.append((str(subjs[start]), int(orders[start]), slice(start, end)))
        start = end
    # Safety check: verify no night_id appears non-contiguously.
    if len(slices) != int(np.unique(night_ids).size):
        raise ValueError("Recordings in data arrays must be grouped contiguously by night_id")
    return slices


def compute_features(
    data: dict[str, np.ndarray],
    hr_norm_mode: str = "night",
    include_hr: bool = True,
) -> tuple[np.ndarray, list[str]]:
    """
    Computes zero-leakage per-recording feature matrix [N, F] from preprocessed 30 s epochs.

    `hr_norm_mode`:
      - "night": normalizes each recording using its own valid HR median / MAD / p10.
      - "causal_prior": for night_order >= 2 with >= 60 valid prior epochs on the same subject,
        normalizes strictly against prior nights (`night_order < current`), falling back to night 1.
    """
    if hr_norm_mode not in ("night", "causal_prior"):
        raise ValueError(f"Unsupported hr_norm_mode: {hr_norm_mode}")

    n_total = int(data["enmo_mean"].size)
    feat_names = list(MOTION_FEATURES) + (list(HR_FEATURES) if include_hr else [])
    col_idx = {name: i for i, name in enumerate(feat_names)}
    X = np.zeros((n_total, len(feat_names)), dtype=np.float32)

    slices = _group_recordings(data)
    # Build causal prior HR histories per subject ordered by night_order.
    prior_hr_stats: dict[slice, tuple[float, float, float]] = {}
    if include_hr and hr_norm_mode == "causal_prior":
        by_subj: dict[str, list[tuple[int, slice]]] = {}
        for subj, order, sl in slices:
            by_subj.setdefault(subj, []).append((order, sl))
        for subj, items in by_subj.items():
            items.sort(key=lambda t: t[0])
            prior_vals: list[np.ndarray] = []
            for _, sl in items:
                if prior_vals:
                    concat_prior = np.concatenate(prior_vals)
                    if concat_prior.size >= 60:
                        med = float(np.median(concat_prior))
                        mad = max(2.5, 1.4826 * float(np.median(np.abs(concat_prior - med))))
                        p10 = float(np.percentile(concat_prior, 10))
                        prior_hr_stats[sl] = (med, mad, p10)
                cur_hr = data["hr_mean"][sl]
                cur_v = cur_hr[np.isfinite(cur_hr)]
                if cur_v.size > 0:
                    prior_vals.append(cur_v)

    for _, _, sl in slices:
        n = sl.stop - sl.start
        mot_valid = (data["n_mot"][sl] > 0) & np.isfinite(data["enmo_mean"][sl])
        enmo = np.where(mot_valid, np.maximum(0.0, data["enmo_mean"][sl].astype(np.float64)), 0.0)
        enmo_p90 = np.where(mot_valid, np.maximum(0.0, data["enmo_p90"][sl].astype(np.float64)), 0.0)
        enmo_max = np.where(mot_valid, np.maximum(0.0, data["enmo_max"][sl].astype(np.float64)), 0.0)
        enmo_std = np.where(mot_valid, np.maximum(0.0, data["enmo_std"][sl].astype(np.float64)), 0.0)
        vm_std = np.where(mot_valid, np.maximum(0.0, data["vm_std"][sl].astype(np.float64)), 0.0)
        mad_vm = np.where(mot_valid, np.maximum(0.0, data["mad_vm"][sl].astype(np.float64)), 0.0)
        axis_std = np.where(mot_valid, np.maximum(0.0, data["axis_std_sum"][sl].astype(np.float64)), 0.0)
        anglez = np.where(mot_valid & np.isfinite(data["anglez_mean"][sl]), data["anglez_mean"][sl].astype(np.float64), 0.0)
        anglez_std = np.where(mot_valid & np.isfinite(data["anglez_std"][sl]), data["anglez_std"][sl].astype(np.float64), 0.0)

        log_enmo = np.log1p(enmo * 1000.0)
        log_enmo_p90 = np.log1p(enmo_p90 * 1000.0)
        log_enmo_max = np.log1p(enmo_max * 1000.0)
        log_enmo_std = np.log1p(enmo_std * 1000.0)

        anglez_diff = np.zeros(n, dtype=np.float64)
        if n > 1:
            both_v = mot_valid[1:] & mot_valid[:-1]
            anglez_diff[1:] = np.where(both_v, np.abs(anglez[1:] - anglez[:-1]), 0.0)

        # LIDS (10-min = 21 epochs): 100 / (1 + sum(ENMO * 1000 / 1000)) = 100 / (1 + 21 * rolling_mean(enmo*100))
        lids = 100.0 / (1.0 + 21.0 * _rolling_mean(enmo, 21) * 100.0)
        still_bool = mot_valid & (enmo < 0.015) & (anglez_diff < 5.0)
        active_bool = mot_valid & (enmo >= 0.05)

        X[sl, col_idx["mot_valid"]] = mot_valid.astype(np.float32)
        X[sl, col_idx["log_enmo"]] = log_enmo.astype(np.float32)
        X[sl, col_idx["log_enmo_p90"]] = log_enmo_p90.astype(np.float32)
        X[sl, col_idx["log_enmo_max"]] = log_enmo_max.astype(np.float32)
        X[sl, col_idx["log_enmo_std"]] = log_enmo_std.astype(np.float32)
        X[sl, col_idx["vm_std"]] = vm_std.astype(np.float32)
        X[sl, col_idx["mad_vm"]] = mad_vm.astype(np.float32)
        X[sl, col_idx["axis_std_sum"]] = axis_std.astype(np.float32)
        X[sl, col_idx["anglez_mean"]] = anglez.astype(np.float32)
        X[sl, col_idx["anglez_std"]] = anglez_std.astype(np.float32)
        X[sl, col_idx["anglez_diff_abs"]] = anglez_diff.astype(np.float32)
        X[sl, col_idx["lids_10m"]] = lids.astype(np.float32)
        X[sl, col_idx["still_flag"]] = still_bool.astype(np.float32)
        X[sl, col_idx["still_run_centered_min"]] = _still_run_minutes(still_bool)
        X[sl, col_idx["dist_to_active_min"]] = _dist_to_active_minutes(active_bool)

        flip5 = (anglez_diff > 5.0).astype(np.float64)
        for tag, win in ROLLING_SCALES:
            X[sl, col_idx[f"log_enmo_mean_{tag}"]] = _rolling_mean(log_enmo, win).astype(np.float32)
            X[sl, col_idx[f"log_enmo_max_{tag}"]] = maximum_filter1d(log_enmo, size=win, mode="nearest").astype(np.float32)
            X[sl, col_idx[f"axis_std_mean_{tag}"]] = _rolling_mean(axis_std, win).astype(np.float32)
            X[sl, col_idx[f"anglez_diff_mean_{tag}"]] = _rolling_mean(anglez_diff, win).astype(np.float32)
            X[sl, col_idx[f"anglez_flip5_frac_{tag}"]] = _rolling_mean(flip5, win).astype(np.float32)
            X[sl, col_idx[f"anglez_mean_std_{tag}"]] = _rolling_std(anglez, win).astype(np.float32)

        if include_hr:
            hr_raw = data["hr_mean"][sl].astype(np.float64)
            hr_v_raw = np.isfinite(hr_raw)
            hr_interp = _fill_short_hr_gaps(hr_raw, max_gap=4)
            hr_v = np.isfinite(hr_interp)
            valid_vals = hr_raw[hr_v_raw]

            if sl in prior_hr_stats:
                med, mad, p10 = prior_hr_stats[sl]
            elif valid_vals.size > 0:
                med = float(np.median(valid_vals))
                mad = max(2.5, 1.4826 * float(np.median(np.abs(valid_vals - med))))
                p10 = float(np.percentile(valid_vals, 10))
            else:
                med, mad, p10 = 65.0, 5.0, 58.0

            hr_rel = np.where(hr_v, hr_interp - med, 0.0)
            hr_z = np.where(hr_v, (hr_interp - med) / mad, 0.0)
            hr_above_p10 = np.where(hr_v, hr_interp - p10, 0.0)
            hr_ep_std = np.where(hr_v_raw & np.isfinite(data["hr_std"][sl]), data["hr_std"][sl].astype(np.float64), 0.0)
            hr_rmssd = np.where(hr_v_raw & np.isfinite(data["hr_rmssd_proxy"][sl]), data["hr_rmssd_proxy"][sl].astype(np.float64), 0.0)

            hr_z_30 = _rolling_mean(hr_z, 61)
            hr_z_90 = _rolling_mean(hr_z, 181)
            hr_slope_15m = np.zeros(n, dtype=np.float64)
            if n > 30:
                hr_slope_15m[30:] = hr_z[30:] - hr_z[:-30]

            X[sl, col_idx["hr_valid"]] = hr_v.astype(np.float32)
            X[sl, col_idx["hr_valid_frac_15m"]] = _rolling_mean(hr_v_raw.astype(np.float64), 31).astype(np.float32)
            X[sl, col_idx["hr_rel_med"]] = hr_rel.astype(np.float32)
            X[sl, col_idx["hr_z_mad"]] = hr_z.astype(np.float32)
            X[sl, col_idx["hr_above_p10"]] = hr_above_p10.astype(np.float32)
            X[sl, col_idx["hr_std"]] = hr_ep_std.astype(np.float32)
            X[sl, col_idx["hr_rmssd_proxy"]] = hr_rmssd.astype(np.float32)
            X[sl, col_idx["hr_z_mean_5m"]] = _rolling_mean(hr_z, 11).astype(np.float32)
            X[sl, col_idx["hr_z_mean_15m"]] = _rolling_mean(hr_z, 31).astype(np.float32)
            X[sl, col_idx["hr_z_mean_30m"]] = hr_z_30.astype(np.float32)
            X[sl, col_idx["hr_z_mean_90m"]] = hr_z_90.astype(np.float32)
            X[sl, col_idx["hr_z_minus_30m"]] = (hr_z - hr_z_30).astype(np.float32)
            X[sl, col_idx["hr_z_minus_90m"]] = (hr_z - hr_z_90).astype(np.float32)
            X[sl, col_idx["hr_rel_std_5m"]] = _rolling_std(hr_rel, 11).astype(np.float32)
            X[sl, col_idx["hr_rel_std_15m"]] = _rolling_std(hr_rel, 31).astype(np.float32)
            X[sl, col_idx["hr_slope_15m"]] = hr_slope_15m.astype(np.float32)
            X[sl, col_idx["hr_min_rel_5m"]] = minimum_filter1d(hr_rel, size=11, mode="nearest").astype(np.float32)
            X[sl, col_idx["hr_max_rel_5m"]] = maximum_filter1d(hr_rel, size=11, mode="nearest").astype(np.float32)

    np.nan_to_num(X, copy=False, nan=0.0, posinf=0.0, neginf=0.0)
    return X, feat_names


def _find_consolidated_bouts(raw_sleep: np.ndarray, max_wake_gap_epochs: int) -> list[tuple[int, int]]:
    """Groups active sleep epochs into `[start, end)` bouts bridged across gaps <= `max_wake_gap_epochs`."""
    sleep_idx = np.flatnonzero(raw_sleep == 1)
    if sleep_idx.size == 0:
        return []
    bouts: list[tuple[int, int]] = []
    cur_start = int(sleep_idx[0])
    for a, b in zip(sleep_idx[:-1], sleep_idx[1:]):
        if (b - a - 1) > max_wake_gap_epochs:
            bouts.append((cur_start, int(a) + 1))
            cur_start = int(b)
    bouts.append((cur_start, int(sleep_idx[-1]) + 1))
    return bouts


def postprocess_sleep_bouts(
    probs: np.ndarray,
    threshold: float = 0.5,
    smooth_win: int = 5,
    min_bout_epochs: int = 40,
    max_wake_gap_epochs: int = 120,
) -> np.ndarray:
    """
    Applies median probability smoothing + van Hees / Heartline bout filtering on a single recording:
      - `smooth_win=5` epochs (2.5 min)
      - merges wake gaps <= `max_wake_gap_epochs` (60 min) when checking consolidated bout >= `min_bout_epochs` (20 min);
        raw interior wake gaps remain Wake (`0`) unless smoothed away so EBE wake specificity is preserved.
    """
    p = np.asarray(probs, dtype=np.float64)
    if p.size == 0:
        return np.zeros(0, dtype=np.int8)
    sm = median_filter(p, size=smooth_win, mode="nearest") if smooth_win > 1 else p
    out = (sm >= threshold).astype(np.int8)
    for s, e in _find_consolidated_bouts(out, max_wake_gap_epochs):
        if int(np.sum(out[s:e] == 1)) < min_bout_epochs:
            out[s:e] = 0
    return out


def count_sleep_bouts(binary_sleep: np.ndarray, min_bout_epochs: int = 40, max_wake_gap_epochs: int = 120) -> int:
    """Counts consolidated bouts with at least `min_bout_epochs` asleep epochs."""
    raw = (np.asarray(binary_sleep) == 1).astype(np.int8)
    return sum(1 for s, e in _find_consolidated_bouts(raw, max_wake_gap_epochs) if int(np.sum(raw[s:e] == 1)) >= min_bout_epochs)


def hdcza_baseline_predict(data: dict[str, np.ndarray], anglez_diff_thresh: float = 5.0, enmo_thresh: float = 0.015) -> np.ndarray:
    """
    Classical non-ML van Hees et al. (2018) HDCZA-style stillness + 20 min bout baseline per recording.
    Marks sustained arm-posture inactivity (5 min median |dAngleZ| <= 5 deg or ENMO < 0.015 g) and filters < 20 min bouts.
    """
    n_total = int(data["enmo_mean"].size)
    preds = np.zeros(n_total, dtype=np.int8)
    for _, _, sl in _group_recordings(data):
        mot_v = (data["n_mot"][sl] > 0) & np.isfinite(data["enmo_mean"][sl])
        enmo = np.where(mot_v, data["enmo_mean"][sl].astype(np.float64), 1.0)
        az = np.where(mot_v & np.isfinite(data["anglez_mean"][sl]), data["anglez_mean"][sl].astype(np.float64), 0.0)
        diff = np.abs(np.diff(az, prepend=az[0]))
        med_diff = median_filter(diff, size=11, mode="nearest")
        med_enmo = median_filter(enmo, size=11, mode="nearest")
        still = mot_v & (med_diff <= anglez_diff_thresh) & (med_enmo < enmo_thresh)
        preds[sl] = postprocess_sleep_bouts(still.astype(np.float64), threshold=0.5, smooth_win=1, min_bout_epochs=40)
    return preds
