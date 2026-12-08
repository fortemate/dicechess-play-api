package dicechess.play.store

import cats.effect.IO
import cats.syntax.all.*
import dicechess.play.core.*
import dicechess.play.game.EngineOps
import dicechess.play.ingest.PlaysiteIngest
import dicechess.play.rating.{RatingSnapshot, RatingSnapshotSummary}
import java.util.UUID
import scala.annotation.unused
import io.circe.generic.semiauto.deriveCodec
import io.circe.syntax.*
import io.circe.{Codec, Decoder, Encoder, Json, JsonObject, KeyDecoder, KeyEncoder}

/** One completed turn, recorded for the analytics handoff: the dice that were rolled and the UCI micro-moves played
  * (empty for a forced pass). `fenAfter` is the position after the turn, so the replay gate can cross-check.
  */
final case class TurnRecord(
    turnNumber: Long,
    activeColor: String, // "w" | "b"
    dice: List[Int],
    moves: List[String],
    fenAfter: String,
    thinkingTimeMs: Option[Long] = None,
    labChoice: Option[LaboratoryProtocol.HistoryChoice] = None
)

object TurnRecord:
  /** The snake_case turn shape shared by every history representation that leaves the operational storage codec below:
    * analytics' `PlaysiteIngest.turn` and the play-owned `GameArchive` (#177). One field list, so the two projections
    * cannot silently drift apart.
    */
  private[play] def json(record: TurnRecord): JsonObject =
    JsonObject(
      "turn_number"      -> record.turnNumber.asJson,
      "active_color"     -> record.activeColor.asJson,
      "dice"             -> record.dice.asJson,
      "moves"            -> record.moves.asJson,
      "fen_after"        -> record.fenAfter.asJson,
      "thinking_time_ms" -> record.thinkingTimeMs.asJson
    )

/** A durable snapshot of a game — everything needed to (a) resume the room after a restart and (b) hand the finished
  * game to analytics. Written before each event is broadcast, so any state a player has seen survives a crash.
  *
  * Includes the secrets a live game cannot run without: the per-seat join tokens (players must be able to reconnect
  * after a restart) and the dice server seed (the room must keep rolling the committed sequence, and reveal it at the
  * end). The store is private-side infrastructure — these never leave the server.
  */
final case class GameSnapshot(
    version: Long,
    dfen: String, // carries the pending dice pool while a turn is in flight
    players: Map[Seat, Principal],
    seatTokens: Map[Seat, String],
    serverSeed: String, // hex; SHA-256 of its bytes is the published commit
    clientSeeds: Map[Seat, String],
    started: Boolean,
    ply: Long,
    pending: Boolean,
    status: GameStatus,
    timeControl: TimeControl,
    remainingMs: Map[Seat, Long],
    lastRoll: List[Int],
    turns: Vector[TurnRecord],
    // Wall-clock creation time — carried into the analytics handoff as `started_at`. Optional so snapshots written
    // before this field existed still decode.
    createdAtEpochMs: Option[Long] = None,
    // Decided once at creation from both participants' identities (see GameRegistry.isRated); never recomputed.
    // Option, NOT a bare `Boolean = false` default: circe's generic derivation only falls back to `None` for a
    // MISSING key on an Option field (decodeOption's own special case) — a defaulted non-Option field still fails
    // to decode with "Missing required field" when the key is absent, which would have discarded every
    // pre-existing active game as corrupt on the next resume. Callers resolve this to a definite Boolean
    // (`GameRoom.restore`), defaulting a missing value to `false` — correct, since it predates the concept.
    rated: Option[Boolean] = None,
    // Whether the ladder scheduler started this game (#190) — the only marker distinguishing that from a direct
    // challenge, which is what keeps a casual timeout from ever tripping ladder auto-park. Same `Option` story as
    // `rated` immediately above, for the same reason: a pre-existing row from before this field existed has no
    // key at all, and a defaulted non-`Option` field fails to decode ("Missing required field") rather than
    // falling back, which would discard every active game as corrupt on the next resume. Resolved to a definite
    // `false` in `GameRoom.restore`, exactly like `rated`.
    ladder: Option[Boolean] = None,
    // Originating surface of the game (ADR-005, #44, #45, #47). Option with None default so pre-existing snapshots
    // without this field continue to decode cleanly.
    origin: Option[GameOrigin] = None,
    // The eligibility classification decided at creation (#146, `RatingPolicy.classify`): what was asked for, which
    // rating namespace the game may move, and the policy version that decided. Same `Option`/absent-key story as
    // `rated` above: a snapshot from before these fields existed has no key, and the store's projection writes such a
    // row as `rating_domain = 'legacy'`, policy version 0 — unknown is recorded as unknown, never inferred.
    ratedRequested: Option[Boolean] = None,
    ratingDomain: Option[RatingDomain] = None,
    ratingPolicyVersion: Option[Int] = None,
    // Whether a draw offer is currently pending (#327). `None` when no offer is pending.
    pendingDrawOffer: Option[Seat] = None,
    // The seat that last offered a draw, for the alternation anti-spam rule (#327).
    lastDrawOfferer: Option[Seat] = None,
    variant: Option[LaboratoryProtocol.VariantIdentity] = None,
    lab: Option[LaboratoryStorage.State] = None,
    // The join gate of a game by link created with `awaitJoins` (#334). Absent for every other game, and omitted from
    // the stored JSON then, so their snapshots keep their exact shape.
    invitation: Option[InvitationGate] = None,
    gameRules: Option[GameRules] = None
):
  /** Absence is resolved only by this known legacy storage shape, never by a new laboratory creation request. */
  def effectiveVariant: LaboratoryProtocol.VariantIdentity = variant.getOrElse(LaboratoryProtocol.Classic)

  /** Ordinary projections exclude the isolated laboratory protocol and its turn history. */
  def isClassic: Boolean = effectiveVariant == LaboratoryProtocol.Classic && lab.isEmpty &&
    turns.forall(_.labChoice.isEmpty)

  def initialDfen: String = gameRules.fold(EngineOps.InitialDfen)(_.initialDfen)

  private[store] def validateGameRules: Either[String, Unit] =
    gameRules.traverse_ { rules =>
      val bots            = players.values.count(_.isInstanceOf[Principal.Bot])
      val supportedOrigin = origin.exists:
        case GameOrigin.Direct  => bots == 0
        case GameOrigin.Catalog => players.size == 2 && bots == 1
        case _                  => false
      for
        _ <- Either.cond(
          isClassic && supportedOrigin && !rated.contains(true) && !ladder.contains(true) &&
            ratingDomain.forall(_ == RatingDomain.Casual),
          (),
          "game rules require a casual friend or catalog game"
        )
        _ <- Either.cond(version != 0 || dfen == rules.initialDfen, (), "game rules and starting position disagree")
        _ <- rules.engineConfig
      yield ()
    }

  def ended: Boolean = status match
    case GameStatus.Ended(_) => true
    case GameStatus.Active   => false

  /** The origin this snapshot is recorded under, resolved to a definite value (ADR-005, #47). A row written before
    * origin tracking has no key: a ladder game is still recognisable by its `ladder` flag, and everything else is
    * honestly `Legacy`. This is THE resolution rule — `GameRoom.restore`, `PgGameStore.save`'s column projection and
    * the V5 backfill all apply it, so a legacy record decodes to the same explicit default everywhere.
    */
  def effectiveOrigin: GameOrigin =
    origin.getOrElse(if ladder.contains(true) then GameOrigin.Ladder else GameOrigin.Legacy)

