package dicechess.play.server

import dicechess.play.core.{GameId, PlayerKind, PublicPlayer, RatingCategory, TimeControl}
import dicechess.play.rating.Glicko2
import dicechess.play.store.{FinishedGameRow, FinishedGamesStore}
import dicechess.play.store.FinishedGamesStore.{Outcome, Query, Seats}
import io.circe.syntax.*

import java.time.Instant

/** The request and the row of `GET /games/finished` (#343), without a server or a database. */
class FinishedGamesListingSuite extends munit.FunSuite:

  private val user  = "user:3f2c1d7e-8a4b-4c6d-9e0f-1a2b3c4d5e6f"
  private val guest = "guest:7d9e0f1a-2b3c-4d5e-8f60-718293a4b5c6"
  private val bot   = "bot:team:house:alpha"

  private def row(
      white: String = user,
      black: String = bot,
      whiteNickname: Option[String] = Some("Morphy"),
      result: Int = 1,
      whiteRating: Option[Double] = None,
      whiteRd: Option[Double] = None,
      blackRating: Option[Double] = None,
      blackRd: Option[Double] = None,
      timeControl: String = "Fischer(300,3)",
      turns: Option[Int] = Some(24)
  ): FinishedGameRow =
    FinishedGameRow(
      GameId("0198c0de-0000-7000-8000-000000000001"),
      white,
      black,
      whiteNickname,
      None,
      result,
      "resign",
      timeControl,
      turns,
      Instant.parse("2026-11-27T10:15:30Z"),
      whiteRating,
      whiteRd,
      blackRating,
      blackRd
    )

  private def parsed(params: (String, String)*): Query =
    FinishedGamesListing.parse(params.toMap).fold(error => fail(s"unexpected 400: $error"), identity)

  test("a request without parameters is the first page of everything"):
    assertEquals(parsed(), Query(Seats.All, None, None, None, limit = LiveGamesListing.MaxPageSize, offset = 0))
    assertEquals(parsed("order" -> "rating", "cache" -> "1"), parsed(), "parameters it does not know are ignored")

  test("every parameter reaches the query"):
    assertEquals(
      parsed(
        "players"  -> "human",
        "category" -> "blitz",
        "q"        -> "  MoR ",
        "result"   -> "black",
        "limit"    -> "10",
        "offset"   -> "30"
      ),
      Query(Seats.WithHuman, Some(RatingCategory.Blitz), Some("mor"), Some(Outcome.BlackWon), 10, 30)
    )
    assertEquals(parsed("players" -> "bots", "result" -> "white").seats, Seats.BotsOnly)
    assertEquals(parsed("result" -> "white").outcome, Some(Outcome.WhiteWon))
    assertEquals(parsed("result" -> "draw").outcome, Some(Outcome.Draw))
    assertEquals(parsed("q" -> "   ").search, None)

  test("an unknown value is a 400 with the live listing's own text"):
    assertEquals(
      FinishedGamesListing.parse(Map("result" -> "win")),
      Left("result: 'win' must be 'white', 'black', or 'draw'")
    )
    for params <- List("players" -> "humans", "category" -> "classical", "limit" -> "51", "offset" -> "-1") do
      val live = LiveGamesListing.parse(Map(params))
      assert(live.isLeft, params)
      assertEquals(FinishedGamesListing.parse(Map(params)).left.toOption, live.left.toOption)

  test("both seats are public faces: a nickname, a bot's name, and nothing for a guest"):
    val game = FinishedGamesListing.game(row(black = bot))
    assertEquals(game.players.white, PublicPlayer(PlayerKind.Human, Some("Morphy")))
    assertEquals(game.players.black, PublicPlayer(PlayerKind.Bot, Some("house alpha")))
    val anonymous = FinishedGamesListing.game(row(white = guest, whiteNickname = None, black = user))
    assertEquals(anonymous.players.white, PublicPlayer.anonymousHuman)
    assertEquals(anonymous.players.black, PublicPlayer.anonymousHuman, "an account that no longer resolves")

  test("a rating is the one before the game, shown only when its deviation then passed the leaderboard's threshold"):
    val threshold = Glicko2.ProvisionalDeviationThreshold
    val settled   = FinishedGamesListing.game(
      row(whiteRating = Some(1612.5), whiteRd = Some(threshold), blackRating = Some(1480.0), blackRd = Some(60.0))
    )
    assertEquals(settled.players.white.rating, Some(1612.5))
    assertEquals(settled.players.black.rating, Some(1480.0))
    val provisional = FinishedGamesListing.game(
      row(
        whiteRating = Some(1612.5),
        whiteRd = Some(threshold + 0.001),
        blackRating = Some(1480.0),
        blackRd = Some(60.0)
      )
    )
    assertEquals(provisional.players.white.rating, None)
    assertEquals(provisional.players.black.rating, Some(1480.0))

  test("no rating for a casual game, an unapplied rated game, or a rating recorded without its deviation"):
    val bare = FinishedGamesListing.game(row())
    assertEquals((bare.players.white.rating, bare.players.black.rating), (None, None))
    val training = FinishedGamesListing.game(row(whiteRating = Some(1500.0), blackRating = Some(1700.0)))
    assertEquals((training.players.white.rating, training.players.black.rating), (None, None))

  test("an anonymous seat never carries a rating, whatever the row holds"):
    val game = FinishedGamesListing.game(
      row(white = guest, whiteNickname = None, whiteRating = Some(1500.0), whiteRd = Some(50.0))
    )
    assertEquals(game.players.white, PublicPlayer.anonymousHuman)

  test("result, time control and turns"):
    assertEquals(
      List(1, -1, 0).map(r => FinishedGamesListing.game(row(result = r)).result),
      List("white", "black", "draw")
    )
    assertEquals(FinishedGamesListing.game(row()).timeControl, Some(TimeControl.Fischer(300, 3)))
    assertEquals(FinishedGamesListing.game(row(timeControl = "Hourglass(5)")).timeControl, None)
    assertEquals(FinishedGamesListing.game(row(turns = None)).turns, None)

  test("the page reports the window and never an external id"):
    val page = FinishedGamesListing.page(
      FinishedGamesStore.Page(List(row(), row(white = guest, whiteNickname = None, black = user)), total = 9L)
    )
    assertEquals((page.total, page.windowDays, page.games.size), (9L, 7, 2))
    val json = page.asJson.noSpaces
    for leak <- List("user:", "guest:", "bot:", user.stripPrefix("user:"), guest.stripPrefix("guest:")) do
      assert(!json.contains(leak), s"'$leak' must not reach the response: $json")
    assertEquals(
      page.asJson.hcursor.downField("games").downArray.focus.map(_.asObject.toList.flatMap(_.keys).sorted),
      Some(List("finishedAt", "gameId", "players", "result", "termination", "timeControl", "turns"))
    )
