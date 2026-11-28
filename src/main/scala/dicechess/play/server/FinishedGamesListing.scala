package dicechess.play.server

import dicechess.play.core.{Players, PublicPlayer, TimeControl}
import dicechess.play.rating.Glicko2
import dicechess.play.store.{FinishedGameRow, FinishedGamesStore}
import dicechess.play.wire.Codecs.given
import io.circe.Codec

import java.time.Instant

/** One recently finished game in the public listing (`GET /games/finished`, #343): who played, how it ended and when.
  * Shaped like [[LiveGame]] where the two overlap (`gameId`, `players`, `timeControl`), so a client renders both
  * listings with one row model. It carries nothing that describes a game in progress, and no position: the replay (`GET
  * /games/{id}/history`) is where a finished game is looked at.
  *
  * `timeControl` is `None` only for a stored control this server cannot read back, and `turns` only for a game recorded
  * before turns were counted whose archive could not answer.
  */
final case class FinishedGame(
    gameId: String,
    players: Players,
    result: String, // "white" | "black" | "draw"
    termination: String,
    timeControl: Option[TimeControl],
    turns: Option[Int],
    finishedAt: Instant
) derives Codec.AsObject

/** One page of the listing, `total` — the games of the window the request's filters keep — and the window's length. */
final case class FinishedGames(games: List[FinishedGame], total: Long, windowDays: Int) derives Codec.AsObject

/** The request and the row of the finished-games listing. Pure, like [[LiveGamesListing]], whose parameter parsing it
  * reuses: `players`, `category`, `q`, `limit` and `offset` mean the same in both listings and fail with the same text.
  * What differs is where the work happens — this listing is filtered, ordered and paged by the database.
  */
object FinishedGamesListing:

  /** Query parameters → the store's query. An unknown value is a 400, as in the live listing; unknown parameters are
    * ignored. There is no `order`: the listing is always newest first.
    */
  def parse(params: Map[String, String]): Either[String, FinishedGamesStore.Query] =
    for
      participants <- LiveGamesListing.participantsParam(params)
      category     <- LiveGamesListing.categoryParam(params)
      outcome      <- params.get("result") match
        case None          => Right(None)
        case Some("white") => Right(Some(FinishedGamesStore.Outcome.WhiteWon))
        case Some("black") => Right(Some(FinishedGamesStore.Outcome.BlackWon))
        case Some("draw")  => Right(Some(FinishedGamesStore.Outcome.Draw))
        case Some(other)   => Left(s"result: '$other' must be 'white', 'black', or 'draw'")
      limit  <- LiveGamesListing.limitParam(params)
      offset <- LiveGamesListing.offsetParam(params)
    yield FinishedGamesStore.Query(
      seats = participants match
        case LiveGamesListing.Participants.All   => FinishedGamesStore.Seats.All
        case LiveGamesListing.Participants.Human => FinishedGamesStore.Seats.WithHuman
        case LiveGamesListing.Participants.Bots  => FinishedGamesStore.Seats.BotsOnly
      ,
      category = category,
      search = LiveGamesListing.searchParam(params),
      outcome = outcome,
      limit = limit,
      offset = offset
    )

  /** A stored row as the public sees it. Both seats go through `PublicPlayer.ofExternalId`, so no external id can reach
    * the response and a guest stays anonymous whatever the row holds.
    *
    * A seat's `rating` is the one it carried INTO the game, and only when its deviation at that moment passes the
    * leaderboard's own visibility threshold — the rule that hides a provisional rating everywhere else. A row with no
    * recorded deviation (a casual game, one the rating batch has not applied, a training game) shows no rating.
    */
  def game(row: FinishedGameRow): FinishedGame =
    val nicknames = List(row.whiteExternalId -> row.whiteNickname, row.blackExternalId -> row.blackNickname).collect {
      case (id, Some(nickname)) => id -> nickname
    }.toMap
    def face(externalId: String, rating: Option[Double], deviation: Option[Double]): PublicPlayer =
      val settled = rating.filter(_ => deviation.exists(_ <= Glicko2.ProvisionalDeviationThreshold))
      PublicPlayer.ofExternalId(externalId, nicknames, settled.map(externalId -> _).toMap)
    FinishedGame(
      gameId = row.gameId.value,
      players = Players(
        white = face(row.whiteExternalId, row.whiteRatingBefore, row.whiteRdBefore),
        black = face(row.blackExternalId, row.blackRatingBefore, row.blackRdBefore)
      ),
      result = if row.result > 0 then "white" else if row.result < 0 then "black" else "draw",
      termination = row.termination,
      timeControl = TimeControl.parse(row.timeControl),
      turns = row.turns,
      finishedAt = row.finishedAt
    )

  def page(found: FinishedGamesStore.Page): FinishedGames =
    FinishedGames(found.rows.map(game), found.total, FinishedGamesStore.WindowDays)
