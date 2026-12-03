#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""Open-access no-DUA sleep dataset registry, resumable downloader, zip verifier, and safe extractor."""

from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass
from pathlib import Path
import hashlib
import json
import os
import subprocess
import threading
import time
import zipfile

import requests


@dataclass(frozen=True)
class DatasetSpec:
    key: str
    title: str
    license_name: str
    url: str
    zip_name: str
    subdir: str
    approx_size_mb: float
    sha256_expected: str | None = None


DATASETS: dict[str, DatasetSpec] = {
    "mmash": DatasetSpec(
        key="mmash",
        title="MMASH 1.0.0 (24h IBI + 3-axis accel + sleep diary)",
        license_name="ODC-By 1.0",
        url="https://physionet-open.s3.amazonaws.com/mmash/mmash-1.0.0.zip",
        zip_name="mmash-1.0.0.zip",
        subdir="mmash",
        approx_size_mb=22.7,
    ),
    "sleep-accel": DatasetSpec(
        key="sleep-accel",
        title="Sleep-Accel 1.0.0 (Apple Watch HR + accel + PSG)",
        license_name="ODC-By 1.0",
        url="https://physionet-open.s3.amazonaws.com/sleep-accel/sleep-accel-1.0.0.zip",
        zip_name="sleep-accel-1.0.0.zip",
        subdir="sleep-accel",
        approx_size_mb=550.1,
    ),
    "newcastle": DatasetSpec(
        key="newcastle",
        title="Newcastle PSG + Dual-Wrist Accelerometry v1.0",
        license_name="CC-BY 4.0",
        url="https://zenodo.org/api/records/1160410/files/dataset_psgnewcastle2015_v1.0.zip/content",
        zip_name="dataset_psgnewcastle2015_v1.0.zip",
        subdir="newcastle",
        approx_size_mb=918.2,
    ),
    "bidsleep": DatasetSpec(
        key="bidsleep",
        title="bidsleep-dataset 1.0.1 (253 nights Apple Watch IHR + accel + Dreem 2 EEG)",
        license_name="ODC-By 1.0",
        url="https://physionet.org/content/bidsleep-dataset/get-zip/1.0.1/",
        zip_name="bidsleep-dataset-1.0.1.zip",
        subdir="bidsleep",
        approx_size_mb=6059.9,
    ),
    "capture24": DatasetSpec(
        key="capture24",
        title="CAPTURE-24 (151 adults free-living 100 Hz wrist accel)",
        license_name="CC-BY 4.0",
        url="https://ora.ox.ac.uk/objects/uuid:99d7c092-d865-4a19-b096-cc16440cd001/files/rpr76f381b",
        zip_name="capture24.zip",
        subdir="capture24",
        approx_size_mb=6400.0,
    ),
}

COMPACT_EXTRACT_KEYS = ("mmash", "sleep-accel", "newcastle")
USER_AGENT = "Heartline-SleepML/1.0"
DEFAULT_RANGE_WORKERS = 12
RANGE_CHUNK_BYTES = 16 * 1024 * 1024
MIN_MULTIPART_BYTES = 64 * 1024 * 1024


def is_inside_git_repo(target: Path, repo_root: Path | None = None) -> bool:
    """Returns True if [target] resolves inside a git repository working tree."""
    resolved = target.resolve()
    if repo_root is not None:
        root = repo_root.resolve()
        return resolved == root or root in resolved.parents
    cur = resolved
    while True:
        if (cur / ".git").exists():
            return True
        if cur.parent == cur:
            break
        cur = cur.parent
    probe = subprocess.run(
        ["git", "-C", str(resolved if resolved.exists() else resolved.parent), "rev-parse", "--is-inside-work-tree"],
        capture_output=True,
        text=True,
    )
    return probe.returncode == 0 and probe.stdout.strip().lower() == "true"


def verify_zip_archive(zip_path: Path, expected_sha256: str | None = None) -> dict:
    """Validates central directory integrity and computes size, SHA-256, and zip stats."""
    if not zip_path.exists() or zip_path.stat().st_size == 0:
        raise RuntimeError(f"Archive missing or empty: {zip_path}")

    with zipfile.ZipFile(zip_path, "r") as zf:
        infos = zf.infolist()
        if not infos:
            raise RuntimeError(f"Zip archive contains no entries: {zip_path}")
        uncompressed_bytes = sum(i.file_size for i in infos)
        sample_files = [i.filename for i in infos if not i.is_dir()][:8]

    digest = sha256_file(zip_path)
    if expected_sha256 and digest.lower() != expected_sha256.lower():
        raise RuntimeError(f"SHA-256 mismatch for {zip_path}: got {digest}, expected {expected_sha256}")

    return {
        "zip_bytes": zip_path.stat().st_size,
        "sha256": digest,
        "entry_count": len(infos),
        "uncompressed_bytes": uncompressed_bytes,
        "sample_files": sample_files,
    }


