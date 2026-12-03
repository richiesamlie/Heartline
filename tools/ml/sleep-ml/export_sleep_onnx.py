#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Exports calibrated full-night SleepStageSeqNet (single or ensemble) to ONNX and verifies runtime parity."""

from __future__ import annotations

import argparse
from collections.abc import Sequence
import json
from pathlib import Path
import time

import numpy as np
import onnxruntime as ort
import torch
from torch import nn

from staging_model import STAGE_NAMES, SleepStageSeqNet


class SleepStageOnnxWrapper(nn.Module):
    """Wraps normalization + calibrated logits -> softmax probabilities [B, T, 4] inside one ONNX graph."""

    def __init__(
        self,
        net: SleepStageSeqNet,
        mean: np.ndarray,
        scale: np.ndarray,
        temperature: float,
        logit_bias: np.ndarray,
        clip_z: float = 8.0,
    ) -> None:
        super().__init__()
        self.net = net
        self.clip_z = float(clip_z)
        self.register_buffer("mean", torch.tensor(mean, dtype=torch.float32).view(1, 1, -1))
        self.register_buffer("scale", torch.tensor(scale, dtype=torch.float32).view(1, 1, -1))
        self.register_buffer("temperature", torch.tensor(float(temperature), dtype=torch.float32))
        self.register_buffer("logit_bias", torch.tensor(logit_bias, dtype=torch.float32).view(1, 1, -1))

    def forward(self, features: torch.Tensor) -> torch.Tensor:
        z = torch.clamp((features - self.mean) / self.scale, -self.clip_z, self.clip_z)
        logits = self.net(z)
        scaled = (logits + self.logit_bias) / self.temperature
        return torch.softmax(scaled, dim=-1)


class SleepStageEnsembleOnnxWrapper(nn.Module):
    """Wraps per-member scalers + logit averaging + OOF calibration -> softmax `[B, T, 4]`."""

    def __init__(
        self,
        nets: Sequence[SleepStageSeqNet],
        means: Sequence[np.ndarray],
        scales: Sequence[np.ndarray],
        temperature: float,
        logit_bias: np.ndarray,
        clip_z: float = 8.0,
    ) -> None:
        super().__init__()
        if not nets or not (len(nets) == len(means) == len(scales)):
            raise ValueError("nets, means, and scales must be non-empty sequences of equal length")
        self.nets = nn.ModuleList(list(nets))
        self.clip_z = float(clip_z)
        means_arr = np.stack([np.asarray(m, dtype=np.float32) for m in means], axis=0)
        scales_arr = np.stack([np.asarray(s, dtype=np.float32) for s in scales], axis=0)
        self.register_buffer("means", torch.tensor(means_arr, dtype=torch.float32).unsqueeze(1).unsqueeze(1))
        self.register_buffer("scales", torch.tensor(scales_arr, dtype=torch.float32).unsqueeze(1).unsqueeze(1))
        self.register_buffer("temperature", torch.tensor(float(temperature), dtype=torch.float32))
        self.register_buffer("logit_bias", torch.tensor(logit_bias, dtype=torch.float32).view(1, 1, -1))

    def forward(self, features: torch.Tensor) -> torch.Tensor:
        logits_sum: torch.Tensor | None = None
        for idx, net in enumerate(self.nets):
            z = torch.clamp((features - self.means[idx]) / self.scales[idx], -self.clip_z, self.clip_z)
            lg = net(z)
            logits_sum = lg if logits_sum is None else (logits_sum + lg)
        assert logits_sum is not None
        logits = logits_sum / float(len(self.nets))
        scaled = (logits + self.logit_bias) / self.temperature
        return torch.softmax(scaled, dim=-1)


