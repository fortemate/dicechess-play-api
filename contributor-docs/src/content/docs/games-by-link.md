---
title: Games by link
description: Version 1 contract for the waiting phase of a game by link — the join gate, its deadline, cancelling, and the general startup object.
---

# Games by link

**Contract version: 1.** Server issue:
[dicechess-play-api#334](https://github.com/fortemate/dicechess-play-api/issues/334). Client issue:
[dicechess-play#276](https://github.com/fortemate/dicechess-play/issues/276). `PublicStartup`,
`JoinDeadlinePolicy`, `CreateGame.awaitJoins`, `CreatedGame.startup` and `GameCommand.Abort` pin
the shapes in code, and `contracts/startup-v1.json` holds the fixtures that `StartupWireSuite`
checks against the production codecs. Clients test against the same file.

A server released before #334 accepts `awaitJoins` but never grants it: its responses carry no
`startup`, every game starts as before, and `Abort` is refused. A client written against this page
therefore works with both servers.

## Scope

A game by link is the friend game that `POST /games` creates. The creator is seated on both sides,
receives both seat tokens and hands one of them to a friend; possessing a token is what grants the
seat (see the human game surface in [Architecture](../architecture/)). Without a gate the room rolls
a few seconds after creation and the clock of the side to move runs while the link may still be
waiting in a chat window.

With the gate the game waits until both seats have connected. Only `POST /games` reads the request
flag. Seeks, the lobby, catalog games, ladder pairings, the showcase table and bot challenges have no
such flag and start as they always have. Rematch successors keep their own gate
([HvH offers and rematches](../hvh-offers/)). Laboratory games always wait already and ignore the
flag.

## Asking for the gate

`POST /games` takes an optional boolean `awaitJoins`, default `false`:

```json
{
  "white": "11111111-1111-4111-8111-111111111111",
  "black": "11111111-1111-4111-8111-111111111111",
  "timeControl": { "Fischer": { "initialSeconds": 600, "incrementSeconds": 10 } },
  "awaitJoins": true
}
```

The `201 Created` response says whether the gate was granted. A waiting game carries `startup`:

```json
{
  "gameId": "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
  "commit": "example-commit",
  "tokens": [
    { "seat": "White", "token": "example-white-capability" },
    { "seat": "Black", "token": "example-black-capability" }
  ],
  "startup": {
    "phase": "awaiting_joins",
    "joinDeadlineAt": "2026-11-28T12:10:00Z",
    "onDeadline": "abort",
    "cancellable": true
  }
}
```

A response without `startup` means the game has started at once. A server that predates this
contract ignores the unknown request field, so the response is the only reliable signal.

## Optional game rules

The friend form can send a `variantId` when creating a waiting, casual game by link.
Omitting it creates the standard game. The form offers `dice-chess-960` for Chess960,
`opening-pawn` for a guaranteed pawn die on each player's first turn, and `opening-pawn-960`
for both. The server also accepts an explicit `dice-chess` for the standard game.

For an explicit selection the response includes `gameRules` with `presetId`, `profile`,
`layout`, `rollPolicy`, `revision`, and `initialDfen`. Chess960 also includes `scharnaglNumber`.
Check that the server acknowledges the requested preset before sharing the link.
The same metadata appears in live snapshots and finished game history. A Chess960 rematch
keeps the recorded start and swaps seats. A new game by link draws a new start.

## The startup object

`GET /games/{id}` and the `state` of a WebSocket `Snapshot` carry an optional `startup` object on
every game that waits for both seats before its first roll. Ordinary games omit the field entirely.

| Field            | Type                                      | Meaning                                                              |
| ---------------- | ----------------------------------------- | -------------------------------------------------------------------- |
| `phase`          | `awaiting_joins`, `active` or `aborted`   | The same vocabulary as `rematchStartup`.                             |
| `joinDeadlineAt` | ISO-8601 instant                          | When the wait ends. Present only while the phase is `awaiting_joins`. |
| `onDeadline`     | `abort` or `forfeit_absent`               | What the deadline does (see below).                                  |
| `cancellable`    | boolean                                   | Whether a seated player may send `Abort` now.                        |

A game by link sends `onDeadline: "abort"`, with `cancellable: true` while it waits and `false` once
it is active or aborted. A rematch successor sends the same object with
`onDeadline: "forfeit_absent"` and `cancellable: false`, next to the unchanged `rematchStartup`.
`rematchStartup` is deprecated; it stays until the play client reads `startup` only.

Like `rematchStartup`, the object names no seat, no identity and no connection count. A board whose
own seat is connected can read `awaiting_joins` as "the other player has not joined yet".

## While the game waits

- The room does not begin: no seed grace, no opening roll and no running clock. `dicePending` is
  `false` and `clocks` hold the initial values, so a client that ignores `startup` already shows
  both clocks standing.
- Seat sockets may connect and disconnect freely. No disconnect forfeit runs before the game starts.
- `SubmitSeed` is accepted. `SubmitTurn`, `Resign` and draw offers are refused, as for a waiting
  rematch.
- The moment both seats have a live connection, the phase becomes `active`, a `Snapshot` is
  broadcast, and the game starts normally: seed grace, opening roll, clocks. The snapshot already
  names the friend when redeeming the token bound the seat to them.
- Both seats means both seat tokens connected. A creator who opens the friend's link in a second tab
  starts the game; that is how a game by link has always behaved.

## The join deadline

The deadline is counted from creation and set by the server, never by the client:
`PLAY_INVITATION_JOIN_WINDOW_SECONDS`, default 10 minutes. A change applies only to games created
after it. Clients show `joinDeadlineAt` and never assume the length.

The deadline never moves: not on reconnect and not across a server restart. When it passes, a game
by link ends `{ "result": "Draw", "termination": "Aborted" }` whoever is connected, because nobody
wins a game that was never played. This is the `abort` policy. A rematch successor keeps its own
`forfeit_absent` policy: a seat that is not connected loses on time, and the game is aborted only if
neither seat is connected.

## Cancelling

A seated socket cancels a waiting game with the command:

```json
{ "Abort": {} }
```

- It is accepted from either seat while `startup.cancellable` is `true`. The game ends `Aborted` and
  `GameEnded` is broadcast as for any other end.
- In every other state it is refused, and like any refused socket command it produces no frame. If
  the friend's connection won the race, the client sees the activation `Snapshot` instead of
  `GameEnded`. Spectator sockets are ignored.
- Either seat may cancel, not only the creator. Until the link is redeemed both seats belong to the
  creator's principal, so the server cannot single the creator out, and a friend left waiting for an
  absent creator gets the same way out at no cost to anybody's result.
- The Bot API does not carry the command: bots never sit in a game by link. A waiting rematch is not
  cancellable, and the laboratory keeps its own rule.

## After an abort

A cancel and an expired deadline both end the game through the existing abort path. The game has no
result and moves no rating, it gets no `game_archive` row and no public replay, and it does not
appear in `GET /games/finished`. The room is evicted as soon as the result settles; after that
`GET /games/{id}` and a socket opened with either seat token answer `404`. A socket that opens in the
short window before eviction receives a `Snapshot` whose status is `Ended` with `Aborted` and whose
`startup.phase` is `aborted`. Clients should tell a visitor whose link answers `404` that the
invitation is no longer available.

## Listings and restarts

`GET /games` leaves out every game whose startup phase is `awaiting_joins`, games by link and rematch
successors alike, and does not count them in `total`. A waiting game has no moves to watch, and the
Arena list, the live counter and the featured game should show only games being played.

A waiting game survives a server restart. Its deadline is stored with the game, and a game resumed
after its deadline is aborted at once.

## Limits and configuration

| Variable                              | Meaning                                                                                                                                                   |
| ------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `PLAY_INVITATION_JOIN_WINDOW_SECONDS` | How long a game by link waits for both seats. Default `600`.                                                                                              |
| `PLAY_INVITATION_MAX_OPEN`            | How many games by link one principal may have waiting at once; the next `POST /games` with `awaitJoins` answers `429`. Default and maximum `5`, so a deployment can only tighten it. |

Guest ids are chosen by the client, so the limit stops accidental piles (repeated clicks, reloads),
not a determined abuser. The [configuration reference](../configuration/) lists both variables with
their valid ranges; an invalid value fails startup.

## Compatibility

- A client that asks for the gate on a server without it gets a response without `startup` and keeps
  its previous behaviour.
- A client that never asks for the gate never gets a waiting game.
- A client that ignores `startup` on a waiting game sees standing clocks and no dice; only its
  wording is off.
- Every field and command here is additive. No existing field changes meaning.

## Fixtures

`contracts/startup-v1.json` contains `createRequest`, `createdWaiting`, `createdStarted`, the
startup objects `invitationAwaiting`, `invitationActive`, `invitationAborted`, `rematchAwaiting` and
`rematchActive`, and the `abortCommand` frame.
