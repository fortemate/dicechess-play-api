#!/usr/bin/env bash
# Check whether a pull request changes the resolved dicechess-rules version in build.sbt and,
# when it does, enforce that docs/src/content/docs/release-notes.md names both old and new values.
#
# Usage:
#   scripts/check-rules-version-notes.sh <base-ref> [head-ref]
set -euo pipefail

BASE_REF="${1:?usage: check-rules-version-notes.sh <base-ref> [head-ref]}"
HEAD_REF="${2:-HEAD}"
RELEASE_NOTES="docs/src/content/docs/release-notes.md"

extract_rules_version() {
  local ref="$1"
  local content
  content=$(git show "${ref}:build.sbt" 2>/dev/null) || return 1
  local val
  val=$(printf '%s\n' "$content" | sed -nE 's/.*"dicechess-rules"[[:space:]]*%+[[:space:]]*"([^"]+)".*/\1/p' | head -n 1)
  if [ -z "$val" ] && printf '%s\n' "$content" | grep -Eq '"dicechess-rules"[[:space:]]*%+[[:space:]]*DiceChessRulesVersion([^A-Za-z0-9_]|$)'; then
    val=$(printf '%s\n' "$content" | sed -nE 's/^[[:space:]]*val[[:space:]]+DiceChessRulesVersion([[:space:]]*:[[:space:]]*String)?[[:space:]]*=[[:space:]]*"([^"]+)".*/\2/p' | head -n 1)
  fi
  printf '%s' "$val"
}

escape_regex() {
  printf '%s' "$1" | sed -E 's/[.[{}()*+?^$|\\]/\\&/g'
}

contains_token() {
  local haystack="$1"
  local token="$2"
  local esc
  esc=$(escape_regex "$token")
  printf '%s\n' "$haystack" | grep -Eq "(^|[^0-9A-Za-z._-])${esc}($|[^0-9A-Za-z._-]|\.$|\.[^0-9A-Za-z])"
}

OLD_VERSION=$(extract_rules_version "$BASE_REF" || true)
NEW_VERSION=$(extract_rules_version "$HEAD_REF" || true)

if [ -z "$OLD_VERSION" ] || [ -z "$NEW_VERSION" ]; then
  echo "::error::rules-version check: could not determine dicechess-rules version in $BASE_REF or $HEAD_REF." >&2
  exit 1
fi

if [ "$OLD_VERSION" = "$NEW_VERSION" ]; then
  echo "rules-version check: DiceChessRulesVersion unchanged ($NEW_VERSION)"
  exit 0
fi

echo "rules-version check: DiceChessRulesVersion changed ($OLD_VERSION -> $NEW_VERSION)"

if ! git diff --name-only "$BASE_REF" "$HEAD_REF" -- "$RELEASE_NOTES" | grep -qx "$RELEASE_NOTES"; then
  echo "::error::$RELEASE_NOTES must be updated when DiceChessRulesVersion changes ($OLD_VERSION -> $NEW_VERSION). See contributor-docs/src/content/docs/rules-version-release.md." >&2
  exit 1
fi

ADDED_NOTES=$(git diff -U0 "$BASE_REF" "$HEAD_REF" -- "$RELEASE_NOTES" | grep -E '^\+' | grep -Ev '^\+\+\+' || true)
if ! contains_token "$ADDED_NOTES" "$OLD_VERSION" || ! contains_token "$ADDED_NOTES" "$NEW_VERSION"; then
  echo "::error::Added lines in $RELEASE_NOTES must name both the old ($OLD_VERSION) and new ($NEW_VERSION) rulesVersion values. See contributor-docs/src/content/docs/rules-version-release.md." >&2
  exit 1
fi

echo "rules-version check: $RELEASE_NOTES documents $OLD_VERSION -> $NEW_VERSION"
