package dicechess.play.server

import cats.effect.IO
import cats.syntax.all.*
import dicechess.play.core.{Principal, PublicPlayer, RatingCategory, Seat}
import dicechess.play.rating.{Glicko, Glicko2, RatingSnapshot, RatingSnapshotSummary}
import dicechess.play.store.{
  BotStore,
  GameResultRow,
  GameResultsStore,
  LeaderboardEntry,
  LeaderboardStore,
  PlayerLeaderboardEntry,
  RatedIdentity,
  RatingStore,
  ResultTally,
  UserAccount,
  UserStore
}
import dicechess.play.wire.Codecs.given
import io.circe.Codec
import io.circe.generic.semiauto.deriveCodec
import org.http4s.{CacheDirective, HttpRoutes, Response}
import org.http4s.headers.`Cache-Control`
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.dsl.io.*

import java.time.Instant

/** One public leaderboard row: rank is 1-based within this response. W-D-L counts rated, decided games only — the
  * ladder record, not lifetime activity.
  */
final case class LeaderRow(
    rank: Int,
    // "bot" | "player" (#249). Bots and accounts share ONE Glicko scale, so a merged board is honest — but the default
    // response stays bots-only and byte-compatible apart from this added field, so the SPA is not broken by the change.
    kind: String,
    // Absent for an account: a person has no team, only the nickname carried in `name`.
    team: Option[String],
    name: String,
    rating: Double,
    rd: Double,
    onLadder: Boolean,
    games: Int,
    wins: Int,
    draws: Int,
    losses: Int,
    domain: Option[String] = None,
    algorithm: Option[String] = None,
    epoch: Option[Int] = None,
    orderingValue: Option[Double] = None,
    orderingRule: Option[String] = None,
    ciLow: Option[Double] = None,
    ciHigh: Option[Double] = None
)

object LeaderRow:
  private val omitIfNull =
    Set("domain", "algorithm", "epoch", "orderingValue", "orderingRule", "ciLow", "ciHigh")

  given Codec[LeaderRow] =
    val base = deriveCodec[LeaderRow]
    Codec.from(
      base,
      base.mapJson { json =>
        json.asObject.fold(json) { obj =>
          io.circe.Json.fromJsonObject(obj.filter { case (k, v) =>
            !(v.isNull && omitIfNull.contains(k))
          })
        }
      }
    )

/** The public board. Provisional entrants (RD above the convergence threshold) are absent by policy (#119) — the same
  * rule for accounts as for bots.
  *
  * `category` (#280) echoes which scale these rows are on, including when the request named none: a client that renders
  * tabs must be able to tell what it is displaying without re-deriving the server's default.
  */
final case class Leaderboard(
    category: String,
    leaders: List[LeaderRow],
    epoch: Option[Int] = None,
    anchorSetVersion: Option[String] = None,
    cutoff: Option[Instant] = None,
    computedAt: Option[Instant] = None
)

object Leaderboard:
  given Codec[Leaderboard] =
    val base = deriveCodec[Leaderboard]
    Codec.from(base, base.mapJson(_.dropNullValues))

/** One recent game from the profiled bot's point of view. `opponent` is a public face — bots by team-qualified name,
  * humans anonymous — NEVER a raw external id: a guest's stable uuid would let anyone correlate an anonymous player
  * across games, which the rest of the public wire deliberately prevents (see `PublicPlayer`).
  */
final case class RecentGame(
    gameId: String,
    seat: Seat,
    opponent: PublicPlayer,
    result: String, // "win" | "draw" | "loss" | "unknown", from the profiled bot's POV
    rated: Boolean,
    termination: String,
    finishedAt: Instant
) derives Codec.AsObject

