package dicechess.play.server

import cats.effect.{IO, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.*
import dicechess.play.core.*
import dicechess.play.wire.Codecs.given
import io.circe.Json
import io.circe.parser.decode
import io.circe.syntax.*
import org.http4s.Method.*
import org.http4s.{Status, Uri}
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.client.Client
import org.http4s.client.dsl.io.*
import org.http4s.client.websocket.{WSClientHighLevel, WSConnectionHighLevel, WSFrame, WSRequest}
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.implicits.*
import org.http4s.jdkhttpclient.{JdkHttpClient, JdkWSClient}

import scala.concurrent.duration.*

/** Games by link that wait for both seats (#334), over the real HTTP and WebSocket surface: the created response, the
  * live listing, cancelling with `Abort`, what is left of the links afterwards, and the open-invitation limit.
  */
class GamesByLinkRoutesSuite extends munit.CatsEffectSuite:
  // One guest creating for a friend: the SPA seats the same guest id on both sides.
  private val Creator = "33333333-3333-4333-8333-333333333333"
  private val Other   = "44444444-4444-4444-8444-444444444444"

  private def waitingRequest(creator: String = Creator): CreateGame =
    CreateGame(Some(creator), Some(creator), Some(TimeControl.Fischer(600, 10)), awaitJoins = Some(true))

  final private case class Stack(http: Client[IO], ws: WSClientHighLevel[IO], httpBase: Uri, wsBase: Uri)

  private def stack(invitations: GameRegistry.Invitations = GameRegistry.Invitations.Default): Resource[IO, Stack] =
    for
      registry <- Resource.eval(GameRegistry.create(invitations = invitations))
      server   <- EmberServerBuilder
        .default[IO]
        .withHost(host"127.0.0.1")
        .withPort(port"0")
        .withShutdownTimeout(1.second)
        .withHttpWebSocketApp(wsb => PlayRoutes(registry, wsb).orNotFound)
        .build
      http <- JdkHttpClient.simple[IO]
      ws   <- JdkWSClient.simple[IO]
      port = server.address.getPort
    yield Stack(
      http,
      ws,
      Uri.unsafeFromString(s"http://127.0.0.1:$port"),
      Uri.unsafeFromString(s"ws://127.0.0.1:$port")
    )

  private def tokenOf(created: CreatedGame, seat: Seat): String =
    created.tokens.find(_.seat == seat).map(_.token).getOrElse(sys.error(s"no join token for $seat"))

  private def seatUri(s: Stack, created: CreatedGame, seat: Seat): Uri =
    s.wsBase / "games" / created.gameId / "ws" +? ("token" -> tokenOf(created, seat))

  private def events(conn: WSConnectionHighLevel[IO]): fs2.Stream[IO, GameEvent] =
    conn.receiveStream
      .collect { case WSFrame.Text(txt, _) => txt }
      .map(txt => decode[GameEvent](txt).toOption)
      .unNone

  /** Cancel over the socket, then read until the game is over. `Abort` goes out only once the board has its first
    * snapshot: sent earlier, the room can end the game before this socket subscribes, and the socket then sees the end
    * only as a terminal snapshot — which is why both forms count as the outcome.
    */
  private def cancel(conn: WSConnectionHighLevel[IO]): IO[GameOver] =
    events(conn)
      .evalTap {
        case GameEvent.Snapshot(_, state, _) if state.status == GameStatus.Active =>
          conn.send(WSFrame.Text((GameCommand.Abort: GameCommand).asJson.noSpaces))
        case _ => IO.unit
      }
      .collectFirst(Function.unlift(terminalOf))
      .compile
      .lastOrError
      .timeoutTo(10.seconds, IO.raiseError(RuntimeException("the game did not end after Abort")))

  private def terminalOf(event: GameEvent): Option[GameOver] = event match
    case GameEvent.GameEnded(_, over, _, _) => Some(over)
    case GameEvent.Snapshot(_, state, _)    =>
      state.status match
        case GameStatus.Ended(over) => Some(over)
        case GameStatus.Active      => None
    case _ => None

  private def listed(s: Stack, gameId: String): IO[Boolean] =
    s.http.expect[LiveGames](s.httpBase / "games").map(_.games.exists(_.gameId == gameId))

  test("POST /games with awaitJoins answers with the startup object; without it the game starts at once"):
    stack().use: s =>
      for
        waiting <- s.http.expect[CreatedGame](POST(waitingRequest(), s.httpBase / "games"))
        wState  <- s.http.expect[PublicGameState](s.httpBase / "games" / waiting.gameId)
        started <- s.http.expect[CreatedGame](POST(CreateGame(Some(Other), Some(Other)), s.httpBase / "games"))
        sState  <- s.http.expect[PublicGameState](s.httpBase / "games" / started.gameId)
        startup = waiting.startup.getOrElse(fail("a waiting game must report its startup"))
      yield
        assertEquals(startup.phase, PublicRematchStartupPhase.AwaitingJoins)
        assertEquals(startup.onDeadline, JoinDeadlinePolicy.Abort)
        assert(startup.cancellable)
        assert(startup.joinDeadlineAt.isDefined)
        assertEquals(wState.startup, waiting.startup)
        assertEquals(wState.rematchStartup, None)
        assert(!wState.dicePending)
        assertEquals(started.startup, None)
        assertEquals(sState.startup, None)
        assert(!started.asJson.noSpaces.contains("startup"))

  test("friend variant rules are stable from creation through GET and WebSocket snapshots"):
    stack().use: s =>
      val games   = s.httpBase / "games"
      val presets =
        List("dice-chess" -> false, "dice-chess-960" -> true, "opening-pawn" -> false, "opening-pawn-960" -> true)
      presets.traverse_ { (preset, is960) =>
        for
          created <- s.http.expect[CreatedGame](POST(waitingRequest().copy(variantId = Some(preset)), games))
          state   <- s.http.expect[PublicGameState](games / created.gameId)
          rules = created.gameRules.getOrElse(fail(s"missing rules for $preset"))
          _     = assertEquals(rules.presetId, preset)
          _     = assertEquals(rules.scharnaglNumber.isDefined, is960)
          _     = assert(rules.scharnaglNumber.forall(number => number >= 0 && number < 960))
          _     = assertEquals(state.gameRules, Some(rules))
          _     = assertEquals(state.dfen, rules.initialDfen)
          _ <- s.ws
            .connectHighLevel(WSRequest(seatUri(s, created, Seat.White)))
            .use { socket =>
              events(socket)
                .collectFirst { case GameEvent.Snapshot(_, snapshot, _) => snapshot }
                .compile
                .lastOrError
                .timeout(10.seconds)
                .map(snapshot => assertEquals(snapshot.gameRules, Some(rules)))
            }
            .whenA(preset == "opening-pawn-960")
        yield ()
      }

  test("POST /games rejects unknown, null and incompatible variant requests"):
    stack().use: s =>
      val body  = waitingRequest().copy(variantId = Some("opening-pawn")).asJson
      val games = s.httpBase / "games"
      List(
        body.mapObject(_.add("variantId", Json.fromString("unknown"))),
        body.mapObject(_.add("variantId", Json.Null)),
        body.mapObject(_.add("labProtocolVersion", Json.fromInt(1))),
        body.mapObject(_.add("rated", Json.True))
      ).traverse_(candidate =>
        s.http.status(POST(candidate, games)).map(status => assertEquals(status, Status.BadRequest))
      )

  test("a waiting game stays off GET /games and appears once both seats have connected"):
    stack().use: s =>
      for
        created <- s.http.expect[CreatedGame](POST(waitingRequest(), s.httpBase / "games"))
        before  <- listed(s, created.gameId)
        after   <- s.ws.connectHighLevel(WSRequest(seatUri(s, created, Seat.White))).use { _ =>
          s.ws.connectHighLevel(WSRequest(seatUri(s, created, Seat.Black))).use { black =>
            events(black)
              .collectFirst { case GameEvent.DiceRolled(_, _, _, _, _, _) => () }
              .compile
              .lastOrError
              .timeoutTo(10.seconds, IO.raiseError(RuntimeException("the game never started"))) *>
              listed(s, created.gameId)
          }
        }
      yield
        assert(!before, "a game waiting for a friend is not a live game")
        assert(after, "a started game is listed")

  test("the creator cancels over the socket: the game ends Aborted and neither link opens it again"):
    stack().use: s =>
      for
        created <- s.http.expect[CreatedGame](POST(waitingRequest(), s.httpBase / "games"))
        ended   <- s.ws.connectHighLevel(WSRequest(seatUri(s, created, Seat.White))).use(cancel)
        gone    <- s.http
          .status(GET(s.httpBase / "games" / created.gameId))
          .iterateUntil(_ == Status.NotFound)
          .timeoutTo(10.seconds, IO.raiseError(RuntimeException("the cancelled game was never evicted")))
        friend <- s.ws.connectHighLevel(WSRequest(seatUri(s, created, Seat.Black))).use(_ => IO.unit).attempt
      yield
        assertEquals(ended, GameOver(GameResult.Draw, Termination.Aborted))
        assertEquals(gone, Status.NotFound)
        assert(friend.isLeft, "the friend's link must no longer open a socket")

  test("the open-invitation limit answers 429, per creator, and leaves other games alone"):
    stack(GameRegistry.Invitations(maxOpen = 2)).use: s =>
      for
        first  <- s.http.status(POST(waitingRequest(), s.httpBase / "games"))
        second <- s.http.status(POST(waitingRequest(), s.httpBase / "games"))
        third  <- s.http.status(POST(waitingRequest(), s.httpBase / "games"))
        plain  <- s.http.status(POST(CreateGame(Some(Creator), Some(Creator)), s.httpBase / "games"))
        other  <- s.http.status(POST(waitingRequest(Other), s.httpBase / "games"))
      yield
        assertEquals(List(first, second), List(Status.Created, Status.Created))
        assertEquals(third, Status.TooManyRequests)
        assertEquals(plain, Status.Created)
        assertEquals(other, Status.Created)

  test("the limit frees a slot when a waiting game is cancelled"):
    stack(GameRegistry.Invitations(maxOpen = 1)).use: s =>
      for
        created <- s.http.expect[CreatedGame](POST(waitingRequest(), s.httpBase / "games"))
        refused <- s.http.status(POST(waitingRequest(), s.httpBase / "games"))
        _       <- s.ws.connectHighLevel(WSRequest(seatUri(s, created, Seat.White))).use(cancel)
        again   <- s.http
          .status(POST(waitingRequest(), s.httpBase / "games"))
          .iterateUntil(_ == Status.Created)
          .timeoutTo(10.seconds, IO.raiseError(RuntimeException("the slot was never freed")))
      yield
        assertEquals(refused, Status.TooManyRequests)
        assertEquals(again, Status.Created)

  test("the settings default to 10 minutes and 5, and refuse anything out of range"):
    import GameRegistry.Invitations
    val defaults = Invitations.fromEnv(Map.empty)
    assertEquals(defaults.map(_.joinWindow), Right(10.minutes))
    assertEquals(defaults.map(_.maxOpen), Right(5))
    val tuned = Invitations.fromEnv(Map(Invitations.JoinWindowVar -> "300", Invitations.MaxOpenVar -> "2"))
    assertEquals(tuned.map(i => (i.joinWindow, i.maxOpen)), Right((5.minutes, 2)))
    List("59", "86401", "ten", "").foreach(raw =>
      assert(Invitations.fromEnv(Map(Invitations.JoinWindowVar -> raw)).isLeft, raw)
    )
    List("0", "6", "-1", "x").foreach(raw =>
      assert(Invitations.fromEnv(Map(Invitations.MaxOpenVar -> raw)).isLeft, raw)
    )
