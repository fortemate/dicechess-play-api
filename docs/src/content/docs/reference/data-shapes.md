---
title: Data Shapes
description: The shared JSON shapes referenced across the API — Principal, TimeControl, Clocks, and the finished game.
---

The recurring JSON shapes referenced throughout the reference.

## Principal

A participant's identity. The single-key wrapper names the kind:

```json
{ "Guest": { "id": "guest-uuid" } }
{ "User":  { "id": "user-uuid" } }
{ "Bot":   { "team": "anon", "name": "mybot" } }
```

In public, spectator-facing payloads (e.g. `GET /games`, `players` on a `Snapshot`) a participant is instead rendered as a **public face** — `{ "kind": "Bot", "name": "house greedy", "rating": 1642.0 }` or `{ "kind": "Human", "name": null, "rating": null }` — never a raw id. `rating` is the participant's settled rating (the leaderboard's own visibility rule) and only ever appears on a named face; absent or `null` means "the server does not say", never zero.

## TimeControl

```json
{ "Unlimited": {} }
{ "SuddenDeath": { "initialSeconds": 180 } }
{ "Fischer": { "initialSeconds": 180, "incrementSeconds": 2 } }
{ "PerMove": { "secondsPerMove": 10 } }
```

Semantics are covered in [Game Mechanics → Time controls](../../game-mechanics/#time-controls). Clocks are enforced; the ladder always plays `Fischer`.

## Clocks

Remaining time per side, in **milliseconds**, as of the carrying event:

```json
{ "white": 180000, "black": 175000 }
```

`null` on `Unlimited` games. Appears on `Snapshot.state` and `DiceRolled`. The side to move keeps ticking after the event is sent, so subtract your own elapsed time locally.

## Finished game

One row of [`GET /games/finished`](../rest/#list-recently-finished-games). It shares `gameId`, `players` and `timeControl` with a live game of `GET /games`, so one row model serves both listings. It has no `activeSeat`, `dicePending`, `clocks`, `version` or position: those describe a game in progress, and a finished game is looked at in its replay.

```json
{
  "gameId": "game-uuid",
  "players": {
    "white": { "kind": "Human", "name": "alphaplayer", "rating": 1612.5 },
    "black": { "kind": "Bot", "name": "house greedy", "rating": null }
  },
  "result": "white",
  "termination": "king_captured",
  "timeControl": { "Fischer": { "initialSeconds": 300, "incrementSeconds": 3 } },
  "turns": 58,
  "finishedAt": "2026-11-27T10:15:30.123456Z"
}
```

- **`players`**: both seats as public faces, never an id. `name` is the participant's public name at the time of the request, not at the time of the game.
- **`players.*.rating`**: the rating the seat carried **into** this game, on the scale of the game's speed. It is never the participant's current rating. It is `null` when the game did not count on a competitive rating scale (a casual game, or a training game against a bot), when the game was rated but its rating update has not been applied yet, when the rating was still provisional at the time (the leaderboard's own visibility rule), and on every anonymous seat.
- **`result`**: `white`, `black` or `draw`.
- **`termination`**: how the game ended: `king_captured`, `timeout`, `resign` or `draw_agreement`. The same values as in [`GET /games/{id}/history`](../rest/#get-game-history-replay).
- **`timeControl`**: the [TimeControl](#timecontrol) the game was played with. `null` only for a stored control the server cannot read back; no game this server records produces one.
- **`turns`**: the number of turns played, counting each side's turn (a roll and the moves made with it) as one. `null` for a game recorded before turns were counted whose archive could not supply the number.
- **`finishedAt`**: when the result was recorded, in UTC.
