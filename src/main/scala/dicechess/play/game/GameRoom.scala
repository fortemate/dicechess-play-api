package dicechess.play.game

import cats.effect.{Deferred, Fiber, IO, Outcome, Ref, Resource}
import cats.effect.std.{Console, Queue}
import cats.syntax.all.*
import dicechess.engine.domain.{GameState, Move, RulesConfig}
import dicechess.play.core.*
import dicechess.play.core.LaboratoryProtocol as Lab
import dicechess.play.dice.DiceSource
import dicechess.play.store.{
  GameSnapshot,
  InvitationGate,
  LaboratoryStorage,
  TurnRecord,
  RematchStartup,
  RematchStartupPhase,
  CorruptRematchRecord,
  RematchTransitionRejected
}
import java.time.Instant
import fs2.Stream

import java.security.SecureRandom
import scala.concurrent.duration.*

/** The authoritative game room. A single consumer fiber drains an inbox and is the only writer of game state (the
  * mailbox-serialization an actor gives, without the framework); all reads are lock-free via `Ref.get`. Events fan out
  * to every subscriber (both players plus spectators) through per-subscriber bounded queues.
  *
  * The room is transport-agnostic: its only surface is `subscribe` / `submit` / `start`, so a human over WebSocket and
  * a bot over HTTP attach as adapters (see PlayerConnection).
  *
  * Fan-out never back-pressures the writer: each subscriber owns a bounded queue and the writer publishes with a
  * non-blocking `tryOffer`. A subscriber that falls `fanOutBuffer` events behind (a paused, half-open, or dead client,
  * including a 24/7 bot) is dropped — its stream is interrupted — rather than blocking the consumer fiber and freezing
  * the game for everyone.
  */
