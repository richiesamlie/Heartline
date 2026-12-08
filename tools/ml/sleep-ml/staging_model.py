#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Full-night 4-class sleep staging (device-invariant features + MS-TCN/BiGRU refiner)."""

from __future__ import annotations

import math

import numpy as np
from scipy.ndimage import maximum_filter1d, minimum_filter1d
import torch
from torch import nn

from features import (
    MOTION_MAX_GAP_EPOCHS,
    ROLLING_SCALES,
    _dist_to_active_minutes,
    _fill_short_hr_gaps,
    _group_recordings,
    _rolling_mean,
    _rolling_std,
    _still_run_minutes,
)

STAGE_NAMES = ("Wake", "Light", "Deep", "REM")

TIME_CAUSAL_FEATURES = (
    "hours_since_start",
    "process_s_fast",
    "process_s_slow",
    "ultradian_sin_90m",
    "ultradian_cos_90m",
)
TIME_END_FEATURES = ("hours_until_end", "frac_of_night")
TIME_POS_FEATURES = TIME_CAUSAL_FEATURES + TIME_END_FEATURES

STAGING_MOTION_FEATURES: list[str] = [
    "mot_valid",
    "mot_valid_frac_15m",
    "log_enmo_excess",
    "log_enmo_p90_excess",
    "log_enmo_max_excess",
    "log_enmo_std",
    "log_vm_std",
    "log_mad_vm",
    "log_axis_std",
    "axis_std_z",
    "log_anglez_std",
    "log_anglez_diff",
    "lids_excess_10m",
    "still_flag",
    "still_run_centered_min",
    "dist_to_active_min",
] + [
    f"{base}_{tag}"
    for tag, _ in ROLLING_SCALES
    for base in (
        "log_axis_std_mean",
        "log_axis_std_max",
        "log_enmo_excess_mean",
        "log_enmo_excess_max",
        "anglez_diff_mean",
        "anglez_flip5_frac",
        "anglez_mean_std",
    )
]

STAGING_HR_FEATURES: list[str] = [
    "hr_valid",
    "hr_valid_frac_15m",
    "hr_rel_med",
    "hr_z_mad",
    "hr_above_p10_mad",
    "hr_pct_rank",
    "hr_std_z",
    "hr_rmssd_z",
    "hr_range_z",
    "hr_rmssd_z_mean_5m",
    "hr_rmssd_z_mean_15m",
    "hr_rmssd_z_mean_30m",
    "hr_rmssd_z_mean_60m",
    "hr_rmssd_z_minus_60m",
    "hr_std_z_mean_5m",
    "hr_std_z_mean_15m",
    "hr_std_z_mean_30m",
    "hr_range_z_mean_5m",
    "hr_range_z_mean_15m",
    "hr_range_z_mean_30m",
    "hr_diff1_abs",
    "hr_diff1_mean_5m",
    "hr_diff1_mean_15m",
    "hr_diff1_mean_30m",
    "hr_z_mean_5m",
    "hr_z_mean_15m",
    "hr_z_mean_30m",
    "hr_z_mean_60m",
    "hr_z_mean_90m",
    "hr_z_minus_15m",
    "hr_z_minus_30m",
    "hr_z_minus_60m",
    "hr_z_minus_90m",
    "hr_z_std_5m",
    "hr_z_std_15m",
    "hr_z_std_30m",
    "hr_z_std_ratio_5m_60m",
    "hr_z_range_5m",
    "hr_z_range_15m",
    "hr_slope_5m",
    "hr_slope_15m",
    "hr_slope_30m",
    "still_x_hr_rmssd_5m",
    "move_x_hr_surge",
]

BINARY_FLAG_FEATURES = frozenset({"mot_valid", "still_flag", "hr_valid"})


