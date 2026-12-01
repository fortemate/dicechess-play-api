---
title: Release Notes
description: Bot API changes and migration instructions.
---

## v1.0.0

### Inline legal-move trees removed

[`GET /games/{id}/moves`](../reference/rest/#get-legal-moves) is the single source of the complete legal-turn tree. It is public and never capped; bots can continue to play without linking a rules engine.

Snapshots, webhook state, and `DiceRolled` events omit the inline `legalMoves` field.
Remove `PLAY_MAX_INLINE_TURN_PATHS` from the server configuration. Bots that rely on the Java Bot Runtime
for move retrieval need Runtime 3.0.0 with `withLegalMovesFetch()` enabled.

On each pending turn belonging to your seat, fetch `GET /games/{id}/moves`, check that its `version` and `dfen` match the roll you are answering, and choose a root-to-leaf path from its `legalMoves`. Refresh the state on a mismatch. If `dicePending` is false or the endpoint tree is `{}`, submit nothing.

Update polling, streaming, and webhook clients to use this endpoint regardless of the inline fields. Clients that compute turns locally must compare the server's `rulesVersion` with their bundled rules and fetch the authoritative tree when the version is absent or differs, or when the server refuses a locally computed turn.