object GameSnapshot:
  // Private storage codecs (NOT the public wire): reuse the protocol's shapes where they exist, and encode
  // seat-keyed maps by case name so a snapshot stays readable in psql.
  import dicechess.play.wire.Codecs.given
  import dicechess.play.wire.LaboratoryCodecs
  import dicechess.play.wire.LaboratoryCodecs.given

  private given KeyEncoder[Seat] = KeyEncoder.encodeKeyString.contramap(_.toString)
  private given KeyDecoder[Seat] = KeyDecoder.instance(s => Seat.values.find(_.toString == s))

  private val turnCodec: Codec[TurnRecord]          = deriveCodec
  given LaboratoryCodecs.ValidatedCodec[TurnRecord] = LaboratoryCodecs.checked(
    Codec.from(
      turnCodec,
      Encoder.instance(t => turnCodec(t).mapObject(obj => if t.labChoice.isEmpty then obj.remove("labChoice") else obj))
    )
  )(LaboratoryStorage.validateTurnRecord)

  private val snapshotCodec: Codec[GameSnapshot]      = deriveCodec
  given LaboratoryCodecs.ValidatedCodec[GameSnapshot] = LaboratoryCodecs.checked(
    Codec.from(
      Decoder.instance(c =>
        for
          snapshot <- snapshotCodec(c)
          _        <-
            if c.value.asObject.exists(_.contains("variant")) then
              c.get[LaboratoryProtocol.VariantIdentity]("variant").void
            else Right(())
          _ <-
            if c.value.asObject.exists(_.contains("lab")) then c.get[LaboratoryStorage.State]("lab").void
            else Right(())
          _ <-
            if c.value.asObject.exists(_.contains("gameRules")) then c.get[GameRules]("gameRules").void
            else Right(())
        yield snapshot
      ),
      Encoder.instance(s =>
        snapshotCodec(s).mapObject { obj =>
          val withVariant    = if s.variant.isEmpty then obj.remove("variant") else obj
          val withLab        = if s.lab.isEmpty then withVariant.remove("lab") else withVariant
          val withInvitation = if s.invitation.isEmpty then withLab.remove("invitation") else withLab
          if s.gameRules.isEmpty then withInvitation.remove("gameRules") else withInvitation
        }
      )
    )
  )(snapshot => LaboratoryStorage.validateSnapshot(snapshot).flatTap(_.validateGameRules))

/** The join gate of a game by link (#334), stored with the game so that a restart resumes the wait with its original
  * deadline, which never moves. `phase` is `AwaitingJoins` until both seats have connected, then `Active`; a game that
  * ends while still waiting records `Aborted`.
  */
final case class InvitationGate(phase: RematchStartupPhase, joinDeadlineAtEpochMs: Long)

object InvitationGate:
  given Codec[InvitationGate] = Codec.from(
    Decoder.instance(c =>
      for
        stored <- c.get[String]("phase")
        phase  <- RematchStartupPhase.values
          .find(_.stored == stored)
          .toRight(io.circe.DecodingFailure(s"invalid invitation phase: $stored", c.history))
        deadline <- c.get[Long]("joinDeadlineAtEpochMs")
      yield InvitationGate(phase, deadline)
    ),
    Encoder.instance(gate =>
      Json.obj("phase" -> gate.phase.stored.asJson, "joinDeadlineAtEpochMs" -> gate.joinDeadlineAtEpochMs.asJson)
    )
  )

/** Persistence seam for game snapshots. `save` upserts by game id; `loadActive` returns every game to resume on boot.
  */
trait GameStore:
  def save(id: GameId, snapshot: GameSnapshot): IO[Unit]
  def loadActive: IO[List[(GameId, GameSnapshot)]]

  /** Whether a successful `save` means the snapshot survives a process restart (ADR-005 §7, #47). The showcase table
    * requires it: `GameRegistry` refuses to create a showcase room over a store that answers `false`, so the table can
    * never silently fall back to in-memory play. `false` by default — a store has to positively claim durability, and a
    * store that forgot to is treated as the unsafe kind rather than the safe one.
    */
  def durable: Boolean = false

object GameStore:
  /** In-memory mode: no persistence (local dev / tests without a database). Games die with the process. */
  val noop: GameStore = new GameStore:
    def save(id: GameId, snapshot: GameSnapshot): IO[Unit] = IO.unit
    def loadActive: IO[List[(GameId, GameSnapshot)]]       = IO.pure(Nil)

/** One archived game as read back from `play.game_archive` (#177): the sanitized payload `GameArchive.payload` wrote,
  * plus the columns stored beside it — when it was written (needed by `GET /games/{id}/history`, #178, to answer
  * `finishedAt`), and since V5 (#47) the game's origin and whether its outcome is a sporting result. The latter two are
  * also inside the payload; the columns exist so a reader can filter without decoding JSON.
  */
final case class ArchivedGame(
    payload: Json,
    finishedAt: java.time.Instant,
    origin: GameOrigin = GameOrigin.Legacy,
    sportingEligible: Boolean = true
)

/** One batch of the archive backfill (#199): how far the cursor advanced and what happened to the rows it scanned.
  *
  * `lastId` is the cursor for the NEXT batch — the highest `game_id` this batch looked at, whether or not it could be
  * converted. That is the point: a row that is scanned but legitimately not inserted (an unparseable snapshot, or
  * `GameArchive.payload` returning `None` for an aborted game) must not be re-selected forever, which is exactly what a
  * plain `WHERE NOT EXISTS ... LIMIT n` loop would do. `scanned == 0` means the walk is finished.
  */
final case class ArchiveBackfillBatch(lastId: Option[GameId], scanned: Int, inserted: Int, skipped: Int)

/** Read seam for the durable game-history archive (#177): a point lookup by id — there is no listing surface, per
  * `GameArchive`'s own doc. Postgres only, like `GameResultsStore`: `game_archive` doesn't exist without persistence,
  * so `GET /games/{id}/history` (#178) is simply not mounted in that mode, same idiom as the leaderboard.
  */
trait GameArchiveStore:
  def archiveFor(id: GameId): IO[Option[ArchivedGame]]

  /** One keyset-paginated batch of the one-off backfill (#199): ended games that still have a snapshot but no archive
    * row (everything finished before #177 reached production) get the row they would have been written at game end.
    *
    * Ordered by `game_id` and resumed from `after`, NOT re-querying `NOT EXISTS` from the start each time — see
    * [[ArchiveBackfillBatch]] for why a row this cannot convert would otherwise loop forever.
    *
    * The payload comes from `GameArchive.payload`, the very same pure function the live write path uses, so a
    * backfilled row is indistinguishable from a natively written one. `finished_at`, however, is passed EXPLICITLY from
    * `game_results.finished_at` (falling back to `games.updated_at`): the column's own `DEFAULT now()` is right for a
    * game that just ended and badly wrong for a backfill, and `GET /games/{id}/history` serves that field straight to
    * the replay page.
    */
  def backfillArchive(after: Option[GameId], limit: Int): IO[ArchiveBackfillBatch]

/** What one retention batch removed, and what it deliberately did not (#179).
  *
  * `retainedUnarchived` is the safety valve made visible: an ended, non-aborted game whose history is NOT in
  * `game_archive` is never pruned, because its snapshot is then the only copy of that history — the exact loss #199 had
  * to repair. Such a row would otherwise be deleted silently, so it is counted and logged instead.
  *
  * '''`retainedUnarchived` is only populated on a terminal batch''' — one where nothing was removed, i.e. `!
  * removedAnything`. It is a whole-table aggregate with no `LIMIT`, and the only consumer (`Retention.drain`) reads it
  * exclusively from the last page, so computing it per page would scan the table once per page purely to discard the
  * result. On a page that DID remove rows the field is `0`, which means "not measured", not "none retained" — read it
  * only after the drain has finished.
  */
final case class RetentionSweep(
    outboxDeleted: Int,
    snapshotsDeleted: Int,
    clientReportsDeleted: Int,
    retainedUnarchived: Int
):
  def removedAnything: Boolean = outboxDeleted > 0 || snapshotsDeleted > 0 || clientReportsDeleted > 0

/** Persistence seam for the retention pass (#179): the operational tables (`games` snapshots, delivered `outbox` and
  * `client_reports` rows) stop growing forever once `game_archive` is the durable history record. Postgres only, like
  * the other projections — there is nothing to prune in the in-memory mode.
  *
  * Explicitly NOT pruned, ever: `game_archive` (permanent by contract), `game_results` (the list/rating projection),
  * `bots`, `bot_webhooks`.
  */