final class GameRoom private (
    stateRef: Ref[IO, GameRoom.Session],
    inbox: Queue[IO, GameRoom.Msg],
    subscribers: Ref[IO, Map[Long, GameRoom.Subscriber]],
    nextSubscriberId: Ref[IO, Long],
    fanOutBuffer: Int,
    seatTokens: Map[Seat, String],
    idleCheck: FiniteDuration,
    done: Deferred[IO, GameOver],
    presence: Ref[IO, Map[Seat, Int]],
    rematchConnections: Ref[IO, Map[GameRoom.PresenceLease, GameRoom.LeasePresence]],
    graceFibers: Ref[IO, Map[Seat, Fiber[IO, Throwable, Unit]]],
    disconnectGrace: FiniteDuration,
    seedGrace: FiniteDuration,
    persist: GameSnapshot => IO[Unit],
    mode: Durability,
    stalledRef: Ref[IO, Boolean],
    inFlightReply: Ref[IO, Option[Deferred[IO, GameRoom.TurnVerdict]]],
    initialJoin: Option[GameRoom.InitialJoinGate],
    consumerFiber: Ref[IO, Option[Fiber[IO, Throwable, Unit]]]
):
  import GameRoom.*

  /** Current state, then the live event feed — so a late subscriber can still act. The stream completes once the game
    * is over (after emitting the terminal event, or immediately for someone who joins an already-finished game), so the
    * transport can close the connection instead of holding it open forever.
    *
    * A subscriber that registers concurrently with an `emit` may see the same version twice (once in the snapshot, once
    * live); that overlap is intentional — it guarantees at-least-once delivery, and clients de-duplicate by `version`.
    */
  def subscribe: Stream[IO, GameEvent] =
    Stream
      .resource(Resource.make(register)(sub => unregister(sub.id)))
      .flatMap: sub =>
        val snapshot =
          Stream.eval(
            (stateRef.get, IO.monotonic)
              .mapN((s, now) => GameEvent.Snapshot(s.version, s.publicAt(now), snapshotHistory(s)))
          )
        val live = Stream.fromQueueUnterminated(sub.queue)
        (snapshot ++ live)
          .interruptWhen(sub.dropped.get.attempt)
          .takeThrough(event => !isTerminal(event))

  private def register: IO[Subscriber] =
    for
      id      <- nextSubscriberId.getAndUpdate(_ + 1)
      queue   <- Queue.bounded[IO, GameEvent](fanOutBuffer)
      dropped <- Deferred[IO, Unit]
      sub = Subscriber(id, queue, dropped)
      _ <- subscribers.update(_.updated(id, sub))
    yield sub

  private def unregister(id: Long): IO[Unit] = subscribers.update(_.removed(id))

  /** Fan out to every subscriber without ever parking the writer: `tryOffer` is non-blocking, and a subscriber whose
    * queue is full has fallen too far behind, so it is dropped (its stream interrupted) instead of stalling the game.
    */
  private def broadcast(event: GameEvent): IO[Unit] =
    subscribers.get.flatMap: subs =>
      subs.values.toList.traverse_ { sub =>
        sub.queue.tryOffer(event).flatMap {
          case true  => IO.unit
          case false => sub.dropped.complete(()).attempt.void
        }
      }

  private def isTerminal(event: GameEvent): Boolean = event match
    case GameEvent.GameEnded(_, _, _, _) => true
    case GameEvent.Snapshot(_, ps, _)    =>
      ps.status match
        case GameStatus.Ended(_) => true
        case GameStatus.Active   => false
    case _ => false

  /** Hand a command to the writer, stamping it with the receive time so a timed game charges only the player's thinking
    * time — not the queue-wait or the engine validation that follows.
    */
  def submit(seat: Seat, command: GameCommand): IO[Unit] =
    IO.monotonic.flatMap(receivedAt => inbox.offer(Msg.Command(seat, command, receivedAt, reply = None)))

  /** A private, versioned reply; an identical retry is valid even after the writer has ended. */
  def submitLaboratory(seat: Seat, command: Lab.Command): IO[Either[Lab.Rejection, Lab.Receipt]] =
    def current: IO[Either[Lab.Rejection, Lab.Receipt]] = stateRef.get.map(s =>
      LaboratoryTurns
        .admit(s, seat, command)
        .flatMap(
          _.toRight(LaboratoryTurns.rejection(s, Some(command.commandId), Lab.ErrorCode.GameEnded, GameOverReason))
        )
    )
    stateRef.get.flatMap: s =>
      LaboratoryTurns.admit(s, seat, command) match
        case Left(error)          => IO.pure(Left(error))
        case Right(Some(receipt)) => IO.pure(Right(receipt))
        case Right(None)          =>
          for
            reply  <- Deferred[IO, Either[Lab.Rejection, Lab.Receipt]]
            at     <- IO.monotonic
            _      <- inbox.offer(Msg.Laboratory(seat, command, at, reply))
            result <- IO.race(reply.get, done.get).flatMap(_.fold(IO.pure, _ => current))
          yield result

  def rejectLaboratory(
      commandId: Option[String],
      code: Lab.ErrorCode = Lab.ErrorCode.InvalidCommand
  ): IO[Lab.Rejection] =
    stateRef.get.map(s => LaboratoryTurns.rejection(s, commandId, code, "invalid laboratory command"))

  def isLaboratory: IO[Boolean] = stateRef.get.map(_.lab.isDefined)

  /** Submit the turn (with optional draw offer) and await the writer's verdict: `Applied` with the `TurnPlayed`
    * version, or `Refused` with the same reason the stream's `Rejected` carries — the synchronous feedback surface for
    * polling bots. The verdict is answered only after the outcome event is persisted and broadcast, so a 200 to the
    * caller is already durable. Stream events are unchanged.
    */
  def submitTurn(seat: Seat, moves: List[String], offerDraw: Boolean = false): IO[TurnVerdict] =
    enqueueTurn(seat, moves, offerDraw).flatten

  /** Linearize a turn command in the room inbox, returning the separate effect that awaits its durable verdict.
    *
    * Webhook delivery uses the split deliberately: its cross-instance registration fence is held only through the
    * current-registration check and this enqueue, then released before awaiting the writer. The writer persists via the
    * same Postgres pool, so holding a database connection while waiting for the verdict could otherwise self-starve the
    * pool. Existing callers use [[submitTurn]] and observe exactly the same behaviour.
    */
  def enqueueTurn(seat: Seat, moves: List[String], offerDraw: Boolean = false): IO[IO[TurnVerdict]] =
    stateRef.get.flatMap: s =>
      // The writer fiber stops once the game ends, so an ended room would never drain the inbox — answer eagerly.
      // (A game ending in the gap between this check and the offer is answered by the writer's post-end drain, or —
      // if the offer lands after that drain — caught by the caller's verdict timeout.)
      if s.ended then IO.pure(IO.pure(TurnVerdict.Refused(GameOverReason)))
      else
        (Deferred[IO, TurnVerdict], IO.monotonic).flatMapN: (reply, receivedAt) =>
          inbox
            .offer(Msg.Command(seat, GameCommand.SubmitTurn(moves, offerDraw), receivedAt, Some(reply)))
            .as(reply.get)

  /** Arm or disarm a standing draw offer flag for `seat`. Refusals are private. */
  def armDrawOffer(seat: Seat, armed: Boolean): IO[DrawOfferArmed] =
    stateRef.get.flatMap { s =>
      if s.ended then IO.pure(DrawOfferArmed(armed = false, reason = Some(GameOverReason)))
      else
        Deferred[IO, DrawOfferArmed].flatMap { reply =>
          inbox.offer(Msg.ArmDrawOfferMsg(seat, armed, reply)) *>
            IO.race(reply.get, done.get).map {
              case Left(res) => res
              case Right(_)  => DrawOfferArmed(armed = false, reason = Some(GameOverReason))
            }
        }
    }

  /** Current armed status for `seat` (for initial frame after Snapshot on connect). */
  def drawOfferArmedStatus(seat: Seat): IO[DrawOfferArmed] =
    stateRef.get.map { s =>
      if seat.side.isEmpty then DrawOfferArmed(armed = false, reason = Some("spectator cannot arm draw offer"))
      else if s.ended then DrawOfferArmed(armed = false, reason = Some(GameOverReason))
      else DrawOfferArmed(armed = s.armedDrawOffer.getOrElse(seat, false))
    }

  /** Arm the standing draw-offer flag for `seat` (#106). */
  def armDrawOffer(seat: Seat): IO[DrawArmVerdict] =
    stateRef.get.flatMap: s =>
      val wasArmed = s.armedDrawOffer.getOrElse(seat, false)
      armDrawOffer(seat, armed = true).map: res =>
        res.reason match
          case Some(r) => DrawArmVerdict.Refused(r, res.availableAfterTurns)
          case None    => if wasArmed then DrawArmVerdict.Noop else DrawArmVerdict.Armed

  /** Disarm a previously armed draw-offer flag for `seat` (#106). */
  def disarmDrawOffer(seat: Seat): IO[DrawDisarmVerdict] =
    stateRef.get.flatMap: s =>
      val wasArmed = s.armedDrawOffer.getOrElse(seat, false)
      armDrawOffer(seat, armed = false).map: res =>
        res.reason match
          case Some(r) => DrawDisarmVerdict.Refused(r)
          case None    => if !wasArmed then DrawDisarmVerdict.Noop else DrawDisarmVerdict.Disarmed

  /** Active bot game row for `seat` (#106), derived atomically from a single Session snapshot. Returns `None` if the
    * room has ended.
    */
  def activeBotGame(seat: Seat): IO[Option[BotGameRow]] =
    IO.monotonic.flatMap: now =>
      stateRef.get.map: s =>
        if s.status != GameStatus.Active then None
        else
          val pub      = s.publicAt(now)
          val decision = Option.when(s.pendingDrawOffer.exists(_ != seat))("drawResponse")
          val mayOffer = s.mayOffer(seat)
          val armed    = s.armedDrawOffer.getOrElse(seat, false)
          Some(
            BotGameRow(
              pub.activeSeat,
              pub.dicePending,
              pub.timeControl,
              pub.clocks,
              pub.version,
              decision,
              mayOffer,
              armed,
              pub.gameRules
            )
          )

  /** Respond to a pending draw offer (accept or decline explicitly) and await the writer's verdict. */
  def respondDraw(seat: Seat, accept: Boolean): IO[TurnVerdict] =
    enqueueDrawResponse(seat, accept).flatten

  /** The draw-decision equivalent of [[enqueueTurn]]; see that method for the database-fence rationale. */
  def enqueueDrawResponse(seat: Seat, accept: Boolean): IO[IO[TurnVerdict]] =
    stateRef.get.flatMap: s =>
      if s.ended then IO.pure(IO.pure(TurnVerdict.Refused(GameOverReason)))
      else
        (Deferred[IO, TurnVerdict], IO.monotonic).flatMapN: (reply, receivedAt) =>
          inbox.offer(Msg.Command(seat, GameCommand.RespondDraw(accept), receivedAt, Some(reply))).as(reply.get)

  /** Resign the game and await the writer's verdict. */
  def resign(seat: Seat): IO[TurnVerdict] =
    enqueueResign(seat).flatten

  /** The resignation equivalent of [[enqueueTurn]]; see that method for the database-fence rationale. */
  def enqueueResign(seat: Seat): IO[IO[TurnVerdict]] =
    stateRef.get.flatMap: s =>
      if s.ended then IO.pure(IO.pure(TurnVerdict.Refused(GameOverReason)))
      else
        (Deferred[IO, TurnVerdict], IO.monotonic).flatMapN: (reply, receivedAt) =>
          inbox.offer(Msg.Command(seat, GameCommand.Resign, receivedAt, Some(reply))).as(reply.get)

  /** Begin the game (roll the first turn). Call after subscribers have attached. */
  def start: IO[Unit] = inbox.offer(Msg.Begin)

  private def resumeConfiguredGame: IO[Unit] = inbox.offer(Msg.ResumeConfiguredTurn)

  // The companion factories are the only callers; keep the startup effect private to this class and companion.
  private val runConsumer: IO[Unit] =
    supervisedConsume.start.flatMap(fiber => consumerFiber.set(Some(fiber)))

  private def completeRestored(over: GameOver): IO[Unit] = done.complete(over).void

  /** Process shutdown: required rooms leave their last committed snapshot for bootstrap recovery. */
  private[play] def stopForRestart: IO[Unit] =
    consumerFiber.getAndSet(None).flatMap(_.traverse_(_.cancel)) *>
      graceFibers.getAndSet(Map.empty).flatMap(_.values.toList.traverse_(_.cancel))

  /** Terminate a room that was constructed but could not be committed by its caller. The abort is serialized through
    * the room inbox, preserving the single-writer invariant and producing the same auditable technical result as any
    * other internal room failure.
    */
  private[play] def abort: IO[Unit] =
    stateRef.get.flatMap: state =>
      if state.ended then IO.unit
      else inbox.offer(Msg.Abort) *> done.get.void

  /** Bind `seat` to the identity that just redeemed its join token, if [[GameRoom.claimable]] allows it (#285). Answers
    * whether the seat was actually rebound, so a caller can log or test the outcome; `false` is the ordinary case, not
    * an error — every game that already has two distinct players says no.
    *
    * Possession of the token still grants PLAY regardless of the answer; this only decides whose name the game is
    * recorded under. `game_results` is written at game end from the final seating, so a rebind here is what puts the
    * game into the right player's history.
    */
  def claimSeat(
      seat: Seat,
      claimer: Principal,
      displayName: Option[String],
      rating: Option[Double] = None
  ): IO[Boolean] =
    stateRef.get.flatMap: s =>
      // The writer fiber stops once the game ends, so an ended room would never drain the inbox — answer eagerly.
      if s.ended || !GameRoom.claimable(s.players, seat, claimer) then IO.pure(false)
      else
        Deferred[IO, Boolean].flatMap: reply =>
          // The game can end in the gap between the check above and this message being consumed, and then nothing
          // completes `reply` — the writer has stopped draining. `submitTurn` survives the same race on its caller's
          // verdict timeout; this path has no timeout to fall back on and its caller is a WebSocket upgrade, so it
          // would hang the handshake. Race the answer against the game's own end instead: losing that race means the
          // claim never applied, which is exactly `false`.
          inbox.offer(Msg.ClaimSeat(seat, claimer, displayName, rating, reply)) *>
            IO.race(reply.get, done.get).map(_.fold(identity, _ => false))

  // ── player presence / reconnect grace ───────────────────────────────────────

  /** A player's live presence on the room: acquired when a transport (a WebSocket) attaches the seat, released when it
    * detaches. A seat may hold several connections at once (e.g. two tabs); only when the *last* one drops does the
    * seat have `disconnectGrace` to reconnect before it forfeits — so a refresh or a brief network blip no longer ends
    * the game. Spectators hold nothing.
    */
  def connection(seat: Seat): Resource[IO, Unit] =
    seat.side match
      case None                             => Resource.unit
      case Some(_) if initialJoin.isDefined =>
        // Install cleanup before the cancelable acknowledgement. The shared lease map makes closure visible even
        // while the writer is blocked, without allowing transports to mutate the writer's aggregate counts.
        Resource
          .make(
            IO(new PresenceLease(seat)).flatTap(lease =>
              rematchConnections.update(_.updated(lease, LeasePresence(None, None)))
            )
          )(releasePresence)
          .evalTap(lease => presenceMessage(seat, true, lease))
          .void
      case Some(_) => Resource.make(onConnect(seat))(_ => onDisconnect(seat))

  /** Whether at least one transport currently holds `seat`. The showcase coordinator's no-show check (#46) reads this:
    * a claimant who was handed a seat token but never opened the socket is forfeited after the claim grace, so an
    * abandoned claim cannot hold the table for the whole of its clock.
    */
  def seatConnected(seat: Seat): IO[Boolean] =
    (if initialJoin.isDefined then liveRematchPresence else presence.get).map(_.getOrElse(seat, 0) > 0)

  private def releasePresence(lease: PresenceLease): IO[Unit] =
    rematchConnections
      .modify { live =>
        if live.get(lease).exists(_.admittedAt.isDefined) then (live, true)
        else (live - lease, false)
      }
      .flatMap {
        case false => IO.unit
        case true  =>
          initialJoin.get.now
            .flatMap { closedAt =>
              rematchConnections.update { live =>
                live.get(lease).fold(live)(entry => live.updated(lease, entry.copy(closedAt = Some(closedAt))))
              } *> presenceMessage(lease.seat, false, lease)
            }
            .guarantee(rematchConnections.update(_ - lease))
      }

  private def rematchPresence(at: Option[Instant]): IO[Map[Seat, Int]] =
    rematchConnections.get.map(_.collect {
      case (lease, entry) if entry.presentAt(at) => lease.seat
    }.groupMapReduce(identity)(_ => 1)(_ + _))

  private def liveRematchPresence: IO[Map[Seat, Int]] = rematchPresence(None)

  private def admitPresence(lease: PresenceLease, at: Instant): IO[Boolean] =
    rematchConnections.modify { live =>
      live.get(lease) match
        case Some(entry) if entry.closedAt.isEmpty =>
          (live.updated(lease, entry.copy(admittedAt = Some(at))), true)
        case _ => (live, false)
    }

  private def presenceMessage(seat: Seat, connected: Boolean, lease: PresenceLease): IO[Unit] =
    consumerFiber.get.flatMap {
      case None        => IO.unit
      case Some(fiber) =>
        Deferred[IO, Unit].flatMap { reply =>
          inbox.offer(Msg.Presence(seat, connected, lease, reply)) *> IO
            .race(reply.get, IO.race(done.get, fiber.join))
            .void
        }
    }

  private def onConnect(seat: Seat): IO[Unit] =
    presence.update(m => m.updated(seat, m.getOrElse(seat, 0) + 1)) *> cancelGrace(seat)

  private def onDisconnect(seat: Seat): IO[Unit] =
    presence
      .updateAndGet(m => m.updated(seat, math.max(0, m.getOrElse(seat, 1) - 1)))
      .flatMap(m => if m.getOrElse(seat, 0) == 0 then scheduleForfeit(seat) else IO.unit)

  /** Only the room writer mutates presence for a rematch, including after activation. */
  private def handlePresence(seat: Seat, connected: Boolean, lease: PresenceLease): IO[Unit] =
    stateRef.get.flatMap { s =>
      if s.ended then IO.unit
      else
        initialJoin.get.now.flatMap { at =>
          // A late message cannot change the winner: expire against presence BEFORE this message.
          if s.awaitingJoins && !at.isBefore(initialJoin.get.deadline) then expireInitialJoin
          else
            (if connected then admitPresence(lease, at) else IO.pure(true))
              .ifM(updatePresence(s, seat, connected, at), IO.unit)
        }
    }

  private def updatePresence(s: Session, seat: Seat, connected: Boolean, at: Instant): IO[Unit] =
    liveRematchPresence.flatTap(presence.set).flatMap { counts =>
      if s.awaitingJoins then recordInitialPresence(s, seat, connected, counts, at)
      else updatePresenceGrace(seat, connected, counts)
    }

  private def updatePresenceGrace(seat: Seat, connected: Boolean, counts: Map[Seat, Int]): IO[Unit] =
    if connected then cancelGrace(seat)
    else if counts.getOrElse(seat, 0) == 0 then scheduleForfeit(seat)
    else IO.unit

  private def recordInitialPresence(
      s: Session,
      seat: Seat,
      connected: Boolean,
      counts: Map[Seat, Int],
      at: Instant
  ): IO[Unit] =
    if s.lab.isDefined then recordLaboratoryPresence(s, seat, connected, counts)
    else recordClassicInitialPresence(s, seat, connected, counts, at)

  private def recordClassicInitialPresence(
      s: Session,
      seat: Seat,
      connected: Boolean,
      counts: Map[Seat, Int],
      at: Instant
  ): IO[Unit] =
    val joined = s.rematchStartup.get.joined ++ Option.when(connected)(seat)
    val next   = s.copy(rematchStartup = s.rematchStartup.map(_.copy(joined = joined)))
    if Set(Seat.White, Seat.Black).forall(counts.getOrElse(_, 0) > 0) then
      IO.monotonic.flatMap { mono =>
        val active = next.copy(
          started = true,
          startedAt = Some(mono),
          rematchStartup = Some(RematchStartup(RematchStartupPhase.Active, joined, Some(at)))
        )
        emit(
          active,
          version =>
            GameEvent.Snapshot(
              version,
              active.copy(version = version).publicAt(mono),
              snapshotHistory(active)
            )
        )
          .flatMap(st => if st.hasAllSeeds then beginTurn(st).flatMap(stateRef.set) else IO.unit)
          .handleErrorWith {
            case rejected: RematchTransitionRejected if rejected.deadlineExpired =>
              // Both transports arrived in time, but storage missed the window: no player caused this failure.
              endGame(s, GameOver(GameResult.Draw, Termination.Aborted)).flatMap(stateRef.set)
            case error => IO.raiseError(error)
          }
      }
    else commit(next).void

  private def recordLaboratoryPresence(s: Session, seat: Seat, connected: Boolean, counts: Map[Seat, Int]): IO[Unit] =
    IO.monotonic.flatMap: now =>
      val both = Set(Seat.White, Seat.Black).forall(counts.getOrElse(_, 0) > 0)
      val next = s.copy(
        startedAt = if both then s.startedAt.orElse(Some(now)) else None,
        lab = s.lab.map(l => l.copy(joined = l.joined ++ Option.when(connected)(seat)))
      )
      commit(next).flatMap(tryStartLaboratory).flatMap(stateRef.set)

  private def tryStartLaboratory(s: Session): IO[Session] =
    if !s.awaitingJoins || s.ended then IO.pure(s)
    else
      liveRematchPresence.flatMap: counts =>
        IO.monotonic.flatMap: now =>
          val both         = Set(Seat.White, Seat.Black).forall(counts.getOrElse(_, 0) > 0)
          val graceElapsed = s.startedAt.exists(start => now - start >= seedGrace)
          if both && (s.hasAllSeeds || graceElapsed) then openLaboratoryBeforeDeadline(s, now)
          else IO.pure(s)

  private def openLaboratoryBeforeDeadline(s: Session, now: FiniteDuration): IO[Session] =
    initialJoin.get.now.flatMap: at =>
      if !at.isBefore(initialJoin.get.deadline) then endGame(s, GameOver(GameResult.Draw, Termination.Aborted))
      else
        IO.fromEither(
          LaboratoryTurns.open(s, now).leftMap(_ => new IllegalStateException("invalid laboratory dice context"))
        ).flatMap(publishLaboratory)

  def awaitingJoinDeadline: IO[Option[Instant]] =
    stateRef.get.map(s => Option.when(s.awaitingJoins)(initialJoin.get.deadline))

  private def expireInitialJoin: IO[Unit] =
    stateRef.get.flatMap { s =>
      if !s.awaitingJoins || s.ended then IO.unit
      else
        initialJoin.get.now.flatMap { now =>
          if now.isBefore(initialJoin.get.deadline) then IO.unit
          else
            rematchPresence(Some(initialJoin.get.deadline)).flatMap { counts =>
              endGame(s, initialJoinOutcome(s, counts)).flatMap(stateRef.set)
            }
        }
    }

  private def initialJoinOutcome(s: Session, counts: Map[Seat, Int]): GameOver =
    // A game by link that never started has no winner, whoever is connected (#334, the `abort` deadline policy).
    if s.lab.isDefined || s.invitation then GameOver(GameResult.Draw, Termination.Aborted)
    else
      Set(Seat.White, Seat.Black).filter(counts.getOrElse(_, 0) > 0).toList match
        case seat :: Nil => GameOver(GameResult.Win(seat.side.get), Termination.Timeout)
        case _           => GameOver(GameResult.Draw, Termination.Aborted)

  /** Start the grace timer for a now-unmanned seat. It forfeits only if the seat is *still* unmanned when the timer
    * elapses — the post-sleep re-check makes a reconnect that races the scheduling safe even if `cancelGrace` missed
    * it. Resigning an already-ended game is a no-op in `process`.
    */
  private def scheduleForfeit(seat: Seat): IO[Unit] =
    val forfeit =
      IO.sleep(disconnectGrace) *>
        presence.get.flatMap(m => if m.getOrElse(seat, 0) == 0 then submit(seat, GameCommand.Resign) else IO.unit)
    forfeit.start.flatMap(fib => swapGrace(seat, Some(fib)))

  private def cancelGrace(seat: Seat): IO[Unit] = swapGrace(seat, None)

  /** Install (or clear) a seat's pending grace fiber, cancelling whatever it displaces. */
  private def swapGrace(seat: Seat, next: Option[Fiber[IO, Throwable, Unit]]): IO[Unit] =
    graceFibers
      .modify { m =>
        val prev = m.get(seat)
        val m2   = next.fold(m.removed(seat))(m.updated(seat, _))
        (m2, prev)
      }
      .flatMap(_.traverse_(_.cancel))

  /** Completes when the game ends. */
  def result: IO[GameOver] = done.get

  /** A cheap, non-blocking peek at whether the game has ended yet — unlike `result`, never awaits. */
  def hasEnded: IO[Boolean] = stateRef.get.map(_.ended)

  /** Whether this is a game by link still waiting for both seats (#334) — what the open-invitation limit counts. */
  def awaitingInvitation: IO[Boolean] = stateRef.get.map(s => s.invitation && s.awaitingJoins && !s.ended)

  /** Who is seated where. */
  def seating: IO[Map[Seat, Principal]] = stateRef.get.map(_.players)

  /** Per-seat join tokens minted at creation; the creator distributes them so each player can claim its seat. */
  def joinTokens: Map[Seat, String] = seatTokens

  /** The seat a join token grants, if any — so a WebSocket upgrade is authorized by a secret, not a trusted query
    * param. The tokens are high-entropy random, so a plain comparison is fine.
    */
  def seatFor(token: String): Option[Seat] =
    seatTokens.collectFirst { case (seat, t) if t == token => seat }

  /** The dice commitment (SHA-256 of the server seed), published at game start. */
  def diceCommit: IO[String] = stateRef.get.map(_.dice.commit)

  /** The game's own time control — fixed at creation and never changed, so this is a constant dressed as a read. Exists
    * for `GameRegistry.claimSeat` (#285), which has to sample the claimer's rating on the game's own rating category
    * (#280) and would otherwise pull the whole `PublicGameState` to learn one field.
    */
  def timeControl: IO[TimeControl] = stateRef.get.map(_.timeControl)

  /** The originating surface of the game (ADR-005, #44, #45, #47). */
  def origin: IO[GameOrigin] = stateRef.get.map(_.origin)

  /** How this room treats its snapshot writes — decided by the registry from the origin (ADR-005 §7, #47). */
  def durability: Durability = mode

  /** Whether a required write is currently failing and being retried — the room has halted and is not publishing. The
    * showcase coordinator (#46) reads this to answer `unavailable` instead of advertising a table that cannot move.
    * Always `false` for a [[Durability.BestEffort]] room, which never halts.
    */
  def persistenceStalled: IO[Boolean] = stalledRef.get

  /** Current public state (for a REST snapshot or a freshly-joining client). */
  def snapshot: IO[PublicGameState] =
    (stateRef.get, IO.monotonic).mapN((s, now) => s.publicAt(now))

  def resync: IO[GameEvent] =
    (stateRef.get, IO.monotonic).mapN((s, now) => GameEvent.Snapshot(s.version, s.publicAt(now), snapshotHistory(s)))

  /** The full legal-move tree for the pending roll (`GET /games/{id}/moves`). Empty when no roll is pending or the roll
    * is a forced pass.
    */
  def legalMoves: IO[GameMoves] =
    stateRef.get.map: s =>
      GameMoves(
        s.version,
        s.dfen,
        s.dicePending,
        if s.dicePending then s.turnCache.tree else MoveTree.empty
      )

  // ── consumer fiber ─────────────────────────────────────────────────────────

  /** The writer fiber, supervised: if `consume` ever fails (an engine invariant throws) or is cancelled (shutdown), the
    * game would otherwise be wedged forever — `done` never completes, the registry never evicts the room, and every
    * subscriber stream hangs. So on any non-success outcome we abort the game: publish a terminal `GameEnded` (to close
    * subscriber streams) and complete `done`, exactly once.
    *
    * A [[Durability.Required]] room does the same on failure — including the failure this mode itself introduces, an
    * intermediate write that exhausted its retries ([[RequiredSaveAbandoned]]) — but the abort is then a fail-closed
    * terminal write that may retry for as long as the database is away. It therefore runs as ordinary cancelable code,
    * never inside a finalizer, and `abortIfActive` reads the abort's starting point from `stateRef`, which in this mode
    * only ever holds a committed version: the game is aborted FROM ITS LAST DURABLE VERSION, and whatever the failed
    * write carried is gone, exactly as if it had never been played. Cancellation (process shutdown) persists nothing —
    * the last durable version is the truth the next boot resumes from — and only releases the subscribers so their
    * transports close instead of waiting on a writer that no longer exists.
    */
  private def supervisedConsume: IO[Unit] =
    mode match
      case Durability.BestEffort =>
        consume.guaranteeCase:
          case Outcome.Succeeded(_) => IO.unit // normal end already completed `done` in endGame
          case _                    => abortIfActive *> settleInFlightReply
      case _: Durability.Required =>
        consume.attempt
          .flatMap:
            case Right(_)    => IO.unit
            case Left(error) =>
              Console[IO].errorln(
                s"[play][persist][required] writer failed, aborting from the last durable version: $error"
              )
                *> abortIfActive.handleErrorWith(e =>
                  // Only reachable under a BOUNDED terminal policy (never the production default): the abort could
                  // not be committed either, and there is nothing durable left to do but say so. The room stays
                  // unfinished until a restart resumes it from its last durable version.
                  Console[IO].errorln(s"[play][persist][required] technical abort could not be committed: $e")
                )
                *> settleInFlightReply
          .onCancel(dropAllSubscribers)

  /** Answer the command the writer was executing when it failed, once the abort has been dealt with: the caller of
    * `submitTurn`/`respondDraw` learns the game is over instead of waiting on a reply nobody will ever complete. A
    * no-op when the failed message carried no reply, or when `process` had already answered it.
    */
  private def settleInFlightReply: IO[Unit] =
    inFlightReply.getAndSet(None).flatMap(answer(_, TurnVerdict.Refused(AbortedReason)))

  private def abortIfActive: IO[Unit] =
    stateRef.get.flatMap: s =>
      if s.ended then IO.unit
      else
        val over = GameOver(GameResult.Draw, Termination.Aborted)
        if s.lab.isDefined then endGame(s, over).void
        else
          emit(
            s.copy(pending = false, status = GameStatus.Ended(over)),
            v => GameEvent.GameEnded(v, over, Some(s.dice.reveal), Some(s.clientSeedsRevealed))
          ).flatTap(_ => done.complete(over).attempt.void).void

  private def onBegin: IO[Unit] =
    stateRef.get.flatMap { s =>
      // Idempotent: a Begin never re-rolls (ply > 0) or revives an ended game. Otherwise it marks the game
      // started and rolls as soon as both client seeds are in — which also kicks a game resumed from a
      // snapshot that had started but not yet rolled. If seeds are still missing, `deadlineFor`/`onTimeout`
      // force-start once the seed grace elapses (so a game never stalls).
      if s.lab.isDefined || s.ply > 0L || s.ended || s.awaitingJoins then IO.unit
      else
        IO.monotonic.flatMap { now =>
          val started = if s.started then s else s.copy(started = true, startedAt = Some(now))
          // Commit `started` (and any seeds already in) before the opening roll, so a roll failure aborts
          // from current state rather than from stale state (dropping seeds / re-starting) — and, in the
          // required mode, so `stateRef` keeps holding only committed state for the abort to start from.
          commit(started).flatMap: committed =>
            if committed.hasAllSeeds then beginTurn(committed).flatMap(stateRef.set) else IO.unit
        }
    }

  private def consume: IO[Unit] =
    // No command within the deadline while a turn is pending => the player to move forfeits. The deadline is the mover's
    // remaining clock for a timed game, or the fixed anti-abandonment `idleCheck` for an unlimited one. The timeout is
    // part of the single-writer loop (not a separate fiber), so it can't race the state it acts on.
    stateRef.get
      .flatMap(deadlineFor)
      .flatMap: deadline =>
        inbox.take
          .timeoutTo(deadline, IO.pure(Msg.Timeout))
          .flatMap { message =>
            expireInitialJoin *> (message match
              case Msg.Begin =>
                onBegin *> continue
              case Msg.ResumeConfiguredTurn =>
                stateRef.get.flatMap(resumeConfiguredTurn).flatMap(stateRef.set) *> continue
              case Msg.Command(seat, command, receivedAt, reply) =>
                // The reply is parked while the command runs so a writer failure mid-command (a required write that
                // exhausted its retries, an engine invariant) can still settle it AFTER the technical abort commits —
                // otherwise `submitTurn` would wait on it forever. Cleared once `process` has answered it itself.
                inFlightReply.set(reply) *>
                  stateRef.get.flatMap(s => process(s, seat, command, receivedAt, reply)).flatMap(stateRef.set) *>
                  inFlightReply.set(None) *> continue
              case Msg.Laboratory(seat, command, receivedAt, reply) =>
                stateRef.get
                  .flatMap(s => processLaboratory(s, seat, command, receivedAt))
                  .flatMap(reply.complete)
                  .void *> continue
              case Msg.ArmDrawOfferMsg(seat, armed, reply) =>
                expireLaboratoryDecision *> stateRef.get.flatMap { s =>
                  val (sNext, response) = if s.awaitingJoins then
                    (s, DrawOfferArmed(armed = false, reason = Some("waiting for both players")))
                  else s.armDrawOffer(seat, armed)
                  stateRef.set(sNext) *> reportDrawArmRefusal(seat, response) *> reply.complete(response).void
                } *> continue
              case Msg.Presence(seat, connected, lease, reply) =>
                expireLaboratoryDecision *> handlePresence(seat, connected, lease) *> reply
                  .complete(())
                  .void *> continue
              case Msg.Timeout =>
                stateRef.get.flatMap(onTimeout).flatMap(stateRef.set) *> continue
              case Msg.Abort =>
                abortIfActive
              case Msg.ClaimSeat(seat, claimer, displayName, rating, reply) =>
                expireLaboratoryDecision *> stateRef.get
                  .flatMap(s => onClaimSeat(s, seat, claimer, displayName, rating, reply)) *> continue)
          }

  /** Bind `seat` to `claimer` and re-emit, so every board relabels that side (`players` rides on the snapshot). Runs on
    * the writer fiber; re-checks [[GameRoom.claimable]] because the public entry point checked it before queueing and
    * the state may have moved since.
    *
    * The old display name is left in `displayNames` rather than removed: it is keyed by external id, so a stale entry
    * for someone no longer seated is unreachable, and dropping it would mean reasoning about whether the departing
    * principal still holds the OTHER seat.
    */
  private def onClaimSeat(
      s: Session,
      seat: Seat,
      claimer: Principal,
      displayName: Option[String],
      rating: Option[Double],
      reply: Deferred[IO, Boolean]
  ): IO[Unit] =
    if s.ended || (s.lab.isDefined && (s.started || claimer.isInstanceOf[Principal.Bot])) ||
      !GameRoom.claimable(s.players, seat, claimer)
    then reply.complete(false).void
    else
      val named = displayName.fold(s.displayNames)(n => s.displayNames.updated(claimer.externalId, n))
      // The claim is the moment the friend seat's identity first exists, so this IS their rating "as of game start" —
      // frozen from here on like every other seat's.
      val ratingsNow = rating.fold(s.ratings)(r => s.ratings.updated(claimer.externalId, r))
      val rebound    = s.copy(players = s.players.updated(seat, claimer), displayNames = named, ratings = ratingsNow)
      // A full Snapshot rather than a bespoke event: `players` already rides on it, so every existing client relabels
      // the seat with no wire addition — and a client that ignores the resend simply keeps drawing what it had.
      //
      // It carries the real turn history, not Nil: a mid-stream Snapshot is indistinguishable from the one sent on
      // subscribe, and a client that rebuilds its move list from it would otherwise wipe the game's history. The
      // version inside the public state is set to the emitted one so the two cannot disagree.
      IO.monotonic
        .flatMap: now =>
          emit(
            rebound,
            v => GameEvent.Snapshot(v, rebound.copy(version = v).publicAt(now), snapshotHistory(rebound))
          )
        .flatMap(_ => reply.complete(true).void)

  /** A turn deadline elapsed: if a turn is genuinely pending, the side to move forfeits; otherwise (idle between turns,
    * or already over) it is a no-op.
    */
  private def onTimeout(s: Session): IO[Session] =
    if s.ended then IO.pure(s)
    else if s.lab.isDefined && s.awaitingJoins then tryStartLaboratory(s)
    else if s.lab.isDefined then
      val seat = EngineOps.activeSeat(s.state)
      endGame(
        s.copy(remaining = s.remaining.updated(seat, Duration.Zero), turnStartedAt = None),
        GameOver(GameResult.Win(seat.side.get.opponent), Termination.Timeout)
      )
    // A started game whose opening roll hasn't happened yet: the seed grace elapsed (force-start; a missing seat
    // falls back to its external id, see `seedFor`), or the game was resumed from a snapshot taken in that window.
    else if s.started && s.ply == 0L then beginTurn(s)
    else if !s.pending then IO.pure(s)
    else
      val seat   = EngineOps.activeSeat(s.state)
      val toMove = EngineOps.activeSide(s.state)
      // Flag-fall (timed) or anti-abandonment forfeit (unlimited): both are a loss on time. Zero the flagged seat's
      // clock so a later snapshot reads accurately.
      val flagged = s.copy(remaining = s.remaining.updated(seat, Duration.Zero), turnStartedAt = None)
      endGame(flagged, GameOver(GameResult.Win(toMove.opponent), Termination.Timeout))

  // ── clocks ───────────────────────────────────────────────────────────────────

  /** How long to wait for the mover before forfeiting: the mover's remaining clock for a timed game (minus the time
    * already spent on this turn — so repeated illegal submits can't refill it), or the fixed `idleCheck` cap otherwise.
    * Unlimited games, and the brief windows when no turn is pending, always use `idleCheck`.
    */
  private def deadlineFor(s: Session): IO[FiniteDuration] =
    if s.ended then IO.pure(idleCheck)
    else if s.awaitingJoins then
      (initialJoin.get.now, IO.monotonic).mapN: (now, mono) =>
        val joinLeft = math.max(0L, java.time.Duration.between(now, initialJoin.get.deadline).toNanos).nanos
        if s.lab.isDefined then s.startedAt.fold(joinLeft)(start => joinLeft.min(floorZero(seedGrace - (mono - start))))
        else joinLeft
    else if s.awaitingSeeds then
      // Time left in the opening seed grace before we force-start with whatever seeds have arrived.
      IO.monotonic.map(now => floorZero(seedGrace - s.startedAt.fold(Duration.Zero: FiniteDuration)(now - _)))
    else if !s.decisionActive then IO.pure(idleCheck)
    else
      turnBudget(s, EngineOps.activeSeat(s.state)) match
        case None if s.lab.isDefined =>
          IO.monotonic.map(now =>
            floorZero(idleCheck - s.labActivityAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(now - start)))
          )
        case None         => IO.pure(idleCheck)
        case Some(budget) =>
          IO.monotonic.map: now =>
            val elapsed = s.turnStartedAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(now - start))
            val grace   = s.turnStartedAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(start - now))
            floorZero(budget - elapsed) + grace

  /** The time available to `mover` for the current turn: their bank (SuddenDeath/Fischer), a fresh per-move budget
    * (PerMove), or `None` for Unlimited (no chess clock — the `idleCheck` cap applies instead).
    */
  private def turnBudget(s: Session, mover: Seat): Option[FiniteDuration] =
    s.timeControl match
      case TimeControl.Unlimited      => None
      case TimeControl.PerMove(spm)   => Some(spm.seconds)
      case TimeControl.SuddenDeath(_) => Some(s.remaining.getOrElse(mover, Duration.Zero))
      case TimeControl.Fischer(_, _)  => Some(s.remaining.getOrElse(mover, Duration.Zero))

  /** Start the mover's clock for a turn that has a real decision (a legal move). Forced passes never reach here, so
    * they cost nothing. When `delay > Duration.Zero` (e.g. presentation grace during opponent move playback),
    * `turnStartedAt` is set in the future so that clock depletion is deferred until the presentation finishes.
    */
  private def startClock(s: Session, delay: FiniteDuration): IO[Session] =
    IO.monotonic.map(now => s.copy(turnStartedAt = Some(now + delay)))

  private def continue: IO[Unit] =
    stateRef.get.flatMap(s => if s.ended then drainRefusing else consume)

  /** The writer stops once the game has ended, but a command that was queued in the gap between its caller's `ended`
    * pre-check and the terminal transition would otherwise never be dequeued, and its caller would wait out its verdict
    * timeout for nothing. Answer everything already queued with the game-over refusal, then stop. A command offered
    * after this drain still relies on the caller's timeout; that window is the offer itself, not a whole turn.
    */
  private def drainRefusing: IO[Unit] =
    inbox.tryTake.flatMap:
      case Some(Msg.Presence(_, _, _, reply))     => reply.complete(()).attempt.void *> drainRefusing
      case Some(Msg.Command(_, _, _, reply))      => answer(reply, TurnVerdict.Refused(GameOverReason)) *> drainRefusing
      case Some(Msg.ArmDrawOfferMsg(_, _, reply)) =>
        reply.complete(DrawOfferArmed(armed = false, reason = Some(GameOverReason))).attempt.void *> drainRefusing
      case Some(Msg.ClaimSeat(_, _, _, _, reply))        => reply.complete(false).attempt.void *> drainRefusing
      case Some(Msg.Laboratory(seat, command, _, reply)) =>
        stateRef.get
          .flatMap(s =>
            reply.complete(
              LaboratoryTurns
                .admit(s, seat, command)
                .flatMap(
                  _.toRight(
                    LaboratoryTurns.rejection(s, Some(command.commandId), Lab.ErrorCode.GameEnded, GameOverReason)
                  )
                )
            )
          )
          .void *> drainRefusing
      case Some(_) => drainRefusing
      case None    => IO.unit

  /** Advance the session, commit it (write the Ref and persist, in the order the room's durability dictates — see
    * [[commit]]), THEN broadcast — so the Ref always reflects the latest published event, and anything a player has
    * seen is already durable (a fixed roll must never un-roll on a crash). A subscriber that registers just after a
    * broadcast reads a current Snapshot (and acts), and one that registers just before catches the live event;
    * broadcasting before the write would let a subscriber in that window miss both and hang.
    */
  private def emit(s: Session, make: Long => GameEvent): IO[Session] =
    commit(s.copy(version = s.version + 1)).flatTap(s2 => broadcast(make(s2.version)))

  /** Make `s` the room's current state, durably or not according to the mode (ADR-005 §7):
    *
    *   - `BestEffort` writes the Ref first and then persists quietly, so a subscriber registering mid-write reads the
    *     newest state and a store failure costs a log line, never the game.
    *   - `Required` persists FIRST and writes the Ref only once the store has committed, so the Ref never holds a
    *     version the database does not — no read (`snapshot`, a late `subscribe`, the abort path) can observe unsaved
    *     state. The writer fiber is halted for as long as the write is retried, and the mover's clock is credited for
    *     that stall: a database hiccup is the server's fault, not the player's.
    */
  private def commit(input: Session): IO[Session] =
    (stateRef.get, IO.monotonic).flatMapN: (previous, now) =>
      val normalized = if input.ended && input.awaitingJoins then
        input.copy(rematchStartup = input.rematchStartup.map(_.copy(phase = RematchStartupPhase.Aborted)))
      else input
      // Quiet seed/presence writes also need a strictly increasing laboratory CAS version.
      val s = if normalized.lab.isDefined && normalized.version <= previous.version then
        normalized.copy(version = previous.version + 1)
      else normalized
      val image = Option.when(s.lab.isDefined)(snapshotOf(s, Some(now)))
      mode match
        case Durability.BestEffort         => stateRef.set(s) *> persistQuietly(s).as(s)
        case required: Durability.Required =>
          persistRequired(required, s, image).flatMap: stalledFor =>
            val credited = if stalledFor > Duration.Zero then
              s.copy(
                turnStartedAt = s.turnStartedAt.map(_ + stalledFor),
                labActivityAt = s.labActivityAt.map(_ + stalledFor)
              )
            else s
            stateRef.set(credited).as(credited)

  /** After the fail-closed creation snapshot, persistence is availability-first: a later store failure is logged and
    * the game plays on in memory rather than wedging the writer fiber mid-game.
    */
  private def persistSession(s: Session, image: Option[GameSnapshot] = None): IO[Unit] =
    val snapshot = image.getOrElse(snapshotOf(s))
    initialJoin.fold(persist(snapshot))(gate => gate.save(snapshot, s.rematchStartup.get))

  private def persistQuietly(s: Session): IO[Unit] =
    persistSession(s).handleErrorWith(e => Console[IO].errorln(s"[play][persist] snapshot write failed: $e"))

  private def confirmUncertainWrite(s: Session, image: Option[GameSnapshot]): IO[Boolean] = initialJoin match
    case None       => IO.pure(false)
    case Some(gate) =>
      gate.confirms(image.getOrElse(snapshotOf(s)), s.rematchStartup.get).handleErrorWith {
        case error: CorruptRematchRecord => IO.raiseError(error)
        case _                           =>
          // The server cannot infer rollback while storage is unavailable. Release transports, then keep reconciling.
          dropAllSubscribers *> IO.sleep(1.second) *> confirmUncertainWrite(s, image)
      }

  /** The fail-closed write: retry per the policy that applies (terminal for an ending, intermediate otherwise), report
    * every attempt to the telemetry sink, release the subscribers once the stall outlives the grace, and answer how
    * long the writer was held up. Exhausting a bounded policy raises [[RequiredSaveAbandoned]], which the supervisor
    * turns into a technical abort from the last durable version (`stateRef`, untouched by this method on failure).
    */
  private def persistRequired(
      required: Durability.Required,
      s: Session,
      image: Option[GameSnapshot]
  ): IO[FiniteDuration] =
    val policy = if s.ended then required.terminal else required.intermediate

    // Telemetry is observational: a sink that fails must never turn a committed write into a failed commit, nor skip
    // a retry's delay. Its own failure is the one thing reported by the fallback logger instead.
    def report(event: PersistenceTelemetry): IO[Unit] =
      required
        .telemetry(event)
        .handleErrorWith(e => Console[IO].errorln(s"[play][persist][required] telemetry sink failed on $event: $e"))

    def attempt(failed: Int, startedAt: FiniteDuration, dropped: Boolean): IO[FiniteDuration] =
      persistSession(s, image).attempt.flatMap:
        case Right(()) =>
          if failed == 0 then IO.pure(Duration.Zero)
          else
            IO.monotonic.flatMap: now =>
              val stalledFor = now - startedAt
              stalledRef.set(false) *>
                report(PersistenceTelemetry.SaveRecovered(s.version, failed + 1, stalledFor)).as(stalledFor)
        case Left(error: RematchTransitionRejected) => IO.raiseError(error)
        case Left(error: CorruptRematchRecord)      => IO.raiseError(error)
        case Left(error)                            =>
          val attempts = failed + 1
          IO.monotonic.flatMap: now =>
            val stalledFor = now - startedAt
            if policy.exhausted(attempts) then
              // Left stalled: the technical abort that follows is itself a required write, still under way.
              stalledRef.set(true) *>
                report(PersistenceTelemetry.SaveFailed(s.version, attempts, s.ended, None, error)) *>
                confirmUncertainWrite(s, image).flatMap {
                  case true =>
                    IO.monotonic.flatMap { recoveredAt =>
                      val elapsed = recoveredAt - startedAt
                      stalledRef.set(false) *> report(PersistenceTelemetry.SaveRecovered(s.version, attempts, elapsed))
                        .as(elapsed)
                    }
                  case false =>
                    report(PersistenceTelemetry.SaveAbandoned(s.version, attempts)) *>
                      IO.raiseError(RequiredSaveAbandoned(s.version, attempts, error))
                }
            else
              val delay   = policy.backoff(attempts)
              val dropNow = !dropped && stalledFor >= required.stalledSubscriberGrace
              stalledRef.set(true) *>
                report(PersistenceTelemetry.SaveFailed(s.version, attempts, s.ended, Some(delay), error)) *>
                (dropAllSubscribers *> report(PersistenceTelemetry.SubscribersDropped(s.version, stalledFor)))
                  .whenA(dropNow) *>
                IO.sleep(delay) *>
                attempt(attempts, startedAt, dropped || dropNow)

    IO.monotonic.flatMap(now => attempt(failed = 0, startedAt = now, dropped = false))

  /** Interrupt every subscriber's stream — the transports close, a reconnecting client sees the last durable state.
    * Used when a required write has been failing for longer than the grace (ADR-005 §11) and on shutdown.
    */
  private def dropAllSubscribers: IO[Unit] =
    subscribers.get.flatMap(_.values.toList.traverse_(_.dropped.complete(()).attempt.void))

  /** The durable image of the session — enough to resume the room after a restart and, once ended, to hand the game to
    * analytics.
    */
  private def snapshotOf(s: Session, at: Option[FiniteDuration] = None): GameSnapshot =
    GameSnapshot(
      version = s.version,
      dfen = s.dfen,
      players = s.players,
      seatTokens = seatTokens,
      serverSeed = s.dice.reveal,
      clientSeeds = s.clientSeeds,
      started = s.started,
      ply = s.ply,
      pending = s.pending,
      status = s.status,
      timeControl = s.timeControl,
      rated = Some(s.rated), // always written going forward; only pre-existing rows lack the key (see GameSnapshot)
      ladder = Some(s.ladder),
      origin = Some(s.origin),
      ratedRequested = s.ratedRequested,
      ratingDomain = s.ratingDomain,
      ratingPolicyVersion = s.ratingPolicyVersion,
      remainingMs = if s.lab.isDefined && at.isDefined then
        liveClocks(s, at.get).fold(
          Map(
            EngineOps.activeSeat(s.state) -> floorZero(
              idleCheck -
                s.labActivityAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(at.get - start))
            ).toMillis
          )
        )(c => Map(Seat.White -> c.white, Seat.Black -> c.black))
      else s.remaining.map((seat, left) => seat -> left.toMillis),
      lastRoll = s.lastRoll,
      turns = s.turns,
      createdAtEpochMs = s.createdAtEpochMs,
      pendingDrawOffer = s.pendingDrawOffer,
      lastDrawOfferer = s.lastDrawOfferer,
      variant = Option.when(s.lab.isDefined)(Lab.TwoPairs),
      lab = s.lab,
      invitation = Option
        .when(s.invitation)((s.rematchStartup, s.rematchJoinDeadline).tupled)
        .flatten
        .map((gate, deadline) => InvitationGate(gate.phase, deadline.toEpochMilli)),
      gameRules = s.gameRules
    )

  /** Roll for the side to move; publish the roll; auto-pass while there is no legal move. The turn's legal paths are
    * enumerated (and their UCI index and wire tree built) exactly once here and cached on the session — `SubmitTurn`
    * validates with a cache lookup, so a spammed or illegal submit never re-runs the engine's turn generation.
    */
  private def revealDiceAndBegin(s0: Session): IO[Session] =
    // A turn's roll index is its 0-based turn number, and `ply` counts turns begun. On the normal path `ply` still
    // counts completed rolls here, so this turn's index is `ply` itself and `ply` advances below. After the pre-roll
    // gate, `ply` was already advanced to reserve this turn while the roll stayed suspended, so the index is
    // `ply - 1`. Deriving both from one `plyAfter` is what keeps the sequence consecutive: rolling with the
    // already-advanced `ply` skipped an index and dealt the next one to two consecutive turns — after a declined
    // draw offer the offerer, having seen the responder's dice, knew their own next roll in advance (#331).
    val plyAfter = if s0.pending then s0.ply else s0.ply + 1
    val draw     = s0.dice.roll(plyAfter - 1, s0.seedFor(Seat.White), s0.seedFor(Seat.Black))
    // Both supported layouts begin with White. The first two turns consume the two opening entitlements,
    // including forced passes. plyAfter accounts for turns already reserved by the pre-roll gate.
    val roll = if s0.gameRules.isEmpty then Right(draw) else EngineOps.playableRoll(draw, plyAfter <= 2, s0.rules)
    fromRules(roll).flatMap(dice => beginRolledTurn(s0, plyAfter, dice))

  private def fromRules[A](value: Either[String, A]): IO[A] =
    IO.fromEither(value.leftMap(IllegalStateException(_)))

  private def beginRolledTurn(s0: Session, plyAfter: Long, dice: List[Int]): IO[Session] =
    val rolled = EngineOps.withDice(s0.state, dice)
    val seat   = EngineOps.activeSeat(rolled)
    fromRules(configuredTurnCache(rolled, s0.chess960Rights)).flatMap: cache =>
      val s1 = s0.copy(
        state = rolled,
        ply = plyAfter,
        pending = true,
        lastRoll = dice,
        turnCache = cache,
        pendingDrawOffer = None
      )
      // These are the banks at turn start, including the preceding mover's increment.
      IO.monotonic
        .flatMap { now =>
          val clocks = liveClocks(s1, now)
          emit(s1, v => GameEvent.DiceRolled(v, seat, dice, s1.dfen, clocks, None))
        }
        .flatMap { s2 =>
          if cache.nonEmpty then adjustClockForTurn(s2, s0, seat)
          else handleForcedPass(s2, seat, dice)
        }

  private def adjustClockForTurn(s2: Session, s0: Session, seat: Seat): IO[Session] =
    if s2.turnStartedAt.isDefined then
      IO.monotonic.map: now =>
        val deliberation = s2.turnStartedAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(now - start))
        val bankAfterDeliberation = floorZero(s2.remaining.getOrElse(seat, Duration.Zero) - deliberation)
        val remainingMoveGrace    =
          s2.turnStartedAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(start - now))
        val rollGrace =
          if distinctPlayers(s0) && isHuman(s0, seat) then RollAnimationDuration
          else Duration.Zero
        val totalGrace = remainingMoveGrace + rollGrace
        s2.copy(
          remaining = s2.remaining.updated(seat, bankAfterDeliberation),
          turnStartedAt = Some(now + totalGrace)
        )
    else startClock(s2, presentationGraceFor(s0, seat))

  private def handleForcedPass(s2: Session, seat: Seat, dice: List[Int]): IO[Session] =
    val turn = s2.chess960Rights match
      case Some(rights) => EngineOps.applyChess960Path(s2.state, rights, Nil, s2.rules)
      case None         => Right(EngineOps.CompletedTurn(s2.state.endTurn(), None, None))
    fromRules(turn).flatMap(completeForcedPass(s2, seat, dice, _))

  private def completeForcedPass(
      s2: Session,
      seat: Seat,
      dice: List[Int],
      passed: EngineOps.CompletedTurn
  ): IO[Session] =
    val passDfen = passed.dfen

    val canOffer   = s2.mayOffer(seat)
    val armedOffer = s2.armedDrawOffer.getOrElse(seat, false)
    val offer      = armedOffer && canOffer

    val nextArmed = s2.armedDrawOffer.updated(seat, false)
    // A turn boundary starts a fresh turn for BOTH seats: the waiting side may have spent its budget toggling
    // while this turn was played, and must not carry that spend into a turn it is about to own.
    val nextToggles = Map.empty[Seat, Int]

    val (newPendingOffer, newLastOfferer, nextTurnsSinceLastOffer) =
      if offer then (Some(seat), Some(seat), s2.turnsSinceLastOffer.updated(seat, 0))
      else
        (
          None,
          s2.lastDrawOfferer,
          s2.turnsSinceLastOffer.updated(seat, s2.turnsSinceLastOffer.getOrElse(seat, 0) + 1)
        )

    val settleDeliberation =
      if s2.turnStartedAt.isDefined then
        IO.monotonic.map: now =>
          val deliberation = s2.turnStartedAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(now - start))
          val bankAfterDeliberation = floorZero(s2.remaining.getOrElse(seat, Duration.Zero) - deliberation)
          (s2.remaining.updated(seat, bankAfterDeliberation), deliberation.toMillis)
      else IO.pure((s2.remaining, 0L))

    settleDeliberation.flatMap: (nextRemaining, elapsedMs) =>
      val s3 = s2.copy(
        state = passed.state,
        chess960Rights = passed.chess960Rights,
        pending = false,
        remaining = nextRemaining,
        turnStartedAt = None,
        turnCache = TurnCache.empty,
        armedDrawOffer = nextArmed,
        drawTogglesThisTurn = nextToggles,
        pendingDrawOffer = newPendingOffer,
        lastDrawOfferer = newLastOfferer,
        turnsSinceLastOffer = nextTurnsSinceLastOffer,
        turns = s2.turns :+ TurnRecord(s2.ply, colorLetter(seat), dice, Nil, passDfen, Some(elapsedMs))
      )
      emit(s3, v => GameEvent.TurnPlayed(v, seat, Nil, passDfen))
        .flatMap(advanceOrEnd)

  /** Either open the pre-roll gate for an active draw offer (suspending auto-roll) or reveal dice immediately. */
  private def beginTurnOrPreRoll(s0: Session): IO[Session] =
    val seat = EngineOps.activeSeat(s0.state)
    s0.pendingDrawOffer match
      case Some(offerer) if offerer != seat =>
        // Pre-roll gate (ADR-0018 v2): auto-roll is suspended while a draw offer is pending for the active seat.
        // The responder's clock runs during their deliberation.
        val s1 = s0.copy(
          ply = s0.ply + 1,
          pending = true,
          lastRoll = Nil,
          turnCache = TurnCache.empty
        )
        emit(s1, v => GameEvent.DrawOffered(v, offerer)).flatMap(s =>
          startClock(s, presentationGraceFor(s0, seat, includeRoll = false))
        )
      case _ =>
        revealDiceAndBegin(s0.copy(pendingDrawOffer = None))

  private def beginTurn(s0: Session): IO[Session] = beginTurnOrPreRoll(s0)

  /** After a completed turn (or a pass), either end on a limit/draw or roll the next turn. */
  private def advanceOrEnd(s: Session): IO[Session] =
    if s.state.halfMoveClock >= FiftyMoveHalfMoves then endGame(s, GameOver(GameResult.Draw, Termination.Draw))
    else if s.ply >= MaxPlies then endGame(s, GameOver(GameResult.Draw, Termination.Draw))
    else beginTurnOrPreRoll(s)

  /** Resume a saved turn after a crash between a move and the next roll, a draw decline and the reveal, or a roll and
    * its forced pass.
    */
  private def resumeConfiguredTurn(s: Session): IO[Session] =
    if s.ended || s.awaitingJoins || !s.started || s.ply == 0 then IO.pure(s)
    else if !s.pending then
      EngineOps.kingCaptureWinner(s.state) match
        case Some(winner) => endGame(s, GameOver(GameResult.Win(winner), Termination.KingCaptured))
        case None         => advanceOrEnd(s)
    else if !s.dicePending then IO.pure(s)
    else if s.lastRoll.isEmpty then revealDiceAndBegin(s)
    else if !s.turnCache.nonEmpty then
      handleForcedPass(s.copy(turnStartedAt = None), EngineOps.activeSeat(s.state), s.lastRoll)
    else IO.pure(s)

  private def endGame(s: Session, over: GameOver): IO[Session] =
    if s.lab.isDefined then IO.monotonic.flatMap(now => publishLaboratory(LaboratoryTurns.end(s, over, now)))
    else
      emit(
        s.copy(pending = false, status = GameStatus.Ended(over), turnStartedAt = None),
        v => GameEvent.GameEnded(v, over, Some(s.dice.reveal), Some(s.clientSeedsRevealed))
      ).flatTap(_ => done.complete(over).attempt.void)

  private def publishLaboratory(group: LaboratoryTurns.Effect): IO[Session] =
    commit(group.session).flatTap: saved =>
      group.events.traverse_(broadcast) *> (saved.status match
        case GameStatus.Ended(over) => done.complete(over).attempt.void
        case _                      => IO.unit)

  private def processLaboratory(
      s: Session,
      seat: Seat,
      command: Lab.Command,
      receivedAt: FiniteDuration
  ): IO[Either[Lab.Rejection, Lab.Receipt]] =
    LaboratoryTurns.admit(s, seat, command) match
      case Right(Some(receipt))                  => IO.pure(Right(receipt))
      case _ if laboratoryExpired(s, receivedAt) =>
        onTimeout(s).map(next =>
          Left(LaboratoryTurns.rejection(next, Some(command.commandId), Lab.ErrorCode.GameEnded, GameOverReason))
        )
      case Left(error) => IO.pure(Left(error))
      case Right(None) =>
        LaboratoryTurns(s, seat, command, receivedAt) match
          case Left(error)  => IO.pure(Left(error))
          case Right(group) => publishLaboratory(group).as(Right(Lab.Receipt(command.commandId, group.session.version)))

  private def laboratoryExpired(s: Session, at: FiniteDuration): Boolean =
    s.lab.isDefined && s.decisionActive && (turnBudget(s, EngineOps.activeSeat(s.state)) match
      case Some(budget) => s.turnStartedAt.exists(start => at - start >= budget)
      case None         => s.labActivityAt.exists(start => at - start >= idleCheck))

  private def expireLaboratoryDecision: IO[Unit] =
    (stateRef.get, IO.monotonic).flatMapN((s, now) =>
      if laboratoryExpired(s, now) then onTimeout(s).flatMap(stateRef.set) else IO.unit
    )

  private def process(
      s: Session,
      seat: Seat,
      command: GameCommand,
      receivedAt: FiniteDuration,
      reply: Option[Deferred[IO, TurnVerdict]]
  ): IO[Session] =
    if laboratoryExpired(s, receivedAt) then
      onTimeout(s).flatTap(_ => answer(reply, TurnVerdict.Refused(GameOverReason)))
    else
      s.status match
        case GameStatus.Ended(_) => answer(reply, TurnVerdict.Refused(GameOverReason)).as(s)
        case GameStatus.Active
            if s.awaitingJoins && !command.isInstanceOf[GameCommand.SubmitSeed] &&
              !(s.lab.isDefined && command == GameCommand.Resign) &&
              !(s.invitation && command == GameCommand.Abort) =>
          answer(reply, TurnVerdict.Refused("waiting for both players")).as(s)
        case GameStatus.Active =>
          command match
            case GameCommand.Resign                              => handleResign(s, seat, reply)
            case GameCommand.SubmitSeed(seed)                    => handleSubmitSeed(s, seat, seed)
            case GameCommand.ArmDrawOffer(armed)                 => handleArmDrawOffer(s, seat, armed)
            case GameCommand.RespondDraw(accept)                 => handleRespondDraw(s, seat, accept, reply)
            case GameCommand.SubmitTurn(_, _) if s.lab.isDefined =>
              answer(reply, TurnVerdict.Refused("use a versioned LabCommand")).as(s)
            case GameCommand.SubmitTurn(uci, offerDraw) => handleSubmitTurn(s, seat, uci, offerDraw, receivedAt, reply)
            case GameCommand.Abort                      => handleAbort(s, seat, reply)

  /** Cancel a game by link that is still waiting for both seats (#334). Either seat may: until the link is redeemed
    * both seats belong to the creator, so the room cannot single the creator out, and nobody loses a result by it. The
    * game ends `Aborted` through the ordinary end path, so it moves no rating and leaves no archived replay. Anything
    * else — a started game, a rematch, a spectator — is refused.
    */
  private def handleAbort(s: Session, seat: Seat, reply: Option[Deferred[IO, TurnVerdict]]): IO[Session] =
    if s.invitation && s.awaitingJoins && seat.side.isDefined then
      endGame(s, GameOver(GameResult.Draw, Termination.Aborted))
        .flatTap(next => answer(reply, TurnVerdict.Applied(next.version)))
    else answer(reply, TurnVerdict.Refused(NotCancellable)).as(s)

  private def handleResign(
      s: Session,
      seat: Seat,
      reply: Option[Deferred[IO, TurnVerdict]]
  ): IO[Session] =
    if s.lab.isDefined && s.awaitingJoins && seat.side.isDefined then
      endGame(s, GameOver(GameResult.Draw, Termination.Aborted))
        .flatTap(next => answer(reply, TurnVerdict.Applied(next.version)))
    else
      seat.side match
        case Some(loser) =>
          endGame(s, GameOver(GameResult.Win(loser.opponent), Termination.Resign))
            .flatTap(s1 => answer(reply, TurnVerdict.Applied(s1.version)))
        case None =>
          emit(s, v => GameEvent.Rejected(v, seat, "spectator cannot resign"))
            .flatTap(_ => answer(reply, TurnVerdict.Refused("spectator cannot resign")))

  private def handleSubmitSeed(
      s: Session,
      seat: Seat,
      seed: String
  ): IO[Session] =
    seat.side match
      case None    => emit(s, v => GameEvent.Rejected(v, seat, "spectator cannot submit a seed"))
      case Some(_) =>
        // Accept exactly one seed per seat, and only before the opening roll — afterwards the dice are locked.
        if s.ply > 0L || s.clientSeeds.contains(seat) || s.lab.exists(_.frozenClientSeeds.isDefined) then IO.pure(s)
        else if s.lab.isDefined && !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(seed) then
          emit(s, v => GameEvent.Rejected(v, seat, "seed must be valid Unicode"))
        else if seed.length < MinSeedChars || seed.length > MaxSeedChars then
          emit(s, v => GameEvent.Rejected(v, seat, s"seed must be $MinSeedChars..$MaxSeedChars characters"))
        else
          val seeded = s.copy(clientSeeds = s.clientSeeds.updated(seat, seed))
          // Commit the accepted seed (no event is emitted for it), then — if both seats are in and the game
          // already started — open the gate and roll the opening turn from the durable state.
          if seeded.lab.isDefined then commit(seeded).flatMap(tryStartLaboratory)
          else if seeded.started && seeded.hasAllSeeds then commit(seeded).flatMap(beginTurn)
          else commit(seeded)

  private def handleArmDrawOffer(
      s: Session,
      seat: Seat,
      armed: Boolean
  ): IO[Session] =
    // The socket routes this command through `armDrawOffer`, which owns the private reply the client needs, so
    // this fire-and-forget path is not how a player arms. It is kept, rather than dropped, so that any caller
    // holding a decoded `GameCommand` still applies the same transition through the same pure function — only
    // the answer is unavailable here, which is exactly why the socket does not use it.
    val (sNext, _) = s.armDrawOffer(seat, armed)
    IO.pure(sNext)

  private def handleRespondDraw(
      s: Session,
      seat: Seat,
      accept: Boolean,
      reply: Option[Deferred[IO, TurnVerdict]]
  ): IO[Session] =
    seat.side match
      case None =>
        emit(s, v => GameEvent.Rejected(v, seat, "spectator cannot respond to draw offer"))
          .flatTap(_ => answer(reply, TurnVerdict.Refused("spectator cannot respond to draw offer")))
      case Some(_) =>
        val active = EngineOps.activeSeat(s.state)
        if !s.decisionActive || seat != active then
          emit(s, v => GameEvent.Rejected(v, seat, NotYourTurn))
            .flatTap(_ => answer(reply, TurnVerdict.Refused(NotYourTurn)))
        else if !s.pendingDrawOffer.exists(_ != seat) then
          emit(s, v => GameEvent.Rejected(v, seat, "no draw offer pending"))
            .flatTap(_ => answer(reply, TurnVerdict.Refused("no draw offer pending")))
        else if accept then
          endGame(s.copy(pendingDrawOffer = None), GameOver(GameResult.Draw, Termination.Draw))
            .flatTap(s1 => answer(reply, TurnVerdict.Applied(s1.version)))
        else
          val s1 = s.copy(
            pendingDrawOffer = None,
            armedDrawOffer = s.armedDrawOffer.updated(seat, false)
          )
          emit(s1, v => GameEvent.DrawDeclined(v, seat))
            .flatMap(st => if st.lab.isDefined then IO.pure(st) else revealDiceAndBegin(st))
            .flatTap(s2 => answer(reply, TurnVerdict.Applied(s2.version)))

  private def handleSubmitTurn(
      s: Session,
      seat: Seat,
      uci: List[String],
      offerDraw: Boolean,
      receivedAt: FiniteDuration,
      reply: Option[Deferred[IO, TurnVerdict]]
  ): IO[Session] =
    // The verdict is answered AFTER the outcome event is emitted (state written, snapshot persisted,
    // broadcast), so a synchronous `Applied` already implies durability.
    if !s.pending || seat != EngineOps.activeSeat(s.state) then
      emit(s, v => GameEvent.Rejected(v, seat, NotYourTurn))
        .flatTap(_ => answer(reply, TurnVerdict.Refused(NotYourTurn)))
    else if s.pendingDrawOffer.exists(_ != seat) then
      emit(s, v => GameEvent.Rejected(v, seat, "dice not rolled yet — accept or decline draw offer first"))
        .flatTap(_ => answer(reply, TurnVerdict.Refused("dice not rolled yet — accept or decline draw offer first")))
    else
      // Reject illegal submissions against the index cached at roll time.
      val turn = s.chess960Rights match
        case Some(rights) =>
          Option
            .when(s.turnCache.chess960Paths.contains(uci))(EngineOps.applyChess960Path(s.state, rights, uci, s.rules))
        case None =>
          s.turnCache.turns
            .get(uci)
            .map: path =>
              val (next, winner) = EngineOps.applyPath(s.state, path)
              Right(EngineOps.CompletedTurn(next, None, winner))
      turn match
        case None =>
          emit(s, v => GameEvent.Rejected(v, seat, "illegal turn"))
            .flatTap(_ => answer(reply, TurnVerdict.Refused("illegal turn")))
        case Some(result) =>
          fromRules(result).flatMap(applyTurnMove(s, seat, uci, _, offerDraw, receivedAt, reply))

  private def applyTurnMove(
      s: Session,
      seat: Seat,
      uci: List[String],
      turn: EngineOps.CompletedTurn,
      offerDraw: Boolean,
      receivedAt: FiniteDuration,
      reply: Option[Deferred[IO, TurnVerdict]]
  ): IO[Session] =
    val winner   = turn.winner
    val nextDfen = turn.dfen
    // Stop the mover's clock at the receive time (not now, after validation) and apply the control's bonus
    // before the next turn rolls and resets the clock for the other side.
    val (sd, elapsedMs) = debit(s, seat, receivedAt)

    val canOffer   = sd.mayOffer(seat)
    val riderOffer = offerDraw
    val armedOffer = sd.armedDrawOffer.getOrElse(seat, false)
    val offer      = (riderOffer || armedOffer) && canOffer

    val nextArmed   = sd.armedDrawOffer.updated(seat, false)
    val nextToggles = Map.empty[Seat, Int]

    val (newPendingOffer, newLastOfferer, nextTurnsSinceLastOffer) =
      if winner.isDefined then (None, sd.lastDrawOfferer, sd.turnsSinceLastOffer)
      else if offer then (Some(seat), Some(seat), sd.turnsSinceLastOffer.updated(seat, 0))
      else
        (
          None,
          sd.lastDrawOfferer,
          sd.turnsSinceLastOffer.updated(seat, sd.turnsSinceLastOffer.getOrElse(seat, 0) + 1)
        )

    emit(
      sd.copy(
        state = turn.state,
        chess960Rights = turn.chess960Rights,
        pending = false,
        turnCache = TurnCache.empty,
        armedDrawOffer = nextArmed,
        drawTogglesThisTurn = nextToggles,
        pendingDrawOffer = newPendingOffer,
        lastDrawOfferer = newLastOfferer,
        turnsSinceLastOffer = nextTurnsSinceLastOffer,
        turns = sd.turns :+ TurnRecord(sd.ply, colorLetter(seat), sd.lastRoll, uci, nextDfen, Some(elapsedMs))
      ),
      v => GameEvent.TurnPlayed(v, seat, uci, nextDfen)
    ).flatMap: s1 =>
      (winner match
        case Some(w) => endGame(s1, GameOver(GameResult.Win(w), Termination.KingCaptured))
        case None    => advanceOrEnd(s1)
      ).flatTap(s2 =>
        answer(
          reply,
          TurnVerdict.Applied(s1.version, drawOffered = offer && s2.status == GameStatus.Active)
        )
      )

  /** Complete a synchronous reply channel, if the command carried one. */
  /** One line per refusal a player could not have predicted, so the open question in ADR 006 decision 1 — whether the
    * right to offer a draw should return on its own, and after how many turns — is eventually answered from how often
    * players actually hit the wall, rather than from competing intuitions. Deliberately not an error: being told the
    * opponent holds the right is the rule working, not a fault.
    */
  private def reportDrawArmRefusal(seat: Seat, response: DrawOfferArmed): IO[Unit] =
    response.reason match
      case Some(reason) if reason == OpponentMustOfferReason || reason == DrawCooldownReason =>
        Console[IO].println(
          s"[play][draw] $seat wanted to offer a draw and could not: $reason" +
            response.availableAfterTurns.fold("")(turns => s" (returns after $turns own turns)")
        )
      case _ => IO.unit

  private def answer(reply: Option[Deferred[IO, TurnVerdict]], verdict: TurnVerdict): IO[Unit] =
    reply.traverse_(_.complete(verdict).void)

