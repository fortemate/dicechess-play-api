package dicechess.play.server

import dicechess.play.core.*
import dicechess.play.game.EngineOps
import dicechess.play.wire.Codecs.given
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import munit.FunSuite
import java.nio.file.{Files, Path}
import java.time.Instant

/** The version-1 wire contract of the join gate (#334): `contracts/startup-v1.json` against the production codecs. The
  * play client's tests read the same fixtures, so a change here is a change to that contract.
  */
class StartupWireSuite extends FunSuite:
  private val createdAt = Instant.parse("2026-11-28T12:00:00Z")
  private val gameId    = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
  private val tokens    = List(
    SeatToken(Seat.White, "example-white-capability"),
    SeatToken(Seat.Black, "example-black-capability")
  )

  private val invitationAwaiting = PublicStartup(
    PublicRematchStartupPhase.AwaitingJoins,
    JoinDeadlinePolicy.Abort,
    cancellable = true,
    Some(createdAt.plusSeconds(600))
  )
  private val invitationActive =
    PublicStartup(PublicRematchStartupPhase.Active, JoinDeadlinePolicy.Abort, cancellable = false)
  private val invitationAborted =
    PublicStartup(PublicRematchStartupPhase.Aborted, JoinDeadlinePolicy.Abort, cancellable = false)
  private val rematchAwaiting = PublicStartup(
    PublicRematchStartupPhase.AwaitingJoins,
    JoinDeadlinePolicy.ForfeitAbsent,
    cancellable = false,
    Some(createdAt.plusSeconds(15))
  )
  private val rematchActive =
    PublicStartup(PublicRematchStartupPhase.Active, JoinDeadlinePolicy.ForfeitAbsent, cancellable = false)

  private val startups = List(
    "invitationAwaiting" -> invitationAwaiting,
    "invitationActive"   -> invitationActive,
    "invitationAborted"  -> invitationAborted,
    "rematchAwaiting"    -> rematchAwaiting,
    "rematchActive"      -> rematchActive
  )

  private lazy val fixtures: Json        = parse(Files.readString(Path.of("contracts/startup-v1.json"))).toOption.get
  private def fixture(key: String): Json = fixtures.hcursor.downField(key).as[Json].toOption.get

  private val ordinaryState = PublicGameState(
    0L,
    EngineOps.InitialDfen,
    Seat.White,
    false,
    GameStatus.Active,
    TimeControl.Fischer(600, 10),
    Some(Clocks(600000L, 600000L)),
    "example-commit",
    None,
    None
  )

  test("versioned fixtures match the production encoders"):
    val actual = startups.map((key, startup) => key -> startup.asJson) ++ List(
      "createdWaiting" -> CreatedGame(gameId, "example-commit", tokens, startup = Some(invitationAwaiting)).asJson,
      "createdStarted" -> CreatedGame(gameId, "example-commit", tokens).asJson,
      "abortCommand"   -> (GameCommand.Abort: GameCommand).asJson
    )
    actual.foreach((key, json) => assertEquals(json, fixture(key), key))

  test("the fixtures decode back to the values they were encoded from"):
    startups.foreach((key, startup) => assertEquals(fixture(key).as[PublicStartup], Right(startup), key))
    assertEquals(fixture("abortCommand").as[GameCommand], Right(GameCommand.Abort))
    assertEquals(fixture("createdWaiting").as[CreatedGame].map(_.startup), Right(Some(invitationAwaiting)))
    assertEquals(fixture("createdStarted").as[CreatedGame].map(_.startup), Right(None))

  test("the create request asks for the gate, and a request without the flag asks for nothing"):
    val request = fixture("createRequest").as[CreateGame]
    assertEquals(request.map(_.awaitJoins), Right(Some(true)))
    assertEquals(request.map(_.timeControl), Right(Some(TimeControl.Fischer(600, 10))))
    val plain = fixture("createRequest").mapObject(_.remove("awaitJoins")).as[CreateGame]
    assertEquals(plain.map(_.awaitJoins), Right(None))
    assert(!CreateGame(white = Some(gameId)).asJson.asObject.exists(_.contains("awaitJoins")))

  test("an ordinary game keeps its exact state shape, and a waiting game carries the startup object"):
    assert(!ordinaryState.asJson.asObject.exists(_.contains("startup")))
    val waiting = ordinaryState.copy(startup = Some(invitationAwaiting)).asJson
    assertEquals(waiting.hcursor.downField("startup").as[Json], Right(fixture("invitationAwaiting")))
    assertEquals(waiting.as[PublicGameState].map(_.startup), Right(Some(invitationAwaiting)))
    assertEquals(ordinaryState.asJson.as[PublicGameState].map(_.startup), Right(None))

  test("the startup object names no seat and no connection"):
    startups.foreach { (key, startup) =>
      val keys = startup.asJson.asObject.get.keys.toSet
      assert(keys.subsetOf(Set("phase", "joinDeadlineAt", "onDeadline", "cancellable")), key)
    }

  test("the deadline policies have stable wire names and unknown ones are rejected"):
    assertEquals(JoinDeadlinePolicy.values.toList.map(_.wireName), List("abort", "forfeit_absent"))
    val unknown = fixture("invitationActive").mapObject(_.add("onDeadline", "sudden_death".asJson))
    assert(unknown.as[PublicStartup].isLeft)