trait RetentionStore:
  /** One bounded batch: delivered outbox and client-report rows older than `olderThan`, then the ended snapshots older
    * than it that are safe to drop. Client reports are pruned purely by delivery age — unlike snapshots they carry no
    * archive relationship, so no "history preserved elsewhere" check applies to them. Bounded so a crash mid-pass
    * leaves a consistent state and the next tick simply continues.
    */
  def pruneOnce(olderThan: java.time.Instant, limit: Int): IO[RetentionSweep]

/** A registered bot's ladder opt-in state (#100) and owner account (#253).
  */
final case class BotRating(
    onLadder: Boolean,
    ownerExternalId: Option[String]
)

object BotRating:
  /** A freshly registered bot's starting state: opted out of the ladder until explicitly turned on. */
  val initial: BotRating = BotRating(
    onLadder = false,
    ownerExternalId = None
  )

/** A registered bot's catalog opt-in state (ADR-0014): whether it is advertised to human players and its optional
  * one-line description. Returned by the open/close store methods, read back atomically so the caller sees exactly the
  * persisted state (no separate read a concurrent write could make stale).
  */
final case class BotCatalogState(openToHumans: Boolean, description: Option[String])

/** A registered bot's declared seating capacity (#189), together with the one policy flag that changes how that
  * capacity may be spent. Read as a unit because every decision needs both: how many games the author says the bot can
  * hold, and whether a human might turn up wanting one of those slots.
  */
final case class BotSeatPolicy(bot: Principal.Bot, maxConcurrentGames: Int, openToHumans: Boolean):

  /** How much of the declared capacity the **ladder** may occupy. A bot that is also open to humans keeps one slot
    * free, so a scheduler running every minute cannot make it permanently unplayable by a person — a regression the
    * ladder would otherwise introduce the moment per-bot limits exist.
    *
    * At `maxConcurrentGames = 1` there is nothing to reserve: the floor of 1 lets the ladder take the only slot, and
    * the human path answers "this bot is busy" instead. An explicit refusal is the better half of that trade; a
    * reservation here would instead mean a bot that declared 1 never plays a rated game again.
    */
  def ladderAllowance: Int = if openToHumans then math.max(1, maxConcurrentGames - 1) else maxConcurrentGames

object BotSeatPolicy:

  /** What a bot holds until it says otherwise. Deliberately not "unlimited": the whole point of #189 is that silence
    * must select the conservative policy, since the authors who most need the limit are the ones who never read about
    * it. Raising it is one call to `POST /bot/capacity`.
    */
  val DefaultMaxConcurrentGames: Int = 1

  /** Sanity rail on a self-declared number, matching the `bots_max_concurrent_games_range` check in V12 — it stops one
    * row from claiming the whole ladder, and it is not an opinion about what hardware can do.
    */
  val MaxDeclarableConcurrentGames: Int = 32

  /** Whether a declared value is within the range the `bots` table will accept. Callers must check BEFORE writing: the
    * store surfaces an out-of-range value as a constraint violation, not as a `None`.
    */
  def isDeclarable(maxConcurrentGames: Int): Boolean =
    maxConcurrentGames >= DefaultMaxConcurrentGames && maxConcurrentGames <= MaxDeclarableConcurrentGames

/** Persistence seam for durable self-service bot identities (#70). Only token *hashes* cross this boundary — hashing
  * (and token minting) is the caller's job, so the store stays a dumb map from hash to identity.
  */
trait BotStore:
  /** Claim `(team, name)` with the given token hash. False when the identity is already taken. */
  /** @param owner
    *   the claiming account's `user:<uuid>` when a signed-in author registers the bot (#253) — written in the same
    *   INSERT, so a registration by an owner needs no follow-up claim. `None` leaves the bot unowned, which stays a
    *   first-class state: an anonymous author's bot works exactly as before.
    */
  def register(team: String, name: String, tokenHash: String, owner: Option[String] = None): IO[Boolean]

  /** Claim an existing registered bot for an account (#253). Idempotent for the current owner; see [[OwnerClaim]] for
    * why another account's bot is refused rather than taken over.
    */
  def claimOwner(team: String, name: String, ownerExternalId: String): IO[OwnerClaim]

  /** Release a bot the account owns, making it claimable again — the explicit half of an ownership transfer. `false`
    * when the caller does not own it (or it does not exist), so a wrong guess cannot un-own someone else's bot.
    */
  def releaseOwner(team: String, name: String, ownerExternalId: String): IO[Boolean]

  /** Every bot this account owns, best rating first. */
  def botsOwnedBy(ownerExternalId: String): IO[List[OwnedBot]]

  /** The registered identity a presented token's hash authenticates as, if any. */
  def authenticate(tokenHash: String): IO[Option[Principal.Bot]]

  /** Swap the identity's token hash (rotation: the old token stops authenticating immediately). False when no such
    * registered identity exists — the caller distinguishes registered bots from static/anonymous ones by this.
    */
  def rotate(team: String, name: String, newTokenHash: String): IO[Boolean]

  /** The registered bot's current rating-ladder state, or `None` if no such registered identity exists. */
  def ratingOf(team: String, name: String): IO[Option[BotRating]]

  /** Opt a registered bot in or out of the rating ladder, returning its resulting state. `None` if no such registered
    * identity exists — the caller distinguishes registered bots from static/anonymous ones by this, same as `rotate`.
    */
  def setOnLadder(team: String, name: String, onLadder: Boolean): IO[Option[BotRating]]

  /** Every registered bot currently opted into the rating ladder, each with its declared seating capacity — the pairing
    * scheduler's candidate pool (#102), read in one query because the scheduler needs the capacity of every candidate
    * before it can pick a pair (#189).
    */
  def onLadderCandidates: IO[List[BotSeatPolicy]]

  /** The registered bot's declared seating capacity, or `None` if no such registered identity exists — which is how
    * every caller distinguishes a registered bot from a static (`PLAY_BOT_TOKENS`) or anonymous one. Those have no row
    * and so no declaration: they are unbounded, and must stay that way (the house bot opposes every quickstart visitor
    * at once).
    */
  def seatPolicyOf(team: String, name: String): IO[Option[BotSeatPolicy]]

  /** Declare how many games this bot is willing to hold at once, returning its resulting policy. `None` if no such
    * registered identity, same as the other policy writes. The caller must have checked [[BotSeatPolicy.isDeclarable]]
    * first — an out-of-range value violates the table's check constraint.
    */
  def setMaxConcurrentGames(team: String, name: String, maxConcurrentGames: Int): IO[Option[BotSeatPolicy]]

  /** Open a registered bot to human catalog games, replacing its catalog description in the same write (ADR-0014).
    * `None` if no such registered identity; otherwise the resulting state, read back atomically.
    */
  def openToHumans(team: String, name: String, description: Option[String]): IO[Option[BotCatalogState]]

  /** Close a registered bot to human catalog games, leaving its description untouched (ADR-0014). `None` if no such
    * registered identity; otherwise the resulting state.
    */
  def closeToHumans(team: String, name: String): IO[Option[BotCatalogState]]

  /** Every registered bot currently open to human catalog games — the catalog's candidate pool (ADR-0014). */
  def openToHumansBots: IO[List[Principal.Bot]]

  /** The current declaration, including an empty state for a registered bot that has never published. */
  def botManifest(bot: Principal.Bot): IO[Option[BotManifestState]]

  /** Compare and replace one bot's declaration in the same transaction. */
  def replaceBotManifest(bot: Principal.Bot, expectedRevision: String, manifest: BotManifest): IO[BotManifestWrite]

