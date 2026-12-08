#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Track 2 sleep/wake GBDT training, cross-dataset transfer, Bland-Altman, and CAPTURE-24 evaluation."""

from __future__ import annotations

import argparse
import importlib.util
from pathlib import Path
import time

import numpy as np
from sklearn.ensemble import HistGradientBoostingClassifier

from datasets import is_inside_git_repo
from features import HR_FEATURES, MOTION_FEATURES, _group_recordings, augment_watch4_epochs, compute_features, count_sleep_bouts, hdcza_baseline_predict, postprocess_sleep_bouts
from metrics import assign_subject_folds, bland_altman, ebe_metrics, evaluate_release_gate, macro_sleep_summary
from preprocess import ACT_OTHER_SEDENTARY, ACT_SITTING


def _load_ecg_ml_utils():
    path = Path(__file__).resolve().parent.parent / "ecg-eval" / "ml_utils.py"
    spec = importlib.util.spec_from_file_location("ecg_ml_utils", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Could not load ml_utils.py at {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


ML_UTILS = _load_ecg_ml_utils()


def _subject_weights(subjects: np.ndarray, y: np.ndarray, cohorts: np.ndarray | None = None) -> np.ndarray:
    """Fold-local inverse-sqrt subject weighting capped per class (matches ecg-eval/ml_utils.py)."""
    base = ML_UTILS.sample_weights(y, subjects, n_classes=2, max_class_weight=4.0, patient_power=0.5, balance_classes=True)
    if cohorts is None:
        return base
    # Slightly rebalance cohort sizes so large free-living CAPTURE-24 doesn't drown PSG nights.
    w = base.copy()
    for cid in np.unique(cohorts):
        m = cohorts == cid
        mean_c = float(np.mean(w[m]))
        if mean_c > 0:
            w[m] /= mean_c
    return w / max(float(np.mean(w)), 1e-12)


def _concat_cached(work_dir: Path, names: list[str]) -> tuple[dict[str, np.ndarray], np.ndarray]:
    """Loads `.npz` epoch caches preserving contiguous night blocks and attaches dataset cohort IDs."""
    loaded = []
    cohort_parts = []
    for cid, name in enumerate(names):
        path = work_dir / "processed" / name
        with np.load(path, allow_pickle=False) as npz:
            d = {k: npz[k] for k in npz.files}
        loaded.append(d)
        cohort_parts.append(np.full(d["is_sleep"].size, cid, dtype=np.int32))
    keys = list(loaded[0].keys())
    merged = {k: np.concatenate([d[k] for d in loaded]) for k in keys}
    return merged, np.concatenate(cohort_parts)


def _select_threshold(y_true: np.ndarray, sleep_probs: np.ndarray, min_wake_spec: float = 0.55) -> float:
    """Selects classification threshold maximizing balanced accuracy subject to wake specificity floor."""
    best_thr = 0.5
    best_score = -1.0
    fallback_thr = 0.5
    fallback_score = -1.0
    for thr in np.linspace(0.25, 0.85, 25):
        pred = (sleep_probs >= thr).astype(np.int8)
        m = ebe_metrics(y_true, pred, labels=[0, 1], wake_label=0)
        bal_acc = 0.5 * (m["sleep_sensitivity"] + m["wake_specificity"])
        if bal_acc > fallback_score:
            fallback_score = bal_acc
            fallback_thr = float(thr)
        if m["wake_specificity"] >= min_wake_spec:
            score = 0.7 * m["kappa"] + 0.3 * bal_acc
            if score > best_score:
                best_score = score
                best_thr = float(thr)
    return best_thr if best_score >= 0.0 else fallback_thr


def _make_gbdt(max_iter: int = 200, max_leaf_nodes: int = 63, min_samples_leaf: int = 60, seed: int = 42) -> HistGradientBoostingClassifier:
    return HistGradientBoostingClassifier(
        learning_rate=0.06,
        max_iter=max_iter,
        max_leaf_nodes=max_leaf_nodes,
        min_samples_leaf=min_samples_leaf,
        l2_regularization=1.0,
        early_stopping=False,
        random_state=seed,
    )


def _nested_oof_gbdt(
    X: np.ndarray,
    y: np.ndarray,
    subjects: np.ndarray,
    valid_mask: np.ndarray,
    cohorts: np.ndarray | None = None,
    tune_mask: np.ndarray | None = None,
    min_wake_spec: float = 0.55,
    n_splits: int = 5,
    seed: int = 42,
    X_aug: np.ndarray | None = None,
) -> tuple[np.ndarray, np.ndarray, list[float], np.ndarray, np.ndarray]:
    """Strict nested subject-grouped CV: inner OOF fits calibration & threshold, evaluated strictly on outer folds."""
    valid_idx = np.flatnonzero(valid_mask)
    y_val = y[valid_idx]
    subj_val = subjects[valid_idx]
    cohorts_val = cohorts[valid_idx] if cohorts is not None else None
    strat_target = y_val if cohorts_val is None else (cohorts_val * 2 + y_val)
    outer_folds_val = assign_subject_folds(subj_val, strat_target, n_splits=n_splits, seed=seed)

    # Map each unique subject to its outer fold ID cleanly across all rows.
    subj_to_fold = {str(s): int(f) for s, f in zip(subj_val, outer_folds_val)}
    oof_probs = np.full(y.shape, np.nan, dtype=np.float64)
    oof_pred = np.zeros(y.shape, dtype=np.int8)
    oof_probs_aug = np.full(y.shape, np.nan, dtype=np.float64)
    oof_pred_aug = np.zeros(y.shape, dtype=np.int8)
    chosen_thrs: list[float] = []

    for k in range(n_splits):
        te_mask_all = np.array([subj_to_fold.get(str(s), -1) == k for s in subjects])
        tr_mask_val = valid_mask & (~te_mask_all)
        tr_idx = np.flatnonzero(tr_mask_val)
        X_tr, y_tr, s_tr = X[tr_idx], y[tr_idx], subjects[tr_idx]
        X_tr_aug = X_aug[tr_idx] if X_aug is not None else None
        c_tr = cohorts[tr_idx] if cohorts is not None else None
        sw_tr = _subject_weights(s_tr, y_tr, c_tr)

        # Inner 3-fold OOF for zero-leakage calibration & threshold selection.
        inner_strat = y_tr if c_tr is None else (c_tr * 2 + y_tr)
        inner_folds = assign_subject_folds(s_tr, inner_strat, n_splits=3, seed=seed + k)
        inner_logits = np.zeros((y_tr.size, 2), dtype=np.float64)
        inner_logits_aug = np.zeros((y_tr.size, 2), dtype=np.float64) if X_tr_aug is not None else None
        for ik in range(3):
            itr = inner_folds != ik
            ite = inner_folds == ik
            sw_in = _subject_weights(s_tr[itr], y_tr[itr], c_tr[itr] if c_tr is not None else None)
            if X_tr_aug is not None:
                X_in_fit = np.vstack([X_tr[itr], X_tr_aug[itr]])
                y_in_fit = np.concatenate([y_tr[itr], y_tr[itr]])
                sw_in_fit = np.concatenate([0.5 * sw_in, 0.5 * sw_in])
            else:
                X_in_fit, y_in_fit, sw_in_fit = X_tr[itr], y_tr[itr], sw_in
            m_in = _make_gbdt(max_iter=150, seed=seed + k * 10 + ik)
            m_in.fit(X_in_fit, y_in_fit, sample_weight=sw_in_fit)
            inner_logits[ite] = ML_UTILS.raw_logits(m_in, X_tr[ite])
            if X_tr_aug is not None and inner_logits_aug is not None:
                inner_logits_aug[ite] = ML_UTILS.raw_logits(m_in, X_tr_aug[ite])

        if inner_logits_aug is not None:
            cal_logits = np.vstack([inner_logits, inner_logits_aug])
            cal_y = np.concatenate([y_tr, y_tr])
            cal_sw = np.concatenate([0.5 * sw_tr, 0.5 * sw_tr])
            temp, bias = ML_UTILS.fit_logit_calibration(cal_logits, cal_y, sample_weight=cal_sw)
            inner_probs_d = ML_UTILS.calibrated_proba(inner_logits, temp, bias)[:, 1]
            inner_probs_a = ML_UTILS.calibrated_proba(inner_logits_aug, temp, bias)[:, 1]
            if tune_mask is not None:
                tm_tr = tune_mask[tr_idx]
                thr = _select_threshold(
                    np.concatenate([y_tr[tm_tr], y_tr[tm_tr]]),
                    np.concatenate([inner_probs_d[tm_tr], inner_probs_a[tm_tr]]),
                    min_wake_spec=min_wake_spec,
                )
            else:
                thr = _select_threshold(cal_y, np.concatenate([inner_probs_d, inner_probs_a]), min_wake_spec=min_wake_spec)
        else:
            temp, bias = ML_UTILS.fit_logit_calibration(inner_logits, y_tr, sample_weight=sw_tr)
            inner_probs = ML_UTILS.calibrated_proba(inner_logits, temp, bias)[:, 1]
            if tune_mask is not None:
                tm_tr = tune_mask[tr_idx]
                thr = _select_threshold(y_tr[tm_tr], inner_probs[tm_tr], min_wake_spec=min_wake_spec)
            else:
                thr = _select_threshold(y_tr, inner_probs, min_wake_spec=min_wake_spec)
        chosen_thrs.append(thr)

        model = _make_gbdt(max_iter=200, seed=seed + k)
        if X_tr_aug is not None:
            model.fit(
                np.vstack([X_tr, X_tr_aug]),
                np.concatenate([y_tr, y_tr]),
                sample_weight=np.concatenate([0.5 * sw_tr, 0.5 * sw_tr]),
            )
        else:
            model.fit(X_tr, y_tr, sample_weight=sw_tr)

        te_idx = np.flatnonzero(te_mask_all)
        te_logits = ML_UTILS.raw_logits(model, X[te_idx])
        te_p = ML_UTILS.calibrated_proba(te_logits, temp, bias)[:, 1]
        oof_probs[te_idx] = te_p
        oof_pred[te_idx] = (te_p >= thr).astype(np.int8)
        if X_aug is not None:
            te_logits_a = ML_UTILS.raw_logits(model, X_aug[te_idx])
            te_pa = ML_UTILS.calibrated_proba(te_logits_a, temp, bias)[:, 1]
            oof_probs_aug[te_idx] = te_pa
            oof_pred_aug[te_idx] = (te_pa >= thr).astype(np.int8)

    return oof_probs, oof_pred, chosen_thrs, oof_probs_aug, oof_pred_aug


def _apply_recording_bout_filter(data: dict[str, np.ndarray], probs: np.ndarray, threshold: float) -> np.ndarray:
    preds = np.zeros(probs.shape, dtype=np.int8)
    for _, _, sl in _group_recordings(data):
        p_sl = np.nan_to_num(probs[sl], nan=0.0)
        preds[sl] = postprocess_sleep_bouts(p_sl, threshold=threshold, smooth_win=5, min_bout_epochs=40, max_wake_gap_epochs=120)
    return preds


def _overnight_macro_eval(data: dict[str, np.ndarray], pred: np.ndarray, mask_nights: np.ndarray | None = None) -> dict[str, dict]:
    """Computes Bland-Altman agreement (TST, WASO, Efficiency TST/TIB, Maintenance Efficiency TST/SPT)."""
    refs: dict[str, list[float]] = {"tst_min": [], "waso_min": [], "efficiency_pct": [], "maintenance_efficiency_pct": []}
    ests: dict[str, list[float]] = {"tst_min": [], "waso_min": [], "efficiency_pct": [], "maintenance_efficiency_pct": []}

    for _, _, sl in _group_recordings(data):
        if mask_nights is not None and not mask_nights[sl].any():
            continue
        yt = data["is_sleep"][sl]
        yp = pred[sl]
        valid = yt >= 0
        if np.sum(valid) < 60:
            continue
        yt_v = yt[valid]
        yp_v = yp[valid]
        if np.sum(yt_v == 1) < 20:
            continue
        r_sum = macro_sleep_summary(yt_v, epoch_sec=30, wake_label=0)
        e_sum = macro_sleep_summary(yp_v, epoch_sec=30, wake_label=0)
        for key in refs:
            refs[key].append(r_sum[key])
            ests[key].append(e_sum[key])

    return {key: bland_altman(refs[key], ests[key]) for key in refs if len(refs[key]) >= 2}


def _capture24_eval(data: dict[str, np.ndarray], pred: np.ndarray) -> dict:
    """Computes CAPTURE-24 waking/sitting epoch FP rates and waking false-positive bout (>=20 min) stats."""
    is_sleep = data["is_sleep"]
    act = data["activity_group"]
    valid = is_sleep >= 0
    wake_m = valid & (is_sleep == 0)
    sit_m = valid & (act == ACT_SITTING)
    oth_sed_m = valid & (act == ACT_OTHER_SEDENTARY)

    ebe = ebe_metrics(is_sleep[valid], pred[valid], labels=[0, 1], wake_label=0)

    # Count >=20-min (40 epochs) predicted bouts wholly inside annotated waking epochs per subject.
    subj_false_bouts = 0
    subj_with_false_bout = 0
    total_wake_hours = 0.0
    n_subj = 0
    for _, _, sl in _group_recordings(data):
        ys = is_sleep[sl]
        yp = pred[sl]
        w_epochs = int(np.sum(ys == 0))
        if w_epochs == 0:
            continue
        n_subj += 1
        total_wake_hours += w_epochs * 30.0 / 3600.0
        wake_only_pred = (ys == 0) & (yp == 1)
        found_here = count_sleep_bouts(wake_only_pred, min_bout_epochs=40, max_wake_gap_epochs=10)
        subj_false_bouts += found_here
        if found_here > 0:
            subj_with_false_bout += 1

    return {
        "ebe": ebe,
        "wake_fp_rate": float(np.mean(pred[wake_m] == 1)) if wake_m.any() else float("nan"),
        "sitting_fp_rate": float(np.mean(pred[sit_m] == 1)) if sit_m.any() else float("nan"),
        "other_sedentary_fp_rate": float(np.mean(pred[oth_sed_m] == 1)) if oth_sed_m.any() else float("nan"),
        "sitting_epochs": int(np.sum(sit_m)),
        "wake_false_bouts_total": subj_false_bouts,
        "wake_false_bouts_per_24h_wake": float(subj_false_bouts / max(total_wake_hours / 24.0, 1e-6)),
        "subjects_with_false_bout_frac": float(subj_with_false_bout / max(n_subj, 1)),
    }


def _fit_and_export_model(
    X: np.ndarray,
    y: np.ndarray,
    subjects: np.ndarray,
    cohorts: np.ndarray | None,
    feat_names: list[str],
    valid_mask: np.ndarray,
    threshold: float,
    out_path: Path,
    info: dict,
    X_aug: np.ndarray | None = None,
) -> float:
    """Fits final GBDT on all valid data, calibrates logit bias/temp via 5-fold OOF, exports JSON, and verifies parity."""
    idx = np.flatnonzero(valid_mask)
    X_v, y_v, s_v = X[idx], y[idx], subjects[idx]
    X_a = X_aug[idx] if X_aug is not None else None
    c_v = cohorts[idx] if cohorts is not None else None
    sw = _subject_weights(s_v, y_v, c_v)

    strat = y_v if c_v is None else (c_v * 2 + y_v)
    folds = assign_subject_folds(s_v, strat, n_splits=5, seed=42)
    oof_logits = np.zeros((y_v.size, 2), dtype=np.float64)
    oof_logits_a = np.zeros((y_v.size, 2), dtype=np.float64) if X_a is not None else None
    for k in range(5):
        tr, te = folds != k, folds == k
        mf = _make_gbdt(max_iter=200, seed=42 + k)
        sw_f = _subject_weights(s_v[tr], y_v[tr], c_v[tr] if c_v is not None else None)
        if X_a is not None:
            mf.fit(np.vstack([X_v[tr], X_a[tr]]), np.concatenate([y_v[tr], y_v[tr]]), sample_weight=np.concatenate([0.5 * sw_f, 0.5 * sw_f]))
            oof_logits_a[te] = ML_UTILS.raw_logits(mf, X_a[te])
        else:
            mf.fit(X_v[tr], y_v[tr], sample_weight=sw_f)
        oof_logits[te] = ML_UTILS.raw_logits(mf, X_v[te])
    if oof_logits_a is not None:
        temp, bias = ML_UTILS.fit_logit_calibration(
            np.vstack([oof_logits, oof_logits_a]),
            np.concatenate([y_v, y_v]),
            sample_weight=np.concatenate([0.5 * sw, 0.5 * sw]),
        )
    else:
        temp, bias = ML_UTILS.fit_logit_calibration(oof_logits, y_v, sample_weight=sw)

    import json

    final_model = _make_gbdt(max_iter=200, seed=42)
    if X_a is not None:
        final_model.fit(np.vstack([X_v, X_a]), np.concatenate([y_v, y_v]), sample_weight=np.concatenate([0.5 * sw, 0.5 * sw]))
    else:
        final_model.fit(X_v, y_v, sample_weight=sw)
    info_str = json.dumps(info, separators=(",", ":")) if isinstance(info, dict) else str(info)
    exported = ML_UTILS.export_hist_model(
        final_model,
        features=feat_names,
        classes=["WAKE", "SLEEP"],
        thresholds={"sleep": round(threshold, 4)},
        info=info_str,
        temperature=temp,
        logit_bias=bias,
    )
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(exported, separators=(",", ":")), encoding="utf-8")

    # Verify JSON tree inference matches sklearn + calibration within 1e-5.
    probe = X_v[: min(4000, X_v.shape[0])]
    if X_a is not None:
        probe = np.vstack([probe, X_a[: min(2000, X_a.shape[0])]])
    sk_p = ML_UTILS.calibrated_proba(ML_UTILS.raw_logits(final_model, probe), temp, bias)[:, 1]
    js_p = ML_UTILS.predict_exported(exported, probe)[:, 1]
    max_diff = float(np.max(np.abs(sk_p - js_p)))
    if max_diff >= 1e-5:
        raise AssertionError(f"Exported JSON parity check failed for {out_path.name}: max_diff={max_diff}")
    return max_diff, final_model, temp, bias


def _fmt_ebe(m: dict) -> str:
    return (
        f"acc={m['accuracy']:.1%}, kappa={m['kappa']:.3f}, "
        f"sens={m['sleep_sensitivity']:.1%}, wake_spec={m['wake_specificity']:.1%}, F1={m['macro_f1']:.3f}"
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Train & evaluate Track 2 sleep/wake GBDT models.")
    parser.add_argument("--work-dir", type=Path, required=True, help="External directory containing processed/ caches.")
    parser.add_argument(
        "--out-report",
        type=Path,
        default=Path(__file__).resolve().parent / "results" / "sleep-wake-cv.md",
        help="Output markdown evaluation report path.",
    )
    args = parser.parse_args(argv)

    work_dir = args.work_dir.resolve()
    if is_inside_git_repo(work_dir):
        raise SystemExit(f"Refusing to read/write work_dir inside git repo: {work_dir}")

    t_start = time.monotonic()
    # 1. Load overnight PSG/EEG cohorts (Sleep-Accel = 0, bidsleep = 1).
    ov_data, ov_cohorts = _concat_cached(work_dir, ["sleep_accel_epochs.npz", "bidsleep_epochs.npz"])
    ov_valid = ov_data["is_sleep"] >= 0
    X_ov_mot_hr, feat_mot_hr = compute_features(ov_data, hr_norm_mode="night", include_hr=True)
    X_ov_mot_only, feat_mot_only = compute_features(ov_data, include_hr=False)
    X_ov_causal_hr, _ = compute_features(ov_data, hr_norm_mode="causal_prior", include_hr=True)
    ov_w4 = augment_watch4_epochs(ov_data, seed=101, include_hr=True)
    X_ov_mot_hr_w4, _ = compute_features(ov_w4, hr_norm_mode="night", include_hr=True)
    X_ov_mot_only_w4, _ = compute_features(ov_w4, include_hr=False)

    # 2. Load CAPTURE-24 (cohort = 2).
    with np.load(work_dir / "processed" / "capture24_epochs.npz", allow_pickle=False) as npz:
        c24_data = {k: npz[k] for k in npz.files}
    X_c24_mot, _ = compute_features(c24_data, include_hr=False)
    c24_w4 = augment_watch4_epochs(c24_data, seed=202, include_hr=False)
    X_c24_mot_w4, _ = compute_features(c24_w4, include_hr=False)

    # --- Benchmark 0: Classical HDCZA baseline ---
    hdcza_ov = hdcza_baseline_predict(ov_data)
    hdcza_c24 = hdcza_baseline_predict(c24_data)
    hdcza_ov_ebe = ebe_metrics(ov_data["is_sleep"][ov_valid], hdcza_ov[ov_valid], labels=[0, 1], wake_label=0)
    hdcza_ov_ba = _overnight_macro_eval(ov_data, hdcza_ov)
    hdcza_c24_eval = _capture24_eval(c24_data, hdcza_c24)

    # --- Benchmark 1: Overnight Motion+HR GBDT (5-fold subject-grouped nested CV) ---
    ov_probs, ov_pred_raw, ov_thrs, ov_probs_w4, _ = _nested_oof_gbdt(
        X_ov_mot_hr,
        ov_data["is_sleep"],
        ov_data["subject_id"],
        ov_valid,
        cohorts=ov_cohorts,
        min_wake_spec=0.58,
        X_aug=X_ov_mot_hr_w4,
    )
    mean_ov_thr = float(np.mean(ov_thrs))
    ov_pred_bout = _apply_recording_bout_filter(ov_data, ov_probs, mean_ov_thr)
    ov_pred_bout_w4 = _apply_recording_bout_filter(ov_data, ov_probs_w4, mean_ov_thr)
    ov_ebe_raw = ebe_metrics(ov_data["is_sleep"][ov_valid], ov_pred_raw[ov_valid], labels=[0, 1], wake_label=0)
    ov_ebe_bout = ebe_metrics(ov_data["is_sleep"][ov_valid], ov_pred_bout[ov_valid], labels=[0, 1], wake_label=0)
    ov_ebe_w4_bout = ebe_metrics(ov_data["is_sleep"][ov_valid], ov_pred_bout_w4[ov_valid], labels=[0, 1], wake_label=0)
    ov_sa_ebe = ebe_metrics(ov_data["is_sleep"][ov_valid & (ov_cohorts == 0)], ov_pred_bout[ov_valid & (ov_cohorts == 0)], labels=[0, 1], wake_label=0)
    ov_bs_ebe = ebe_metrics(ov_data["is_sleep"][ov_valid & (ov_cohorts == 1)], ov_pred_bout[ov_valid & (ov_cohorts == 1)], labels=[0, 1], wake_label=0)
    ov_ba = _overnight_macro_eval(ov_data, ov_pred_bout)

    # Causal prior-night HR normalization on bidsleep nights >= 2 (strictly using prior nights for HR stats).
    c_probs, c_pred_raw, c_thrs, _, _ = _nested_oof_gbdt(
        X_ov_causal_hr,
        ov_data["is_sleep"],
        ov_data["subject_id"],
        ov_valid,
        cohorts=ov_cohorts,
        min_wake_spec=0.58,
    )
    bs_n2_mask = ov_valid & (ov_cohorts == 1) & (ov_data["night_order"] >= 2)
    bs_n2_within = ebe_metrics(ov_data["is_sleep"][bs_n2_mask], ov_pred_raw[bs_n2_mask], labels=[0, 1], wake_label=0)
    bs_n2_causal = ebe_metrics(ov_data["is_sleep"][bs_n2_mask], c_pred_raw[bs_n2_mask], labels=[0, 1], wake_label=0)

    # Cross-dataset transfer: train bidsleep -> test Sleep-Accel, and vice versa.
    def _transfer(train_cid: int, test_cid: int) -> dict:
        tr_m = ov_valid & (ov_cohorts == train_cid)
        te_m = ov_valid & (ov_cohorts == test_cid)
        mod = _make_gbdt(max_iter=200, seed=42)
        mod.fit(X_ov_mot_hr[tr_m], ov_data["is_sleep"][tr_m], sample_weight=_subject_weights(ov_data["subject_id"][tr_m], ov_data["is_sleep"][tr_m]))
        p_te = mod.predict_proba(X_ov_mot_hr[te_m])[:, 1]
        return ebe_metrics(ov_data["is_sleep"][te_m], (p_te >= 0.5).astype(np.int8), labels=[0, 1], wake_label=0)

    xfer_bs_to_sa = _transfer(1, 0)
    xfer_sa_to_bs = _transfer(0, 1)

    # --- Benchmark 2: Overnight Motion-Only GBDT zero-shot on CAPTURE-24 ---
    m_only_ov = _make_gbdt(max_iter=200, seed=42)
    m_only_ov.fit(X_ov_mot_only[ov_valid], ov_data["is_sleep"][ov_valid], sample_weight=_subject_weights(ov_data["subject_id"][ov_valid], ov_data["is_sleep"][ov_valid], ov_cohorts[ov_valid]))
    c24_zeroshot_probs = m_only_ov.predict_proba(X_c24_mot)[:, 1]
    c24_zeroshot_pred = _apply_recording_bout_filter(c24_data, c24_zeroshot_probs, 0.5)
    c24_zeroshot_eval = _capture24_eval(c24_data, c24_zeroshot_pred)

    # --- Benchmark 3: Free-Living 24h Motion-Only GBDT (Sleep-Accel + bidsleep + CAPTURE-24, 229 subjects) ---
    fl_data, fl_cohorts = _concat_cached(work_dir, ["sleep_accel_epochs.npz", "bidsleep_epochs.npz", "capture24_epochs.npz"])
    X_fl_mot = np.concatenate([X_ov_mot_only, X_c24_mot], axis=0)
    X_fl_mot_w4 = np.concatenate([X_ov_mot_only_w4, X_c24_mot_w4], axis=0)
    fl_valid = fl_data["is_sleep"] >= 0
    fl_tune_psg = fl_cohorts < 2
    fl_probs, fl_pred_raw, fl_thrs, fl_probs_w4, _ = _nested_oof_gbdt(
        X_fl_mot,
        fl_data["is_sleep"],
        fl_data["subject_id"],
        fl_valid,
        cohorts=fl_cohorts,
        tune_mask=fl_tune_psg,
        min_wake_spec=0.58,
        X_aug=X_fl_mot_w4,
    )
    mean_fl_thr = float(np.mean(fl_thrs))
    fl_pred_bout = _apply_recording_bout_filter(fl_data, fl_probs, mean_fl_thr)
    fl_pred_bout_w4 = _apply_recording_bout_filter(fl_data, fl_probs_w4, mean_fl_thr)

    fl_ov_mask = fl_valid & (fl_cohorts < 2)
    fl_ov_ebe = ebe_metrics(fl_data["is_sleep"][fl_ov_mask], fl_pred_bout[fl_ov_mask], labels=[0, 1], wake_label=0)
    fl_ov_w4_ebe = ebe_metrics(fl_data["is_sleep"][fl_ov_mask], fl_pred_bout_w4[fl_ov_mask], labels=[0, 1], wake_label=0)
    fl_ov_ba = _overnight_macro_eval(fl_data, fl_pred_bout, mask_nights=(fl_cohorts < 2))

    # Extract CAPTURE-24 slice cleanly from fl_data (same ordering at end).
    c24_n = c24_data["is_sleep"].size
    fl_c24_pred = fl_pred_bout[-c24_n:]
    fl_c24_eval = _capture24_eval(c24_data, fl_c24_pred)
    fl_c24_w4_eval = _capture24_eval(c24_data, fl_pred_bout_w4[-c24_n:])

    # --- Candidate JSON Export & Parity Verification (external work_dir/models) ---
    models_dir = work_dir / "models"
    parity_ov, _, _, _ = _fit_and_export_model(
        X_ov_mot_hr,
        ov_data["is_sleep"],
        ov_data["subject_id"],
        ov_cohorts,
        feat_mot_hr,
        ov_valid,
        mean_ov_thr,
        models_dir / "overnight_motion_hr_gbdt.json",
        {"task": "overnight_sleep_wake_motion_hr", "cohorts": "sleep-accel+bidsleep", "watch4_aug": True},
        X_aug=X_ov_mot_hr_w4,
    )
    parity_fl, fl_final_model, fl_temp, fl_bias = _fit_and_export_model(
        X_fl_mot,
        fl_data["is_sleep"],
        fl_data["subject_id"],
        fl_cohorts,
        feat_mot_only,
        fl_valid,
        mean_fl_thr,
        models_dir / "freeliving_motion_gbdt.json",
        {"task": "freeliving_24h_sleep_wake_motion", "cohorts": "sleep-accel+bidsleep+capture24", "watch4_aug": True},
        X_aug=X_fl_mot_w4,
    )

    # --- Benchmark 4: Zero-Shot External Clinical Test on Newcastle (28 patients, GENEActiv, never trained on) ---
    nc_sections: list[str] = []
    nc_w4_row = ""
    nc_path = work_dir / "processed" / "newcastle_epochs.npz"
    if nc_path.exists():
        with np.load(nc_path, allow_pickle=False) as npz:
            nc_data = {k: npz[k] for k in npz.files}
        X_nc_mot, _ = compute_features(nc_data, include_hr=False)
        nc_w4 = augment_watch4_epochs(nc_data, seed=303, include_hr=False)
        X_nc_mot_w4, _ = compute_features(nc_w4, include_hr=False)
        nc_valid = nc_data["is_sleep"] >= 0
        nc_hdcza = hdcza_baseline_predict(nc_data)
        nc_hdcza_ebe = ebe_metrics(nc_data["is_sleep"][nc_valid], nc_hdcza[nc_valid], labels=[0, 1], wake_label=0)
        nc_hdcza_ba = _overnight_macro_eval(nc_data, nc_hdcza)

        nc_ov_p = m_only_ov.predict_proba(X_nc_mot)[:, 1]
        nc_ov_pred = _apply_recording_bout_filter(nc_data, nc_ov_p, 0.5)
        nc_ov_ebe = ebe_metrics(nc_data["is_sleep"][nc_valid], nc_ov_pred[nc_valid], labels=[0, 1], wake_label=0)

        nc_fl_p = ML_UTILS.calibrated_proba(ML_UTILS.raw_logits(fl_final_model, X_nc_mot), fl_temp, fl_bias)[:, 1]
        nc_fl_pred = _apply_recording_bout_filter(nc_data, nc_fl_p, mean_fl_thr)
        nc_fl_ebe = ebe_metrics(nc_data["is_sleep"][nc_valid], nc_fl_pred[nc_valid], labels=[0, 1], wake_label=0)
        nc_fl_ba = _overnight_macro_eval(nc_data, nc_fl_pred)

        nc_fl_p_w4 = ML_UTILS.calibrated_proba(ML_UTILS.raw_logits(fl_final_model, X_nc_mot_w4), fl_temp, fl_bias)[:, 1]
        nc_fl_pred_w4 = _apply_recording_bout_filter(nc_data, nc_fl_p_w4, mean_fl_thr)
        nc_fl_w4_ebe = ebe_metrics(nc_data["is_sleep"][nc_valid], nc_fl_pred_w4[nc_valid], labels=[0, 1], wake_label=0)
        nc_w4_row = (
            f"| Zero-shot Newcastle Free-Living GBDT (Watch4-sparse, 28 subj) | "
            f"{nc_fl_w4_ebe['accuracy']:.1%} | {nc_fl_w4_ebe['kappa']:.3f} | "
            f"{nc_fl_w4_ebe['sleep_sensitivity']:.1%} | {nc_fl_w4_ebe['wake_specificity']:.1%} | "
            f"{nc_fl_w4_ebe['macro_f1']:.3f} | n/a |\n"
        )

        def _nc_ba_line(label: str, d: dict) -> str:
            return (
                f"| {label} | {d['n']} | {d['bias']:+.2f} | {d['sd']:.2f} | "
                f"[{d['loa_lower']:+.1f}, {d['loa_upper']:+.1f}] | {d['mae']:.2f} | "
                f"{d['proportional_slope']:+.3f} (p={d['proportional_p']:.3g}) |"
            )

        nc_sections = [
            "## 4. Zero-Shot Clinical External Test on Newcastle (28 patients, GENEActiv 85.7 Hz)",
            "",
            "| Zero-Shot Model on Newcastle | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Threshold |",
            "|---|---:|---:|---:|---:|---:|---:|",
            f"| **HDCZA non-ML baseline** | {nc_hdcza_ebe['accuracy']:.1%} | {nc_hdcza_ebe['kappa']:.3f} | {nc_hdcza_ebe['sleep_sensitivity']:.1%} | {nc_hdcza_ebe['wake_specificity']:.1%} | {nc_hdcza_ebe['macro_f1']:.3f} | heuristic |",
            f"| **Overnight Motion-Only GBDT** (Apple Watch -> GENEActiv) | {nc_ov_ebe['accuracy']:.1%} | {nc_ov_ebe['kappa']:.3f} | {nc_ov_ebe['sleep_sensitivity']:.1%} | {nc_ov_ebe['wake_specificity']:.1%} | {nc_ov_ebe['macro_f1']:.3f} | 0.50 |",
            f"| **Free-Living Motion GBDT** (Apple Watch + CAPTURE-24 -> GENEActiv) | **{nc_fl_ebe['accuracy']:.1%}** | **{nc_fl_ebe['kappa']:.3f}** | {nc_fl_ebe['sleep_sensitivity']:.1%} | **{nc_fl_ebe['wake_specificity']:.1%}** | {nc_fl_ebe['macro_f1']:.3f} | {mean_fl_thr:.2f} |",
            "",
            "| Newcastle Bland-Altman (Free-Living Motion GBDT) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |",
            "|---|---:|---:|---:|---:|---:|---:|",
            _nc_ba_line("TST (min)", nc_fl_ba["tst_min"]),
            _nc_ba_line("WASO (min)", nc_fl_ba["waso_min"]),
            _nc_ba_line("Sleep Efficiency TST/TIB (%)", nc_fl_ba["efficiency_pct"]),
            _nc_ba_line("HDCZA TST (min)", nc_hdcza_ba["tst_min"]),
            "",
        ]

    gate_ov = evaluate_release_gate(sleep_wake_ebe=ov_ebe_bout)
    gate_fl = evaluate_release_gate(sleep_wake_ebe=fl_ov_ebe, capture24_fp_rate=fl_c24_eval["sitting_fp_rate"], capture24_max_fp_rate=0.05)
    elapsed = time.monotonic() - t_start

    # Write Markdown report
    def ba_row(label: str, d: dict) -> str:
        return (
            f"| {label} | {d['n']} | {d['bias']:+.2f} | {d['sd']:.2f} | "
            f"[{d['loa_lower']:+.1f}, {d['loa_upper']:+.1f}] | {d['mae']:.2f} | "
            f"{d['proportional_slope']:+.3f} (p={d['proportional_p']:.3g}) |"
        )

    report = "\n".join(
        [
            "# Track 2 Sleep/Wake Model Validation Report (Subject-Grouped CV)",
            "",
            f"- **Runtime:** {elapsed:.1f} s",
            f"- **Overnight cohorts:** `Sleep-Accel` (31 subj / 31 nights) + `bidsleep-dataset` (47 subj / 253 nights) = **78 subjects, 284 nights** ({int(np.sum(ov_valid)):,} labeled 30 s epochs)",
            f"- **Free-living cohort:** `CAPTURE-24` (**{int(np.unique(c24_data['subject_id']).size)} adults**, {int(np.sum(c24_data['is_sleep'] >= 0)):,} labeled 30 s epochs, {fl_c24_eval['sitting_epochs']:,} quiet-sitting epochs)",
            f"- **Candidate JSON export parity vs. sklearn:** overnight motion+HR max diff `{parity_ov:.2e}`, free-living motion max diff `{parity_fl:.2e}` (pass `< 1e-5`).",
            "",
            "## 1. Epoch-by-Epoch (EBE) Sleep/Wake Comparison",
            "",
            "| Model & Evaluation Scope | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Threshold |",
            "|---|---:|---:|---:|---:|---:|---:|",
            f"| **HDCZA non-ML baseline** (PSG/EEG pooled, 78 subj) | {hdcza_ov_ebe['accuracy']:.1%} | {hdcza_ov_ebe['kappa']:.3f} | {hdcza_ov_ebe['sleep_sensitivity']:.1%} | {hdcza_ov_ebe['wake_specificity']:.1%} | {hdcza_ov_ebe['macro_f1']:.3f} | heuristic |",
            f"| **Overnight Motion+HR GBDT** (raw nested OOF, 78 subj) | {ov_ebe_raw['accuracy']:.1%} | {ov_ebe_raw['kappa']:.3f} | {ov_ebe_raw['sleep_sensitivity']:.1%} | {ov_ebe_raw['wake_specificity']:.1%} | {ov_ebe_raw['macro_f1']:.3f} | {mean_ov_thr:.2f} |",
            f"| **Overnight Motion+HR GBDT** (+20m bout filter, 78 subj) | **{ov_ebe_bout['accuracy']:.1%}** | **{ov_ebe_bout['kappa']:.3f}** | {ov_ebe_bout['sleep_sensitivity']:.1%} | **{ov_ebe_bout['wake_specificity']:.1%}** | {ov_ebe_bout['macro_f1']:.3f} | {mean_ov_thr:.2f} |",
            f"| — `Sleep-Accel` subset (31 subj, PSG) | {ov_sa_ebe['accuracy']:.1%} | {ov_sa_ebe['kappa']:.3f} | {ov_sa_ebe['sleep_sensitivity']:.1%} | {ov_sa_ebe['wake_specificity']:.1%} | {ov_sa_ebe['macro_f1']:.3f} | {mean_ov_thr:.2f} |",
            f"| — `bidsleep` subset (47 subj / 253 nights, EEG) | {ov_bs_ebe['accuracy']:.1%} | {ov_bs_ebe['kappa']:.3f} | {ov_bs_ebe['sleep_sensitivity']:.1%} | {ov_bs_ebe['wake_specificity']:.1%} | {ov_bs_ebe['macro_f1']:.3f} | {mean_ov_thr:.2f} |",
            f"| **Free-Living Motion GBDT** (PSG/EEG OOF, 78 subj) | {fl_ov_ebe['accuracy']:.1%} | {fl_ov_ebe['kappa']:.3f} | {fl_ov_ebe['sleep_sensitivity']:.1%} | {fl_ov_ebe['wake_specificity']:.1%} | {fl_ov_ebe['macro_f1']:.3f} | {mean_fl_thr:.2f} |",
            f"| **Free-Living Motion GBDT** (`CAPTURE-24` OOF, 151 subj) | {fl_c24_eval['ebe']['accuracy']:.1%} | {fl_c24_eval['ebe']['kappa']:.3f} | {fl_c24_eval['ebe']['sleep_sensitivity']:.1%} | {fl_c24_eval['ebe']['wake_specificity']:.1%} | {fl_c24_eval['ebe']['macro_f1']:.3f} | {mean_fl_thr:.2f} |",
            "",
            "### Cross-dataset transfer & causal prior-night HR ablation",
            "",
            f"- Train `bidsleep` -> test `Sleep-Accel` (Motion+HR): {_fmt_ebe(xfer_bs_to_sa)}",
            f"- Train `Sleep-Accel` -> test `bidsleep` (Motion+HR): {_fmt_ebe(xfer_sa_to_bs)}",
            f"- `bidsleep` nights 2–7 within-night HR norm (raw OOF): {_fmt_ebe(bs_n2_within)}",
            f"- `bidsleep` nights 2–7 **strictly causal prior-night HR norm** (raw OOF): {_fmt_ebe(bs_n2_causal)}",
            "",
            "## 2. Overnight Bland-Altman Macro Agreement (de Zambotti et al. 2019, 2024)",
            "",
            "| Endpoint (Overnight Motion+HR GBDT) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |",
            "|---|---:|---:|---:|---:|---:|---:|",
            ba_row("TST (min)", ov_ba["tst_min"]),
            ba_row("WASO (min)", ov_ba["waso_min"]),
            ba_row("Sleep Efficiency TST/TIB (%)", ov_ba["efficiency_pct"]),
            ba_row("Sleep Maintenance TST/SPT (%)", ov_ba["maintenance_efficiency_pct"]),
            "",
            "Comparison vs. **HDCZA non-ML baseline** on same nights:",
            "",
            "| Endpoint (HDCZA non-ML) | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |",
            "|---|---:|---:|---:|---:|---:|---:|",
            ba_row("TST (min)", hdcza_ov_ba["tst_min"]),
            ba_row("WASO (min)", hdcza_ov_ba["waso_min"]),
            ba_row("Sleep Efficiency TST/TIB (%)", hdcza_ov_ba["efficiency_pct"]),
            "",
            "## 3. CAPTURE-24 Free-Living False-Positive Check (151 adults)",
            "",
            "| Model on CAPTURE-24 | Waking FP (epoch) | Quiet Sitting FP (epoch) | Other Sedentary FP | False >=20m Wake Bouts / 24h | Subjects w/ >=1 False Bout |",
            "|---|---:|---:|---:|---:|---:|",
            f"| HDCZA non-ML baseline | {hdcza_c24_eval['wake_fp_rate']:.2%} | {hdcza_c24_eval['sitting_fp_rate']:.2%} | {hdcza_c24_eval['other_sedentary_fp_rate']:.2%} | {hdcza_c24_eval['wake_false_bouts_per_24h_wake']:.2f} | {hdcza_c24_eval['subjects_with_false_bout_frac']:.1%} |",
            f"| Overnight Motion-Only GBDT (zero-shot) | {c24_zeroshot_eval['wake_fp_rate']:.2%} | {c24_zeroshot_eval['sitting_fp_rate']:.2%} | {c24_zeroshot_eval['other_sedentary_fp_rate']:.2%} | {c24_zeroshot_eval['wake_false_bouts_per_24h_wake']:.2f} | {c24_zeroshot_eval['subjects_with_false_bout_frac']:.1%} |",
            f"| **Free-Living Motion GBDT** (5-fold OOF) | **{fl_c24_eval['wake_fp_rate']:.2%}** | **{fl_c24_eval['sitting_fp_rate']:.2%}** | {fl_c24_eval['other_sedentary_fp_rate']:.2%} | **{fl_c24_eval['wake_false_bouts_per_24h_wake']:.2f}** | **{fl_c24_eval['subjects_with_false_bout_frac']:.1%}** |",
            "",
            *nc_sections,
            "## 5. Watch4-Sparse (~60% Blockwise Motion Dropout) Robustness",
            "",
            "| Model & Evaluation Scope (Watch4-sparse + 50% Z-flip) | Accuracy | Kappa | Sleep Sens | Wake Spec | Macro-F1 | Sitting FP |",
            "|---|---:|---:|---:|---:|---:|---:|",
            f"| Overnight Motion+HR GBDT (+20m bout filter, 78 subj) | {ov_ebe_w4_bout['accuracy']:.1%} | {ov_ebe_w4_bout['kappa']:.3f} | {ov_ebe_w4_bout['sleep_sensitivity']:.1%} | {ov_ebe_w4_bout['wake_specificity']:.1%} | {ov_ebe_w4_bout['macro_f1']:.3f} | n/a |",
            f"| Free-Living Motion GBDT (PSG/EEG OOF, 78 subj) | {fl_ov_w4_ebe['accuracy']:.1%} | {fl_ov_w4_ebe['kappa']:.3f} | {fl_ov_w4_ebe['sleep_sensitivity']:.1%} | {fl_ov_w4_ebe['wake_specificity']:.1%} | {fl_ov_w4_ebe['macro_f1']:.3f} | n/a |",
            f"| Free-Living Motion GBDT (`CAPTURE-24` OOF, 151 subj) | {fl_c24_w4_eval['ebe']['accuracy']:.1%} | {fl_c24_w4_eval['ebe']['kappa']:.3f} | {fl_c24_w4_eval['ebe']['sleep_sensitivity']:.1%} | {fl_c24_w4_eval['ebe']['wake_specificity']:.1%} | {fl_c24_w4_eval['ebe']['macro_f1']:.3f} | {fl_c24_w4_eval['sitting_fp_rate']:.2%} |",
            nc_w4_row.rstrip("\n"),
            "",
            f"- Watch4-sparse CAPTURE-24 false bouts / 24h wake: `{fl_c24_w4_eval['wake_false_bouts_per_24h_wake']:.2f}` (`{fl_c24_w4_eval['subjects_with_false_bout_frac']:.1%}` subjects).",
            "",
            "## 6. de Zambotti Release Gate Check",
            "",
            f"- **Overnight Motion+HR GBDT (`sleep_wake_accuracy >= 88%` & `wake_specificity > 50%`):** `{'PASS' if gate_ov['passed'] else 'FAIL'}` ({gate_ov['checks']})",
            f"- **Free-Living Motion GBDT (`PSG/EEG gate` & `CAPTURE-24 sitting FP <= 5%`):** `{'PASS' if gate_fl['passed'] else 'FAIL'}` ({gate_fl['checks']})",
            "",
        ]
    )

    args.out_report.parent.mkdir(parents=True, exist_ok=True)
    args.out_report.write_text(report, encoding="utf-8")
    print(report)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
