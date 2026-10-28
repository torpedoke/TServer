#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
TMP_ROOT="${TMPDIR:-/tmp}"
BUILD_DIR="$(mktemp -d "$TMP_ROOT/tsw-preflight-test.XXXXXX")"

cleanup() {
  case "$BUILD_DIR" in
    "$TMP_ROOT"/tsw-preflight-test.*)
      rm -rf -- "$BUILD_DIR"
      ;;
    *)
      printf 'Refusing to clean unexpected test directory: %s\n' "$BUILD_DIR" >&2
      ;;
  esac
}
trap cleanup EXIT

javac --release 17 -encoding UTF-8 -d "$BUILD_DIR" \
  "$SCRIPT_DIR/SearchWithdrawMigrationPreflight.java" \
  "$SCRIPT_DIR/SearchWithdrawMigrationPreflightTest.java"

java -Dfile.encoding=UTF-8 -cp "$BUILD_DIR" SearchWithdrawMigrationPreflightTest
