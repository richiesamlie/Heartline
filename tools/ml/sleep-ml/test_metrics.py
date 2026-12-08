#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Unit tests for sleep-ml validation metrics and dataset safety checks."""

from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import hashlib
import importlib.util
import io
import json
import re
import tempfile
import threading
import unittest
import zipfile

import numpy as np
from sklearn.ensemble import HistGradientBoostingClassifier

from datasets import DATASETS, DatasetSpec, download_dataset, extract_dataset, sha256_file, write_manifest
from features import MOTION_FEATURES, augment_watch4_epochs, compute_features, postprocess_sleep_bouts
from metrics import assign_subject_folds, bland_altman, ebe_metrics, evaluate_release_gate, macro_sleep_summary
from preprocess import decode_geneactiv_hex_page


class SleepMetricsTests(unittest.TestCase):
    def test_assign_subject_folds_keeps_subjects_strictly_disjoint(self):
        subjects = np.repeat([f"s{i}" for i in range(15)], 4)
        y = np.tile([0, 1, 1, 0], 15)
        folds = assign_subject_folds(subjects, y, n_splits=5, seed=7)
        for k in range(5):
            te_subj = set(subjects[folds == k])
            tr_subj = set(subjects[folds != k])
            self.assertFalse(te_subj.intersection(tr_subj))
            self.assertGreater(len(te_subj), 0)

    def test_ebe_metrics_and_release_gate(self):
        yt = [0, 0, 1, 1, 2, 2, 3, 3] * 10
        yp = [0, 0, 1, 1, 2, 2, 3, 3] * 10
        perfect = ebe_metrics(yt, yp, labels=[0, 1, 2, 3], wake_label=0)
        self.assertAlmostEqual(perfect["accuracy"], 1.0)
        self.assertAlmostEqual(perfect["kappa"], 1.0)
        self.assertAlmostEqual(perfect["macro_f1"], 1.0)
        self.assertAlmostEqual(perfect["sleep_sensitivity"], 1.0)
        self.assertAlmostEqual(perfect["wake_specificity"], 1.0)
        self.assertTrue(evaluate_release_gate(sleep_wake_ebe=perfect, staging_ebe=perfect, capture24_fp_rate=0.005)["passed"])

        # Low wake specificity (always predicts sleep) must fail release gate even with 75% accuracy.
        always_sleep = [1] * len(yt)
        collapsed = ebe_metrics(yt, always_sleep, labels=[0, 1, 2, 3], wake_label=0)
        self.assertAlmostEqual(collapsed["wake_specificity"], 0.0)
        self.assertFalse(evaluate_release_gate(sleep_wake_ebe=collapsed)["passed"])

    def test_macro_sleep_summary_distinguishes_tib_and_spt(self):
        # 2 min SOL (4 wake epochs), then 6 min sleep (12 epochs), 2 min WASO (4 wake epochs), 5 min sleep (10 epochs).
        epochs = [0] * 4 + [1] * 12 + [0] * 4 + [1] * 10
        s = macro_sleep_summary(epochs, epoch_sec=30, wake_label=0)
        self.assertAlmostEqual(s["tib_min"], 15.0)
        self.assertAlmostEqual(s["sol_min"], 2.0)
        self.assertAlmostEqual(s["spt_min"], 13.0)
        self.assertAlmostEqual(s["tst_min"], 11.0)
        self.assertAlmostEqual(s["waso_min"], 2.0)
        self.assertAlmostEqual(s["efficiency_pct"], 100.0 * 11.0 / 15.0)
        self.assertAlmostEqual(s["maintenance_efficiency_pct"], 100.0 * 11.0 / 13.0)

    def test_bland_altman_detects_bias_and_proportional_slope(self):
        ref = np.array([360.0, 400.0, 440.0, 480.0, 520.0])
        est_const = ref + 15.0
        ba_const = bland_altman(ref, est_const)
        self.assertAlmostEqual(ba_const["bias"], 15.0)
        self.assertAlmostEqual(ba_const["sd"], 0.0)
        self.assertAlmostEqual(ba_const["mae"], 15.0)

        # Proportional overestimation at higher values.
        est_prop = np.array([340.0, 390.0, 440.0, 490.0, 540.0])
        ba_prop = bland_altman(ref, est_prop)
        self.assertAlmostEqual(ba_prop["bias"], 0.0)
        self.assertGreater(ba_prop["proportional_slope"], 0.15)