object BotStore:
  /** In-memory mode (no `PLAY_DB_URL`): registration works for the process's lifetime — durability, like game
    * persistence, is what the database adds. Rating, catalog, capacity and declarations are keyed by identity so they
    * survive token rotation.
    */
  def inMemory: IO[BotStore] =
    (
      cats.effect.Ref.of[IO, Map[String, Principal.Bot]](Map.empty),
      cats.effect.Ref.of[IO, Map[(String, String), BotRating]](Map.empty),
      cats.effect.Ref.of[IO, Map[(String, String), (Boolean, Option[String])]](Map.empty),
      cats.effect.Ref.of[IO, Map[(String, String), Int]](Map.empty),
      cats.effect.Ref.of[IO, Map[Principal.Bot, BotManifestState]](Map.empty)
    ).mapN { (byHash, ratings, catalog, capacities, manifests) =>
      new InMemoryBotStore(byHash, ratings, catalog, capacities, manifests)
    }

  final private class InMemoryBotStore(
      byHash: cats.effect.Ref[IO, Map[String, Principal.Bot]],
      ratings: cats.effect.Ref[IO, Map[(String, String), BotRating]],
      catalog: cats.effect.Ref[IO, Map[(String, String), (Boolean, Option[String])]],
      capacities: cats.effect.Ref[IO, Map[(String, String), Int]],
      manifests: cats.effect.Ref[IO, Map[Principal.Bot, BotManifestState]]
  ) extends BotStore:
    def register(team: String, name: String, tokenHash: String, owner: Option[String]): IO[Boolean] =
      byHash
        .modify { bots =>
          if bots.values.exists(b => b.team == team && b.name == name) then (bots, false)
          else (bots.updated(tokenHash, Principal.Bot(team, name)), true)
        }
        .flatTap(claimed => seedBotState(team, name, owner).whenA(claimed))

    private def seedBotState(team: String, name: String, owner: Option[String]): IO[Unit] =
      ratings.update(_.updated((team, name), BotRating.initial.copy(ownerExternalId = owner))) *>
        catalog.update(_.updated((team, name), (false, None))) *>
        capacities.update(_.updated((team, name), BotSeatPolicy.DefaultMaxConcurrentGames)) *>
        manifests.update(_.updated(Principal.Bot(team, name), BotManifestState.empty))

    def botManifest(bot: Principal.Bot): IO[Option[BotManifestState]] = manifests.get.map(_.get(bot))

    def replaceBotManifest(bot: Principal.Bot, expectedRevision: String, manifest: BotManifest): IO[BotManifestWrite] =
      IO(UUID.randomUUID().toString).flatMap: revision =>
        manifests.modify: existing =>
          existing.get(bot) match
            case None          => (existing, BotManifestWrite.NotRegistered)
            case Some(current) =>
              current.replace(expectedRevision, revision, manifest) match
                case result @ BotManifestWrite.Accepted(next) => (existing.updated(bot, next), result)
                case result                                   => (existing, result)

    def authenticate(tokenHash: String): IO[Option[Principal.Bot]] = byHash.get.map(_.get(tokenHash))

    def rotate(team: String, name: String, newTokenHash: String): IO[Boolean] =
      byHash.modify { bots =>
        if bots.values.exists(b => b.team == team && b.name == name) then
          val cleared = bots.filterNot((_, b) => b.team == team && b.name == name)
          (cleared.updated(newTokenHash, Principal.Bot(team, name)), true)
        else (bots, false)
      }

    def ratingOf(team: String, name: String): IO[Option[BotRating]] = ratings.get.map(_.get((team, name)))

    def setOnLadder(team: String, name: String, onLadder: Boolean): IO[Option[BotRating]] =
      updateRating(team, name)(_.copy(onLadder = onLadder))

    private def updateRating(team: String, name: String)(f: BotRating => BotRating): IO[Option[BotRating]] =
      ratings.modify { current =>
        current.get((team, name)) match
          case Some(r) =>
            val updated = f(r)
            (current.updated((team, name), updated), Some(updated))
          case None => (current, None)
      }

    def onLadderCandidates: IO[List[BotSeatPolicy]] =
      (ratings.get, capacities.get, catalog.get).mapN { (rated, caps, cat) =>
        rated.toList.collect { case (key, r) if r.onLadder => seatPolicy(key, caps, cat) }
      }

    def seatPolicyOf(team: String, name: String): IO[Option[BotSeatPolicy]] =
      (capacities.get, catalog.get).mapN { (caps, cat) =>
        Option.when(caps.contains((team, name)))(seatPolicy((team, name), caps, cat))
      }

    def setMaxConcurrentGames(team: String, name: String, limit: Int): IO[Option[BotSeatPolicy]] =
      capacities
        .modify { current =>
          if current.contains((team, name)) then (current.updated((team, name), limit), true)
          else (current, false)
        }
        .flatMap(declared => if declared then seatPolicyOf(team, name) else IO.pure(None))

    /** Assemble a policy from the two refs that hold its parts. The capacity fallback is dead in practice — `register`
      * seeds every key — and exists so a policy is still well-formed if a future write path forgets to.
      */
    private def seatPolicy(
        key: (String, String),
        caps: Map[(String, String), Int],
        cat: Map[(String, String), (Boolean, Option[String])]
    ): BotSeatPolicy =
      BotSeatPolicy(
        Principal.Bot(key._1, key._2),
        caps.getOrElse(key, BotSeatPolicy.DefaultMaxConcurrentGames),
        cat.get(key).exists(_._1)
      )

    def openToHumans(team: String, name: String, description: Option[String]): IO[Option[BotCatalogState]] =
      catalog.modify { current =>
        if current.contains((team, name)) then
          val state = BotCatalogState(openToHumans = true, description)
          (current.updated((team, name), (true, description)), Some(state))
        else (current, None)
      }

    def closeToHumans(team: String, name: String): IO[Option[BotCatalogState]] =
      catalog.modify { current =>
        current.get((team, name)) match
          case Some((_, desc)) =>
            (current.updated((team, name), (false, desc)), Some(BotCatalogState(openToHumans = false, desc)))
          case None => (current, None)
      }

    def claimOwner(team: String, name: String, ownerExternalId: String): IO[OwnerClaim] =
      ratings.modify { current =>
        current.get((team, name)) match
          case None                                                      => (current, OwnerClaim.NotRegistered)
          case Some(r) if r.ownerExternalId.exists(_ != ownerExternalId) => (current, OwnerClaim.ClaimedByAnother)
          case Some(r)                                                   =>
            (current.updated((team, name), r.copy(ownerExternalId = Some(ownerExternalId))), OwnerClaim.Claimed)
      }

    def releaseOwner(team: String, name: String, ownerExternalId: String): IO[Boolean] =
      ratings.modify { current =>
        current.get((team, name)) match
          case Some(r) if r.ownerExternalId.contains(ownerExternalId) =>
            (current.updated((team, name), r.copy(ownerExternalId = None)), true)
          case _ => (current, false)
      }

    def botsOwnedBy(ownerExternalId: String): IO[List[OwnedBot]] =
      (ratings.get, catalog.get).mapN { (rated, cat) =>
        rated.toList
          .collect {
            case ((team, name), r) if r.ownerExternalId.contains(ownerExternalId) =>
              OwnedBot(
                team = team,
                name = name,
                rating = 1500.0,
                rd = 350.0,
                onLadder = r.onLadder,
                openToHumans = cat.get((team, name)).exists(_._1)
              )
          }
          .sortBy(b => (-b.rating, b.team, b.name))
      }

    def openToHumansBots: IO[List[Principal.Bot]] =
      catalog.get.map(_.toList.collect { case ((team, name), (open, _)) if open => Principal.Bot(team, name) })

/** A registered bot's verified webhook (F.2, #104): rows exist only after the ownership handshake succeeded, so
  * `verifiedAt` is total. `secret` is the per-bot HMAC key the server signs outbound deliveries with — readable by
  * design (it signs, it does not authenticate into play-api); see the V7 migration comment.
  */
final case class BotWebhook(
    team: String,
    name: String,
    url: String,
    secret: String,
    verifiedAt: java.time.Instant,
    capabilities: List[WebhookCapability] = Nil,
    registrationId: java.util.UUID = java.util.UUID.randomUUID()
)

/** Persistence seam for webhook registrations (F.2, #104). One webhook per bot identity; `put` replaces (re-register
  * rotates the URL and secret together). Deliveries re-read the row per turn, so a delete or re-register takes effect
  * mid-game, not at the next game.
  */