class _DepthwiseSeparableTcnBlock(nn.Module):
    """Residual depthwise-separable dilated Conv1d block over `[B, T, C]`."""

    def __init__(self, channels: int, kernel_size: int = 5, dilation: int = 1, dropout: float = 0.25) -> None:
        super().__init__()
        pad = (kernel_size - 1) * dilation // 2
        self.dw1 = nn.Conv1d(channels, channels, kernel_size=kernel_size, padding=pad, dilation=dilation, groups=channels)
        self.pw1 = nn.Conv1d(channels, channels, kernel_size=1)
        self.norm1 = nn.LayerNorm(channels)
        self.dw2 = nn.Conv1d(channels, channels, kernel_size=kernel_size, padding=pad, dilation=dilation, groups=channels)
        self.pw2 = nn.Conv1d(channels, channels, kernel_size=1)
        self.norm2 = nn.LayerNorm(channels)
        self.act = nn.GELU()
        self.drop = nn.Dropout(dropout)

    def forward(self, x: torch.Tensor, valid_mask: torch.Tensor | None = None) -> torch.Tensor:
        h = self.pw1(self.dw1(x.transpose(1, 2))).transpose(1, 2)
        h = self.drop(self.act(self.norm1(h)))
        if valid_mask is not None:
            h = h * valid_mask
        h = self.pw2(self.dw2(h.transpose(1, 2))).transpose(1, 2)
        h = self.drop(self.act(self.norm2(h)))
        out = x + h
        if valid_mask is not None:
            out = out * valid_mask
        return out


class SleepStageSeqNet(nn.Module):
    """Two-stage dilated depthwise TCN + BiGRU + MS-TCN probability refiner for 30 s 4-class staging."""

    def __init__(
        self,
        in_features: int,
        hidden: int = 64,
        refine_hidden: int = 32,
        num_classes: int = 4,
        dropout: float = 0.25,
    ) -> None:
        super().__init__()
        self.in_features = in_features
        self.hidden = hidden
        self.refine_hidden = refine_hidden
        self.num_classes = num_classes

        self.stem = nn.Sequential(
            nn.Linear(in_features, hidden),
            nn.LayerNorm(hidden),
            nn.GELU(),
            nn.Dropout(dropout),
        )
        self.tcn_blocks = nn.ModuleList(
            [
                _DepthwiseSeparableTcnBlock(hidden, kernel_size=5, dilation=d, dropout=dropout)
                for d in (1, 2, 4, 8, 16, 32)
            ]
        )
        self.gru = nn.GRU(
            input_size=hidden,
            hidden_size=hidden,
            num_layers=2,
            batch_first=True,
            bidirectional=True,
            dropout=dropout,
        )
        self.gru_proj = nn.Sequential(
            nn.Linear(2 * hidden, hidden),
            nn.LayerNorm(hidden),
            nn.GELU(),
            nn.Dropout(dropout),
        )
        self.head1 = nn.Linear(hidden, num_classes)

        self.refine_in = nn.Sequential(
            nn.Linear(num_classes, refine_hidden),
            nn.LayerNorm(refine_hidden),
            nn.GELU(),
        )
        self.refine_blocks = nn.ModuleList(
            [
                _DepthwiseSeparableTcnBlock(refine_hidden, kernel_size=5, dilation=d, dropout=0.15)
                for d in (1, 2, 4)
            ]
        )
        self.head2 = nn.Linear(refine_hidden, num_classes)
        nn.init.zeros_(self.head2.weight)
        nn.init.zeros_(self.head2.bias)

    def forward(
        self,
        x: torch.Tensor,
        valid_mask: torch.Tensor | None = None,
        return_aux: bool = False,
    ) -> torch.Tensor | tuple[torch.Tensor, torch.Tensor]:
        # x: [B, T, F] -> logits [B, T, 4]
        h = self.stem(x)
        if valid_mask is not None:
            h = h * valid_mask
        for blk in self.tcn_blocks:
            h = blk(h, valid_mask)
        gru_out, _ = self.gru(h)
        if valid_mask is not None:
            gru_out = gru_out * valid_mask
        h_fused = h + self.gru_proj(gru_out)
        if valid_mask is not None:
            h_fused = h_fused * valid_mask
        logits1 = self.head1(h_fused)

        probs1 = torch.softmax(logits1, dim=-1)
        r = self.refine_in(probs1)
        if valid_mask is not None:
            r = r * valid_mask
        for rblk in self.refine_blocks:
            r = rblk(r, valid_mask)
        logits2 = logits1 + self.head2(r)

        if return_aux:
            return logits2, logits1
        return logits2


