#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Generates a compact cross-language golden parity fixture for Kotlin :shared tests."""

from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import sys

import numpy as np
from sklearn.ensemble import HistGradientBoostingClassifier

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[2]
sys.path.insert(0, str(HERE))

from features import compute_features, postprocess_sleep_bouts  # noqa: E402
from preprocess import _empty_epoch_arrays, _fill_hr_bins, _fill_motion_bins  # noqa: E402
from staging_model import build_staging_sequences  # noqa: E402


def _load_ecg_ml_utils():
    path = REPO_ROOT / "tools" / "ml" / "ecg-eval" / "ml_utils.py"
    spec = importlib.util.spec_from_file_location("ecg_ml_utils_fixture", path)
    mod = importlib.util.module_from_spec(spec)
    assert spec is not None and spec.loader is not None
    spec.loader.exec_module(mod)
    return mod


def _synth_raw_recording(
    rng: np.random.Generator,
    n_epochs: int,
    t0_sec: float,
    hr_base: float,
    hr_amp: float,
    enmo_offset: float,
    skip_mot_epochs: set[int],
    hr_gap_slice: slice,
) -> tuple[dict, dict[str, np.ndarray]]:
    # Raw 10 Hz accel (300 samples/epoch) + ~0.2 Hz HR (~6 samples/epoch).
    mot_t_parts, mot_x_parts, mot_y_parts, mot_z_parts = [], [], [], []
    hr_t_parts, hr_v_parts = [], []

    for k in range(n_epochs):
        ep_start = t0_sec + k * 30.0
        if k not in skip_mot_epochs:
            ts = ep_start + np.linspace(0.5, 29.5, 25)
            # Mix calm posture vs brief wake movement around k in 10..20 and 70..75.
            is_move = (10 <= k <= 18) or (70 <= k <= 74)
            noise = 0.045 if is_move else 0.004
            tilt = 0.25 if (k % 15) < 7 else -0.35
            x = np.full_like(ts, 0.20 + enmo_offset) + rng.normal(0.0, noise, ts.size)
            y = np.full_like(ts, tilt) + rng.normal(0.0, noise, ts.size)
            z_base = np.sqrt(np.maximum(0.05, 1.0 - (0.20**2 + tilt**2)))
            z = np.full_like(ts, z_base) + rng.normal(0.0, noise, ts.size)
            mot_t_parts.append(ts)
            mot_x_parts.append(x)
            mot_y_parts.append(y)
            mot_z_parts.append(z)

        if not (hr_gap_slice.start <= k < hr_gap_slice.stop):
            hts = ep_start + np.array([2.0, 7.0, 12.0, 17.0, 22.0, 27.0])
            trend = hr_base + hr_amp * np.sin(2.0 * np.pi * k / 45.0) + (6.0 if (10 <= k <= 18) else 0.0)
            vals = np.clip(trend + rng.normal(0.0, 1.4, hts.size), 35.0, 190.0)
            hr_t_parts.append(hts)
            hr_v_parts.append(vals)

    mot_t = np.concatenate(mot_t_parts)
    mot_x = np.concatenate(mot_x_parts)
    mot_y = np.concatenate(mot_y_parts)
    mot_z = np.concatenate(mot_z_parts)
    hr_t = np.concatenate(hr_t_parts)
    hr_v = np.concatenate(hr_v_parts)

    ep = _empty_epoch_arrays(n_epochs)
    _fill_motion_bins(ep, n_epochs, mot_t, mot_x, mot_y, mot_z, t0_sec)
    _fill_hr_bins(ep, n_epochs, hr_t, hr_v, t0_sec)

    raw_samples = {
        "t0_ms": int(round(t0_sec * 1000.0)),
        "n_epochs": n_epochs,
        "accel": [
            [int(round(t * 1000.0)), round(float(x), 6), round(float(y), 6), round(float(z), 6)]
            for t, x, y, z in zip(mot_t, mot_x, mot_y, mot_z)
        ],
        "hr": [
            [int(round(t * 1000.0)), round(float(b), 4)]
            for t, b in zip(hr_t, hr_v)
        ],
    }
    return raw_samples, ep


