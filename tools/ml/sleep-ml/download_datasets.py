#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-or-later
# Copyright (C) 2026 Selin and Heartline contributors
"""CLI to download, verify, and optionally extract open-access no-DUA sleep datasets."""

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path
import sys

from datasets import COMPACT_EXTRACT_KEYS, DATASETS, DEFAULT_RANGE_WORKERS, DatasetSpec, download_dataset, extract_dataset, write_manifest


def _resolve_datasets(names: list[str]) -> list[DatasetSpec]:
    if not names or "all" in names:
        return list(DATASETS.values())
    unknown = [n for n in names if n not in DATASETS]
    if unknown:
        raise SystemExit(f"Unknown dataset key(s): {unknown}. Valid keys: {list(DATASETS)}")
    return [DATASETS[n] for n in names]


def _resolve_extract_keys(values: list[str], selected: list[DatasetSpec]) -> set[str]:
    if not values or values == ["none"]:
        return set()
    if values == ["all"]:
        return {s.key for s in selected}
    if values == ["compact"]:
        return {s.key for s in selected if s.key in COMPACT_EXTRACT_KEYS}
    return {v for v in values if v in {s.key for s in selected}}


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Download open-access no-DUA sleep datasets outside the repository.")
    parser.add_argument("--work-dir", type=Path, required=True, help="External directory for raw zips and extracted datasets.")
    parser.add_argument("--datasets", nargs="+", default=["all"], help="Dataset keys or 'all'.")
    parser.add_argument(
        "--extract",
        nargs="+",
        default=["compact"],
        help="'none', 'compact' (mmash, sleep-accel, newcastle), 'all', or explicit dataset keys.",
    )
    parser.add_argument("--workers", type=int, default=3, help="Maximum concurrent archive downloads.")
    parser.add_argument(
        "--range-workers",
        type=int,
        default=DEFAULT_RANGE_WORKERS,
        help="Parallel HTTP Range connections per large range-capable archive (set 1 to disable).",
    )
    parser.add_argument("--max-retries", type=int, default=12, help="Maximum retry attempts per dataset.")
    parser.add_argument("--allow-in-repo", action="store_true", help="Allow work_dir inside git tree (tests only).")
    args = parser.parse_args(argv)

    specs = _resolve_datasets(args.datasets)
    extract_keys = _resolve_extract_keys(args.extract, specs)
    work_dir = args.work_dir.resolve()

    results: dict[str, dict] = {}
    errors: dict[str, Exception] = {}

    with ThreadPoolExecutor(max_workers=max(1, args.workers)) as pool:
        futs = {
            pool.submit(
                download_dataset,
                spec,
                work_dir,
                max_retries=max(1, args.max_retries),
                allow_in_repo=args.allow_in_repo,
                range_workers=args.range_workers,
            ): spec
            for spec in specs
        }
        for fut in as_completed(futs):
            spec = futs[fut]
            try:
                meta = fut.result()
                results[spec.key] = {
                    "title": spec.title,
                    "license": spec.license_name,
                    "url": spec.url,
                    "zip_path": str(work_dir / "raw" / spec.zip_name),
                    "status": "verified",
                    "extracted": False,
                    **meta,
                }
            except Exception as exc:
                errors[spec.key] = exc
                results[spec.key] = {
                    "title": spec.title,
                    "license": spec.license_name,
                    "url": spec.url,
                    "zip_path": str(work_dir / "raw" / spec.zip_name),
                    "status": "incomplete",
                    "error": str(exc),
                    "extracted": False,
                }
                print(f"[{spec.key}] ERROR: {exc}", file=sys.stderr, flush=True)

    for spec in specs:
        if spec.key in extract_keys and spec.key not in errors:
            dest = extract_dataset(spec, work_dir, allow_in_repo=args.allow_in_repo)
            results[spec.key]["extracted"] = True
            results[spec.key]["extract_dir"] = str(dest)

    manifest_path = write_manifest(work_dir, results)
    print(f"\nManifest written -> {manifest_path}")
    for key in [s.key for s in specs]:
        r = results[key]
        if r.get("status") == "verified":
            print(
                f"  {key:12s} | {r['zip_bytes'] / (1024 ** 2):8.1f} MB zip | "
                f"{r['uncompressed_bytes'] / (1024 ** 3):6.2f} GB raw | "
                f"{r['entry_count']:6d} files | extracted={r['extracted']}"
            )
        else:
            print(f"  {key:12s} | INCOMPLETE: {r.get('error', 'unknown error')}")
    return 1 if errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