def staging_feature_names(time_mode: str = "both") -> list[str]:
    base = list(STAGING_MOTION_FEATURES) + list(STAGING_HR_FEATURES)
    if time_mode == "both":
        return base + list(TIME_POS_FEATURES)
    if time_mode == "causal_only":
        return base + list(TIME_CAUSAL_FEATURES)
    if time_mode == "none":
        return base
    raise ValueError(f"Unsupported time_mode: {time_mode}")


def _robust_med_mad(
    vals: np.ndarray,
    min_mad: float,
    default_med: float,
    default_mad: float,
) -> tuple[float, float]:
    finite = vals[np.isfinite(vals)]
    if finite.size == 0:
        return default_med, default_mad
    med = float(np.median(finite))
    mad = max(min_mad, 1.4826 * float(np.median(np.abs(finite - med))))
    return med, mad


def _collect_prior_stats(
    slices: list[tuple[str, int, slice]],
    data: dict[str, np.ndarray],
) -> tuple[dict[slice, tuple[float, float, float]], dict[slice, dict]]:
    """Computes strictly causal prior-night motion & HR/HRV reference stats per recording slice."""
    prior_mot: dict[slice, tuple[float, float, float]] = {}
    prior_hr: dict[slice, dict] = {}
    by_subj: dict[str, list[tuple[int, slice]]] = {}
    for subj, order, sl in slices:
        by_subj.setdefault(subj, []).append((order, sl))

    for _, items in by_subj.items():
        items.sort(key=lambda t: t[0])
        mot_enmos: list[np.ndarray] = []
        mot_log_axis: list[np.ndarray] = []
        hr_vals_hist: list[np.ndarray] = []
        hr_std_hist: list[np.ndarray] = []
        hr_rmssd_hist: list[np.ndarray] = []
        hr_range_hist: list[np.ndarray] = []

        for _, sl in items:
            if mot_enmos:
                cat_e = np.concatenate(mot_enmos)
                cat_a = np.concatenate(mot_log_axis)
                if cat_e.size >= 60:
                    ax_med, ax_mad = _robust_med_mad(cat_a, min_mad=0.15, default_med=2.0, default_mad=0.5)
                    prior_mot[sl] = (float(np.percentile(cat_e, 10)), ax_med, ax_mad)

            if hr_vals_hist:
                cat_hr = np.concatenate(hr_vals_hist)
                if cat_hr.size >= 60:
                    med, mad = _robust_med_mad(cat_hr, min_mad=2.5, default_med=65.0, default_mad=5.0)
                    p10 = float(np.percentile(cat_hr, 10))
                    cat_std = np.concatenate(hr_std_hist) if hr_std_hist else np.empty(0)
                    cat_rm = np.concatenate(hr_rmssd_hist) if hr_rmssd_hist else np.empty(0)
                    cat_rg = np.concatenate(hr_range_hist) if hr_range_hist else np.empty(0)
                    prior_hr[sl] = {
                        "med": med,
                        "mad": mad,
                        "p10": p10,
                        "sorted_hr": np.sort(cat_hr),
                        "std_stats": _robust_med_mad(cat_std, min_mad=0.15, default_med=0.6, default_mad=0.3),
                        "rmssd_stats": _robust_med_mad(cat_rm, min_mad=0.15, default_med=0.65, default_mad=0.3),
                        "range_stats": _robust_med_mad(cat_rg, min_mad=0.15, default_med=1.1, default_mad=0.4),
                    }

            mv = (data["n_mot"][sl] > 0) & np.isfinite(data["enmo_mean"][sl])
            if mv.any():
                e_cur = np.maximum(0.0, data["enmo_mean"][sl][mv].astype(np.float64))
                ax_cur = np.log1p(np.maximum(0.0, data["axis_std_sum"][sl][mv].astype(np.float64)) * 1000.0)
                ax_cur = ax_cur[np.isfinite(ax_cur)]
                if e_cur.size > 0 and ax_cur.size > 0:
                    mot_enmos.append(e_cur)
                    mot_log_axis.append(ax_cur)

            hv = np.isfinite(data["hr_mean"][sl])
            if hv.any():
                hr_vals_hist.append(data["hr_mean"][sl][hv].astype(np.float64))
                sv = data["hr_std"][sl][hv].astype(np.float64)
                rv = data["hr_rmssd_proxy"][sl][hv].astype(np.float64)
                rg = (data["hr_max"][sl][hv] - data["hr_min"][sl][hv]).astype(np.float64)
                if np.isfinite(sv).any():
                    hr_std_hist.append(np.log1p(np.maximum(0.0, sv[np.isfinite(sv)])))
                if np.isfinite(rv).any():
                    hr_rmssd_hist.append(np.log1p(np.maximum(0.0, rv[np.isfinite(rv)])))
                if np.isfinite(rg).any():
                    hr_range_hist.append(np.log1p(np.maximum(0.0, rg[np.isfinite(rg)])))

    return prior_mot, prior_hr