def _wrap_dataset(ep: dict[str, np.ndarray], subj: str, nid: str, order: int) -> dict[str, np.ndarray]:
    n = ep["n_mot"].size
    out = dict(ep)
    out.update(
        {
            "subject_id": np.full(n, subj),
            "night_id": np.full(n, nid),
            "night_order": np.full(n, order, dtype=np.int32),
            "epoch_idx": np.arange(n, dtype=np.int32),
            "t_rel_sec": np.arange(n, dtype=np.float64) * 30.0,
            "clock_hour": np.zeros(n, dtype=np.float32),
            "stage4": np.where(np.arange(n) < 12, 0, np.where((np.arange(n) % 4) == 0, 2, 1)).astype(np.int8),
            "is_sleep": np.where(np.arange(n) < 12, 0, 1).astype(np.int8),
        }
    )
    return out


def _clean_list(arr: np.ndarray) -> list:
    return [None if not np.isfinite(v) else round(float(v), 6) for v in arr]


def _epochs_json(ep: dict[str, np.ndarray], t0_ms: int) -> list[dict]:
    n = ep["n_mot"].size
    rows = []
    for k in range(n):
        rows.append(
            {
                "epochStartMs": t0_ms + k * 30_000,
                "nMot": int(ep["n_mot"][k]),
                "enmoMean": None if not np.isfinite(ep["enmo_mean"][k]) else float(ep["enmo_mean"][k]),
                "enmoStd": None if not np.isfinite(ep["enmo_std"][k]) else float(ep["enmo_std"][k]),
                "enmoP90": None if not np.isfinite(ep["enmo_p90"][k]) else float(ep["enmo_p90"][k]),
                "enmoMax": None if not np.isfinite(ep["enmo_max"][k]) else float(ep["enmo_max"][k]),
                "vmStd": None if not np.isfinite(ep["vm_std"][k]) else float(ep["vm_std"][k]),
                "madVm": None if not np.isfinite(ep["mad_vm"][k]) else float(ep["mad_vm"][k]),
                "axisStdSum": None if not np.isfinite(ep["axis_std_sum"][k]) else float(ep["axis_std_sum"][k]),
                "anglezMean": None if not np.isfinite(ep["anglez_mean"][k]) else float(ep["anglez_mean"][k]),
                "anglezStd": None if not np.isfinite(ep["anglez_std"][k]) else float(ep["anglez_std"][k]),
                "nHr": int(ep["n_hr"][k]),
                "hrMean": None if not np.isfinite(ep["hr_mean"][k]) else float(ep["hr_mean"][k]),
                "hrStd": None if not np.isfinite(ep["hr_std"][k]) else float(ep["hr_std"][k]),
                "hrMin": None if not np.isfinite(ep["hr_min"][k]) else float(ep["hr_min"][k]),
                "hrMax": None if not np.isfinite(ep["hr_max"][k]) else float(ep["hr_max"][k]),
                "hrRmssdProxy": None if not np.isfinite(ep["hr_rmssd_proxy"][k]) else float(ep["hr_rmssd_proxy"][k]),
            }
        )
    return rows


