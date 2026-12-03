#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Unified 30-second epoch preprocessor for Sleep-Accel, bidsleep-dataset, and CAPTURE-24."""

from __future__ import annotations

import argparse
from concurrent.futures import ProcessPoolExecutor, as_completed
import csv
import datetime
import gzip
import io
import json
from pathlib import Path
import time
import zipfile
from zoneinfo import ZoneInfo

import numpy as np
import pandas as pd
import scipy.io

from datasets import is_inside_git_repo

EPOCH_SEC = 30.0
EASTERN_TZ = ZoneInfo("America/New_York")

# Unified 4-class stage encoding: 0=Wake, 1=Light(N1+N2), 2=Deep(N3+N4), 3=REM, -1=Unknown
SLEEP_ACCEL_STAGE_MAP = {0: 0, 1: 1, 2: 1, 3: 2, 4: 2, 5: 3, -1: -1}
BIDSLEEP_STAGE_MAP = {0: 0, 1: 1, 2: 1, 3: 2, 4: 3, 5: -1}
NEWCASTLE_STAGE_MAP = {"W": 0, "N1": 1, "N2": 1, "N3": 2, "R": 3}

# Activity group encoding for CAPTURE-24 waking breakdown: 0=sleep, 1=sitting, 2=other_sedentary, 3=active, -1=n/a
ACT_SLEEP = 0
ACT_SITTING = 1
ACT_OTHER_SEDENTARY = 2
ACT_ACTIVE = 3


def _empty_epoch_arrays(n_epochs: int) -> dict[str, np.ndarray]:
    nan32 = lambda: np.full(n_epochs, np.nan, dtype=np.float32)
    return {
        "n_mot": np.zeros(n_epochs, dtype=np.int32),
        "enmo_mean": nan32(),
        "enmo_std": nan32(),
        "enmo_p90": nan32(),
        "enmo_max": nan32(),
        "vm_std": nan32(),
        "mad_vm": nan32(),
        "axis_std_sum": nan32(),
        "anglez_mean": nan32(),
        "anglez_std": nan32(),
        "n_hr": np.zeros(n_epochs, dtype=np.int32),
        "hr_mean": nan32(),
        "hr_std": nan32(),
        "hr_min": nan32(),
        "hr_max": nan32(),
        "hr_rmssd_proxy": nan32(),
    }


def _fill_motion_bins(
    out: dict[str, np.ndarray],
    n_epochs: int,
    mot_t: np.ndarray,
    x: np.ndarray,
    y: np.ndarray,
    z: np.ndarray,
    t0_sec: float,
) -> None:
    """Bins raw 3-axis accelerometer samples (g) into aligned 30 s epoch arrays."""
    if mot_t.size == 0:
        return
    idx = np.floor((mot_t - t0_sec) / EPOCH_SEC).astype(np.int64)
    mask = (idx >= 0) & (idx < n_epochs)
    if not mask.any():
        return

    idx = idx[mask]
    xf = x[mask].astype(np.float64, copy=False)
    yf = y[mask].astype(np.float64, copy=False)
    zf = z[mask].astype(np.float64, copy=False)
    finite = np.isfinite(xf) & np.isfinite(yf) & np.isfinite(zf)
    if not finite.all():
        idx, xf, yf, zf = idx[finite], xf[finite], yf[finite], zf[finite]
    if idx.size == 0:
        return

    order = np.argsort(idx, kind="mergesort")
    idx_s = idx[order]
    xs, ys, zs = xf[order], yf[order], zf[order]
    vm = np.sqrt(xs * xs + ys * ys + zs * zs)
    enmo = np.maximum(0.0, vm - 1.0)
    horiz = np.hypot(xs, ys)
    anglez = np.degrees(np.arctan2(zs, np.maximum(horiz, 1e-9)))

    uidx, starts, counts = np.unique(idx_s, return_index=True, return_counts=True)
    for j in range(len(uidx)):
        k = int(uidx[j])
        s = int(starts[j])
        e = s + int(counts[j])
        vm_sl = vm[s:e]
        en_sl = enmo[s:e]
        az_sl = anglez[s:e]
        out["n_mot"][k] = e - s
        out["enmo_mean"][k] = float(np.mean(en_sl))
        out["enmo_std"][k] = float(np.std(en_sl))
        out["enmo_p90"][k] = float(np.percentile(en_sl, 90))
        out["enmo_max"][k] = float(np.max(en_sl))
        out["vm_std"][k] = float(np.std(vm_sl))
        med_vm = float(np.median(vm_sl))
        out["mad_vm"][k] = float(np.median(np.abs(vm_sl - med_vm)))
        out["axis_std_sum"][k] = float(np.std(xs[s:e]) + np.std(ys[s:e]) + np.std(zs[s:e]))
        out["anglez_mean"][k] = float(np.mean(az_sl))
        out["anglez_std"][k] = float(np.std(az_sl))