class DatasetSafetyTests(unittest.TestCase):
    def test_all_five_no_dua_datasets_registered(self):
        self.assertEqual(set(DATASETS), {"mmash", "sleep-accel", "newcastle", "bidsleep", "capture24"})

    def test_refuses_downloading_inside_git_repo(self):
        repo_work = Path(__file__).resolve().parent / "_should_not_write"
        with self.assertRaises(ValueError):
            download_dataset(DATASETS["mmash"], repo_work, allow_in_repo=False)

    def test_extract_rejects_zip_slip_traversal(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            raw = work / "raw"
            raw.mkdir(parents=True)
            spec = DatasetSpec("evil", "evil", "CC-BY 4.0", "https://example.invalid/x.zip", "evil.zip", "evil", 0.1)
            with zipfile.ZipFile(raw / "evil.zip", "w") as zf:
                zf.writestr("../../outside.txt", "blocked")
            with self.assertRaises(RuntimeError):
                extract_dataset(spec, work, allow_in_repo=True)

    def test_write_manifest_merges_existing_entries(self):
        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            write_manifest(work, {"mmash": {"status": "verified", "zip_bytes": 123}})
            manifest_path = write_manifest(work, {"bidsleep": {"status": "verified", "zip_bytes": 456}})
            data = json.loads(manifest_path.read_text(encoding="utf-8"))
            self.assertEqual(set(data["datasets"]), {"mmash", "bidsleep"})
            self.assertEqual(data["datasets"]["mmash"]["zip_bytes"], 123)
            self.assertEqual(data["datasets"]["bidsleep"]["zip_bytes"], 456)


class FeatureAndParityTests(unittest.TestCase):
    @staticmethod
    def _synth_recording(subj: str, night_id: str, order: int, n: int, enmo_val: float, hr_val: float) -> dict[str, np.ndarray]:
        return {
            "subject_id": np.full(n, subj),
            "night_id": np.full(n, night_id),
            "night_order": np.full(n, order, dtype=np.int32),
            "epoch_idx": np.arange(n, dtype=np.int32),
            "t_rel_sec": np.arange(n, dtype=np.float64) * 30.0,
            "clock_hour": np.zeros(n, dtype=np.float32),
            "n_mot": np.full(n, 1500, dtype=np.int32),
            "enmo_mean": np.full(n, enmo_val, dtype=np.float32),
            "enmo_std": np.full(n, 0.002, dtype=np.float32),
            "enmo_p90": np.full(n, enmo_val * 1.2, dtype=np.float32),
            "enmo_max": np.full(n, enmo_val * 1.5, dtype=np.float32),
            "vm_std": np.full(n, 0.002, dtype=np.float32),
            "mad_vm": np.full(n, 0.001, dtype=np.float32),
            "axis_std_sum": np.full(n, 0.01, dtype=np.float32),
            "anglez_mean": np.zeros(n, dtype=np.float32),
            "anglez_std": np.full(n, 0.5, dtype=np.float32),
            "n_hr": np.full(n, 6, dtype=np.int32),
            "hr_mean": np.full(n, hr_val, dtype=np.float32),
            "hr_std": np.full(n, 1.0, dtype=np.float32),
            "hr_min": np.full(n, hr_val - 1.0, dtype=np.float32),
            "hr_max": np.full(n, hr_val + 1.0, dtype=np.float32),
            "hr_rmssd_proxy": np.full(n, 1.2, dtype=np.float32),
        }

    def test_features_isolate_adjacent_recordings_and_causal_prior_hr(self):
        n1 = self._synth_recording("s1", "s1_n1", 1, 80, enmo_val=0.002, hr_val=55.0)
        n2 = self._synth_recording("s1", "s1_n2", 2, 80, enmo_val=0.080, hr_val=75.0)
        both = {k: np.concatenate([n1[k], n2[k]]) for k in n1}

        X_both, names = compute_features(both, hr_norm_mode="night", include_hr=True)
        X_n1_alone, _ = compute_features(n1, hr_norm_mode="night", include_hr=True)
        self.assertTrue(np.isfinite(X_both).all())
        # Zero cross-recording bleed in rolling motion features:
        n_mot = len(MOTION_FEATURES)
        np.testing.assert_allclose(X_both[:80, :n_mot], X_n1_alone[:, :n_mot], atol=1e-6)

        # Causal prior HR normalizes night 2 relative to night 1 (55 bpm), so hr_rel_med on night 2 is +20 (not 0).
        X_causal, _ = compute_features(both, hr_norm_mode="causal_prior", include_hr=True)
        rel_idx = names.index("hr_rel_med")
        self.assertAlmostEqual(float(X_causal[0, rel_idx]), 0.0, places=4)
        self.assertAlmostEqual(float(X_causal[80, rel_idx]), 20.0, places=4)

    def test_postprocess_sleep_bouts_drops_under_20min_blips(self):
        # Isolated 10-min (20 ep) blip > 60 min away should be dropped; 25-min (50 ep) bout should survive.
        probs = np.zeros(260, dtype=np.float64)
        probs[10:30] = 0.9
        probs[180:230] = 0.9
        out = postprocess_sleep_bouts(probs, threshold=0.5, smooth_win=1, min_bout_epochs=40, max_wake_gap_epochs=120)
        self.assertEqual(int(np.sum(out[10:30])), 0)
        self.assertEqual(int(np.sum(out[180:230])), 50)

    def test_exported_gbdt_json_parity(self):
        path = Path(__file__).resolve().parent.parent / "ecg-eval" / "ml_utils.py"
        spec = importlib.util.spec_from_file_location("ecg_ml_utils_test", path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)

        rng = np.random.default_rng(7)
        X = rng.normal(size=(300, 6))
        y = ((X[:, 0] + 0.5 * X[:, 1]) > 0.2).astype(int)
        clf = HistGradientBoostingClassifier(max_iter=20, max_leaf_nodes=15, min_samples_leaf=10, early_stopping=False, random_state=7)
        clf.fit(X, y)
        exported = mod.export_hist_model(clf, [f"f{i}" for i in range(6)], ["WAKE", "SLEEP"], {"sleep": 0.5}, {}, temperature=1.25, logit_bias=[0.0, -0.3])
        sk_p = mod.calibrated_proba(mod.raw_logits(clf, X), 1.25, [0.0, -0.3])[:, 1]
        js_p = mod.predict_exported(exported, X)[:, 1]
        self.assertLess(float(np.max(np.abs(sk_p - js_p))), 1e-6)

    def test_staging_features_device_invariant_and_causal_prior(self):
        from staging_model import build_staging_sequences, staging_feature_names

        n1 = self._synth_recording("s1", "s1_n1", 1, 80, enmo_val=0.002, hr_val=55.0)
        n1["stage4"] = np.ones(80, dtype=np.int8)
        n1["is_sleep"] = np.ones(80, dtype=np.int8)
        n2 = self._synth_recording("s1", "s1_n2", 2, 80, enmo_val=0.080, hr_val=75.0)
        n2["hr_rmssd_proxy"] = np.full(80, 4.0, dtype=np.float32)
        n2["stage4"] = np.full(80, 3, dtype=np.int8)
        n2["is_sleep"] = np.ones(80, dtype=np.int8)
        both = {k: np.concatenate([n1[k], n2[k]]) for k in n1}

        seqs_n1, names_both = build_staging_sequences(n1, hr_norm_mode="night", time_mode="both")
        seqs_both, _ = build_staging_sequences(both, hr_norm_mode="night", time_mode="both")
        self.assertTrue(np.isfinite(seqs_both[0]["X"]).all())
        self.assertTrue(np.isfinite(seqs_both[1]["X"]).all())
        np.testing.assert_allclose(seqs_both[0]["X"], seqs_n1[0]["X"], atol=1e-6)

        causal_names = staging_feature_names("causal_only")
        self.assertNotIn("hours_until_end", causal_names)
        self.assertNotIn("frac_of_night", causal_names)

        seqs_causal, c_names = build_staging_sequences(both, hr_norm_mode="causal_prior", time_mode="causal_only")
        self.assertEqual(c_names, causal_names)
        rel_i = c_names.index("hr_rel_med")
        rm_i = c_names.index("hr_rmssd_z")
        pct_i = c_names.index("hr_pct_rank")
        self.assertAlmostEqual(float(seqs_causal[1]["X"][0, rel_i]), 20.0, places=4)
        self.assertGreater(float(seqs_causal[1]["X"][0, rm_i]), 2.0)
        self.assertAlmostEqual(float(seqs_causal[1]["X"][0, pct_i]), 1.0, places=4)

        # Static +0.002 g calibration offset must cancel out cleanly in log_enmo_excess and log_axis_std.
        shifted = {k: v.copy() for k, v in n1.items()}
        shifted["enmo_mean"] = shifted["enmo_mean"] + 0.002
        shifted["enmo_p90"] = shifted["enmo_p90"] + 0.002
        shifted["enmo_max"] = shifted["enmo_max"] + 0.002
        s_base, b_names = build_staging_sequences(n1, hr_norm_mode="night", time_mode="both")
        s_shift, _ = build_staging_sequences(shifted, hr_norm_mode="night", time_mode="both")
        for fname in ("log_enmo_excess", "log_axis_std"):
            col = b_names.index(fname)
            np.testing.assert_allclose(s_base[0]["X"][:, col], s_shift[0]["X"][:, col], atol=1e-6)

    def test_orientation_invariance_gap_bridging_and_watch4_augmentation(self):
        from staging_model import STAGING_MOTION_FEATURES, compute_staging_features

        self.assertNotIn("anglez_mean", MOTION_FEATURES)
        self.assertNotIn("anglez_mean", STAGING_MOTION_FEATURES)

        rec = self._synth_recording("s1", "s1_g", 1, 90, enmo_val=0.004, hr_val=60.0)
        rec["anglez_mean"] = np.where(np.arange(90) < 40, 48.0, -32.0).astype(np.float32)
        for gap_slice in (slice(15, 19), slice(38, 42), slice(60, 74)):
            rec["n_mot"][gap_slice] = 0
            for k in ("enmo_mean", "enmo_std", "enmo_p90", "enmo_max", "vm_std", "mad_vm", "axis_std_sum", "anglez_mean", "anglez_std"):
                rec[k][gap_slice] = np.nan

        flipped = {k: v.copy() for k, v in rec.items()}
        az_f = flipped["anglez_mean"]
        az_f[np.isfinite(az_f)] = -az_f[np.isfinite(az_f)]

        X_sw, sw_names = compute_features(rec, include_hr=True)
        X_sw_flip, _ = compute_features(flipped, include_hr=True)
        np.testing.assert_allclose(X_sw, X_sw_flip, atol=1e-6)

        X_st, st_names = compute_staging_features(rec, hr_norm_mode="night")
        X_st_flip, _ = compute_staging_features(flipped, hr_norm_mode="night")
        np.testing.assert_allclose(X_st, X_st_flip, atol=1e-6)

        # Stationary 4-epoch gap (15..18) produces zero fake anglez std and keeps stillness continuous.
        self.assertAlmostEqual(float(X_sw[16, sw_names.index("anglez_mean_std_5m")]), 0.0, places=5)
        self.assertEqual(float(X_sw[16, sw_names.index("still_flag")]), 1.0)
        self.assertGreaterEqual(float(X_sw[16, sw_names.index("still_run_centered_min")]), 15.0)

        # Posture flip (48 -> -32 = 80 deg) across 4-epoch gap (38..41) is detected at epoch 42.
        self.assertAlmostEqual(float(X_sw[42, sw_names.index("anglez_diff_abs")]), 80.0, places=4)
        self.assertAlmostEqual(float(X_st[42, st_names.index("log_anglez_diff")]), np.log1p(80.0), places=4)

        # Unbridged 14-epoch gap (60..73) stays unbridged (still_flag == 0).
        self.assertEqual(float(X_sw[66, sw_names.index("still_flag")]), 0.0)
        self.assertEqual(float(X_st[66, st_names.index("still_flag")]), 0.0)

        # Watch4 augmentation does not mutate input and yields ~45-72% motion dropout while preserving HR.
        dense = self._synth_recording("s2", "s2_1", 1, 600, enmo_val=0.005, hr_val=62.0)
        dense_copy = {k: v.copy() for k, v in dense.items()}
        aug = augment_watch4_epochs(dense, seed=123, include_hr=True)
        for k in dense:
            np.testing.assert_array_equal(dense[k], dense_copy[k])
        drop_frac = float(np.mean(aug["n_mot"] == 0))
        self.assertGreater(drop_frac, 0.30)
        self.assertLess(drop_frac, 0.85)
        self.assertEqual(int(np.sum(np.isfinite(aug["hr_mean"]))), 600)

    def test_geneactiv_hex_decoder_calibrates_gravity_to_1g(self):
        # Sample first 6 bytes from MECSLEEP01 header inspection: 12-bit signed (-13, +248, -106).
        x, y, z = decode_geneactiv_hex_page(
            "FF30F8F96000",
            x_gain=25714,
            x_off=-16,
            y_gain=25696,
            y_off=858,
            z_gain=25548,
            z_off=-927,
        )
        mag = float(np.sqrt(x[0] ** 2 + y[0] ** 2 + z[0] ** 2))
        self.assertGreater(mag, 0.98)
        self.assertLess(mag, 1.03)

    @unittest.skipIf(importlib.util.find_spec("torch") is None or importlib.util.find_spec("onnxruntime") is None, "requires torch + onnxruntime")
    def test_sleep_stage_seq_net_forward_and_onnx_parity(self):
        import torch
        from export_sleep_onnx import export_staging_onnx
        from staging_model import SleepStageSeqNet

        torch.manual_seed(0)
        net1 = SleepStageSeqNet(in_features=12, hidden=16, refine_hidden=8, num_classes=4, dropout=0.0).eval()
        torch.manual_seed(1)
        net2 = SleepStageSeqNet(in_features=12, hidden=16, refine_hidden=8, num_classes=4, dropout=0.0).eval()
        with torch.no_grad():
            out_short = net1(torch.randn(1, 30, 12))
            vm = torch.ones(2, 120, 1)
            out_long, aux_long = net1(torch.randn(2, 120, 12), valid_mask=vm, return_aux=True)
        self.assertEqual(tuple(out_short.shape), (1, 30, 4))
        self.assertEqual(tuple(out_long.shape), (2, 120, 4))
        self.assertEqual(tuple(aux_long.shape), (2, 120, 4))

        with tempfile.TemporaryDirectory() as tmp:
            onnx_single = Path(tmp) / "stage_single.onnx"
            info_s = export_staging_onnx(
                net=net1,
                mean=np.zeros(12, dtype=np.float32),
                scale=np.ones(12, dtype=np.float32),
                temperature=1.15,
                logit_bias=np.array([0.0, 0.1, -0.2, 0.05], dtype=np.float32),
                out_path=onnx_single,
                feat_names=[f"f{i}" for i in range(12)],
            )
            self.assertLess(info_s["max_parity_diff"], 1e-4)
            self.assertEqual(info_s["n_members"], 1)
            self.assertTrue(onnx_single.exists())

            onnx_ens = Path(tmp) / "stage_ens.onnx"
            info_e = export_staging_onnx(
                net=[net1, net2],
                mean=[np.zeros(12, dtype=np.float32), np.full(12, 0.1, dtype=np.float32)],
                scale=[np.ones(12, dtype=np.float32), np.full(12, 1.2, dtype=np.float32)],
                temperature=1.15,
                logit_bias=np.array([0.0, 0.1, -0.2, 0.05], dtype=np.float32),
                out_path=onnx_ens,
                feat_names=[f"f{i}" for i in range(12)],
            )
            self.assertLess(info_e["max_parity_diff"], 1e-4)
            self.assertEqual(info_e["n_members"], 2)
            self.assertTrue(onnx_ens.exists())

    def test_multipart_range_download_and_prefix_resume(self):
        buf = io.BytesIO()
        with zipfile.ZipFile(buf, "w", compression=zipfile.ZIP_STORED) as zf:
            zf.writestr("a.txt", "hello " * 1200)
            zf.writestr("b.txt", "world " * 1200)
        payload = buf.getvalue()
        expected_sha = hashlib.sha256(payload).hexdigest()

        class RangeHandler(BaseHTTPRequestHandler):
            def do_HEAD(self):
                self.send_response(200)
                self.send_header("Content-Length", str(len(payload)))
                self.send_header("Accept-Ranges", "bytes")
                self.end_headers()

            def do_GET(self):
                hdr = self.headers.get("Range")
                if hdr:
                    m = re.match(r"bytes=(\d+)-(\d+)", hdr)
                    start, end = int(m.group(1)), int(m.group(2))
                    end = min(end, len(payload) - 1)
                    slice_bytes = payload[start : end + 1]
                    self.send_response(206)
                    self.send_header("Content-Range", f"bytes {start}-{end}/{len(payload)}")
                    self.send_header("Content-Length", str(len(slice_bytes)))
                    self.end_headers()
                    self.wfile.write(slice_bytes)
                else:
                    self.send_response(200)
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)

            def log_message(self, format, *args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), RangeHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            url = f"http://127.0.0.1:{server.server_port}/test.zip"
            spec = DatasetSpec("testzip", "Test", "CC0", url, "test.zip", "testzip", 0.01)

            with tempfile.TemporaryDirectory() as tmp1:
                w1 = Path(tmp1)
                meta1 = download_dataset(
                    spec,
                    w1,
                    chunk_bytes=512,
                    allow_in_repo=True,
                    range_workers=4,
                    min_multipart_bytes=1,
                    chunk_span=1024,
                )
                self.assertEqual(meta1["sha256"], expected_sha)
                self.assertEqual(sha256_file(w1 / "raw" / "test.zip"), expected_sha)
                self.assertFalse((w1 / "raw" / "test.zip.part.json").exists())

            with tempfile.TemporaryDirectory() as tmp2:
                w2 = Path(tmp2)
                raw2 = w2 / "raw"
                raw2.mkdir(parents=True)
                prefix_len = len(payload) // 3
                (raw2 / "test.zip.part").write_bytes(payload[:prefix_len])
                meta2 = download_dataset(
                    spec,
                    w2,
                    chunk_bytes=512,
                    allow_in_repo=True,
                    range_workers=4,
                    min_multipart_bytes=1,
                    chunk_span=1024,
                )
                self.assertEqual(meta2["sha256"], expected_sha)
                self.assertFalse((raw2 / "test.zip.part.json").exists())
        finally:
            server.shutdown()
            server.server_close()


if __name__ == "__main__":
    unittest.main()