def export_staging_onnx(
    net: SleepStageSeqNet | Sequence[SleepStageSeqNet],
    mean: np.ndarray | Sequence[np.ndarray],
    scale: np.ndarray | Sequence[np.ndarray],
    temperature: float,
    logit_bias: np.ndarray,
    out_path: Path,
    feat_names: list[str] | None = None,
    opset: int = 17,
) -> dict:
    """Exports single or ensemble [net] with embedded scaler(s) & calibration to [out_path], verifying dynamic-T parity."""
    if isinstance(net, SleepStageSeqNet):
        nets_cpu = [net.to("cpu").eval()]
        means_list = [np.asarray(mean, dtype=np.float32)]
        scales_list = [np.asarray(scale, dtype=np.float32)]
        wrapper: nn.Module = SleepStageOnnxWrapper(
            nets_cpu[0], means_list[0], scales_list[0], temperature, logit_bias
        ).eval()
    else:
        nets_cpu = [m.to("cpu").eval() for m in net]
        means_list = [np.asarray(m, dtype=np.float32) for m in mean]
        scales_list = [np.asarray(s, dtype=np.float32) for s in scale]
        if len(nets_cpu) == 1:
            wrapper = SleepStageOnnxWrapper(
                nets_cpu[0], means_list[0], scales_list[0], temperature, logit_bias
            ).eval()
        else:
            wrapper = SleepStageEnsembleOnnxWrapper(
                nets_cpu, means_list, scales_list, temperature, logit_bias
            ).eval()

    in_features = nets_cpu[0].in_features
    ref_mean = means_list[0]
    ref_scale = scales_list[0]

    out_path.parent.mkdir(parents=True, exist_ok=True)
    dummy = torch.randn(1, 900, in_features, dtype=torch.float32)
    with torch.no_grad():
        torch.onnx.export(
            wrapper,
            dummy,
            str(out_path),
            input_names=["features"],
            output_names=["probs"],
            dynamic_axes={"features": {0: "batch", 1: "epochs"}, "probs": {0: "batch", 1: "epochs"}},
            opset_version=opset,
            do_constant_folding=True,
            dynamo=False,
        )

    sess = ort.InferenceSession(str(out_path), providers=["CPUExecutionProvider"])
    rng = np.random.default_rng(123)
    max_diff = 0.0
    lat_900_ms = 0.0
    for seq_len in (480, 900, 1200):
        sample = (rng.normal(size=(1, seq_len, in_features)) * ref_scale + ref_mean).astype(np.float32)
        with torch.no_grad():
            pt_out = wrapper(torch.from_numpy(sample)).numpy()
        t0 = time.monotonic()
        ort_out = sess.run(["probs"], {"features": sample})[0]
        dt_ms = (time.monotonic() - t0) * 1000.0
        if seq_len == 900:
            lat_900_ms = dt_ms
        max_diff = max(max_diff, float(np.max(np.abs(pt_out - ort_out))))

    if max_diff >= 1e-4:
        raise AssertionError(f"ONNX runtime parity check failed: max_diff={max_diff}")

    size_mb = out_path.stat().st_size / (1024 * 1024)
    sidecar = {
        "features": list(feat_names) if feat_names else [],
        "classes": list(STAGE_NAMES),
        "epoch_sec": 30,
        "n_members": len(nets_cpu),
        "temperature": float(temperature),
        "logit_bias": [float(v) for v in logit_bias],
        "onnx_size_mb": round(size_mb, 3),
        "max_parity_diff": max_diff,
        "cpu_latency_900ep_ms": round(lat_900_ms, 2),
    }
    out_path.with_suffix(".onnx.json").write_text(json.dumps(sidecar, indent=2), encoding="utf-8")
    return sidecar


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Export trained sleep staging PyTorch checkpoint to ONNX.")
    parser.add_argument("--checkpoint", type=Path, required=True, help="Path to .pt checkpoint saved by train_staging_seq.py")
    parser.add_argument("--meta", type=Path, required=True, help="Path to .meta.json scaler/calibration metadata")
    parser.add_argument("--out", type=Path, required=True, help="Destination .onnx path")
    args = parser.parse_args(argv)

    meta = json.loads(args.meta.read_text(encoding="utf-8"))
    ckpt = torch.load(args.checkpoint, map_location="cpu", weights_only=True)
    in_features = len(meta["features"])
    hidden = int(meta["hidden"])
    refine_hidden = int(meta.get("refine_hidden", 32))

    if "members" in meta and isinstance(ckpt, dict) and "members" in ckpt:
        nets: list[SleepStageSeqNet] = []
        means: list[np.ndarray] = []
        scales: list[np.ndarray] = []
        for idx, m_meta in enumerate(meta["members"]):
            net = SleepStageSeqNet(in_features=in_features, hidden=hidden, refine_hidden=refine_hidden)
            net.load_state_dict(ckpt["members"][idx])
            nets.append(net)
            means.append(np.asarray(m_meta["mean"], dtype=np.float32))
            scales.append(np.asarray(m_meta["scale"], dtype=np.float32))
        res = export_staging_onnx(
            net=nets,
            mean=means,
            scale=scales,
            temperature=float(meta["temperature"]),
            logit_bias=np.asarray(meta["logit_bias"], dtype=np.float32),
            out_path=args.out,
            feat_names=meta["features"],
        )
    else:
        net = SleepStageSeqNet(in_features=in_features, hidden=hidden, refine_hidden=refine_hidden)
        net.load_state_dict(ckpt)
        res = export_staging_onnx(
            net=net,
            mean=np.asarray(meta["mean"], dtype=np.float32),
            scale=np.asarray(meta["scale"], dtype=np.float32),
            temperature=float(meta["temperature"]),
            logit_bias=np.asarray(meta["logit_bias"], dtype=np.float32),
            out_path=args.out,
            feat_names=meta["features"],
        )
    print(
        f"Exported ONNX ({res['n_members']} members) -> {args.out} "
        f"({res['onnx_size_mb']} MB, max_diff={res['max_parity_diff']:.2e}, 900ep_cpu={res['cpu_latency_900ep_ms']} ms)"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
