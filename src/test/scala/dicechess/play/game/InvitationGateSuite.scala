package dicechess.play.game

import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import dicechess.play.core.*
import dicechess.play.dice.DiceSource
import dicechess.play.store.*
import io.circe.syntax.*
import munit.CatsEffectSuite

import java.time.Instant
import scala.concurrent.duration.*

/** The waiting phase of a game by link (#334): created with `InvitationSettings`, the room holds its first roll and
  * every clock until both seats have connected, ends `Aborted` at its deadline whoever is connected, and can be
  * cancelled with `Abort` while it waits. The deadline is read from an injected clock, as `RematchJoinSuite` does.
  */
class InvitationGateSuite extends CatsEffectSuite:
  private val epoch    = Instant.parse("2026-11-28T12:00:00Z")
  private val window   = 10.minutes
  private val deadline = epoch.plusSeconds(window.toSeconds)
  private val creator  = Principal.Guest("11111111-1111-4111-8111-111111111111")
  private val control  = TimeControl.SuddenDeath(60)
  private val tuning   = GameRoom.RoomTuning(seedGrace = 20.millis, disconnectGrace = 20.millis)
  private val aborted  = GameOver(GameResult.Draw, Termination.Aborted)

  private val waiting = PublicStartup(
    PublicRematchStartupPhase.AwaitingJoins,
    JoinDeadlinePolicy.Abort,
    cancellable = true,
    Some(deadline)
  )

  private def dice: IO[DiceSource] =
    IO.fromEither(DiceSource.fromHexSeed("a" * 64).leftMap(new RuntimeException(_)))

  final private case class Fixture(room: GameRoom, time: Ref[IO, Instant], saves: Ref[IO, List[GameSnapshot]])

  private def fixture(invitation: Boolean = true): Resource[IO, Fixture] =
    Resource.make {
      for
        time  <- Ref.of[IO, Instant](epoch)
        saves <- Ref.of[IO, List[GameSnapshot]](Nil)
        made  <- dice.flatMap(source =>
          GameRoom.create(
            Map(Seat.White -> creator, Seat.Black -> creator),
            source,
            config = GameRoom.GameConfig(timeControl = control),
            tuning = tuning,
            persistence = GameRoom.RoomPersistence(save = snapshot => saves.update(_ :+ snapshot)),
            invitation = Option.when(invitation)(GameRoom.InvitationSettings(window, time.get))
          )
        )
      yield Fixture(made.toOption.get, time, saves)
    }(f => f.room.abort)

  private def restored(snapshot: GameSnapshot, time: Ref[IO, Instant]): Resource[IO, GameRoom] =
    Resource.make(
      dice.flatMap(source =>
        GameRoom
          .restore(snapshot, source, tuning = tuning, invitationClock = time.get)
          .map(_.toOption.get)
      )
    )(_.abort)

  private def seeded(room: GameRoom): IO[Unit] =
    room.submit(Seat.White, GameCommand.SubmitSeed("white-seed-123456")) *>
      room.submit(Seat.Black, GameCommand.SubmitSeed("black-seed-123456"))

  private def result(room: GameRoom): IO[GameOver] = room.result.timeout(5.seconds)

  test("a creator connected alone sees no roll and no running clock, long past the seed grace"):
    fixture().use { f =>
      f.room.connection(Seat.White).use { _ =>
        for
          _       <- f.room.start *> seeded(f.room)
          _       <- IO.sleep(120.millis)
          state   <- f.room.snapshot
          open    <- f.room.awaitingInvitation
          written <- f.saves.get
        yield
          assertEquals(state.status, GameStatus.Active)
          assert(!state.dicePending)
          assertEquals(state.clocks, Some(Clocks(60000L, 60000L)))
          assertEquals(state.startup, Some(waiting))
          assertEquals(state.rematchStartup, None)
          assert(open)
          assert(written.nonEmpty)
          assert(
            written
              .forall(_.invitation.contains(InvitationGate(RematchStartupPhase.AwaitingJoins, deadline.toEpochMilli)))
          )
          assert(written.forall(!_.started))
      }
    }

  test("the game starts as soon as the second seat connects"):
    fixture().use { f =>
      f.room.connection(Seat.White).use { _ =>
        f.room.connection(Seat.Black).use { _ =>
          for
            _       <- f.room.start *> seeded(f.room)
            _       <- IO.sleep(120.millis)
            state   <- f.room.snapshot
            open    <- f.room.awaitingInvitation
            written <- f.saves.get
          yield
            assert(state.dicePending)
            assertEquals(
              state.startup,
              Some(PublicStartup(PublicRematchStartupPhase.Active, JoinDeadlinePolicy.Abort, cancellable = false))
            )
            assert(!open)
            assertEquals(written.last.invitation.map(_.phase), Some(RematchStartupPhase.Active))
        }
      }
    }

  test("the deadline aborts the game even while one seat is connected"):
    fixture().use { f =>
      f.room.connection(Seat.White).use { _ =>
        for
          _       <- f.time.set(deadline)
          _       <- f.room.start
          over    <- result(f.room)
          state   <- f.room.snapshot
          written <- f.saves.get
        yield
          assertEquals(over, aborted)
          assertEquals(state.startup.map(_.phase), Some(PublicRematchStartupPhase.Aborted))
          assertEquals(state.startup.map(_.cancellable), Some(false))
          assertEquals(written.last.invitation.map(_.phase), Some(RematchStartupPhase.Aborted))
          assert(written.forall(!_.started))
      }
    }

  test("either seat cancels a waiting game, and it ends Aborted"):
    fixture().use { f =>
      f.room.connection(Seat.White).use { _ =>
        for
          _     <- f.room.submit(Seat.Black, GameCommand.Abort)
          over  <- result(f.room)
          state <- f.room.snapshot
        yield
          assertEquals(over, aborted)
          assertEquals(state.status, GameStatus.Ended(aborted))
          assertEquals(state.startup.map(_.phase), Some(PublicRematchStartupPhase.Aborted))
      }
    }

  test("Abort after the game has started is refused and the game goes on"):
    fixture().use { f =>
      f.room.connection(Seat.White).use { _ =>
        f.room.connection(Seat.Black).use { _ =>
          for
            _     <- f.room.start *> seeded(f.room)
            _     <- IO.sleep(80.millis)
            _     <- f.room.submit(Seat.White, GameCommand.Abort)
            _     <- IO.sleep(80.millis)
            ended <- f.room.hasEnded
            state <- f.room.snapshot
          yield
            assert(!ended)
            assert(state.dicePending)
        }
      }
    }

  test("resigning and offering a draw are refused while the game waits"):
    fixture().use { f =>
      f.room.connection(Seat.White).use { _ =>
        for
          resigned <- f.room.resign(Seat.White)
          armed    <- f.room.armDrawOffer(Seat.White, armed = true)
          ended    <- f.room.hasEnded
        yield
          assertEquals(resigned, GameRoom.TurnVerdict.Refused("waiting for both players"))
          assert(!armed.armed)
          assert(!ended)
      }
    }

  test("an ordinary game refuses Abort and publishes no startup"):
    fixture(invitation = false).use { f =>
      for
        _     <- f.room.start *> seeded(f.room)
        _     <- IO.sleep(80.millis)
        _     <- f.room.submit(Seat.White, GameCommand.Abort)
        _     <- IO.sleep(40.millis)
        ended <- f.room.hasEnded
        state <- f.room.snapshot
        saved <- f.saves.get
      yield
        assert(!ended)
        assertEquals(state.startup, None)
        assert(saved.forall(_.invitation.isEmpty))
    }

  test("a restart while waiting resumes the wait with the original deadline"):
    fixture().use { f =>
      for
        saved <- f.saves.get.map(_.last)
        _     <- f.time.set(epoch.plusSeconds(120))
        over  <- restored(saved, f.time).use { room =>
          for
            _     <- room.start
            _     <- IO.sleep(40.millis)
            state <- room.snapshot
            _ = assertEquals(state.startup, Some(waiting))
            _ = assert(!state.dicePending)
            _    <- f.time.set(deadline)
            _    <- room.start
            over <- result(room)
          yield over
        }
      yield assertEquals(over, aborted)
    }

  test("a game resumed after its deadline is aborted at once"):
    fixture().use { f =>
      for
        saved <- f.saves.get.map(_.last)
        _     <- f.time.set(deadline.plusSeconds(1))
        over  <- restored(saved, f.time).use(room => room.start *> result(room))
      yield assertEquals(over, aborted)
    }

  test("a game resumed after it started keeps an active, non-cancellable startup and no gate"):
    fixture().use { f =>
      f.room.connection(Seat.White).use { _ =>
        f.room.connection(Seat.Black).use { _ =>
          f.room.start *> seeded(f.room) *> IO.sleep(80.millis)
        }
      } *> f.saves.get.map(_.last).flatMap { saved =>
        restored(saved, f.time).use { room =>
          room.snapshot.map { state =>
            assertEquals(state.startup.map(_.phase), Some(PublicRematchStartupPhase.Active))
            assertEquals(state.startup.map(_.cancellable), Some(false))
          }
        }
      }
    }

  test("a stored snapshot carries the gate only for a game by link, and rows written before it still decode"):
    fixture().use { f =>
      f.saves.get.map(_.last).map { saved =>
        val json = saved.asJson
        assertEquals(json.hcursor.downField("invitation").downField("phase").as[String], Right("awaiting_joins"))
        assertEquals(
          json.hcursor.downField("invitation").downField("joinDeadlineAtEpochMs").as[Long],
          Right(deadline.toEpochMilli)
        )
        assertEquals(json.as[GameSnapshot].map(_.invitation), Right(saved.invitation))
        assertEquals(json.mapObject(_.remove("invitation")).as[GameSnapshot].map(_.invitation), Right(None))
        assert(!saved.copy(invitation = None).asJson.asObject.exists(_.contains("invitation")))
      }
    }