def _fill_hr_bins(
    out: dict[str, np.ndarray],
    n_epochs: int,
    hr_t: np.ndarray,
    bpm: np.ndarray,
    t0_sec: float,
) -> None:
    """Bins wearable HR samples (filtered to 25..230 bpm) into aligned 30 s epoch arrays."""
    if hr_t.size == 0:
        return
    idx = np.floor((hr_t - t0_sec) / EPOCH_SEC).astype(np.int64)
    mask = (idx >= 0) & (idx < n_epochs) & np.isfinite(bpm) & (bpm >= 25.0) & (bpm <= 230.0)
    if not mask.any():
        return

    idx = idx[mask]
    vals = bpm[mask].astype(np.float64, copy=False)
    t_sub = hr_t[mask]
    # Sort chronologically within each epoch so diff proxy follows sample order.
    order = np.lexsort((t_sub, idx))
    idx_s = idx[order]
    vals_s = vals[order]

    uidx, starts, counts = np.unique(idx_s, return_index=True, return_counts=True)
    for j in range(len(uidx)):
        k = int(uidx[j])
        s = int(starts[j])
        e = s + int(counts[j])
        v = vals_s[s:e]
        out["n_hr"][k] = e - s
        out["hr_mean"][k] = float(np.mean(v))
        out["hr_std"][k] = float(np.std(v))
        out["hr_min"][k] = float(np.min(v))
        out["hr_max"][k] = float(np.max(v))
        if v.size >= 2:
            diffs = np.diff(v)
            out["hr_rmssd_proxy"][k] = float(np.sqrt(np.mean(diffs * diffs)))


def _stage_to_is_sleep(stage4: np.ndarray) -> np.ndarray:
    out = np.full(stage4.shape, -1, dtype=np.int8)
    out[stage4 == 0] = 0
    out[stage4 > 0] = 1
    return out


def _concat_records(records: list[dict[str, np.ndarray]]) -> dict[str, np.ndarray]:
    if not records:
        raise RuntimeError("No records produced during preprocessing")
    keys = list(records[0].keys())
    return {k: np.concatenate([r[k] for r in records]) for k in keys}


def _first_subdir(parent: Path) -> Path:
    return next(p for p in sorted(parent.iterdir()) if p.is_dir())


def _process_sleep_accel_subject(args: tuple[str, str]) -> dict[str, np.ndarray]:
    sa_root_str, sid = args
    sa_root = Path(sa_root_str)
    lbl_df = pd.read_csv(sa_root / "labels" / f"{sid}_labeled_sleep.txt", sep=r"\s+", header=None, names=["t", "lbl"])
    lbl_t = lbl_df["t"].to_numpy(dtype=np.float64)
    raw_lbl = lbl_df["lbl"].to_numpy(dtype=np.int32)
    t0 = float(lbl_t[0])
    n_epochs = int(lbl_df.shape[0])

    stage4 = np.array([SLEEP_ACCEL_STAGE_MAP.get(int(v), -1) for v in raw_lbl], dtype=np.int8)
    is_sleep = _stage_to_is_sleep(stage4)

    out = _empty_epoch_arrays(n_epochs)
    mot_df = pd.read_csv(
        sa_root / "motion" / f"{sid}_acceleration.txt",
        sep=r"\s+",
        header=None,
        names=["t", "x", "y", "z"],
        dtype=np.float64,
    )
    _fill_motion_bins(
        out,
        n_epochs,
        mot_df["t"].to_numpy(dtype=np.float64),
        mot_df["x"].to_numpy(dtype=np.float64),
        mot_df["y"].to_numpy(dtype=np.float64),
        mot_df["z"].to_numpy(dtype=np.float64),
        t0,
    )

    hr_df = pd.read_csv(
        sa_root / "heart_rate" / f"{sid}_heartrate.txt",
        header=None,
        names=["t", "bpm"],
        dtype=np.float64,
    )
    _fill_hr_bins(out, n_epochs, hr_df["t"].to_numpy(dtype=np.float64), hr_df["bpm"].to_numpy(dtype=np.float64), t0)

    subj_str = f"sa_{sid}"
    night_str = f"sa_{sid}_1"
    out.update(
        {
            "subject_id": np.full(n_epochs, subj_str),
            "night_id": np.full(n_epochs, night_str),
            "night_order": np.ones(n_epochs, dtype=np.int32),
            "epoch_idx": np.arange(n_epochs, dtype=np.int32),
            "t_rel_sec": (lbl_t - t0).astype(np.float64),
            "clock_hour": np.full(n_epochs, np.nan, dtype=np.float32),
            "stage4": stage4,
            "is_sleep": is_sleep,
            "activity_group": np.where(is_sleep == 1, ACT_SLEEP, -1).astype(np.int8),
        }
    )
    return out


