package dicechess.play.server

import cats.effect.IO
import cats.syntax.all.*
import dicechess.play.core.{GameId, Principal, RatingCategory}
import dicechess.play.rating.{Glicko, Glicko2, RatingSnapshot, RatingSnapshotSummary, TrainingState}
import dicechess.play.store.*
import io.circe.Json
import io.circe.parser.parse
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.headers.`Cache-Control`
import org.http4s.implicits.*
import org.http4s.{HttpApp, Method, Request, Status, Uri}

import java.time.Instant

/** The public leaderboard/profile wire (D.2, #103) over stub stores — the SQL behind the seams is covered against real
  * Postgres in `PgGameStoreSuite`; here the subject is the HTTP layer: response shapes (pinned as JSON), rank
  * assignment, provisional visibility policy (hidden on the board, flagged on the profile), POV result mapping, and the
  * anonymisation of human opponents.
  */
class LeaderboardRoutesSuite extends munit.CatsEffectSuite:

  private val alice = Principal.Bot("acme", "alice")
  private val bob   = Principal.Bot("acme", "bob")

  private def stubBots(known: Map[(String, String), BotRating]): BotStore = new UnownedBotStore:
    def authenticate(tokenHash: String): IO[Option[Principal.Bot]]                  = IO.pure(None)
    def rotate(team: String, name: String, newTokenHash: String): IO[Boolean]       = IO.pure(false)
    def ratingOf(team: String, name: String): IO[Option[BotRating]]                 = IO.pure(known.get((team, name)))
    def setOnLadder(team: String, name: String, on: Boolean): IO[Option[BotRating]] = IO.pure(None)
    def onLadderCandidates: IO[List[BotSeatPolicy]]                                 = IO.pure(Nil)
    def seatPolicyOf(team: String, name: String): IO[Option[BotSeatPolicy]]         = IO.pure(None)
    def setMaxConcurrentGames(team: String, name: String, n: Int): IO[Option[BotSeatPolicy]] = IO.pure(None)
    def openToHumans(team: String, name: String, description: Option[String]): IO[Option[BotCatalogState]] =
      IO.pure(None)
    def closeToHumans(team: String, name: String): IO[Option[BotCatalogState]] = IO.pure(None)
    def openToHumansBots: IO[List[Principal.Bot]]                              = IO.pure(Nil)

  private def stubBoard(
      entries: Map[RatingCategory, List[LeaderboardEntry]],
      players: Map[RatingCategory, List[PlayerLeaderboardEntry]],
      // Deliberately independent of `categoryTallies`, which is itself independent of `recent`/`opponents`: a stub
      // that derived one from another would prove nothing about the route actually reading a distinct value (#279).
      // No default here — `app` below is the one caller and always supplies its own default.
      totals: Map[String, Int],
      // The rated record, split by category (#280) — the profiles' scalar W-D-L is the default category's entry of
      // this map, not a second read.
      categoryTallies: Map[String, Map[RatingCategory, ResultTally]],
      snapshots: Map[RatingCategory, RatingSnapshot],
      snapshotHistory: List[RatingSnapshot],
      liveCutoffs: Map[RatingCategory, (Option[Instant], Option[Instant])]
  ): LeaderboardStore =
    new LeaderboardStore:
      def leaderboard(category: RatingCategory, maxRd: Double, limit: Int): IO[List[LeaderboardEntry]] =
        leaderboard(category, maxRd, limit, None)
      override def leaderboard(
          category: RatingCategory,
          maxRd: Double,
          limit: Int,
          asOfCutoff: Option[Instant]
      ): IO[List[LeaderboardEntry]] =
        IO.pure(entries.getOrElse(category, Nil).filter(_.rd <= maxRd).take(limit))
      def playerLeaderboard(
          category: RatingCategory,
          maxRd: Double,
          limit: Int
      ): IO[List[PlayerLeaderboardEntry]] =
        playerLeaderboard(category, maxRd, limit, None)
      override def playerLeaderboard(
          category: RatingCategory,
          maxRd: Double,
          limit: Int,
          asOfCutoff: Option[Instant]
      ): IO[List[PlayerLeaderboardEntry]] =
        IO.pure(players.getOrElse(category, Nil).filter(_.rd <= maxRd).take(limit))
      override def latestAppliedCutoff(category: RatingCategory): IO[(Option[Instant], Option[Instant])] =
        liveCutoffs.get(category) match
          case Some(pair) => IO.pure(pair)
          case None       => IO.pure((snapshots.get(category).map(_.cutoff), snapshots.get(category).map(_.computedAt)))
      def categoryTalliesFor(externalId: String): IO[Map[RatingCategory, ResultTally]] =
        IO.pure(categoryTallies.getOrElse(externalId, Map.empty))
      def totalGamesFor(externalId: String): IO[Int] = IO.pure(totals.getOrElse(externalId, 0))
      override def latestBotStrengthSnapshot(category: RatingCategory): IO[Option[RatingSnapshot]] =
        IO.pure(snapshots.get(category))
      override def botStrengthSnapshotAt(
          category: RatingCategory,
          epoch: Int,
          cutoff: Instant
      ): IO[Option[RatingSnapshot]] =
        IO.pure(
          snapshotHistory
            .find(s => s.category == category.wireName && s.epoch == epoch && s.cutoff == cutoff)
            .orElse(snapshots.get(category).filter(s => s.epoch == epoch && s.cutoff == cutoff))
        )
      override def listBotStrengthSnapshots(
          category: RatingCategory,
          epoch: Option[Int]
      ): IO[List[RatingSnapshotSummary]] =
        val all = (snapshots.values.toList ++ snapshotHistory)
          .filter(_.category == category.wireName)
          .filter(s => epoch.forall(_ == s.epoch))
        IO.pure(
          all.map(s =>
            RatingSnapshotSummary(
              s.category,
              s.epoch,
              s.anchorSetVersion,
              s.cutoff,
              s.computedAt,
              s.isCurrent,
              s.leaders.size
            )
          )
        )

  /** The per-category rating seam the profiles read (#280). Only `categoryRatingsOf` is reachable from these routes. */
  private def stubRatings(
      known: Map[RatedIdentity, Map[RatingCategory, Glicko]],
      training: Map[String, Map[RatingCategory, TrainingState]]
  ): RatingStore = new RatingStore:
    def unappliedRatedGames(limit: Int): IO[List[GameResultRow]]                              = IO.pure(Nil)
    def applyRatingUpdate(gameId: GameId, white: RatingUpdate, black: RatingUpdate): IO[Unit] = IO.unit
    def markRatingApplied(gameId: GameId, reason: String): IO[Unit]                           = IO.unit
    def ratingChangeFor(gameId: GameId): IO[Option[GameRatingChange]]                         = IO.pure(None)
    def categoryRatingOf(identity: RatedIdentity, category: RatingCategory): IO[Glicko]       =
      IO.pure(known.getOrElse(identity, Map.empty).getOrElse(category, Glicko.Initial))
    def categoryRatingsOf(identity: RatedIdentity): IO[Map[RatingCategory, Glicko]] =
      IO.pure(known.getOrElse(identity, Map.empty))
    override def trainingStatesOf(userId: String): IO[Map[RatingCategory, TrainingState]] =
      IO.pure(training.getOrElse(userId, Map.empty))

  private def stubResults(
      recent: Map[String, List[GameResultRow]],
      opponents: Map[String, List[OpponentAggregateRow]]
  ): GameResultsStore = new GameResultsStore:
    def recentResultsFor(externalId: String, limit: Int): IO[List[GameResultRow]] =
      IO.pure(recent.getOrElse(externalId, Nil).take(limit))
    def finishedRatedSince(since: Instant): IO[List[GameResultRow]] = IO.pure(Nil)
    def playerGamesPage(
        externalIds: List[String],
        before: Option[Instant],
        opponent: Option[OpponentFilter],
        result: Option[PovResultFilter],
        limit: Int
    ): IO[GameResultsStore.Page] = IO.pure(GameResultsStore.Page(Nil, hasMore = false))
    def opponentsFor(externalIds: List[String]): IO[List[OpponentAggregateRow]] =
      IO.pure(externalIds.flatMap(opponents.getOrElse(_, Nil)))

  /** Accounts, for the human half of the board and the public profile (#249). Only the two reads those surfaces make
    * are implemented; anything else would be a test reaching where it should not.
    */
  private def stubUsers(accounts: List[UserAccount]): UserStore = new UserStore:
    def upsertOnLogin(p: String, s: String, e: Option[String], n: IO[String]): IO[UserAccount] =
      IO.raiseError(AssertionError("unused"))
    def userById(id: String): IO[Option[UserAccount]]         = IO.pure(accounts.find(_.id == id))
    def byNickname(nickname: String): IO[Option[UserAccount]] =
      IO.pure(accounts.find(_.nickname.equalsIgnoreCase(nickname)))
    def updateNickname(userId: String, nickname: String): IO[NicknameUpdate] = IO.raiseError(AssertionError("unused"))
    def linkGuest(userId: String, guestId: String): IO[GuestLink]            = IO.raiseError(AssertionError("unused"))
    def guestsOf(userId: String): IO[List[String]]                           = IO.raiseError(AssertionError("unused"))
    def deleteUser(userId: String): IO[Boolean]                              = IO.raiseError(AssertionError("unused"))

  final private case class BoardFixture(
      entries: List[LeaderboardEntry] = Nil,
      players: List[PlayerLeaderboardEntry] = Nil,
      // Category-specific entries supplement the default category rather than replacing it.
      entriesByCategory: Map[RatingCategory, List[LeaderboardEntry]] = Map.empty,
      playersByCategory: Map[RatingCategory, List[PlayerLeaderboardEntry]] = Map.empty
  )

  final private case class ProfileFixture(
      totals: Map[String, Int] = Map.empty,
      recent: Map[String, List[GameResultRow]] = Map.empty,
      opponents: Map[String, List[OpponentAggregateRow]] = Map.empty,
      accounts: List[UserAccount] = Nil,
      ratings: Map[RatedIdentity, Map[RatingCategory, Glicko]] = Map.empty,
      categoryTallies: Map[String, Map[RatingCategory, ResultTally]] = Map.empty,
      training: Map[String, Map[RatingCategory, TrainingState]] = Map.empty
  )

  final private case class SnapshotFixture(
      snapshots: Map[RatingCategory, RatingSnapshot] = Map.empty,
      snapshotHistory: List[RatingSnapshot] = Nil,
      liveCutoffs: Map[RatingCategory, (Option[Instant], Option[Instant])] = Map.empty
  )

  private def app(
      bots: Map[(String, String), BotRating] = Map.empty,
      board: BoardFixture = BoardFixture(),
      profiles: ProfileFixture = ProfileFixture(),
      snapshots: SnapshotFixture = SnapshotFixture()
  ): HttpApp[IO] =
    LeaderboardRoutes(
      stubBots(bots),
      stubBoard(
        Map(RatingCategory.Default -> board.entries) ++ board.entriesByCategory,
        Map(RatingCategory.Default -> board.players) ++ board.playersByCategory,
        profiles.totals,
        profiles.categoryTallies,
        snapshots.snapshots,
        snapshots.snapshotHistory,
        snapshots.liveCutoffs
      ),
      stubResults(profiles.recent, profiles.opponents),
      stubRatings(profiles.ratings, profiles.training),
      users = Some(stubUsers(profiles.accounts))
    ).orNotFound

  private val at = Instant.parse("2026-07-16T12:00:00Z")

  private def row(
      id: String,
      white: String,
      black: String,
      result: Option[Int],
      rated: Boolean = true,
      termination: String = "resign"
  ): GameResultRow =
    GameResultRow(GameId(id), white, black, result, termination, rated, "Fischer(300,3)", "ab12", None, false, at)

  test("GET /leaderboard ranks converged bots and pins the wire shape"):
    val entries = List(
      LeaderboardEntry("acme", "alice", 1720.5, 85.2, onLadder = true, ResultTally(30, 2, 10)),
      LeaderboardEntry("acme", "bob", 1480.0, 100.0, onLadder = false, ResultTally(10, 2, 30)),
      LeaderboardEntry("acme", "fresh", 1500.0, 350.0, onLadder = true, ResultTally.Empty) // provisional: filtered
    )
    val service  = app(board = BoardFixture(entries = entries))
    val expected = parse(
      // `kind` is the one field #249 added. Everything else is byte-identical, and `/leaderboard` with no `?kind=`
      // still answers bots only — the SPA's existing call must keep working.
      """{"category":"blitz","leaders":[
           {"rank":1,"kind":"bot","team":"acme","name":"alice","rating":1720.5,"rd":85.2,"onLadder":true,
            "games":42,"wins":30,"draws":2,"losses":10},
           {"rank":2,"kind":"bot","team":"acme","name":"bob","rating":1480.0,"rd":100.0,"onLadder":false,
            "games":42,"wins":10,"draws":2,"losses":30}
         ]}"""
    ).toOption.get
    service.run(Request[IO](Method.GET, uri"/leaderboard")).flatMap { resp =>
      assertEquals(resp.status, Status.Ok)
      resp.as[Json].map(assertEquals(_, expected, "the public board shape is a contract — pin it"))
    }

  test("GET /leaderboard ranks by the conservative estimate rating − 2·RD, not the raw rating (#169)"):
    val entries = List(
      // The store hands these back streak-first, as a raw-rating sort would; the route's own re-sort must flip them:
      // 1580 − 2·105 = 1370 for the streaker against 1560 − 2·45 = 1470 for the steadier estimate.
      LeaderboardEntry("acme", "streaker", 1580.0, 105.0, onLadder = true, ResultTally(12, 0, 3)),
      LeaderboardEntry("acme", "steady", 1560.0, 45.0, onLadder = true, ResultTally(30, 5, 20))
    )
    app(board = BoardFixture(entries = entries))
      .run(Request[IO](Method.GET, uri"/leaderboard"))
      .flatMap(_.as[Leaderboard])
      .map { board =>
        assertEquals(board.leaders.map(_.name), List("steady", "streaker"))
        assertEquals(board.leaders.map(_.rank), List(1, 2))
      }

  test("GET /bots/{team}/{name} returns the profile with POV results and an anonymised human opponent"):
    val aliceId = alice.externalId
    val games   = List(
      row("g-1", aliceId, bob.externalId, result = Some(1)), // alice wins as White vs a bot
      row("g-2", bob.externalId, aliceId, result = Some(1)), // bob wins as White: alice loses as Black
      row("g-3", "guest:secret-uuid", aliceId, result = Some(-1), rated = false), // alice wins as Black vs a HUMAN
      row("g-4", aliceId, bob.externalId, result = Some(0), termination = "draw_agreement")
    )
    val opponents = List(
      OpponentAggregateRow(Some(bob.externalId), games = 5, wins = 2, draws = 1, losses = 2, lastPlayedAt = at),
      OpponentAggregateRow(None, games = 4, wins = 3, draws = 0, losses = 1, lastPlayedAt = at)
    )
    val service = app(
      bots = Map(("acme", "alice") -> BotRating(onLadder = true, None)),
      profiles = ProfileFixture(
        // Two scales, one of them provisional: the profile must report each on its own terms rather than collapsing
        // them (#280). Blitz is the default, so it is also what the scalar fields above describe.
        ratings = Map(
          RatedIdentity.Bot("acme", "alice") -> Map(
            RatingCategory.Blitz -> Glicko(1650.0, 95.0, 0.058),
            RatingCategory.Rapid -> Glicko(1512.0, 180.0, 0.06)
          )
        ),
        categoryTallies = Map(
          aliceId -> Map(RatingCategory.Blitz -> ResultTally(20, 3, 7), RatingCategory.Rapid -> ResultTally(1, 0, 2))
        ),
        // Deliberately not games.size (4) or the tally's 30 — a distinct number pins that this is its OWN read, not
        // one derived from either.
        totals = Map(aliceId -> 34),
        recent = Map(aliceId -> games),
        opponents = Map(aliceId -> opponents)
      )
    )
    val expected = parse(
      s"""{"team":"acme","name":"alice","rating":1650.0,"rd":95.0,"provisional":false,"onLadder":true,
           "games":30,"wins":20,"draws":3,"losses":7,"totalGames":34,
           "ratings":[
             {"category":"blitz","rating":1650.0,"rd":95.0,"provisional":false,
              "games":30,"wins":20,"draws":3,"losses":7},
             {"category":"rapid","rating":1512.0,"rd":180.0,"provisional":true,
              "games":3,"wins":1,"draws":0,"losses":2}
           ],
           "opponents":[
             {"opponent":{"kind":"Bot","name":"acme bob","rating":null},"team":"acme","botName":"bob",
              "games":5,"wins":2,"draws":1,"losses":2,"lastPlayedAt":"2026-07-16T12:00:00Z"},
             {"opponent":{"kind":"Human","name":null,"rating":null},"team":null,"botName":null,
              "games":4,"wins":3,"draws":0,"losses":1,"lastPlayedAt":"2026-07-16T12:00:00Z"}
           ],
           "recent":[
             {"gameId":"g-1","seat":"White","opponent":{"kind":"Bot","name":"acme bob","rating":null},"result":"win",
              "rated":true,"termination":"resign","finishedAt":"2026-07-16T12:00:00Z"},
             {"gameId":"g-2","seat":"Black","opponent":{"kind":"Bot","name":"acme bob","rating":null},"result":"loss",
              "rated":true,"termination":"resign","finishedAt":"2026-07-16T12:00:00Z"},
             {"gameId":"g-3","seat":"Black","opponent":{"kind":"Human","name":null,"rating":null},"result":"win",
              "rated":false,"termination":"resign","finishedAt":"2026-07-16T12:00:00Z"},
             {"gameId":"g-4","seat":"White","opponent":{"kind":"Bot","name":"acme bob","rating":null},"result":"draw",
              "rated":true,"termination":"draw_agreement","finishedAt":"2026-07-16T12:00:00Z"}
           ]}"""
    ).toOption.get
    service.run(Request[IO](Method.GET, uri"/bots/acme/alice")).flatMap { resp =>
      assertEquals(resp.status, Status.Ok)
      resp.as[Json].map { body =>
        assertEquals(body, expected, "no raw external id may appear for the human opponent")
      }
    }

  test("a provisional bot is absent from the board but visible — flagged — on its own profile"):
    val service = app(
      bots = Map(("acme", "newbie") -> BotRating(onLadder = true, None)),
      board = BoardFixture(
        entries = List(LeaderboardEntry("acme", "newbie", 1500.0, 350.0, onLadder = true, ResultTally.Empty))
      ),
      profiles = ProfileFixture(
        ratings = Map(RatedIdentity.Bot("acme", "newbie") -> Map(RatingCategory.Blitz -> Glicko.Initial))
      )
    )
    for
      board   <- service.run(Request[IO](Method.GET, uri"/leaderboard")).flatMap(_.as[Json])
      profile <- service.run(Request[IO](Method.GET, uri"/bots/acme/newbie")).flatMap(_.as[Json])
    yield
      assertEquals(board.hcursor.downField("leaders").values.map(_.size), Some(0), "provisional: off the board")
      assertEquals(profile.hcursor.get[Boolean]("provisional").toOption, Some(true), "but flagged on the profile")

  test("?category= selects the scale, defaults to the ladder's, and rejects a name that is not one (#280)"):
    val blitz   = List(LeaderboardEntry("acme", "blitzer", 1700.0, 60.0, onLadder = true, ResultTally(10, 0, 2)))
    val rapid   = List(LeaderboardEntry("acme", "slowpoke", 1650.0, 70.0, onLadder = true, ResultTally(4, 1, 1)))
    val service = app(
      board = BoardFixture(
        entries = blitz,
        entriesByCategory = Map(RatingCategory.Rapid -> rapid)
      )
    )
    for
      byDefault <- service.run(Request[IO](Method.GET, uri"/leaderboard")).flatMap(_.as[Leaderboard])
      explicit  <- service.run(Request[IO](Method.GET, uri"/leaderboard?category=blitz")).flatMap(_.as[Leaderboard])
      asRapid   <- service.run(Request[IO](Method.GET, uri"/leaderboard?category=rapid")).flatMap(_.as[Leaderboard])
      asBullet  <- service.run(Request[IO](Method.GET, uri"/leaderboard?category=bullet")).flatMap(_.as[Leaderboard])
      bad       <- service.run(Request[IO](Method.GET, uri"/leaderboard?category=classical"))
    yield
      assertEquals(byDefault.category, "blitz", "an unqualified request answers on the ladder's own scale")
      assertEquals(byDefault.leaders.map(_.name), List("blitzer"))
      assertEquals(explicit, byDefault, "naming the default must be indistinguishable from omitting it")
      assertEquals(asRapid.category, "rapid")
      assertEquals(asRapid.leaders.map(_.name), List("slowpoke"), "each scale is its own population")
      assertEquals(asBullet.leaders, Nil, "a category nobody has played is empty, not an error")
      // The `kind` precedent: a typo must not be indistinguishable from a speed nobody has played yet.
      assertEquals(bad.status, Status.BadRequest)

  test("?category= also selects which scale the human half of a merged board comes from (#280)"):
    val service = app(
      board = BoardFixture(
        entries = Nil,
        players = List(PlayerLeaderboardEntry("BlitzOnly", 1600.0, 90.0, ResultTally(9, 1, 5))),
        playersByCategory =
          Map(RatingCategory.Bullet -> List(PlayerLeaderboardEntry("BulletOnly", 1580.0, 95.0, ResultTally(3, 0, 1))))
      )
    )
    for
      blitz  <- service.run(Request[IO](Method.GET, uri"/leaderboard?kind=all")).flatMap(_.as[Leaderboard])
      bullet <- service
        .run(Request[IO](Method.GET, uri"/leaderboard?kind=all&category=bullet"))
        .flatMap(_.as[Leaderboard])
    yield
      assertEquals(blitz.leaders.map(_.name), List("BlitzOnly"))
      assertEquals(bullet.leaders.map(_.name), List("BulletOnly"))

  test("a profile reports a category it has never played by ABSENCE, not by a 1500 nobody measured (#280)"):
    val service = app(
      bots = Map(("acme", "onespeed") -> BotRating(onLadder = true, None)),
      profiles = ProfileFixture(
        ratings = Map(RatedIdentity.Bot("acme", "onespeed") -> Map(RatingCategory.Blitz -> Glicko(1700.0, 60.0, 0.05))),
        categoryTallies =
          Map(Principal.Bot("acme", "onespeed").externalId -> Map(RatingCategory.Blitz -> ResultTally(8, 0, 2)))
      )
    )
    service.run(Request[IO](Method.GET, uri"/bots/acme/onespeed")).flatMap(_.as[BotProfile]).map { profile =>
      assertEquals(profile.ratings.map(_.category), List("blitz"), "only the scale it has actually been rated on")
      assertEquals(profile.rating, 1700.0, "the scalars describe the default category")
      assert(!profile.provisional)
    }

  test("a bot with no rated game anywhere is still a 200 with an empty ratings list, not a 404 (#280)"):
    val service = app(bots = Map(("acme", "unplayed") -> BotRating(onLadder = false, None)))
    service.run(Request[IO](Method.GET, uri"/bots/acme/unplayed")).flatMap { resp =>
      assertEquals(resp.status, Status.Ok, "registration is what makes a bot exist, not having played")
      resp.as[BotProfile].map { profile =>
        assertEquals(profile.ratings, Nil)
        assertEquals(profile.rating, 1500.0, "the default-category scalar falls back to the fresh state")
        assert(profile.provisional, "which is provisional, because nothing has been measured")
      }
    }

  test("GET /bots/{team}/{name} is 404 for an unregistered identity"):
    app().run(Request[IO](Method.GET, uri"/bots/ghost/nobody")).map(resp => assertEquals(resp.status, Status.NotFound))

  // ── Human ratings on the public surfaces (#249) ──────────────────────────────

  private val playerEntries = List(
    PlayerLeaderboardEntry("SwiftRook7", rating = 1600.0, rd = 90.0, tally = ResultTally(9, 1, 5)),
    PlayerLeaderboardEntry("Provisional1", rating = 1900.0, rd = 300.0, tally = ResultTally(1, 0, 0))
  )

  test("?kind=players lists accounts with no team, and ?kind=all ranks both populations on the one shared scale"):
    val botEntries = List(
      LeaderboardEntry("acme", "alice", 1720.5, 85.2, onLadder = true, ResultTally(30, 2, 10)),
      LeaderboardEntry("acme", "bob", 1480.0, 100.0, onLadder = false, ResultTally(10, 2, 30))
    )
    val service = app(board = BoardFixture(entries = botEntries, players = playerEntries))
    for
      players <- service.run(Request[IO](Method.GET, uri"/leaderboard?kind=players")).flatMap(_.as[Leaderboard])
      all     <- service.run(Request[IO](Method.GET, uri"/leaderboard?kind=all")).flatMap(_.as[Leaderboard])
      bad     <- service.run(Request[IO](Method.GET, uri"/leaderboard?kind=humans"))
    yield
      assertEquals(players.leaders.map(_.name), List("SwiftRook7"), "a provisional account is hidden, like a bot")
      assertEquals(players.leaders.map(_.kind), List("player"))
      assertEquals(players.leaders.flatMap(_.team), Nil, "a person has no team")
      assert(!players.leaders.exists(_.onLadder), "there is no ladder for people")
      // Conservative estimates: 1550.1 (alice) > 1420 (the account) > 1280 (bob): interleaved, ONE scale.
      assertEquals(all.leaders.map(_.name), List("alice", "SwiftRook7", "bob"))
      assertEquals(all.leaders.map(_.rank), List(1, 2, 3), "rank is assigned across both populations, not per kind")
      assertEquals(bad.status, Status.BadRequest, "an unrecognised kind must not silently read as an empty board")

  test("GET /players/by-nickname/{nickname} mirrors the bot profile and leaks no private field"):
    val account = UserAccount("0197f0a0-0000-7000-8000-000000000249", "SwiftRook7", at, Some(at), isActive = true)
    val me      = Principal.User(account.id).externalId
    val service = app(
      profiles = ProfileFixture(
        // deliberately distinct from the rated tally's 15, same reasoning as the bot profile
        totals = Map(me -> 19),
        recent = Map(me -> List(row("g-p1", me, alice.externalId, result = Some(1)))),
        opponents = Map(me -> List(OpponentAggregateRow(Some(alice.externalId), 3, 2, 0, 1, at))),
        accounts = List(account),
        ratings = Map(RatedIdentity.User(account.id) -> Map(RatingCategory.Blitz -> Glicko(1600.0, 90.0, 0.06))),
        categoryTallies = Map(me -> Map(RatingCategory.Blitz -> ResultTally(9, 1, 5)))
      )
    )
    for
      resp    <- service.run(Request[IO](Method.GET, uri"/players/by-nickname/swiftrook7"))
      body    <- resp.as[Json]
      profile <- service
        .run(Request[IO](Method.GET, uri"/players/by-nickname/SwiftRook7"))
        .flatMap(_.as[PlayerProfile])
      missing <- service.run(Request[IO](Method.GET, uri"/players/by-nickname/NoSuchPlayer"))
    yield
      assertEquals(resp.status, Status.Ok, "the lookup is case-insensitive, like the uniqueness rule behind it")
      assertEquals(profile.nickname, "SwiftRook7")
      assertEquals(profile.rating, 1600.0)
      assertEquals(profile.provisional, false)
      assertEquals((profile.games, profile.wins, profile.draws, profile.losses), (15, 9, 1, 5))
      assertEquals(profile.totalGames, 19, "totalGames must be its own read, not derived from the rated tally")
      assertEquals(profile.recent.map(_.result), List("win"))
      assertEquals(profile.opponents.flatMap(_.botName), List("alice"))
      // The privacy promise is about what is ABSENT, so assert on the keys, not just the happy path.
      val keys = body.hcursor.keys.map(_.toList).getOrElse(Nil)
      assert(!keys.contains("id"), s"the account uuid must never reach a public wire type: $keys")
      assert(!keys.contains("email"), s"email is owner-only: $keys")
      assert(!keys.contains("guests"), s"the claimed-guest set is owner-only (#236): $keys")
      assert(!body.noSpaces.contains(account.id), "not even embedded in another field")
      assertEquals(missing.status, Status.NotFound)

  test("a deactivated account is indistinguishable from a missing one"):
    val blocked = UserAccount("0197f0a0-0000-7000-8000-00000000024b", "GoneNick", at, Some(at), isActive = false)
    app(profiles = ProfileFixture(accounts = List(blocked)))
      .run(Request[IO](Method.GET, uri"/players/by-nickname/GoneNick"))
      .map(resp => assertEquals(resp.status, Status.NotFound, "the API must not confirm a blocked nickname exists"))

  // ── A participant's place on the board, on its profile (#333) ────────────────

  /** `category -> rank` as the profile reports it, read off the raw JSON so that an ABSENT key and a `null` cannot be
    * confused: a category with no board row must not carry the key at all.
    */
  private def profileRanks(profile: Json): Map[String, Option[Int]] =
    profile.hcursor
      .downField("ratings")
      .values
      .getOrElse(Nil)
      .map: rating =>
        assert(!rating.hcursor.downField("rank").focus.exists(_.isNull), s"rank must be absent, never null: $rating")
        rating.hcursor.get[String]("category").toOption.get -> rating.hcursor.get[Int]("rank").toOption
      .toMap

  private def boardRankOf(board: Leaderboard, kind: String, name: String): Option[Int] =
    board.leaders.find(row => row.kind == kind && row.name == name).map(_.rank)

  test("a bot profile reports its row on each speed's board, and nothing for a speed it is not on yet (#333)"):
    val service = app(
      bots = Map(("acme", "alice") -> BotRating(onLadder = true, None)),
      board = BoardFixture(
        entries = List(
          LeaderboardEntry("acme", "bob", 1700.0, 60.0, onLadder = true, ResultTally(20, 0, 5)),
          LeaderboardEntry("acme", "alice", 1650.0, 95.0, onLadder = true, ResultTally(20, 3, 7))
        ),
        entriesByCategory = Map(
          // Alice leads Bullet, and has played Rapid without settling: the store's own filter keeps her off that board.
          RatingCategory.Bullet -> List(
            LeaderboardEntry("acme", "alice", 1810.0, 70.0, onLadder = true, ResultTally(9, 0, 1)),
            LeaderboardEntry("acme", "bob", 1500.0, 80.0, onLadder = true, ResultTally(1, 0, 9))
          ),
          RatingCategory.Rapid -> List(
            LeaderboardEntry("acme", "bob", 1600.0, 75.0, onLadder = true, ResultTally(5, 0, 5)),
            LeaderboardEntry("acme", "alice", 1512.0, 180.0, onLadder = true, ResultTally(1, 0, 2))
          )
        )
      ),
      profiles = ProfileFixture(
        ratings = Map(
          RatedIdentity.Bot("acme", "alice") -> Map(
            RatingCategory.Bullet -> Glicko(1810.0, 70.0, 0.06),
            RatingCategory.Blitz  -> Glicko(1650.0, 95.0, 0.058),
            RatingCategory.Rapid  -> Glicko(1512.0, 180.0, 0.06)
          )
        )
      )
    )
    for
      profile <- service.run(Request[IO](Method.GET, uri"/bots/acme/alice")).flatMap(_.as[Json])
      blitz   <- service.run(Request[IO](Method.GET, uri"/leaderboard")).flatMap(_.as[Leaderboard])
      bullet  <- service.run(Request[IO](Method.GET, uri"/leaderboard?category=bullet")).flatMap(_.as[Leaderboard])
      rapid   <- service.run(Request[IO](Method.GET, uri"/leaderboard?category=rapid")).flatMap(_.as[Leaderboard])
    yield
      val ranks = profileRanks(profile)
      assertEquals(ranks, Map("bullet" -> Some(1), "blitz" -> Some(2), "rapid" -> None))
      // The contract is not "some plausible number" but "the same number the board shows", speed by speed.
      assertEquals(ranks("blitz"), boardRankOf(blitz, "bot", "alice"))
      assertEquals(ranks("bullet"), boardRankOf(bullet, "bot", "alice"))
      assertEquals(ranks("rapid"), boardRankOf(rapid, "bot", "alice"), "off the board on both surfaces alike")

  test("equal ordering values still give every profile exactly its own board row (#333)"):
    // Three bots on ONE conservative estimate (1500): 1700 − 2·100, 1600 − 2·50, and a second 1600/50. The board
    // separates them by deviation and then by name; a profile that ranked by its own rule would hand two of them the
    // same place, or a place the board gives to someone else.
    val tied = List(
      LeaderboardEntry("acme", "wide", 1700.0, 100.0, onLadder = true, ResultTally(8, 0, 2)),
      LeaderboardEntry("acme", "zed", 1600.0, 50.0, onLadder = true, ResultTally(6, 0, 4)),
      LeaderboardEntry("acme", "amy", 1600.0, 50.0, onLadder = true, ResultTally(6, 0, 4))
    )
    val service = app(
      bots = tied.map(entry => (entry.team, entry.name) -> BotRating(onLadder = true, None)).toMap,
      board = BoardFixture(entries = tied),
      profiles = ProfileFixture(
        ratings = tied
          .map(entry =>
            RatedIdentity.Bot(entry.team, entry.name) -> Map(
              RatingCategory.Blitz -> Glicko(entry.rating, entry.rd, 0.06)
            )
          )
          .toMap
      )
    )
    for
      board    <- service.run(Request[IO](Method.GET, uri"/leaderboard")).flatMap(_.as[Leaderboard])
      profiles <- tied.traverse: entry =>
        service
          .run(Request[IO](Method.GET, uri"/bots/acme" / entry.name))
          .flatMap(_.as[Json])
          .map(profile => entry.name -> profileRanks(profile)("blitz"))
    yield
      assertEquals(board.leaders.map(_.name), List("amy", "zed", "wide"), "smaller deviation, then name")
      assertEquals(profiles.toMap, Map("amy" -> Some(1), "zed" -> Some(2), "wide" -> Some(3)))
      profiles.foreach((name, rank) => assertEquals(rank, boardRankOf(board, "bot", name), name))

  test("a player profile reports its row on the players board, not on the bots or the merged one (#333)"):
    val settled = UserAccount("0197f0a0-0000-7000-8000-000000000333", "SwiftRook7", at, Some(at), isActive = true)
    val fresh   = UserAccount("0197f0a0-0000-7000-8000-000000000334", "Provisional1", at, Some(at), isActive = true)
    val service = app(
      board = BoardFixture(
        // Two bots sit above every account on the shared scale: on the merged board SwiftRook7 is fourth.
        entries = List(
          LeaderboardEntry("acme", "alice", 1900.0, 50.0, onLadder = true, ResultTally(30, 2, 10)),
          LeaderboardEntry("acme", "bob", 1850.0, 50.0, onLadder = true, ResultTally(10, 2, 30))
        ),
        players = PlayerLeaderboardEntry("KeenKnight2", 1700.0, 60.0, ResultTally(12, 0, 3)) :: playerEntries
      ),
      profiles = ProfileFixture(
        accounts = List(settled, fresh),
        ratings = Map(
          RatedIdentity.User(settled.id) -> Map(RatingCategory.Blitz -> Glicko(1600.0, 90.0, 0.06)),
          RatedIdentity.User(fresh.id)   -> Map(RatingCategory.Blitz -> Glicko(1900.0, 300.0, 0.06))
        )
      )
    )
    for
      // Lower-cased on purpose: the place must survive the case-insensitive lookup the route already allows.
      ranked   <- service.run(Request[IO](Method.GET, uri"/players/by-nickname/swiftrook7")).flatMap(_.as[Json])
      unranked <- service.run(Request[IO](Method.GET, uri"/players/by-nickname/Provisional1")).flatMap(_.as[Json])
      players  <- service.run(Request[IO](Method.GET, uri"/leaderboard?kind=players")).flatMap(_.as[Leaderboard])
      all      <- service.run(Request[IO](Method.GET, uri"/leaderboard?kind=all")).flatMap(_.as[Leaderboard])
    yield
      assertEquals(profileRanks(ranked), Map("blitz" -> Some(2)))
      assertEquals(profileRanks(ranked)("blitz"), boardRankOf(players, "player", "SwiftRook7"))
      assertEquals(boardRankOf(all, "player", "SwiftRook7"), Some(4), "the merged board is a different list")
      assertEquals(profileRanks(unranked), Map("blitz" -> None), "a provisional account has a rating and no place")
      assertEquals(boardRankOf(players, "player", "Provisional1"), None)

  test("?kind=all re-limits the merged board to MaxBoardSize, returning the true top N across populations (#289)"):
    // Produce MaxBoardSize + 1 entries per population: the merged board must be MaxBoardSize, not 2*(MaxBoardSize+1).
    // Use very high ratings for bots and slightly lower for players, so the top board is interleaved.
    val n     = LeaderboardStore.MaxBoardSize + 1
    val botEs =
      (1 to n).toList.map(i => LeaderboardEntry("x", s"b$i", 2000.0 - i, 50.0, onLadder = true, ResultTally.Empty))
    val playerEs = (1 to n).toList.map(i => PlayerLeaderboardEntry(s"p$i", 2000.5 - i, 50.0, ResultTally.Empty))
    val service  = app(board = BoardFixture(entries = botEs, players = playerEs))
    service.run(Request[IO](Method.GET, uri"/leaderboard?kind=all")).flatMap(_.as[Leaderboard]).map { board =>
      assertEquals(
        board.leaders.length,
        LeaderboardStore.MaxBoardSize,
        s"merged ?kind=all must be capped at MaxBoardSize (${LeaderboardStore.MaxBoardSize}), not 2*(MaxBoardSize+1)"
      )
      assertEquals(
        board.leaders.map(_.rank),
        (1 to LeaderboardStore.MaxBoardSize).toList,
        "ranks are contiguous from 1"
      )
    }

  // ── Versioned snapshot read contract (#150) ──────────────────────────────────

  private val sampleSnapshot = RatingSnapshot(
    category = "blitz",
    epoch = 1,
    anchorSetVersion = "v1.0",
    cutoff = at,
    computedAt = at,
    isCurrent = true,
    leaders = List(
      LeaderRow(
        rank = 1,
        kind = "bot",
        team = Some("aws"),
        name = "hunter-v30",
        rating = 2905.89,
        rd = 50.0,
        onLadder = true,
        games = 100,
        wins = 90,
        draws = 5,
        losses = 5,
        domain = Some("competitive"),
        algorithm = Some("glicko2"),
        epoch = Some(1),
        orderingValue = Some(2805.89),
        orderingRule = Some("conservative-rating"),
        ciLow = Some(2807.9),
        ciHigh = Some(3003.9)
      ),
      LeaderRow(
        rank = 2,
        kind = "bot",
        team = Some("anchor"),
        name = "greedy",
        rating = 1390.0,
        rd = 45.0,
        onLadder = true,
        games = 200,
        wins = 100,
        draws = 20,
        losses = 80,
        domain = Some("competitive"),
        algorithm = Some("glicko2"),
        epoch = Some(1),
        orderingValue = Some(1300.0),
        orderingRule = Some("conservative-rating"),
        ciLow = Some(1301.8),
        ciHigh = Some(1478.2)
      )
    )
  )

  test("GET /leaderboard serves versioned metadata while preserving competitive Glicko-2 ratings (#150)"):
    val liveCutoff   = at.plusSeconds(3600)
    val liveComputed = at.plusSeconds(7200)
    val service      = app(
      bots = Map(("aws", "hunter-v30") -> BotRating(onLadder = true, None)),
      board = BoardFixture(
        entries = List(LeaderboardEntry("aws", "hunter-v30", 2905.89, 50.0, onLadder = true, ResultTally(90, 5, 5)))
      ),
      snapshots = SnapshotFixture(
        snapshots = Map(RatingCategory.Blitz -> sampleSnapshot),
        liveCutoffs = Map(RatingCategory.Blitz -> (Some(liveCutoff), Some(liveComputed)))
      )
    )
    service.run(Request[IO](Method.GET, uri"/leaderboard")).flatMap(_.as[Leaderboard]).map { board =>
      assertEquals(board.category, "blitz")
      assertEquals(board.epoch, Some(1))
      assertEquals(board.anchorSetVersion, Some("v1.0"))
      assertEquals(board.cutoff, Some(liveCutoff), "cutoff should prefer live provenance over snapshot cutoff")
      assertEquals(
        board.computedAt,
        Some(liveComputed),
        "computedAt should prefer live provenance over snapshot computedAt"
      )
      assertEquals(board.leaders.map(_.name), List("hunter-v30"))
      val hunter = board.leaders.head
      assertEquals(hunter.team, Some("aws"))
      assertEquals(hunter.rating, 2905.89, "competitive Glicko-2 rating preserved")
      assertEquals(hunter.rd, 50.0)
      assertEquals(hunter.domain, Some("competitive"))
      assertEquals(hunter.algorithm, Some("glicko2"))
      assertEquals(hunter.epoch, Some(1))
      assertEquals(hunter.orderingValue, Some(Glicko2.conservativeRating(2905.89, 50.0)))
      assertEquals(hunter.orderingRule, Some("conservative-rating"))
      assertEquals(hunter.onLadder, true)
      assertEquals((hunter.games, hunter.wins, hunter.draws, hunter.losses), (100, 90, 5, 5))
    }

  test("GET /players/by-nickname/{nick} serves versioned training estimates isolated from competitive ratings (#150)"):
    val account     = UserAccount("0197f0a0-0000-7000-8000-000000000249", "SwiftRook7", at, Some(at), isActive = true)
    val me          = Principal.User(account.id).externalId
    val trainingMap = Map(
      account.id -> Map(
        RatingCategory.Blitz -> TrainingState(
          rating = 1580.0,
          deviation = 75.0,
          volatility = 0.06,
          games = 25,
          wins = 15,
          draws = 3,
          losses = 7,
          updatedAt = Some(at),
          computedAt = Some(at.plusSeconds(3600))
        )
      )
    )
    val service = app(
      profiles = ProfileFixture(
        accounts = List(account),
        ratings = Map(RatedIdentity.User(account.id) -> Map(RatingCategory.Blitz -> Glicko(1600.0, 90.0, 0.06))),
        categoryTallies = Map(me -> Map(RatingCategory.Blitz -> ResultTally(9, 1, 5))),
        training = trainingMap
      )
    )
    service
      .run(Request[IO](Method.GET, uri"/players/by-nickname/SwiftRook7"))
      .flatMap(_.as[PlayerProfile])
      .map { profile =>
        assertEquals(profile.rating, 1600.0, "competitive rating intact")
        assertEquals(profile.training.size, 1)
        val blitzTrain = profile.training.head
        assertEquals(blitzTrain.category, "blitz")
        assertEquals(blitzTrain.rating, 1580.0)
        assertEquals(blitzTrain.rd, 75.0)
        assertEquals(blitzTrain.provisional, false)
        assertEquals(blitzTrain.domain, "training")
        assertEquals(blitzTrain.algorithm, "glicko2")
        assertEquals(blitzTrain.algorithmVersion, "v1")
        assertEquals(blitzTrain.epoch, 1)
        assertEquals(blitzTrain.intervalCalculation, "rating ± 1.96 · rd (95% confidence interval)")
        assertEquals(blitzTrain.cutoff, Some(at))
        assertEquals(blitzTrain.computedAt, Some(at.plusSeconds(3600)))
        assertEquals((blitzTrain.games, blitzTrain.wins, blitzTrain.draws, blitzTrain.losses), (25, 15, 3, 7))
        assertEquals(blitzTrain.ciLow, ((1580.0 - 1.96 * 75.0) * 10).round / 10.0)
        assertEquals(blitzTrain.ciHigh, ((1580.0 + 1.96 * 75.0) * 10).round / 10.0)
      }

  test("GET /bots/{team}/{name} serves competitive ratings without leaking internal anchored strength report (#150)"):
    val service = app(
      bots = Map(("aws", "hunter-v30") -> BotRating(onLadder = true, None)),
      profiles = ProfileFixture(
        ratings =
          Map(RatedIdentity.Bot("aws", "hunter-v30") -> Map(RatingCategory.Blitz -> Glicko(1650.0, 95.0, 0.058)))
      ),
      snapshots = SnapshotFixture(
        snapshots = Map(RatingCategory.Blitz -> sampleSnapshot)
      )
    )
    for
      resp    <- service.run(Request[IO](Method.GET, uri"/bots/aws/hunter-v30"))
      profile <- resp.as[BotProfile]
      json    <- resp.as[Json]
    yield
      assertEquals(profile.rating, 1650.0)
      assertEquals(profile.rd, 95.0)
      assert(!json.asObject.exists(_.contains("strength")), "strength report must remain internal")

  test("GET /leaderboard/snapshots endpoints list and retrieve versioned snapshots (#150)"):
    val historicalSnapshot = sampleSnapshot.copy(
      cutoff = at.minusSeconds(86400),
      isCurrent = false
    )
    val service = app(
      snapshots = SnapshotFixture(
        snapshots = Map(RatingCategory.Blitz -> sampleSnapshot),
        snapshotHistory = List(historicalSnapshot)
      )
    )
    val histCutoff = historicalSnapshot.cutoff.toString
    val histUri    = org.http4s.Uri.unsafeFromString(s"/leaderboard/snapshots/blitz/1/$histCutoff")
    val missingUri = org.http4s.Uri.unsafeFromString("/leaderboard/snapshots/blitz/1/2020-01-01T00:00:00Z")
    val badEpUri   = org.http4s.Uri.unsafeFromString("/leaderboard/snapshots/blitz/notanint/2026-10-01T00:00:00Z")
    val badCutUri  = org.http4s.Uri.unsafeFromString("/leaderboard/snapshots/blitz/1/notaninstant")
    val badCatHUri = org.http4s.Uri.unsafeFromString("/leaderboard/snapshots/invalid/1/2026-10-01T00:00:00Z")
    for
      listResp   <- service.run(Request[IO](Method.GET, uri"/leaderboard/snapshots?category=blitz"))
      summaries  <- listResp.as[List[RatingSnapshotSummary]]
      latestResp <- service.run(Request[IO](Method.GET, uri"/leaderboard/snapshots/blitz/latest"))
      latestSnap <- latestResp.as[RatingSnapshot]
      histResp   <- service.run(Request[IO](Method.GET, histUri))
      histSnap   <- histResp.as[RatingSnapshot]
      badCatResp <- service.run(Request[IO](Method.GET, uri"/leaderboard/snapshots/invalid/latest"))
      missingLat <- service.run(Request[IO](Method.GET, uri"/leaderboard/snapshots/rapid/latest"))
      badListCat <- service.run(Request[IO](Method.GET, uri"/leaderboard/snapshots?category=invalid"))
      badEpoch   <- service.run(Request[IO](Method.GET, badEpUri))
      badCutoff  <- service.run(Request[IO](Method.GET, badCutUri))
      badHistCat <- service.run(Request[IO](Method.GET, badCatHUri))
      missingH   <- service.run(Request[IO](Method.GET, missingUri))
    yield
      assertEquals(summaries.size, 2)
      assertEquals(latestSnap.isCurrent, true)
      assertEquals(latestSnap.leaders.size, 2)
      assertEquals(histSnap.isCurrent, false)
      assertEquals(badCatResp.status, Status.BadRequest)
      assertEquals(missingLat.status, Status.NotFound)
      assertEquals(badListCat.status, Status.BadRequest)
      assertEquals(badEpoch.status, Status.BadRequest)
      assertEquals(badCutoff.status, Status.BadRequest)
      assertEquals(badHistCat.status, Status.BadRequest)
      assertEquals(missingH.status, Status.NotFound)

  test("leaderboards, snapshots, and public profiles forbid caching, including error responses"):
    val account    = UserAccount("0197f0a0-0000-7000-8000-000000000249", "SwiftRook7", at, Some(at), isActive = true)
    val historical = sampleSnapshot.copy(cutoff = at.minusSeconds(86400), isCurrent = false)
    val service    = app(
      bots = Map(("acme", "alice") -> BotRating(onLadder = true, None)),
      profiles = ProfileFixture(accounts = List(account)),
      snapshots = SnapshotFixture(
        snapshots = Map(RatingCategory.Blitz -> sampleSnapshot),
        snapshotHistory = List(historical)
      )
    )
    val currentSnapshot = Uri.unsafeFromString(s"/leaderboard/snapshots/blitz/1/${sampleSnapshot.cutoff}")
    val oldSnapshot     = Uri.unsafeFromString(s"/leaderboard/snapshots/blitz/1/${historical.cutoff}")
    val cases           = List(
      uri"/leaderboard"                                              -> Status.Ok,
      uri"/leaderboard?kind=players"                                 -> Status.Ok,
      uri"/leaderboard?kind=all&category=blitz"                      -> Status.Ok,
      uri"/leaderboard?kind=invalid"                                 -> Status.BadRequest,
      uri"/leaderboard?category=invalid"                             -> Status.BadRequest,
      uri"/leaderboard/snapshots?category=blitz"                     -> Status.Ok,
      uri"/leaderboard/snapshots?category=blitz&epoch=1"             -> Status.Ok,
      uri"/leaderboard/snapshots?category=invalid"                   -> Status.BadRequest,
      uri"/leaderboard/snapshots?epoch=invalid"                      -> Status.BadRequest,
      uri"/leaderboard/snapshots/blitz/latest"                       -> Status.Ok,
      uri"/leaderboard/snapshots/rapid/latest"                       -> Status.NotFound,
      uri"/leaderboard/snapshots/invalid/latest"                     -> Status.BadRequest,
      currentSnapshot                                                -> Status.Ok,
      oldSnapshot                                                    -> Status.Ok,
      uri"/leaderboard/snapshots/blitz/1/2020-01-01T00:00:00Z"       -> Status.NotFound,
      uri"/leaderboard/snapshots/invalid/1/2020-01-01T00:00:00Z"     -> Status.BadRequest,
      uri"/leaderboard/snapshots/blitz/invalid/2020-01-01T00:00:00Z" -> Status.BadRequest,
      uri"/leaderboard/snapshots/blitz/1/invalid"                    -> Status.BadRequest,
      uri"/bots/acme/alice"                                          -> Status.Ok,
      uri"/bots/acme/missing"                                        -> Status.NotFound,
      uri"/players/by-nickname/SwiftRook7"                           -> Status.Ok,
      uri"/players/by-nickname/MissingPlayer"                        -> Status.NotFound
    )
    cases.traverse_ { (target, status) =>
      service.run(Request[IO](Method.GET, target)).map { resp =>
        assertEquals(resp.status, status, target.renderString)
        assertEquals(resp.headers.get[`Cache-Control`].map(_.value), Some("no-store"), target.renderString)
      }
    }

  test("LeaderboardStore default trait implementations (#150)"):
    val defaultStore = new dicechess.play.store.LeaderboardStore:
      def leaderboard(c: dicechess.play.core.RatingCategory, m: Double, l: Int)       = IO.pure(Nil)
      def playerLeaderboard(c: dicechess.play.core.RatingCategory, m: Double, l: Int) = IO.pure(Nil)
      def categoryTalliesFor(e: String)                                               = IO.pure(Map.empty)
      def totalGamesFor(e: String)                                                    = IO.pure(0)
    for
      latest <- defaultStore.latestBotStrengthSnapshot(dicechess.play.core.RatingCategory.Blitz)
      atSnap <- defaultStore.botStrengthSnapshotAt(dicechess.play.core.RatingCategory.Blitz, 1, at)
      list   <- defaultStore.listBotStrengthSnapshots(dicechess.play.core.RatingCategory.Blitz)
      saved  <- defaultStore.saveBotStrengthSnapshot(dicechess.play.core.RatingCategory.Blitz, 1, "v1", at, Nil)
    yield
      assertEquals(latest, None)
      assertEquals(atSnap, None)
      assertEquals(list, Nil)
      assertEquals(saved, dicechess.play.store.LeaderboardStore.SnapshotSaveResult(0L, false))

  test("GET /leaderboard/snapshots returns 400 for invalid non-integer epoch"):
    val service = app()
    service.run(Request[IO](Method.GET, uri"/leaderboard/snapshots?epoch=not-a-number")).map { resp =>
      assertEquals(resp.status, Status.BadRequest)
    }

  test("LeaderRow preserves 'team: null' for players and omits empty snapshot metadata in raw JSON"):
    import io.circe.syntax.*
    val botRow = LeaderboardRoutes.botRow(
      LeaderboardEntry("acme", "bot1", 1600.0, 50.0, onLadder = true, ResultTally.Empty),
      snapshotEpoch = None
    )
    val playerRow =
      LeaderboardRoutes.playerRow(
        PlayerLeaderboardEntry("Player1", 1550.0, 60.0, ResultTally.Empty),
        snapshotEpoch = None
      )

    val botJson    = botRow.asJson.noSpaces
    val playerJson = playerRow.asJson.noSpaces

    assert(botJson.contains("\"team\":\"acme\""), "bot row must contain team")
    assert(playerJson.contains("\"team\":null"), "player row must retain 'team: null' for API consumers")
    assert(!botJson.contains("\"epoch\""), "unset epoch must be omitted")
    assert(!playerJson.contains("\"epoch\""), "unset epoch must be omitted")
    assert(!botJson.contains("\"domain\""), "unset domain must be omitted")