def main() -> int:
    ml_utils = _load_ecg_ml_utils()
    rng = np.random.default_rng(2026)

    raw1, ep1 = _synth_raw_recording(
        rng,
        n_epochs=90,
        t0_sec=1_796_000_010.0,
        hr_base=58.0,
        hr_amp=4.0,
        enmo_offset=0.0,
        skip_mot_epochs={25, 26, 27, 28},
        hr_gap_slice=slice(35, 37),
    )
    raw2, ep2 = _synth_raw_recording(
        rng,
        n_epochs=90,
        t0_sec=1_796_086_400.0,
        hr_base=66.0,
        hr_amp=6.0,
        enmo_offset=0.002,
        skip_mot_epochs=set(range(40, 54)),
        hr_gap_slice=slice(50, 53),
    )

    d1 = _wrap_dataset(ep1, "s1", "s1_1", 1)
    d2 = _wrap_dataset(ep2, "s1", "s1_2", 2)
    both = {k: np.concatenate([d1[k], d2[k]]) for k in d1}

    sw_names_hr = None
    X_sw_night_1, sw_names_hr = compute_features(d1, hr_norm_mode="night", include_hr=True)
    X_sw_mot_1, sw_names_mot = compute_features(d1, hr_norm_mode="night", include_hr=False)
    X_sw_causal_both, _ = compute_features(both, hr_norm_mode="causal_prior", include_hr=True)

    seqs_night, st_names_both = build_staging_sequences(d1, hr_norm_mode="night", time_mode="both")
    seqs_causal, st_names_causal = build_staging_sequences(both, hr_norm_mode="causal_prior", time_mode="causal_only")

    # Small synthetic Sleep/Wake GBDT matching RhythmModel JSON schema & features.
    y_train = np.where((np.arange(180) % 90) >= 20, 1, 0)
    clf = HistGradientBoostingClassifier(max_iter=10, max_leaf_nodes=15, min_samples_leaf=5, early_stopping=False, random_state=7)
    clf.fit(X_sw_causal_both, y_train)
    exported_gbdt = ml_utils.export_hist_model(
        clf,
        features=sw_names_hr,
        classes=["WAKE", "SLEEP"],
        thresholds={"sleep": 0.42},
        info="synthetic parity test model",
        temperature=1.15,
        logit_bias=[0.0, -0.15],
    )
    py_probs_n2 = ml_utils.predict_exported(exported_gbdt, X_sw_causal_both[90:]).astype(float)[:, 1]
    py_mask_n2 = postprocess_sleep_bouts(py_probs_n2, threshold=0.42, smooth_win=5, min_bout_epochs=40, max_wake_gap_epochs=120)

    # Also test a synthetic 150-epoch probability wave with an isolated 12m blip + 25m consolidated bout.
    bout_probs = np.zeros(150, dtype=np.float64)
    bout_probs[5:27] = 0.85   # 11 min -> dropped
    bout_probs[70:122] = 0.85  # 26 min -> survives
    bout_probs[92:96] = 0.10  # 2 min interior wake gap
    bout_mask = postprocess_sleep_bouts(bout_probs, threshold=0.5, smooth_win=5, min_bout_epochs=40, max_wake_gap_epochs=120)

    out_path = REPO_ROOT / "shared" / "src" / "test" / "resources" / "sleep" / "sleep_ml_parity_fixture.json"
    out_path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "rawNight1": raw1,
        "epochsNight1": _epochs_json(ep1, raw1["t0_ms"]),
        "epochsNight2": _epochs_json(ep2, raw2["t0_ms"]),
        "sleepWakeMotionNames": sw_names_mot,
        "sleepWakeHrNames": sw_names_hr,
        "stagingBothNames": st_names_both,
        "stagingCausalNames": st_names_causal,
        "sleepWakeNight1MotionOnly": X_sw_mot_1.round(6).tolist(),
        "sleepWakeNight1WithHr": X_sw_night_1.round(6).tolist(),
        "sleepWakeNight2CausalPriorWithHr": X_sw_causal_both[90:].round(6).tolist(),
        "stagingNight1Both": seqs_night[0]["X"].round(6).tolist(),
        "stagingNight2CausalPrior": seqs_causal[1]["X"].round(6).tolist(),
        "syntheticGbdt": exported_gbdt,
        "syntheticGbdtProbsNight2Causal": py_probs_n2.tolist(),
        "syntheticGbdtMaskNight2Causal": [bool(v) for v in py_mask_n2],
        "boutProbsTest": bout_probs.tolist(),
        "boutMaskExpected": [bool(v) for v in bout_mask],
    }
    out_path.write_text(json.dumps(payload, separators=(",", ":")), encoding="utf-8")
    print(f"Wrote fixture -> {out_path} ({out_path.stat().st_size / 1024:.1f} KB)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