def sha256_file(path: Path, buf_bytes: int = 4 * 1024 * 1024) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            chunk = f.read(buf_bytes)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def _parse_total_size(resp: requests.Response, offset: int) -> int | None:
    if resp.status_code == 206:
        cr = resp.headers.get("Content-Range", "")
        if "/" in cr:
            tail = cr.split("/")[-1].strip()
            if tail.isdigit():
                return int(tail)
    cl = resp.headers.get("Content-Length")
    if cl and cl.isdigit():
        return int(cl) + (offset if resp.status_code == 206 else 0)
    return None


def _stream_to_part(spec: DatasetSpec, part_path: Path, chunk_bytes: int) -> None:
    existing = part_path.stat().st_size if part_path.exists() else 0
    headers = {"User-Agent": USER_AGENT}
    if existing > 0:
        headers["Range"] = f"bytes={existing}-"

    with requests.get(spec.url, headers=headers, stream=True, timeout=(30, 120), allow_redirects=True) as resp:
        if resp.status_code == 416 and existing > 0:
            return
        resp.raise_for_status()

        append = resp.status_code == 206 and existing > 0
        offset = existing if append else 0
        mode = "ab" if append else "wb"
        total = _parse_total_size(resp, offset)
        written = offset
        last_log_bytes = written
        last_log_t = time.monotonic()
        start_t = last_log_t

        with open(part_path, mode) as f:
            for chunk in resp.iter_content(chunk_size=chunk_bytes):
                if not chunk:
                    continue
                f.write(chunk)
                written += len(chunk)
                now = time.monotonic()
                if written - last_log_bytes >= 50 * 1024 * 1024 or (now - last_log_t) >= 15.0:
                    rate = (written - offset) / max(now - start_t, 1e-3) / (1024 * 1024)
                    pct = f" ({written * 100.0 / total:.1f}%)" if total else ""
                    print(f"[{spec.key}] {written / (1024 ** 2):.1f} MB{pct} at {rate:.1f} MB/s", flush=True)
                    last_log_bytes = written
                    last_log_t = now


def _probe_range_support(url: str) -> tuple[bool, int | None]:
    """Probes server HEAD headers for byte-range support and exact Content-Length."""
    try:
        resp = requests.head(url, headers={"User-Agent": USER_AGENT}, allow_redirects=True, timeout=20)
        resp.raise_for_status()
        cl = resp.headers.get("Content-Length")
        total = int(cl) if cl and cl.isdigit() else None
        accept_ranges = resp.headers.get("Accept-Ranges", "").lower()
        return ("bytes" in accept_ranges and total is not None and total > 0), total
    except Exception:
        return False, None


def _build_chunk_ranges(start_offset: int, total_bytes: int, chunk_span: int) -> list[list[int]]:
    chunks: list[list[int]] = []
    pos = start_offset
    while pos < total_bytes:
        end = min(total_bytes - 1, pos + chunk_span - 1)
        chunks.append([pos, end])
        pos = end + 1
    return chunks


def _save_state_atomic(state_path: Path, state: dict) -> None:
    tmp_path = state_path.with_suffix(".json.tmp")
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(state, f)
    os.replace(tmp_path, state_path)