def preprocess_sleep_accel(work_dir: Path, workers: int) -> tuple[dict[str, np.ndarray], dict]:
    sa_root = _first_subdir(work_dir / "sleep-accel")
    sids = sorted(f.name.split("_")[0] for f in (sa_root / "labels").glob("*_labeled_sleep.txt"))
    tasks = [(str(sa_root), sid) for sid in sids]

    records: list[dict[str, np.ndarray]] = []
    with ProcessPoolExecutor(max_workers=max(1, workers)) as pool:
        for rec in pool.map(_process_sleep_accel_subject, tasks):
            records.append(rec)

    data = _concat_records(records)
    summary = _summarize_dataset("sleep-accel", data)
    return data, summary


def _process_bidsleep_night(args: tuple[str, str, str, str]) -> dict[str, np.ndarray]:
    zip_path_str, prefix, subj, night_idx_str = args
    with zipfile.ZipFile(zip_path_str, "r") as zf:
        mat = scipy.io.loadmat(io.BytesIO(zf.read(f"{prefix}/labels.mat")))
        if "expert_label" in mat and mat["expert_label"].size > 0 and not np.all(mat["expert_label"] == 0):
            raw_lbl = mat["expert_label"].ravel().astype(np.int32)
        else:
            raw_lbl = mat["dreem_label"].ravel().astype(np.int32)

        rec_start_str = str(mat["recStart"].ravel()[0]).strip()
        rec_local = datetime.datetime.strptime(rec_start_str, "%Y-%m-%d %H:%M:%S").replace(tzinfo=EASTERN_TZ)
        t0_utc = rec_local.timestamp()
        n_epochs = int(raw_lbl.size)
        stage4 = np.array([BIDSLEEP_STAGE_MAP.get(int(v), -1) for v in raw_lbl], dtype=np.int8)
        is_sleep = _stage_to_is_sleep(stage4)

        out = _empty_epoch_arrays(n_epochs)
        mot_raw = zf.read(f"{prefix}/motion.csv")
        if mot_raw.strip():
            mot_df = pd.read_csv(io.BytesIO(mot_raw), usecols=["Timestamp", "x", "y", "z"], dtype=np.float64)
            _fill_motion_bins(
                out,
                n_epochs,
                mot_df["Timestamp"].to_numpy(dtype=np.float64),
                mot_df["x"].to_numpy(dtype=np.float64),
                mot_df["y"].to_numpy(dtype=np.float64),
                mot_df["z"].to_numpy(dtype=np.float64),
                t0_utc,
            )

        hr_raw = zf.read(f"{prefix}/hr.csv")
        if hr_raw.strip():
            hr_df = pd.read_csv(io.BytesIO(hr_raw), header=None, names=["t", "bpm"], dtype=np.float64)
            _fill_hr_bins(out, n_epochs, hr_df["t"].to_numpy(dtype=np.float64), hr_df["bpm"].to_numpy(dtype=np.float64), t0_utc)

    sec_of_day = rec_local.hour * 3600.0 + rec_local.minute * 60.0 + rec_local.second
    k_arr = np.arange(n_epochs, dtype=np.float64)
    clock_hour = (((sec_of_day + k_arr * EPOCH_SEC) / 3600.0) % 24.0).astype(np.float32)

    night_num = int(night_idx_str)
    subj_str = f"bs_{subj}"
    night_str = f"bs_{subj}_{night_num}"
    out.update(
        {
            "subject_id": np.full(n_epochs, subj_str),
            "night_id": np.full(n_epochs, night_str),
            "night_order": np.full(n_epochs, night_num, dtype=np.int32),
            "epoch_idx": np.arange(n_epochs, dtype=np.int32),
            "t_rel_sec": (k_arr * EPOCH_SEC).astype(np.float64),
            "clock_hour": clock_hour,
            "stage4": stage4,
            "is_sleep": is_sleep,
            "activity_group": np.where(is_sleep == 1, ACT_SLEEP, -1).astype(np.int8),
        }
    )
    return out