object GameRoom:
  final private class PresenceLease(val seat: Seat)

  final private case class LeasePresence(admittedAt: Option[Instant], closedAt: Option[Instant]):
    def presentAt(at: Option[Instant]): Boolean = at match
      case None           => admittedAt.isDefined && closedAt.isEmpty
      case Some(deadline) =>
        admittedAt.exists(_.isBefore(deadline)) && closedAt.forall(closed => !closed.isBefore(deadline))

  final case class InitialJoinGate(
      deadline: Instant,
      startup: RematchStartup,
      save: (GameSnapshot, RematchStartup) => IO[Unit],
      now: IO[Instant] = IO.realTimeInstant,
      confirms: (GameSnapshot, RematchStartup) => IO[Boolean] = (_, _) => IO.pure(false)
  )

  /** The join gate of a game by link. Unlike a rematch's, its writes are the game's own snapshots, which carry the gate
    * (`GameSnapshot.invitation`), so the ordinary store and the ordinary restart recovery serve it.
    */
  private def invitationGate(deadline: Instant, persistence: RoomPersistence, now: IO[Instant]): InitialJoinGate =
    InitialJoinGate(
      deadline,
      RematchStartup(RematchStartupPhase.AwaitingJoins, Set.empty, None),
      (snapshot, _) => persistence.save(snapshot),
      now
    )

  /** Whether `seat` may be rebound to `claimer` (#285).
    *
    * True only while BOTH seats still hold the SAME principal AND the claimer is somebody else. That single condition
    * carries the whole safety argument:
    *
    *   - it matches exactly one shape — friend-by-link, where `POST /games` seats the creator (or one guest id) on both
    *     sides because the second player is authorized by POSSESSING a token rather than by being named;
    *   - every other game (a lobby accept, a challenge, a ladder pairing) starts with two distinct principals, so it
    *     can never rebind and needs no special case here;
    *   - the creator opening their OWN board is a no-op, because they already hold that seat — so testing your own
    *     share link cannot accidentally settle the friend's side onto you;
    *   - once the two seats differ the game has two identities and nothing rebinds again, so a second person handed the
    *     same link cannot take the first claimer's attribution away. They can still play the seat (possession grants
    *     play, unchanged) — they just do not become its recorded identity.
    */
  private[play] def claimable(players: Map[Seat, Principal], seat: Seat, claimer: Principal): Boolean =
    val held = players.values.toSet
    players.contains(seat) && held.sizeIs == 1 && !held.contains(claimer)

  private val MaxPlies           = 5000L
  private val FiftyMoveHalfMoves = 100
  private val NotYourTurn        = "not your turn"
  private val GameOverReason     = "game is over"
  private val AbortedReason      = "game aborted before the command could be applied"
  private val NotCancellable     = "only a game waiting for both players can be cancelled"

  /** Per-subscriber fan-out buffer. A subscriber this many events behind is dropped, never blocking the writer. */
  val DefaultFanOutBuffer: Int = 256

  /** Anti-abandonment turn cap for **Unlimited** games (and the brief between-turn windows in any game): if the side to
    * move doesn't act within this, it forfeits. Timed controls (SuddenDeath/Fischer/PerMove) instead enforce the real
    * per-side clock; see `deadlineFor`.
    */
  val DefaultIdleCheck: FiniteDuration = FiniteDuration(120, "seconds")

  /** How long a seat may be without any connection before it forfeits — long enough to ride out a tab refresh or a
    * brief network blip (paired with client auto-reconnect), short enough that a truly-gone player doesn't strand the
    * opponent for long.
    */
  val DefaultDisconnectGrace: FiniteDuration = FiniteDuration(30, "seconds")

  /** How long the opening roll is held for both seats to submit their post-commit dice seed (provably-fair, #13). A
    * real client/bot seeds within milliseconds of connecting, so this only bites a client that never seeds — after it,
    * the game force-starts and any missing seat falls back to its (already-public) external id, so a game never stalls.
    */
  val DefaultSeedGrace: FiniteDuration = FiniteDuration(5, "seconds")

  /** Move presentation and animation timings matching client-side SPA (`timings.ts`). Used to pause clocks while moves
    * are played out for human players.
    */
  val MoveStepDuration: FiniteDuration      = 1000.millis
  val RollAnimationDuration: FiniteDuration = 600.millis
  val PassDwellDuration: FiniteDuration     = 1500.millis

  /** Accepted bounds for a client dice seed (characters). The lower bound asks for real entropy (≥16 chars, e.g. the
    * hex of 8+ random bytes); the upper bound caps abuse. A weak or absent seed only weakens that seat's own
    * contribution — the committed server seed still makes the dice ungrindable.
    */
  private val MinSeedChars = 16
  private val MaxSeedChars = 256

  /** `drawReofferTurns` value meaning the right to offer a draw never returns on its own: once a seat's offer has been
    * delivered, only the opponent may offer next, until they offer in turn. This is the model ADR 006 calls a passing
    * right, the same shape as the doubling cube's ownership, and it is what shipped before #105.
    */
  val DrawRightNeverReturns: Int = 0

  /** How many of its own turns a seat must complete before its right to offer a draw returns on its own.
    *
    * The rule is deliberately a setting rather than a constant: no external authority defines it for Dice Chess yet,
    * and reasonable people disagree (ADR 006 decision 1). `PLAY_DRAW_REOFFER_TURNS` is read once in `Main` and passed
    * down; the default keeps the pre-#105 behaviour, so enabling a return is an explicit operator choice measured
    * against the refusal telemetry rather than a silent loosening of a live rule.
    */
  val DefaultDrawReofferTurns: Int = DrawRightNeverReturns

  final case class RoomTuning(
      fanOutBuffer: Int = DefaultFanOutBuffer,
      idleCheck: FiniteDuration = DefaultIdleCheck,
      disconnectGrace: FiniteDuration = DefaultDisconnectGrace,
      seedGrace: FiniteDuration = DefaultSeedGrace,
      drawReofferTurns: Int = DefaultDrawReofferTurns,
      // The wall clock a game by link reads its join deadline from (#334). Tests inject a controllable one, like the
      // rematch gate's `InitialJoinGate.now`.
      wallClock: IO[Instant] = IO.realTimeInstant
  )
  object RoomTuning:
    val Default: RoomTuning = RoomTuning()

  final case class SeatMetadata(
      displayNames: Map[String, String] = Map.empty,
      ratings: Map[String, Double] = Map.empty
  )
  object SeatMetadata:
    val Empty: SeatMetadata = SeatMetadata()

  final case class GameConfig(
      timeControl: TimeControl = TimeControl.Unlimited,
      rated: Boolean = false,
      ladder: Boolean = false,
      origin: GameOrigin = GameOrigin.Legacy,
      initialDfen: String = EngineOps.InitialDfen,
      // The eligibility classification behind `rated` (#146): what was asked for, the namespace, the policy version.
      // `rated` stays a separate field because every reader of it predates the classification; the registry keeps the
      // two consistent (`rated == classification.rated`).
      ratedRequested: Boolean = false,
      ratingDomain: RatingDomain = RatingDomain.Casual,
      ratingPolicyVersion: Int = 0,
      // A game by link that waits for both seats before its first roll (#334): how long the wait may last from
      // creation. `None` for every other game, which starts at once.
      joinWindow: Option[FiniteDuration] = None,
      gameRules: Option[GameRules] = None
  )
  object GameConfig:
    val Default: GameConfig = GameConfig()

  final case class RoomPersistence(
      save: GameSnapshot => IO[Unit] = _ => IO.unit,
      durability: Durability = Durability.BestEffort
  )
  object RoomPersistence:
    val Ephemeral: RoomPersistence = RoomPersistence()

  /** Refusal reasons for `ArmDrawOffer`, named once because the socket edge answers a spectator with the same wording
    * the room would have used (see `PlayRoutes.fromClient`).
    */
  private[play] val SpectatorCannotArmReason = "spectator cannot arm draw offer"
  private[play] val OpponentMustOfferReason  = "opponent must offer next"
  private[play] val DrawCooldownReason       = "draw offer cooldown"
  private[play] val OfferAlreadyDelivered    = "draw offer already delivered"
  private[play] val RespondToOfferFirst      = "respond to the pending draw offer first"
  private[play] val TooManyDrawToggles       = "too many draw toggles"

  /** Changes of the standing flag one seat may make within a single turn. A no-op change does not count, so this is a
    * budget for genuine indecision, not for the client's own re-sends.
    */
  private[play] val MaxDrawTogglesPerTurn: Int = 10

  /** The UCI index is eager. The wire tree is built at most once, on its first read by `legalMoves`. Scala's
    * thread-safe lazy val also covers readers outside the room's writer fiber. Session copies share this cache.
    */
  final private[play] class TurnCache(
      val turns: Map[List[String], List[Move]],
      buildTree: => MoveTree,
      val chess960Paths: Set[List[String]] = Set.empty
  ):
    lazy val tree: MoveTree = buildTree
    def nonEmpty: Boolean   = turns.nonEmpty || chess960Paths.nonEmpty

  private[play] object TurnCache:
    val empty: TurnCache = new TurnCache(Map.empty, MoveTree.empty)

  private[play] def turnCache(state: GameState): TurnCache =
    val turns = EngineOps.legalMovePaths(state).map(path => path.map(EngineOps.toUci) -> path).toMap
    new TurnCache(turns, MoveTree.fromPaths(turns.keys.toList))

  private def configuredTurnCache(state: GameState, chess960Rights: Option[String]): Either[String, TurnCache] =
    chess960Rights match
      case None         => Right(turnCache(state))
      case Some(rights) =>
        EngineOps
          .chess960Paths(state, rights)
          .map: paths =>
            new TurnCache(Map.empty, MoveTree.fromPaths(paths), paths.toSet)

  /** A live subscriber's mailbox plus a one-shot "you fell behind, disconnect" signal. */
  final private case class Subscriber(id: Long, queue: Queue[IO, GameEvent], dropped: Deferred[IO, Unit])

  /** The writer's verdict on a synchronously-submitted turn — the request/response face of `TurnPlayed`/`Rejected`. */
  enum TurnVerdict:
    case Applied(version: Long, drawOffered: Boolean = false)
    case Refused(reason: String)

  /** The writer's verdict on a `POST /bot/game/{id}/draw/offer` (arm the standing draw-offer flag, #106). */
  enum DrawArmVerdict:
    case Armed
    case Noop
    case Refused(reason: String, availableAfterTurns: Option[Int] = None)

  /** The writer's verdict on a `DELETE /bot/game/{id}/draw/offer` (disarm the standing draw-offer flag, #106). */
  enum DrawDisarmVerdict:
    case Disarmed
    case Noop
    case Refused(reason: String)

  /** Atomic snapshot of an active game row for the Bot API (`GET /bot/games`, #106). */
  final case class BotGameRow(
      activeSeat: Seat,
      dicePending: Boolean,
      timeControl: TimeControl,
      clocks: Option[Clocks],
      version: Long,
      decision: Option[String],
      mayOfferDraw: Boolean,
      drawOfferArmed: Boolean,
      gameRules: Option[GameRules]
  )

  private enum Msg:
    case Laboratory(
        seat: Seat,
        command: Lab.Command,
        receivedAt: FiniteDuration,
        reply: Deferred[IO, Either[Lab.Rejection, Lab.Receipt]]
    )
    case Presence(seat: Seat, connected: Boolean, lease: PresenceLease, reply: Deferred[IO, Unit])
    case Begin
    case ResumeConfiguredTurn
    case Abort
    case Command(
        seat: Seat,
        command: GameCommand,
        receivedAt: FiniteDuration,
        reply: Option[Deferred[IO, TurnVerdict]]
    )
    case ArmDrawOfferMsg(
        seat: Seat,
        armed: Boolean,
        reply: Deferred[IO, DrawOfferArmed]
    )
    case Timeout
    // #285: bind a seat to whoever redeemed its join token. Goes through the inbox like every other write — the
    // consumer fiber is the only writer of `players`, and a route handler must never touch it directly.
    case ClaimSeat(
        seat: Seat,
        claimer: Principal,
        displayName: Option[String],
        rating: Option[Double],
        reply: Deferred[IO, Boolean]
    )

  final private[play] case class Session(
      state: GameState,
      version: Long,
      players: Map[Seat, Principal],
      // Display names for the seats, keyed by external id — resolved ONCE when the room is created and carried
      // verbatim afterwards, exactly like `rated`/`ladder`. A room emits a snapshot on every move, so this must never
      // become a lookup: `publicAt` is called far too often for that. The cost of freezing it is that a rename
      // mid-game keeps the old label until the next room, which is the better trade — a board whose opponent label
      // changes under you mid-game is worse than one that is a few minutes stale.
      displayNames: Map[String, String],
      // Settled ratings for the seats, keyed by external id (#290) — resolved once at creation and frozen exactly
      // like `displayNames`, and for the same two reasons: `publicAt` runs on every event, and "your rating as of
      // game start" is the number the issue asks for, so drifting mid-game would be wrong even if it were cheap.
      ratings: Map[String, Double],
      dice: DiceSource,
      ply: Long,
      pending: Boolean,
      status: GameStatus,
      timeControl: TimeControl,
      // Decided once at creation (`GameRegistry.isRated`) and carried verbatim into every snapshot; never
      // recomputed mid-game.
      rated: Boolean = false,
      // Whether the ladder scheduler started this game, as opposed to a direct challenge or a catalog game —
      // decided once at creation, carried verbatim like `rated`. The only marker in `game_results` distinguishing
      // a scheduler-started game, which is what keeps a casual/challenge timeout from ever tripping ladder
      // auto-park (`RatingBatch.shouldPark`, #150).
      ladder: Boolean = false,
      origin: GameOrigin = GameOrigin.Legacy,
      // The classification behind `rated` (#146), carried verbatim like it. `None` for a room restored from a snapshot
      // written before classification existed — the store then records the row's domain as `legacy`.
      ratedRequested: Option[Boolean] = None,
      ratingDomain: Option[RatingDomain] = None,
      ratingPolicyVersion: Option[Int] = None,
      remaining: Map[Seat, FiniteDuration] = Map.empty,
      turnStartedAt: Option[FiniteDuration] = None,
      // Provably-fair dice gate: `started` flips on the first Begin; `startedAt` stamps it (to measure the seed grace);
      // `clientSeeds` collects each seat's post-commit entropy before the opening roll.
      started: Boolean = false,
      startedAt: Option[FiniteDuration] = None,
      clientSeeds: Map[Seat, String] = Map.empty,
      // The dice of the turn in flight (recorded into `turns` when the turn completes) and the completed-turn history
      // — kept for the end-of-game analytics handoff, and persisted so it survives a restart.
      lastRoll: List[Int] = Nil,
      turns: Vector[TurnRecord] = Vector.empty,
      createdAtEpochMs: Option[Long] = None,
      // The roll-in-flight turn cache (see `turnCache`): the UCI index `SubmitTurn` validates against and the
      // lazy wire tree. Transient: never persisted (a pure function of the pending `state`), recomputed on
      // restore, cleared when the turn completes.
      turnCache: TurnCache = TurnCache.empty,
      // Whether a draw offer from the opponent is currently live on this turn (#327). `None` when no offer is pending.
      pendingDrawOffer: Option[Seat] = None,
      // The seat that last offered a draw, enforcing the Option A alternation anti-spam rule (#327).
      lastDrawOfferer: Option[Seat] = None,
      // Transient standing draw offer flags per seat.
      armedDrawOffer: Map[Seat, Boolean] = Map.empty,
      // Count of own completed turns since last delivered offer per seat.
      turnsSinceLastOffer: Map[Seat, Int] = Map.empty,
      // Toggle count per seat per turn.
      drawTogglesThisTurn: Map[Seat, Int] = Map.empty,
      // Configured cooldown turns before re-offering.
      drawReofferTurns: Int = DefaultDrawReofferTurns,
      rematchStartup: Option[RematchStartup] = None,
      rematchJoinDeadline: Option[Instant] = None,
      resumedActiveRematch: Boolean = false,
      // A game by link created with `awaitJoins` (#334). It reuses the rematch gate (`rematchStartup`, `rematchJoinDeadline`,
      // the presence leases) but publishes only the general `startup`, ends `Aborted` at its deadline whoever is
      // connected, and may be cancelled with `Abort` while it waits.
      invitation: Boolean = false,
      lab: Option[LaboratoryStorage.State] = None,
      labActivityAt: Option[FiniteDuration] = None,
      gameRules: Option[GameRules] = None,
      rules: RulesConfig = RulesConfig.Standard,
      chess960Rights: Option[String] = None
  ):
    def dfen: String = EngineOps.roomDfen(state, chess960Rights)

    def ended: Boolean = status match
      case GameStatus.Ended(_) => true
      case GameStatus.Active   => false

    /** Whether `s` is permitted to offer a draw under the re-offer rule: the right is held by whoever did not offer
      * last, and comes back to `s` on its own only when the deployment configured it to (see `drawReofferTurns`).
      */
    def mayOffer(s: Seat): Boolean =
      s.side.isDefined &&
        status == GameStatus.Active &&
        pendingDrawOffer.isEmpty &&
        (!lastDrawOfferer.contains(s) || drawRightReturned(s))

    /** Whether `s`'s own right to offer has come back without the opponent offering. Never when the deployment leaves
      * `drawReofferTurns` at [[DrawRightNeverReturns]].
      */
    private def drawRightReturned(s: Seat): Boolean =
      drawReofferTurns > 0 && turnsSinceLastOffer.getOrElse(s, 0) >= drawReofferTurns

    /** How many more of `s`'s own turns must be completed before the right returns; `None` when it never does, so a
      * client is never told to wait out a number that will not arrive.
      */
    private def availableAfterTurns(s: Seat): Option[Int] =
      Option.when(drawReofferTurns > 0)(drawReofferTurns - turnsSinceLastOffer.getOrElse(s, 0))

    /** Arm or disarm the standing draw offer for `seat`, answering privately. The state-based refusals come first, so a
      * player is told what the game forbids rather than that they toggled too often; a change to the value the seat
      * already holds is a no-op and costs nothing, since a client re-sending its state must not spend the budget.
      */
    def armDrawOffer(seat: Seat, requestedArmed: Boolean): (Session, DrawOfferArmed) =
      val currentArmed                                               = armedDrawOffer.getOrElse(seat, false)
      def refuse(reason: String, availableAfter: Option[Int] = None) =
        (this, DrawOfferArmed(armed = false, reason = Some(reason), availableAfterTurns = availableAfter))

      if seat.side.isEmpty then refuse(SpectatorCannotArmReason)
      else if ended then refuse(GameOverReason)
      else if pendingDrawOffer.contains(seat) then refuse(OfferAlreadyDelivered)
      else if pendingDrawOffer.isDefined then refuse(RespondToOfferFirst)
      else if requestedArmed == currentArmed then (this, DrawOfferArmed(armed = currentArmed))
      else if requestedArmed && !mayOffer(seat) then
        // The right is the opponent's. Name that, and only quote a number of turns when one will actually arrive.
        availableAfterTurns(seat) match
          case Some(turnsLeft) => refuse(DrawCooldownReason, Some(turnsLeft))
          case None            => refuse(OpponentMustOfferReason)
      else if drawTogglesThisTurn.getOrElse(seat, 0) >= MaxDrawTogglesPerTurn then
        (this, DrawOfferArmed(armed = currentArmed, reason = Some(TooManyDrawToggles)))
      else
        (
          copy(
            armedDrawOffer = armedDrawOffer.updated(seat, requestedArmed),
            drawTogglesThisTurn = drawTogglesThisTurn.updated(seat, drawTogglesThisTurn.getOrElse(seat, 0) + 1)
          ),
          DrawOfferArmed(armed = requestedArmed)
        )

    /** Every seated player has submitted a client seed. */
    def hasAllSeeds: Boolean = players.keySet.forall(clientSeeds.contains)

    /** The game has begun but is still holding the opening roll, waiting for the seats' client seeds. */
    def awaitingSeeds: Boolean = lab.isEmpty && started && ply == 0L && !ended && !hasAllSeeds

    /** The seed folded in for `seat`: the one it submitted, or — if it never did before the grace elapsed — its
      * external id as a deterministic, already-public fallback (so a missing seed never stalls the game).
      */
    def seedFor(seat: Seat): String = clientSeeds.getOrElse(seat, players.get(seat).fold("")(_.externalId))

    def awaitingJoins: Boolean = lab.fold(rematchStartup.exists(_.phase == RematchStartupPhase.AwaitingJoins))(
      _.turn.phase == Lab.Phase.AwaitingPlayers
    )

    def decisionActive: Boolean = lab.fold(pending)(_ => started && !ended)

    def isDrawPending: Boolean = decisionActive && pendingDrawOffer.exists(_ != EngineOps.activeSeat(state))

    def dicePending: Boolean = pending && !isDrawPending

    def publicAt(now: FiniteDuration): PublicGameState =
      val (revealed, seeds) = status match
        case GameStatus.Ended(_) if lab.forall(_.fairnessRevealed) => (Some(dice.reveal), Some(clientSeedsRevealed))
        case _                                                     => (None, None)
      val activeSt     = EngineOps.activeSeat(state)
      val startupPhase = rematchStartup
        .filter(_ => lab.isEmpty)
        .map { startup =>
          PublicRematchStartup(
            startup.phase match
              case RematchStartupPhase.AwaitingJoins => PublicRematchStartupPhase.AwaitingJoins
              case RematchStartupPhase.Active        => PublicRematchStartupPhase.Active
              case RematchStartupPhase.Aborted       => PublicRematchStartupPhase.Aborted,
            rematchJoinDeadline.filter(_ => startup.phase == RematchStartupPhase.AwaitingJoins)
          )
        }
        .orElse(Option.when(resumedActiveRematch)(PublicRematchStartup(PublicRematchStartupPhase.Active)))
      // `rematchStartup` stays a rematch-only field; the general `startup` (#334) is published for both kinds of gate.
      val publicRematch = startupPhase.filter(_ => !invitation)
      val publicStartup = startupPhase.map { gate =>
        val waiting = gate.phase == PublicRematchStartupPhase.AwaitingJoins
        if invitation then PublicStartup(gate.phase, JoinDeadlinePolicy.Abort, waiting && !ended, gate.joinDeadlineAt)
        else PublicStartup(gate.phase, JoinDeadlinePolicy.ForfeitAbsent, cancellable = false, gate.joinDeadlineAt)
      }
      PublicGameState(
        version,
        dfen,
        activeSt,
        dicePending,
        status,
        timeControl,
        liveClocks(this, now),
        dice.commit,
        revealed,
        seeds,
        None,
        // The public faces of the seats: bots by name, registered players by nickname, guests anonymous. The guest
        // rule (and the rating-only-on-a-named-face rule) lives in `PublicPlayer.ofExternalId`, not here.
        (players.get(Seat.White), players.get(Seat.Black))
          .mapN((w, b) =>
            Players(
              PublicPlayer.ofExternalId(w.externalId, displayNames, ratings),
              PublicPlayer.ofExternalId(b.externalId, displayNames, ratings)
            )
          ),
        Some(rated),
        ratingDomain,
        Option.when(isDrawPending)(DrawOffer(pending = true)),
        Option.when(dicePending)(mayOffer(activeSt)),
        Option.when(status == GameStatus.Active)(
          MayOfferDrawBy(white = mayOffer(Seat.White), black = mayOffer(Seat.Black))
        ),
        publicRematch,
        rulesVersion = Some(RulesVersion.value),
        lab = lab.map(_ => LaboratoryTurns.publicState(this)),
        startup = publicStartup,
        gameRules = gameRules
      )

    /** The pair of client seeds actually folded into the dice, for the end-of-game reveal. */
    def clientSeedsRevealed: ClientSeeds = lab
      .flatMap(_.frozenClientSeeds)
      .getOrElse(ClientSeeds(seedFor(Seat.White), seedFor(Seat.Black)))

  /** Create a room, or describe why the initial position is invalid — errors as values. */
  def create(
      players: Map[Seat, Principal],
      dice: DiceSource,
      config: GameConfig = GameConfig.Default,
      metadata: SeatMetadata = SeatMetadata.Empty,
      tuning: RoomTuning = RoomTuning.Default,
      persistence: RoomPersistence = RoomPersistence.Ephemeral
  ): IO[Either[String, GameRoom]] =
    val initial = for
      rules    <- engineConfig(config.gameRules)
      position <- EngineOps.roomPosition(config.gameRules.fold(config.initialDfen)(_.initialDfen), rules)
    yield (rules, position._1, position._2)
    initial match
      case Left(error)                    => IO.pure(Left(error))
      case Right((rules, state0, rights)) =>
        IO.uncancelable: poll =>
          for
            createdAt <- IO.realTime
            // Whole milliseconds, as the snapshot stores it: a resumed game must publish the very same deadline.
            gate <- config.joinWindow.traverse(window =>
              tuning.wallClock.map(at =>
                invitationGate(
                  at.plusNanos(window.toNanos).truncatedTo(java.time.temporal.ChronoUnit.MILLIS),
                  persistence,
                  tuning.wallClock
                )
              )
            )
            session0 = Session(
              state0,
              0L,
              players,
              metadata.displayNames,
              metadata.ratings,
              dice,
              0L,
              pending = false,
              GameStatus.Active,
              config.timeControl,
              rated = config.rated,
              ladder = config.ladder,
              origin = config.origin,
              ratedRequested = Some(config.ratedRequested),
              ratingDomain = Some(config.ratingDomain),
              ratingPolicyVersion = Some(config.ratingPolicyVersion),
              remaining = initialRemaining(config.timeControl, players.keys),
              createdAtEpochMs = Some(createdAt.toMillis),
              drawReofferTurns = tuning.drawReofferTurns,
              rematchStartup = gate.map(_.startup),
              rematchJoinDeadline = gate.map(_.deadline),
              invitation = gate.isDefined,
              gameRules = config.gameRules,
              rules = rules,
              chess960Rights = rights
            )
            seatTokens <- mintTokens(players.keys)
            room       <- build(
              session0,
              seatTokens,
              tuning,
              persistence,
              gate
            )
            // Unlike later snapshots, the creation row is fail-closed in EVERY mode: returning a room whose seat tokens
            // and dice commitment were never durable would make a successful admission impossible to resume after a
            // restart. Not retried either — a failed creation is the caller's to compensate (the admission ticket is
            // released, the claim fails), which is cheaper and more honest than a claim that hangs on a retry loop.
            _ <- poll(persistence.save(room.snapshotOf(session0)))
            _ <- room.runConsumer
          yield Right(room)

  /** Rebuild a room from a durable snapshot after a restart. Tokens, seeds, clocks and turn history come from the
    * snapshot; the caller re-derives the `DiceSource` from the stored server seed, so the committed dice sequence
    * continues (and still opens the published commitment at reveal). The mover's in-flight turn timer restarts —
    * monotonic time is process-scoped — which errs in the player's favour.
    */
  def restore(
      snapshot: GameSnapshot,
      dice: DiceSource,
      metadata: SeatMetadata = SeatMetadata.Empty,
      tuning: RoomTuning = RoomTuning.Default,
      persistence: RoomPersistence = RoomPersistence.Ephemeral,
      initialJoin: Option[InitialJoinGate] = None,
      // Display-only metadata: ordinary restart recovery must not reintroduce the initial-join gate.
      resumedActiveRematch: Boolean = false
  ): IO[Either[String, GameRoom]] =
    if (snapshot.lab.isDefined || snapshot.effectiveVariant != Lab.Classic) && initialJoin.isEmpty then
      IO.pure(Left("laboratory recovery requires the isolated room factory"))
    else
      // A game by link resumes its own gate from the snapshot (#334): still waiting means the gate is reinstalled with
      // the ORIGINAL deadline, which never moves — a deadline that passed while the server was down aborts the game on
      // the room's first step. An ended game can never be waiting, whatever an older write may say.
      val invitation         = restoredInvitation(snapshot, initialJoin)
      val invitationDeadline = invitation.map(gate => Instant.ofEpochMilli(gate.joinDeadlineAtEpochMs))
      val gate               = initialJoin.orElse(
        invitation
          .filter(_.phase == RematchStartupPhase.AwaitingJoins)
          .flatMap(_ => invitationDeadline)
          .map(invitationGate(_, persistence, tuning.wallClock))
      )
      val restored = for
        rules    <- engineConfig(snapshot.gameRules)
        position <- EngineOps.roomPosition(snapshot.dfen, rules)
        cache    <-
          if snapshot.pendingDrawOffer.isDefined || !snapshot.pending then Right(TurnCache.empty)
          else configuredTurnCache(position._1, position._2)
      yield (rules, position._1, position._2, cache)
      restored match
        case Left(error)                           => IO.pure(Left(s"corrupt snapshot dfen or rules: $error"))
        case Right((rules, state0, rights, cache)) =>
          IO.uncancelable { _ =>
            IO.monotonic.flatMap { now =>
              val session0 = Session(
                state0,
                snapshot.version,
                snapshot.players,
                metadata.displayNames,
                metadata.ratings,
                dice,
                snapshot.ply,
                snapshot.pending,
                snapshot.status,
                snapshot.timeControl,
                // A pre-existing row from before this field existed has no key at all (see GameSnapshot.rated) —
                // resolve that to unrated, exactly like createdAtEpochMs's own absent-key story.
                rated = snapshot.rated.getOrElse(false),
                ladder = snapshot.ladder.getOrElse(false),
                // One resolution rule for a legacy row, shared with the store's column projection and the V5 backfill.
                origin = snapshot.effectiveOrigin,
                // Absent keys stay absent (#146): the store writes `legacy` for them rather than a guessed domain.
                ratedRequested = snapshot.ratedRequested,
                ratingDomain = snapshot.ratingDomain,
                ratingPolicyVersion = snapshot.ratingPolicyVersion,
                remaining = snapshot.remainingMs.map((seat, ms) => seat -> FiniteDuration(ms, "milliseconds")),
                // A pending turn's clock restarts NOW: monotonic time is process-scoped, so the pre-crash start is
                // meaningless — but leaving it unset would let `debit` charge zero for the whole post-restart turn.
                turnStartedAt = restoredTurnStart(snapshot, state0, now),
                started = snapshot.started,
                startedAt = None,
                clientSeeds = snapshot.clientSeeds,
                lastRoll = snapshot.lastRoll,
                turns = snapshot.turns,
                createdAtEpochMs = snapshot.createdAtEpochMs,
                turnCache = cache,
                pendingDrawOffer = snapshot.pendingDrawOffer,
                lastDrawOfferer = snapshot.lastDrawOfferer,
                drawReofferTurns = tuning.drawReofferTurns,
                rematchStartup = initialJoin
                  .map(_.startup)
                  .orElse(invitation.map(gate => RematchStartup(gate.phase, Set.empty, None))),
                rematchJoinDeadline = initialJoin.map(_.deadline).orElse(invitationDeadline),
                resumedActiveRematch = resumedActiveRematch,
                invitation = invitation.isDefined,
                lab = snapshot.lab,
                labActivityAt = restoredLabActivity(snapshot, state0, now, tuning.idleCheck),
                gameRules = snapshot.gameRules,
                rules = rules,
                chess960Rights = rights
              )
              build(
                session0,
                snapshot.seatTokens,
                tuning,
                persistence,
                gate
              )
                .flatTap(room => startRestoredRoom(room, snapshot.status, snapshot.gameRules.isDefined))
                .map(Right(_))
            }
          }

  private def restoredInvitation(snapshot: GameSnapshot, initialJoin: Option[InitialJoinGate]): Option[InvitationGate] =
    snapshot.invitation.filter(_ => initialJoin.isEmpty).map { gate =>
      if snapshot.ended && gate.phase == RematchStartupPhase.AwaitingJoins then
        gate.copy(phase = RematchStartupPhase.Aborted)
      else gate
    }

  private def engineConfig(config: Option[GameRules]): Either[String, RulesConfig] =
    config.fold(Right(RulesConfig.Standard): Either[String, RulesConfig])(_.engineConfig)

  private def hasLabDecision(snapshot: GameSnapshot): Boolean =
    snapshot.lab.isDefined && snapshot.started && !snapshot.ended

  private def restoredTurnStart(snapshot: GameSnapshot, state: GameState, now: FiniteDuration): Option[FiniteDuration] =
    Option.when(snapshot.pending || hasLabDecision(snapshot))(
      snapshot.timeControl match
        case TimeControl.PerMove(seconds) if snapshot.lab.isDefined =>
          now - floorZero(
            seconds.seconds - snapshot.remainingMs
              .getOrElse(EngineOps.activeSeat(state), seconds.seconds.toMillis)
              .millis
          )
        case _ => now
    )

  private def restoredLabActivity(
      snapshot: GameSnapshot,
      state: GameState,
      now: FiniteDuration,
      idleCheck: FiniteDuration
  ): Option[FiniteDuration] =
    Option.when(hasLabDecision(snapshot))(
      now - floorZero(
        idleCheck - snapshot.remainingMs.getOrElse(EngineOps.activeSeat(state), idleCheck.toMillis).millis
      )
    )

  private def startRestoredRoom(room: GameRoom, status: GameStatus, configured: Boolean): IO[Unit] = status match
    case GameStatus.Ended(over) => room.completeRestored(over)
    case _                      => room.runConsumer *> room.resumeConfiguredGame.whenA(configured)

  /** Fresh laboratory image, saved strictly by the isolated registry before a consumer or response exists. */
  def laboratorySnapshot(
      players: Map[Seat, Principal],
      dice: DiceSource,
      timeControl: TimeControl,
      joinDeadlineAt: Instant,
      initialDfen: String = EngineOps.InitialDfen
  ): IO[Either[String, GameSnapshot]] =
    for
      tokens  <- mintTokens(players.keys)
      created <- IO.realTime
      snapshot = GameSnapshot(
        0L,
        initialDfen,
        players,
        tokens,
        dice.reveal,
        Map.empty,
        started = false,
        0L,
        pending = false,
        GameStatus.Active,
        timeControl,
        initialRemaining(timeControl, players.keys).map((seat, left) => seat -> left.toMillis),
        Nil,
        Vector.empty,
        createdAtEpochMs = Some(created.toMillis),
        rated = Some(false),
        ladder = Some(false),
        origin = Some(GameOrigin.Legacy),
        ratedRequested = Some(false),
        ratingDomain = Some(RatingDomain.Casual),
        variant = Some(Lab.TwoPairs),
        lab = Some(
          LaboratoryStorage.State(
            Lab.ProtocolVersion,
            Lab.Provenance(RulesVersion.value, Lab.DiceAlgorithm),
            initialDfen,
            LaboratoryStorage.PendingOffers(Lab.Phase.AwaitingPlayers, Nil, 0, None),
            None,
            Vector.empty,
            joinDeadlineAt.toEpochMilli,
            Set.empty,
            fairnessRevealed = false
          )
        )
      )
    yield LaboratoryTurns.validateRecovery(snapshot).map(_ => snapshot)

  def restoreLaboratory(
      snapshot: GameSnapshot,
      tuning: RoomTuning,
      persistence: RoomPersistence,
      confirms: GameSnapshot => IO[Boolean] = _ => IO.pure(false),
      now: IO[Instant] = IO.realTimeInstant
  ): IO[Either[String, GameRoom]] =
    val validated = for
      _ <- LaboratoryTurns.validateRecovery(snapshot)
      _ <- Either.cond(
        persistence.durability.isInstanceOf[Durability.Required],
        (),
        "laboratory rooms require durable writes"
      )
      dice <- DiceSource.fromHexSeed(snapshot.serverSeed).leftMap(_ => "invalid laboratory server seed")
    yield dice
    validated.flatTraverse: dice =>
      val lab   = snapshot.lab.get
      val phase = if snapshot.ended then RematchStartupPhase.Aborted
      else if snapshot.started then RematchStartupPhase.Active
      else RematchStartupPhase.AwaitingJoins
      restore(
        snapshot,
        dice,
        tuning = tuning,
        persistence = persistence,
        initialJoin = Some(
          InitialJoinGate(
            Instant.ofEpochMilli(lab.joinDeadlineAtEpochMs),
            RematchStartup(phase, lab.joined, None),
            (image, _) => persistence.save(image),
            now,
            (image, _) => confirms(image)
          )
        )
      )

  private def build(
      session0: Session,
      seatTokens: Map[Seat, String],
      tuning: RoomTuning,
      persistence: RoomPersistence,
      initialJoin: Option[InitialJoinGate]
  ): IO[GameRoom] =
    for
      ref         <- Ref.of[IO, Session](session0)
      inbox       <- Queue.unbounded[IO, Msg]
      subscribers <- Ref.of[IO, Map[Long, Subscriber]](Map.empty)
      nextId      <- Ref.of[IO, Long](0L)
      done        <- Deferred[IO, GameOver]
      presence    <- Ref.of[IO, Map[Seat, Int]](Map.empty)
      connections <- Ref.of[IO, Map[PresenceLease, LeasePresence]](Map.empty)
      graceFibers <- Ref.of[IO, Map[Seat, Fiber[IO, Throwable, Unit]]](Map.empty)
      stalled     <- Ref.of[IO, Boolean](false)
      inFlight    <- Ref.of[IO, Option[Deferred[IO, TurnVerdict]]](None)
      consumer    <- Ref.of[IO, Option[Fiber[IO, Throwable, Unit]]](None)
    yield new GameRoom(
      ref,
      inbox,
      subscribers,
      nextId,
      tuning.fanOutBuffer,
      seatTokens,
      tuning.idleCheck,
      done,
      presence,
      connections,
      graceFibers,
      tuning.disconnectGrace,
      tuning.seedGrace,
      persistence.save,
      persistence.durability,
      stalled,
      inFlight,
      initialJoin,
      consumer
    )

  /** Starting clocks for a timed control: both seats get the initial bank (SuddenDeath/Fischer). PerMove keeps no bank
    * (each turn gets a fresh budget) and Unlimited has no clock, so both start empty.
    */
  private[play] def initialRemaining(timeControl: TimeControl, seats: Iterable[Seat]): Map[Seat, FiniteDuration] =
    timeControl match
      case TimeControl.SuddenDeath(init) => seats.map(_ -> init.seconds).toMap
      case TimeControl.Fischer(init, _)  => seats.map(_ -> init.seconds).toMap
      case _                             => Map.empty

  /** Charge `mover` for the turn just completed, stopping the clock at `stoppedAt` — the moment the move was *received*
    * (sampled in `submit`), so neither queue-wait nor engine validation is billed to the player. Fischer then adds its
    * increment; SuddenDeath only debits; PerMove keeps no bank. Returns the updated session and the elapsed thinking
    * time in milliseconds.
    */
  private[play] def debit(s: Session, mover: Seat, stoppedAt: FiniteDuration): (Session, Long) =
    val elapsed   = s.turnStartedAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(stoppedAt - start))
    val elapsedMs = elapsed.toMillis
    val sNext     = s.timeControl match
      case TimeControl.Unlimited | TimeControl.PerMove(_) => s.copy(turnStartedAt = None)
      case TimeControl.SuddenDeath(_)                     =>
        val left = floorZero(s.remaining.getOrElse(mover, Duration.Zero) - elapsed)
        s.copy(remaining = s.remaining.updated(mover, left), turnStartedAt = None)
      case TimeControl.Fischer(_, inc) =>
        val left = floorZero(s.remaining.getOrElse(mover, Duration.Zero) - elapsed) + inc.seconds
        s.copy(remaining = s.remaining.updated(mover, left), turnStartedAt = None)
    (sNext, elapsedMs)

  private def floorZero(d: FiniteDuration): FiniteDuration = if d > Duration.Zero then d else Duration.Zero

  /** Analytics colour letter for a *player* seat (turn records are only ever created for the side that moved). */
  private def colorLetter(seat: Seat): String = if seat == Seat.White then "w" else "b"

  private[play] def distinctPlayers(s: Session): Boolean =
    (s.players.get(Seat.White), s.players.get(Seat.Black)) match
      case (Some(w), Some(b)) => w != b
      case _                  => false

  private[play] def isHuman(s: Session, seat: Seat): Boolean =
    s.players.get(seat) match
      case Some(Principal.Guest(_) | Principal.User(_)) => true
      case _                                            => false

  /** Delay before a player's chess clock begins ticking after a turn transition.
    *
    * In Bot vs Bot matches, or games where one principal controls both seats, no presentation pause is needed. When a
    * human player faces an opponent's completed turn, their board presents the opponent's moves (`MoveStepDuration` per
    * move) followed optionally by the dice roll animation (`RollAnimationDuration`), or the pass dwell
    * (`PassDwellDuration`) if the opponent passed. Pausing the clock for this grace window prevents human players from
    * losing clock time while observing animations.
    */
  private[play] def presentationGraceFor(s: Session, nextSeat: Seat): FiniteDuration =
    presentationGraceFor(s, nextSeat, includeRoll = true)

  private[play] def presentationGraceFor(
      s: Session,
      nextSeat: Seat,
      includeRoll: Boolean
  ): FiniteDuration =
    if !distinctPlayers(s) || !isHuman(s, nextSeat) then Duration.Zero
    else
      s.turns.lastOption match
        case None                                                            => Duration.Zero
        case Some(lastTurn) if lastTurn.activeColor == colorLetter(nextSeat) => Duration.Zero
        case Some(lastTurn)                                                  =>
          val dwell =
            if lastTurn.moves.isEmpty then PassDwellDuration
            else MoveStepDuration * lastTurn.moves.length
          if includeRoll then dwell + RollAnimationDuration else dwell

  /** The completed-turn history for a joining client's `Snapshot`, mapped from the room's analytics `turns`. */
  private def snapshotHistory(s: Session): List[SnapshotTurn] =
    s.turns.iterator
      .map(t =>
        SnapshotTurn(if t.activeColor == "w" then Seat.White else Seat.Black, t.dice, t.moves, t.fenAfter, t.labChoice)
      )
      .toList

  /** Remaining time per side as of `now`, in millis — the mover's in-progress turn already subtracted so a snapshot is
    * live, not frozen at the last completed turn. `None` for Unlimited (no clock).
    */
  private[play] def liveClocks(s: Session, now: FiniteDuration): Option[Clocks] =
    s.timeControl match
      case TimeControl.Unlimited => None
      case timeControl           =>
        val mover                          = Option.when(s.decisionActive)(EngineOps.activeSeat(s.state))
        def remainingFor(seat: Seat): Long =
          val bank = timeControl match
            case TimeControl.PerMove(spm) => spm.seconds
            case _                        => s.remaining.getOrElse(seat, Duration.Zero)
          val elapsed =
            if mover.contains(seat) then
              s.turnStartedAt.fold(Duration.Zero: FiniteDuration)(start => floorZero(now - start))
            else Duration.Zero
          floorZero(bank - elapsed).toMillis
        Some(Clocks(remainingFor(Seat.White), remainingFor(Seat.Black)))

  private[play] def mintTokens(seats: Iterable[Seat]): IO[Map[Seat, String]] =
    seats.toList.traverse(seat => randomToken.map(seat -> _)).map(_.toMap)

  private def randomToken: IO[String] = IO:
    val bytes = new Array[Byte](16)
    SecureRandom().nextBytes(bytes)
    bytes.map("%02x".format(_)).mkString