def _stream_multipart_to_part(
    spec: DatasetSpec,
    part_path: Path,
    total_bytes: int,
    range_workers: int,
    chunk_bytes: int,
    max_retries: int,
    chunk_span: int = RANGE_CHUNK_BYTES,
) -> None:
    """Downloads [spec] into [part_path] using concurrent HTTP 206 byte-range streams."""
    state_path = Path(f"{part_path}.json")
    state: dict | None = None
    if state_path.exists() and part_path.exists():
        try:
            loaded = json.loads(state_path.read_text(encoding="utf-8"))
            if loaded.get("total_bytes") == total_bytes and isinstance(loaded.get("chunks"), list):
                state = loaded
        except Exception:
            state = None

    if state is None:
        existing_size = part_path.stat().st_size if part_path.exists() else 0
        prefix_bytes = existing_size if 0 < existing_size < total_bytes else 0
        if prefix_bytes == 0:
            with open(part_path, "wb"):
                pass
        chunks = _build_chunk_ranges(prefix_bytes, total_bytes, chunk_span)
        state = {
            "total_bytes": total_bytes,
            "prefix_bytes": prefix_bytes,
            "chunks": chunks,
            "done": [False] * len(chunks),
        }
        _save_state_atomic(state_path, state)

    chunks = state["chunks"]
    done = state["done"]
    completed_bytes = int(state.get("prefix_bytes", 0)) + sum(
        (chunks[i][1] - chunks[i][0] + 1) for i, flag in enumerate(done) if flag
    )
    pending = [i for i, flag in enumerate(done) if not flag]
    print(
        f"[{spec.key}] multipart Range ({range_workers} streams): "
        f"{completed_bytes / (1024 ** 2):.1f} / {total_bytes / (1024 ** 2):.1f} MB already present, "
        f"{len(pending)}/{len(chunks)} chunks remaining",
        flush=True,
    )
    if not pending:
        return

    file_lock = threading.Lock()
    tls = threading.local()
    start_t = time.monotonic()
    last_log_t = start_t
    last_log_bytes = completed_bytes
    session_new_bytes = 0
    first_logged = False

    def get_session() -> requests.Session:
        sess = getattr(tls, "session", None)
        if sess is None:
            sess = requests.Session()
            sess.headers.update({"User-Agent": USER_AGENT})
            tls.session = sess
        return sess

    with open(part_path, "r+b") as fh:
        def fetch_chunk(idx: int) -> None:
            nonlocal completed_bytes, session_new_bytes, last_log_t, last_log_bytes, first_logged
            start, end = chunks[idx]
            expected_len = end - start + 1
            for attempt in range(1, max_retries + 1):
                received = 0
                try:
                    sess = get_session()
                    with sess.get(
                        spec.url,
                        headers={"Range": f"bytes={start}-{end}"},
                        stream=True,
                        timeout=(30, 120),
                        allow_redirects=True,
                    ) as resp:
                        if resp.status_code != 206:
                            raise RuntimeError(f"Expected 206 Partial Content for range {start}-{end}, got {resp.status_code}")
                        pos = start
                        for block in resp.iter_content(chunk_size=chunk_bytes):
                            if not block:
                                continue
                            with file_lock:
                                fh.seek(pos)
                                fh.write(block)
                                pos += len(block)
                                received += len(block)
                                completed_bytes += len(block)
                                session_new_bytes += len(block)
                                now = time.monotonic()
                                elapsed = now - start_t
                                should_log = (not first_logged and elapsed >= 8.0) or (
                                    completed_bytes - last_log_bytes >= 50 * 1024 * 1024
                                ) or ((now - last_log_t) >= 15.0)
                                if should_log:
                                    rate = session_new_bytes / max(elapsed, 1e-3) / (1024 * 1024)
                                    pct = completed_bytes * 100.0 / total_bytes
                                    print(
                                        f"[{spec.key}] {completed_bytes / (1024 ** 2):.1f} / "
                                        f"{total_bytes / (1024 ** 2):.1f} MB ({pct:.1f}%) "
                                        f"at {rate:.2f} MB/s ({range_workers} streams)",
                                        flush=True,
                                    )
                                    last_log_bytes = completed_bytes
                                    last_log_t = now
                                    first_logged = True
                        if received != expected_len:
                            raise RuntimeError(f"Short read for chunk {idx}: got {received} bytes, expected {expected_len}")
                    with file_lock:
                        fh.flush()
                        done[idx] = True
                        _save_state_atomic(state_path, state)
                    return
                except Exception as exc:
                    if attempt == max_retries:
                        raise RuntimeError(f"Chunk {idx} ({start}-{end}) failed after {max_retries} tries: {exc}") from exc
                    with file_lock:
                        completed_bytes -= received if "received" in locals() else 0
                        session_new_bytes -= received if "received" in locals() else 0
                    time.sleep(min(15, 2 ** attempt))

        with ThreadPoolExecutor(max_workers=range_workers) as pool:
            futs = [pool.submit(fetch_chunk, i) for i in pending]
            for fut in as_completed(futs):
                fut.result()


