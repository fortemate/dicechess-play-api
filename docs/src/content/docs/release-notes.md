---
title: Release Notes
description: Bot API changes and migration instructions.
---

## v1.0.0 (upcoming)

### Inline legal-move trees removed

[`GET /games/{id}/moves`](../reference/rest/#get-legal-moves) is the single source of the complete legal-turn tree. It is public and never capped; bots can continue to play without linking a rules engine.

Snapshots, webhook state, and `DiceRolled` events omit the inline `legalMoves` field.
Remove `PLAY_MAX_INLINE_TURN_PATHS` from the server configuration. Bots that rely on the Java Bot Runtime
for move retrieval need Runtime 3.0.0 with `withLegalMovesFetch()` enabled.

On a pending turn belonging to your seat, fetch `GET /games/{id}/moves`. Use the tree only if its `version` and `dfen` match the pending state and `dicePending` is `true`. Refresh the state on a mismatch. Skip submission if the tree is unavailable. An empty tree for the same pending roll means the server handles the forced pass.

Update and deploy clients that rely on the server's tree before switching the server to `v1.0.0`. During rollout, clients should accept both an omitted field and an explicit `null`. Clients that compute turns locally must compare the server's `rulesVersion` with their bundled rules and fetch the authoritative tree when the version is absent or differs, or when the server refuses a locally computed turn.
