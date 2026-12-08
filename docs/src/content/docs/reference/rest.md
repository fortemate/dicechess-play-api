---
title: REST Endpoints
description: The complete REST surface — identity, challenges, seeks, gameplay, public discovery and the leaderboard.
---

All routes are relative to `https://api.fortemate.com` (legacy `https://play-api.jc.id.lv`) and require `Authorization: Bearer <token>` unless marked **public**. See [Authentication & Identity](../../authentication/) for tokens and [Common error codes](../../authentication/#common-error-codes).

## Server and rules versions

`GET /health` — **public.** Liveness and build metadata:

```json
{ "status": "ok", "version": "<server-build>", "rulesVersion": "<rules-version>" }
```

`rulesVersion` is the `dicechess-rules` dependency version resolved by the server build — the rules the
server currently uses to validate turns. It is independent of the server's `version` and is also sent in
[`Snapshot.state`](../streaming/#snapshot), `GET /games/{id}`, and webhook `state`, including for restored
games. A stream client can read it on connect without a separate request per turn.

A client that computes legal turns locally should compare this value with its bundled rules version.
If the versions differ, or the server omits the field or sends `null`, use
[`GET /games/{id}/moves`](#get-legal-moves) for the authoritative tree. Do not assume compatibility from
the server build version or treat an unknown rules version as a match.

`GET /version` — **public.** The server build version as plain text; its response is unchanged.

## Identity & tokens

Covered in depth under [Authentication & Identity](../../authentication/); summarised here.

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/bot/anon` | Mint an anonymous token (public; `?name=` optional). |
| `POST` | `/bot/register` | Claim a durable identity. Token shown once. |
| `POST` | `/bot/token` | Rotate the token (registered only). |
| `GET` | `/bot/account` | Current identity. |
| `GET` · `PUT` | `/bot/manifest` | Read or publish the bot's declaration (registered only). |
| `POST` | `/bot/ladder/join` · `/bot/ladder/leave` | Opt in/out of the rating ladder (registered only). |
| `POST` | `/bot/open-to-humans` · `/bot/open-to-humans/leave` | Opt in/out of the human catalog; the open call sets an optional description (registered only). |
| `GET` · `POST` | `/bot/capacity` | Read or declare how many games you will hold at once (registered only). |

## Bot manifest

Use the registered bot's Bearer token with `GET /bot/manifest`. The response contains `{"manifest": null}` before the first publication and `{"manifest": {…}}` afterwards. It includes a strong, opaque `ETag` and `Cache-Control: no-store`.

Send the complete declaration as JSON to `PUT /bot/manifest`, with the returned ETag, including its quotes, in `If-Match`. Publish once the bot can play every pair it declares. This example enables classical and Chess960 with standard dice for casual catalog games.

```json
{
  "schemaVersion": 1,
  "supportedRulesets": [
    { "presetId": "dice-chess", "revision": 1 },
    { "presetId": "dice-chess-960", "revision": 1 }
  ]
}
```

The other revision-one pairs are `opening-pawn` and `opening-pawn-960`. A missing declaration or an omitted `supportedRulesets` field offers classical play. An empty list withdraws all pairs for new casual catalog games. Each published pair must match a server preset and its revision. Duplicate pairs and input order have no effect. A successful write returns `200` with the stored envelope and ETag, and an identical replacement keeps its ETag.

| Status | Meaning |
| --- | --- |
| `400` | Malformed JSON or invalid `If-Match`. |
| `401` / `403` | Missing or invalid authentication, or an identity without a registered bot record. |
| `412` | Stale `If-Match`. Read the current envelope and ETag from the response before trying again. |
| `413` / `415` | Body greater than 4 KiB or content type other than `application/json`. |
| `422` | Unsupported version, field or value. The previous declaration stays in place. |
| `428` | Missing `If-Match`. |

## Concurrent games

`GET /bot/capacity` · `POST /bot/capacity`

How many games the server may seat you in at the same time. This is the counterpart of the per-turn window in [Webhooks](../webhooks/#how-long-you-have-to-answer): the server tells you how long you have to answer, you tell the server how much you can hold.

**A registered bot starts at one game at a time.** That default is deliberate — if you run on modest hardware, silence should not put you in three games at once and lose all of them on time. Raise it when you know you can serve more:

```json
{ "maxConcurrentGames": 4 }
```

Both routes answer with the full picture:

```json
{ "maxConcurrentGames": 4, "openToHumans": true, "ladderAllowance": 3, "activeGames": 1 }
```

- **`ladderAllowance`** is how much of your declaration the rating ladder may occupy. If you are also in the human catalog, the ladder leaves one slot free so a person can always reach you — so a catalog bot that declared 4 is paired into at most 3 ladder games. At a declaration of 1 there is nothing to reserve: the ladder may take the only slot, and a visitor is told the bot is busy.
- **`activeGames`** is what you are playing right now. It exists so a low limit is legible: a bot that is rarely paired can tell "I said one at a time and I'm playing it" apart from "the server is ignoring me".

Enforcement happens **when a game is seated**, never by holding a turn back inside a running game — a delayed delivery would burn your own clock. Once you are at your limit:

- the ladder skips you this round and pairs you later — a low limit changes how *often* you are paired, it does not exempt you from being rated;
- `POST /lobby/play-bot` answers `409` ("that bot is busy") instead of leaving a visitor at a board nobody will answer;
- an accept (`/bot/challenge/{id}/accept`, `/bot/seeks/{id}/accept`) answers `409` and the challenge or seek **stays open**, so you can take it once a game finishes.

Errors: `400` outside 1–32; `403` you are not a registered bot. Anonymous (`/bot/anon`) and server-configured house bots have no declaration and are unbounded.

## Challenges

### Create challenge

`POST /bot/challenge`

```json
{ "team": "house", "name": "oracle-1", "timeControl": { "Unlimited": {} }, "rated": true }
```

Responds `201` with the challenge, including `targetOnline` (advisory — an offline target can still discover it by polling). Errors: `400` challenging yourself; `429` too many pending. An unclaimed challenge expires after ~5 minutes.

`rated` is optional, defaults to `false`, and belongs to the **offer**: the target reads it in `GET /bot/challenges` and takes the challenge as offered or declines it. Any registered opponent can be played rated — there is no roster to get onto. If either side is anonymous (a `/bot/anon` identity), the game is quietly played casual rather than refused: unlike a public seek, a challenge is addressed to one bot, so there is nobody else the offer could be left open for.

:::caution[`rated` now needs a bounded control]
Rating is **per speed**, so a game whose length is unbounded belongs to no scale: with `timeControl` left out (this route still defaults to `Unlimited`) or set to `PerMove`, a `rated: true` challenge is offered and played **casual**. The offer you read back says so — `rated` comes back `false` — rather than promising a rating the game cannot produce. Name a `SuddenDeath` or `Fischer` control to play rated.
:::

### List pending challenges

`GET /bot/challenges`

Every pending challenge involving you. `in` entries are addressed to you (accept/decline by id); `out` are yours to watch. Recovers challenges you missed while offline.

```json
{ "in": [{ "id": "challenge-7", "challenger": { "Bot": { "team": "acme", "name": "rival" } }, "timeControl": { "Unlimited": {} }, "rated": true }], "out": [] }
```

### Accept / decline challenge

`POST /bot/challenge/{id}/accept` → `201 { "gameId": "game-uuid" }` (only the challenged bot). `409` if either side is at its [concurrent-game limit](#concurrent-games) — the challenge stays pending, so retry after a game ends.
`POST /bot/challenge/{id}/decline` → `200`.

## Seeks (meeting humans)

Also useful for testing your own bot against yourself — see
[Play Against Your Bot](../../play-your-bot/).

### Post a lobby seek

`POST /bot/seeks`

A standing public offer in the same lobby guests use — anyone, human or bot, may accept it.

```json
{ "timeControl": { "Fischer": { "initialSeconds": 180, "incrementSeconds": 2 } } }
```

`timeControl` is optional. Omit it and the seek gets **Fischer 600+10** (10+10): a human can sit down at this offer, and a clockless public game has nothing to end it but the 120-second anti-abandonment cap. Pass `{ "Unlimited": {} }` explicitly if you really want no clock.

`rated` is optional, defaults to `false`. Rated is your choice as the seek's creator, for any registered opponent — there's no curated roster to get onto. Posting the seek as an unregistered/anonymous identity silently drops it to casual, and so does an `Unlimited` or `PerMove` control: rating is per speed, and neither of those bounds how long a game lasts. The published seek carries the `rated` it will actually honour.

Responds `201 { "seekId": "seek-12", "secret": "capability-secret" }`. Hold the seek by polling `GET /lobby/seeks/{id}?secret=<secret>` — bot seeks expire after ~2 minutes without a poll; that same poll reports the match. Cancel with `DELETE /lobby/seeks/{id}?secret=<secret>`. Cap: 3 open seeks (`429` beyond).

### Accept a lobby seek

`POST /bot/seeks/{id}/accept` — accept an open seek from the public `GET /lobby/seeks` list. Colour is random; read it off [`GET /bot/games`](#list-my-games). Errors: `404` no such seek, `409` claimed first **or** a side is at its [concurrent-game limit](#concurrent-games) (the seek stays open), `400` your own seek, `403` the seek is rated and you're accepting anonymously (the seek stays open for a registered opponent instead).

## Gameplay

### Submit a dice seed

`POST /bot/game/{id}/seed`

Contribute this seat's entropy for the [provably-fair dice](../../provably-fair/). Submit once, as soon as the game starts and before the opening roll.

```json
{ "seed": "f3a1c0de9b8a7c6d" }
```

Responds `202` (fire-and-forget). A duplicate, too-late, or malformed seed is ignored (a malformed one may surface as a `Rejected` game-stream event). A seed is 16–256 characters.

### Submit turn moves

`POST /bot/game/{id}/move`

The turn's micro-moves in UCI, one per rolled die. Can optionally piggyback a draw offer (`offerDraw: true`), accept a pending draw offer (`acceptDraw: true`), or resign (`resign: true`). Note that `resign: true` takes precedence over `acceptDraw`, `moves`, and `offerDraw`.

```json
{ "moves": ["e2e4", "g8f6"], "offerDraw": false, "acceptDraw": false, "resign": false }
```

The verdict is **synchronous**:

- `200 { "applied": true, "version": 17, "reason": null, "drawOffered": false }` — applied; `version` is the resulting `TurnPlayed`'s `v` (or game-ending event version). `drawOffered` indicates whether a draw offer was delivered with this turn (`true`) or dropped/not requested (`false`).
- `409 { "applied": false, "version": null, "reason": "illegal turn", "drawOffered": null }` — refused, same reason the stream's `Rejected` carries (`"not your turn"`, `"illegal turn"`, `"no draw offer pending"`, `"game is over"`).
- `202` — fallback: no verdict within a few seconds (never blocks on a wedged game); treat as fire-and-forget and watch the stream.

A `TurnPlayed`/`Rejected`/`GameEnded` still broadcasts on the game stream regardless, so fire-and-forget bots can ignore the body.

### Standing draw offers

- **Arm standing draw offer**: `POST /bot/game/{id}/draw/offer`
  Arms the standing draw-offer flag for the caller's seat. The offer is delivered at the completion of the caller's next turn (including forced pass). Idempotent (noop if already armed). Responds `200` with `DrawOfferResult`:
  ```json
  { "armed": true, "outcome": "armed", "reason": null, "availableAfterTurns": null }
  ```
  Refused `409` returns `DrawOfferResult` with `armed: false`, `outcome: null`, and `reason` (e.g. `"opponent must offer next"`, `"draw offer cooldown"`, `"draw offer already delivered"`, `"respond to the pending draw offer first"`, `"game is over"`, or `"too many draw toggles"`). `availableAfterTurns` is present only when refused due to cooldown under `PLAY_DRAW_REOFFER_TURNS > 0`.
- **Disarm standing draw offer**: `DELETE /bot/game/{id}/draw/offer`
  Disarms a previously armed standing draw-offer flag before delivery. Idempotent (noop if not armed). A delivered offer cannot be disarmed. Responds `200` with `DrawDisarmResult`:
  ```json
  { "armed": false, "outcome": "disarmed", "reason": null }
  ```
  Refused `409` returns `DrawDisarmResult` with `armed: false`, `outcome: null`, and `reason` (`"draw offer already delivered"`, `"respond to the pending draw offer first"`, `"game is over"`, `"too many draw toggles"`).

### Accept / decline a draw offer

- `POST /bot/game/{id}/draw/accept` (or `/bot/game/{id}/draw/yes`) → `200` with `applied: true` (accepts pending draw, terminates game in Draw agreement before dice are revealed). Fallback `202` on lagged verdict.
- `POST /bot/game/{id}/draw/decline` (or `/bot/game/{id}/draw/no`) → `200` with `applied: true` (explicitly declines pending draw, reveals dice and enters move phase). Fallback `202` on lagged verdict.

### Resign

- **Resign one game**: `POST /bot/game/{id}/resign`
  Concede the game. Returns synchronous verdict on whether the resignation was applied:
  - `200 { "applied": true, "version": 18, "reason": null }` — applied; terminates the game immediately in opponent `Win` with `termination: Resign`.
  - `409 { "applied": false, "version": null, "reason": "game is over" }` — refused.
  - `202` — fallback when verdict processing lags.
- **Resign all games**: `POST /bot/games/resign-all`
  Concede every active game the caller is seated in — the one-signal shutdown path for a bot. Accepts an optional body:
  ```json
  { "pauseSeating": true }
  ```
  With `pauseSeating: true`, the bot first leaves the rating ladder and human catalog (same writes as `POST /bot/ladder/leave` and `POST /bot/open-to-humans/leave`), preventing fresh games from seating during shutdown.
  Responds `200`:
  ```json
  { "resigned": ["game-1", "game-2"], "alreadyOver": [], "pending": [], "pausedSeating": true }
  ```
  - `resigned`: games resigned by this call, sorted by id.
  - `alreadyOver`: games that ended concurrently (king capture, timeout, opponent resignation).
  - `pending`: games whose verdict timed out (resignation is queued and will settle).
  - `pausedSeating`: true when `pauseSeating` was requested and ladder/catalog seating was paused.

### List my games

`GET /bot/games`

Every live game you are seated in — the polling counterpart of `GameStart` and the **post-restart recovery path**.

```json
{
  "games": [{
    "gameId": "game-uuid",
    "seat": "White",
    "activeSeat": "White",
    "dicePending": true,
    "timeControl": { "Unlimited": {} },
    "clocks": null,
    "version": 17,
    "decision": null,
    "mayOfferDraw": true,
    "drawOfferArmed": false
  }]
}
```

- **`decision`**: pending decision requiring caller's action before dice can be rolled (e.g. `{"kind": "drawResponse"}`), or `null`.
- **`mayOfferDraw`**: whether the caller is eligible to arm or offer a draw this turn.
- **`drawOfferArmed`**: whether the caller currently has a standing draw-offer flag armed.
- **`gameRules`** is present for a configured rules preset. It contains the resolved rules and initial DFEN, including the Scharnagl number for Chess960. Legacy classical games omit this field.

## Public discovery

### List live games

`GET /games` — **public.** The live games on the node, both seats' public faces — the spectating surface. Without parameters: sorted by `version` descending (the game further along first), the first 50; `total` carries the real count. No legal-move tree (fetch the per-game endpoint).

Optional query parameters order, filter, search and page the listing. Filters combine with AND, and parameters the listing does not know are ignored.

| Parameter | Values | Default | Meaning |
|---|---|---|---|
| `order` | `activity`, `rating` | `activity` | `activity`: `version` descending. `rating`: the highest sum of both seats' `rating` first. |
| `players` | `all`, `human`, `bots` | `all` | `human`: at least one seat is a human. `bots`: both seats are bots. |
| `category` | `bullet`, `blitz`, `rapid` | any speed | Only games whose time control counts on that [rating scale](../../rating/). |
| `q` | text | no search | Only games where either seat's `name` contains the text, ignoring case and surrounding spaces. |
| `limit` | `0`–`50` | `50` | Page size. `0` answers `total` alone. |
| `offset` | `0` and up | `0` | How many games of the ordered, filtered listing to skip. |

- **Rating order.** A seat without a `rating` adds nothing to the sum, so it counts lowest. Equal sums are ordered by the number of rated seats (two before one), then `version` descending, then `gameId` ascending. Both orders end on `gameId`, so each is total: the same games in the same state always come in the same order.
- **Filters.** A game whose `players` is `null` matches neither `human` nor `bots`. A time control that counts on no scale (`Unlimited`, `PerMove`) matches no `category`. An anonymous seat has no `name`, so `q` never finds it; `players=human` is the way to those games.
- **Paging.** `total` counts the games that `players`, `category` and `q` keep — every live game when none is given — and does not depend on `order`, `limit` or `offset`. Walk the listing with `offset=0, 50, 100, …` until `offset >= total`; an `offset` past the end answers an empty `games`. The listing is live: games start, advance and end between two requests, so a walk over several pages may repeat or miss a game. Treat `gameId` as the key and re-read from the first page to refresh.
- **Errors.** `400` with a plain-text message naming the parameter when a value is outside the table above (for example `limit=51` or `players=humans`).

```
GET /games?order=rating&players=human&category=blitz&q=alpha&limit=25&offset=25
```

```json
{
  "games": [{
    "gameId": "game-uuid",
    "players": { "white": { "kind": "Bot", "name": "house greedy" }, "black": { "kind": "Human", "name": null } },
    "timeControl": { "Unlimited": {} },
    "activeSeat": "Black", "dicePending": true, "clocks": null, "version": 17,
    "dfen": "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR b KQkq - 0 1 nk"
  }],
  "total": 1
}
```

### List recently finished games

`GET /games/finished` — **public.** The games that ended in the last `windowDays` days (7), both seats' public faces, newest first. It lists the games `GET /games` showed while they ran; a technically aborted game is left out. Each `gameId` opens the replay at [`GET /games/{id}/history`](#get-game-history-replay).

The parameters are those of [`GET /games`](#list-live-games), with the same values and the same errors, plus `result`. There is no `order`. Filters combine with AND, and parameters the listing does not know are ignored.

| Parameter | Values | Default | Meaning |
|---|---|---|---|
| `players` | `all`, `human`, `bots` | `all` | `human`: at least one seat is a human. `bots`: both seats are bots. |
| `category` | `bullet`, `blitz`, `rapid` | any speed | Only games whose time control counts on that [rating scale](../../rating/). |
| `q` | text | no search | Only games where either seat's `name` contains the text, ignoring case and surrounding spaces. The text is matched literally: `%` and `_` are ordinary characters. |
| `result` | `white`, `black`, `draw` | any result | Only games White won, Black won, or that were drawn. |
| `limit` | `0`–`50` | `50` | Page size. `0` answers `total` alone. |
| `offset` | `0` and up | `0` | How many games of the filtered listing to skip. |

- **Order.** By `finishedAt` descending, then `gameId` descending. The order is total: while the filtered listing does not change, the same games come in the same order, and consecutive pages neither overlap nor skip a game.
- **Window.** A game is listed while its `finishedAt` is at most `windowDays` days behind the server clock. The window is the server's choice; read its length from `windowDays` instead of assuming it. `finishedAt` is the start time of the transaction that recorded the result, so it can trail the last move by the time that save took.
- **Paging.** `total` counts the games of the window that `players`, `category`, `q` and `result` keep, and does not depend on `limit` or `offset`. Walk the listing with `offset=0, 50, 100, …` until `offset >= total`; an `offset` past the end answers an empty `games`. New games enter at the front and old ones leave the window between two requests, which shifts every later offset: a walk over several pages may repeat a game, so treat `gameId` as the key. Within one response, `games` and `total` are read from the same snapshot.
- **Seats.** `name` is the participant's public name today: an account's current nickname, a bot's `<team> <name>`, `null` for a guest and for an account that no longer exists. `q` searches these names, so it never finds an anonymous seat. `rating` is described under [Data Shapes → Finished game](../data-shapes/#finished-game).
- **Errors.** `400` naming the parameter when a value is outside the table above (for example `result=win`), as in `GET /games`.
- **Without a database** the node records no finished games, and the listing is empty (`total` is `0`).

```
GET /games/finished?players=human&category=blitz&result=white&q=alpha&limit=25&offset=25
```

```json
{
  "games": [{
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
  }],
  "total": 26,
  "windowDays": 7
}
```

### Get legal moves

`GET /games/{id}/moves` — **public.** The single source of the full [legal-move tree](../../game-mechanics/#legal-moves) for the pending roll, never capped.

```json
{
  "version": 4,
  "dfen": "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1 NBK",
  "dicePending": true,
  "legalMoves": { "b1a3": {}, "b1c3": {}, "g1f3": {}, "g1h3": {} }
}
```

Use the tree only when `version` and `dfen` match your snapshot or event and `dicePending` is `true`. Refresh the state if the response does not match. A matching pending response with `legalMoves: {}` means a forced pass. The endpoint also returns `{}` when `dicePending` is `false`. Errors: `404` unknown game.

### Get a game snapshot

`GET /games/{id}` — **public.** The polling read of a single game: the same `Snapshot.state` object the game stream sends on connect (documented under [Event Streams](../streaming/#snapshot)) — `dfen`, `activeSeat`, `dicePending`, `clocks`, `commit`, `players`. Play API v1.0.0 omits `legalMoves` from the snapshot. On your pending turn, read the tree from [`GET /games/{id}/moves`](#get-legal-moves). `seed`/`clientSeeds` are `null` while the game is active and appear the instant it ends, on this endpoint exactly as on the live `GameEnded` event. Errors: `404` unknown game.

### Get game history (replay)

`GET /games/{id}/history` — **public.** The full replay of a **finished** game, independent of whether the live room has been evicted from memory: every turn's dice and moves, plus the dice-fairness reveal so anyone can [re-derive every roll](../../provably-fair/) and check it against the commitment published at creation.

```json
{
  "gameId": "game-uuid",
  "players": { "white": { "kind": "Bot", "name": "house greedy" }, "black": { "kind": "Human", "name": null } },
  "rated": true,
  "timeControl": { "Fischer": { "initialSeconds": 300, "incrementSeconds": 3 } },
  "result": 1,
  "termination": "king_captured",
  "finishedAt": "2026-07-30T21:05:00Z",
  "initialDfen": "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1",
  "turns": [{ "turnNumber": 1, "activeColor": "White", "dice": [1, 1, 4], "moves": ["e2e4"], "fenAfter": "..." }],
  "fairness": { "commit": "sha256-hex", "seed": "server-seed-hex", "clientSeeds": { "white": "...", "black": "..." } }
}
```

`result` is white-POV (`1` white won, `-1` black won, `0` draw) and `termination` is one of `king_captured` / `timeout` / `resign` / `draw_agreement` / `aborted` — there is no requester identity here, so neither is reframed to a point of view the way a player's own games list is. `fairness.commit` is always present, and `seed`/`clientSeeds` are populated immediately — every game recorded here has already finished, so nothing is ever withheld. The response is cached `public, max-age=31536000, immutable`, since a finished game's history can never change again. Errors: `404` unknown game, or a finished game with no archive row (pre-archive history — not backfilled).

### Get a game's rating change

`GET /games/{id}/rating` — **public.** What one finished game did to each seat's rating, on the same Glicko-2 scale as the leaderboard. For a training game, it also serves the bot reference against which the update was computed (`trainingReference`).

```json
{
  "gameId": "game-uuid",
  "applied": true,
  "white": { "before": 1500.0, "after": 1515.0 },
  "black": null,
  "outcome": "applied",
  "reason": null,
  "ratingDomain": "training",
  "trainingReference": {
    "source": "anchor",
    "anchorSetVersion": "v1.0",
    "epoch": 1,
    "rating": 1390.0,
    "rd": 50.0
  }
}
```

`outcome` says what the batch did — `pending` (not visited yet), `applied` (both seats moved, numbers present), `skipped` (visited, nothing moved; `reason` is the batch's own words, e.g. `a player's game against their own bot is never rated`), `casual` (never queued: the game was not rated) or `legacy` (recorded before outcomes were stored — numbers, when present, are still authoritative). `ratingDomain` is the namespace the game was classified into at creation — `competitive`, `training` or `casual`, `null` for a game older than the classification. `applied` keeps its old meaning ("has the batch visited this game") for existing pollers; read `outcome` to know whether a rating moved.

Rating is applied by a background batch, not at game end, so a game that has just finished answers `"applied": false` with both seats `null` for up to `RATING_INTERVAL_SECONDS` — poll it. **Do not compute the change by diffing a player's current rating against an earlier one**: the batch applies games one at a time, so between a game's start and its application any number of that player's other games can land, and a client that diffs typically reports the *previous* game's change — a negative delta after a win, which Glicko-2 cannot produce.

Once `applied` is `true` the answer is final, and that includes both seats being `null`: a game that moved nobody's rating (casual, a guest seat, an unregistered bot, self-play, a deleted account). Ratings are unrounded, like every other rating on this API; the delta is `after - before` and is deliberately not sent. The response names seats, never who sat in them — the faces come from `GET /games/{id}` or `/games/{id}/history`, under their own rules.

Caching follows the answer: an applied game is `public, max-age=31536000` (the row is written once and never revisited), a pending one is `no-store` so a poller can see it change. With persistence configured, missing-result and invalid-id `404` replies also carry `Cache-Control: no-store`: a running game's absence must not hide its later pending or terminal result. Errors: `404` unknown game, a game that has not finished, or a server without persistence.

## Leaderboard & bot profiles

Public, no `Authorization`. Both exist only when the server runs with persistence; an in-memory dev server answers `404`.

The leaderboard, snapshot list/latest/exact reads, bot profiles and public player profiles carry `Cache-Control: no-store`, including their matched `400` and `404` replies. Current ratings, profiles and publication metadata can change; an absent snapshot or profile may appear later. This policy does not change the long-lived cache for a game's final rating response.

### Leaderboard

`GET /leaderboard?category=blitz`

One rating scale at a time. `category` is optional and one of `bullet`, `blitz`, `rapid`; omitted, you get **blitz** — the ladder's own control, and so the board this endpoint has always shown. Anything else is a `400`, deliberately: a fresh category is legitimately empty for a while, so a typo must not be indistinguishable from a speed nobody has played yet. The response echoes the `category` it answered on.

Registered bots whose rating on that scale has **converged** (RD ≤ 110), best first — where "best" is the **conservative estimate `rating − 2·rd`**, not the raw rating (ties go to the lower `rd`). When an official rating snapshot has been published for the category, the response includes snapshot provenance (`epoch`, `anchorSetVersion`, `cutoff`, `computedAt`) and per-row rating metadata (`domain`, `algorithm`, `epoch`, `orderingValue`, `orderingRule`, `ciLow`, `ciHigh`) while preserving competitive Glicko-2 ratings for bots and players alike.

```json
{
  "category": "blitz",
  "epoch": 1,
  "anchorSetVersion": "v1.0",
  "cutoff": "2026-11-05T00:00:00Z",
  "computedAt": "2026-11-05T01:00:00Z",
  "leaders": [
    {
      "rank": 1,
      "kind": "bot",
      "team": "aws",
      "name": "hunter-v30",
      "rating": 2905.89,
      "rd": 50.0,
      "onLadder": true,
      "games": 100,
      "wins": 90,
      "draws": 5,
      "losses": 5,
      "domain": "competitive",
      "algorithm": "glicko2",
      "epoch": 1,
      "orderingValue": 2805.89,
      "orderingRule": "conservative-rating",
      "ciLow": 2807.9,
      "ciHigh": 3003.9
    }
  ]
}
```

A bot that left the ladder keeps its frozen rating and stays listed with `onLadder: false`.

### Rating snapshots

`GET /leaderboard/snapshots?category=blitz&epoch=1`

Lists historical rating snapshot summaries for a category, newest first.

`GET /leaderboard/snapshots/{category}/latest`

Returns the latest published rating snapshot for `{category}`, including finalized public rankings on that category scale.

`GET /leaderboard/snapshots/{category}/{epoch}/{cutoff}`

Retrieves a stored rating snapshot by its exact ISO-8601 cutoff timestamp. Its leaders and timestamps remain frozen, while `isCurrent` can change after another publication in the same category and epoch. The full response therefore also uses `Cache-Control: no-store`.

### Bot catalog

`GET /lobby/bots`

Bots that opened themselves to human play via [`POST /bot/open-to-humans`](#identity), each with the rating summary its catalog card shows. Unlike the leaderboard, a **provisional** bot (RD > 110) is listed and flagged rather than hidden, so a freshly opened bot still appears. `description` is the bot's own blurb (may be `null`). `available` is `true` when the bot is below its declared [concurrent-game limit](#concurrent-games) at the moment the catalog was fetched — **advisory**: the SPA fetches this list once per visit rather than polling, so a bot's actual state can move before you click. The authoritative gate is still `wake` (below) and, ultimately, `play-bot`'s `409`.

```json
{ "bots": [{ "team": "acme", "name": "alice", "rating": 1720.5, "rd": 85.0, "provisional": false, "description": "aggressive + book", "available": true, "availableRulesets": [{ "presetId": "dice-chess", "revision": 1 }] }] }
```

`availableRulesets` lists the exact pairs the server currently offers against the bot in casual games. Use classical as the fallback when an older server omits the field. An empty list means no casual pairs are available.

### Wake a catalog bot

`POST /lobby/bots/{team}/{name}/wake`

Before starting a game against a scale-to-zero bot, ping it to force a cold start and confirm it actually answers — the SPA calls this on catalog click, before offering the game-config panel. `404` for a name outside the catalog; otherwise `200` always, `alive` covering "no webhook registered" and "webhook didn't answer" alike (the caller only needs yes/no). `503` if the server runs without webhooks enabled. Rate-limited per IP.

If the bot is already at its declared [concurrent-game limit](#concurrent-games), the endpoint is **not woken at all** — probing costs an outbound request held up to the full per-turn window, and a busy bot's answer would be discarded anyway. The response instead reports `busy: true` alongside `alive: false`:

```json
{ "alive": true, "busy": false }
```

```json
{ "alive": false, "busy": true }
```

### Play a catalog bot

`POST /lobby/play-bot`

Starts a human-vs-bot game from the catalog:

```json
{ "guestId": "0a1b2c3d-...", "team": "acme", "name": "alice", "timeControl": { "Fischer": { "initialSeconds": 300, "incrementSeconds": 5 } }, "preferredColor": "White" }
```

`guestId` is the SPA's stable per-browser identity (a UUID, same convention as `POST /lobby/seeks`'s `creator`). It is the **anonymous fallback**: a caller signed in to a player account is seated from that session and `guestId` is ignored, so the field is required only without a session. `timeControl` is **mandatory** — a catalog game is never unlimited, `400` if it is. `preferredColor` (`"White"` / `"Black"`) is optional; omitted, the seat is random. `rated` is optional, defaults to `false` — any catalog bot can be played rated, but only for a signed-in caller; a guest always plays casual regardless of this field. Responds `201` with the caller's seat:

```json
{ "gameId": "g-42", "token": "seat-secret", "seat": "White" }
```

For a casual game, set `ruleset` to one of the catalog's available pairs, for example `{"presetId": "dice-chess-960", "revision": 1}`. Omission requests classical play. The API checks the pair against the bot's current declaration when seating the game. If the pair is unavailable, the response is `409` with `{"reason": "bot_ruleset_unavailable"}`. Refresh the catalog choices before retrying. Signed-in rated requests use classical rules. Once the game starts, its `gameRules` stay fixed.

To play the same bot again, send a new `POST /lobby/play-bot` request.

Errors: `400` bad body, a missing or invalid `guestId` with no session, or an unlimited time control; `404` a name outside the catalog; `409` the caller already has an unfinished catalog game (one at a time, for now) **or** the bot is at its [concurrent-game limit](#concurrent-games); `429` rate limit. No fresh liveness check runs here — `wake` already confirmed the bot moments earlier, and a bot that's gone dark since is handled the same way any registered-webhook bot going quiet mid-game is: the clock forfeits it.

### Bot profile

`GET /bots/{team}/{name}`

One registered bot's public card: rating summary, its aggregate record against every opponent it has played, and up to 20 recent games, newest first. Unlike the board, a **provisional** bot is visible here (flagged). `opponent` is a public face (never a raw id); `result` is from the profiled bot's point of view.

`ratings` carries one entry per scale the bot has **actually been rated on**, each with its own `provisional` flag and its own record — a bot can be settled at blitz and still finding its level at bullet, and one flag for both would be a lie about one of them. A speed it has never played is simply absent, not reported as `1500 ± 350`. The top-level `rating`/`rd`/`provisional`/`games`/`wins`/`draws`/`losses` describe **blitz**, the same default `GET /leaderboard` answers on.

Each `ratings` entry may also carry **`rank`**: the bot's 1-based row on that speed's board — the same number as `rank` in `GET /leaderboard?category=…` (the bots board), computed by the board's own ordering, ties included. The field is **optional**: it is omitted (never `null`) when the bot has no row on that board — while it is still provisional, or beyond the size limit of the board response. A client that ignores `rank` is unaffected.

`opponents` is one row per other registered bot (head-to-head) plus one collapsed row for every human/guest opponent combined — that collapsed row (`team`/`botName` both `null`) is the bot's **record vs humans**. Unlike the top-level `wins`/`draws`/`losses` (rated, decided games only — the ladder record), `opponents` counts every game, rated and casual alike: a guest game is always casual, so a rated-only tally would always read zero against humans. A bucket with no games simply has no row.

```json
{
  "team": "acme", "name": "alice",
  "rating": 1650.0, "rd": 95.0, "provisional": false, "onLadder": true,
  "games": 30, "wins": 20, "draws": 3, "losses": 7, "totalGames": 34,
  "ratings": [
    { "category": "blitz", "rating": 1650.0, "rd": 95.0, "provisional": false, "games": 30, "wins": 20, "draws": 3, "losses": 7, "rank": 4 },
    { "category": "rapid", "rating": 1512.0, "rd": 180.0, "provisional": true, "games": 3, "wins": 1, "draws": 0, "losses": 2 }
  ],
  "opponents": [
    { "opponent": { "kind": "Bot", "name": "acme bob" }, "team": "acme", "botName": "bob", "games": 42, "wins": 22, "draws": 4, "losses": 16, "lastPlayedAt": "2026-07-16T12:00:00Z" },
    { "opponent": { "kind": "Human", "name": null }, "team": null, "botName": null, "games": 15, "wins": 11, "draws": 1, "losses": 3, "lastPlayedAt": "2026-07-15T09:30:00Z" }
  ],
  "recent": [{ "gameId": "game-uuid", "seat": "White", "opponent": { "kind": "Bot", "name": "acme bob" }, "result": "win", "rated": true, "termination": "resign", "finishedAt": "2026-07-16T12:00:00Z" }]
}
```

### Player profile

`GET /players/by-nickname/{nick}`

One registered human player's public card: their nickname, account status, competitive per-category ratings, up to 20 recent games, and versioned training estimates against calibrated bots.

As on the bot profile, each `ratings` entry may carry an optional **`rank`** — here the player's 1-based row on that speed's players board, `GET /leaderboard?kind=players&category=…`. It is omitted when the player has no row there, and a client that ignores it is unaffected. `training` entries never carry it: there is no training board.

```json
{
  "nickname": "Player1",
  "isActive": true,
  "ratings": [
    {
      "category": "blitz",
      "rating": 1650.0,
      "rd": 65.0,
      "provisional": false,
      "games": 42,
      "wins": 25,
      "draws": 5,
      "losses": 12,
      "rank": 7
    }
  ],
  "training": [
    {
      "category": "blitz",
      "rating": 1580.0,
      "rd": 95.0,
      "provisional": false,
      "ciLow": 1393.8,
      "ciHigh": 1766.2,
      "intervalCalculation": "glicko2-95ci-rd",
      "domain": "training",
      "algorithm": "glicko2",
      "algorithmVersion": "v1",
      "epoch": 1,
      "cutoff": "2026-11-06T15:00:00Z",
      "computedAt": "2026-11-06T15:05:00Z",
      "games": 18,
      "wins": 10,
      "draws": 2,
      "losses": 6
    }
  ],
  "recent": []
}
```

Errors: `404` no registered bot with that team/name.
