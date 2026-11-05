"""Read-only verification for a manifested TServer release candidate."""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from release_common import ReleaseError, verify_package


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description=(
            "Verify every packaged file against release-manifest.json and check key ABI entries. "
            "This command only reads files."
        )
    )
    parser.add_argument("package", type=Path, help="Candidate directory or its tserver/ package root.")
    parser.add_argument(
        "--check-source",
        type=Path,
        nargs="?",
        const=Path("."),
        help="Also require the current Git worktree's commit, dirty state, and source fingerprint to match.",
    )
    parser.add_argument("--json", action="store_true", help="Print a JSON verification result.")
    args = parser.parse_args(argv)

    try:
        result = verify_package(args.package, args.check_source)
    except ReleaseError as error:
        print(f"ERROR: {error}", file=sys.stderr)
        return 1
    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2, sort_keys=True))
    else:
        print(f"OK: verified {result['fileCount']} files ({result['jarCount']} JARs)")
        print(f"Package: {result['packageRoot']}")
        source = result["source"]
        print(
            f"Source:  commit={source['commit']} dirty={str(source['dirty']).lower()} "
            f"fingerprint={source['contentFingerprint']['sha256']}"
        )
        print(
            f"API:     {result['apiLevel']['minimum']}..{result['apiLevel']['current']} "
            f"(abi checks passed)"
        )
        if result["sourceCheck"] is not None:
            print(
                "Source check: MATCH "
                f"commit={result['sourceCheck']['commit']} "
                f"dirty={str(result['sourceCheck']['dirty']).lower()}"
            )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