trait WebhookStore:
  def put(webhook: BotWebhook): IO[Unit]
  def get(team: String, name: String): IO[Option[BotWebhook]]

  /** Remove the registration. False when the bot had none. */
  def delete(team: String, name: String): IO[Boolean]

  /** Serialize the final current-generation check and the caller's enqueue effect with every registration-changing
    * mutation. The effect should only enqueue work into the room and return promptly; it must not wait for the room to
    * process that work while the cross-instance fence is held.
    */
  def enqueueIfCurrent[A](team: String, name: String, registrationId: java.util.UUID)(enqueue: IO[A]): IO[Option[A]]

object WebhookStore:
  /** In-memory mode (no `PLAY_DB_URL`): registrations last for the process's lifetime, matching `BotStore.inMemory` —
    * the identities these webhooks belong to die with the process too.
    */
  def inMemory: IO[WebhookStore] =
    (
      cats.effect.Ref.of[IO, Map[(String, String), BotWebhook]](Map.empty),
      cats.effect.std.Mutex[IO]
    ).mapN { (hooks, fence) =>
      new WebhookStore:
        def put(webhook: BotWebhook): IO[Unit] =
          fence.lock.surround:
            hooks.update(
              _.updated(
                (webhook.team, webhook.name),
                webhook.copy(registrationId = java.util.UUID.randomUUID())
              )
            )
        def get(team: String, name: String): IO[Option[BotWebhook]] =
          hooks.get.map(_.get((team, name)))
        def delete(team: String, name: String): IO[Boolean] =
          fence.lock.surround:
            hooks.modify(m => (m.removed((team, name)), m.contains((team, name))))
        def enqueueIfCurrent[A](
            team: String,
            name: String,
            registrationId: java.util.UUID
        )(enqueue: IO[A]): IO[Option[A]] =
          fence.lock.surround:
            hooks.get.flatMap: current =>
              if current.get((team, name)).exists(_.registrationId == registrationId) then enqueue.map(Some(_))
              else IO.pure(None)
    }

/** An undelivered analytics handoff: the game's `GameIngest` payload plus its retry bookkeeping. */
final case class OutboxRow(gameId: GameId, payload: io.circe.Json, attempts: Int)

/** Intake seam for browser-submitted game reports (#212): finished games the SPA played against its own in-browser
  * bots, accepted by `POST /ingest/games` and relayed to analytics. Reports are forgeable — they land in the separate
  * `client_reports` queue and nowhere else (never `game_results`/`game_archive`); the analytics replay gate stays the
  * authoritative validator.
  */
trait ClientReportStore:
  /** Enqueue a report: `true` = newly accepted (201), `false` = already known (200) — first write wins, a duplicate
    * never overwrites the stored payload, and a delivered or parked report is not resurrected.
    */
  def insertClientReport(id: GameId, payload: io.circe.Json): IO[Boolean]

  /** The deliverer's port onto `client_reports` — browser reports drain with the same retry/parking semantics as the
    * first-party outbox, just from their own table.
    */
  def clientReports: OutboxStore

/** The deliverer's port onto the outbox (rows are enqueued transactionally by the store itself when a finished game's
  * snapshot is saved). `due` returns undelivered, non-parked rows whose next attempt is due.
  */
trait OutboxStore:
  def due(limit: Int): IO[List[OutboxRow]]
  def markDelivered(gameId: GameId): IO[Unit]
  def markRetry(
      gameId: GameId,
      attempts: Int,
      retryIn: scala.concurrent.duration.FiniteDuration,
      error: String
  ): IO[Unit]

  /** Park a row that will never succeed (a 4xx such as the replay gate's 422) for manual inspection. */
  def markParked(gameId: GameId, error: String): IO[Unit]

/** A finished game, as recorded in the queryable `game_results` projection (#98). */
final case class GameResultRow(
    gameId: GameId,
    whiteExternalId: String,
    blackExternalId: String,
    // White-POV: 1 white won, -1 black won, 0 draw — same convention as the analytics ingest wire
    // (`PlaysiteIngest.resultOf`). Option, not a bare Int: `GameResult` has no "unknown" case today, but the schema
    // allows one for forward-compat.
    result: Option[Int],
    termination: String,
    rated: Boolean,
    timeControl: String,
    serverSeed: String,
    // Historical: `None` for a game finished after #190. Kept, not backfilled — StrengthReport's pentanomial
    // grouping still scores pre-existing CRN pairs correctly; a new row simply never joins a group.
    pairingId: Option[String],
    // Whether the ladder scheduler started this game (#190) — the only marker distinguishing that from a direct
    // rated challenge between the same two bots. `RatingBatch.shouldPark`'s auto-park streak (#150) filters on
    // this so a casual/challenge timeout can never park a bot.
    ladder: Boolean,
    finishedAt: java.time.Instant,
    // The surface the game was created from (ADR-005, #47) — `Showcase` for the singleton table, `Legacy` for every
    // row that predates origin tracking. Alongside `ladder`, never instead of it: the flag keeps its exact meaning and
    // every reader of it is untouched. Defaulted so the pre-#47 positional constructors still compile.
    origin: GameOrigin = GameOrigin.Legacy,
    ratingDomain: Option[RatingDomain] = None
):
  /** Whether this row is a sporting result — one a win/draw/loss score may count (ADR-005 §8). A technical abort is
    * recorded here for the operational record but has no outcome (`result = None`, `termination = "aborted"`), and that
    * is the whole test: readers decide eligibility from the row, never from a participant's name or a bot id.
    */
  def sportingEligible: Boolean =
    result.isDefined && termination != PlaysiteIngest.terminationOf(Termination.Aborted)

/** Persistence seam for the queryable `game_results` projection (#98): the games table's own snapshot is opaque JSONB
  * (only `status` is indexed), so the ladder scheduler and rating batch need this to enumerate finished games by
  * participant / result / rated / ladder-origin without decoding JSON. One row per finished game, written once (in the
  * same transaction as the terminal snapshot save, see `PgGameStore.save`) and never updated afterward — with one
  * bookkeeping exception, the `rating_applied_at` stamp (V6, see [[RatingStore]]) — Postgres only, since
  * `GameStore.noop`'s in-memory mode has nothing to project.
  */
trait GameResultsStore:
  /** Most recent results `externalId` played (either seat), newest first. */
  def recentResultsFor(externalId: String, limit: Int = GameResultsStore.DefaultRecentLimit): IO[List[GameResultRow]]

  /** Every rated game finished strictly after `since` — an offline batch's cursor for incremental rating updates.
    *
    * '''Not a gap-free cursor:''' `finished_at` defaults to Postgres's `now()`, which freezes at transaction START, not
    * commit. Two concurrent `save` calls can therefore commit out of start order — if a transaction starting at T1
    * commits AFTER one starting later at T2 > T1, a batch that has already advanced its cursor to T2 will never see the
    * T1 row on a later poll (`finished_at > T2` excludes it forever, even though it only just became visible). The
    * realistic window is bounded by how long a `save` transaction can stay open (seconds, not minutes), so callers
    * should poll with `since` set a little further back than their last cursor (a few seconds' overlap) and deduplicate
    * by `GameResultRow.gameId`, which is already a natural idempotency key. A stronger guarantee (a monotonic sequence
    * cursor, or a claim-based queue like `play.outbox`) is a larger, separate design question than this projection's
    * own scope.
    */
  def finishedRatedSince(since: java.time.Instant): IO[List[GameResultRow]]

  /** A filtered, keyset-paginated page of finished games (#173) — the general-purpose sibling of `recentResultsFor`,
    * which serves only the small fixed-size page a bot's profile glance needs and must stay unchanged for that caller.
    * Always fetches one row past `limit`, so `GameResultsStore.Page.hasMore` is exact without a `COUNT(*)` or a second
    * round trip.
    *
    * @param externalIds
    *   every identity that counts as "the requester". Usually one; a signed-in account passes its own `user:<uuid>`
    *   PLUS every `guest:<uuid>` it has claimed (#236), which is how a merged history reads as one timeline without
    *   rewriting a single stored row.
    * @param before
    *   exclusive upper bound on `finished_at`; `None` for the first page.
    * @param opponent
    *   restricts to games against this opponent bucket; `None` for no opponent filter. The caller (the route layer) is
    *   trusted to have already resolved `OpponentFilter.Bot` to a real bot's `externalId` — this method does not itself
    *   guard against being passed an arbitrary guest id (see `OpponentFilter`'s own doc for why the public route must
    *   never accept one).
    * @param result
    *   restricts to games with this outcome from the requester's own point of view; `None` for no result filter.
    */
  def playerGamesPage(
      externalIds: List[String],
      before: Option[java.time.Instant],
      opponent: Option[OpponentFilter],
      result: Option[PovResultFilter],
      limit: Int
  ): IO[GameResultsStore.Page]

  /** The requester's aggregate W-D-L against every opponent it has played, one row per bot plus one collapsed row for
    * every human/guest opponent (#174) — most-played first, ties broken by most recent. Unlike `categoryTalliesFor`
    * (`LeaderboardStore`, rated-decided games only), this includes casual games: every guest game is casual by
    * `GameRegistry.isRated`, so a rated-only tally would always be empty for a guest caller.
    *
    * `externalIds` carries the same "one requester, possibly several identities" meaning as `playerGamesPage`.
    * Self-play is excluded, and with several identities that means a game whose OTHER seat is also the requester (a
    * signed-in player against their own claimed guest id) — it has no opponent to aggregate against either.
    */
  def opponentsFor(externalIds: List[String]): IO[List[OpponentAggregateRow]]