def preprocess_bidsleep(work_dir: Path, workers: int) -> tuple[dict[str, np.ndarray], dict]:
    zip_path = work_dir / "raw" / "bidsleep-dataset-1.0.1.zip"
    with zipfile.ZipFile(zip_path, "r") as zf:
        mats = sorted(n for n in zf.namelist() if n.endswith("/labels.mat"))

    tasks: list[tuple[str, str, str, str]] = []
    for m in mats:
        parts = m.split("/")
        # <root>/<Subject>/<Night>/labels.mat
        tasks.append((str(zip_path), m.rsplit("/", 1)[0], parts[-3], parts[-2]))

    # Sort deterministically by (subject, int(night)).
    tasks.sort(key=lambda t: (t[2], int(t[3])))

    records: list[dict[str, np.ndarray]] = []
    with ProcessPoolExecutor(max_workers=max(1, workers)) as pool:
        for idx, rec in enumerate(pool.map(_process_bidsleep_night, tasks), 1):
            records.append(rec)
            if idx % 50 == 0 or idx == len(tasks):
                print(f"[preprocess:bidsleep] {idx}/{len(tasks)} nights", flush=True)

    data = _concat_records(records)
    summary = _summarize_dataset("bidsleep", data)
    return data, summary


def _load_capture24_dictionary(zip_path: Path) -> dict[str, tuple[int, int]]:
    mapping: dict[str, tuple[int, int]] = {}
    with zipfile.ZipFile(zip_path, "r") as zf:
        raw = zf.read("capture24/annotation-label-dictionary.csv").decode("utf-8")
        for row in csv.DictReader(io.StringIO(raw)):
            ann = (row.get("annotation") or "").strip()
            if not ann:
                continue
            walm = (row.get("label:Walmsley2020") or "").strip()
            spec = (row.get("label:WillettsSpecific2018") or "").strip()
            if walm == "sleep":
                mapping[ann] = (1, ACT_SLEEP)
            elif spec == "sitting":
                mapping[ann] = (0, ACT_SITTING)
            elif walm == "sedentary":
                mapping[ann] = (0, ACT_OTHER_SEDENTARY)
            else:
                mapping[ann] = (0, ACT_ACTIVE)
    return mapping