def download_dataset(
    spec: DatasetSpec,
    work_dir: Path,
    max_retries: int = 6,
    chunk_bytes: int = 1024 * 1024,
    allow_in_repo: bool = False,
    range_workers: int = DEFAULT_RANGE_WORKERS,
    min_multipart_bytes: int = MIN_MULTIPART_BYTES,
    chunk_span: int = RANGE_CHUNK_BYTES,
) -> dict:
    """Resumably downloads and validates [spec] under `<work_dir>/raw/<zip_name>`."""
    if not allow_in_repo and is_inside_git_repo(work_dir):
        raise ValueError(f"Refusing to download dataset into git repo: {work_dir}")

    raw_dir = work_dir / "raw"
    raw_dir.mkdir(parents=True, exist_ok=True)
    zip_path = raw_dir / spec.zip_name
    part_path = raw_dir / f"{spec.zip_name}.part"
    state_path = Path(f"{part_path}.json")

    if zip_path.exists():
        try:
            meta = verify_zip_archive(zip_path, spec.sha256_expected)
            print(f"[{spec.key}] already verified ({meta['zip_bytes'] / (1024 ** 2):.1f} MB)", flush=True)
            return meta
        except Exception as exc:
            print(f"[{spec.key}] existing archive invalid ({exc}); re-downloading", flush=True)
            zip_path.unlink(missing_ok=True)

    supports_range, total_bytes = (
        _probe_range_support(spec.url) if range_workers > 1 else (False, None)
    )
    use_multipart = supports_range and total_bytes is not None and total_bytes >= min_multipart_bytes

    last_err: Exception | None = None
    for attempt in range(1, max_retries + 1):
        try:
            print(f"[{spec.key}] download attempt {attempt}/{max_retries} -> {zip_path}", flush=True)
            if use_multipart and total_bytes is not None:
                _stream_multipart_to_part(
                    spec,
                    part_path,
                    total_bytes=total_bytes,
                    range_workers=range_workers,
                    chunk_bytes=chunk_bytes,
                    max_retries=max_retries,
                    chunk_span=chunk_span,
                )
            else:
                _stream_to_part(spec, part_path, chunk_bytes)
            meta = verify_zip_archive(part_path, spec.sha256_expected)
            state_path.unlink(missing_ok=True)
            os.replace(part_path, zip_path)
            print(
                f"[{spec.key}] verified {meta['zip_bytes'] / (1024 ** 2):.1f} MB "
                f"({meta['entry_count']} entries, sha256={meta['sha256'][:12]}...)",
                flush=True,
            )
            return meta
        except Exception as exc:
            last_err = exc
            if isinstance(exc, zipfile.BadZipFile) or "SHA-256 mismatch" in str(exc):
                part_path.unlink(missing_ok=True)
                state_path.unlink(missing_ok=True)
            wait_s = min(60, 2 ** attempt)
            print(f"[{spec.key}] attempt {attempt} failed: {exc}; retrying in {wait_s}s", flush=True)
            time.sleep(wait_s)

    raise RuntimeError(f"Failed downloading {spec.key} after {max_retries} attempts: {last_err}")


def extract_dataset(spec: DatasetSpec, work_dir: Path, allow_in_repo: bool = False) -> Path:
    """Safely extracts verified archive `<work_dir>/raw/<zip_name>` to `<work_dir>/<subdir>`."""
    if not allow_in_repo and is_inside_git_repo(work_dir):
        raise ValueError(f"Refusing to extract dataset inside git repo: {work_dir}")

    zip_path = work_dir / "raw" / spec.zip_name
    dest_dir = (work_dir / spec.subdir).resolve()
    marker = dest_dir / ".extracted.ok"
    if marker.exists():
        print(f"[{spec.key}] already extracted -> {dest_dir}", flush=True)
        return dest_dir

    dest_dir.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(zip_path, "r") as zf:
        for info in zf.infolist():
            member_path = (dest_dir / info.filename).resolve()
            if member_path != dest_dir and dest_dir not in member_path.parents:
                raise RuntimeError(f"Unsafe zip member path escapes target dir: {info.filename}")
        zf.extractall(dest_dir)

    marker.write_text(f"{spec.key} extracted cleanly\n", encoding="utf-8")
    print(f"[{spec.key}] extracted -> {dest_dir}", flush=True)
    return dest_dir


def write_manifest(work_dir: Path, entries: dict[str, dict]) -> Path:
    manifest_path = work_dir / "dataset-manifest.json"
    merged: dict[str, dict] = {}
    if manifest_path.exists():
        try:
            with open(manifest_path, encoding="utf-8") as f:
                existing = json.load(f)
            if isinstance(existing, dict) and isinstance(existing.get("datasets"), dict):
                merged.update(existing["datasets"])
        except (OSError, json.JSONDecodeError):
            pass
    merged.update(entries)
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump({"datasets": merged}, f, indent=2, sort_keys=True)
    return manifest_path