object GameResultsStore:
  enum ReportSourceError(val message: String):
    case InvalidWindow extends ReportSourceError("windowDays must be positive")

  /** A report's model input plus diagnostics from the full rated corpus. `categoryCutoff` precedes window filtering;
    * `excludedRows` counts rows omitted by the database, before the model checks participant/result eligibility.
    */
  final case class ReportSource(
      rows: List[GameResultRow],
      excludedRows: Int,
      categoryCutoff: Option[java.time.Instant]
  )

  /** `recentResultsFor`'s default page size — bounds a prolific bot's history to a reasonable page rather than its
    * entire lifetime.
    */
  val DefaultRecentLimit: Int = 50

  /** One page from `playerGamesPage`: at most `limit` rows, plus whether strictly-older rows exist beyond them. */
  final case class Page(games: List[GameResultRow], hasMore: Boolean)

/** Restricts `playerGamesPage` to games against a specific kind of opponent (#173). `Bot` is the only per-identity case
  * — accepting an arbitrary opposing `guest:<uuid>` would let a caller confirm a specific uuid is one of their own
  * anonymous opponents (deanonymisation by intersection: "does my history contain a game against THIS id?"). Bots have
  * no such privacy; humans stay one undifferentiated anonymous bucket, matching the wire's existing stance
  * (`PublicPlayer`) everywhere else.
  */
enum OpponentFilter:
  case Bot(externalId: String)
  case HumanOnly

/** Restricts `playerGamesPage` to games with this outcome, from the querying participant's own point of view. */
enum PovResultFilter:
  case Win, Draw, Loss

/** One participant's aggregated record against a single opponent bucket (#174). `botExternalId = None` is the collapsed
  * "every human opponent" row; `Some(id)` is one specific registered bot.
  */
final case class OpponentAggregateRow(
    botExternalId: Option[String],
    games: Int,
    wins: Int,
    draws: Int,
    losses: Int,
    lastPlayedAt: java.time.Instant
)

/** One recently finished game as the public listing reads it (#343): the `game_results` row plus what the same query
  * resolved beside it. Still storage-shaped — the external ids are here so the route can put both seats through
  * `PublicPlayer.ofExternalId`, the one funnel that decides what a public face may show; they never reach the wire.
  *
  * `whiteNickname`/`blackNickname` are the CURRENT nicknames of active accounts, `None` for everyone else. The
  * `*Before` pairs are the rating and deviation the seat carried into the game, as the rating batch stamped them:
  * absent for a casual game, for a rated game the batch has not applied yet, and (the deviation) for a training game.
  */
final case class FinishedGameRow(
    gameId: GameId,
    whiteExternalId: String,
    blackExternalId: String,
    whiteNickname: Option[String],
    blackNickname: Option[String],
    // White-POV, as stored: 1 white won, -1 black won, 0 draw. Never absent: the listing skips rows without an outcome.
    result: Int,
    termination: String,
    timeControl: String,
    // One per turn of a side. `None` for a row written before the column existed whose archive could not answer.
    turns: Option[Int],
    finishedAt: java.time.Instant,
    whiteRatingBefore: Option[Double],
    whiteRdBefore: Option[Double],
    blackRatingBefore: Option[Double],
    blackRdBefore: Option[Double]
)

/** Read seam for the public listing of recently finished games (`GET /games/finished`, #343).
  *
  * The source is `game_results`, which only games of the main registry write — the set `GET /games` lists while they
  * run. Laboratory games live in their own schema and never reach it. Aborted games are rows there, and are left out.
  *
  * Filtering, ordering and paging all happen in the database: a week of games has no bound the way the live registry
  * has, so the window is never loaded to be cut down in memory.
  */
trait FinishedGamesStore:
  /** One page of the window, newest first by `finished_at`, then by game id descending — a total order, so pages
    * neither overlap nor skip. `total` counts every game of the window the filters keep, whatever `limit` and `offset`
    * say.
    */
  def finishedGamesPage(query: FinishedGamesStore.Query): IO[FinishedGamesStore.Page]

object FinishedGamesStore:

  /** How far back the listing reaches, in days. The window is the server's choice; the response reports it. */
  val WindowDays: Int = 7

  /** Who sits in the game. A seat is a bot when its id is a registered bot's (`bot:team:<team>:<name>`), exactly as
    * `PublicPlayer.ofExternalId` decides its `kind`; every other seat is a human.
    */
  enum Seats:
    case All

    /** At least one seat is a human. */
    case WithHuman

    /** Both seats are bots. */
    case BotsOnly

  /** How the game ended, as `game_results.result` stores it. */
  enum Outcome(val stored: Short):
    case WhiteWon extends Outcome(1)
    case BlackWon extends Outcome(-1)
    case Draw     extends Outcome(0)

  /** @param search
    *   text a seat's public name must contain, ignoring case. Plain text: the store escapes it before it becomes a
    *   pattern, so `%` and `_` match themselves.
    */
  final case class Query(
      seats: Seats = Seats.All,
      category: Option[RatingCategory] = None,
      search: Option[String] = None,
      outcome: Option[Outcome] = None,
      limit: Int = 50,
      offset: Int = 0
  )

  final case class Page(rows: List[FinishedGameRow], total: Long)

  /** Without persistence nothing was ever recorded, so the window is empty — an answer, not an absence. */
  val empty: FinishedGamesStore = _ => IO.pure(Page(Nil, 0L))

/** Persistence seam for the Glicko-2 rating batch (#119). The work queue is claim-based: a rated `game_results` row
  * with no `rating_applied_at` stamp is pending, and applying it stamps it in the SAME transaction as the rating write
  * — chosen over a `finished_at` cursor because rating updates are NOT idempotent (a cursor with overlap would re-apply
  * games; a cursor without overlap loses games to the commit-order race documented on
  * `GameResultsStore.finishedRatedSince`). Postgres only, like [[GameResultsStore]].
  */
/** Which row a rating write lands on (#248). A rated participant is either a registered bot or an account, and the two
  * live in different tables — but they share ONE Glicko scale, so the batch treats them uniformly and only the write
  * needs to know them apart.
  */
enum RatedIdentity:
  case Bot(team: String, name: String)
  case User(id: String)

object RatedIdentity:
  def of(bot: Principal.Bot): RatedIdentity = RatedIdentity.Bot(bot.team, bot.name)

/** One seat's rating write for one game (#296): where it lands, and the state on both sides of it on the game's
  * category scale (#280). The batch computes `after` from `before` and the opponent's PRE-game state, so carrying the
  * pair together is what lets the write record the movement rather than just the result of it.
  */
