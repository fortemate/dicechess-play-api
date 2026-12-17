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

## Rules version changes

Whenever a Play API release changes the resolved `dicechess-rules` version (`rulesVersion` served by `GET /health` and carried in game states), the release notes entry for that release **must** state:

1. **Old and new `rulesVersion`** (for example, `0.19.1` -> `0.19.2`); a PR that changes `DiceChessRulesVersion` in `build.sbt` is blocked in CI until this page names both values.
2. **Turn legality impact** per served preset (`dice-chess`, `opening-pawn`, `dice-chess-960`, `opening-pawn-960`), linking to the `dicechess-rules` / `dicechess-engine` release notes.
3. **Client guidance** for bots that compute turns locally: confirm bundled rules compatibility, enable `GET /games/{id}/moves` fallback on version mismatch or rejection, or align bot releases before production promotion.

### `dicechess-rules` `0.19.1` -> `0.19.2` (shipped in Play API `0.19.2` dependency update, PR `#366`)

- **Previous version:** `0.19.1` -> **Current version:** `0.19.2` ([`dicechess-engine` releases](https://github.com/fortemate/dicechess-engine/releases)).
- **Turn legality:** No breaking turn-legality changes to served presets beyond the engine `0.19.2` maintenance update; locally computing bots pinning `0.19.1` will see `rulesVersion: "0.19.2"` on `GET /health` and game states and should fall back to `GET /games/{id}/moves` unless upgraded to `0.19.2` or declared equivalent.

### `dicechess-rules` `0.19.2` -> `0.19.3` (shipped in Play API `0.19.3` dependency update, PR `#373`)

- **Previous version:** `0.19.2` -> **Current version:** `0.19.3` ([`dicechess-engine` releases](https://github.com/fortemate/dicechess-engine/releases)).
- **Turn legality:** No breaking turn-legality changes to served presets (`dice-chess`, `opening-pawn`, `dice-chess-960`, `opening-pawn-960`); the engine `0.19.3` update adds Chess960 support in starter bot searches and documents Random King Capture, neither of which changes legal turn generation. Locally computing bots pinning `0.19.2` will see `rulesVersion: "0.19.3"` on `GET /health` and game states and should fall back to `GET /games/{id}/moves` unless upgraded to `0.19.3` or declared equivalent.