def _time_feature_matrix(n_epochs: int, time_mode: str) -> np.ndarray | None:
    if time_mode == "none":
        return None
    t_idx = np.arange(n_epochs, dtype=np.float64)
    t_h = t_idx * (30.0 / 3600.0)
    cols = [
        t_h,
        np.exp(-t_h / 2.0),
        np.exp(-t_h / 4.5),
        np.sin((2.0 * math.pi / 1.5) * t_h),
        np.cos((2.0 * math.pi / 1.5) * t_h),
    ]
    if time_mode == "both":
        rem_h = (max(n_epochs - 1, 0) - t_idx) * (30.0 / 3600.0)
        frac = t_idx / max(float(n_epochs - 1), 1.0)
        cols.extend([rem_h, frac])
    elif time_mode != "causal_only":
        raise ValueError(f"Unsupported time_mode: {time_mode}")
    return np.column_stack(cols).astype(np.float32)


def compute_staging_features(data: dict[str, np.ndarray], hr_norm_mode: str = "night") -> tuple[np.ndarray, list[str]]:
    """
    Computes device-invariant, multi-scale HRV + motion staging features `[N, F]` isolated per recording slice.

    `hr_norm_mode`:
      - `"night"`: normalizes each recording using its own calibration floor / median / MAD / empirical quantiles.
      - `"causal_prior"`: for multi-night recordings with `>= 60` valid prior epochs on the same subject,
        normalizes strictly against prior nights (`night_order < current`), falling back on night 1.
    """
    if hr_norm_mode not in ("night", "causal_prior"):
        raise ValueError(f"Unsupported hr_norm_mode: {hr_norm_mode}")

    n_total = int(data["enmo_mean"].size)
    feat_names = list(STAGING_MOTION_FEATURES) + list(STAGING_HR_FEATURES)
    col_idx = {name: i for i, name in enumerate(feat_names)}
    X = np.zeros((n_total, len(feat_names)), dtype=np.float32)

    slices = _group_recordings(data)
    prior_mot, prior_hr = _collect_prior_stats(slices, data) if hr_norm_mode == "causal_prior" else ({}, {})

    for _, _, sl in slices:
        n = sl.stop - sl.start
        mot_valid = (data["n_mot"][sl] > 0) & np.isfinite(data["enmo_mean"][sl])

        def _mot_interp(key: str, clamp_nonneg: bool = True) -> np.ndarray:
            vals = data[key][sl].astype(np.float64)
            finite = mot_valid & np.isfinite(vals)
            if clamp_nonneg:
                vals = np.maximum(0.0, vals)
            raw = np.where(finite, vals, np.nan)
            return _fill_short_hr_gaps(raw, max_gap=MOTION_MAX_GAP_EPOCHS)

        enmo_interp = _mot_interp("enmo_mean")
        mot_filled = np.isfinite(enmo_interp)
        enmo = np.where(mot_filled, enmo_interp, 0.0)
        enmo_p90 = np.where(mot_filled, _mot_interp("enmo_p90"), 0.0)
        enmo_max = np.where(mot_filled, _mot_interp("enmo_max"), 0.0)
        enmo_std = np.where(mot_filled, _mot_interp("enmo_std"), 0.0)
        vm_std = np.where(mot_filled, _mot_interp("vm_std"), 0.0)
        mad_vm = np.where(mot_filled, _mot_interp("mad_vm"), 0.0)
        axis_std = np.where(mot_filled, _mot_interp("axis_std_sum"), 0.0)

        anglez_raw = np.where(mot_valid & np.isfinite(data["anglez_mean"][sl]), data["anglez_mean"][sl].astype(np.float64), np.nan)
        anglez_interp = _fill_short_hr_gaps(anglez_raw, max_gap=MOTION_MAX_GAP_EPOCHS)
        anglez = np.where(mot_filled & np.isfinite(anglez_interp), anglez_interp, 0.0)
        anglez_std_interp = _mot_interp("anglez_std")
        anglez_std = np.where(mot_filled & np.isfinite(anglez_std_interp), anglez_std_interp, 0.0)

        log_axis = np.where(mot_filled, np.log1p(axis_std * 1000.0), 0.0)
        if sl in prior_mot:
            enmo_floor, ax_med, ax_mad = prior_mot[sl]
        elif mot_valid.any():
            enmo_floor = float(np.percentile(enmo[mot_valid], 10))
            ax_med, ax_mad = _robust_med_mad(log_axis[mot_valid], min_mad=0.15, default_med=2.0, default_mad=0.5)
        else:
            enmo_floor, ax_med, ax_mad = 0.0, 2.0, 0.5

        enmo_exc = np.where(mot_filled, np.maximum(0.0, enmo - enmo_floor), 0.0)
        enmo_p90_exc = np.where(mot_filled, np.maximum(0.0, enmo_p90 - enmo_floor), 0.0)
        enmo_max_exc = np.where(mot_filled, np.maximum(0.0, enmo_max - enmo_floor), 0.0)
        log_enmo_exc = np.log1p(enmo_exc * 1000.0)
        log_axis_z = np.where(mot_filled, (log_axis - ax_med) / ax_mad, 0.0)

        anglez_diff = np.zeros(n, dtype=np.float64)
        last_v = -1
        for i in range(n):
            if mot_valid[i] and np.isfinite(anglez_raw[i]):
                if last_v >= 0 and (i - last_v) <= (MOTION_MAX_GAP_EPOCHS + 1):
                    anglez_diff[i] = abs(anglez_raw[i] - anglez_raw[last_v])
                last_v = i

        lids_exc = 100.0 / (1.0 + 21.0 * _rolling_mean(enmo_exc, 21) * 100.0)
        still_bool = mot_filled & (enmo_exc < 0.012) & (anglez_diff < 5.0) & (axis_std < 0.025)
        active_bool = mot_filled & ((enmo_exc >= 0.035) | (axis_std >= 0.050))

        X[sl, col_idx["mot_valid"]] = mot_valid.astype(np.float32)
        X[sl, col_idx["mot_valid_frac_15m"]] = _rolling_mean(mot_valid.astype(np.float64), 31).astype(np.float32)
        X[sl, col_idx["log_enmo_excess"]] = log_enmo_exc.astype(np.float32)
        X[sl, col_idx["log_enmo_p90_excess"]] = np.log1p(enmo_p90_exc * 1000.0).astype(np.float32)
        X[sl, col_idx["log_enmo_max_excess"]] = np.log1p(enmo_max_exc * 1000.0).astype(np.float32)
        X[sl, col_idx["log_enmo_std"]] = np.log1p(enmo_std * 1000.0).astype(np.float32)
        X[sl, col_idx["log_vm_std"]] = np.log1p(vm_std * 1000.0).astype(np.float32)
        X[sl, col_idx["log_mad_vm"]] = np.log1p(mad_vm * 1000.0).astype(np.float32)
        X[sl, col_idx["log_axis_std"]] = log_axis.astype(np.float32)
        X[sl, col_idx["axis_std_z"]] = log_axis_z.astype(np.float32)
        X[sl, col_idx["log_anglez_std"]] = np.log1p(anglez_std * 10.0).astype(np.float32)
        X[sl, col_idx["log_anglez_diff"]] = np.log1p(anglez_diff).astype(np.float32)
        X[sl, col_idx["lids_excess_10m"]] = lids_exc.astype(np.float32)
        X[sl, col_idx["still_flag"]] = still_bool.astype(np.float32)
        X[sl, col_idx["still_run_centered_min"]] = _still_run_minutes(still_bool)
        X[sl, col_idx["dist_to_active_min"]] = _dist_to_active_minutes(active_bool)

        flip5 = (anglez_diff > 5.0).astype(np.float64)
        for tag, win in ROLLING_SCALES:
            X[sl, col_idx[f"log_axis_std_mean_{tag}"]] = _rolling_mean(log_axis, win).astype(np.float32)
            X[sl, col_idx[f"log_axis_std_max_{tag}"]] = maximum_filter1d(log_axis, size=win, mode="nearest").astype(np.float32)
            X[sl, col_idx[f"log_enmo_excess_mean_{tag}"]] = _rolling_mean(log_enmo_exc, win).astype(np.float32)
            X[sl, col_idx[f"log_enmo_excess_max_{tag}"]] = maximum_filter1d(log_enmo_exc, size=win, mode="nearest").astype(np.float32)
            X[sl, col_idx[f"anglez_diff_mean_{tag}"]] = _rolling_mean(anglez_diff, win).astype(np.float32)
            X[sl, col_idx[f"anglez_flip5_frac_{tag}"]] = _rolling_mean(flip5, win).astype(np.float32)
            X[sl, col_idx[f"anglez_mean_std_{tag}"]] = _rolling_std(anglez, win).astype(np.float32)

        # HR + HRV features (short gaps <= 2 min interpolated cleanly within slice).
        hr_raw = data["hr_mean"][sl].astype(np.float64)
        hr_v_raw = np.isfinite(hr_raw)
        hr_interp = _fill_short_hr_gaps(hr_raw, max_gap=4)
        hr_v = np.isfinite(hr_interp)

        hr_std_interp = _fill_short_hr_gaps(np.where(hr_v_raw, np.maximum(0.0, data["hr_std"][sl].astype(np.float64)), np.nan), max_gap=4)
        hr_rm_interp = _fill_short_hr_gaps(np.where(hr_v_raw, np.maximum(0.0, data["hr_rmssd_proxy"][sl].astype(np.float64)), np.nan), max_gap=4)
        hr_rg_raw = np.where(hr_v_raw, np.maximum(0.0, (data["hr_max"][sl] - data["hr_min"][sl]).astype(np.float64)), np.nan)
        hr_rg_interp = _fill_short_hr_gaps(hr_rg_raw, max_gap=4)

        log_std = np.where(np.isfinite(hr_std_interp), np.log1p(np.maximum(0.0, hr_std_interp)), np.nan)
        log_rm = np.where(np.isfinite(hr_rm_interp), np.log1p(np.maximum(0.0, hr_rm_interp)), np.nan)
        log_rg = np.where(np.isfinite(hr_rg_interp), np.log1p(np.maximum(0.0, hr_rg_interp)), np.nan)

        valid_vals = hr_raw[hr_v_raw]
        if sl in prior_hr:
            st = prior_hr[sl]
            med, mad, p10 = st["med"], st["mad"], st["p10"]
            sorted_hr = st["sorted_hr"]
            std_med, std_mad = st["std_stats"]
            rm_med, rm_mad = st["rmssd_stats"]
            rg_med, rg_mad = st["range_stats"]
        elif valid_vals.size > 0:
            med, mad = _robust_med_mad(valid_vals, min_mad=2.5, default_med=65.0, default_mad=5.0)
            p10 = float(np.percentile(valid_vals, 10))
            sorted_hr = np.sort(valid_vals)
            std_med, std_mad = _robust_med_mad(log_std[hr_v_raw], min_mad=0.15, default_med=0.6, default_mad=0.3)
            rm_med, rm_mad = _robust_med_mad(log_rm[hr_v_raw], min_mad=0.15, default_med=0.65, default_mad=0.3)
            rg_med, rg_mad = _robust_med_mad(log_rg[hr_v_raw], min_mad=0.15, default_med=1.1, default_mad=0.4)
        else:
            med, mad, p10 = 65.0, 5.0, 58.0
            sorted_hr = np.array([65.0], dtype=np.float64)
            std_med, std_mad = 0.6, 0.3
            rm_med, rm_mad = 0.65, 0.3
            rg_med, rg_mad = 1.1, 0.4

        hr_rel = np.where(hr_v, hr_interp - med, 0.0)
        hr_z = np.where(hr_v, (hr_interp - med) / mad, 0.0)
        hr_above_p10_mad = np.where(hr_v, (hr_interp - p10) / mad, 0.0)
        hr_pct = np.where(hr_v, np.searchsorted(sorted_hr, np.where(hr_v, hr_interp, med), side="right") / max(float(sorted_hr.size), 1.0), 0.5)

        hr_std_z = np.where(np.isfinite(log_std), (log_std - std_med) / std_mad, 0.0)
        hr_rm_z = np.where(np.isfinite(log_rm), (log_rm - rm_med) / rm_mad, 0.0)
        hr_rg_z = np.where(np.isfinite(log_rg), (log_rg - rg_med) / rg_mad, 0.0)

        hr_diff1 = np.zeros(n, dtype=np.float64)
        if n > 1:
            both_h = hr_v[1:] & hr_v[:-1]
            hr_diff1[1:] = np.where(both_h, np.abs(hr_z[1:] - hr_z[:-1]), 0.0)

        hr_z_15 = _rolling_mean(hr_z, 31)
        hr_z_30 = _rolling_mean(hr_z, 61)
        hr_z_60 = _rolling_mean(hr_z, 121)
        hr_z_90 = _rolling_mean(hr_z, 181)
        hr_rm_z_5 = _rolling_mean(hr_rm_z, 11)
        hr_rm_z_60 = _rolling_mean(hr_rm_z, 121)

        hr_z_std_5 = _rolling_std(hr_z, 11)
        hr_z_std_60 = _rolling_std(hr_z, 121)

        def _causal_slope(lag_epochs: int) -> np.ndarray:
            out_s = np.zeros(n, dtype=np.float64)
            if n > lag_epochs:
                bv = hr_v[lag_epochs:] & hr_v[:-lag_epochs]
                out_s[lag_epochs:] = np.where(bv, hr_z[lag_epochs:] - hr_z[:-lag_epochs], 0.0)
            return out_s

        X[sl, col_idx["hr_valid"]] = hr_v.astype(np.float32)
        X[sl, col_idx["hr_valid_frac_15m"]] = _rolling_mean(hr_v_raw.astype(np.float64), 31).astype(np.float32)
        X[sl, col_idx["hr_rel_med"]] = hr_rel.astype(np.float32)
        X[sl, col_idx["hr_z_mad"]] = hr_z.astype(np.float32)
        X[sl, col_idx["hr_above_p10_mad"]] = hr_above_p10_mad.astype(np.float32)
        X[sl, col_idx["hr_pct_rank"]] = hr_pct.astype(np.float32)

        X[sl, col_idx["hr_std_z"]] = hr_std_z.astype(np.float32)
        X[sl, col_idx["hr_rmssd_z"]] = hr_rm_z.astype(np.float32)
        X[sl, col_idx["hr_range_z"]] = hr_rg_z.astype(np.float32)

        X[sl, col_idx["hr_rmssd_z_mean_5m"]] = hr_rm_z_5.astype(np.float32)
        X[sl, col_idx["hr_rmssd_z_mean_15m"]] = _rolling_mean(hr_rm_z, 31).astype(np.float32)
        X[sl, col_idx["hr_rmssd_z_mean_30m"]] = _rolling_mean(hr_rm_z, 61).astype(np.float32)
        X[sl, col_idx["hr_rmssd_z_mean_60m"]] = hr_rm_z_60.astype(np.float32)
        X[sl, col_idx["hr_rmssd_z_minus_60m"]] = (hr_rm_z_5 - hr_rm_z_60).astype(np.float32)

        X[sl, col_idx["hr_std_z_mean_5m"]] = _rolling_mean(hr_std_z, 11).astype(np.float32)
        X[sl, col_idx["hr_std_z_mean_15m"]] = _rolling_mean(hr_std_z, 31).astype(np.float32)
        X[sl, col_idx["hr_std_z_mean_30m"]] = _rolling_mean(hr_std_z, 61).astype(np.float32)

        X[sl, col_idx["hr_range_z_mean_5m"]] = _rolling_mean(hr_rg_z, 11).astype(np.float32)
        X[sl, col_idx["hr_range_z_mean_15m"]] = _rolling_mean(hr_rg_z, 31).astype(np.float32)
        X[sl, col_idx["hr_range_z_mean_30m"]] = _rolling_mean(hr_rg_z, 61).astype(np.float32)

        X[sl, col_idx["hr_diff1_abs"]] = hr_diff1.astype(np.float32)
        X[sl, col_idx["hr_diff1_mean_5m"]] = _rolling_mean(hr_diff1, 11).astype(np.float32)
        X[sl, col_idx["hr_diff1_mean_15m"]] = _rolling_mean(hr_diff1, 31).astype(np.float32)
        X[sl, col_idx["hr_diff1_mean_30m"]] = _rolling_mean(hr_diff1, 61).astype(np.float32)

        X[sl, col_idx["hr_z_mean_5m"]] = _rolling_mean(hr_z, 11).astype(np.float32)
        X[sl, col_idx["hr_z_mean_15m"]] = hr_z_15.astype(np.float32)
        X[sl, col_idx["hr_z_mean_30m"]] = hr_z_30.astype(np.float32)
        X[sl, col_idx["hr_z_mean_60m"]] = hr_z_60.astype(np.float32)
        X[sl, col_idx["hr_z_mean_90m"]] = hr_z_90.astype(np.float32)

        X[sl, col_idx["hr_z_minus_15m"]] = (hr_z - hr_z_15).astype(np.float32)
        X[sl, col_idx["hr_z_minus_30m"]] = (hr_z - hr_z_30).astype(np.float32)
        X[sl, col_idx["hr_z_minus_60m"]] = (hr_z - hr_z_60).astype(np.float32)
        X[sl, col_idx["hr_z_minus_90m"]] = (hr_z - hr_z_90).astype(np.float32)

        X[sl, col_idx["hr_z_std_5m"]] = hr_z_std_5.astype(np.float32)
        X[sl, col_idx["hr_z_std_15m"]] = _rolling_std(hr_z, 31).astype(np.float32)
        X[sl, col_idx["hr_z_std_30m"]] = _rolling_std(hr_z, 61).astype(np.float32)
        X[sl, col_idx["hr_z_std_ratio_5m_60m"]] = (hr_z_std_5 / (hr_z_std_60 + 0.25)).astype(np.float32)

        X[sl, col_idx["hr_z_range_5m"]] = (
            maximum_filter1d(hr_z, size=11, mode="nearest") - minimum_filter1d(hr_z, size=11, mode="nearest")
        ).astype(np.float32)
        X[sl, col_idx["hr_z_range_15m"]] = (
            maximum_filter1d(hr_z, size=31, mode="nearest") - minimum_filter1d(hr_z, size=31, mode="nearest")
        ).astype(np.float32)

        X[sl, col_idx["hr_slope_5m"]] = _causal_slope(10).astype(np.float32)
        X[sl, col_idx["hr_slope_15m"]] = _causal_slope(30).astype(np.float32)
        X[sl, col_idx["hr_slope_30m"]] = _causal_slope(60).astype(np.float32)

        X[sl, col_idx["still_x_hr_rmssd_5m"]] = (still_bool.astype(np.float64) * hr_rm_z_5).astype(np.float32)
        X[sl, col_idx["move_x_hr_surge"]] = (log_axis * np.maximum(0.0, hr_z - hr_z_30)).astype(np.float32)

    np.nan_to_num(X, copy=False, nan=0.0, posinf=0.0, neginf=0.0)
    return X, feat_names