/** One participant's standing on ONE scale (#280): the rating, its deviation, whether it has converged, and the rated
  * W-D-L that produced it — all four scoped to the same category, because a rating from one speed beside a record from
  * every speed is two questions answered as one.
  *
  * A profile carries one of these per category it has ACTUALLY been rated in. A speed the participant has never played
  * is absent rather than present at 1500 ± 350: the tables are sparse (V21) precisely so that absence can mean "not
  * measured" instead of "measured as average".
  *
  * `rank` (#333) is the participant's 1-based row on this category's public board — the same number `GET /leaderboard`
  * reports for it, on the board of its own population (`kind=bots` for a bot, `kind=players` for an account). It is
  * absent, never `null`, whenever the participant has no row there: still provisional, deactivated, or beyond the
  * board's size guard. It is also absent wherever this type is served without a board read (`/auth/me`).
  */
final case class CategoryRating(
    category: String,
    rating: Double,
    rd: Double,
    provisional: Boolean,
    games: Int,
    wins: Int,
    draws: Int,
    losses: Int,
    rank: Option[Int] = None
)

object CategoryRating:
  given Codec.AsObject[CategoryRating] =
    val base = deriveCodec[CategoryRating]
    // Absent rather than `null`: the field is optional on the wire, and a response without a board row must stay
    // byte-identical to what it was before the field existed.
    Codec.AsObject.from(base, base.mapJsonObject(_.filter((key, value) => !(key == "rank" && value.isNull))))

/** A bot's public profile: the rating summary, its recent games, and its aggregate record against every opponent it has
  * played (#182) — one row per other bot (head-to-head) plus one collapsed row for every human/guest opponent combined
  * ("record vs humans"). Unlike `games`/`wins`/`draws`/`losses` above (rated, decided games only — the ladder record),
  * `opponents` counts every game, rated or casual: a guest game is always casual (`GameRegistry.isRated`), so a
  * rated-only tally would always read zero against humans. Unlike the board, a provisional bot IS visible here
  * (flagged) — hiding it entirely would make `POST /bot/ladder/join` feel like a black hole for a fresh bot's owner
  * checking on their entrant.
  *
  * `totalGames` (#279) is the same rated-vs-all split spelled out as a number rather than left implicit: with rated
  * play now player-chosen rather than curated, a bot's own casual record against humans can be non-trivial, and `games`
  * alone would then read as "0 games" beside a non-empty `recent` list.
  *
  * '''`ratings` vs the scalars (#280).''' `ratings` is the real answer now: one entry per category this bot has been
  * rated in. The scalar `rating`/`rd`/`provisional`/`games`/`wins`/`draws`/`losses` stay, and now describe
  * [[RatingCategory.Default]] rather than a single all-speeds scale. Keeping the names and re-pointing them is
  * deliberate on both counts: the SPA renders them today and would show `undefined` the moment they vanished, and
  * pointing them at the retired scale instead would leave the wire's most-read field on the one number the follow-up
  * migration deletes. For every participant that exists today the two readings are the same number anyway — the
  * per-category scales were seeded from the shared one and essentially all traffic is Blitz.
  */
final case class BotProfile(
    team: String,
    name: String,
    rating: Double,
    rd: Double,
    provisional: Boolean,
    onLadder: Boolean,
    games: Int,
    wins: Int,
    draws: Int,
    losses: Int,
    totalGames: Int,
    ratings: List[CategoryRating],
    opponents: List[PlayerOpponent],
    recent: List[RecentGame]
) derives Codec.AsObject

final case class TrainingCategoryRating(
    category: String,
    rating: Double,
    rd: Double,
    provisional: Boolean,
    ciLow: Double,
    ciHigh: Double,
    intervalCalculation: String = "rating ± 1.96 · rd (95% confidence interval)",
    domain: String = "training",
    algorithm: String = "glicko2",
    algorithmVersion: String = "v1",
    epoch: Int = 1,
    cutoff: Option[Instant] = None,
    computedAt: Option[Instant] = None,
    games: Int,
    wins: Int,
    draws: Int,
    losses: Int
) derives Codec.AsObject

