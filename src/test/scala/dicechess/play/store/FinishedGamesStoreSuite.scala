package dicechess.play.store

import cats.effect.IO
import cats.syntax.all.*
import com.dimafeng.testcontainers.PostgreSQLContainer
import com.dimafeng.testcontainers.munit.TestContainerForAll
import dicechess.play.core.*
import dicechess.play.core.LaboratoryProtocol.Phase
import dicechess.play.game.EngineOps
import dicechess.play.store.FinishedGamesStore.{Outcome, Query, Seats}
import doobie.implicits.*
import doobie.postgres.implicits.*
import munit.CatsEffectSuite
import org.testcontainers.utility.DockerImageName

import java.util.UUID

/** The finished-games listing (`GET /games/finished`, #343) against a real PostgreSQL: what the window holds, in which
  * order, and what each filter keeps. Rows are written straight into `game_results` so a test can place a game at an
  * exact distance from the database clock, which no terminal save can do.
  */
class FinishedGamesStoreSuite extends CatsEffectSuite with TestContainerForAll:

  override val containerDef: PostgreSQLContainer.Def =
    PostgreSQLContainer.Def(DockerImageName.parse("postgres:18-alpine"))

  private val alpha = "bot:team:house:alpha"
  private val beta  = "bot:team:house:beta"

  private def guest: String = s"guest:${UUID.randomUUID()}"

  private def withStore[A](action: PgGameStore => IO[A]): IO[A] =
    withContainers { pg =>
      PgGameStore.resource(PgGameStore.Config(pg.jdbcUrl, pg.username, pg.password)).use { db =>
        sql"TRUNCATE play.game_results, play.users CASCADE".update.run.void.transact(db.xa) *> action(db)
      }
    }

  /** One finished game, `secondsAgo` before the database's own clock. */
  private def insert(
      db: PgGameStore,
      white: String = alpha,
      black: String = beta,
      result: Option[Int] = Some(1),
      termination: String = "resign",
      timeControl: String = "Fischer(300,3)",
      secondsAgo: Long = 60,
      id: UUID = UUID.randomUUID(),
      turns: Option[Int] = Some(12)
  ): IO[UUID] =
    sql"""INSERT INTO play.game_results
            (game_id, white_external_id, black_external_id, result, termination, rated, time_control, server_seed,
             finished_at, turns)
          VALUES ($id, $white, $black, ${result.map(_.toShort)}, $termination, false, $timeControl, 'fixture',
                  now() - make_interval(secs => ${secondsAgo.toDouble}), $turns)""".update.run
      .transact(db.xa)
      .as(id)

  private def account(db: PgGameStore, nickname: String, active: Boolean = true): IO[String] =
    val id = UUID.randomUUID()
    sql"INSERT INTO play.users (id, nickname, is_active) VALUES ($id, $nickname, $active)".update.run
      .transact(db.xa)
      .as(s"user:$id")

  private def ids(db: PgGameStore, query: Query = Query()): IO[List[String]] =
    db.finishedGamesPage(query).map(_.rows.map(_.gameId.value))

  private val WeekSeconds = 7L * 24 * 60 * 60

  test("newest first, and games that ended at the same instant are ordered by game id, so pages never overlap"):
    withStore { db =>
      // One transaction, one `now()`: the three games share their `finished_at` exactly.
      val tied = List(
        "00000000-0000-0000-0000-00000000000a",
        "00000000-0000-0000-0000-00000000000c",
        "00000000-0000-0000-0000-00000000000b"
      ).map(UUID.fromString)
      val write = tied.traverse_ { id =>
        sql"""INSERT INTO play.game_results
                (game_id, white_external_id, black_external_id, result, termination, rated, time_control,
                 server_seed, finished_at)
              VALUES ($id, $alpha, $beta, 1::smallint, 'resign', false, 'Fischer(300,3)', 'fixture',
                      now() - interval '1 hour')""".update.run
      }
      for
        _      <- write.transact(db.xa)
        newest <- insert(db, secondsAgo = 10)
        oldest <- insert(db, secondsAgo = 7200)
        all    <- ids(db)
        first  <- db.finishedGamesPage(Query(limit = 2))
        second <- db.finishedGamesPage(Query(limit = 2, offset = 2))
        third  <- db.finishedGamesPage(Query(limit = 2, offset = 4))
        past   <- db.finishedGamesPage(Query(limit = 2, offset = 5))
        count  <- db.finishedGamesPage(Query(limit = 0))
      yield
        val expected = List(
          newest.toString,
          "00000000-0000-0000-0000-00000000000c",
          "00000000-0000-0000-0000-00000000000b",
          "00000000-0000-0000-0000-00000000000a",
          oldest.toString
        )
        assertEquals(all, expected)
        assertEquals(List(first, second, third).flatMap(_.rows.map(_.gameId.value)), expected)
        assertEquals(List(first, second, third, past).map(_.total), List(5L, 5L, 5L, 5L))
        assertEquals(past.rows, Nil, "an offset at the end answers an empty page")
        assertEquals((count.rows, count.total), (Nil, 5L), "limit 0 answers the total alone")
    }

  test("the window is seven days back from the database clock, and nothing older is listed or counted"):
    withStore { db =>
      for
        inside  <- insert(db, secondsAgo = WeekSeconds - 60)
        _       <- insert(db, secondsAgo = WeekSeconds + 60)
        page    <- db.finishedGamesPage(Query())
        counted <- db.finishedGamesPage(Query(limit = 0))
      yield
        assertEquals(page.rows.map(_.gameId.value), List(inside.toString))
        assertEquals((page.total, counted.total), (1L, 1L))
        assertEquals(FinishedGamesStore.WindowDays, 7)
    }

  test("an aborted game is never listed"):
    withStore { db =>
      for
        played <- insert(db)
        _      <- insert(db, result = None, termination = PgGameStore.AbortedTermination)
        page   <- db.finishedGamesPage(Query())
      yield
        assertEquals(PgGameStore.AbortedTermination, "aborted", "V16's index predicate spells this literal")
        assertEquals((page.rows.map(_.gameId.value), page.total), (List(played.toString), 1L))
    }

  test("players: a game with a human, and a game of two bots"):
    withStore { db =>
      for
        user     <- account(db, "Morphy")
        bots     <- insert(db, secondsAgo = 10)
        mixed    <- insert(db, white = user, secondsAgo = 20)
        guests   <- insert(db, white = guest, black = guest, secondsAgo = 30)
        everyone <- ids(db, Query(seats = Seats.All))
        humans   <- db.finishedGamesPage(Query(seats = Seats.WithHuman))
        botsOnly <- db.finishedGamesPage(Query(seats = Seats.BotsOnly))
      yield
        assertEquals(everyone, List(bots, mixed, guests).map(_.toString))
        assertEquals((humans.rows.map(_.gameId.value), humans.total), (List(mixed, guests).map(_.toString), 2L))
        assertEquals((botsOnly.rows.map(_.gameId.value), botsOnly.total), (List(bots.toString), 1L))
    }

  test("category: the speed the time control counts on, and a control that counts on none matches no category"):
    withStore { db =>
      for
        bullet <- insert(db, timeControl = "Fischer(60,0)", secondsAgo = 10)
        blitz  <- insert(db, timeControl = "Fischer(300,3)", secondsAgo = 20)
        rapid  <- insert(db, timeControl = "Fischer(600,10)", secondsAgo = 30)
        _      <- insert(db, timeControl = "Unlimited", secondsAgo = 40)
        found  <- RatingCategory.values.toList.traverse(c => ids(db, Query(category = Some(c))).map(c -> _))
        all    <- db.finishedGamesPage(Query())
      yield
        assertEquals(
          found.toMap,
          Map(
            RatingCategory.Bullet -> List(bullet.toString),
            RatingCategory.Blitz  -> List(blitz.toString),
            RatingCategory.Rapid  -> List(rapid.toString)
          )
        )
        assertEquals(all.total, 4L)
    }

  test("result: White won, Black won, drawn"):
    withStore { db =>
      for
        white <- insert(db, result = Some(1), secondsAgo = 10)
        black <- insert(db, result = Some(-1), secondsAgo = 20)
        draw  <- insert(db, result = Some(0), termination = "draw_agreement", secondsAgo = 30)
        found <- Outcome.values.toList.traverse(o => db.finishedGamesPage(Query(outcome = Some(o))).map(o -> _))
      yield assertEquals(
        found.map((outcome, page) => outcome -> (page.rows.map(r => (r.gameId.value, r.result)), page.total)).toMap,
        Map(
          Outcome.WhiteWon -> (List(white.toString -> 1), 1L),
          Outcome.BlackWon -> (List(black.toString -> -1), 1L),
          Outcome.Draw     -> (List(draw.toString -> 0), 1L)
        )
      )
    }

  test("q: either seat's public name, ignoring case — a bot's name or an active account's current nickname"):
    withStore { db =>
      for
        morphy   <- account(db, "Morphy")
        retired  <- account(db, "Morphine", active = false)
        byBot    <- insert(db, white = guest, black = alpha, secondsAgo = 10)
        byUser   <- insert(db, white = beta, black = morphy, secondsAgo = 20)
        _        <- insert(db, white = retired, black = guest, secondsAgo = 30)
        bot      <- db.finishedGamesPage(Query(search = Some("house alp")))
        user     <- db.finishedGamesPage(Query(search = Some("morph")))
        upper    <- ids(db, Query(search = Some("MORPHY")))
        team     <- ids(db, Query(search = Some("house")))
        nobody   <- db.finishedGamesPage(Query(search = Some("guest")))
        byId     <- db.finishedGamesPage(Query(search = Some(morphy.stripPrefix("user:"))))
        combined <- ids(db, Query(search = Some("house"), seats = Seats.WithHuman, outcome = Some(Outcome.WhiteWon)))
      yield
        assertEquals((bot.rows.map(_.gameId.value), bot.total), (List(byBot.toString), 1L))
        // The deactivated account's nickname resolves to nothing, so the search cannot find its game.
        assertEquals((user.rows.map(_.gameId.value), user.total), (List(byUser.toString), 1L))
        assertEquals(upper, List(byUser.toString))
        assertEquals(team, List(byBot, byUser).map(_.toString))
        assertEquals((nobody.rows, nobody.total), (Nil, 0L), "an anonymous seat has no name to find")
        assertEquals((byId.rows, byId.total), (Nil, 0L), "the search reads names, never ids")
        assertEquals(combined, List(byBot, byUser).map(_.toString))
        assertEquals(user.rows.map(r => (r.whiteNickname, r.blackNickname)), List((None, Some("Morphy"))))
    }

  test("q is data: %, _ and the backslash match themselves"):
    withStore { db =>
      for
        under   <- account(db, "a_b")
        other   <- account(db, "axb")
        percent <- account(db, "100%")
        slash   <- account(db, """back\slash""")
        g1      <- insert(db, white = under, secondsAgo = 10)
        _       <- insert(db, white = other, secondsAgo = 20)
        g3      <- insert(db, white = percent, secondsAgo = 30)
        g4      <- insert(db, white = slash, secondsAgo = 40)
        byUnder <- ids(db, Query(search = Some("a_b")))
        byPct   <- ids(db, Query(search = Some("%")))
        bySlash <- ids(db, Query(search = Some("""k\s""")))
        total   <- db.finishedGamesPage(Query(search = Some("_"))).map(_.total)
      yield
        assertEquals(byUnder, List(g1.toString))
        assertEquals(byPct, List(g3.toString))
        assertEquals(bySlash, List(g4.toString))
        assertEquals(total, 1L)
        assertEquals(PgGameStore.FinishedListing.escapeLike("""50%_\"""), """50\%\_\\""")
    }

  test("a stored id that only looks like an account's resolves to no name instead of failing the read"):
    withStore { db =>
      for
        odd    <- insert(db, white = "user:not-a-uuid", black = "bot:team:house", secondsAgo = 10)
        page   <- db.finishedGamesPage(Query())
        found  <- db.finishedGamesPage(Query(search = Some("house")))
        humans <- ids(db, Query(seats = Seats.WithHuman))
      yield
        assertEquals(
          page.rows.map(r => (r.gameId.value, r.whiteNickname, r.blackNickname)),
          List((odd.toString, None, None))
        )
        assertEquals((found.rows, found.total), (Nil, 0L), "an id that is not a registered bot's has no bot name")
        assertEquals(humans, List(odd.toString))
    }

  test("a row carries the rating and deviation each seat brought into the game, and its turn count"):
    withStore { db =>
      for
        rated  <- insert(db, secondsAgo = 10, turns = Some(31))
        casual <- insert(db, secondsAgo = 20, turns = None)
        _      <- sql"""UPDATE play.game_results
                        SET white_rating_before = 1612.5, white_rd_before = 64.0, white_rating_after = 1620.0,
                            black_rating_before = 1480.0, black_rd_before = 201.0, black_rating_after = 1470.0
                        WHERE game_id = $rated""".update.run.transact(db.xa)
        page <- db.finishedGamesPage(Query())
      yield
        val byId = page.rows.map(row => row.gameId.value -> row).toMap
        val r    = byId(rated.toString)
        assertEquals((r.whiteRatingBefore, r.whiteRdBefore), (Some(1612.5), Some(64.0)))
        assertEquals((r.blackRatingBefore, r.blackRdBefore), (Some(1480.0), Some(201.0)))
        assertEquals((r.turns, r.termination, r.timeControl), (Some(31), "resign", "Fischer(300,3)"))
        val c = byId(casual.toString)
        assertEquals(
          (c.whiteRatingBefore, c.whiteRdBefore, c.blackRatingBefore, c.blackRdBefore, c.turns),
          (None, None, None, None, None)
        )
    }

  test("the terminal save writes the turn count with the row, and a repeated save leaves the row as it was"):
    withStore { db =>
      val turn     = TurnRecord(1L, "w", List(1, 1, 4), List("e2e4"), "fen-after")
      val snapshot = GameSnapshot(
        version = 3L,
        dfen = EngineOps.InitialDfen,
        players =
          Map(Seat.White -> Principal.Guest(UUID.randomUUID().toString), Seat.Black -> Principal.Bot("house", "alpha")),
        seatTokens = Map(Seat.White -> "tok-w", Seat.Black -> "tok-b"),
        serverSeed = "ab12cd34",
        clientSeeds = Map.empty,
        started = true,
        ply = 2L,
        pending = false,
        status = GameStatus.Ended(GameOver(GameResult.Win(Side.Black), Termination.Resign)),
        timeControl = TimeControl.Fischer(300, 3),
        remainingMs = Map(Seat.White -> 295000L, Seat.Black -> 300000L),
        lastRoll = List(2, 3, 6),
        turns = Vector(turn, turn.copy(turnNumber = 2L, activeColor = "b"), turn.copy(turnNumber = 3L))
      )
      for
        id    <- GameId.random
        _     <- db.save(id, snapshot)
        first <- db.finishedGamesPage(Query())
        _     <- db.save(id, snapshot.copy(turns = snapshot.turns.take(1)))
        again <- db.finishedGamesPage(Query())
      yield
        assertEquals(first.rows.map(r => (r.gameId, r.turns, r.result)), List((id, Some(3), -1)))
        assertEquals(again.rows, first.rows, "game_results rows are written once")
    }

  test("a laboratory game never reaches the listing"):
    withContainers { pg =>
      // Laboratory storage refuses a database it shares with anything else, so it gets its own — as in production,
      // where its games are written to the `laboratory` schema and never to `play.game_results`.
      val database = s"laboratory_${UUID.randomUUID().toString.replace("-", "")}"
      val create   = IO.blocking {
        val connection = java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password)
        try connection.createStatement().execute(s"CREATE DATABASE $database")
        finally connection.close()
      }
      val url = pg.jdbcUrl.replace(s"/${pg.databaseName}", s"/$database")
      val lab = PgLaboratoryStore.resource(PgLaboratoryStore.Config(url, pg.username, pg.password))
      withStore { db =>
        create *> lab.use { laboratory =>
          val ended = LaboratoryFixtures
            .snapshot(Phase.Ended)
            .copy(status = GameStatus.Ended(GameOver(GameResult.Draw, Termination.Draw)))
          for
            id       <- GameId.random
            written  <- laboratory.commit(id, None, ended)
            rejected <- db.save(id, ended).attempt
            page     <- db.finishedGamesPage(Query())
          yield
            assert(written != LaboratoryWrite.Conflict)
            assert(rejected.isLeft, "the classic store refuses a laboratory snapshot")
            assertEquals((page.rows, page.total), (Nil, 0L))
        }
      }
    }