def _process_capture24_subject(args: tuple[str, str, dict[str, tuple[int, int]]]) -> dict[str, np.ndarray]:
    zip_path_str, entry_name, ann_map = args
    pid = Path(entry_name).name.split(".")[0]

    # Stream 100 Hz gzip CSV into exact 30 s bins relative to t0.
    bin_stats: dict[int, list[np.ndarray | int]] = {}
    t0_sec: float | None = None

    with zipfile.ZipFile(zip_path_str, "r") as zf:
        with gzip.open(zf.open(entry_name), "rb") as gf:
            reader = pd.read_csv(
                gf,
                usecols=["time", "x", "y", "z", "annotation"],
                dtype={"x": np.float32, "y": np.float32, "z": np.float32, "annotation": object},
                chunksize=300_000,
            )
            for chunk in reader:
                dt = pd.to_datetime(chunk["time"], format="ISO8601", errors="coerce")
                valid_t = dt.notna().to_numpy()
                if not valid_t.any():
                    continue
                ts_sec = np.where(valid_t, dt.astype("datetime64[ns]").astype("int64").to_numpy(dtype=np.float64) / 1e9, np.nan)
                if t0_sec is None:
                    first_valid = int(np.flatnonzero(valid_t)[0])
                    t0_sec = float(ts_sec[first_valid])
                    t0_local_dt = dt.iloc[first_valid]
                    t0_sec_of_day = (
                        t0_local_dt.hour * 3600.0
                        + t0_local_dt.minute * 60.0
                        + t0_local_dt.second
                        + t0_local_dt.microsecond / 1e6
                    )

                idx = np.floor((ts_sec - t0_sec) / EPOCH_SEC).astype(np.int64)
                x = chunk["x"].to_numpy(dtype=np.float64)
                y = chunk["y"].to_numpy(dtype=np.float64)
                z = chunk["z"].to_numpy(dtype=np.float64)
                keep = valid_t & (idx >= 0) & np.isfinite(x) & np.isfinite(y) & np.isfinite(z)
                if not keep.any():
                    continue

                codes, uniques = pd.factorize(chunk["annotation"], use_na_sentinel=True)
                lut = np.full(len(uniques) + 1, -1, dtype=np.int8)
                for ui, raw_a in enumerate(uniques):
                    if isinstance(raw_a, str):
                        mapped = ann_map.get(raw_a.strip())
                        if mapped is not None:
                            lut[ui] = mapped[1]
                # Map sentinel -1 -> last slot (-1), non-negative codes -> lut[code].
                safe_codes = np.where(codes >= 0, codes, len(uniques))
                act_all = lut[safe_codes]

                idx_k = idx[keep]
                x_k, y_k, z_k, acs_k = x[keep], y[keep], z[keep], act_all[keep]

                order = np.argsort(idx_k, kind="mergesort")
                idx_s = idx_k[order]
                xs, ys, zs, acs = x_k[order], y_k[order], z_k[order], acs_k[order]
                uidx, starts, counts = np.unique(idx_s, return_index=True, return_counts=True)
                for j in range(len(uidx)):
                    k = int(uidx[j])
                    s = int(starts[j])
                    e = s + int(counts[j])
                    # Store raw slices per epoch; boundary splits between chunks merge if k recurs.
                    if k not in bin_stats:
                        bin_stats[k] = [xs[s:e].copy(), ys[s:e].copy(), zs[s:e].copy(), acs[s:e].copy()]
                    else:
                        prev = bin_stats[k]
                        prev[0] = np.concatenate([prev[0], xs[s:e]])
                        prev[1] = np.concatenate([prev[1], ys[s:e]])
                        prev[2] = np.concatenate([prev[2], zs[s:e]])
                        prev[3] = np.concatenate([prev[3], acs[s:e]])

    if not bin_stats or t0_sec is None:
        return _empty_epoch_arrays(0)

    n_epochs = max(bin_stats.keys()) + 1
    out = _empty_epoch_arrays(n_epochs)
    stage4 = np.full(n_epochs, -1, dtype=np.int8)
    is_sleep = np.full(n_epochs, -1, dtype=np.int8)
    act_grp = np.full(n_epochs, -1, dtype=np.int8)

    for k, (xs, ys, zs, acs) in bin_stats.items():
        vm = np.sqrt(xs * xs + ys * ys + zs * zs)
        enmo = np.maximum(0.0, vm - 1.0)
        horiz = np.hypot(xs, ys)
        anglez = np.degrees(np.arctan2(zs, np.maximum(horiz, 1e-9)))
        out["n_mot"][k] = xs.size
        out["enmo_mean"][k] = float(np.mean(enmo))
        out["enmo_std"][k] = float(np.std(enmo))
        out["enmo_p90"][k] = float(np.percentile(enmo, 90))
        out["enmo_max"][k] = float(np.max(enmo))
        out["vm_std"][k] = float(np.std(vm))
        med_vm = float(np.median(vm))
        out["mad_vm"][k] = float(np.median(np.abs(vm - med_vm)))
        out["axis_std_sum"][k] = float(np.std(xs) + np.std(ys) + np.std(zs))
        out["anglez_mean"][k] = float(np.mean(anglez))
        out["anglez_std"][k] = float(np.std(anglez))

        mapped_mask = acs >= 0
        if np.mean(mapped_mask) >= 0.50:
            vals, cnts = np.unique(acs[mapped_mask], return_counts=True)
            modal_act = int(vals[np.argmax(cnts)])
            act_grp[k] = modal_act
            is_sleep[k] = 1 if modal_act == ACT_SLEEP else 0
            stage4[k] = 1 if modal_act == ACT_SLEEP else 0

    k_arr = np.arange(n_epochs, dtype=np.float64)
    clock_hour = (((t0_sec_of_day + k_arr * EPOCH_SEC) / 3600.0) % 24.0).astype(np.float32)
    subj_str = f"c24_{pid}"
    out.update(
        {
            "subject_id": np.full(n_epochs, subj_str),
            "night_id": np.full(n_epochs, f"{subj_str}_1"),
            "night_order": np.ones(n_epochs, dtype=np.int32),
            "epoch_idx": np.arange(n_epochs, dtype=np.int32),
            "t_rel_sec": (k_arr * EPOCH_SEC).astype(np.float64),
            "clock_hour": clock_hour,
            "stage4": stage4,
            "is_sleep": is_sleep,
            "activity_group": act_grp,
        }
    )
    return out