def build_staging_sequences(
    data: dict[str, np.ndarray],
    cohorts: np.ndarray | None = None,
    hr_norm_mode: str = "night",
    time_mode: str = "both",
) -> tuple[list[dict], list[str]]:
    """Builds per-night feature/label sequence dicts `[T, F]` ready for sequence training and CV."""
    X_base, _ = compute_staging_features(data, hr_norm_mode=hr_norm_mode)
    feat_names = staging_feature_names(time_mode)

    seqs: list[dict] = []
    for subj, order, sl in _group_recordings(data):
        n = sl.stop - sl.start
        x_sl = X_base[sl]
        t_mat = _time_feature_matrix(n, time_mode)
        x_seq = np.concatenate([x_sl, t_mat], axis=1) if t_mat is not None else x_sl

        nid = str(data["night_id"][sl.start])
        cid = int(cohorts[sl.start]) if cohorts is not None else 0
        seqs.append(
            {
                "subject_id": subj,
                "night_id": nid,
                "night_order": int(order),
                "cohort_id": cid,
                "X": x_seq.astype(np.float32, copy=False),
                "stage4": data["stage4"][sl].astype(np.int64, copy=False),
                "is_sleep": data["is_sleep"][sl].astype(np.int8, copy=False),
            }
        )

    assert len(feat_names) == seqs[0]["X"].shape[1]
    return seqs, feat_names
