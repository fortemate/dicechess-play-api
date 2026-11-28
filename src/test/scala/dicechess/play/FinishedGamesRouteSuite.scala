package dicechess.play

import cats.effect.IO
import com.dimafeng.testcontainers.PostgreSQLContainer
import com.dimafeng.testcontainers.munit.TestContainerForAll
import dicechess.play.core.*
import dicechess.play.game.EngineOps
import dicechess.play.server.{FinishedGames, GameRegistry, LiveGames}
import dicechess.play.store.{GameSnapshot, PgGameStore, TurnRecord}
import io.circe.Json
import munit.CatsEffectSuite
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.implicits.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.{HttpApp, Method, Request, Status, Uri}
import org.testcontainers.utility.DockerImageName

import java.util.UUID

/** `GET /games/finished` (#343) through `Main.playRoutesFor` — the composition `serve` mounts, not a route object a
  * test built for itself. What is pinned here is the wiring: the route is reached ahead of `GET /games/{id}`, it reads
  * the database when there is one, and it answers an empty page when there is none.
  */
class FinishedGamesRouteSuite extends CatsEffectSuite with TestContainerForAll:

  override val containerDef: PostgreSQLContainer.Def =
    PostgreSQLContainer.Def(DockerImageName.parse("postgres:18-alpine"))

  private def app(pgStore: Option[PgGameStore]): IO[HttpApp[IO]] =
    for
      registry <- GameRegistry.create()
      wsb      <- WebSocketBuilder2[IO]
    yield Main.playRoutesFor(registry, wsb, None, pgStore).orNotFound

  private def get(http: HttpApp[IO], uri: Uri) = http.run(Request[IO](Method.GET, uri))

  private def listing(http: HttpApp[IO], uri: Uri): IO[FinishedGames] =
    get(http, uri)
      .flatMap(_.bodyText.compile.string)
      .flatMap(body => IO.fromEither(io.circe.parser.decode[FinishedGames](body)))

  private def ended(white: Principal, black: Principal, result: GameResult, termination: Termination): GameSnapshot =
    val turn = TurnRecord(1L, "w", List(1, 1, 4), List("e2e4"), "fen-after")
    GameSnapshot(
      version = 3L,
      dfen = EngineOps.InitialDfen,
      players = Map(Seat.White -> white, Seat.Black -> black),
      seatTokens = Map(Seat.White -> "tok-w", Seat.Black -> "tok-b"),
      serverSeed = "ab12cd34",
      clientSeeds = Map.empty,
      started = true,
      ply = 2L,
      pending = false,
      status = GameStatus.Ended(GameOver(result, termination)),
      timeControl = TimeControl.Fischer(300, 3),
      remainingMs = Map(Seat.White -> 295000L, Seat.Black -> 300000L),
      lastRoll = List(2, 3, 6),
      turns = Vector(turn, turn.copy(turnNumber = 2L, activeColor = "b"))
    )

  test("without Postgres the route answers an empty page, and the routes around it answer as before"):
    for
      http     <- app(None)
      finished <- get(http, uri"/games/finished")
      page     <- finished.as[Json]
      bad      <- get(http, uri"/games/finished?result=win")
      // The play routes answer a refusal the way `GET /games` does: the message as a JSON string.
      message <- bad.as[String]
      live    <- get(http, uri"/games")
      listing <- live.as[LiveGames]
      unknown <- get(http, uri"/games/0198c0de-0000-7000-8000-00000000dead")
    yield
      assertEquals(finished.status, Status.Ok)
      assertEquals(page, Json.obj("games" -> Json.arr(), "total" -> Json.fromInt(0), "windowDays" -> Json.fromInt(7)))
      assertEquals((bad.status, message), (Status.BadRequest, "result: 'win' must be 'white', 'black', or 'draw'"))
      assertEquals((live.status, listing), (Status.Ok, LiveGames(Nil, 0)))
      assertEquals(unknown.status, Status.NotFound, "an id that is not `finished` is still a game lookup")

  test("with Postgres it lists the games the terminal save recorded, as public faces"):
    withContainers { pg =>
      PgGameStore.resource(PgGameStore.Config(pg.jdbcUrl, pg.username, pg.password)).use { db =>
        val guestId = UUID.randomUUID().toString
        for
          played  <- GameId.random
          aborted <- GameId.random
          _       <- db.save(
            played,
            ended(
              Principal.Guest(guestId),
              Principal.Bot("house", "alpha"),
              GameResult.Win(Side.Black),
              Termination.Resign
            )
          )
          _ <- db.save(
            aborted,
            ended(Principal.Bot("house", "alpha"), Principal.Bot("house", "beta"), GameResult.Draw, Termination.Aborted)
          )
          http     <- app(Some(db))
          response <- get(http, uri"/games/finished")
          body     <- response.bodyText.compile.string
          page     <- IO.fromEither(io.circe.parser.decode[FinishedGames](body))
          searched <- listing(http, uri"/games/finished?q=HOUSE%20al&players=human&result=black&category=blitz&limit=1")
          missed   <- listing(http, uri"/games/finished?players=bots")
        yield
          assertEquals(response.status, Status.Ok)
          assertEquals((page.total, page.windowDays), (1L, 7))
          val game = page.games.headOption.getOrElse(fail(s"the played game must be listed: $body"))
          assertEquals(game.gameId, played.value)
          assertEquals(
            game.players,
            Players(PublicPlayer.anonymousHuman, PublicPlayer(PlayerKind.Bot, Some("house alpha")))
          )
          assertEquals(
            (game.result, game.termination, game.timeControl, game.turns),
            ("black", "resign", Some(TimeControl.Fischer(300, 3)), Some(2))
          )
          for leak <- List(guestId, "guest:", "bot:") do assert(!body.contains(leak), s"'$leak' leaked: $body")
          assertEquals(searched.games.map(_.gameId), List(played.value))
          assertEquals((missed.games, missed.total), (Nil, 0L), "the aborted bot game is not a finished game")
      }
    }
