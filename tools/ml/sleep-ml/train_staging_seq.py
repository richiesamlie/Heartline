#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Track 2 4-class sleep staging (MS-TCN/BiGRU ensemble) training, nested CV, ablations & ONNX export."""

from __future__ import annotations

import argparse
import importlib.util
import json
import math
from pathlib import Path
import time

import numpy as np
from scipy.optimize import minimize, minimize_scalar
from sklearn.ensemble import HistGradientBoostingClassifier
from sklearn.metrics import confusion_matrix
import torch
import torch.nn.functional as F

from datasets import is_inside_git_repo
from export_sleep_onnx import export_staging_onnx
from features import augment_watch4_epochs
from metrics import assign_subject_folds, bland_altman, ebe_metrics, evaluate_release_gate, macro_sleep_summary
from staging_model import (
    BINARY_FLAG_FEATURES,
    STAGING_HR_FEATURES,
    STAGE_NAMES,
    SleepStageSeqNet,
    build_staging_sequences,
)


def _load_ecg_ml_utils():
    path = Path(__file__).resolve().parent.parent / "ecg-eval" / "ml_utils.py"
    spec = importlib.util.spec_from_file_location("ecg_ml_utils", path)
    if spec is None or spec.loader is None:
        raise RuntimeError(f"Could not load ml_utils.py at {path}")
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


ML_UTILS = _load_ecg_ml_utils()


def _load_overnight_data(work_dir: Path) -> tuple[dict[str, np.ndarray], np.ndarray]:
    parts = []
    cohorts = []
    for cid, fname in enumerate(("sleep_accel_epochs.npz", "bidsleep_epochs.npz")):
        with np.load(work_dir / "processed" / fname, allow_pickle=False) as npz:
            d = {k: npz[k] for k in npz.files}
        parts.append(d)
        cohorts.append(np.full(d["stage4"].size, cid, dtype=np.int32))
    keys = list(parts[0].keys())
    return {k: np.concatenate([d[k] for d in parts]) for k in keys}, np.concatenate(cohorts)


def _fit_scaler(seqs: list[dict]) -> tuple[np.ndarray, np.ndarray]:
    parts = [s["X"] for s in seqs]
    parts.extend(s["X_aug"][0] for s in seqs if "X_aug" in s and s["X_aug"])
    X_cat = np.concatenate(parts, axis=0).astype(np.float64)
    mean = np.mean(X_cat, axis=0)
    std = np.std(X_cat, axis=0)
    scale = np.where(std > 1e-6, std, 1.0)
    return mean.astype(np.float32), scale.astype(np.float32)


def _scale_seq(X: np.ndarray, mean: np.ndarray, scale: np.ndarray, clip_z: float = 8.0) -> np.ndarray:
    return np.clip((X - mean) / scale, -clip_z, clip_z).astype(np.float32)


def _subject_night_weights(seqs: list[dict]) -> dict[str, float]:
    counts: dict[str, int] = {}
    for s in seqs:
        counts[s["subject_id"]] = counts.get(s["subject_id"], 0) + 1
    return {sid: 1.0 / np.sqrt(float(cnt)) for sid, cnt in counts.items()}


def _tempered_class_weights(seqs: list[dict], power: float = 0.35, max_w: float = 3.0) -> np.ndarray:
    y_all = np.concatenate([s["stage4"] for s in seqs])
    valid = y_all >= 0
    cnts = np.bincount(y_all[valid], minlength=4).astype(np.float64)
    total = float(cnts.sum())
    w = (total / (4.0 * np.maximum(cnts, 1.0))) ** power
    w = np.minimum(w, max_w)
    w /= float(np.mean(w))
    return w.astype(np.float32)


def _predict_seqs_logits(
    net: SleepStageSeqNet,
    seqs: list[dict],
    mean: np.ndarray,
    scale: np.ndarray,
    device: torch.device,
    aug_idx: int | None = None,
) -> list[np.ndarray]:
    net.eval()
    logits_out: list[np.ndarray] = []
    with torch.no_grad():
        for s in seqs:
            x_np = s["X_aug"][aug_idx] if (aug_idx is not None and "X_aug" in s and s["X_aug"]) else s["X"]
            x_t = torch.from_numpy(_scale_seq(x_np, mean, scale)).unsqueeze(0).to(device)
            with torch.amp.autocast("cuda", enabled=device.type == "cuda"):
                lg = net(x_t)
            logits_out.append(lg.squeeze(0).float().cpu().numpy().astype(np.float64))
    return logits_out


