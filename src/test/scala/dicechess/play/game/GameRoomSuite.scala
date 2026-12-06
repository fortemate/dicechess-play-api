package dicechess.play.game

import cats.effect.{Deferred, IO, Ref}
import cats.syntax.all.*
import dicechess.engine.search.BotRegistry
import dicechess.play.core.*
import dicechess.play.dice.DiceSource
import dicechess.play.store.{GameSnapshot, TurnRecord}

import java.security.MessageDigest
import scala.concurrent.duration.*

class GameRoomSuite extends munit.CatsEffectSuite:

  private def greedy = BotRegistry.builtIns.getAlgorithm("greedy").get

  /** SHA-256 of a hex-encoded seed, hex-encoded — to check a reveal against its commitment. */
  private def sha256Hex(hexSeed: String): String =
    val bytes = hexSeed.grouped(2).map(p => Integer.parseInt(p, 16).toByte).toArray
    MessageDigest.getInstance("SHA-256").digest(bytes).map(b => f"${b & 0xff}%02x").mkString

  private val seedW = "white-client-seed-0001" // ≥16 chars: a valid client dice seed
  private val seedB = "black-client-seed-0001"
  private def seats =
    Map[Seat, Principal](Seat.White -> Principal.Guest("white"), Seat.Black -> Principal.Guest("black"))

  test("the game-end event reveals the server seed, opening the dice commitment"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(Map(Seat.White -> Principal.Guest("white"), Seat.Black -> Principal.Guest("black")), dice)
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          Deferred[IO, Unit].flatMap { subscribed =>
            val ended = room.subscribe
              .evalTap(_ => subscribed.complete(()).attempt.void)
              .collectFirst { case e: GameEvent.GameEnded => e }
              .compile
              .lastOrError
            val resign = subscribed.get *> room.submit(Seat.White, GameCommand.Resign)
            (ended, resign)
              .parMapN((event, _) => event)
              .flatMap(event => (room.diceCommit, room.snapshot).mapN((commit, snap) => (event, commit, snap)))
              .timeoutTo(10.seconds, IO.raiseError(RuntimeException("no game-end event")))
          }
      }
      .map: (event, commit, snap) =>
        assert(event.seed.nonEmpty, "the game-end event must reveal the seed")
        // The whole point of commit-reveal: the revealed seed hashes to the commitment published at creation.
        assertEquals(sha256Hex(event.seed.getOrElse(fail("expected a revealed seed"))), commit)
        // And the terminal snapshot carries the same reveal, so a client that joins after the end can still verify.
        assertEquals(snap.seed, event.seed)
        assertEquals(snap.rulesVersion, Some(RulesVersion.value))

  test("two bots play a full game through the room to a terminal state"):
    val white = BotConnection(Principal.Guest("white"), Seat.White, greedy)
    val black = BotConnection(Principal.Bot("acme", "greedy"), Seat.Black, greedy)
    val dice  = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))

    GameRoom
      .create(Map(Seat.White -> white.principal, Seat.Black -> black.principal), dice)
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          // Bot fibers scoped to the game: cancelled on success, failure, or timeout.
          val play = (white.run(room).background, black.run(room).background).tupled.use: _ =>
            room.start *> room.result
          play.timeoutTo(20.seconds, IO.raiseError(RuntimeException("game did not finish in time")))
      }
      .map: over =>
        assert(
          over.termination == Termination.KingCaptured || over.termination == Termination.Draw,
          s"unexpected termination: $over"
        )
        over.result match
          case GameResult.Win(_) => assertEquals(over.termination, Termination.KingCaptured)
          case GameResult.Draw   => assertEquals(over.termination, Termination.Draw)

  test("a joining client's snapshot replays the completed-turn history (#129)"):
    val white = BotConnection(Principal.Guest("white"), Seat.White, greedy)
    val black = BotConnection(Principal.Bot("acme", "greedy"), Seat.Black, greedy)
    val dice  = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))

    GameRoom
      .create(Map(Seat.White -> white.principal, Seat.Black -> black.principal), dice)
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          val play = (white.run(room).background, black.run(room).background).tupled.use: _ =>
            room.start *> room.result
          // Play the game out, THEN join fresh: the first event is a Snapshot that must carry the whole game,
          // not an empty history — the fix for a spectator who joins mid-game and sees no prior moves.
          play.timeoutTo(20.seconds, IO.raiseError(RuntimeException("game did not finish in time"))) *>
            room.subscribe.collectFirst { case s: GameEvent.Snapshot => s }.compile.lastOrError
      }
      .map: snap =>
        assert(snap.history.nonEmpty, "a completed game's snapshot must replay its turn history")
        assert(snap.history.forall(_.fenAfter.nonEmpty), "every history entry carries a resulting position")
        // The last recorded turn lands on the same position the snapshot itself shows (board field of the DFEN).
        assertEquals(snap.history.last.fenAfter.split(" ").head, snap.state.dfen.split(" ").head)

  test("a stalled subscriber is dropped and never freezes the room"):
    val white = BotConnection(Principal.Guest("white"), Seat.White, greedy)
    val black = BotConnection(Principal.Bot("acme", "greedy"), Seat.Black, greedy)
    val dice  = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))

    GameRoom
      // Small fan-out buffer so the stalled subscriber overflows well within one game; the two bots
      // never lag (the writer waits for the side to move), so they are unaffected.
      .create(
        Map(Seat.White -> white.principal, Seat.Black -> black.principal),
        dice,
        tuning = GameRoom.RoomTuning(fanOutBuffer = 16)
      )
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          // Reads one event, then never pulls again. With the old back-pressuring fan-out this would
          // freeze the whole room; now it is dropped once its buffer fills.
          val stalled = room.subscribe.evalMap(_ => IO.never).compile.drain
          // A healthy observer must still receive the terminal event.
          val healthy = room.subscribe.collectFirst { case e: GameEvent.GameEnded => e }.compile.lastOrError

          (white.run(room).background, black.run(room).background, stalled.background).tupled
            .use(_ => room.start *> (room.result, healthy).parTupled)
            .timeoutTo(20.seconds, IO.raiseError(RuntimeException("room froze with a stalled subscriber")))
      }
      .map: (over, ended) =>
        assertEquals(ended.over, over)

  test("a writer-fiber failure aborts the game instead of bricking the room"):
    // A dice source that throws the moment the writer rolls: the consumer fiber dies before any
    // terminal. Without supervision `done` would never complete and every subscriber would hang.
    val boom = new DiceSource:
      def roll(ply: Long, clientSeedW: String, clientSeedB: String): List[Int] = throw RuntimeException("boom")
      def commit: String                                                       = "00"
      def reveal: String                                                       = "seed"

    GameRoom
      // Tiny seed grace so the opening roll (which throws) is reached promptly without anyone submitting a seed.
      .create(seats, boom, tuning = GameRoom.RoomTuning(seedGrace = 50.millis))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          // Await BOTH: the game's result and a subscriber's stream. If supervision were missing,
          // either would hang and the timeout would fail the test.
          val drained = room.subscribe.compile.drain
          (room.start *> (room.result, drained).parTupled)
            .timeoutTo(10.seconds, IO.raiseError(RuntimeException("abort did not complete the game")))
      }
      .map: (over, _) =>
        assertEquals(over.termination, Termination.Aborted)

  test("a disconnected player forfeits after the disconnect-grace window"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))

    GameRoom
      .create(
        Map(Seat.White -> Principal.Guest("white"), Seat.Black -> Principal.Guest("black")),
        dice,
        tuning = GameRoom.RoomTuning(disconnectGrace = 200.millis)
      )
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          // White attaches then drops; nobody reconnects, so the seat forfeits once the grace elapses.
          room.connection(Seat.White).use_ *>
            room.result.timeoutTo(10.seconds, IO.raiseError(RuntimeException("grace forfeit did not fire")))
      }
      .map: over =>
        assertEquals(over.termination, Termination.Resign)
        assertEquals(over.result, GameResult.Win(Side.Black))

  test("reconnecting within the grace window cancels the forfeit"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))

    GameRoom
      .create(
        Map(Seat.White -> Principal.Guest("white"), Seat.Black -> Principal.Guest("black")),
        dice,
        tuning = GameRoom.RoomTuning(disconnectGrace = 300.millis)
      )
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          // Drop White (starts the grace), reconnect immediately, and hold the seat well past the window:
          // the forfeit must have been cancelled, so the game is still running (result not completed).
          room.connection(Seat.White).use_ *>
            room.connection(Seat.White).surround(room.result.map(Option(_)).timeoutTo(900.millis, IO.none))
      }
      .map: ended =>
        assertEquals(ended, None, "a reconnect within the grace must cancel the forfeit")

  test("an abandoned pending turn forfeits on the turn deadline"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))

    GameRoom
      .create(
        seats,
        dice,
        tuning = GameRoom.RoomTuning(
          idleCheck = 200.millis,
          seedGrace = 50.millis // force-start quickly (no seeds), then the turn deadline applies
        )
      )
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          // Nobody ever submits, so the side to move runs out the deadline and forfeits.
          (room.start *> room.result)
            .timeoutTo(10.seconds, IO.raiseError(RuntimeException("turn deadline did not fire")))
      }
      .map: over =>
        assertEquals(over.termination, Termination.Timeout)
        over.result match
          case GameResult.Win(_) => ()
          case other             => fail(s"a timeout is a forfeit win, got: $other")

  test("the opening roll is withheld until both client seeds arrive, then rolls"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      // A long grace so only the seeds (never a timeout) can open the gate within the test window.
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            _    <- room.start
            _    <- IO.sleep(200.millis) // a roll would have happened by now if it were not gated
            held <- room.snapshot
            _ = assert(!held.dicePending, "no turn should be pending before both client seeds arrive")
            _ = assertEquals(held.status, GameStatus.Active)
            // Subscribe first, then submit both seeds shortly after, so the live DiceRolled is observed.
            firstRoll = room.subscribe.collectFirst { case r: GameEvent.DiceRolled => r }.compile.lastOrError
            seedSoon  = IO.sleep(100.millis) *>
              room.submit(Seat.White, GameCommand.SubmitSeed(seedW)) *>
              room.submit(Seat.Black, GameCommand.SubmitSeed(seedB))
            rolled <- (firstRoll, seedSoon)
              .parMapN((r, _) => r)
              .timeoutTo(5.seconds, IO.raiseError(RuntimeException("the roll never came after both seeds")))
          yield assert(rolled.v >= 1L, "the opening roll must follow the seeds")
      }

  test("a game whose clients never seed still force-starts after the grace"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 100.millis))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          val rolled = room.subscribe.collectFirst { case r: GameEvent.DiceRolled => r }.compile.lastOrError
          (rolled, room.start)
            .parMapN((r, _) => r)
            .timeoutTo(5.seconds, IO.raiseError(RuntimeException("the game never rolled without client seeds")))
      }
      .map(rolled => assert(rolled.v >= 1L, "a game with no client seeds must still roll (id fallback)"))

  test("the game-end event reveals the client seeds folded into the dice"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          val ended = room.subscribe.collectFirst { case e: GameEvent.GameEnded => e }.compile.lastOrError
          // Seed both seats (before start, so the game rolls at once), play briefly, then resign to a terminal.
          val drive =
            room.submit(Seat.White, GameCommand.SubmitSeed(seedW)) *>
              room.submit(Seat.Black, GameCommand.SubmitSeed(seedB)) *>
              room.start *>
              IO.sleep(100.millis) *>
              room.submit(Seat.White, GameCommand.Resign)
          (ended, drive)
            .parMapN((event, _) => event)
            .timeoutTo(10.seconds, IO.raiseError(RuntimeException("no game-end event")))
      }
      .map(event => assertEquals(event.clientSeeds, Some(ClientSeeds(seedW, seedB))))

  /** Any root-to-leaf walk of the wire tree — a complete legal turn by construction. */
  private def leafPath(tree: MoveTree): List[String] =
    tree.children.headOption match
      case None              => Nil
      case Some((uci, next)) => uci :: leafPath(next)

  /** The engine's own enumeration for a DFEN, as the wire tree — the independent oracle the events must agree with. */
  private def treeFor(dfen: String): MoveTree =
    EngineOps.parse(dfen) match
      case Left(error)  => fail(s"event dfen must parse: $error")
      case Right(state) => MoveTree.fromPaths(EngineOps.legalMovePaths(state).map(_.map(EngineOps.toUci)))

  final private case class MovableRoll(seat: Seat, dfen: String, legalMoves: MoveTree, v: Long)

  /** Seed both seats (instant roll, deterministic dice), start, and hand back the first roll with a real decision —
    * auto-passes stream by on their own until one arrives.
    */
  private def firstMovableRoll(room: GameRoom): IO[MovableRoll] =
    val movable = room.subscribe
      .collect {
        case GameEvent.Snapshot(v, state, _) if state.dicePending => (state.activeSeat, state.dfen, v)
        case GameEvent.DiceRolled(v, seat, _, dfen, _, _)         => (seat, dfen, v)
      }
      .evalMap { case (seat, dfen, version) =>
        room.legalMoves.map { moves =>
          Option.when(
            moves.dicePending && moves.version == version && moves.dfen == dfen && moves.legalMoves.children.nonEmpty
          )(MovableRoll(seat, dfen, moves.legalMoves, version))
        }
      }
      .unNone
      .take(1)
      .compile
      .lastOrError
    val drive =
      room.submit(Seat.White, GameCommand.SubmitSeed(seedW)) *>
        room.submit(Seat.Black, GameCommand.SubmitSeed(seedB)) *>
        room.start
    (movable, drive)
      .parMapN((roll, _) => roll)
      .timeoutTo(10.seconds, IO.raiseError(RuntimeException("no movable roll arrived")))

  test("the pending roll's legal-move tree agrees with the engine and submits validate against the cached paths"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            assertEquals(roll.legalMoves, treeFor(roll.dfen))
            val path     = leafPath(roll.legalMoves)
            val outcomes = room.subscribe
              .collect {
                case e: GameEvent.Rejected   => Left(e.reason)
                case e: GameEvent.TurnPlayed => Right(e.moves)
              }
              .take(2)
              .compile
              .toList
            // Let the outcome subscription register before submitting.
            val submits =
              IO.sleep(100.millis) *>
                room.submit(roll.seat, GameCommand.SubmitTurn(List("a1a1"))) *>
                room.submit(roll.seat, GameCommand.SubmitTurn(path))
            (outcomes, submits)
              .parMapN((seen, _) => seen)
              .timeoutTo(10.seconds, IO.raiseError(RuntimeException("no submit outcomes arrived")))
              .map(seen => assertEquals(seen, List(Left("illegal turn"), Right(path))))
          }
      }

  test("events omit trees and the full tree remains queryable and playable"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          val elided = room.subscribe
            .collectFirst:
              case GameEvent.Snapshot(v, s, _) if s.dicePending && s.legalMoves.isEmpty =>
                (s.activeSeat, s.dfen, v)
              case GameEvent.DiceRolled(v, seat, _, dfen, _, None) =>
                (seat, dfen, v)
            .compile
            .lastOrError
          val drive =
            room.submit(Seat.White, GameCommand.SubmitSeed(seedW)) *>
              room.submit(Seat.Black, GameCommand.SubmitSeed(seedB)) *>
              room.start
          (elided, drive)
            .parMapN((roll, _) => roll)
            .timeoutTo(10.seconds, IO.raiseError(RuntimeException("no elided roll arrived")))
            .flatMap { case (seat, dfen, version) =>
              (room.legalMoves, room.snapshot).flatMapN { (full, snap) =>
                assert(full.dicePending)
                assertEquals(full.version, version)
                assertEquals(full.dfen, dfen)
                assertEquals(full.legalMoves, treeFor(dfen))
                assert(full.legalMoves.children.nonEmpty)
                assert(snap.dicePending)
                assertEquals(snap.legalMoves, None)
                assertEquals(snap.rulesVersion, Some(RulesVersion.value))
                for
                  snapshot <- room.subscribe.take(1).compile.lastOrError
                  _ = assert(snapshot match
                    case GameEvent.Snapshot(_, state, _) =>
                      state.legalMoves.isEmpty && state.rulesVersion.contains(RulesVersion.value)
                    case _ => false)
                  refused <- room.submitTurn(seat, List("a1a1"))
                  _ = assertEquals(refused, GameRoom.TurnVerdict.Refused("illegal turn"))
                  applied <- room.submitTurn(seat, leafPath(full.legalMoves))
                yield assert(applied.isInstanceOf[GameRoom.TurnVerdict.Applied])
              }
            }
      }

  test("DiceRolled omits the tree on forced passes as well as movable rolls"):
    val dice = new DiceSource:
      def commit: String                                                       = "fixed-commit"
      def reveal: String                                                       = "fixed-reveal"
      def roll(ply: Long, clientSeedW: String, clientSeedB: String): List[Int] =
        if ply == 0L then List(6, 6, 6) else List(1, 2, 3)
    for
      room <- GameRoom
        .create(seats, dice)
        .flatMap(made => IO.fromEither(made.left.map(RuntimeException(_))))
      ready <- Deferred[IO, Unit]
      events = room.subscribe
        .evalTap {
          case _: GameEvent.Snapshot => ready.complete(()).void
          case _                     => IO.unit
        }
        .collect { case roll: GameEvent.DiceRolled => roll }
        .take(2)
        .compile
        .toList
      drive = ready.get *> room.submit(Seat.White, GameCommand.SubmitSeed(seedW)) *>
        room.submit(Seat.Black, GameCommand.SubmitSeed(seedB)) *> room.start
      rolls <- (events, drive).parMapN((seen, _) => seen).timeout(10.seconds)
      _     <- room.stopForRestart
    yield
      assertEquals(rolls.map(_.legalMoves), List(None, None))
      assertEquals(treeFor(rolls.head.dfen), MoveTree.empty)
      assert(treeFor(rolls.last.dfen).children.nonEmpty)

  test("a restored room recomputes the pending roll's paths: tree served, submits validated"):
    val dice = DiceSource.commitReveal("restore-seed-fixture".getBytes("UTF-8"))
    for
      stored <- Ref.of[IO, Option[GameSnapshot]](None)
      room   <- GameRoom
        .create(
          seats,
          dice,
          tuning = GameRoom.RoomTuning(seedGrace = 10.seconds),
          persistence = GameRoom.RoomPersistence(s => stored.set(Some(s)))
        )
        .flatMap(made => IO.fromEither(made.left.map(e => RuntimeException(s"room creation failed: $e"))))
      roll <- firstMovableRoll(room)
      // The latest persisted snapshot is the pending movable roll (persist-before-broadcast).
      snap <- stored.get.map(_.getOrElse(fail("no snapshot was persisted")))
      _ = assert(snap.pending, "the persisted snapshot must carry the pending roll")
      restoredDice <- IO.fromEither(DiceSource.fromHexSeed(snap.serverSeed).left.map(RuntimeException(_)))
      restored     <- GameRoom
        .restore(snap, restoredDice)
        .flatMap(made => IO.fromEither(made.left.map(e => RuntimeException(s"restore failed: $e"))))
      restoredState <- restored.snapshot
      _ = assertEquals(restoredState.legalMoves, None)
      _ = assertEquals(restoredState.rulesVersion, Some(RulesVersion.value))
      moves <- restored.legalMoves
      // The cache is transient, so the restored room must have re-derived the same tree from the stored DFEN...
      _ = assertEquals(moves.legalMoves, roll.legalMoves)
      _ = assert(moves.dicePending)
      // ...and a turn picked from it must be accepted by the restored room's validation.
      played <- {
        val outcome = restored.subscribe
          .collectFirst { case e: GameEvent.TurnPlayed => e }
          .compile
          .lastOrError
        // Let the outcome subscription register before submitting (same idiom as the resign tests above).
        val submit =
          IO.sleep(100.millis) *> restored.submit(roll.seat, GameCommand.SubmitTurn(leafPath(moves.legalMoves)))
        (outcome, submit)
          .parMapN((event, _) => event)
          .timeoutTo(10.seconds, IO.raiseError(RuntimeException("the restored room never played the turn")))
      }
    yield assertEquals(played.moves, leafPath(moves.legalMoves))

  test("submitTurn answers the writer's verdict synchronously: refusals, then the applied version"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            val path  = leafPath(roll.legalMoves)
            val other = if roll.seat == Seat.White then Seat.Black else Seat.White
            for
              offTurn <- room.submitTurn(other, path)
              illegal <- room.submitTurn(roll.seat, List("a1a1"))
              applied <- room.submitTurn(roll.seat, path)
              // The turn was consumed, so replaying the exact same path is now the opponent's roll — off-turn again.
              replay <- room.submitTurn(roll.seat, path)
            yield
              assertEquals(offTurn, GameRoom.TurnVerdict.Refused("not your turn"))
              assertEquals(illegal, GameRoom.TurnVerdict.Refused("illegal turn"))
              applied match
                case GameRoom.TurnVerdict.Applied(version, _) =>
                  assert(version > roll.v, s"the applied version ($version) must supersede the roll's (${roll.v})")
                case other => fail(s"expected Applied, got: $other")
              assertEquals(replay, GameRoom.TurnVerdict.Refused("not your turn"))
          }
      }
      .timeoutTo(15.seconds, IO.raiseError(RuntimeException("verdicts did not arrive")))

  test("resign on a finished game answers 'game is over' instead of hanging"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            first  <- room.resign(Seat.White)
            _      <- room.result
            second <- room.resign(Seat.Black)
            replay <- room.resign(Seat.White)
          yield
            assert(first.isInstanceOf[GameRoom.TurnVerdict.Applied], s"expected Applied, got $first")
            assertEquals(second, GameRoom.TurnVerdict.Refused("game is over"))
            assertEquals(replay, GameRoom.TurnVerdict.Refused("game is over"))
      }
      .timeoutTo(10.seconds, IO.raiseError(RuntimeException("the ended-game verdict did not arrive")))

  test("submitTurn on a finished game answers 'game is over' instead of hanging"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            _       <- room.submit(Seat.White, GameCommand.Resign)
            _       <- room.result
            verdict <- room.submitTurn(Seat.Black, List("e2e4"))
          yield assertEquals(verdict, GameRoom.TurnVerdict.Refused("game is over"))
      }
      .timeoutTo(10.seconds, IO.raiseError(RuntimeException("the ended-game verdict did not arrive")))

  test(
    "Race a legal turn against resignations from both seats through the real room inbox: one terminal event, every verdict answered"
  ):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    GameRoom
      .create(seats, dice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            // `subscribe` never terminates on its own; stop collecting shortly after the game has ended.
            eventsFiber <- room.subscribe
              .interruptWhen(room.result.void.delayBy(300.millis).attempt)
              .compile
              .toList
              .start
            roll <- firstMovableRoll(room)
            other = if roll.seat == Seat.White then Seat.Black else Seat.White
            // Three commands submitted concurrently, so the inbox order is whatever the scheduler makes it.
            verdicts <- (
              room.submitTurn(roll.seat, leafPath(roll.legalMoves)),
              room.resign(roll.seat),
              room.resign(other)
            ).parTupled
            over   <- room.result
            events <- eventsFiber.joinWithNever
          yield
            val (turn, resign, otherResign) = verdicts
            val gameOver                    = GameRoom.TurnVerdict.Refused("game is over")
            assertEquals(events.count(_.isInstanceOf[GameEvent.GameEnded]), 1)
            // A first-turn move from the start position never captures a king, so only a resignation can end the game...
            assertEquals(over.termination, Termination.Resign)
            // ...exactly one of the two resignations does, and the other is refused as game over, never left hanging.
            assertEquals(List(resign, otherResign).count(_ == gameOver), 1)
            assertEquals(List(resign, otherResign).count(_.isInstanceOf[GameRoom.TurnVerdict.Applied]), 1)
            // The turn was applied if it ran first, or refused as game over if a resignation beat it.
            turn match
              case GameRoom.TurnVerdict.Applied(_, _)   => ()
              case GameRoom.TurnVerdict.Refused(reason) => assertEquals(reason, "game is over")
      }
      .timeoutTo(15.seconds, IO.raiseError(RuntimeException("race test timed out")))

  private def testSession(
      timeControl: TimeControl,
      remaining: Map[Seat, FiniteDuration],
      turnStartedAt: Option[FiniteDuration]
  ): GameRoom.Session =
    GameRoom.Session(
      state = EngineOps.parse(EngineOps.InitialDfen).getOrElse(fail("parse failed")),
      version = 1L,
      players = seats,
      displayNames = Map.empty,
      ratings = Map.empty,
      dice = DiceSource.commitReveal("test".getBytes("UTF-8")),
      ply = 1L,
      pending = true,
      status = GameStatus.Active,
      timeControl = timeControl,
      remaining = remaining,
      turnStartedAt = turnStartedAt
    )

  test("debit calculates elapsed thinking time and applies Fischer increment"):
    val s0 = testSession(
      timeControl = TimeControl.Fischer(300, 3),
      remaining = Map(Seat.White -> 300.seconds, Seat.Black -> 300.seconds),
      turnStartedAt = Some(10.seconds)
    )
    val (s1, elapsedMs) = GameRoom.debit(s0, Seat.White, stoppedAt = 12500.millis)
    assertEquals(elapsedMs, 2500L)
    assertEquals(s1.turnStartedAt, None)
    // remaining = remainingBefore - elapsed + increment = 300s - 2.5s + 3s = 300.5s = 300500ms
    assertEquals(s1.remaining(Seat.White), 300500.millis)
    // Black's clock untouched
    assertEquals(s1.remaining(Seat.Black), 300.seconds)

  test("debit calculates elapsed thinking time for SuddenDeath without increment"):
    val s0 = testSession(
      timeControl = TimeControl.SuddenDeath(60),
      remaining = Map(Seat.White -> 60.seconds, Seat.Black -> 60.seconds),
      turnStartedAt = Some(1.seconds)
    )
    val (s1, elapsedMs) = GameRoom.debit(s0, Seat.White, stoppedAt = 5200.millis)
    assertEquals(elapsedMs, 4200L)
    assertEquals(s1.turnStartedAt, None)
    // remaining = remainingBefore - elapsed = 60s - 4.2s = 55.8s = 55800ms
    assertEquals(s1.remaining(Seat.White), 55800.millis)

  test("debit calculates elapsed thinking time for Unlimited control"):
    val s0 = testSession(
      timeControl = TimeControl.Unlimited,
      remaining = Map.empty,
      turnStartedAt = Some(10.seconds)
    )
    val (s1, elapsedMs) = GameRoom.debit(s0, Seat.White, stoppedAt = 15.seconds)
    assertEquals(elapsedMs, 5000L)
    assertEquals(s1.turnStartedAt, None)

  test("debit calculates elapsed thinking time for PerMove control"):
    val s0 = testSession(
      timeControl = TimeControl.PerMove(10),
      remaining = Map.empty,
      turnStartedAt = Some(10.seconds)
    )
    val (s1, elapsedMs) = GameRoom.debit(s0, Seat.White, stoppedAt = 11200.millis)
    assertEquals(elapsedMs, 1200L)
    assertEquals(s1.turnStartedAt, None)

  test("debit with unset turnStartedAt yields 0 ms"):
    val s0 = testSession(
      timeControl = TimeControl.Fischer(300, 3),
      remaining = Map(Seat.White -> 300.seconds),
      turnStartedAt = None
    )
    val (s1, elapsedMs) = GameRoom.debit(s0, Seat.White, stoppedAt = 10.seconds)
    assertEquals(elapsedMs, 0L)
    assertEquals(s1.remaining(Seat.White), 303.seconds) // 300s - 0s + 3s increment

  test("pre-existing GameSnapshot JSON without thinkingTimeMs decodes cleanly"):
    import io.circe.syntax.*
    val snap0 = GameSnapshot(
      version = 1L,
      dfen = EngineOps.InitialDfen,
      players = seats,
      seatTokens = Map(Seat.White -> "tok-w", Seat.Black -> "tok-b"),
      serverSeed = "ab12cd34",
      clientSeeds = Map.empty,
      started = true,
      ply = 1L,
      pending = false,
      status = GameStatus.Active,
      timeControl = TimeControl.Unlimited,
      remainingMs = Map.empty,
      lastRoll = List(1, 2, 3),
      turns = Vector(
        TurnRecord(1L, "w", List(1, 1, 4), List("e2e4"), "fen-1", thinkingTimeMs = Some(1234L))
      )
    )
    val json = snap0.asJson.mapObject { obj =>
      obj.add(
        "turns",
        io.circe.Json.arr(
          io.circe.Json.obj(
            "turnNumber"  -> 1L.asJson,
            "activeColor" -> "w".asJson,
            "dice"        -> List(1, 1, 4).asJson,
            "moves"       -> List("e2e4").asJson,
            "fenAfter"    -> "fen-1".asJson
            // thinkingTimeMs explicitly omitted
          )
        )
      )
    }
    val snap = json.as[GameSnapshot].getOrElse(fail("legacy snapshot decode failed"))
    assertEquals(snap.turns.head.thinkingTimeMs, None)

  test("a completed bot game writes non-null thinkingTimeMs on every turn snapshot (#316)"):
    for
      stored <- Ref.of[IO, Option[GameSnapshot]](None)
      white = BotConnection(Principal.Guest("white"), Seat.White, greedy)
      black = BotConnection(Principal.Bot("acme", "greedy"), Seat.Black, greedy)
      dice  = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
      room <- GameRoom
        .create(
          Map(Seat.White -> white.principal, Seat.Black -> black.principal),
          dice,
          persistence = GameRoom.RoomPersistence(s => stored.set(Some(s)))
        )
        .flatMap(made => IO.fromEither(made.left.map(e => RuntimeException(s"room creation failed: $e"))))
      play = (white.run(room).background, black.run(room).background).tupled.use: _ =>
        room.start *> room.result
      _    <- play.timeoutTo(20.seconds, IO.raiseError(RuntimeException("game did not finish in time")))
      snap <- stored.get.map(_.getOrElse(fail("no snapshot persisted")))
    yield
      assert(snap.turns.nonEmpty, "the finished game must have recorded turns")
      assert(
        snap.turns.forall(_.thinkingTimeMs.isDefined),
        s"every turn must have thinkingTimeMs defined: ${snap.turns}"
      )
      assert(
        snap.turns.forall(t => t.thinkingTimeMs.exists(_ >= 0L)),
        s"thinkingTimeMs must be non-negative: ${snap.turns}"
      )

  private val movableDice = new DiceSource:
    def commit: String                                     = "fixed-commit"
    def reveal: String                                     = "fixed-reveal"
    def roll(ply: Long, sW: String, sB: String): List[Int] = List(1, 2, 3)

  for preset <- List("dice-chess", "dice-chess-960", "opening-pawn", "opening-pawn-960") do
    test(s"the $preset room preserves first rolls and rules through restoration"):
      val rules = GameRules.create(preset, 518).fold(fail(_), identity)
      val dice  = new DiceSource:
        def commit: String                                     = "fixture-commit"
        def reveal: String                                     = "fixture-reveal"
        def roll(ply: Long, sW: String, sB: String): List[Int] =
          if ply == 0 then List(2, 1, 1) else if ply == 1 then List(3, 1, 1) else List(4, 1, 1)

      def pendingSnapshot(stored: Ref[IO, Option[GameSnapshot]], ply: Long): IO[GameSnapshot] =
        stored.get.flatMap:
          case Some(snapshot) if snapshot.ply == ply && snapshot.pending => IO.pure(snapshot)
          case _ => IO.sleep(10.millis) *> IO.defer(pendingSnapshot(stored, ply))

      val task = for
        stored <- Ref.of[IO, Option[GameSnapshot]](None)
        persist = GameRoom.RoomPersistence(s => stored.set(Some(s)))
        room <- GameRoom
          .create(
            seats,
            dice,
            GameRoom.GameConfig(origin = GameOrigin.Direct, gameRules = Some(rules)),
            persistence = persist
          )
          .flatMap(result => IO.fromEither(result.leftMap(RuntimeException(_))))
        first    <- firstMovableRoll(room)
        white    <- pendingSnapshot(stored, 1)
        _        <- room.stopForRestart
        restored <- GameRoom
          .restore(white, dice, persistence = persist)
          .flatMap(result => IO.fromEither(result.leftMap(RuntimeException(_))))
        before     <- restored.snapshot
        whiteMove  <- restored.submitTurn(Seat.White, leafPath(first.legalMoves))
        black      <- pendingSnapshot(stored, 2)
        blackMoves <- restored.legalMoves
        blackMove  <- restored.submitTurn(Seat.Black, leafPath(blackMoves.legalMoves))
        nextWhite  <- pendingSnapshot(stored, 3)
        _          <- restored.stopForRestart
      yield
        val openingPawn = rules.rollPolicy == "opening-pawn"
        assertEquals(white.lastRoll, if openingPawn then List(1, 2, 1) else List(2, 1, 1))
        assertEquals(black.lastRoll, if openingPawn then List(1, 3, 1) else List(3, 1, 1))
        assertEquals(nextWhite.lastRoll, List(4, 1, 1))
        assertEquals(before.gameRules, Some(rules))
        assertEquals(before.dfen, white.dfen)
        assert(whiteMove.isInstanceOf[GameRoom.TurnVerdict.Applied], whiteMove.toString)
        assert(blackMove.isInstanceOf[GameRoom.TurnVerdict.Applied], blackMove.toString)
        assertEquals(nextWhite.turns.map(_.dice), Vector(white.lastRoll, black.lastRoll))
      task.timeout(10.seconds)

  test("a restored Chess960 turn preserves the castle that swaps the king and rook"):
    val rules = GameRules.create("dice-chess-960", 0).fold(fail(_), identity)
    val start = GameSnapshot(
      version = 5L,
      dfen = "6k1/8/8/8/8/8/P7/5KR1 w K - 0 1 KRP",
      players = seats,
      seatTokens = Map.empty,
      serverSeed = movableDice.reveal,
      clientSeeds = Map.empty,
      started = true,
      ply = 1L,
      pending = true,
      status = GameStatus.Active,
      timeControl = TimeControl.Unlimited,
      remainingMs = Map.empty,
      lastRoll = List(6, 4, 1),
      turns = Vector.empty,
      origin = Some(GameOrigin.Direct),
      gameRules = Some(rules)
    )
    val path = List("f1g1", "a2a4")
    val task = for
      stored <- Ref.of[IO, Option[GameSnapshot]](None)
      room   <- GameRoom
        .restore(start, movableDice, persistence = GameRoom.RoomPersistence(s => stored.set(Some(s))))
        .flatMap(result => IO.fromEither(result.leftMap(RuntimeException(_))))
      moves   <- room.legalMoves
      verdict <- room.submitTurn(Seat.White, path)
      result  <- stored.get
      _       <- room.stopForRestart
    yield
      assert(moves.legalMoves.children.get("f1g1").exists(_.children.contains("a2a4")))
      assert(verdict.isInstanceOf[GameRoom.TurnVerdict.Applied], verdict.toString)
      val turn = result.flatMap(_.turns.find(_.turnNumber == 1L)).getOrElse(fail("Chess960 turn was not saved"))
      assertEquals(turn.moves, path)
      assertEquals(turn.fenAfter, "6k1/8/8/8/P7/8/8/5RK1 b - a3 0 1")
    task.timeout(10.seconds)

  test("a configured room resumes the pass of a roll that was saved before it could advance"):
    val rules    = GameRules.create("dice-chess-960", 0).fold(fail(_), identity)
    val roll     = List(2, 2, 2)
    val snapshot = GameSnapshot(
      version = 5L,
      dfen = "6k1/8/8/8/8/8/P7/5KR1 w K - 0 1 NNN",
      players = seats,
      seatTokens = Map.empty,
      serverSeed = movableDice.reveal,
      clientSeeds = Map.empty,
      started = true,
      ply = 1L,
      pending = true,
      status = GameStatus.Active,
      timeControl = TimeControl.Unlimited,
      remainingMs = Map.empty,
      lastRoll = roll,
      turns = Vector.empty,
      origin = Some(GameOrigin.Direct),
      gameRules = Some(rules)
    )
    val dice = new DiceSource:
      def commit: String                                     = movableDice.commit
      def reveal: String                                     = movableDice.reveal
      def roll(ply: Long, sW: String, sB: String): List[Int] = List(6, 6, 6)

    val task = for
      pass <- Deferred[IO, TurnRecord]
      persistence = GameRoom.RoomPersistence(s => s.turns.headOption.traverse_(t => pass.complete(t).void))
      room <- GameRoom
        .restore(snapshot, dice, persistence = persistence)
        .flatMap(result => IO.fromEither(result.leftMap(RuntimeException(_))))
      turn <- pass.get
      _    <- room.stopForRestart
    yield
      assertEquals(turn.turnNumber, 1L)
      assertEquals(turn.dice, roll)
      assertEquals(turn.moves, Nil)
      assertEquals(turn.fenAfter, "6k1/8/8/8/8/8/P7/5KR1 b K - 0 1")
    task.timeout(10.seconds)

  test(
    "draw offer: piggybacked on a completed turn enters pre-roll gate, emits DrawOffered and sets drawOffer in PublicGameState"
  ):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            val path  = leafPath(roll.legalMoves)
            val other = if roll.seat == Seat.White then Seat.Black else Seat.White
            for
              snap0 <- room.snapshot
              _ = assertEquals(snap0.mayOfferDraw, Some(true))
              _ = assertEquals(snap0.drawOffer, None)
              offeredFiber <- room.subscribe
                .collectFirst { case e: GameEvent.DrawOffered => e }
                .compile
                .lastOrError
                .start
              _     <- IO.sleep(20.millis)
              _     <- room.submitTurn(roll.seat, path, offerDraw = true)
              event <- offeredFiber.joinWithNever.timeout(5.seconds)
              snap1 <- room.snapshot
            yield
              assertEquals(event.by, roll.seat)
              assertEquals(snap1.activeSeat, other)
              assertEquals(snap1.drawOffer, Some(DrawOffer(pending = true)))
              assertEquals(snap1.dicePending, false) // Pre-roll gate: auto-roll suspended!
              assertEquals(snap1.mayOfferDraw, None)
          }
      }

  test("draw offer: opponent can accept draw via RespondDraw(accept = true) ending game in Draw agreement"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            val path  = leafPath(roll.legalMoves)
            val other = if roll.seat == Seat.White then Seat.Black else Seat.White
            for
              applied1 <- room.submitTurn(roll.seat, path, offerDraw = true)
              _ = assert(applied1.isInstanceOf[GameRoom.TurnVerdict.Applied])
              // Opponent accepts in pre-roll gate
              applied2 <- room.respondDraw(other, accept = true)
              _ = assert(applied2.isInstanceOf[GameRoom.TurnVerdict.Applied])
              res <- room.result
            yield
              assertEquals(res.result, GameResult.Draw)
              assertEquals(res.termination, Termination.Draw)
          }
      }

  test("draw offer: opponent can decline draw explicitly via RespondDraw(accept = false), revealing dice"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            val path  = leafPath(roll.legalMoves)
            val other = if roll.seat == Seat.White then Seat.Black else Seat.White
            for
              _             <- room.submitTurn(roll.seat, path, offerDraw = true)
              declinedFiber <- room.subscribe
                .collectFirst { case e: GameEvent.DrawDeclined => e }
                .compile
                .lastOrError
                .start
              rolledFiber <- room.subscribe
                .collectFirst { case e: GameEvent.DiceRolled => e }
                .compile
                .lastOrError
                .start
              _             <- IO.sleep(20.millis)
              _             <- room.respondDraw(other, accept = false)
              declinedEvent <- declinedFiber.joinWithNever.timeout(5.seconds)
              rolledEvent   <- rolledFiber.joinWithNever.timeout(5.seconds)
              snap          <- room.snapshot
            yield
              assertEquals(declinedEvent.by, other)
              assertEquals(rolledEvent.seat, other)
              assertEquals(snap.drawOffer, None)
              assertEquals(snap.dicePending, true) // Dice now revealed!
              assertEquals(snap.status, GameStatus.Active)
              assertEquals(snap.activeSeat, other)
          }
      }

  test("draw offer: while an offer is pending, dice are unrevealed; accepting after reveal is rejected"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            val path  = leafPath(roll.legalMoves)
            val other = if roll.seat == Seat.White then Seat.Black else Seat.White
            for
              _           <- room.submitTurn(roll.seat, path, offerDraw = true)
              snapBefore  <- room.snapshot
              movesBefore <- room.legalMoves
              _ = assertEquals(snapBefore.dicePending, false) // unrevealed
              _ = assertEquals(snapBefore.drawOffer, Some(DrawOffer(pending = true)))
              _ = assertEquals(movesBefore.version, snapBefore.version)
              _ = assertEquals(movesBefore.dfen, snapBefore.dfen)
              _ = assertEquals(movesBefore.dicePending, snapBefore.dicePending)
              _ = assertEquals(movesBefore.legalMoves, MoveTree.empty)
              // Decline and reveal dice
              _          <- room.respondDraw(other, accept = false)
              snapAfter  <- room.snapshot
              movesAfter <- room.legalMoves
              _ = assertEquals(snapAfter.dicePending, true) // revealed
              _ = assertEquals(snapAfter.drawOffer, None)
              _ = assertEquals(movesAfter.version, snapAfter.version)
              _ = assertEquals(movesAfter.dfen, snapAfter.dfen)
              _ = assertEquals(movesAfter.dicePending, snapAfter.dicePending)
              _ = assertEquals(movesAfter.legalMoves, treeFor(snapAfter.dfen))
              // Attempting to accept draw after reveal is rejected
              lateAccept <- room.respondDraw(other, accept = true)
            yield
              assert(lateAccept.isInstanceOf[GameRoom.TurnVerdict.Refused])
              assertEquals(lateAccept.asInstanceOf[GameRoom.TurnVerdict.Refused].reason, "no draw offer pending")
          }
      }

  test("draw offer: submitting moves during pre-roll gate before dice reveal is rejected"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            val path  = leafPath(roll.legalMoves)
            val other = if roll.seat == Seat.White then Seat.Black else Seat.White
            for
              _ <- room.submitTurn(roll.seat, path, offerDraw = true)
              // Try to submit moves while pre-roll gate is open
              prematureMove <- room.submitTurn(other, List("e7e5"))
              _ = assert(prematureMove.isInstanceOf[GameRoom.TurnVerdict.Refused])
              // Decline draw offer -> reveals dice
              _     <- room.respondDraw(other, accept = false)
              moves <- room.legalMoves
              path2 = leafPath(moves.legalMoves)
              validMove <- room.submitTurn(other, path2)
            yield assert(validMove.isInstanceOf[GameRoom.TurnVerdict.Applied])
          }
      }

  test("draw offer: opponent declining explicitly and moving enforces alternation anti-spam"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            val path1 = leafPath(roll1.legalMoves)
            for
              // 1. White offers draw
              _     <- room.submitTurn(roll1.seat, path1, offerDraw = true)
              snap1 <- room.snapshot
              _ = assertEquals(snap1.drawOffer, Some(DrawOffer(pending = true)))
              // 2. Black declines explicitly and plays their turn
              _      <- room.respondDraw(snap1.activeSeat, accept = false)
              moves2 <- room.legalMoves
              path2 = leafPath(moves2.legalMoves)
              _ <- room.submitTurn(snap1.activeSeat, path2, offerDraw = false)
              // 3. Back to White's turn: drawOffer is None, and White may NOT offer draw (Option A alternation)
              snap2 <- room.snapshot
              _ = assertEquals(snap2.activeSeat, roll1.seat)
              _ = assertEquals(snap2.drawOffer, None)
              _ = assertEquals(snap2.mayOfferDraw, Some(false))
              // 4. If White tries to offer again, turn is applied but offer is ignored
              moves3 <- room.legalMoves
              path3 = leafPath(moves3.legalMoves)
              applied3 <- room.submitTurn(roll1.seat, path3, offerDraw = true)
              _ = assert(applied3.isInstanceOf[GameRoom.TurnVerdict.Applied])
              snap3 <- room.snapshot
              _ = assertEquals(snap3.drawOffer, None) // ignored!
            yield ()
          }
      }

  test("draw offer: pending draw offer and unrevealed-dice state survive room restart"):
    val dice = DiceSource.commitReveal("server-seed-fixture".getBytes("UTF-8"))
    for
      stored <- Ref.of[IO, Option[GameSnapshot]](None)
      room   <- GameRoom
        .create(
          seats,
          dice,
          tuning = GameRoom.RoomTuning(seedGrace = 10.seconds),
          persistence = GameRoom.RoomPersistence(s => stored.set(Some(s)))
        )
        .flatMap(made => IO.fromEither(made.left.map(e => RuntimeException(s"room creation failed: $e"))))
      roll1 <- firstMovableRoll(room)
      path1 = leafPath(roll1.legalMoves)
      _    <- room.submitTurn(roll1.seat, path1, offerDraw = true)
      snap <- stored.get.map(_.getOrElse(fail("no snapshot persisted")))
      _ = assertEquals(snap.pendingDrawOffer, Some(roll1.seat))
      _ = assertEquals(snap.lastDrawOfferer, Some(roll1.seat))
      restoredDice <- IO.fromEither(DiceSource.fromHexSeed(snap.serverSeed).left.map(RuntimeException(_)))
      restored     <- GameRoom
        .restore(snap, restoredDice)
        .flatMap(made => IO.fromEither(made.left.map(e => RuntimeException(s"restore failed: $e"))))
      restoredSnap <- restored.snapshot
      _     = assertEquals(restoredSnap.drawOffer, Some(DrawOffer(pending = true)))
      _     = assertEquals(restoredSnap.dicePending, false) // Pre-roll gate preserved!
      _     = assertEquals(restoredSnap.mayOfferDraw, None)
      other = if roll1.seat == Seat.White then Seat.Black else Seat.White
      _   <- restored.respondDraw(other, accept = true)
      res <- restored.result
    yield
      assertEquals(res.result, GameResult.Draw)
      assertEquals(res.termination, Termination.Draw)

  test("draw offer: a declined offer neither skips nor repeats a dice roll index (#331)"):
    // The published verification procedure derives roll N from the game's Nth turn — consecutive turns must consume
    // consecutive indices, exactly once each. A constant DiceSource (movableDice above) cannot see a violation, which
    // is how #327 shipped one: the pre-roll gate advanced `ply` and the post-decline reveal then rolled with the
    // already-advanced value, so one index was skipped and the next one rolled twice — the offerer, having seen the
    // responder's dice, knew their own next roll in advance. Record the requested indices instead of the dice.
    val rolledPlies   = new java.util.concurrent.atomic.AtomicReference[Vector[Long]](Vector.empty)
    val recordingDice = new DiceSource:
      def commit: String                                     = "fixed-commit"
      def reveal: String                                     = "fixed-reveal"
      def roll(ply: Long, sW: String, sB: String): List[Int] =
        rolledPlies.updateAndGet(_ :+ ply)
        List(1, 2, 3)
    def awaitRolls(n: Int): IO[Vector[Long]] =
      IO.delay(rolledPlies.get)
        .flatMap(v => if v.sizeIs >= n then IO.pure(v) else IO.sleep(20.millis) *> awaitRolls(n))
        .timeoutTo(5.seconds, IO.raiseError(RuntimeException(s"roll #$n never happened")))
    GameRoom
      .create(seats, recordingDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            val path1 = leafPath(roll1.legalMoves)
            val other = if roll1.seat == Seat.White then Seat.Black else Seat.White
            for
              // Turn 1 completes with a draw offer; turn 2 opens as the pre-roll gate, no dice rolled yet.
              _ <- room.submitTurn(roll1.seat, path1, offerDraw = true)
              // Declining rolls turn 2's dice; the verdict answers only after the reveal.
              _      <- room.respondDraw(other, accept = false)
              _      <- awaitRolls(2)
              moves2 <- room.legalMoves
              // Turn 2 completes without an offer, so turn 3 auto-rolls.
              _      <- room.submitTurn(other, leafPath(moves2.legalMoves))
              rolled <- awaitRolls(3)
            yield assertEquals(rolled.take(3), Vector(0L, 1L, 2L))
          }
      }

  test("a configured room restores the reserved second roll after a durable draw decline"):
    val rules = GameRules.create("opening-pawn", 518).fold(fail(_), identity)
    val dice  = new DiceSource:
      def commit: String                                     = movableDice.commit
      def reveal: String                                     = movableDice.reveal
      def roll(ply: Long, sW: String, sB: String): List[Int] = ply match
        case 0L => List(2, 1, 1)
        case 1L => List(3, 1, 1)
        case _  => List(4, 1, 1)

    val task = for
      declined <- Deferred[IO, GameSnapshot]
      saved    <- Ref.of[IO, Option[TurnRecord]](None)
      persistence = GameRoom.RoomPersistence { snapshot =>
        declined
          .complete(snapshot)
          .void
          .whenA(
            snapshot.ply == 2L && snapshot.pending && snapshot.pendingDrawOffer.isEmpty && snapshot.lastRoll.isEmpty
          )
      }
      interruption <- GameRoom
        .create(
          seats,
          dice,
          GameRoom.GameConfig(origin = GameOrigin.Direct, gameRules = Some(rules)),
          persistence = persistence
        )
        .flatMap(result => IO.fromEither(result.leftMap(RuntimeException(_))))
        .bracket { room =>
          for
            first <- firstMovableRoll(room)
            _     <- room.submitTurn(Seat.White, leafPath(first.legalMoves), offerDraw = true)
            _     <- room.respondDraw(Seat.Black, accept = false)
            crash <- declined.get
            moves <- room.legalMoves
          yield (crash, leafPath(moves.legalMoves))
        }(_.stopForRestart)
      (snapshot, path)        = interruption
      _                       = assert(path.nonEmpty, "the uninterrupted room must have a legal second turn")
      persistenceAfterRestart = GameRoom.RoomPersistence(s =>
        s.turns.find(_.turnNumber == 2L).traverse_(t => saved.set(Some(t)))
      )
      verdict <- GameRoom
        .restore(snapshot, dice, persistence = persistenceAfterRestart)
        .flatMap(result => IO.fromEither(result.leftMap(RuntimeException(_))))
        .bracket(_.submitTurn(Seat.Black, path))(_.stopForRestart)
      played <- saved.get
    yield
      assert(verdict.isInstanceOf[GameRoom.TurnVerdict.Applied], verdict.toString)
      val turn = played.getOrElse(fail("the restored room did not save its second turn"))
      assertEquals(turn.dice, List(1, 3, 1))
      assertEquals(turn.moves, path)
    task.timeout(10.seconds)

  test("draw offer standing flag: rider and flag both set deliver exactly one offer"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            val path1 = leafPath(roll1.legalMoves)
            for
              armRes <- room.armDrawOffer(roll1.seat, armed = true)
              _ = assertEquals(armRes, DrawOfferArmed(armed = true))
              _     <- room.submitTurn(roll1.seat, path1, offerDraw = true)
              snap1 <- room.snapshot
              _ = assertEquals(snap1.drawOffer, Some(DrawOffer(pending = true)))
              // Flag cleared after consumption
              statusAfter <- room.drawOfferArmedStatus(roll1.seat)
              _ = assertEquals(statusAfter, DrawOfferArmed(armed = false))
            yield ()
          }
      }

  test("draw offer standing flag: arm during opponent's turn then forced pass delivers the offer"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            val path1 = leafPath(roll1.legalMoves)
            val other = if roll1.seat == Seat.White then Seat.Black else Seat.White
            for
              // Arm the opponent (other) while roll1.seat is on move
              armRes <- room.armDrawOffer(other, armed = true)
              _ = assertEquals(armRes, DrawOfferArmed(armed = true))
              // roll1.seat plays their turn
              _ <- room.submitTurn(roll1.seat, path1, offerDraw = false)
              // Now other is on move. other completes their turn
              moves2 <- room.legalMoves
              _      <- room.submitTurn(other, leafPath(moves2.legalMoves), offerDraw = false)
              // other's standing offer was consumed and delivered to roll1.seat!
              snap2 <- room.snapshot
              _ = assertEquals(snap2.activeSeat, roll1.seat)
              _ = assertEquals(snap2.drawOffer, Some(DrawOffer(pending = true)))
            yield ()
          }
      }

  test("draw offer standing flag: arm then king capture discards the offer"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            for
              _ <- room.armDrawOffer(roll1.seat, armed = true)
              // Resign or king capture ends game
              _    <- room.submit(roll1.seat, GameCommand.Resign)
              over <- room.result
              snap <- room.snapshot
              _ = assertEquals(over.termination, Termination.Resign)
              _ = assertEquals(snap.drawOffer, None) // offer discarded!
            yield ()
          }
      }

  test("draw offer standing flag: cooldown counting and reset by opponent offer"):
    GameRoom
      .create(
        seats,
        movableDice,
        tuning = GameRoom.RoomTuning(seedGrace = 10.seconds, drawReofferTurns = 3)
      )
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            val path1 = leafPath(roll1.legalMoves)
            val other = if roll1.seat == Seat.White then Seat.Black else Seat.White
            for
              // Turn 1: White offers draw
              _ <- room.submitTurn(roll1.seat, path1, offerDraw = true)
              // Black declines
              _ <- room.respondDraw(other, accept = false)
              // Turn 2: White tries to arm -> cooldown!
              armFail1 <- room.armDrawOffer(roll1.seat, armed = true)
              _ = assertEquals(
                armFail1,
                DrawOfferArmed(armed = false, reason = Some("draw offer cooldown"), availableAfterTurns = Some(3))
              )
              // Turn 2: Black plays turn with offerDraw = true (opponent offers)
              moves2 <- room.legalMoves
              _      <- room.submitTurn(other, leafPath(moves2.legalMoves), offerDraw = true)
              // White declines Black's offer
              _ <- room.respondDraw(roll1.seat, accept = false)
              // Opponent offered, so White can arm again immediately!
              armSuccess <- room.armDrawOffer(roll1.seat, armed = true)
              _ = assertEquals(armSuccess, DrawOfferArmed(armed = true))
            yield ()
          }
      }

  test("draw offer standing flag: toggle limit enforced (10 changes per seat per turn)"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            for
              // Perform 10 toggles
              _     <- room.armDrawOffer(roll1.seat, true)
              _     <- room.armDrawOffer(roll1.seat, false)
              _     <- room.armDrawOffer(roll1.seat, true)
              _     <- room.armDrawOffer(roll1.seat, false)
              _     <- room.armDrawOffer(roll1.seat, true)
              _     <- room.armDrawOffer(roll1.seat, false)
              _     <- room.armDrawOffer(roll1.seat, true)
              _     <- room.armDrawOffer(roll1.seat, false)
              _     <- room.armDrawOffer(roll1.seat, true)
              res10 <- room.armDrawOffer(roll1.seat, false)
              _ = assertEquals(res10, DrawOfferArmed(armed = false))
              // 11th toggle refused
              res11 <- room.armDrawOffer(roll1.seat, true)
              _ = assertEquals(res11, DrawOfferArmed(armed = false, reason = Some("too many draw toggles")))
            yield ()
          }
      }

  test("draw offer standing flag: responder decline clears responder's own flag"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            val path1 = leafPath(roll1.legalMoves)
            val other = if roll1.seat == Seat.White then Seat.Black else Seat.White
            for
              // Black (other) arms standing flag while White is on move
              armRes <- room.armDrawOffer(other, armed = true)
              _ = assertEquals(armRes, DrawOfferArmed(armed = true))
              // White offers draw
              _ <- room.submitTurn(roll1.seat, path1, offerDraw = true)
              // Black declines White's draw offer
              _ <- room.respondDraw(other, accept = false)
              // Black's standing flag is cleared!
              statusAfter <- room.drawOfferArmedStatus(other)
              _ = assertEquals(statusAfter, DrawOfferArmed(armed = false))
            yield ()
          }
      }

  test("draw offer standing flag: by default the right passes to the decliner and does not return on its own"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll1 =>
            val offerer = roll1.seat
            val other   = if offerer == Seat.White then Seat.Black else Seat.White
            for
              _ <- room.submitTurn(offerer, leafPath(roll1.legalMoves), offerDraw = true)
              _ <- room.respondDraw(other, accept = false)
              // The offerer completes several more turns; the right still belongs to the opponent.
              _ <- List.fill(3)(()).traverse_ { _ =>
                (room.snapshot, room.legalMoves).flatMapN { (snap, moves) =>
                  room.submitTurn(snap.activeSeat, leafPath(moves.legalMoves)).void
                }
              }
              refused <- room.armDrawOffer(offerer, armed = true)
              snap    <- room.snapshot
            yield
              // No number is quoted, because no number would arrive.
              assertEquals(
                refused,
                DrawOfferArmed(armed = false, reason = Some("opponent must offer next"), availableAfterTurns = None)
              )
              assertEquals(snap.mayOfferDrawBy.map(_.white), Some(offerer != Seat.White))
          }
      }

  test("draw offer standing flag: re-arming the value a seat already holds is free"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            for
              // Twenty re-sends of the same value, twice the per-turn budget, all no-ops.
              answers <- List.fill(20)(()).traverse(_ => room.armDrawOffer(roll.seat, armed = true))
              // The budget is untouched, so a genuine change still lands.
              changed <- room.armDrawOffer(roll.seat, armed = false)
            yield
              assert(answers.forall(_ == DrawOfferArmed(armed = true)), s"a re-send must be a free no-op: $answers")
              assertEquals(changed, DrawOfferArmed(armed = false))
          }
      }

  test("draw offer standing flag: the toggle budget is reset for the seat whose turn begins"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap {
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          firstMovableRoll(room).flatMap { roll =>
            val waiting = if roll.seat == Seat.White then Seat.Black else Seat.White
            for
              // The waiting seat spends its whole budget while the other side is on move.
              _     <- (1 to 10).toList.traverse_(i => room.armDrawOffer(waiting, armed = i % 2 == 1).void)
              spent <- room.armDrawOffer(waiting, armed = true)
              _ = assertEquals(spent.reason, Some("too many draw toggles"))
              // The turn passes to it; the new turn must come with a fresh budget.
              _       <- room.submitTurn(roll.seat, leafPath(roll.legalMoves))
              renewed <- room.armDrawOffer(waiting, armed = true)
            yield assertEquals(renewed, DrawOfferArmed(armed = true))
          }
      }

  test("armDrawOffer and disarmDrawOffer on a finished game answer 'game is over' (#106)"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap:
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            _      <- room.submit(Seat.White, GameCommand.Resign)
            _      <- room.result
            arm    <- room.armDrawOffer(Seat.White)
            disarm <- room.disarmDrawOffer(Seat.White)
          yield
            assertEquals(arm, GameRoom.DrawArmVerdict.Refused("game is over"))
            assertEquals(disarm, GameRoom.DrawDisarmVerdict.Refused("game is over"))

  test("armDrawOffer and disarmDrawOffer lifecycle and noop on active game (#106)"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap:
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            arm1 <- room.armDrawOffer(Seat.White)
            _ = assertEquals(arm1, GameRoom.DrawArmVerdict.Armed)
            arm2 <- room.armDrawOffer(Seat.White)
            _ = assertEquals(arm2, GameRoom.DrawArmVerdict.Noop)
            dis1 <- room.disarmDrawOffer(Seat.White)
            _ = assertEquals(dis1, GameRoom.DrawDisarmVerdict.Disarmed)
            dis2 <- room.disarmDrawOffer(Seat.White)
            _ = assertEquals(dis2, GameRoom.DrawDisarmVerdict.Noop)
            specArm <- room.armDrawOffer(Seat.Spectator)
            _ = assertEquals(specArm, GameRoom.DrawArmVerdict.Refused("spectator cannot arm draw offer"))
            specDis <- room.disarmDrawOffer(Seat.Spectator)
            _ = assertEquals(specDis, GameRoom.DrawDisarmVerdict.Refused("spectator cannot arm draw offer"))
          yield ()

  test("activeBotGame derives row atomically and returns None when game ends (#106)"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap:
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            beforeEnd <- room.activeBotGame(Seat.White)
            _ = assert(beforeEnd.isDefined)
            _ = assertEquals(beforeEnd.get.mayOfferDraw, true)
            _ = assertEquals(beforeEnd.get.drawOfferArmed, false)
            _ = assertEquals(beforeEnd.get.decision, None)
            _        <- room.submit(Seat.White, GameCommand.Resign)
            _        <- room.result
            afterEnd <- room.activeBotGame(Seat.White)
            _ = assertEquals(afterEnd, None)
          yield ()

  test("spectator cannot submit seed, resign, or respond to draw offer"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap:
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            // Spectator seed submission emits a Rejected event
            ready        <- Deferred[IO, Unit]
            seedRejFiber <- room.subscribe
              .evalTap(_ => ready.complete(()).attempt.void)
              .collectFirst { case e: GameEvent.Rejected => e }
              .compile
              .lastOrError
              .start
            _       <- ready.get
            _       <- room.submit(Seat.Spectator, GameCommand.SubmitSeed("some-valid-client-seed-1234"))
            seedRej <- seedRejFiber.joinWithNever
            _ = assertEquals(seedRej.reason, "spectator cannot submit a seed")
            // Spectator resign is refused synchronously
            resignRes <- room.resign(Seat.Spectator)
            _ = assertEquals(resignRes, GameRoom.TurnVerdict.Refused("spectator cannot resign"))
            // Spectator draw response is refused synchronously
            drawRes <- room.respondDraw(Seat.Spectator, accept = true)
            _ = assertEquals(drawRes, GameRoom.TurnVerdict.Refused("spectator cannot respond to draw offer"))
          yield ()

  test("respondDraw refuses 'not your turn' when off-turn or dice not pending"):
    GameRoom
      .create(seats, movableDice, tuning = GameRoom.RoomTuning(seedGrace = 10.seconds))
      .flatMap:
        case Left(error) => IO.raiseError(RuntimeException(s"room creation failed: $error"))
        case Right(room) =>
          for
            roll <- firstMovableRoll(room)
            other = if roll.seat == Seat.White then Seat.Black else Seat.White
            verdict <- room.respondDraw(other, accept = false)
            _ = assertEquals(verdict, GameRoom.TurnVerdict.Refused("not your turn"))
          yield ()