/** An account's PUBLIC profile (#249) — deliberately the same shape as [[BotProfile]] so the SPA renders both with one
  * component, minus what only a bot has (`team`, `onLadder`).
  *
  * What is absent is the point: no email, no account uuid, and no trace of which guest identities this player claimed.
  * `/me/games` merges that history for its owner; folding it in HERE would retroactively deanonymise every anonymous
  * game those ids ever played, which is exactly the promise #236 made. So the record below counts `user:` games only. A
  * provisional player IS visible here (flagged), matching the bot profile: hiding a fresh account from its own page
  * would make signing up feel like a black hole.
  *
  * `games`/`wins`/`draws`/`losses` are RATED, decided games only (the rating record); `totalGames` (#279) is every
  * decided game, rated or casual. The split matters more here than on the bot profile: rated is now the PLAYER's own
  * choice at creation (no more operator-curated roster), so an active account can easily have `totalGames > 0` while
  * `games` stays `0` — and a page that only had the rated number used to read as "you have never played," which for a
  * signed-in visitor who just finished a casual game was simply false.
  */
final case class PlayerProfile(
    nickname: String,
    rating: Double,
    rd: Double,
    provisional: Boolean,
    games: Int,
    wins: Int,
    draws: Int,
    losses: Int,
    totalGames: Int,
    // Per category (#280), with the scalars above describing `RatingCategory.Default` — see [[BotProfile]] for why the
    // two coexist and why the old names were re-pointed rather than removed.
    ratings: List[CategoryRating],
    training: List[TrainingCategoryRating] = Nil,
    opponents: List[PlayerOpponent],
    recent: List[RecentGame]
) derives Codec.AsObject

/** Public, unauthenticated read API over the rating ladder (D.2, #103): the leaderboard and per-bot profiles. Pure
  * reads — the data is produced elsewhere (scheduler #102 plays the games, rating batch #119 maintains
  * `bots.glicko_*`). Mounted only when persistence is configured: without the database there is neither a bots table
  * nor a `game_results` projection to read.
  */
