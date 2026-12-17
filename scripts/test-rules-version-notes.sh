#!/usr/bin/env bash
# Self-contained tests for scripts/check-rules-version-notes.sh.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SCRIPT="$REPO_ROOT/scripts/check-rules-version-notes.sh"

TMPDIR_ROOT="$(mktemp -d)"
cleanup() {
  rm -rf "$TMPDIR_ROOT"
}
trap cleanup EXIT

init_fixture_repo() {
  local dir="$1"
  mkdir -p "$dir/docs/src/content/docs"
  git -C "$dir" init -q
  git -C "$dir" config user.email "test@example.com"
  git -C "$dir" config user.name "Test Runner"
  cat >"$dir/build.sbt" <<'EOF'
val DiceChessRulesVersion = "0.19.1"
libraryDependencies += "com.fortemate" %% "dicechess-rules" % DiceChessRulesVersion
EOF
  cat >"$dir/docs/src/content/docs/release-notes.md" <<'EOF'
---
title: Release Notes
---

Initial notes.
EOF
  git -C "$dir" add build.sbt docs/src/content/docs/release-notes.md
  git -C "$dir" commit -q -m "base"
}

run_case() {
  local name="$1"
  local expected_rc="$2"
  local dir="$TMPDIR_ROOT/$name"
  init_fixture_repo "$dir"

  case "$name" in
    unchanged)
      echo "# comment" >>"$dir/build.sbt"
      ;;
    bump-without-notes)
      sed -i 's/0.19.1/0.19.2/' "$dir/build.sbt"
      ;;
    bump-missing-old)
      sed -i 's/0.19.1/0.19.2/' "$dir/build.sbt"
      printf '\nUpdated rulesVersion to `0.19.2`.\n' >>"$dir/docs/src/content/docs/release-notes.md"
      ;;
    bump-documented)
      sed -i 's/0.19.1/0.19.2/' "$dir/build.sbt"
      printf '\nUpdated `rulesVersion` from `0.19.1` to `0.19.2`.\n' >>"$dir/docs/src/content/docs/release-notes.md"
      ;;
    bump-documented-sentence-period)
      sed -i 's/0.19.1/0.19.2/' "$dir/build.sbt"
      printf '\nUpdated rulesVersion from 0.19.1 to 0.19.2.\n' >>"$dir/docs/src/content/docs/release-notes.md"
      ;;
    bump-inline-literal-without-notes)
      sed -i 's/% DiceChessRulesVersion/% "0.19.2"/' "$dir/build.sbt"
      ;;
    unreadable-version)
      printf 'val Unrelated = "1"\n' >"$dir/build.sbt"
      ;;
    *)
      echo "unknown case $name" >&2
      exit 1
      ;;
  esac

  git -C "$dir" add build.sbt docs/src/content/docs/release-notes.md
  git -C "$dir" commit -q -m "$name"

  local rc=0
  (cd "$dir" && bash "$SCRIPT" HEAD~1 HEAD) >/dev/null 2>&1 || rc=$?
  if [ "$rc" -ne "$expected_rc" ]; then
    echo "FAIL [$name]: expected exit $expected_rc, got $rc" >&2
    exit 1
  fi
  echo "PASS [$name]"
}

run_case unchanged 0
run_case bump-without-notes 1
run_case bump-missing-old 1
run_case bump-documented 0
run_case bump-documented-sentence-period 0
run_case bump-inline-literal-without-notes 1
run_case unreadable-version 1
echo "All check-rules-version-notes tests passed."