def decode_geneactiv_hex_page(
    hex_payload: str,
    x_gain: float,
    x_off: float,
    y_gain: float,
    y_off: float,
    z_gain: float,
    z_off: float,
) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Unpacks one GENEActiv 12-bit hex page (300 packed 6-byte samples) into calibrated g units."""
    raw_bytes = np.frombuffer(bytes.fromhex(hex_payload.strip()), dtype=np.uint8)
    n_samples = raw_bytes.size // 6
    if n_samples == 0:
        empty = np.zeros(0, dtype=np.float64)
        return empty, empty, empty
    b = raw_bytes[: n_samples * 6].reshape(n_samples, 6).astype(np.int32)
    xu = (b[:, 0] << 4) | (b[:, 1] >> 4)
    yu = ((b[:, 1] & 0x0F) << 8) | b[:, 2]
    zu = (b[:, 3] << 4) | (b[:, 4] >> 4)
    xi = np.where(xu >= 2048, xu - 4096, xu)
    yi = np.where(yu >= 2048, yu - 4096, yu)
    zi = np.where(zu >= 2048, zu - 4096, zu)
    return (xi * 100.0 - x_off) / x_gain, (yi * 100.0 - y_off) / y_gain, (zi * 100.0 - z_off) / z_gain


def _parse_geneactiv_bin(bin_path: Path, t_min: float, t_max: float) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """Reads GENEActiv `.bin` calibration header & pages intersecting `[t_min, t_max]` (naive local seconds)."""
    calib: dict[str, float] = {}
    default_freq = 85.7
    t_list: list[np.ndarray] = []
    x_list: list[np.ndarray] = []
    y_list: list[np.ndarray] = []
    z_list: list[np.ndarray] = []

    with open(bin_path, "rb") as f:
        while True:
            pos = f.tell()
            line = f.readline()
            if not line:
                break
            s = line.decode("latin-1").strip()
            if s == "Recorded Data":
                f.seek(pos)
                break
            if ":" in s:
                k, v = s.split(":", 1)
                kl = k.strip().lower()
                if kl in ("x gain", "x offset", "y gain", "y offset", "z gain", "z offset"):
                    calib[kl] = float(v.strip())
                elif kl == "measurement frequency":
                    default_freq = float(v.strip().split()[0])

        xg, xo = calib["x gain"], calib["x offset"]
        yg, yo = calib["y gain"], calib["y offset"]
        zg, zo = calib["z gain"], calib["z offset"]

        while True:
            hdr = f.readline()
            if not hdr:
                break
            if hdr.decode("latin-1").strip() != "Recorded Data":
                continue
            page_time: float | None = None
            freq = default_freq
            payload = ""
            while True:
                ln = f.readline()
                if not ln:
                    break
                st = ln.decode("latin-1").strip()
                if st.startswith("Page Time:"):
                    ts_str = st.split(":", 1)[1].strip()
                    dt = datetime.datetime.strptime(ts_str, "%Y-%m-%d %H:%M:%S:%f")
                    page_time = dt.replace(tzinfo=datetime.timezone.utc).timestamp()
                elif st.startswith("Measurement Frequency:"):
                    freq = float(st.split(":", 1)[1].strip().split()[0])
                elif len(st) >= 60 and all(c in "0123456789abcdefABCDEF" for c in st[:12]):
                    payload = st
                    break
            if page_time is None or not payload:
                continue
            # Filter out daytime non-PSG pages with generous 60s pad.
            if page_time + 15.0 < t_min or page_time - 15.0 > t_max:
                continue
            px, py, pz = decode_geneactiv_hex_page(payload, xg, xo, yg, yo, zg, zo)
            if px.size == 0:
                continue
            pt = page_time + np.arange(px.size, dtype=np.float64) / freq
            t_list.append(pt)
            x_list.append(px)
            y_list.append(py)
            z_list.append(pz)

    if not t_list:
        empty = np.zeros(0, dtype=np.float64)
        return empty, empty, empty, empty
    return np.concatenate(t_list), np.concatenate(x_list), np.concatenate(y_list), np.concatenate(z_list)


def _process_newcastle_subject(args: tuple[str, str]) -> dict[str, np.ndarray]:
    nc_root_str, psg_name = args
    nc_root = Path(nc_root_str)
    psg_path = nc_root / "psg" / psg_name
    pid_str = psg_name.split("_")[0].replace("mecsleep", "")
    pid = int(pid_str)

    lines = psg_path.read_text(encoding="utf-8", errors="replace").splitlines()
    rec_date_str = next(l.split(":", 1)[1].strip() for l in lines[:15] if l.startswith("Recording Date:"))
    cur_date = datetime.datetime.strptime(rec_date_str, "%d/%m/%Y").date()

    raw_epochs: list[tuple[float, int]] = []
    prev_sec: float | None = None
    col_map: dict[str, int] | None = None
    for ln in lines:
        if ln.startswith("Sleep Stage\t"):
            cols = [c.strip() for c in ln.split("\t")]
            col_map = {c: i for i, c in enumerate(cols)}
            continue
        if col_map is None or not ln.strip():
            continue
        parts = ln.split("\t")
        idx_stage = col_map.get("Sleep Stage", 0)
        idx_time = col_map.get("Time [hh:mm:ss]", 2)
        idx_dur = col_map.get("Duration[s]", len(parts) - 1)
        if max(idx_stage, idx_time, idx_dur) >= len(parts):
            continue
        stg_code = NEWCASTLE_STAGE_MAP.get(parts[idx_stage].strip(), -1)
        hh, mm, ss = (int(v) for v in parts[idx_time].strip().split(":"))
        sec_of_day = hh * 3600 + mm * 60 + ss
        if prev_sec is not None and sec_of_day < prev_sec - 1800:
            cur_date = cur_date + datetime.timedelta(days=1)
        prev_sec = float(sec_of_day)
        dt_ep = datetime.datetime.combine(cur_date, datetime.time(hh, mm, ss), tzinfo=datetime.timezone.utc)
        dur_sec = max(30, int(round(float(parts[idx_dur].strip()))))
        n_rep = max(1, dur_sec // 30)
        base_ts = dt_ep.timestamp()
        for r in range(n_rep):
            raw_epochs.append((base_ts + r * 30.0, stg_code))

    if not raw_epochs:
        return _empty_epoch_arrays(0)

    ts_arr = np.array([e[0] for e in raw_epochs], dtype=np.float64)
    stage4 = np.array([e[1] for e in raw_epochs], dtype=np.int8)
    is_sleep = _stage_to_is_sleep(stage4)
    n_epochs = ts_arr.size
    t0 = float(ts_arr[0])

    # Prefer left wrist GENEActiv .bin, fallback right wrist if left missing.
    left_bins = sorted((nc_root / "acc").glob(f"MECSLEEP{pid:02d}_left wrist_*.bin"))
    right_bins = sorted((nc_root / "acc").glob(f"MECSLEEP{pid:02d}_right wrist_*.bin"))
    chosen_bin = (left_bins or right_bins)[0]

    mt, mx, my, mz = _parse_geneactiv_bin(chosen_bin, t0 - 30.0, float(ts_arr[-1]) + 60.0)
    out = _empty_epoch_arrays(n_epochs)
    _fill_motion_bins(out, n_epochs, mt, mx, my, mz, t0)

    clock_hour = ((ts_arr % 86400.0) / 3600.0).astype(np.float32)
    subj_str = f"nc_{pid:02d}"
    out.update(
        {
            "subject_id": np.full(n_epochs, subj_str),
            "night_id": np.full(n_epochs, f"{subj_str}_1"),
            "night_order": np.ones(n_epochs, dtype=np.int32),
            "epoch_idx": np.arange(n_epochs, dtype=np.int32),
            "t_rel_sec": (ts_arr - t0).astype(np.float64),
            "clock_hour": clock_hour,
            "stage4": stage4,
            "is_sleep": is_sleep,
            "activity_group": np.where(is_sleep == 1, ACT_SLEEP, -1).astype(np.int8),
        }
    )
    return out


def preprocess_newcastle(work_dir: Path, workers: int) -> tuple[dict[str, np.ndarray], dict]:
    nc_root = _first_subdir(work_dir / "newcastle")
    psg_files = sorted(f.name for f in (nc_root / "psg").glob("*.txt"))
    tasks = [(str(nc_root), name) for name in psg_files]
    records: list[dict[str, np.ndarray]] = []
    with ProcessPoolExecutor(max_workers=max(1, workers)) as pool:
        for idx, rec in enumerate(pool.map(_process_newcastle_subject, tasks), 1):
            if "stage4" in rec and rec["stage4"].size > 0:
                records.append(rec)
            if idx % 10 == 0 or idx == len(tasks):
                print(f"[preprocess:newcastle] {idx}/{len(tasks)} patients", flush=True)
    data = _concat_records(records)
    summary = _summarize_dataset("newcastle", data)
    return data, summary


def preprocess_capture24(work_dir: Path, workers: int) -> tuple[dict[str, np.ndarray], dict]:
    zip_path = work_dir / "raw" / "capture24.zip"
    ann_map = _load_capture24_dictionary(zip_path)
    with zipfile.ZipFile(zip_path, "r") as zf:
        entries = sorted(n for n in zf.namelist() if n.endswith(".csv.gz"))

    tasks = [(str(zip_path), e, ann_map) for e in entries]
    records: list[dict[str, np.ndarray]] = []
    with ProcessPoolExecutor(max_workers=max(1, workers)) as pool:
        for idx, rec in enumerate(pool.map(_process_capture24_subject, tasks), 1):
            if rec["n_mot"].size > 0:
                records.append(rec)
            if idx % 25 == 0 or idx == len(tasks):
                print(f"[preprocess:capture24] {idx}/{len(tasks)} subjects", flush=True)

    data = _concat_records(records)
    summary = _summarize_dataset("capture24", data)
    return data, summary


def _summarize_dataset(name: str, data: dict[str, np.ndarray]) -> dict:
    n = int(data["is_sleep"].size)
    valid_lbl = data["is_sleep"] >= 0
    return {
        "dataset": name,
        "subjects": int(np.unique(data["subject_id"]).size),
        "recordings": int(np.unique(data["night_id"]).size),
        "total_epochs": n,
        "valid_label_epochs": int(np.sum(valid_lbl)),
        "sleep_epochs": int(np.sum(data["is_sleep"] == 1)),
        "wake_epochs": int(np.sum(data["is_sleep"] == 0)),
        "mot_covered_frac": float(np.mean(data["n_mot"] > 0)) if n else 0.0,
        "hr_covered_frac": float(np.mean(data["n_hr"] > 0)) if n else 0.0,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Preprocess Sleep-Accel, bidsleep, and CAPTURE-24 into 30s epoch caches.")
    parser.add_argument("--work-dir", type=Path, required=True, help="External directory containing raw/extracted datasets.")
    parser.add_argument(
        "--datasets",
        nargs="+",
        default=["all"],
        help="Subset of: sleep-accel, bidsleep, capture24, or 'all'.",
    )
    parser.add_argument("--workers", type=int, default=6, help="Worker processes.")
    parser.add_argument("--force", action="store_true", help="Recompute even if processed .npz exists.")
    args = parser.parse_args(argv)

    work_dir = args.work_dir.resolve()
    if is_inside_git_repo(work_dir):
        raise SystemExit(f"Refusing to write processed caches inside git repository: {work_dir}")

    out_dir = work_dir / "processed"
    out_dir.mkdir(parents=True, exist_ok=True)
    summary_path = out_dir / "preprocess-summary.json"
    summary: dict[str, dict] = {}
    if summary_path.exists():
        try:
            summary = json.loads(summary_path.read_text(encoding="utf-8"))
        except Exception:
            summary = {}

    selected = ["sleep-accel", "bidsleep", "capture24", "newcastle"] if "all" in args.datasets else args.datasets
    dispatch = {
        "sleep-accel": ("sleep_accel_epochs.npz", preprocess_sleep_accel),
        "bidsleep": ("bidsleep_epochs.npz", preprocess_bidsleep),
        "capture24": ("capture24_epochs.npz", preprocess_capture24),
        "newcastle": ("newcastle_epochs.npz", preprocess_newcastle),
    }

    for key in selected:
        if key not in dispatch:
            raise SystemExit(f"Unknown dataset '{key}'. Valid: {list(dispatch)}")
        fname, fn = dispatch[key]
        out_path = out_dir / fname
        if out_path.exists() and not args.force and key in summary:
            print(f"[preprocess:{key}] cached -> {out_path}", flush=True)
            continue
        t0 = time.monotonic()
        print(f"[preprocess:{key}] starting...", flush=True)
        data, stats = fn(work_dir, args.workers)
        np.savez_compressed(out_path, **data)
        elapsed = time.monotonic() - t0
        stats["elapsed_sec"] = round(elapsed, 1)
        summary[key] = stats
        print(
            f"[preprocess:{key}] saved {out_path} in {elapsed:.1f}s: "
            f"{stats['subjects']} subj, {stats['recordings']} rec, {stats['total_epochs']} epochs "
            f"(mot={stats['mot_covered_frac']:.1%}, hr={stats['hr_covered_frac']:.1%})",
            flush=True,
        )

    summary_path.write_text(json.dumps(summary, indent=2, sort_keys=True), encoding="utf-8")
    print(f"Summary written -> {summary_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