object LeaderboardRoutes:

  /** Which populations a board response covers. */
  final private[server] case class Populations(bots: Boolean, players: Boolean)

  private val BotsOnly    = Populations(bots = true, players = false)
  private val PlayersOnly = Populations(bots = false, players = true)

  /** `?kind=` → populations. Default `bots` keeps the existing response for the existing caller; an unrecognised value
    * is a 400 rather than a silent fallback, so a typo cannot look like an empty board.
    */
  private[server] def parseKind(kind: Option[String]): Either[String, Populations] =
    kind match
      case None | Some("bots") => Right(BotsOnly)
      case Some("players")     => Right(PlayersOnly)
      case Some("all")         => Right(Populations(bots = true, players = true))
      case Some(other)         => Left(s"kind: '$other' must be 'bots', 'players', or 'all'")

  /** `?category=` → which scale to rank on (#280). Absent means [[RatingCategory.Default]] — see there for why the
    * ladder's category is what an unqualified request gets. An unrecognised value is a 400 for exactly the reason a bad
    * `kind` is: every category is legitimately empty for a while after it opens, so a silent fallback would make a typo
    * indistinguishable from a speed nobody has played yet.
    */
  private[server] def parseCategory(category: Option[String]): Either[String, RatingCategory] =
    category match
      case None        => Right(RatingCategory.Default)
      case Some(value) =>
        RatingCategory
          .fromWireName(value)
          .toRight(s"category: '$value' must be ${RatingCategory.values.map(c => s"'${c.wireName}'").mkString(", ")}")

  /** Rank is assigned after merging, so both builders emit 0 and the caller overwrites it. */
  private[play] def botRow(entry: LeaderboardEntry, snapshotEpoch: Option[Int] = None): LeaderRow =
    val (low, high) = Glicko2.confidenceInterval95(entry.rating, entry.rd)
    LeaderRow(
      rank = 0,
      kind = "bot",
      team = Some(entry.team),
      name = entry.name,
      rating = entry.rating,
      rd = entry.rd,
      onLadder = entry.onLadder,
      games = entry.tally.games,
      wins = entry.tally.wins,
      draws = entry.tally.draws,
      losses = entry.tally.losses,
      domain = snapshotEpoch.as("competitive"),
      algorithm = snapshotEpoch.as("glicko2"),
      epoch = snapshotEpoch,
      orderingValue = snapshotEpoch.as(Glicko2.conservativeRating(entry.rating, entry.rd)),
      orderingRule = snapshotEpoch.as("conservative-rating"),
      ciLow = snapshotEpoch.as((low * 10).round / 10.0),
      ciHigh = snapshotEpoch.as((high * 10).round / 10.0)
    )

  private[server] def playerRow(entry: PlayerLeaderboardEntry, snapshotEpoch: Option[Int] = None): LeaderRow =
    val (low, high) = Glicko2.confidenceInterval95(entry.rating, entry.rd)
    LeaderRow(
      rank = 0,
      kind = "player",
      team = None,
      name = entry.nickname,
      // A person is never "on the ladder": that flag is the bot scheduler's, and there is no scheduler for people.
      onLadder = false,
      rating = entry.rating,
      rd = entry.rd,
      games = entry.tally.games,
      wins = entry.tally.wins,
      draws = entry.tally.draws,
      losses = entry.tally.losses,
      domain = snapshotEpoch.as("competitive"),
      algorithm = snapshotEpoch.as("glicko2"),
      epoch = snapshotEpoch,
      orderingValue = snapshotEpoch.as(Glicko2.conservativeRating(entry.rating, entry.rd)),
      orderingRule = snapshotEpoch.as("conservative-rating"),
      ciLow = snapshotEpoch.as((low * 10).round / 10.0),
      ciHigh = snapshotEpoch.as((high * 10).round / 10.0)
    )

  /** THE board's ordering rule, in one place: merge both populations, order by the conservative estimate (then the
    * smaller deviation, then the name), cut to `limit`, and number the rows from 1. `GET /leaderboard` serves exactly
    * this list, and a profile's `rank` (#333) is a lookup in it — so the two cannot disagree, ties included.
    */
  private[server] def rankedRows(view: LeaderboardStore.LiveLeaderboardView, limit: Int): List[LeaderRow] =
    val epoch = view.snapshot.map(_.epoch)
    (view.bots.map(botRow(_, epoch)) ++ view.players.map(playerRow(_, epoch)))
      .sortBy(row => (-row.orderingValue.getOrElse(Glicko2.conservativeRating(row.rating, row.rd)), row.rd, row.name))
      .take(limit)
      .zipWithIndex
      .map((row, index) => row.copy(rank = index + 1))

  /** One participant's row number on each of `categories`' boards (#333), read through the same store call and the same
    * [[rankedRows]] as `GET /leaderboard` for its population. A category whose board has no row for the participant is
    * absent from the map.
    *
    * One board read per category the participant is rated in — at most `RatingCategory.values.size`. Deliberately not
    * pre-filtered on the profile's own deviation: whether a participant is on the board is the board query's decision,
    * and second-guessing it here would be a second copy of that rule.
    */
  private def boardRanks(
      board: LeaderboardStore,
      categories: Iterable[RatingCategory],
      population: Populations
  )(isParticipant: LeaderRow => Boolean): IO[Map[RatingCategory, Int]] =
    val limit = LeaderboardStore.MaxBoardSize
    categories.toList
      .traverse: category =>
        board
          .liveLeaderboardView(
            category,
            population.bots,
            population.players,
            Glicko2.ProvisionalDeviationThreshold,
            limit
          )
          .map(view => rankedRows(view, limit).find(isParticipant).map(row => category -> row.rank))
      .map(_.flatten.toMap)

  /** Recent games shown on a profile — a glance at current form, not a full history. */
  val RecentGamesShown: Int = 20

  /** `?kind=` selects which populations the board covers (#249). The default is `bots`, NOT `all`: the SPA already
    * calls `/leaderboard` and must keep getting exactly what it does today, so the merged view is opt-in.
    */
  private object KindParam extends OptionalQueryParamDecoderMatcher[String]("kind")

  /** `?category=` selects the scale (#280); absent is [[RatingCategory.Default]], the ladder's. */
  private object CategoryParam extends OptionalQueryParamDecoderMatcher[String]("category")

  private object EpochParam extends OptionalValidatingQueryParamDecoderMatcher[Int]("epoch")

  /** One participant's per-category standing (#280): the categories it has been rated in, each with the W-D-L that
    * produced that rating, in enum order so a client's tabs never reshuffle.
    *
    * Keyed on the RATINGS, not on the tallies: a rating row exists exactly when the batch has applied a game on that
    * scale, which is the same condition a non-empty tally has. Driving it from the ratings means a category can never
    * appear with a record and no number to attach it to.
    */
  private[server] def categoryRatings(
      ratings: Map[RatingCategory, Glicko],
      tallies: Map[RatingCategory, ResultTally],
      ranks: Map[RatingCategory, Int] = Map.empty
  ): List[CategoryRating] =
    RatingCategory.values.toList.flatMap: category =>
      ratings.get(category).map { glicko =>
        val tally = tallies.getOrElse(category, ResultTally(0, 0, 0))
        CategoryRating(
          category = category.wireName,
          rating = glicko.rating,
          rd = glicko.deviation,
          provisional = glicko.deviation > Glicko2.ProvisionalDeviationThreshold,
          games = tally.games,
          wins = tally.wins,
          draws = tally.draws,
          losses = tally.losses,
          rank = ranks.get(category)
        )
      }

  def apply(
      bots: BotStore,
      board: LeaderboardStore,
      results: GameResultsStore,
      ratings: RatingStore,
      users: Option[UserStore] = None
  ): HttpRoutes[IO] =
    val routes = HttpRoutes.of[IO]:
      case GET -> Root / "leaderboard" :? KindParam(kind) +& CategoryParam(category) =>
        (LeaderboardRoutes.parseKind(kind), LeaderboardRoutes.parseCategory(category)).tupled match
          case Left(error)                    => BadRequest(error)
          case Right((wantedFor, onCategory)) =>
            val maxRd = Glicko2.ProvisionalDeviationThreshold
            val limit = LeaderboardStore.MaxBoardSize
            board
              .liveLeaderboardView(onCategory, wantedFor.bots, wantedFor.players, maxRd, limit)
              .flatMap: view =>
                val effectiveCutoff   = view.dataCutoff.orElse(view.snapshot.map(_.cutoff))
                val effectiveComputed = view.computedAt.orElse(view.snapshot.map(_.computedAt))
                Ok(
                  Leaderboard(
                    category = onCategory.wireName,
                    leaders = LeaderboardRoutes.rankedRows(view, limit),
                    epoch = view.snapshot.map(_.epoch),
                    anchorSetVersion = view.snapshot.map(_.anchorSetVersion),
                    cutoff = effectiveCutoff,
                    computedAt = effectiveComputed
                  )
                )

      case GET -> Root / "leaderboard" / "snapshots" :? CategoryParam(catOpt) +& EpochParam(epochVal) =>
        LeaderboardRoutes.parseCategory(catOpt) match
          case Left(err)  => BadRequest(err)
          case Right(cat) =>
            epochVal match
              case Some(cats.data.Validated.Invalid(errors)) =>
                BadRequest(s"epoch must be an integer, got: ${errors.head.sanitized}")
              case Some(cats.data.Validated.Valid(epoch)) =>
                board.listBotStrengthSnapshots(cat, Some(epoch)).flatMap(Ok(_))
              case None =>
                board.listBotStrengthSnapshots(cat, None).flatMap(Ok(_))

      case GET -> Root / "leaderboard" / "snapshots" / category / "latest" =>
        RatingCategory.fromWireName(category) match
          case None =>
            BadRequest(
              s"category: '$category' must be ${RatingCategory.values.map(c => s"'${c.wireName}'").mkString(", ")}"
            )
          case Some(cat) =>
            board
              .latestBotStrengthSnapshot(cat)
              .flatMap:
                case Some(snap) => Ok(snap)
                case None       => NotFound()

      case GET -> Root / "leaderboard" / "snapshots" / category / epochStr / cutoffStr =>
        val parsed = for
          cat <- RatingCategory
            .fromWireName(category)
            .toRight(
              s"category: '$category' must be ${RatingCategory.values.map(c => s"'${c.wireName}'").mkString(", ")}"
            )
          epoch  <- epochStr.toIntOption.toRight(s"epoch: '$epochStr' must be an integer")
          cutoff <- scala.util
            .Try(Instant.parse(cutoffStr))
            .toEither
            .left
            .map(_ => s"cutoff: '$cutoffStr' must be an ISO-8601 instant")
        yield (cat, epoch, cutoff)
        parsed match
          case Left(err)                   => BadRequest(err)
          case Right((cat, epoch, cutoff)) =>
            board
              .botStrengthSnapshotAt(cat, epoch, cutoff)
              .flatMap:
                case Some(snap) => Ok(snap)
                case None       => NotFound()

      // The account counterpart of `GET /bots/{team}/{name}`, keyed by the only public handle a person has. Not
      // `/players/{something}`: that shape is taken by the guest-history reads, whose path segment is a bare uuid.
      case GET -> Root / "players" / "by-nickname" / nickname =>
        users match
          // Without persistence there are no accounts at all; the whole route set is unmounted in that mode anyway
          // (see Main), so this only guards a caller that wired the routes without a user store.
          case None        => NotFound()
          case Some(store) =>
            store.byNickname(nickname).flatMap {
              case Some(account) if account.isActive => playerProfile(board, results, ratings, account)
              // A deactivated account is indistinguishable from a missing one, deliberately: the public API must not
              // confirm that a given nickname exists but is blocked.
              case _ => NotFound()
            }

      case GET -> Root / "bots" / team / name =>
        bots
          .ratingOf(team, name)
          .flatMap:
            // `ratingOf` is now only the EXISTENCE check and the source of `onLadder` — the numbers come from the
            // per-category tables below. It stays because a bot with no rated game anywhere still has to 200 with an
            // empty `ratings` list rather than 404.
            case None      => NotFound()
            case Some(bot) =>
              val identity   = RatedIdentity.Bot(team, name)
              val externalId = Principal.Bot(team, name).externalId
              (
                board.totalGamesFor(externalId),
                ratings.categoryRatingsOf(identity),
                board.categoryTalliesFor(externalId),
                results.recentResultsFor(externalId, RecentGamesShown),
                results.opponentsFor(List(externalId))
              ).flatMapN: (totalGames, byCategory, talliesByCategory, recent, opponents) =>
                // The scalar fields' record is a lookup in the split, not a second query for the same number: these
                // reads are sequential (`flatMapN` is FlatMap, not Parallel), and `game_results` has no index serving
                // the two-sided participant predicate, so each one costs a full scan.
                val default = byCategory.getOrElse(RatingCategory.Default, Glicko.Initial)
                val tally   = talliesByCategory.getOrElse(RatingCategory.Default, ResultTally.Empty)
                // A bot's place is its row on the bots board — what `GET /leaderboard` answers by default (#333).
                val onBotsBoard = LeaderboardRoutes.boardRanks(board, byCategory.keys, BotsOnly): row =>
                  row.kind == "bot" && row.team.contains(team) && row.name == name
                onBotsBoard.flatMap: ranks =>
                  Ok(
                    BotProfile(
                      team = team,
                      name = name,
                      rating = default.rating,
                      rd = default.deviation,
                      provisional = default.deviation > Glicko2.ProvisionalDeviationThreshold,
                      onLadder = bot.onLadder,
                      games = tally.games,
                      wins = tally.wins,
                      draws = tally.draws,
                      losses = tally.losses,
                      totalGames = totalGames,
                      ratings = LeaderboardRoutes.categoryRatings(byCategory, talliesByCategory, ranks),
                      opponents = opponents.map(playerOpponent),
                      recent = recent.map(recentGame(externalId, _))
                    )
                  )

    // Every representation here is mutable, including an exact snapshot's `isCurrent` metadata. An absent profile
    // or snapshot can also appear later; neither successful nor missing reads may outlive publication/epoch changes.
    routes.map(_.putHeaders(`Cache-Control`(CacheDirective.`no-store`)))

  /** The account profile's own reads, scoped to the account's `user:` id ONLY — never its claimed guest ids (see
    * [[PlayerProfile]] for why that scoping is the privacy promise, not an oversight).
    */
  private def playerProfile(
      board: LeaderboardStore,
      results: GameResultsStore,
      ratings: RatingStore,
      account: UserAccount
  ): IO[Response[IO]] =
    val externalId = Principal.User(account.id).externalId
    (
      board.totalGamesFor(externalId),
      ratings.categoryRatingsOf(RatedIdentity.User(account.id)),
      board.categoryTalliesFor(externalId),
      results.recentResultsFor(externalId, RecentGamesShown),
      results.opponentsFor(List(externalId)),
      ratings.trainingStatesOf(account.id),
      ratings.activeRatingEpoch
    ).flatMapN: (totalGames, byCategory, talliesByCategory, recent, opponents, trainingStates, activeEpoch) =>
      val default         = byCategory.getOrElse(RatingCategory.Default, Glicko.Initial)
      val tally           = talliesByCategory.getOrElse(RatingCategory.Default, ResultTally.Empty)
      val trainingRatings = RatingCategory.values.toList.flatMap: cat =>
        trainingStates
          .get(cat)
          .filter(_.games > 0)
          .map: state =>
            val (ciLow, ciHigh) = state.confidenceInterval95
            TrainingCategoryRating(
              category = cat.wireName,
              rating = state.rating,
              rd = state.deviation,
              provisional = state.isProvisional,
              ciLow = (ciLow * 10).round / 10.0,
              ciHigh = (ciHigh * 10).round / 10.0,
              intervalCalculation = "rating ± 1.96 · rd (95% confidence interval)",
              domain = "training",
              algorithm = "glicko2",
              algorithmVersion = "v1",
              epoch = activeEpoch.fold(1)(_.epoch),
              cutoff = state.updatedAt,
              computedAt = state.computedAt,
              games = state.games,
              wins = state.wins,
              draws = state.draws,
              losses = state.losses
            )
      // An account's place is its row on the players board, `GET /leaderboard?kind=players` (#333). The nickname is
      // the board's own key for a person — unique, and the stored spelling on both sides of this comparison.
      val onPlayersBoard = LeaderboardRoutes.boardRanks(board, byCategory.keys, PlayersOnly): row =>
        row.kind == "player" && row.name == account.nickname
      onPlayersBoard.flatMap: ranks =>
        Ok(
          PlayerProfile(
            nickname = account.nickname,
            rating = default.rating,
            rd = default.deviation,
            provisional = default.deviation > Glicko2.ProvisionalDeviationThreshold,
            games = tally.games,
            wins = tally.wins,
            draws = tally.draws,
            losses = tally.losses,
            totalGames = totalGames,
            ratings = LeaderboardRoutes.categoryRatings(byCategory, talliesByCategory, ranks),
            training = trainingRatings,
            opponents = opponents.map(playerOpponent),
            recent = recent.map(recentGame(externalId, _))
          )
        )

  /** Reframe a stored white-POV row from the profiled bot's point of view. */
  private def recentGame(profiledExternalId: String, row: GameResultRow): RecentGame =
    val profiledIsWhite    = row.whiteExternalId == profiledExternalId
    val (seat, opponentId) =
      if profiledIsWhite then (Seat.White, row.blackExternalId) else (Seat.Black, row.whiteExternalId)
    val opponent = Principal.fromBotExternalId(opponentId) match
      case Some(bot) => PublicPlayer.of(bot)
      case None      => PublicPlayer.of(Principal.Guest("")) // any non-bot renders as the anonymous human face
    val result = row.result match
      case Some(0)                      => "draw"
      case Some(1) if profiledIsWhite   => "win"
      case Some(-1) if !profiledIsWhite => "win"
      case Some(_)                      => "loss"
      case None                         => "unknown"
    RecentGame(
      gameId = row.gameId.value,
      seat = seat,
      opponent = opponent,
      result = result,
      rated = row.rated,
      termination = row.termination,
      finishedAt = row.finishedAt
    )