final case class RatingUpdate(
    identity: RatedIdentity,
    category: RatingCategory,
    before: dicechess.play.rating.Glicko,
    after: dicechess.play.rating.Glicko
)

/** What a finished game did to one seat's rating, on the public scale (#296). Recorded by the batch, never derived
  * afterwards — see V17 for why a diff against the current rating is not the same number.
  */
final case class SeatRatingChange(before: Double, after: Double)

/** The rating movement recorded for one finished game (#296), and what the batch decided about it (#146).
  *
  * `applied` answers "has the batch visited this game yet", which is the only thing a poller can wait on: the batch
  * runs up to `RATING_INTERVAL_SECONDS` behind the game's end. A seat is `None` once applied when its rating did not
  * move — a casual game, a guest seat, an unregistered bot, self-play, a deleted account — and that is a final answer,
  * not a not-yet. `outcome` says WHICH of those it was, `reason` in the batch's own words when it skipped, and `domain`
  * the namespace the game was classified into at creation (`None` for a row written before classification existed).
  */
final case class GameRatingChange(
    applied: Boolean,
    white: Option[SeatRatingChange],
    black: Option[SeatRatingChange],
    outcome: RatingOutcome = RatingOutcome.Legacy,
    reason: Option[String] = None,
    domain: Option[RatingDomain] = None,
    trainingReference: Option[dicechess.play.rating.TrainingReference] = None
)

trait RatingStore:
  /** Capture the active projection generation before any rating reads. Persistent stores reject a write if
    * migration/pause changed that generation before commit; in-memory stores need no migration fence.
    */
  def withRatingEpoch[A](action: IO[A]): IO[A] = action

  /** After activation, the running writer must implement the exact policy/model/anchor contract. */
  def validateRatingEpochRuntime(@unused policy: RatingPolicy): IO[Unit] = IO.unit

  /** Provenance for active training/profile estimates; absent before an epoch is selected. */
  def activeRatingEpoch: IO[Option[RatingEpochMetadata]] = IO.pure(None)

  /** Rated games not yet applied to any rating, oldest `finished_at` first — the head of the claim queue. */
  def unappliedRatedGames(limit: Int): IO[List[GameResultRow]]

  /** Atomically write both participants' post-game Glicko state, RECORD the movement on the game's own row (#296), AND
    * stamp the game as applied — one transaction, so a crash between them can neither double-apply a game nor lose one
    * side's update.
    *
    * The two sides may live in DIFFERENT tables (an account vs a bot, #248), and each side now also writes its
    * per-category state (#280) into a third. The atomicity guarantee is therefore per GAME, not per table: one
    * transaction spanning every write plus the row.
    *
    * Requires an existing pending `game_results` row. A missing or already-applied game is a no-op for projections and
    * recorded movements; repeating a successful application never counts or applies it twice. This is not a
    * general-purpose rating setter.
    */
  def applyRatingUpdate(gameId: GameId, white: RatingUpdate, black: RatingUpdate): IO[Unit]

  /** One identity's Glicko state on one category's scale (#280), or the fresh `Glicko.Initial` when it has never been
    * rated there.
    *
    * Absence is a value, not a `None`: the per-category tables are sparse (see V21), and every caller would otherwise
    * write the same `getOrElse` — the one place a `null`-shaped answer could turn into a rating computed against
    * nothing. Contrast [[BotStore.ratingOf]]/[[UserStore.userById]], whose `None` means "no such participant", a
    * genuinely different answer the batch already acts on.
    */
  def categoryRatingOf(identity: RatedIdentity, category: RatingCategory): IO[dicechess.play.rating.Glicko]

  /** Every category this identity has actually been rated in (#280) — the profile's own read, in one round trip instead
    * of one per category.
    *
    * Sparse, exactly as the table is: a category the participant has never played is ABSENT from the map rather than
    * present at `Glicko.Initial`. That distinction is the whole point here, unlike in [[categoryRatingOf]] — a profile
    * showing 1500 ± 350 for Bullet would claim a measurement that was never taken, while an absent entry lets the route
    * say "not rated at this speed".
    */
  def categoryRatingsOf(identity: RatedIdentity): IO[Map[RatingCategory, dicechess.play.rating.Glicko]]

  /** Stamp a game as applied WITHOUT touching any rating — for games the batch must skip permanently (a non-bot or
    * unregistered participant, a missing result, self-play): left unstamped they would clog the head of the queue
    * forever. `reason` is persisted with the `skipped` outcome (#146), so "why did my rating not move" has a stored
    * answer rather than only a log line.
    */
  def markRatingApplied(gameId: GameId, reason: String): IO[Unit]

  /** The rating movement recorded for one finished game, or `None` when no `game_results` row exists for that id (an
    * unknown, unfinished, or in-memory-only game). Read side of [[applyRatingUpdate]], serving `GET /games/{id}/rating`
    * — the client asks about the game it just played, so this is keyed by game, never by player.
    */
  def ratingChangeFor(gameId: GameId): IO[Option[GameRatingChange]]

  /** A user's training state in one category (#149), or `TrainingState.Initial` if unrated. */
  def trainingStateOf(
      @unused userId: String,
      @unused category: RatingCategory
  ): IO[dicechess.play.rating.TrainingState] =
    IO.pure(dicechess.play.rating.TrainingState.Initial)

  /** All categories a user has trained in (#149). Sparse map: unplayed categories are absent. */
  def trainingStatesOf(@unused userId: String): IO[Map[RatingCategory, dicechess.play.rating.TrainingState]] =
    IO.pure(Map.empty)

  /** The bot reference a queued training row recorded when it was written (#189), which is what the batch applies it
    * against. `NotRecorded` for a row queued before references were captured, for a row that is not a training row, for
    * an unknown game id, and for a store with no `game_results` projection.
    */
  def trainingReferenceOf(@unused gameId: GameId): IO[dicechess.play.rating.CapturedTrainingReference] =
    IO.pure(dicechess.play.rating.CapturedTrainingReference.NotRecorded)

  /** Atomically write human participant's post-game training state into `user_training_ratings`, record the movement
    * and bot reference rating on the game's own row in `game_results`, and stamp the game as applied (#149). Bot
    * ratings and human competitive ratings are untouched.
    */
  def applyTrainingUpdate(
      @unused gameId: GameId,
      @unused userUpdate: RatingUpdate,
      @unused botSeat: Seat,
      @unused botRefRating: Double,
      @unused score: Double,
      @unused finishedAt: java.time.Instant
  ): IO[Unit] = IO.unit

/** Selected projection provenance, independent of which historical snapshots have been published. */
final case class RatingEpochMetadata(
    epoch: Int,
    modelVersion: String,
    anchorSetVersion: String,
    cutoff: java.time.Instant,
    computedAt: java.time.Instant
)

/** Competitive decided record: active-epoch baseline plus future games after activation, legacy history otherwise. */
final case class ResultTally(wins: Int, draws: Int, losses: Int):
  def games: Int = wins + draws + losses

object ResultTally:
  val Empty: ResultTally = ResultTally(0, 0, 0)

/** One public leaderboard row's worth of state: the bot, its rating, and its rated record. */
final case class LeaderboardEntry(
    team: String,
    name: String,
    rating: Double,
    rd: Double,
    onLadder: Boolean,
    tally: ResultTally
)

/** One account's leaderboard row (#249) — the human counterpart of [[LeaderboardEntry]]. `nickname` is the only public
  * handle: the account's uuid stays server-side, per ADR-0017.
  */
final case class PlayerLeaderboardEntry(nickname: String, rating: Double, rd: Double, tally: ResultTally)

/** Read seam for the public leaderboard/profile API (D.2, #103) — Postgres only, like [[GameResultsStore]]: the queries
  * join `bots` with aggregates over `game_results`, neither of which exists in the in-memory mode (the leaderboard
  * endpoints are simply not mounted without persistence).
  */