def _augment_raw_seq(
    x_raw: np.ndarray,
    y_raw: np.ndarray,
    hr_col_idx: np.ndarray,
    rng: np.random.Generator,
) -> tuple[np.ndarray, np.ndarray]:
    """Applies training-only random edge crop and optical HR dropout span in raw feature space."""
    t_len = x_raw.shape[0]
    s_off = 0
    e_off = t_len
    if t_len > 300 and rng.random() < 0.5:
        left_trim = int(rng.integers(0, 33))
        right_trim = int(rng.integers(0, 33))
        if t_len - left_trim - right_trim >= 240:
            s_off = left_trim
            e_off = t_len - right_trim
    x_aug = x_raw[s_off:e_off].copy()
    y_aug = y_raw[s_off:e_off]

    n_sub = x_aug.shape[0]
    if hr_col_idx.size > 0 and n_sub > 60 and rng.random() < 0.25:
        dur = int(rng.integers(8, min(37, n_sub // 2 + 1)))
        t0 = int(rng.integers(0, n_sub - dur + 1))
        x_aug[t0 : t0 + dur, hr_col_idx] = 0.0

    return x_aug, y_aug


def _stage_val_batches(
    val_seqs: list[dict],
    mean: np.ndarray,
    scale: np.ndarray,
    in_features: int,
    device: torch.device,
    val_batch_size: int = 16,
    aug_idx: int | None = None,
) -> tuple[list[tuple[torch.Tensor, torch.Tensor, list[int], np.ndarray]], np.ndarray]:
    """Pre-stages length-sorted validation batches on [device] for fast batched early stopping."""
    sorted_vals = sorted(val_seqs, key=lambda s: s["X"].shape[0])
    batches: list[tuple[torch.Tensor, torch.Tensor, list[int], np.ndarray]] = []
    y_parts: list[np.ndarray] = []
    for start in range(0, len(sorted_vals), val_batch_size):
        chunk = sorted_vals[start : start + val_batch_size]
        lens = [int(s["X"].shape[0]) for s in chunk]
        t_max = max(lens)
        xv = torch.zeros((len(chunk), t_max, in_features), dtype=torch.float32)
        vm = torch.zeros((len(chunk), t_max, 1), dtype=torch.float32)
        for bi, s in enumerate(chunk):
            t_i = lens[bi]
            x_np = s["X_aug"][aug_idx] if (aug_idx is not None and "X_aug" in s and s["X_aug"]) else s["X"]
            xv[bi, :t_i] = torch.from_numpy(_scale_seq(x_np, mean, scale))
            vm[bi, :t_i, 0] = 1.0
            y_parts.append(s["stage4"])
        chunk_y = np.concatenate([s["stage4"] for s in chunk])
        batches.append((xv.to(device), vm.to(device), lens, chunk_y >= 0))
    y_sorted = np.concatenate(y_parts)
    return batches, y_sorted[y_sorted >= 0]


def _train_one_seq_model(
    tr_seqs: list[dict],
    val_seqs: list[dict],
    feat_names: list[str],
    device: torch.device,
    hidden: int = 64,
    refine_hidden: int = 32,
    epochs: int = 45,
    batch_size: int = 12,
    lr: float = 2e-3,
    seed: int = 42,
) -> tuple[SleepStageSeqNet, np.ndarray, np.ndarray, float]:
    torch.manual_seed(seed)
    np.random.seed(seed)
    rng = np.random.default_rng(seed)

    in_features = len(feat_names)
    mean, scale = _fit_scaler(tr_seqs)
    mean_t = torch.tensor(mean, dtype=torch.float32, device=device).view(1, 1, in_features)
    scale_t = torch.tensor(scale, dtype=torch.float32, device=device).view(1, 1, in_features)

    cont_mask_np = np.array([f not in BINARY_FLAG_FEATURES for f in feat_names], dtype=np.float32)
    cont_mask_t = torch.tensor(cont_mask_np, dtype=torch.float32, device=device).view(1, 1, in_features)
    hr_set = set(STAGING_HR_FEATURES)
    hr_col_idx = np.array([i for i, f in enumerate(feat_names) if f in hr_set], dtype=np.int64)

    cls_w = torch.tensor(_tempered_class_weights(tr_seqs), dtype=torch.float32, device=device)
    subj_w_map = _subject_night_weights(tr_seqs)

    raw_tr = [
        (
            s["X"].astype(np.float32, copy=False),
            [xa.astype(np.float32, copy=False) for xa in s.get("X_aug", ())],
            np.where(s["stage4"] >= 0, s["stage4"], -100).astype(np.int64),
            float(subj_w_map[s["subject_id"]]),
        )
        for s in tr_seqs
    ]

    net = SleepStageSeqNet(
        in_features=in_features,
        hidden=hidden,
        refine_hidden=refine_hidden,
        num_classes=4,
        dropout=0.25,
    ).to(device)
    opt = torch.optim.AdamW(net.parameters(), lr=lr, weight_decay=1.5e-2)

    warmup_epochs = 3

    def _lr_lambda(ep_idx: int) -> float:
        if ep_idx < warmup_epochs:
            return float(ep_idx + 1) / float(warmup_epochs)
        progress = float(ep_idx - warmup_epochs) / float(max(epochs - warmup_epochs, 1))
        return 0.05 + 0.95 * 0.5 * (1.0 + math.cos(math.pi * progress))

    sched = torch.optim.lr_scheduler.LambdaLR(opt, lr_lambda=_lr_lambda)
    use_amp = device.type == "cuda"
    scaler = torch.amp.GradScaler("cuda", enabled=use_amp)

    best_kappa = -1.0
    best_state = {k: v.detach().cpu().clone() for k, v in net.state_dict().items()}

    val_batches, y_val_valid = _stage_val_batches(val_seqs, mean, scale, in_features, device)
    has_val_aug = all("X_aug" in s and s["X_aug"] for s in val_seqs)
    val_batches_w4, _ = (
        _stage_val_batches(val_seqs, mean, scale, in_features, device, aug_idx=0) if has_val_aug else (None, None)
    )

    for ep in range(epochs):
        net.train()
        # Length-bucketed mini-batches avoid wasted padding compute in unpacked AMP training.
        noisy_lens = np.array([raw_tr[i][0].shape[0] + rng.normal(0.0, 20.0) for i in range(len(raw_tr))])
        order = np.argsort(noisy_lens)
        batches = [order[start : start + batch_size] for start in range(0, len(order), batch_size)]
        rng.shuffle(batches)

        for idxs in batches:
            aug_items = []
            for i in idxs:
                x_dense, x_aug_list, y_seq, sw_val = raw_tr[i]
                if x_aug_list and rng.random() < 0.5:
                    x_choice = x_aug_list[int(rng.integers(0, len(x_aug_list)))]
                else:
                    x_choice = x_dense
                x_a, y_a = _augment_raw_seq(x_choice, y_seq, hr_col_idx, rng)
                aug_items.append((x_a, y_a, sw_val))
            t_max = max(x_a.shape[0] for x_a, _, _ in aug_items)
            bsz = len(aug_items)

            xb_raw = torch.zeros((bsz, t_max, in_features), dtype=torch.float32)
            yb = torch.full((bsz, t_max), -100, dtype=torch.long)
            wb = torch.zeros((bsz, t_max), dtype=torch.float32)
            vmask = torch.zeros((bsz, t_max, 1), dtype=torch.float32)
            sw_seq = torch.zeros(bsz, dtype=torch.float32)

            for bi, (x_a, y_a, sw) in enumerate(aug_items):
                t_i = x_a.shape[0]
                xb_raw[bi, :t_i] = torch.from_numpy(x_a)
                y_t = torch.from_numpy(y_a)
                yb[bi, :t_i] = y_t
                wb[bi, :t_i] = (y_t >= 0).float() * sw
                vmask[bi, :t_i, 0] = 1.0
                sw_seq[bi] = sw

            xb_raw = xb_raw.to(device)
            yb = yb.to(device)
            wb = wb.to(device)
            vmask = vmask.to(device)
            sw_seq = sw_seq.to(device)

            # Scale on GPU and apply mild noise / channel scale / channel dropout on continuous channels only.
            xb = torch.clamp((xb_raw - mean_t) / scale_t, -8.0, 8.0)
            ch_scale = torch.empty((bsz, 1, in_features), device=device).uniform_(0.94, 1.06)
            ch_drop = (torch.rand((bsz, 1, in_features), device=device) >= 0.04).float()
            noise = torch.randn_like(xb) * 0.04
            xb = torch.where(cont_mask_t > 0.5, (xb * ch_scale + noise) * ch_drop, xb) * vmask

            opt.zero_grad(set_to_none=True)
            with torch.amp.autocast("cuda", enabled=use_amp):
                logits2, logits1 = net(xb, valid_mask=vmask, return_aux=True)

                l2_f = logits2.float()
                l1_f = logits1.float()
                flat_y = yb.reshape(-1)
                flat_w = wb.reshape(-1)
                denom = torch.clamp(flat_w.sum(), min=1.0)

                ce2 = F.cross_entropy(l2_f.reshape(-1, 4), flat_y, weight=cls_w, ignore_index=-100, label_smoothing=0.02, reduction="none")
                ce1 = F.cross_entropy(l1_f.reshape(-1, 4), flat_y, weight=cls_w, ignore_index=-100, label_smoothing=0.02, reduction="none")
                loss_ce2 = (ce2 * flat_w).sum() / denom
                loss_ce1 = (ce1 * flat_w).sum() / denom

                # AMP-safe binary Sleep/Wake log-prob cross entropy (upweights Wake=0 by 2.0).
                log_z_all = torch.logsumexp(l2_f, dim=-1)
                log_p_wake = l2_f[..., 0] - log_z_all
                log_p_sleep = torch.logsumexp(l2_f[..., 1:], dim=-1) - log_z_all
                valid_y = (yb >= 0).float()
                is_sleep_y = (yb > 0).float()
                wake_bal = torch.where(yb == 0, 2.0, 1.0) * wb
                bce_raw = -(is_sleep_y * log_p_sleep + (1.0 - is_sleep_y) * log_p_wake) * valid_y
                loss_bin = (bce_raw * wake_bal).sum() / torch.clamp((wake_bal * valid_y).sum(), min=1.0)

                # Truncated temporal smoothness penalty on adjacent log-softmax probabilities (MS-TCN T-MSE).
                log_p2 = F.log_softmax(l2_f, dim=-1)
                tmse_diff = torch.clamp((log_p2[:, 1:] - log_p2[:, :-1]) ** 2, max=16.0).mean(dim=-1)
                pair_w = (vmask[:, 1:, 0] * vmask[:, :-1, 0]) * sw_seq[:, None]
                loss_tmse = (tmse_diff * pair_w).sum() / torch.clamp(pair_w.sum(), min=1.0)

                loss = loss_ce2 + 0.30 * loss_ce1 + 0.25 * loss_bin + 0.15 * loss_tmse

            scaler.scale(loss).backward()
            scaler.unscale_(opt)
            torch.nn.utils.clip_grad_norm_(net.parameters(), 1.0)
            scaler.step(opt)
            scaler.update()

        sched.step()
        if ep >= 8 or ep == epochs - 1:
            net.eval()
            pred_chunks: list[np.ndarray] = []
            with torch.no_grad():
                for xv, vm, lens, v_chunk_mask in val_batches:
                    with torch.amp.autocast("cuda", enabled=use_amp):
                        lg = net(xv, valid_mask=vm)
                    yp_batch = torch.argmax(lg, dim=-1).cpu().numpy()
                    chunk_preds = np.concatenate([yp_batch[bi, :t_i] for bi, t_i in enumerate(lens)])
                    pred_chunks.append(chunk_preds[v_chunk_mask])
            val_pred_valid = np.concatenate(pred_chunks)
            val_kappa, _ = _fast_4class_stats(y_val_valid, val_pred_valid)
            if val_batches_w4 is not None:
                pred_chunks_w4: list[np.ndarray] = []
                with torch.no_grad():
                    for xv, vm, lens, v_chunk_mask in val_batches_w4:
                        with torch.amp.autocast("cuda", enabled=use_amp):
                            lg = net(xv, valid_mask=vm)
                        yp_batch = torch.argmax(lg, dim=-1).cpu().numpy()
                        chunk_preds = np.concatenate([yp_batch[bi, :t_i] for bi, t_i in enumerate(lens)])
                        pred_chunks_w4.append(chunk_preds[v_chunk_mask])
                val_kappa_w4, _ = _fast_4class_stats(y_val_valid, np.concatenate(pred_chunks_w4))
                sel_kappa = 0.5 * val_kappa + 0.5 * val_kappa_w4
            else:
                sel_kappa = val_kappa
            if sel_kappa > best_kappa:
                best_kappa = sel_kappa
                best_state = {k: v.detach().cpu().clone() for k, v in net.state_dict().items()}

    net.load_state_dict(best_state)
    net.to(device)
    return net, mean, scale, float(best_kappa)


def _fast_4class_stats(y_true: np.ndarray, y_pred: np.ndarray) -> tuple[float, float]:
    """Pure-NumPy 4-class Cohen's kappa and macro-F1 over integer arrays in {0..3}."""
    cm = np.bincount(y_true * 4 + y_pred, minlength=16).reshape(4, 4).astype(np.float64)
    n = float(cm.sum())
    if n <= 0.0:
        return 0.0, 0.0
    tp = np.diag(cm)
    row = cm.sum(axis=1)
    col = cm.sum(axis=0)
    po = float(tp.sum()) / n
    pe = float(np.dot(row, col)) / (n * n)
    kappa = (po - pe) / (1.0 - pe) if (1.0 - pe) > 1e-12 else 0.0
    denom_f1 = 2.0 * tp + (row - tp) + (col - tp)
    f1 = np.where(denom_f1 > 0.0, (2.0 * tp) / np.maximum(denom_f1, 1e-12), 0.0)
    return float(kappa), float(np.mean(f1))


def _fit_oof_calibration_and_bias(oof_logits: np.ndarray, y_true: np.ndarray) -> tuple[float, np.ndarray]:
    """Fits scalar NLL temperature then OOF-safe 4-class logit bias balancing kappa and Wake specificity."""
    valid = y_true >= 0
    z = oof_logits[valid].astype(np.float64)
    y = y_true[valid].astype(np.int64)
    n = z.shape[0]
    row_idx = np.arange(n)

    def nll_temp(log_t: float) -> float:
        t = math.exp(log_t)
        s = z / t
        s = s - s.max(axis=1, keepdims=True)
        log_z = np.log(np.exp(s).sum(axis=1))
        return float(np.mean(log_z - s[row_idx, y])) + 1e-4 * (log_t * log_t)

    res_t = minimize_scalar(nll_temp, bounds=(-2.0, 2.0), method="bounded")
    temp = float(math.exp(float(res_t.x)))

    z_t = z / temp
    y_is_wake = y == 0
    n_wake = max(int(np.sum(y_is_wake)), 1)

    def obj_bias(b3: np.ndarray) -> float:
        b = np.array([0.0, float(b3[0]), float(b3[1]), float(b3[2])], dtype=np.float64)
        sb = z_t + b
        yp = np.argmax(sb, axis=1)
        kappa, macro_f1 = _fast_4class_stats(y, yp)

        # Marginalized binary Wake probability > 0.5: exp(sb0) > exp(sb1)+exp(sb2)+exp(sb3)
        mx = np.max(sb, axis=1)
        ex = np.exp(sb - mx[:, None])
        wake_bin = ex[:, 0] >= (ex[:, 1] + ex[:, 2] + ex[:, 3])
        wake_spec_bin = float(np.sum(wake_bin & y_is_wake)) / float(n_wake)

        penalty = 2.0 * max(0.0, 0.56 - wake_spec_bin)
        reg = 0.005 * float(np.sum(b3 * b3))
        score = kappa + 0.05 * macro_f1 - penalty - reg
        return -score

    best_res = None
    for init in (np.array([0.0, 0.0, 0.0]), np.array([-0.3, -0.1, -0.1])):
        res = minimize(
            obj_bias,
            init,
            method="Powell",
            bounds=[(-1.5, 1.5), (-1.5, 1.5), (-1.5, 1.5)],
            options={"maxiter": 400, "ftol": 1e-4},
        )
        if best_res is None or res.fun < best_res.fun:
            best_res = res

    assert best_res is not None
    # Remember logit_bias is added BEFORE dividing by temperature in calibrated_proba / ONNX wrapper.
    b_scaled = np.array([0.0, float(best_res.x[0]), float(best_res.x[1]), float(best_res.x[2])], dtype=np.float64)
    logit_bias = (b_scaled * temp).astype(np.float32)
    return temp, logit_bias


def _estimate_log_transition_matrix(seqs: list[dict]) -> np.ndarray:
    """Computes row-normalized empirical 4x4 log-transition matrix from ground-truth stage pairs."""
    cnt = np.ones((4, 4), dtype=np.float64)
    for s in seqs:
        y = s["stage4"]
        v = (y[:-1] >= 0) & (y[1:] >= 0)
        if v.any():
            pairs = y[:-1][v] * 4 + y[1:][v]
            cnt += np.bincount(pairs, minlength=16).reshape(4, 4)
    trans = cnt / cnt.sum(axis=1, keepdims=True)
    return np.log(trans)


def _viterbi_decode(probs: np.ndarray, log_trans: np.ndarray, alpha: float) -> np.ndarray:
    """Exact 4-state Viterbi decoding combining calibrated log-probs and transition prior."""
    if alpha <= 0.0 or probs.shape[0] <= 1:
        return np.argmax(probs, axis=1).astype(np.int64)
    emit = np.log(np.clip(probs, 1e-8, 1.0))
    scaled_t = alpha * log_trans
    n = emit.shape[0]
    back = np.empty((n, 4), dtype=np.int64)
    dp = emit[0].copy()
    for t in range(1, n):
        scores = dp[:, None] + scaled_t
        best_prev = np.argmax(scores, axis=0)
        back[t] = best_prev
        dp = emit[t] + scores[best_prev, np.arange(4)]
    path = np.empty(n, dtype=np.int64)
    path[-1] = int(np.argmax(dp))
    for t in range(n - 1, 0, -1):
        path[t - 1] = back[t, path[t]]
    return path


def _fit_and_apply_viterbi(
    tr_seqs: list[dict],
    inner_probs_list: list[np.ndarray],
    te_probs_list: list[np.ndarray],
) -> tuple[list[np.ndarray], float]:
    """Tunes Markov transition weight strictly on inner-OOF and decodes [te_probs_list]."""
    log_t = _estimate_log_transition_matrix(tr_seqs)
    y_in = np.concatenate([s["stage4"] for s in tr_seqs])
    v_in = y_in >= 0
    best_alpha = 0.0
    best_kappa = -1.0
    for alpha in (0.0, 0.25, 0.5, 0.75, 1.0, 1.5):
        dec = np.concatenate([_viterbi_decode(p, log_t, alpha) for p in inner_probs_list])
        kap, _ = _fast_4class_stats(y_in[v_in], dec[v_in])
        if kap > best_kappa:
            best_kappa = kap
            best_alpha = alpha
    te_vit = [_viterbi_decode(p, log_t, best_alpha) for p in te_probs_list]
    return te_vit, float(best_alpha)


def _fit_inner_ensemble_and_calibrate(
    tr_seqs: list[dict],
    eval_seqs: list[dict] | None,
    feat_names: list[str],
    device: torch.device,
    n_inner: int = 4,
    epochs: int = 45,
    seed: int = 42,
) -> dict:
    """
    Trains an `n_inner`-member subject-grouped inner ensemble on `tr_seqs`, fits leak-free OOF
    temperature + Wake-aware bias on `tr_seqs`, and optionally evaluates `eval_seqs`.
    """
    subjs = np.array([s["subject_id"] for s in tr_seqs])
    cohorts = np.array([s["cohort_id"] for s in tr_seqs], dtype=int)
    n_folds = min(n_inner, int(np.unique(subjs).size))
    inner_folds = assign_subject_folds(subjs, cohorts, n_splits=n_folds, seed=seed)

    has_tr_aug = all("X_aug" in s and s["X_aug"] for s in tr_seqs)
    has_ev_aug = eval_seqs is not None and all("X_aug" in s and s["X_aug"] for s in eval_seqs)

    nets: list[SleepStageSeqNet] = []
    means: list[np.ndarray] = []
    scales: list[np.ndarray] = []
    val_kappas: list[float] = []
    inner_oof_logits: list[np.ndarray | None] = [None] * len(tr_seqs)
    inner_oof_logits_w4: list[np.ndarray | None] | None = [None] * len(tr_seqs) if has_tr_aug else None
    eval_logits_sum: list[np.ndarray] | None = (
        [np.zeros((s["X"].shape[0], 4), dtype=np.float64) for s in eval_seqs] if eval_seqs is not None else None
    )
    eval_logits_w4_sum: list[np.ndarray] | None = (
        [np.zeros((s["X"].shape[0], 4), dtype=np.float64) for s in eval_seqs] if (eval_seqs is not None and has_ev_aug) else None
    )

    for j in range(n_folds):
        tr_sub = [tr_seqs[i] for i in range(len(tr_seqs)) if inner_folds[i] != j]
        va_idx = [i for i in range(len(tr_seqs)) if inner_folds[i] == j]
        va_sub = [tr_seqs[i] for i in va_idx]

        net, mean, scale, val_k = _train_one_seq_model(
            tr_sub,
            va_sub,
            feat_names=feat_names,
            device=device,
            epochs=epochs,
            seed=seed + j * 7,
        )
        nets.append(net)
        means.append(mean)
        scales.append(scale)
        val_kappas.append(val_k)

        va_lgs = _predict_seqs_logits(net, va_sub, mean, scale, device)
        for i_seq, lg in zip(va_idx, va_lgs):
            inner_oof_logits[i_seq] = lg
        if has_tr_aug and inner_oof_logits_w4 is not None:
            va_lgs_w4 = _predict_seqs_logits(net, va_sub, mean, scale, device, aug_idx=0)
            for i_seq, lg in zip(va_idx, va_lgs_w4):
                inner_oof_logits_w4[i_seq] = lg

        if eval_seqs is not None and eval_logits_sum is not None:
            ev_lgs = _predict_seqs_logits(net, eval_seqs, mean, scale, device)
            for idx_e, lg in enumerate(ev_lgs):
                eval_logits_sum[idx_e] += lg / float(n_folds)
            if has_ev_aug and eval_logits_w4_sum is not None:
                ev_lgs_w4 = _predict_seqs_logits(net, eval_seqs, mean, scale, device, aug_idx=0)
                for idx_e, lg in enumerate(ev_lgs_w4):
                    eval_logits_w4_sum[idx_e] += lg / float(n_folds)

    inner_oof_cat = np.concatenate(inner_oof_logits, axis=0)  # type: ignore[arg-type]
    y_tr_cat = np.concatenate([s["stage4"] for s in tr_seqs], axis=0)
    if has_tr_aug and inner_oof_logits_w4 is not None:
        inner_oof_w4_cat = np.concatenate(inner_oof_logits_w4, axis=0)  # type: ignore[arg-type]
        temp, logit_bias = _fit_oof_calibration_and_bias(
            np.vstack([inner_oof_cat, inner_oof_w4_cat]),
            np.concatenate([y_tr_cat, y_tr_cat]),
        )
    else:
        temp, logit_bias = _fit_oof_calibration_and_bias(inner_oof_cat, y_tr_cat)
    inner_probs_list = [ML_UTILS.calibrated_proba(lg, temp, logit_bias) for lg in inner_oof_logits]  # type: ignore[arg-type]

    eval_probs_list: list[np.ndarray] | None = None
    eval_preds_list: list[np.ndarray] | None = None
    eval_viterbi_list: list[np.ndarray] | None = None
    eval_probs_w4_list: list[np.ndarray] | None = None
    eval_preds_w4_list: list[np.ndarray] | None = None
    viterbi_alpha = 0.0
    if eval_logits_sum is not None:
        eval_probs_list = [ML_UTILS.calibrated_proba(lg, temp, logit_bias) for lg in eval_logits_sum]
        eval_preds_list = [np.argmax(pr, axis=1).astype(np.int64) for pr in eval_probs_list]
        eval_viterbi_list, viterbi_alpha = _fit_and_apply_viterbi(tr_seqs, inner_probs_list, eval_probs_list)
        if eval_logits_w4_sum is not None:
            eval_probs_w4_list = [ML_UTILS.calibrated_proba(lg, temp, logit_bias) for lg in eval_logits_w4_sum]
            eval_preds_w4_list = [np.argmax(pr, axis=1).astype(np.int64) for pr in eval_probs_w4_list]

    return {
        "nets": nets,
        "means": means,
        "scales": scales,
        "temperature": temp,
        "logit_bias": logit_bias,
        "mean_val_kappa": float(np.mean(val_kappas)),
        "inner_probs_list": inner_probs_list,
        "eval_probs_list": eval_probs_list,
        "eval_preds_list": eval_preds_list,
        "eval_viterbi_list": eval_viterbi_list,
        "eval_probs_w4_list": eval_probs_w4_list,
        "eval_preds_w4_list": eval_preds_w4_list,
        "viterbi_alpha": viterbi_alpha,
    }


def _run_seq_5fold_cv(
    seqs: list[dict],
    feat_names: list[str],
    device: torch.device,
    n_splits: int = 5,
    n_inner: int = 4,
    epochs: int = 45,
    seed: int = 42,
) -> tuple[list[np.ndarray], list[np.ndarray], list[np.ndarray], list[np.ndarray], list[np.ndarray]]:
    subj_arr = np.array([s["subject_id"] for s in seqs])
    cohort_arr = np.array([s["cohort_id"] for s in seqs], dtype=int)
    folds = assign_subject_folds(subj_arr, cohort_arr, n_splits=n_splits, seed=seed)

    oof_probs: list[np.ndarray | None] = [None] * len(seqs)
    oof_preds: list[np.ndarray | None] = [None] * len(seqs)
    oof_viterbi: list[np.ndarray | None] = [None] * len(seqs)
    oof_probs_w4: list[np.ndarray | None] = [None] * len(seqs)
    oof_preds_w4: list[np.ndarray | None] = [None] * len(seqs)

    for k in range(n_splits):
        outer_tr = [seqs[i] for i in range(len(seqs)) if folds[i] != k]
        outer_te_idx = [i for i in range(len(seqs)) if folds[i] == k]
        outer_te = [seqs[i] for i in outer_te_idx]

        res = _fit_inner_ensemble_and_calibrate(
            outer_tr,
            eval_seqs=outer_te,
            feat_names=feat_names,
            device=device,
            n_inner=n_inner,
            epochs=epochs,
            seed=seed + k * 31,
        )
        assert res["eval_probs_list"] is not None
        assert res["eval_preds_list"] is not None
        assert res["eval_viterbi_list"] is not None
        ev_pw4 = res["eval_probs_w4_list"] or res["eval_probs_list"]
        ev_yw4 = res["eval_preds_w4_list"] or res["eval_preds_list"]
        for i_seq, pr, yp, yv, prw, ypw in zip(
            outer_te_idx, res["eval_probs_list"], res["eval_preds_list"], res["eval_viterbi_list"], ev_pw4, ev_yw4
        ):
            oof_probs[i_seq] = pr
            oof_preds[i_seq] = yp
            oof_viterbi[i_seq] = yv
            oof_probs_w4[i_seq] = prw
            oof_preds_w4[i_seq] = ypw
        print(
            f"  [Seq CV fold {k + 1}/{n_splits}] inner_val_kappa={res['mean_val_kappa']:.3f}, "
            f"temp={res['temperature']:.2f}, viterbi_alpha={res['viterbi_alpha']:.2f}, test_nights={len(outer_te)}",
            flush=True,
        )

    return oof_probs, oof_preds, oof_viterbi, oof_probs_w4, oof_preds_w4  # type: ignore[return-value]


def _run_gbdt_4class_cv(seqs: list[dict], n_splits: int = 5, seed: int = 42) -> np.ndarray:
    subj_arr = np.array([s["subject_id"] for s in seqs])
    cohort_arr = np.array([s["cohort_id"] for s in seqs], dtype=int)
    folds = assign_subject_folds(subj_arr, cohort_arr, n_splits=n_splits, seed=seed)

    preds: list[np.ndarray | None] = [None] * len(seqs)
    for k in range(n_splits):
        tr_seqs = [seqs[i] for i in range(len(seqs)) if folds[i] != k]
        te_idx = [i for i in range(len(seqs)) if folds[i] == k]

        X_tr = np.concatenate([s["X"] for s in tr_seqs], axis=0)
        y_tr = np.concatenate([s["stage4"] for s in tr_seqs], axis=0)
        s_tr = np.concatenate([np.full(s["stage4"].size, s["subject_id"]) for s in tr_seqs])
        m_tr = y_tr >= 0
        sw = ML_UTILS.sample_weights(
            y_tr[m_tr], s_tr[m_tr], n_classes=4, max_class_weight=3.0, patient_power=0.5, balance_classes=True
        )

        clf = HistGradientBoostingClassifier(
            learning_rate=0.06,
            max_iter=150,
            max_leaf_nodes=63,
            min_samples_leaf=60,
            l2_regularization=1.0,
            early_stopping=False,
            random_state=seed + k,
        )
        clf.fit(X_tr[m_tr], y_tr[m_tr], sample_weight=sw)
        for i_seq in te_idx:
            preds[i_seq] = clf.predict(seqs[i_seq]["X"]).astype(np.int64)
    return np.concatenate(preds)  # type: ignore[arg-type]


def _macro_staging_bland_altman(
    seqs: list[dict],
    preds: list[np.ndarray],
    night_mask: list[bool] | None = None,
) -> dict[str, dict]:
    keys = ("tst_min", "waso_min", "efficiency_pct", "maintenance_efficiency_pct", "deep_pct", "rem_pct")
    refs = {k: [] for k in keys}
    ests = {k: [] for k in keys}
    for idx, (s, yp) in enumerate(zip(seqs, preds)):
        if night_mask is not None and not night_mask[idx]:
            continue
        yt = s["stage4"]
        v = yt >= 0
        if np.sum(v) < 60 or np.sum(yt[v] > 0) < 20:
            continue
        yt_v, yp_v = yt[v], yp[v]
        rs = macro_sleep_summary(yt_v, epoch_sec=30, wake_label=0)
        es = macro_sleep_summary(yp_v, epoch_sec=30, wake_label=0)
        for k in ("tst_min", "waso_min", "efficiency_pct", "maintenance_efficiency_pct"):
            refs[k].append(rs[k])
            ests[k].append(es[k])
        r_sleep = yt_v > 0
        e_sleep = yp_v > 0
        refs["deep_pct"].append(100.0 * float(np.sum(yt_v == 2)) / max(float(np.sum(r_sleep)), 1.0))
        ests["deep_pct"].append(100.0 * float(np.sum(yp_v == 2)) / max(float(np.sum(e_sleep)), 1.0))
        refs["rem_pct"].append(100.0 * float(np.sum(yt_v == 3)) / max(float(np.sum(r_sleep)), 1.0))
        ests["rem_pct"].append(100.0 * float(np.sum(yp_v == 3)) / max(float(np.sum(e_sleep)), 1.0))
    return {k: bland_altman(refs[k], ests[k]) for k in keys if len(refs[k]) >= 2}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Train & validate 4-class TCN+BiGRU sleep staging.")
    parser.add_argument("--work-dir", type=Path, required=True, help="External directory containing processed/ caches.")
    parser.add_argument(
        "--out-report",
        type=Path,
        default=Path(__file__).resolve().parent / "results" / "staging-cv.md",
        help="Markdown evaluation report path.",
    )
    args = parser.parse_args(argv)

    work_dir = args.work_dir.resolve()
    if is_inside_git_repo(work_dir):
        raise SystemExit(f"Refusing to read/write work_dir inside git repo: {work_dir}")

    t0 = time.monotonic()
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    dev_name = torch.cuda.get_device_name(0) if device.type == "cuda" else "CPU"
    print(f"[staging] device={device} ({dev_name})", flush=True)

    data, cohorts = _load_overnight_data(work_dir)
    seqs, feat_names = build_staging_sequences(data, cohorts, hr_norm_mode="night", time_mode="both")
    data_w4_a = augment_watch4_epochs(data, seed=301, include_hr=True)
    data_w4_b = augment_watch4_epochs(data, seed=302, include_hr=True)
    seqs_w4_a, _ = build_staging_sequences(data_w4_a, cohorts, hr_norm_mode="night", time_mode="both")
    seqs_w4_b, _ = build_staging_sequences(data_w4_b, cohorts, hr_norm_mode="night", time_mode="both")
    for idx_s, s in enumerate(seqs):
        s["X_aug"] = [seqs_w4_a[idx_s]["X"], seqs_w4_b[idx_s]["X"]]

    y_all = np.concatenate([s["stage4"] for s in seqs])
    valid_all = y_all >= 0
    cohort_ep = np.concatenate([np.full(s["stage4"].size, s["cohort_id"], dtype=int) for s in seqs])
    norder_ep = np.concatenate([np.full(s["stage4"].size, s["night_order"], dtype=int) for s in seqs])

    # 1. Per-epoch 4-class GBDT baseline on upgraded staging features
    print("[staging] running 5-fold 4-class GBDT baseline...", flush=True)
    gbdt_pred = _run_gbdt_4class_cv(seqs)
    gbdt_ebe = ebe_metrics(y_all[valid_all], gbdt_pred[valid_all], labels=[0, 1, 2, 3], wake_label=0)

    # 2. Primary full-night MS-TCN/BiGRU 4-member nested ensemble (Motion + HR/HRV + sleep-pos)
    print(f"[staging] running 5-fold nested-4-ensemble TCN+BiGRU ({len(feat_names)} features, dense + Watch4-sparse)...", flush=True)
    seq_probs_list, seq_preds_list, seq_vit_list, seq_probs_w4_list, seq_preds_w4_list = _run_seq_5fold_cv(
        seqs, feat_names=feat_names, device=device
    )
    seq_probs = np.concatenate(seq_probs_list, axis=0)
    seq_pred = np.concatenate(seq_preds_list, axis=0)
    seq_vit = np.concatenate(seq_vit_list, axis=0)
    seq_probs_w4 = np.concatenate(seq_probs_w4_list, axis=0)
    seq_pred_w4 = np.concatenate(seq_preds_w4_list, axis=0)

    seq_ebe = ebe_metrics(y_all[valid_all], seq_pred[valid_all], labels=[0, 1, 2, 3], wake_label=0)
    seq_w4_ebe = ebe_metrics(y_all[valid_all], seq_pred_w4[valid_all], labels=[0, 1, 2, 3], wake_label=0)
    seq_vit_ebe = ebe_metrics(y_all[valid_all], seq_vit[valid_all], labels=[0, 1, 2, 3], wake_label=0)
    seq_sa_ebe = ebe_metrics(y_all[valid_all & (cohort_ep == 0)], seq_pred[valid_all & (cohort_ep == 0)], labels=[0, 1, 2, 3], wake_label=0)
    seq_bs_ebe = ebe_metrics(y_all[valid_all & (cohort_ep == 1)], seq_pred[valid_all & (cohort_ep == 1)], labels=[0, 1, 2, 3], wake_label=0)
    cm = confusion_matrix(y_all[valid_all], seq_pred[valid_all], labels=[0, 1, 2, 3])

    # Marginalized binary Sleep/Wake (official gate) & 4-class-consistent Sleep/Wake
    y_bin_all = (y_all > 0).astype(np.int8)
    p_sleep_seq = (1.0 - seq_probs[:, 0] >= 0.5).astype(np.int8)
    seq_bin_ebe = ebe_metrics(y_bin_all[valid_all], p_sleep_seq[valid_all], labels=[0, 1], wake_label=0)
    p_sleep_w4 = (1.0 - seq_probs_w4[:, 0] >= 0.5).astype(np.int8)
    seq_bin_w4_ebe = ebe_metrics(y_bin_all[valid_all], p_sleep_w4[valid_all], labels=[0, 1], wake_label=0)
    p_sleep_consistent = (seq_pred > 0).astype(np.int8)
    seq_bin_consistent_ebe = ebe_metrics(y_bin_all[valid_all], p_sleep_consistent[valid_all], labels=[0, 1], wake_label=0)
    seq_ba = _macro_staging_bland_altman(seqs, seq_preds_list)

    # 3. Causal prior-night HR + no-end-time ablation
    print("[staging] running causal prior-night HR + no-end-time ablation...", flush=True)
    seqs_causal, feat_names_causal = build_staging_sequences(data, cohorts, hr_norm_mode="causal_prior", time_mode="causal_only")
    _, causal_preds_list, _, _, _ = _run_seq_5fold_cv(
        seqs_causal, feat_names=feat_names_causal, device=device, n_inner=3, epochs=40
    )
    causal_pred = np.concatenate(causal_preds_list, axis=0)
    bs_n2 = valid_all & (cohort_ep == 1) & (norder_ep >= 2)
    ab_within_n2 = ebe_metrics(y_all[bs_n2], seq_pred[bs_n2], labels=[0, 1, 2, 3], wake_label=0)
    ab_causal_n2 = ebe_metrics(y_all[bs_n2], causal_pred[bs_n2], labels=[0, 1, 2, 3], wake_label=0)

    # 4. Cross-dataset transfer (train bidsleep -> test Sleep-Accel, and vice versa)
    print("[staging] running cross-dataset transfer...", flush=True)
    sa_seqs = [s for s in seqs if s["cohort_id"] == 0]
    bs_seqs = [s for s in seqs if s["cohort_id"] == 1]

    def _xfer(train_pool: list[dict], test_pool: list[dict], xseed: int) -> dict:
        xres = _fit_inner_ensemble_and_calibrate(
            train_pool,
            eval_seqs=test_pool,
            feat_names=feat_names,
            device=device,
            n_inner=3,
            epochs=40,
            seed=xseed,
        )
        assert xres["eval_preds_list"] is not None
        yp = np.concatenate(xres["eval_preds_list"], axis=0)
        yt = np.concatenate([s["stage4"] for s in test_pool])
        v = yt >= 0
        return ebe_metrics(yt[v], yp[v], labels=[0, 1, 2, 3], wake_label=0)

    xfer_bs_to_sa = _xfer(bs_seqs, sa_seqs, xseed=101)
    xfer_sa_to_bs = _xfer(sa_seqs, bs_seqs, xseed=202)

    # 5. Final 4-member ONNX ensemble trained across all 78 subjects (outside repo in work_dir/models)
    print("[staging] training final 4-member ONNX ensemble across 78 subjects...", flush=True)
    final_res = _fit_inner_ensemble_and_calibrate(
        seqs,
        eval_seqs=None,
        feat_names=feat_names,
        device=device,
        n_inner=4,
        seed=99,
    )
    models_dir = work_dir / "models"
    models_dir.mkdir(parents=True, exist_ok=True)
    ckpt_path = models_dir / "sleep_staging_tcn_bigru.pt"
    meta_path = models_dir / "sleep_staging_tcn_bigru.meta.json"
    onnx_path = models_dir / "sleep_staging_tcn_bigru.onnx"

    final_nets: list[SleepStageSeqNet] = final_res["nets"]
    torch.save({"members": [n.cpu().state_dict() for n in final_nets]}, ckpt_path)
    meta_path.write_text(
        json.dumps(
            {
                "features": feat_names,
                "hidden": final_nets[0].hidden,
                "refine_hidden": final_nets[0].refine_hidden,
                "temperature": float(final_res["temperature"]),
                "logit_bias": [float(v) for v in final_res["logit_bias"]],
                "members": [
                    {"mean": m.tolist(), "scale": sc.tolist()}
                    for m, sc in zip(final_res["means"], final_res["scales"])
                ],
            },
            indent=2,
        ),
        encoding="utf-8",
    )
    onnx_info = export_staging_onnx(
        net=final_nets,
        mean=final_res["means"],
        scale=final_res["scales"],
        temperature=float(final_res["temperature"]),
        logit_bias=final_res["logit_bias"],
        out_path=onnx_path,
        feat_names=feat_names,
    )

    gate = evaluate_release_gate(sleep_wake_ebe=seq_bin_ebe, staging_ebe=seq_ebe)
    elapsed = time.monotonic() - t0

    def _stage_rows(m: dict) -> list[str]:
        rows = []
        for idx, nm in enumerate(STAGE_NAMES):
            c = m["per_class"][idx]
            rows.append(f"| {nm} | {c['precision']:.1%} | {c['recall']:.1%} | {c['f1']:.3f} | {c['support']:,} |")
        return rows

    def _ba_line(lbl: str, d: dict) -> str:
        return (
            f"| {lbl} | {d['n']} | {d['bias']:+.2f} | {d['sd']:.2f} | "
            f"[{d['loa_lower']:+.1f}, {d['loa_upper']:+.1f}] | {d['mae']:.2f} | "
            f"{d['proportional_slope']:+.3f} (p={d['proportional_p']:.3g}) |"
        )

    cm_rows = []
    for r_i, nm in enumerate(STAGE_NAMES):
        vals = " | ".join(f"{int(cm[r_i, c_i]):,}" for c_i in range(4))
        cm_rows.append(f"| **{nm} (true)** | {vals} |")

    report = "\n".join(
        [
            "# Track 2 4-Class Sleep Staging Validation Report (MS-TCN/BiGRU 4-Member Ensemble, Subject-Grouped CV)",
            "",
            f"- **Device / Runtime:** `{dev_name}` ({elapsed:.1f} s)",
            f"- **Dataset & Features:** `Sleep-Accel` (31 subj / 31 nights) + `bidsleep-dataset` (47 subj / 253 nights) = **78 subjects, 284 nights** ({int(np.sum(valid_all)):,} 4-class 30 s epochs, {len(feat_names)} device-invariant features)",
            f"- **ONNX Ensemble Artifact (`{onnx_path.name}`, bundled at `phone/src/main/assets/sleep/sleep_staging_tcn_bigru.onnx`):** `{onnx_info['onnx_size_mb']} MB` ({onnx_info['n_members']} members), CPU latency `{onnx_info['cpu_latency_900ep_ms']} ms` (900 epochs / 7.5h night), ORT max diff `{onnx_info['max_parity_diff']:.2e}`.",
            "",
            "## 1. 4-Class & Binary Sleep/Wake EBE Performance",
            "",
            "| Model & Evaluation Scope | Accuracy | Kappa | Macro-F1 | Wake Spec (binary) | Sleep Sens (binary) |",
            "|---|---:|---:|---:|---:|---:|",
            f"| **4-Class Per-Epoch GBDT Baseline** (pooled OOF, 78 subj) | {gbdt_ebe['accuracy']:.1%} | {gbdt_ebe['kappa']:.3f} | {gbdt_ebe['macro_f1']:.3f} | — | — |",
            f"| **MS-TCN+BiGRU Ensemble Raw ONNX (4-class OOF, 78 subj)** | **{seq_ebe['accuracy']:.1%}** | **{seq_ebe['kappa']:.3f}** | **{seq_ebe['macro_f1']:.3f}** | — | — |",
            f"| **MS-TCN+BiGRU Ensemble ONNX (Watch4-sparse ~60% dropout, 78 subj)** | {seq_w4_ebe['accuracy']:.1%} | {seq_w4_ebe['kappa']:.3f} | {seq_w4_ebe['macro_f1']:.3f} | {seq_bin_w4_ebe['wake_specificity']:.1%} | {seq_bin_w4_ebe['sleep_sensitivity']:.1%} |",
            f"| — `Sleep-Accel` subset (31 subj, PSG) | {seq_sa_ebe['accuracy']:.1%} | {seq_sa_ebe['kappa']:.3f} | {seq_sa_ebe['macro_f1']:.3f} | — | — |",
            f"| — `bidsleep` subset (47 subj / 253 nights, EEG) | {seq_bs_ebe['accuracy']:.1%} | {seq_bs_ebe['kappa']:.3f} | {seq_bs_ebe['macro_f1']:.3f} | — | — |",
            f"| **MS-TCN+BiGRU + Inner-OOF Viterbi Ablation** (4-class OOF) | {seq_vit_ebe['accuracy']:.1%} | {seq_vit_ebe['kappa']:.3f} | {seq_vit_ebe['macro_f1']:.3f} | — | — |",
            f"| **Marginalized Sleep/Wake (`P(sleep)=1-P(Wake) >= 0.5`)** | **{seq_bin_ebe['accuracy']:.1%}** | **{seq_bin_ebe['kappa']:.3f}** | **{seq_bin_ebe['macro_f1']:.3f}** | **{seq_bin_ebe['wake_specificity']:.1%}** | **{seq_bin_ebe['sleep_sensitivity']:.1%}** |",
            f"| **4-Class Consistent Sleep/Wake (`stage4_pred > 0`)** | {seq_bin_consistent_ebe['accuracy']:.1%} | {seq_bin_consistent_ebe['kappa']:.3f} | {seq_bin_consistent_ebe['macro_f1']:.3f} | {seq_bin_consistent_ebe['wake_specificity']:.1%} | {seq_bin_consistent_ebe['sleep_sensitivity']:.1%} |",
            "",
            "### Per-stage metrics (pooled 4-class OOF)",
            "",
            "| Stage | Precision | Recall | F1 | Support |",
            "|---|---:|---:|---:|---:|",
            *_stage_rows(seq_ebe),
            "",
            "### Confusion matrix (rows = true, cols = predicted)",
            "",
            "| True \\ Pred | Wake | Light | Deep | REM |",
            "|---|---:|---:|---:|---:|",
            *cm_rows,
            "",
            "## 2. Causal Ablation & Cross-Dataset Zero-Shot Transfer",
            "",
            f"- `bidsleep` nights 2–7 within-night HR + full time features (4-member ensemble): acc={ab_within_n2['accuracy']:.1%}, kappa={ab_within_n2['kappa']:.3f}, F1={ab_within_n2['macro_f1']:.3f}",
            f"- `bidsleep` nights 2–7 **strictly causal prior-night HR/motion + causal time only** (3-member ensemble, no future night / no end time): acc={ab_causal_n2['accuracy']:.1%}, kappa={ab_causal_n2['kappa']:.3f}, F1={ab_causal_n2['macro_f1']:.3f}",
            f"- Cross-dataset transfer (`bidsleep` 47 subj -> `Sleep-Accel` 31 PSG subj, 3-member): acc={xfer_bs_to_sa['accuracy']:.1%}, kappa={xfer_bs_to_sa['kappa']:.3f}, F1={xfer_bs_to_sa['macro_f1']:.3f}",
            f"- Cross-dataset transfer (`Sleep-Accel` 31 subj -> `bidsleep` 47 EEG subj, 3-member): acc={xfer_sa_to_bs['accuracy']:.1%}, kappa={xfer_sa_to_bs['kappa']:.3f}, F1={xfer_sa_to_bs['macro_f1']:.3f}",
            "",
            "## 3. Night-Level Bland-Altman Agreement (MS-TCN+BiGRU Ensemble, 284 nights)",
            "",
            "| Endpoint | Nights | Bias (est − ref) | SD | 95% LoA | MAE | Proportional slope |",
            "|---|---:|---:|---:|---:|---:|---:|",
            _ba_line("TST (min)", seq_ba["tst_min"]),
            _ba_line("WASO (min)", seq_ba["waso_min"]),
            _ba_line("Sleep Efficiency TST/TIB (%)", seq_ba["efficiency_pct"]),
            _ba_line("Sleep Maintenance TST/SPT (%)", seq_ba["maintenance_efficiency_pct"]),
            _ba_line("Deep % of Sleep", seq_ba["deep_pct"]),
            _ba_line("REM % of Sleep", seq_ba["rem_pct"]),
            "",
            "## 4. de Zambotti Release Gate Check",
            "",
            f"- **4-Class Staging + Marginalized Sleep/Wake Gate:** `{'PASS' if gate['passed'] else 'FAIL'}` ({gate['checks']})",
            "",
        ]
    )
    args.out_report.parent.mkdir(parents=True, exist_ok=True)
    args.out_report.write_text(report, encoding="utf-8")
    print(report)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
