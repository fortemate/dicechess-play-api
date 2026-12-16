---
title: Releasing a rulesVersion Change
description: Explicit procedure for reviewing, releasing, verifying, and rolling back a change to the served dicechess-rules version.
---

Because `GET /health` and every game state carry the resolved `rulesVersion` (generated from `DiceChessRulesVersion` in `build.sbt`), a change to that version affects every locally computing bot that compares its bundled rules version against the server. A bot without a `GET /games/{id}/moves` fallback stops playing until it is updated or its operator declares equivalence.

House-bot operators follow their parallel private procedure under the section **"Rules Version Changes"** in the private house-bot deployment guide.

## 1. Before merging the dependency bump

1. **Expect CI enforcement:** When `DiceChessRulesVersion` changes in `build.sbt` (including grouped Dependabot updates), `.github/workflows/rules-version-guard.yaml` runs `scripts/check-rules-version-notes.sh` and fails until `docs/src/content/docs/release-notes.md` documents the change.
2. **Inspect upstream legality changes:** Review the `dicechess-rules` / `dicechess-engine` release notes between the old and new versions and determine whether legal turn generation changes for any served preset (`dice-chess`, `opening-pawn`, `dice-chess-960`, `opening-pawn-960`).
3. **Update `docs/src/content/docs/release-notes.md`:** Add an entry naming both the **old** and **new** `rulesVersion`, stating whether turn legality changes for each served preset (linking the rules library release notes), and stating the required action for locally computing clients.
4. **Coordinate house-bot readiness:** Notify operators before production promotion so they can execute their **"Rules Version Changes"** procedure in the private house-bot deployment guide (upgrading pinned bots or validating compatibility).

## 2. Releasing and verifying production

1. Tag and release through the standard release workflow once the PR passes CI and review.
2. After deployment/promotion completes, run `scripts/post-deploy-check.sh` pinning **both** the server release tag (which already includes the leading `v`, for example `v1.2.3`) and the expected `rulesVersion`:

```bash
BASE_URL=https://api.fortemate.com \
  EXPECT_VERSION=<release-tag> \
  EXPECT_RULES_VERSION=<new-rules-version> \
  scripts/post-deploy-check.sh
```

3. Confirm `GET /health` reports `"status": "ok"` and `"rulesVersion": "<new-rules-version>"`. Without `EXPECT_RULES_VERSION`, the script still prints the live `rulesVersion` and fails if it is missing or empty.

## 3. Rollback

If locally computing house bots or external clients fail compatibility after deployment:

1. Promote the previous verified Play API container image tag (serving the prior `rulesVersion`).
2. Re-run `scripts/post-deploy-check.sh` with `EXPECT_VERSION` and `EXPECT_RULES_VERSION` set to the rollback versions and confirm `GET /health` and catalog/bot checks pass.
3. Update `docs/src/content/docs/release-notes.md` if the rollback supersedes the announced version.