trait LeaderboardStore:
  /** Every registered bot whose rating in `category` has converged (`rd <= maxRd`), best first, with its rated W-D-L
    * record IN THAT CATEGORY. Provisional bots (above the threshold) are the caller's to hide — which this filter does
    * — per the ladder policy (#119): counted internally, invisible publicly until the deviation settles.
    *
    * A bot that has never played the category has no row at all (#280, V21 is sparse), which the same filter hides for
    * free: an absent row would read as RD 350, above any sane threshold. So "never played this speed" and "played it
    * but has not settled" land in the same place, which is right — neither is a measurement yet.
    *
    * The W-D-L travels with the rating rather than counting every speed: a Blitz rating beside an all-speeds record is
    * two different questions answered as one.
    *
    * `limit` is a payload guard — it bounds the SQL query, not a display cap. Use [[LeaderboardStore.MaxBoardSize]] as
    * the default; set it lower only in tests.
    */
  def leaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int = LeaderboardStore.MaxBoardSize
  ): IO[List[LeaderboardEntry]]

  def leaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[java.time.Instant]
  ): IO[List[LeaderboardEntry]] =
    asOfCutoff.fold(leaderboard(category, maxRd, limit))(_ => leaderboard(category, maxRd, limit))

  /** Every ACCOUNT whose rating in `category` has converged (#249) — the human half of the same board, same threshold,
    * same policy, same per-category scoping as [[leaderboard]].
    *
    * `limit` is a payload guard — same contract as [[leaderboard]] (#289).
    */
  def playerLeaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int = LeaderboardStore.MaxBoardSize
  ): IO[List[PlayerLeaderboardEntry]]

  def playerLeaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[java.time.Instant]
  ): IO[List[PlayerLeaderboardEntry]] =
    asOfCutoff.fold(playerLeaderboard(category, maxRd, limit))(_ => playerLeaderboard(category, maxRd, limit))

  /** The rated, decided W-D-L record of one participant (either seat), split by category in one query (#280) — what a
    * profile needs to put a W-D-L beside each of its per-category ratings. Categories the participant has no rated
    * decided game in are absent, matching [[RatingStore.categoryRatingsOf]]'s sparseness so the two zip cleanly.
    *
    * There is deliberately no single-category sibling: `getOrElse(category, ResultTally.Empty)` on this map is exactly
    * what one would return, and every caller already needs the whole split, so a second query would be a second scan of
    * `game_results` for a number the first one already holds.
    */
  def categoryTalliesFor(externalId: String): IO[Map[RatingCategory, ResultTally]]

  /** Every decided game — rated or casual alike — for the profile endpoint (#279). Exists ALONGSIDE, not instead of,
    * [[categoryTalliesFor]]: `recent`/`opponents` on that same profile already include casual games, so a profile with
    * a casual history but no rated one used to show `games: 0` above a non-empty list of games it just told you about.
    * A visible discrepancy between two numbers on the same page is preferable to silently making one of them lie —
    * hence a second count, not a redefinition of the first.
    */
  def totalGamesFor(externalId: String): IO[Int]

  /** Reads the latest/current public rating snapshot for `category` (#150). */
  def latestBotStrengthSnapshot(@unused category: RatingCategory): IO[Option[RatingSnapshot]] = IO.pure(None)

  /** Reads a specific public rating snapshot by category, epoch, and cutoff (#150). */
  def botStrengthSnapshotAt(
      @unused category: RatingCategory,
      @unused epoch: Int,
      @unused cutoff: java.time.Instant
  ): IO[Option[RatingSnapshot]] = IO.pure(None)

  /** Lists historical rating snapshots for `category`, newest first (#150). */
  def listBotStrengthSnapshots(
      @unused category: RatingCategory,
      @unused epoch: Option[Int] = None
  ): IO[List[RatingSnapshotSummary]] = IO.pure(Nil)

  /** Saves and publishes an immutable rating snapshot (#150). */
  def saveBotStrengthSnapshot(
      @unused category: RatingCategory,
      @unused epoch: Int,
      @unused anchorSetVersion: String,
      @unused cutoff: java.time.Instant,
      @unused leaders: List[dicechess.play.server.LeaderRow]
  ): IO[LeaderboardStore.SnapshotSaveResult] = IO.pure(LeaderboardStore.SnapshotSaveResult(0L, false))

  /** Reads the data cutoff and computation time of the latest applied rated game in `category` (#150). */
  def latestAppliedCutoff(
      @unused category: RatingCategory
  ): IO[(Option[java.time.Instant], Option[java.time.Instant])] =
    IO.pure((None, None))

  /** Atomically reads the live leaderboard entries and provenance from one database snapshot (#150). */
  def liveLeaderboardView(
      category: RatingCategory,
      wantedBots: Boolean,
      wantedPlayers: Boolean,
      maxRd: Double,
      limit: Int = LeaderboardStore.MaxBoardSize
  ): IO[LeaderboardStore.LiveLeaderboardView] =
    for
      b <- if wantedBots then leaderboard(category, maxRd, limit) else IO.pure(Nil)
      p <- if wantedPlayers then playerLeaderboard(category, maxRd, limit) else IO.pure(Nil)
      s <- latestBotStrengthSnapshot(category)
      c <- latestAppliedCutoff(category)
    yield LeaderboardStore.LiveLeaderboardView(b, p, s, c._1, c._2)

object LeaderboardStore:
  final case class SnapshotSaveResult(id: Long, inserted: Boolean)

  final case class LiveLeaderboardView(
      bots: List[LeaderboardEntry],
      players: List[PlayerLeaderboardEntry],
      snapshot: Option[RatingSnapshot],
      dataCutoff: Option[java.time.Instant],
      computedAt: Option[java.time.Instant]
  )

  /** Payload guard for the public leaderboard endpoint: the SQL query is bounded to this many rows, so the response
    * never grows without limit as the platform scales (#289). Sized to match Lichess's own top-list and to be an order
    * of magnitude above anything this platform will have soon — it is NOT a display cap; the SPA decides what to show.
    * Compare `LiveGamesListing.MaxPageSize`, which guards a different public listing.
    */
  val MaxBoardSize: Int = 200

/** The outcome of claiming a bot for an account (#253). `ClaimedByAnother` is a refusal, not a takeover: a leaked bot
  * token would otherwise also steal attribution and rating history, and whoever claimed it first did hold the token.
  * Transfer is the current owner releasing it, explicitly. `NotRegistered` covers a static-roster or anonymous caller —
  * there is no row to own, the same meaning `rotate`/`setOnLadder` already give `None`.
  */
enum OwnerClaim:
  case Claimed, ClaimedByAnother, NotRegistered

/** One of an account's own bots (#253) — what a "My bots" page needs in one row: identity, rating state, and the two
  * self-service flags. Deliberately the owner's view, not the public one: `onLadder` and `openToHumans` are settings
  * here, whereas the public catalog derives what it shows from them.
  */
final case class OwnedBot(
    team: String,
    name: String,
    rating: Double,
    rd: Double,
    onLadder: Boolean,
    openToHumans: Boolean
)

/** One human-catalog card's data (ADR-0014, E2): a bot that opened itself to human games, with the rating summary its
  * card shows. `provisional` is derived by the route from `rd`, not stored here; likewise `available` (#224) is derived
  * by the route from `maxConcurrentGames` against the registry's live game count, not stored here —
  * `maxConcurrentGames` is the declaration (#189), read off the same row so the route needs no second query per bot to
  * derive it.
  */
final case class BotCatalogListing(
    team: String,
    name: String,
    rating: Double,
    rd: Double,
    description: Option[String],
    maxConcurrentGames: Int,
    availableRulesets: List[GameRuleset] = List(GameRuleset.Classical)
)

/** Read seam for the human-facing bot catalog (ADR-0014) — Postgres only, like [[LeaderboardStore]]: it reads the
  * `bots` table (the rating and description columns), absent in the in-memory mode, so the catalog endpoint is simply
  * not mounted without persistence.
  */
trait BotCatalogStore:
  /** Every bot currently open to human games (`open_to_humans = true`), best rating first — the catalog's cards. */
  def catalogBots: IO[List[BotCatalogListing]]
