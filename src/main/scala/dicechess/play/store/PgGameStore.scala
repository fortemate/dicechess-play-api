package dicechess.play.store

import cats.data.NonEmptyList
import cats.effect.{IO, IOLocal, Resource}
import cats.effect.std.Console
import cats.syntax.all.*
import doobie.*
import doobie.implicits.*
import doobie.postgres.implicits.*
import doobie.postgres.circe.jsonb.implicits.*
import doobie.hikari.HikariTransactor
import doobie.util.ExecutionContexts
import doobie.util.fragments
import dicechess.play.core.{
  BotManifest,
  GameId,
  GameOrigin,
  GameOver,
  GameStatus,
  ParticipantKind,
  Principal,
  RatingCategory,
  RatingDomain,
  RatingOutcome,
  RatingPolicy,
  Seat,
  Side,
  Termination,
  WebhookCapability
}
import dicechess.play.ingest.PlaysiteIngest
import dicechess.play.wire.LaboratoryCodecs
import dicechess.play.rating.{
  AnchorSet,
  CapturedTrainingReference,
  Glicko,
  Glicko2,
  RatingSnapshot,
  RatingSnapshotSummary,
  TrainingEstimate,
  TrainingReference,
  TrainingReferenceSource,
  TrainingState
}
import io.circe.Json
import io.circe.syntax.*
import org.flywaydb.core.Flyway

import java.sql.SQLException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import scala.concurrent.duration.*

/** Postgres-backed store. Deployed against a **dedicated `play` database** (analytics is an aggregator with its own
  * lifecycle; play state is operational and restores independently) — pointed at by `PLAY_DB_URL`, with Flyway owning
  * the `play` schema inside it. play-api reaches analytics only as an ordinary writer via `POST /api/games`, never
  * through the database.
  *
  * Every round trip is bounded by a timeout: the caller treats store trouble as a degradation, and a *hung* query —
  * unlike a failed one — would otherwise stall the game's writer fiber in a way `handleErrorWith` can't catch.
  *
  * `anchorSet` is the calibration a training row's bot reference is captured against when `save` writes the row (#189)
  * — the same set the rating batch is built with.
  */
final class PgGameStore private (
    private[store] val xa: HikariTransactor[IO],
    anchorSet: AnchorSet,
    ratingEpochRevision: IOLocal[Option[Long]]
) extends GameStore
    with OutboxStore
    with ClientReportStore
    with BotStore
    with AdminBotStore
    with GameResultsStore
    with FinishedGamesStore
    with GameArchiveStore
    with RetentionStore
    with RatingStore
    with LeaderboardStore
    with BotCatalogStore
    with WebhookStore
    with WebhookManagementStore
    with WebhookStatsStore
    with UserStore
    with ShowcaseStore:
  import PgGameStore.{
    BootTimeout,
    ForeignKeyViolation,
    NicknameHold,
    NicknameRetries,
    RenameCooldown,
    SaveTimeout,
    SlowStatementThreshold,
    UniqueViolation
  }

  override def withRatingEpoch[A](action: IO[A]): IO[A] =
    sql"SELECT revision, paused FROM play.rating_epoch_control WHERE singleton"
      .query[(Long, Boolean)]
      .unique
      .transact(xa)
      .timeout(SaveTimeout)
      .flatMap { (revision, paused) =>
        if paused then IO.raiseError(new IllegalStateException("rating epoch writes are paused"))
        else
          Resource
            .make(
              ratingEpochRevision.get.flatTap(_ => ratingEpochRevision.set(Some(revision)))
            )(ratingEpochRevision.set)
            .use(_ => action)
      }

  /** Validate the generation captured before rating reads while holding the control row until commit. Old unfenced
    * callers are supported only before the first activation. The transaction-local token is checked independently by
    * projection triggers, including writes from an older application binary.
    */
  private def ratingEpochWrite[A](action: ConnectionIO[A]): IO[A] =
    ratingEpochRevision.get.flatMap { expected =>
      val tx = for
        state <- sql"SELECT revision, paused, active_epoch FROM play.rating_epoch_control WHERE singleton FOR UPDATE"
          .query[(Long, Boolean, Option[Int])]
          .unique
        (revision, paused, active) = state
        _ <-
          if paused || expected.exists(_ != revision) || (active.isDefined && expected.isEmpty) then
            new IllegalStateException("rating epoch is paused, stale, or unfenced").raiseError[ConnectionIO, Unit]
          else ().pure[ConnectionIO]
        _      <- sql"SELECT set_config('play.rating_epoch_revision', ${revision.toString}, true)".query[String].unique
        result <- action
        _      <-
          sql"UPDATE play.rating_epoch_control SET revision = revision + 1, changed_at = now() WHERE singleton".update.run
      yield result
      tx.transact(xa).timeout(SaveTimeout)
    }

  override def activeRatingEpoch: IO[Option[RatingEpochMetadata]] =
    sql"""SELECT c.active_epoch, r.plan #>> '{config,modelVersion}', r.anchor_set_version, r.cutoff, r.applied_at
           FROM play.rating_epoch_control c JOIN play.rating_epoch_runs r ON r.run_id = c.active_run_id
           WHERE c.singleton AND c.active_epoch IS NOT NULL"""
      .query[(Int, String, String, Instant, Instant)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (epoch, model, anchors, cutoff, computedAt) =>
        RatingEpochMetadata(epoch, model, anchors, cutoff, computedAt)
      })

  override def validateRatingEpochRuntime(policy: RatingPolicy): IO[Unit] =
    sql"""SELECT r.plan #>> '{config,modelVersion}', r.plan #>> '{config,policyVersion}', r.anchor_set_version
           FROM play.rating_epoch_control c JOIN play.rating_epoch_runs r ON r.run_id = c.active_run_id
           WHERE c.singleton AND c.active_epoch IS NOT NULL"""
      .query[(String, String, String)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .flatMap {
        case None                                   => IO.unit
        case Some((model, expectedPolicy, anchors)) =>
          if model == dicechess.play.rating.migration.RatingEpochPlan.ModelVersion &&
            expectedPolicy == policy.version.toString && anchors == anchorSet.version
          then IO.unit
          else
            IO.raiseError(
              new IllegalStateException("active rating epoch requires its declared runtime model, policy and anchors")
            )
      }

  /** Pool telemetry and diagnostics (#120). */
  def currentPoolStats(sampleAcquire: Boolean = false): IO[PgGameStore.PoolStats] =
    for
      bean <- IO.delay(Option(xa.kernel.getHikariPoolMXBean))
      (active, idle, waiting, total) = bean.fold((0, 0, 0, 0)) { b =>
        (b.getActiveConnections, b.getIdleConnections, b.getThreadsAwaitingConnection, b.getTotalConnections)
      }
      acquireMs <-
        if sampleAcquire then sampleAcquireTime.map(_.map(_.toMillis))
        else IO.pure(None)
    yield PgGameStore.PoolStats(active, idle, waiting, total, acquireMs)

  /** Sample connection acquisition latency by borrowing and returning a connection with a 1-second timeout. */
  def sampleAcquireTime: IO[Option[FiniteDuration]] =
    IO.blocking {
      val start = System.nanoTime()
      val conn  = xa.kernel.getConnection()
      try Some((System.nanoTime() - start).nanos)
      finally conn.close()
    }.timeout(1.second)
      .handleError(_ => None)

  /** Periodic pool telemetry loop supervised in Main (#120). */
  def poolTelemetryLoop(interval: FiniteDuration = 60.seconds): IO[Nothing] =
    val step = for
      stats <- currentPoolStats(sampleAcquire = true)
      _     <-
        if stats.waiting > 0 || stats.acquireTimeMs.exists(_ > 1000) then
          Console[IO].errorln(s"[play][db][pool][warn] pool under pressure: $stats")
        else Console[IO].println(s"[play][db][pool] $stats")
    yield ()

    (step.handleErrorWith { err =>
      Console[IO].errorln(s"[play][db][pool] telemetry error: $err").handleErrorWith(_ => IO.unit)
    } *> IO.sleep(interval)).foreverM

  /** Bounded query wrapper with timing and pool attribution telemetry (#120).
    *
    * If execution exceeds [[SlowStatementThreshold]] (1s), logs a `WARN` with the operation name, elapsed time, and
    * current pool stats. If the operation times out or connection acquisition fails, logs a `WARN` with pool
    * diagnostics before propagating the exception.
    */
  private[store] def timedOp[A](op: String, timeout: FiniteDuration = SaveTimeout)(action: IO[A]): IO[A] =
    IO.monotonic.flatMap { start =>
      action
        .timeout(timeout)
        .timed
        .flatMap { (elapsed, res) =>
          if elapsed >= SlowStatementThreshold then
            currentPoolStats(sampleAcquire = false)
              .flatMap { stats =>
                val attribution = PgGameStore.attributeDelay(stats, timeout = false)
                Console[IO].errorln(
                  s"[play][db][warn] operation '$op' slow: took ${elapsed.toMillis}ms (threshold: ${SlowStatementThreshold.toMillis}ms, attribution: $attribution, pool: $stats)"
                )
              }
              .handleErrorWith(err =>
                Console[IO]
                  .errorln(s"[play][db][warn] operation '$op' slow diagnostic failed: $err")
                  .handleErrorWith(_ => IO.unit)
              )
              .as(res)
          else IO.pure(res)
        }
        .handleErrorWith {
          case ex @ (_: java.util.concurrent.TimeoutException | _: java.sql.SQLTransientConnectionException) =>
            for
              now <- IO.monotonic
              elapsed = now - start
              stats <- currentPoolStats(sampleAcquire = false)
                .handleErrorWith(_ => IO.pure(PgGameStore.PoolStats(0, 0, 0, 0)))
              attribution = PgGameStore.attributeDelay(stats, timeout = true)
              _ <- Console[IO]
                .errorln(
                  s"[play][db][warn] operation '$op' timed out after ${elapsed.toMillis}ms (timeout: ${timeout.toMillis}ms, attribution: $attribution, pool: $stats)"
                )
                .handleErrorWith(_ => IO.unit)
              res <- IO.raiseError[A](ex)
            yield res
          case other =>
            IO.raiseError(other)
        }
    }

  extension [A](io: IO[A])
    private def timed(op: String, timeout: FiniteDuration = SaveTimeout): IO[A] =
      timedOp(op, timeout)(io)

  /** Decode the constrained `bot_webhooks.capabilities` column at the persistence boundary. Flyway V3 guarantees that
    * only the canonical selectable arrays reach this point; failing loudly here keeps a hand-edited or partially
    * migrated row from silently acquiring semantics the typed model does not define.
    */
  private def webhookCapabilities(names: List[String]): List[WebhookCapability] =
    WebhookCapability
      .parseSelection(names)
      .flatMap(capabilities =>
        Either.cond(
          capabilities.map(_.wireName) == names,
          capabilities,
          s"non-canonical stored array: ${names.mkString("[", ",", "]")}"
        )
      )
      .fold(
        reason => throw new IllegalStateException(s"invalid stored webhook capabilities: $reason"),
        identity
      )

  /** The Postgres store is the durable one (ADR-005 §7): a committed `save` survives a restart, which is what lets
    * `GameRegistry` create showcase rooms over it and nothing else.
    */
  override def durable: Boolean = true

  /** Durable rematch state; activation uses the registry service and participant routes belong to #129. */
  private val rematchRecords           = new PgRematchStore(xa)
  val rematches: RematchStore          = rematchRecords
  val rematchCommands: RematchCommands = rematchRecords

  /** Existence and ongoing-human eligibility without exposing a private snapshot through HTTP. */
  private[play] def continuationSource(id: GameId): IO[Option[Boolean]] =
    (for
      row        <- sql"SELECT snapshot FROM play.games WHERE id = ${id.value}::uuid".query[Json].option
      historical <- sql"""SELECT EXISTS(SELECT 1 FROM play.game_archive WHERE game_id = ${id.value}::uuid)
                      OR EXISTS(SELECT 1 FROM play.game_results WHERE game_id = ${id.value}::uuid)"""
        .query[Boolean]
        .unique
      snapshot <- row.traverse(
        _.as[GameSnapshot].leftMap(_ => CorruptRematchRecord("games", id, "snapshot")).liftTo[ConnectionIO]
      )
    yield snapshot
      .map(s =>
        s.status == GameStatus.Active && !s.effectiveOrigin.isShowcase &&
          s.effectiveOrigin != GameOrigin.Ladder && !s.ladder.contains(true) &&
          s.players.keySet == Set(Seat.White, Seat.Black) && s.players.values.forall(!_.isInstanceOf[Principal.Bot])
      )
      .orElse(Option.when(historical)(false))).transact(xa).timeout(PgGameStore.SaveTimeout)

  /** Upsert the snapshot — and, in the SAME transaction, enqueue the finished game's analytics payload and write its
    * `game_results` and `game_archive` (#177) rows: the snapshot write and all three handoffs are atomic, so a crash
    * can't record a finished game that analytics, the ladder/rating projection, or the durable history record never
    * hears about.
    *
    * This is also the showcase's terminal transaction (ADR-005 §7 barrier 3, #47): one commit covers the final
    * snapshot, the result projection, the immutable archive and the outbox row, and every part of it is idempotent —
    * the snapshot upserts, the three handoffs are `ON CONFLICT DO NOTHING` — so a retried or duplicated terminal save
    * converges on exactly one of each row. The `origin` column on every table is the snapshot's own `effectiveOrigin`,
    * projected out of the JSON so reconciliation and aggregation never have to decode it.
    */
  def save(id: GameId, snapshot: GameSnapshot): IO[Unit] =
    if containsLaboratoryData(snapshot) then
      IO.raiseError(LaboratoryStorageFailure("laboratory snapshot cannot enter the classic store"))
    else
      Console[IO]
        .errorln(
          s"[play][store] ended game ${id.value} produced no game_results row: players=${snapshot.players.keySet}"
        )
        .whenA(snapshot.ended && PgGameStore.finishedGameOf(snapshot).isEmpty) *>
        saveTransaction(id, snapshot).transact(xa).timed("save")

  private def saveTransaction(
      id: GameId,
      snapshot: GameSnapshot,
      retainTechnicalAbort: Boolean = false
  ): ConnectionIO[Unit] =
    val origin  = snapshot.effectiveOrigin.wireName
    val upsert  = upsertSnapshot(id, snapshot, origin)
    val enqueue = PlaysiteIngest.payload(id, snapshot) match
      case None          => ().pure[ConnectionIO]
      case Some(payload) =>
        sql"""INSERT INTO play.outbox (game_id, payload)
              VALUES (${id.value}::uuid, $payload)
              ON CONFLICT (game_id) DO NOTHING""".update.run.void
    val finishedGame = PgGameStore.finishedGameOf(snapshot)
    // finishedGameOf returning None while the snapshot IS ended means players was missing a seat — a malformed
    // snapshot, not the normal "still active" case. The games-table write still goes through (it's the more
    // foundational record), but a gap here must be visible, not silent, same as loadActive's corrupt-row logging.
    val recordResult = finishedGame match
      case None     => ().pure[ConnectionIO]
      case Some(fg) =>
        // A training row is queued by this very INSERT, so its bot reference is captured here, in the same
        // transaction (#189). `DO NOTHING` keeps the first capture: a retried terminal save cannot re-resolve what the
        // game faced.
        capturedReferenceOf(fg).flatMap { capture =>
          val reference = PgGameStore.ReferenceColumns.of(capture)
          sql"""INSERT INTO play.game_results
                  (game_id, white_external_id, black_external_id, result, termination, rated, time_control,
                   server_seed, ladder, origin,
                   white_kind, black_kind, rated_requested, rating_domain, rating_policy_version, rating_outcome,
                   training_reference_source, training_reference_anchor_set, training_reference_anchor_epoch,
                   training_reference_rating, training_reference_rd, training_reference_vol, turns)
                VALUES (${id.value}::uuid, ${fg.whiteExternalId}, ${fg.blackExternalId}, ${fg.result},
                        ${fg.termination}, ${fg.rated}, ${fg.timeControl}, ${fg.serverSeed}, ${fg.ladder}, $origin,
                        ${fg.whiteKind}, ${fg.blackKind}, ${fg.ratedRequested}, ${fg.ratingDomain},
                        ${fg.ratingPolicyVersion.toShort}, ${fg.ratingOutcome},
                        ${reference.source}, ${reference.anchorSet}, ${reference.anchorEpoch},
                        ${reference.rating}, ${reference.rd}, ${reference.vol}, ${fg.turns})
                ON CONFLICT (game_id) DO NOTHING""".update.run.void
        }
    val keepAbort = snapshot.status match
      case GameStatus.Ended(GameOver(_, Termination.Aborted)) =>
        sql"SELECT EXISTS (SELECT 1 FROM play.rematch_successors WHERE game_id = ${id.value}::uuid)"
          .query[Boolean]
          .unique
      case _ => false.pure[ConnectionIO]
    val archive = keepAbort.flatMap { rematch =>
      GameArchive.entry(snapshot, retainTechnicalAbort || rematch) match
        case None        => ().pure[ConnectionIO]
        case Some(entry) =>
          sql"""INSERT INTO play.game_archive (game_id, payload, origin, sporting_eligible)
                VALUES (${id.value}::uuid, ${entry.payload}, ${entry.origin.wireName}, ${entry.sportingEligible})
                ON CONFLICT (game_id) DO NOTHING""".update.run.void
    }
    upsert *> enqueue *> recordResult *> archive *> PgRematchStore.captureSource(id, snapshot)

  private def containsLaboratoryData(snapshot: GameSnapshot): Boolean =
    snapshot.effectiveVariant != dicechess.play.core.LaboratoryProtocol.Classic || snapshot.lab.nonEmpty ||
      snapshot.turns.exists(_.labChoice.isDefined)

  private def upsertSnapshot(id: GameId, snapshot: GameSnapshot, origin: String): ConnectionIO[Int] =
    if containsLaboratoryData(snapshot) then
      LaboratoryStorageFailure("laboratory snapshot cannot enter the classic store").raiseError[ConnectionIO, Int]
    else
      val status = if snapshot.ended then "ended" else "active"
      LaboratoryCodecs
        .encodeValidated(snapshot)
        .leftMap(error => new IllegalArgumentException(error.message))
        .liftTo[ConnectionIO]
        .flatMap { json =>
          sql"""INSERT INTO play.games AS stored (id, status, snapshot, origin)
                VALUES (${id.value}::uuid, $status, $json, $origin)
                ON CONFLICT (id) DO UPDATE
                SET status = EXCLUDED.status, snapshot = EXCLUDED.snapshot, origin = EXCLUDED.origin,
                    updated_at = now()
                WHERE stored.snapshot->'gameRules' IS NOT DISTINCT FROM EXCLUDED.snapshot->'gameRules'""".update.run
            .flatMap { rows =>
              if rows == 1 then rows.pure[ConnectionIO]
              else new IllegalStateException("stored game rules cannot be changed").raiseError[ConnectionIO, Int]
            }
        }

  /** The bot reference a training row is queued with (#189), read in the transaction that writes the row: the anchor
    * target when the bot is an anchor of `anchorSet` in the game's category, otherwise the bot's stored rating in that
    * category as it stands when the game ends, otherwise `Unavailable`. `None` for a row that is not a training row,
    * which carries no reference columns at all.
    */
  private def capturedReferenceOf(fg: PgGameStore.FinishedGame): ConnectionIO[Option[CapturedTrainingReference]] =
    if fg.ratingDomain != RatingDomain.Training.wireName then Option.empty[CapturedTrainingReference].pure[ConnectionIO]
    else
      val bots = List(fg.whiteExternalId, fg.blackExternalId).flatMap(Principal.fromBotExternalId)
      (bots, RatingCategory.ofStored(fg.timeControl)) match
        case (List(bot), Some(category)) =>
          sql"""SELECT rating, rd, vol FROM play.bot_ratings
                WHERE team = ${bot.team} AND name = ${bot.name} AND category = ${category.wireName}"""
            .query[(Double, Double, Double)]
            .option
            .map { stored =>
              TrainingEstimate
                .resolveBotReference(
                  botKey = s"${bot.team}/${bot.name}",
                  category = category,
                  anchorSet = anchorSet,
                  storedBotRating = stored.map((rating, rd, vol) => Glicko(rating, rd, vol))
                )
                .fold(CapturedTrainingReference.Unavailable)(CapturedTrainingReference.Recorded(_))
                .some
            }
        // Classification makes a training row only out of one human and one bot, and every control this server stores
        // has a category, so this is a malformed row: it can never be applied, and its capture says so.
        case _ => CapturedTrainingReference.Unavailable.some.pure[ConnectionIO]

  private[play] def rematchSnapshot(id: GameId): IO[GameSnapshot] =
    sql"SELECT snapshot FROM play.games WHERE id = ${id.value}::uuid"
      .query[Json]
      .option
      .flatMap(_.toRight(CorruptRematchRecord("games", id, "missing snapshot")).liftTo[ConnectionIO])
      .flatMap(_.as[GameSnapshot].leftMap(_ => CorruptRematchRecord("games", id, "snapshot")).liftTo[ConnectionIO])
      .transact(xa)
      .timeout(SaveTimeout)

  /** Resolve an ambiguous write only after its transaction has released the successor lock. */
  private[play] def confirmsRematch(id: GameId, snapshot: GameSnapshot, expected: RematchStartup): IO[Boolean] =
    (for
      _ <- sql"SELECT game_id FROM play.rematch_successors WHERE game_id = ${id.value}::uuid FOR UPDATE"
        .query[java.util.UUID]
        .unique
      row <- sql"""SELECT g.snapshot, r.startup_phase, r.joined_white, r.joined_black
                   FROM play.rematch_successors r JOIN play.games g ON g.id = r.game_id
                   WHERE r.game_id = ${id.value}::uuid""".query[(Json, String, Boolean, Boolean)].unique
      saved <- row._1.as[GameSnapshot].leftMap(_ => CorruptRematchRecord("games", id, "snapshot")).liftTo[ConnectionIO]
    yield saved == snapshot && row._2 == expected.phase.stored && row._3 == expected.joined(Seat.White) &&
      row._4 == expected.joined(Seat.Black)).transact(xa).timeout(SaveTimeout)

  /** Startup and the operational/terminal snapshot share one commit. The row lock also fences restart recovery. */
  private[play] def saveRematch(id: GameId, snapshot: GameSnapshot, next: RematchStartup): IO[Unit] =
    (for
      row <- sql"""SELECT startup_phase, joined_white, joined_black, join_deadline_at, activated_at
                   FROM play.rematch_successors WHERE game_id = ${id.value}::uuid FOR UPDATE"""
        .query[(String, Boolean, Boolean, Instant, Option[Instant])]
        .unique
      now      <- sql"SELECT clock_timestamp()".query[Instant].unique
      existing <- sql"SELECT snapshot FROM play.games WHERE id = ${id.value}::uuid".query[Json].option
      prior    <- existing
        .traverse(_.as[GameSnapshot].leftMap(_ => CorruptRematchRecord("games", id, "snapshot")))
        .liftTo[ConnectionIO]
      (phase, white, black, deadline, priorActivated) = row
      joined = Option.when(white)(Seat.White).toSet ++ Option.when(black)(Seat.Black)
      same   = prior.contains(
        snapshot
      ) && phase == next.phase.stored && joined == next.joined
      allowed = !prior.exists(_.version > snapshot.version) && joined.subsetOf(next.joined) && next.joined.subsetOf(
        Set(Seat.White, Seat.Black)
      ) &&
        rematchPhaseAllows(phase, prior, snapshot, next, now, deadline)
      activated =
        if phase == "active" then priorActivated
        else Option.when(next.phase == RematchStartupPhase.Active)(now)
      _ <-
        if same then ().pure[ConnectionIO]
        else if !allowed then
          RematchTransitionRejected(
            id,
            phase == "awaiting_joins" && next.phase == RematchStartupPhase.Active && !now.isBefore(deadline)
          ).raiseError[ConnectionIO, Unit]
        else
          sql"""UPDATE play.rematch_successors SET startup_phase = ${next.phase.stored},
                startup_version = startup_version + 1, joined_white = ${next.joined(Seat.White)},
                joined_black = ${next.joined(Seat.Black)}, activated_at = $activated
                WHERE game_id = ${id.value}::uuid""".update.run *>
            saveTransaction(id, snapshot, retainTechnicalAbort = true)
    yield ()).transact(xa).timeout(SaveTimeout)

  private def rematchPhaseAllows(
      phase: String,
      prior: Option[GameSnapshot],
      snapshot: GameSnapshot,
      next: RematchStartup,
      now: Instant,
      deadline: Instant
  ): Boolean =
    phase match
      case "awaiting_joins" =>
        next.phase match
          case RematchStartupPhase.AwaitingJoins => !snapshot.started && !snapshot.ended && next.activatedAt.isEmpty
          case RematchStartupPhase.Active        =>
            snapshot.started && !snapshot.ended && next.joined.size == 2 &&
            now.isBefore(deadline) && next.activatedAt.isDefined
          case RematchStartupPhase.Aborted => snapshot.ended && next.activatedAt.isEmpty
      case "active"  => next.phase == RematchStartupPhase.Active && snapshot.started && !prior.exists(_.ended)
      case "aborted" => next.phase == RematchStartupPhase.Aborted && snapshot.ended && !prior.exists(_.ended)
      case _         => false

  // ── OutboxStore ─────────────────────────────────────────────────────────────

  def due(limit: Int): IO[List[OutboxRow]] =
    sql"""SELECT game_id::text, payload, attempts FROM play.outbox
          WHERE delivered_at IS NULL AND NOT failed_permanently AND next_attempt_at <= now()
          ORDER BY next_attempt_at
          LIMIT ${limit.toLong}"""
      .query[(String, Json, Int)]
      .to[List]
      .transact(xa)
      .timed("outbox.due")
      .map(_.map((id, payload, attempts) => OutboxRow(GameId(id), payload, attempts)))

  def markDelivered(gameId: GameId): IO[Unit] =
    sql"""UPDATE play.outbox SET delivered_at = now(), last_error = NULL
          WHERE game_id = ${gameId.value}::uuid""".update.run.transact(xa).void.timed("outbox.markDelivered")

  def markRetry(gameId: GameId, attempts: Int, retryIn: FiniteDuration, error: String): IO[Unit] =
    sql"""UPDATE play.outbox
          SET attempts = $attempts, next_attempt_at = now() + make_interval(secs => ${retryIn.toSeconds.toDouble}),
              last_error = $error
          WHERE game_id = ${gameId.value}::uuid""".update.run.transact(xa).void.timed("outbox.markRetry")

  def markParked(gameId: GameId, error: String): IO[Unit] =
    sql"""UPDATE play.outbox
          SET failed_permanently = true, attempts = attempts + 1, last_error = $error
          WHERE game_id = ${gameId.value}::uuid""".update.run.transact(xa).void.timed("outbox.markParked")

  // ── ClientReportStore ───────────────────────────────────────────────────────

  /** See [[ClientReportStore.insertClientReport]]. Same first-write-wins shape as the outbox enqueue in `save`, but the
    * key is the report's own idempotency UUID — a browser game never has a `games` row to reference.
    */
  def insertClientReport(id: GameId, payload: Json): IO[Boolean] =
    sql"""INSERT INTO play.client_reports (report_id, payload)
          VALUES (${id.value}::uuid, $payload)
          ON CONFLICT (report_id) DO NOTHING""".update.run
      .transact(xa)
      .timed("insertClientReport")
      .map(_ == 1)

  /** See [[ClientReportStore.clientReports]] — a mirror of the OutboxStore methods above over `client_reports`, so one
    * `IngestDeliverer` drains each queue with identical semantics.
    */
  val clientReports: OutboxStore = new OutboxStore:
    def due(limit: Int): IO[List[OutboxRow]] =
      sql"""SELECT report_id::text, payload, attempts FROM play.client_reports
            WHERE delivered_at IS NULL AND NOT failed_permanently AND next_attempt_at <= now()
            ORDER BY next_attempt_at
            LIMIT ${limit.toLong}"""
        .query[(String, Json, Int)]
        .to[List]
        .transact(xa)
        .timed("clientReports.due")
        .map(_.map((id, payload, attempts) => OutboxRow(GameId(id), payload, attempts)))

    def markDelivered(gameId: GameId): IO[Unit] =
      sql"""UPDATE play.client_reports SET delivered_at = now(), last_error = NULL
            WHERE report_id = ${gameId.value}::uuid""".update.run.transact(xa).void.timed("clientReports.markDelivered")

    def markRetry(gameId: GameId, attempts: Int, retryIn: FiniteDuration, error: String): IO[Unit] =
      sql"""UPDATE play.client_reports
            SET attempts = $attempts, next_attempt_at = now() + make_interval(secs => ${retryIn.toSeconds.toDouble}),
                last_error = $error
            WHERE report_id = ${gameId.value}::uuid""".update.run.transact(xa).void.timed("clientReports.markRetry")

    def markParked(gameId: GameId, error: String): IO[Unit] =
      sql"""UPDATE play.client_reports
            SET failed_permanently = true, attempts = attempts + 1, last_error = $error
            WHERE report_id = ${gameId.value}::uuid""".update.run.transact(xa).void.timed("clientReports.markParked")

  // ── GameArchiveStore ────────────────────────────────────────────────────────

  def archiveFor(id: GameId): IO[Option[ArchivedGame]] =
    sql"""SELECT payload, finished_at, origin, sporting_eligible
          FROM play.game_archive WHERE game_id = ${id.value}::uuid"""
      .query[(Json, Instant, String, Boolean)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(
        _.map((payload, finishedAt, origin, eligible) =>
          ArchivedGame(payload, finishedAt, PgGameStore.storedOrigin(origin), eligible)
        )
      )

  /** See [[GameArchiveStore.backfillArchive]]. `LEFT JOIN game_results` rather than an inner one so a game missing its
    * projection row still gets archived (falling back to `games.updated_at` for `finished_at`) instead of being
    * silently stranded — the archive is the durable record, and it should not depend on another projection being
    * intact.
    *
    * Each row is inserted in its own transaction, not one per batch: an interrupted run then leaves every row it
    * already converted committed, and the cursor simply restarts from the last `game_id` the caller logged.
    */
  def backfillArchive(after: Option[GameId], limit: Int): IO[ArchiveBackfillBatch] =
    val cursor = after.map(_.value).getOrElse(PgGameStore.ZeroUuid)
    sql"""SELECT g.id::text, g.snapshot, COALESCE(r.finished_at, g.updated_at)
          FROM play.games g
          LEFT JOIN play.game_results r ON r.game_id = g.id
          WHERE g.status = 'ended'
            AND g.id > $cursor::uuid
            AND NOT EXISTS (SELECT 1 FROM play.game_archive a WHERE a.game_id = g.id)
          ORDER BY g.id
          LIMIT ${limit.toLong}"""
      .query[(String, Json, Instant)]
      .to[List]
      .transact(xa)
      .timeout(PgGameStore.BackfillTimeout)
      .flatMap { rows =>
        rows
          .traverse { (id, json, finishedAt) =>
            PgGameStore.archivableEntry(json) match
              case Left(reason) =>
                // Never silently dropped, and the cursor still moves past it (see ArchiveBackfillBatch). The reason is
                // spelled out because a run over tens of thousands of rows is useless to an operator who cannot tell an
                // expected skip from one worth investigating.
                Console[IO].errorln(s"[play][backfill] game $id skipped: $reason").as(0)
              case Right(entry) =>
                sql"""INSERT INTO play.game_archive (game_id, payload, finished_at, origin, sporting_eligible)
                      VALUES ($id::uuid, ${entry.payload}, $finishedAt, ${entry.origin.wireName},
                              ${entry.sportingEligible})
                      ON CONFLICT (game_id) DO NOTHING""".update.run
                  .transact(xa)
                  .timeout(PgGameStore.BackfillTimeout)
          }
          .map { inserts =>
            val inserted = inserts.sum
            ArchiveBackfillBatch(
              lastId = rows.lastOption.map((id, _, _) => GameId(id)),
              scanned = rows.size,
              inserted = inserted,
              skipped = rows.size - inserted
            )
          }
      }

  // ── RetentionStore ──────────────────────────────────────────────────────────

  /** See [[RetentionStore.pruneOnce]]. One transaction for the whole batch: the two deletes are ordered by the V2
    * foreign key (`outbox.game_id REFERENCES games(id)`, no `ON DELETE`), so a snapshot can only go once its outbox row
    * has, and doing both atomically means a crash can never leave a game whose outbox row is gone while the row that
    * needed it survives. Bounding the batch — rather than one giant statement — is what keeps that transaction short.
    *
    * Two rules make this safe to run against live data:
    *   - only `status = 'ended'` rows are ever considered, so a game in progress is untouchable regardless of age (boot
    *     resume reads `WHERE status='active'`, and pruning a live snapshot would forfeit a real game);
    *   - a snapshot is dropped only when its history is preserved elsewhere — an archive row exists, or the game was
    *     aborted and therefore has no history to serve by design (`GameArchive.payload` excludes exactly those). An
    *     ended, non-aborted game with no archive row is RETAINED and counted, never quietly destroyed.
    *
    * A parked outbox row (`failed_permanently`) is left alone for inspection, which by the FK also pins its snapshot —
    * the `NOT EXISTS (outbox)` guard below needs no special case for it.
    *
    * Delivered `client_reports` rows (#212) are pruned by the same rule as delivered outbox rows — the row has done its
    * job — and parked ones are likewise kept for inspection. They join this transaction for the summary count only:
    * with no FK anywhere, they have no ordering relationship with the other two deletes.
    */
  def pruneOnce(olderThan: Instant, limit: Int): IO[RetentionSweep] =
    val deleteOutbox =
      sql"""DELETE FROM play.outbox
            WHERE game_id IN (
              SELECT o.game_id FROM play.outbox o
              WHERE o.delivered_at IS NOT NULL
                AND NOT o.failed_permanently
                AND o.delivered_at < $olderThan
              ORDER BY o.game_id
              LIMIT ${limit.toLong}
            )""".update.run

    val deleteClientReports =
      sql"""DELETE FROM play.client_reports
            WHERE report_id IN (
              SELECT c.report_id FROM play.client_reports c
              WHERE c.delivered_at IS NOT NULL
                AND NOT c.failed_permanently
                AND c.delivered_at < $olderThan
              ORDER BY c.report_id
              LIMIT ${limit.toLong}
            )""".update.run

    val deleteSnapshots =
      sql"""DELETE FROM play.games
            WHERE id IN (
              SELECT g.id FROM play.games g
              LEFT JOIN play.game_results r ON r.game_id = g.id
              WHERE g.status = 'ended'
                AND g.updated_at < $olderThan
                AND NOT EXISTS (SELECT 1 FROM play.outbox o WHERE o.game_id = g.id)
                AND (
                  EXISTS (SELECT 1 FROM play.game_archive a WHERE a.game_id = g.id)
                  OR r.termination = 'aborted'
                )
              ORDER BY g.id
              LIMIT ${limit.toLong}
            )""".update.run

    // Counted, not deleted: the ended snapshots this pass refuses to touch because their history exists nowhere else.
    val countRetained =
      sql"""SELECT count(*) FROM play.games g
            LEFT JOIN play.game_results r ON r.game_id = g.id
            WHERE g.status = 'ended'
              AND g.updated_at < $olderThan
              AND NOT EXISTS (SELECT 1 FROM play.game_archive a WHERE a.game_id = g.id)
              AND COALESCE(r.termination, '') <> 'aborted'""".query[Int].unique

    // Only on a batch that removed nothing — see `RetentionSweep.retainedUnarchived`. This count is a whole-table
    // aggregate with no LIMIT, and `Retention.drain` reads it exclusively from the terminal batch, so computing it on
    // every page would scan the table once per page to throw the answer away (~47 wasted scans on the first real run).
    (deleteOutbox, deleteSnapshots, deleteClientReports)
      .flatMapN { (outboxDeleted, snapshotsDeleted, reportsDeleted) =>
        if outboxDeleted == 0 && snapshotsDeleted == 0 && reportsDeleted == 0 then
          countRetained.map(RetentionSweep(outboxDeleted, snapshotsDeleted, reportsDeleted, _))
        else RetentionSweep(outboxDeleted, snapshotsDeleted, reportsDeleted, 0).pure[ConnectionIO]
      }
      .transact(xa)
      .timeout(PgGameStore.BackfillTimeout)

  // ── BotStore ────────────────────────────────────────────────────────────────

  /** Claim the identity atomically: the primary key makes a concurrent double-register lose cleanly. */
  def register(team: String, name: String, tokenHash: String, owner: Option[String]): IO[Boolean] =
    val insert =
      sql"""INSERT INTO play.bots (team, name, token_hash, owner_external_id)
            VALUES ($team, $name, $tokenHash, $owner)
            ON CONFLICT (team, name) DO NOTHING""".update.run
    owner
      .fold(insert): ownerExternalId =>
        for
          _    <- userAuthorityFence(ownerExternalId)
          live <- lockUserAuthorityAccount(ownerExternalId)
          rows <- if live then insert else 0.pure[ConnectionIO]
        yield rows
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_ == 1)

  /** See [[BotStore.claimOwner]]. One statement: the `WHERE` accepts only an unowned row or one this account already
    * owns, so a concurrent claim by another account cannot slip between a read and a write. Zero rows updated is then
    * ambiguous on purpose-free grounds — it means either "not registered" or "someone else owns it" — so the follow-up
    * read distinguishes them for the caller's status code rather than guessing.
    */
  def claimOwner(team: String, name: String, ownerExternalId: String): IO[OwnerClaim] =
    val actor   = WebhookActor(WebhookActorKind.Owner, ownerExternalId)
    val context = WebhookRequestContext(None)
    (for
      _             <- userAuthorityFence(ownerExternalId)
      authorityLive <- lockUserAuthorityAccount(ownerExternalId)
      result        <-
        if !authorityLive then OwnerClaim.ClaimedByAnother.pure[ConnectionIO]
        else
          for
            _      <- webhookFence(team, name)
            locked <- lockWebhookBot(team, name)
            now    <- databaseClock
            botOpt <- locked.traverse(expirePendingWebhookSetup(_, now, context))
            result <- botOpt match
              case None => OwnerClaim.NotRegistered.pure[ConnectionIO]
              case Some(bot) if bot.ownerExternalId.exists(_ != ownerExternalId) =>
                OwnerClaim.ClaimedByAnother.pure[ConnectionIO]
              case Some(bot) if bot.ownerExternalId.contains(ownerExternalId) =>
                OwnerClaim.Claimed.pure[ConnectionIO]
              case Some(bot) =>
                claimUnownedWebhookBot(bot, ownerExternalId, actor, now, context)
          yield result
    yield result)
      .transact(xa)
      .timeout(SaveTimeout)

  private def claimUnownedWebhookBot(
      bot: WebhookBotControl,
      ownerExternalId: String,
      actor: WebhookActor,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[OwnerClaim] =
    val nextRevision = UUID.randomUUID()
    for
      registrationId <- activeRegistrationId(bot)
      pending        <- pendingWebhookSetup(bot)
      _              <- pending.traverse_ { setup =>
        terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, now) *>
          auditWebhookTx(
            actor,
            bot,
            WebhookSetupInvalidateAction,
            context,
            WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
            Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "ownership_change".asJson)
          )
      }
      _ <- sql"""UPDATE play.bots
                 SET owner_external_id = $ownerExternalId,
                     ownership_generation = ownership_generation + 1,
                     webhook_revision = $nextRevision
                 WHERE team = ${bot.team} AND name = ${bot.name} AND owner_external_id IS NULL""".update.run
      _ <- auditWebhookTx(
        actor,
        bot,
        "webhook.authority.owner_claim",
        context,
        WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
        Json.obj(
          "ownershipGenerationBefore" -> bot.ownershipGeneration.asJson,
          "ownershipGenerationAfter"  -> (bot.ownershipGeneration + 1L).asJson
        )
      )
    yield OwnerClaim.Claimed

  def releaseOwner(team: String, name: String, ownerExternalId: String): IO[Boolean] =
    val actor   = WebhookActor(WebhookActorKind.Owner, ownerExternalId)
    val context = WebhookRequestContext(None)
    (for
      _      <- userAuthorityFence(ownerExternalId)
      _      <- lockUserAuthorityAccount(ownerExternalId)
      _      <- webhookFence(team, name)
      locked <- lockWebhookBot(team, name)
      now    <- databaseClock
      botOpt <- locked.traverse(expirePendingWebhookSetup(_, now, context))
      result <- botOpt match
        case Some(bot) if bot.ownerExternalId.contains(ownerExternalId) =>
          val nextRevision = UUID.randomUUID()
          for
            registrationId <- activeRegistrationId(bot)
            pending        <- pendingWebhookSetup(bot)
            _              <- pending.traverse_ { setup =>
              terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, now) *>
                auditWebhookTx(
                  actor,
                  bot,
                  WebhookSetupInvalidateAction,
                  context,
                  WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
                  Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "ownership_change".asJson)
                )
            }
            _ <- sql"""UPDATE play.bots
                       SET owner_external_id = NULL,
                           ownership_generation = ownership_generation + 1,
                           webhook_revision = $nextRevision
                       WHERE team = $team AND name = $name AND owner_external_id = $ownerExternalId""".update.run
            _ <- auditWebhookTx(
              actor,
              bot,
              "webhook.authority.owner_release",
              context,
              WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
              Json.obj(
                "ownershipGenerationBefore" -> bot.ownershipGeneration.asJson,
                "ownershipGenerationAfter"  -> (bot.ownershipGeneration + 1L).asJson
              )
            )
          yield true
        case _ => false.pure[ConnectionIO]
    yield result)
      .transact(xa)
      .timeout(SaveTimeout)

  /** The bot listings (this one, [[adminBots]], [[catalogBots]]) all show ONE rating per card, so each picks a category
    * and says which: [[RatingCategory.Default]], the same scale an unqualified `/leaderboard` answers on, so a card and
    * the board can never quote different numbers for the same bot.
    *
    * `LEFT JOIN` with a `COALESCE` to `Glicko.Initial`, not the board's inner join: a listing must show every bot it is
    * asked about — an owner's own bot, an admin's inventory, a catalog card the operator opened — including one that
    * has never played this category and therefore has no row (V21 is sparse). Unrated reads as the fresh state here
    * rather than as a missing row, which is what the single-scale columns used to give these queries for free.
    */
  def botsOwnedBy(ownerExternalId: String): IO[List[OwnedBot]] =
    sql"""SELECT b.team, b.name,
                 COALESCE(r.rating, ${Glicko.Initial.rating}), COALESCE(r.rd, ${Glicko.Initial.deviation}),
                 b.on_ladder, b.open_to_humans
          FROM play.bots b
          LEFT JOIN play.bot_ratings r
            ON r.team = b.team AND r.name = b.name AND r.category = ${RatingCategory.Default.wireName}
          WHERE b.owner_external_id = $ownerExternalId
          ORDER BY COALESCE(r.rating, ${Glicko.Initial.rating}) DESC, b.team, b.name"""
      .query[(String, String, Double, Double, Boolean, Boolean)]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map(OwnedBot.apply.tupled))

  def authenticate(tokenHash: String): IO[Option[Principal.Bot]] =
    sql"""SELECT team, name FROM play.bots WHERE token_hash = $tokenHash"""
      .query[(String, String)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map(Principal.Bot(_, _)))

  def botManifest(bot: Principal.Bot): IO[Option[BotManifestState]] =
    manifestRow(bot)
      .query[(Option[UUID], Option[Json])]
      .option
      .flatMap(_.traverse((revision, manifest) => decodeManifest(revision, manifest)))
      .transact(xa)
      .timeout(SaveTimeout)

  def replaceBotManifest(bot: Principal.Bot, expectedRevision: String, manifest: BotManifest): IO[BotManifestWrite] =
    IO(UUID.randomUUID()).flatMap: nextRevision =>
      (manifestRow(bot) ++ fr"FOR UPDATE")
        .query[(Option[UUID], Option[Json])]
        .option
        .flatMap:
          case None                     => BotManifestWrite.NotRegistered.pure[ConnectionIO]
          case Some((revision, stored)) =>
            decodeManifest(revision, stored).flatMap: current =>
              current.replace(expectedRevision, nextRevision.toString, manifest) match
                case result @ BotManifestWrite.Accepted(next) if next != current =>
                  sql"""UPDATE play.bots SET manifest = ${manifest.asJson}, manifest_revision = $nextRevision
                        WHERE team = ${bot.team} AND name = ${bot.name}""".update.run.as(result)
                case result => result.pure[ConnectionIO]
        .transact(xa)
        .timeout(SaveTimeout)

  private def manifestRow(bot: Principal.Bot): Fragment =
    fr"""SELECT manifest_revision, manifest FROM play.bots WHERE team = ${bot.team} AND name = ${bot.name}"""

  private def decodeManifest(revision: Option[UUID], stored: Option[Json]): ConnectionIO[BotManifestState] =
    stored
      .traverse(_.as[BotManifest])
      .liftTo[ConnectionIO]
      .map: manifest =>
        revision.fold(BotManifestState.empty)(value => BotManifestState(value.toString, manifest))

  def rotate(team: String, name: String, newTokenHash: String): IO[Boolean] =
    sql"""UPDATE play.bots SET token_hash = $newTokenHash, rotated_at = now()
          WHERE team = $team AND name = $name""".update.run
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_ == 1)

  def ratingOf(team: String, name: String): IO[Option[BotRating]] =
    sql"""SELECT on_ladder, owner_external_id
          FROM play.bots WHERE team = $team AND name = $name"""
      .query[(Boolean, Option[String])]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map(PgGameStore.toBotRating))

  /** `RETURNING` in the same statement: the update and the read of its result are one round trip, so there's no window
    * for a concurrent change to make the returned state stale.
    */
  def setOnLadder(team: String, name: String, onLadder: Boolean): IO[Option[BotRating]] =
    sql"""UPDATE play.bots SET on_ladder = $onLadder WHERE team = $team AND name = $name
          RETURNING on_ladder, owner_external_id"""
      .query[(Boolean, Option[String])]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map(PgGameStore.toBotRating))

  /** The scheduler's whole candidate read in one query (#189): being on the ladder, the declared capacity, and the
    * catalog flag that reserves part of it all come off the same row, so there is no reason to make it three.
    */
  def onLadderCandidates: IO[List[BotSeatPolicy]] =
    sql"""SELECT team, name, max_concurrent_games, open_to_humans
          FROM play.bots WHERE on_ladder = true"""
      .query[(String, String, Int, Boolean)]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (team, name, limit, open) => BotSeatPolicy(Principal.Bot(team, name), limit, open) })

  def seatPolicyOf(team: String, name: String): IO[Option[BotSeatPolicy]] =
    sql"""SELECT max_concurrent_games, open_to_humans
          FROM play.bots WHERE team = $team AND name = $name"""
      .query[(Int, Boolean)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (limit, open) => BotSeatPolicy(Principal.Bot(team, name), limit, open) })

  /** `RETURNING` in the same statement, same no-stale-window reasoning as `setOnLadder`. The value is range-checked by
    * the caller and again by `bots_max_concurrent_games_range`; the constraint is the backstop, not the validation.
    */
  def setMaxConcurrentGames(team: String, name: String, maxConcurrentGames: Int): IO[Option[BotSeatPolicy]] =
    sql"""UPDATE play.bots SET max_concurrent_games = $maxConcurrentGames
          WHERE team = $team AND name = $name
          RETURNING max_concurrent_games, open_to_humans"""
      .query[(Int, Boolean)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (limit, open) => BotSeatPolicy(Principal.Bot(team, name), limit, open) })

  /** `RETURNING` in the same statement (same no-stale-window reasoning as `setOnLadder`): open the bot and set its
    * description in one write, then read the persisted state back. `None` if no such registered identity.
    */
  def openToHumans(team: String, name: String, description: Option[String]): IO[Option[BotCatalogState]] =
    sql"""UPDATE play.bots SET open_to_humans = true, description = $description
          WHERE team = $team AND name = $name
          RETURNING open_to_humans, description"""
      .query[(Boolean, Option[String])]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (open, desc) => BotCatalogState(open, desc) })

  def closeToHumans(team: String, name: String): IO[Option[BotCatalogState]] =
    sql"""UPDATE play.bots SET open_to_humans = false WHERE team = $team AND name = $name
          RETURNING open_to_humans, description"""
      .query[(Boolean, Option[String])]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (open, desc) => BotCatalogState(open, desc) })

  def openToHumansBots: IO[List[Principal.Bot]] =
    sql"""SELECT team, name FROM play.bots WHERE open_to_humans = true"""
      .query[(String, String)]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map(Principal.Bot(_, _)))

  // ── AdminBotStore (#273) ────────────────────────────────────────────────────

  /** The administrator's complete inventory (#313), including bots no public read can surface because they are neither
    * on the ladder nor open to humans (or still provisional). This stays a plain SELECT rather than [[adminTx]]:
    * `admin_actions` records changes, never views.
    */
  def adminBots: IO[List[AdminBotListing]] =
    sql"""SELECT b.team, b.name,
                 COALESCE(r.rating, ${Glicko.Initial.rating}), COALESCE(r.rd, ${Glicko.Initial.deviation}),
                 b.on_ladder, b.open_to_humans, b.description,
                 b.max_concurrent_games,
                 b.owner_external_id IS NOT NULL,
                 w.url, w.verified_at, w.capabilities, w.last_failure_at, w.last_failure_reason
          FROM play.bots b
          LEFT JOIN play.bot_ratings r
            ON r.team = b.team AND r.name = b.name AND r.category = ${RatingCategory.Default.wireName}
          LEFT JOIN play.bot_webhooks w
            ON w.team = b.team AND w.name = b.name
          ORDER BY COALESCE(r.rating, ${Glicko.Initial.rating}) DESC, b.team, b.name"""
      .query[
        (
            String,
            String,
            Double,
            Double,
            Boolean,
            Boolean,
            Option[String],
            Int,
            Boolean,
            Option[String],
            Option[Instant],
            Option[List[String]],
            Option[Instant],
            Option[String]
        )
      ]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map {
        case (
              team,
              name,
              rating,
              rd,
              onLadder,
              openToHumans,
              description,
              maxConcurrentGames,
              owned,
              wUrl,
              wVerifiedAt,
              wCapabilities,
              wLastFailureAt,
              wLastFailureReason
            ) =>
          val webhook = for
            url        <- wUrl
            verifiedAt <- wVerifiedAt
          yield AdminBotWebhook(
            url = url,
            verifiedAt = verifiedAt,
            capabilities = webhookCapabilities(wCapabilities.getOrElse(Nil)),
            lastFailure = (wLastFailureAt, wLastFailureReason).mapN(AdminWebhookFailure.apply)
          )
          AdminBotListing(
            team = team,
            name = name,
            rating = rating,
            rd = rd,
            onLadder = onLadder,
            openToHumans = openToHumans,
            description = description,
            maxConcurrentGames = maxConcurrentGames,
            owned = owned,
            webhook = webhook
          )
      })

  /** One admin mutation and its `admin_actions` row in a single transaction (V19, the `renameTx` shape): a crash can
    * never leave the action applied but unrecorded. The row is written only when the mutation found its bot — the table
    * records what happened, not what was attempted.
    */
  private def adminTx[A](adminUserId: String, team: String, name: String, action: String, detail: Option[String])(
      mutation: ConnectionIO[Option[A]]
  ): IO[Option[A]] =
    mutation
      .flatMap { result =>
        sql"""INSERT INTO play.admin_actions (admin_user_id, team, name, action, detail)
              VALUES ($adminUserId::uuid, $team, $name, $action, $detail)""".update.run.void
          .whenA(result.isDefined)
          .as(result)
      }
      .transact(xa)
      .timeout(SaveTimeout)

  def adminSetOnLadder(adminUserId: String, team: String, name: String, onLadder: Boolean): IO[Option[BotRating]] =
    adminTx(adminUserId, team, name, action = if onLadder then "ladder.join" else "ladder.leave", detail = None) {
      sql"""UPDATE play.bots SET on_ladder = $onLadder WHERE team = $team AND name = $name
            RETURNING on_ladder, owner_external_id"""
        .query[(Boolean, Option[String])]
        .option
    }.map(_.map(PgGameStore.toBotRating))

  def adminOpenToHumans(
      adminUserId: String,
      team: String,
      name: String,
      description: Option[String]
  ): IO[Option[BotCatalogState]] =
    adminTx(adminUserId, team, name, action = "catalog.open", detail = description) {
      sql"""UPDATE play.bots SET open_to_humans = true, description = $description
            WHERE team = $team AND name = $name
            RETURNING open_to_humans, description"""
        .query[(Boolean, Option[String])]
        .option
    }.map(_.map { case (open, desc) => BotCatalogState(open, desc) })

  def adminCloseToHumans(adminUserId: String, team: String, name: String): IO[Option[BotCatalogState]] =
    adminTx(adminUserId, team, name, action = "catalog.close", detail = None) {
      sql"""UPDATE play.bots SET open_to_humans = false WHERE team = $team AND name = $name
            RETURNING open_to_humans, description"""
        .query[(Boolean, Option[String])]
        .option
    }.map(_.map { case (open, desc) => BotCatalogState(open, desc) })

  def adminSetDescription(
      adminUserId: String,
      team: String,
      name: String,
      description: Option[String]
  ): IO[Option[BotCatalogState]] =
    adminTx(adminUserId, team, name, action = "catalog.describe", detail = description) {
      sql"""UPDATE play.bots SET description = $description WHERE team = $team AND name = $name
            RETURNING open_to_humans, description"""
        .query[(Boolean, Option[String])]
        .option
    }.map(_.map { case (open, desc) => BotCatalogState(open, desc) })

  def adminRotate(adminUserId: String, team: String, name: String, newTokenHash: String): IO[Boolean] =
    adminTx(adminUserId, team, name, action = "token.rotate", detail = None) {
      sql"""UPDATE play.bots SET token_hash = $newTokenHash, rotated_at = now()
            WHERE team = $team AND name = $name""".update.run
        .map(rows => Option.when(rows == 1)(()))
    }.map(_.isDefined)

  def adminSetMaxConcurrentGames(
      adminUserId: String,
      team: String,
      name: String,
      maxConcurrentGames: Int
  ): IO[Option[BotSeatPolicy]] =
    (for
      oldLimit <- sql"""SELECT max_concurrent_games FROM play.bots WHERE team = $team AND name = $name FOR UPDATE"""
        .query[Int]
        .option
      result <- oldLimit.traverse { before =>
        val detail = s"$before -> $maxConcurrentGames"
        sql"""UPDATE play.bots SET max_concurrent_games = $maxConcurrentGames
              WHERE team = $team AND name = $name
              RETURNING open_to_humans"""
          .query[Boolean]
          .unique
          .flatMap { open =>
            sql"""INSERT INTO play.admin_actions (admin_user_id, team, name, action, detail)
                  VALUES ($adminUserId::uuid, $team, $name, 'capacity.set', $detail)""".update.run
              .as(BotSeatPolicy(Principal.Bot(team, name), maxConcurrentGames, open))
          }
      }
    yield result)
      .transact(xa)
      .timeout(SaveTimeout)

  /** Catalog cards for `GET /lobby/bots` (ADR-0014): the open-to-humans bots with their rating summary and blurb, best
    * rating first. Needs no `game_results` join, unlike the leaderboard. `max_concurrent_games` (#189) rides along in
    * the same row so the route can derive `available` with a pure in-memory registry lookup per card, rather than a
    * second query per bot (#224).
    *
    * One card, one rating, in [[RatingCategory.Default]] — see [[botsOwnedBy]] for the join's rationale. The catalog
    * offers controls spanning all three categories (`1+1` through `10+10`), so a per-control rating on the card would
    * be the more informative answer; that is a wire question for the SPA's own picker (rabestro/dicechess-play#258)
    * rather than something to guess at here.
    */
  def catalogBots: IO[List[BotCatalogListing]] =
    sql"""SELECT b.team, b.name,
                 COALESCE(r.rating, ${Glicko.Initial.rating}), COALESCE(r.rd, ${Glicko.Initial.deviation}),
                 b.description, b.max_concurrent_games, b.manifest
          FROM play.bots b
          LEFT JOIN play.bot_ratings r
            ON r.team = b.team AND r.name = b.name AND r.category = ${RatingCategory.Default.wireName}
          WHERE b.open_to_humans = true
          ORDER BY COALESCE(r.rating, ${Glicko.Initial.rating}) DESC, b.team, b.name"""
      .query[(String, String, Double, Double, Option[String], Int, Option[Json])]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .flatMap(_.traverse { case (team, name, rating, rd, description, maxConcurrentGames, stored) =>
        stored
          .traverse(_.as[BotManifest])
          .liftTo[IO]
          .map: manifest =>
            BotCatalogListing(
              team,
              name,
              rating,
              rd,
              description,
              maxConcurrentGames,
              BotManifest.availableRulesets(manifest)
            )
      })

  // ── WebhookStore (F.2, #104) ────────────────────────────────────────────────

  final private case class WebhookBotControl(
      team: String,
      name: String,
      incarnationId: UUID,
      revision: UUID,
      ownerExternalId: Option[String],
      ownershipGeneration: Long
  )

  final private case class PendingWebhookSetupRow(
      setupId: UUID,
      kind: WebhookSetupKind,
      actorKind: String,
      actorId: String,
      authorityGeneration: String,
      activationRevision: UUID,
      candidateUrl: String,
      candidateSecret: String,
      candidateCapabilities: Option[List[String]],
      createdAt: Instant,
      expiresAt: Instant,
      attempts: Int,
      leaseId: Option[UUID],
      leaseExpiresAt: Option[Instant]
  )

  final private case class WebhookAuditTransition(
      beforeRevision: UUID,
      afterRevision: UUID,
      beforeRegistrationId: Option[UUID],
      afterRegistrationId: Option[UUID]
  )

  private val WebhookSetupInvalidateAction = "webhook.setup.invalidate"

  private def webhookFence(team: String, name: String): ConnectionIO[Unit] =
    val key = s"${team.length}:$team$name"
    sql"""SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($key, 0))""".query[Int].unique.void

  /** Account deletion and every owner/admin control-plane transaction acquire this fence before any bot fence. The row
    * lock additionally serializes a direct `is_active` revocation that does not know about the advisory-lock protocol.
    */
  private def userAuthorityFence(ownerExternalId: String): ConnectionIO[Unit] =
    val identity = userAuthorityId(ownerExternalId).fold(ownerExternalId)(_.toString)
    val key      = s"webhook-user-authority:$identity"
    sql"""SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($key, 0))""".query[Int].unique.void

  private def userAuthorityId(ownerExternalId: String): Option[UUID] =
    scala.util.Try(UUID.fromString(ownerExternalId.stripPrefix("user:"))).toOption

  private def sameUserAuthority(left: String, right: String): Boolean =
    (userAuthorityId(left), userAuthorityId(right)).mapN(_ == _).getOrElse(left == right)

  private def lockUserAuthorityAccount(ownerExternalId: String): ConnectionIO[Boolean] =
    userAuthorityId(ownerExternalId).fold(false.pure[ConnectionIO]): userId =>
      sql"""SELECT is_active FROM play.users WHERE id = $userId FOR UPDATE"""
        .query[Boolean]
        .option
        .map(_.contains(true))

  private def lockWebhookBot(team: String, name: String): ConnectionIO[Option[WebhookBotControl]] =
    sql"""SELECT incarnation_id, webhook_revision, owner_external_id, ownership_generation
          FROM play.bots
          WHERE team = $team AND name = $name
          FOR UPDATE"""
      .query[(UUID, UUID, Option[String], Long)]
      .option
      .map(_.map { case (incarnation, revision, owner, generation) =>
        WebhookBotControl(team, name, incarnation, revision, owner, generation)
      })

  private def webhookSetupKind(value: String): WebhookSetupKind =
    WebhookSetupKind.values
      .find(_.wireName == value)
      .getOrElse(throw new IllegalStateException(s"invalid stored webhook setup kind: $value"))

  private def webhookTerminalStatus(value: String): WebhookSetupTerminalStatus =
    WebhookSetupTerminalStatus.values
      .find(_.wireName == value)
      .getOrElse(throw new IllegalStateException(s"invalid stored webhook setup status: $value"))

  private def pendingWebhookSetup(bot: WebhookBotControl): ConnectionIO[Option[PendingWebhookSetupRow]] =
    sql"""SELECT setup_id, kind, actor_kind, actor_id, authority_generation, activation_revision,
                 candidate_url, candidate_secret, candidate_capabilities, created_at, expires_at,
                 activation_attempts, lease_id, lease_expires_at
          FROM play.bot_webhook_setups
          WHERE team = ${bot.team} AND name = ${bot.name}
            AND bot_incarnation_id = ${bot.incarnationId} AND status = 'pending'"""
      .query[
        (
            UUID,
            String,
            String,
            String,
            String,
            UUID,
            String,
            String,
            Option[List[String]],
            Instant,
            Instant,
            Int,
            Option[UUID],
            Option[Instant]
        )
      ]
      .option
      .map(_.map {
        case (
              setupId,
              kind,
              actorKind,
              actorId,
              authorityGeneration,
              activationRevision,
              candidateUrl,
              candidateSecret,
              capabilities,
              createdAt,
              expiresAt,
              attempts,
              leaseId,
              leaseExpiresAt
            ) =>
          PendingWebhookSetupRow(
            setupId,
            webhookSetupKind(kind),
            actorKind,
            actorId,
            authorityGeneration,
            activationRevision,
            candidateUrl,
            candidateSecret,
            capabilities,
            createdAt,
            expiresAt,
            attempts,
            leaseId,
            leaseExpiresAt
          )
      })

  private def actorAuthorized(bot: WebhookBotControl, actor: WebhookActor): Boolean = actor.kind match
    case WebhookActorKind.Owner => bot.ownerExternalId.contains(actor.id)
    case WebhookActorKind.Admin => true
    case _                      => false

  /** Lifecycle deadlines are compared against the database clock so replicas with skewed JVM clocks cannot steal a live
    * activation lease, extend a setup, or reset a shared verification budget early.
    */
  private def databaseClock: ConnectionIO[Instant] =
    sql"SELECT clock_timestamp()".query[Instant].unique

  private def adminAuthorityFence: ConnectionIO[Unit] =
    sql"SELECT 1 FROM pg_advisory_xact_lock(hashtextextended('webhook-admin-authority', 0))"
      .query[Int]
      .unique
      .void

  private def soleLiveAdminAuthorityGeneration(at: Instant): ConnectionIO[Option[String]] =
    val liveAfter = at.minusMillis(WebhookManagementStore.AdminHeartbeatLiveness.toMillis)
    sql"""SELECT min(authority_generation)
          FROM play.webhook_admin_authority_generations
          WHERE heartbeat_at > $liveAfter
          HAVING count(*) = 1""".query[String].option

  private def adminAuthorityGenerationLive(generation: String): ConnectionIO[Boolean] =
    databaseClock.flatMap { at =>
      soleLiveAdminAuthorityGeneration(at).map(_.contains(generation))
    }

  private def actorAuthorityLive(bot: WebhookBotControl, actor: WebhookActor): ConnectionIO[Boolean] =
    val userId = userAuthorityId(actor.id)
    if !actorAuthorized(bot, actor) then false.pure[ConnectionIO]
    else
      userId.fold(false.pure[ConnectionIO]): id =>
        sql"""SELECT is_active FROM play.users WHERE id = $id"""
          .query[Boolean]
          .option
          .flatMap:
            case Some(true) if actor.kind == WebhookActorKind.Admin =>
              adminAuthorityGenerationLive(actor.authorityGeneration)
            case active => active.contains(true).pure[ConnectionIO]

  private def currentAuthorityGeneration(bot: WebhookBotControl, actor: WebhookActor): String = actor.kind match
    case WebhookActorKind.Owner => bot.ownershipGeneration.toString
    case _                      => actor.authorityGeneration

  private def setupActorMatches(
      bot: WebhookBotControl,
      setup: PendingWebhookSetupRow,
      actor: WebhookActor
  ): Boolean =
    setup.actorKind == actor.kind.wireName && setup.actorId == actor.id &&
      setup.authorityGeneration == currentAuthorityGeneration(bot, actor)

  private def activeRegistrationId(bot: WebhookBotControl): ConnectionIO[Option[UUID]] =
    sql"""SELECT registration_id FROM play.bot_webhooks
          WHERE team = ${bot.team} AND name = ${bot.name}""".query[UUID].option

  private def webhookSlotTx(bot: WebhookBotControl, actor: WebhookActor): ConnectionIO[ManagedWebhookSlot] =
    val registration =
      sql"""SELECT registration_id, url, verified_at, capabilities, last_failure_at, last_failure_reason
            FROM play.bot_webhooks
            WHERE team = ${bot.team} AND name = ${bot.name}"""
        .query[(UUID, String, Instant, List[String], Option[Instant], Option[String])]
        .option
        .map(_.map { case (registrationId, url, verifiedAt, capabilities, failureAt, failureReason) =>
          ManagedWebhookRegistration(
            registrationId,
            url,
            verifiedAt,
            webhookCapabilities(capabilities),
            (failureAt, failureReason).mapN(LastFailure.apply)
          )
        })
    (registration, pendingWebhookSetup(bot)).mapN { (active, pending) =>
      val redactedPending = pending.map: setup =>
        ManagedPendingWebhookSetup(
          setup.setupId,
          setup.kind,
          setup.candidateUrl,
          setup.createdAt,
          setup.expiresAt,
          canActivate = setupActorMatches(bot, setup, actor)
        )
      ManagedWebhookSlot(bot.revision, active, redactedPending)
    }

  private def terminalWebhookSetup(
      bot: WebhookBotControl,
      setupId: UUID
  ): ConnectionIO[Option[WebhookSetupTerminalStatus]] =
    sql"""SELECT status FROM play.bot_webhook_setups
          WHERE setup_id = $setupId AND team = ${bot.team} AND name = ${bot.name}
            AND bot_incarnation_id = ${bot.incarnationId} AND status <> 'pending'"""
      .query[String]
      .option
      .map(_.map(webhookTerminalStatus))

  private def purgeWebhookTombstones(team: String, name: String, now: Instant): ConnectionIO[Unit] =
    val before = now.minusMillis(WebhookManagementStore.TombstoneTtl.toMillis)
    sql"""DELETE FROM play.bot_webhook_setups
          WHERE team = $team AND name = $name
            AND status <> 'pending' AND terminated_at <= $before""".update.run.void

  private def terminateWebhookSetup(
      setupId: UUID,
      status: WebhookSetupTerminalStatus,
      now: Instant
  ): ConnectionIO[Unit] =
    sql"""UPDATE play.bot_webhook_setups
          SET status = ${status.wireName}, terminated_at = $now,
              kind = NULL, actor_kind = NULL, actor_id = NULL, authority_generation = NULL,
              activation_revision = NULL, candidate_url = NULL, candidate_secret = NULL,
              candidate_capabilities = NULL, created_at = NULL, expires_at = NULL,
              activation_attempts = NULL, lease_id = NULL, lease_expires_at = NULL
          WHERE setup_id = $setupId AND status = 'pending'""".update.run.void

  private def urlFingerprint(url: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(url.getBytes(StandardCharsets.UTF_8))
      .map(byte => f"${byte & 0xff}%02x")
      .mkString

  private def registrationAuditMetadata(registration: ManagedWebhookRegistration): Json =
    Json.obj(
      "urlFingerprint" -> urlFingerprint(registration.url).asJson,
      "capabilities"   -> registration.capabilities.map(_.wireName).asJson
    )

  private def auditWebhookTx(
      actor: WebhookActor,
      bot: WebhookBotControl,
      action: String,
      context: WebhookRequestContext,
      transition: WebhookAuditTransition,
      metadata: Json
  ): ConnectionIO[Unit] =
    val adminUserId = Option.when(actor.kind == WebhookActorKind.Admin)(actor.id.stripPrefix("user:"))
    sql"""INSERT INTO play.admin_actions
            (admin_user_id, team, name, action, detail, actor_kind, actor_id, request_id,
             before_revision, after_revision, before_registration_id, after_registration_id,
             bot_incarnation_id, metadata)
          VALUES ($adminUserId::uuid, ${bot.team}, ${bot.name}, $action, NULL, ${actor.kind.wireName}, ${actor.id},
                  COALESCE(${context.requestId}, 'dbtx_' || txid_current()::text),
                  ${transition.beforeRevision}, ${transition.afterRevision}, ${transition.beforeRegistrationId},
                  ${transition.afterRegistrationId}, ${bot.incarnationId}, $metadata)""".update.run.void

  private def expirePendingWebhookSetup(
      bot: WebhookBotControl,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookBotControl] =
    pendingWebhookSetup(bot).flatMap:
      case Some(setup) if !setup.expiresAt.isAfter(now) =>
        val nextRevision = UUID.randomUUID()
        for
          registrationId <- activeRegistrationId(bot)
          _              <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Expired, now)
          _              <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                     WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
          _ <- auditWebhookTx(
            WebhookActor(WebhookActorKind.System, "webhook-expiry"),
            bot,
            "webhook.setup.expire",
            context,
            WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
            Json.obj("setupId" -> setup.setupId.toString.asJson)
          )
        yield bot.copy(revision = nextRevision)
      case _ => bot.pure[ConnectionIO]

  /** A sole live admin generation is the DB-authoritative allowlist epoch. Any request that reaches this bot after a
    * rollout converges destroys a candidate created by the previous epoch before returning or mutating state.
    */
  private def invalidateStaleAdminWebhookSetup(
      bot: WebhookBotControl,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookBotControl] =
    pendingWebhookSetup(bot).flatMap:
      case Some(setup) if setup.actorKind == WebhookActorKind.Admin.wireName =>
        soleLiveAdminAuthorityGeneration(now).flatMap:
          case Some(generation) if setup.authorityGeneration != generation =>
            val nextRevision = UUID.randomUUID()
            for
              registrationId <- activeRegistrationId(bot)
              _              <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, now)
              _              <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                         WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
              _ <- auditWebhookTx(
                WebhookActor(WebhookActorKind.System, "webhook-authority-cleanup"),
                bot,
                WebhookSetupInvalidateAction,
                context,
                WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
                Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "admin_authority".asJson)
              )
            yield bot.copy(revision = nextRevision)
          case _ => bot.pure[ConnectionIO]
      case _ => bot.pure[ConnectionIO]

  private def preparedWebhookBot(
      team: String,
      name: String,
      actor: WebhookActor,
      context: WebhookRequestContext
  ): ConnectionIO[(Instant, Option[WebhookBotControl])] =
    for
      accountActor = actor.kind == WebhookActorKind.Owner || actor.kind == WebhookActorKind.Admin
      _      <- userAuthorityFence(actor.id).whenA(accountActor)
      _      <- lockUserAuthorityAccount(actor.id).void.whenA(accountActor)
      _      <- adminAuthorityFence.whenA(actor.kind == WebhookActorKind.Admin)
      _      <- webhookFence(team, name)
      bot    <- lockWebhookBot(team, name)
      now    <- databaseClock
      _      <- purgeWebhookTombstones(team, name, now)
      result <- bot.traverse { current =>
        expirePendingWebhookSetup(current, now, context).flatMap { unexpired =>
          if actor.kind == WebhookActorKind.Admin then invalidateStaleAdminWebhookSetup(unexpired, now, context)
          else unexpired.pure[ConnectionIO]
        }
      }
    yield now -> result

  /** Upsert: a re-register replaces URL and secret together (the old secret stops signing immediately). */
  def put(webhook: BotWebhook): IO[Unit] =
    val capabilities   = webhook.capabilities.map(_.wireName)
    val registrationId = UUID.randomUUID()
    val nextRevision   = UUID.randomUUID()
    val actor          = WebhookActor(WebhookActorKind.Bot, s"bot:${webhook.team}:${webhook.name}")
    val context        = WebhookRequestContext(None)
    (for
      _          <- webhookFence(webhook.team, webhook.name)
      locked     <- lockWebhookBot(webhook.team, webhook.name)
      now        <- databaseClock
      rawBot     <- locked.liftTo[ConnectionIO](new IllegalStateException("webhook bot is not registered"))
      bot        <- expirePendingWebhookSetup(rawBot, now, context)
      beforeSlot <- webhookSlotTx(bot, actor)
      beforeRegistrationId = beforeSlot.registration.map(_.registrationId)
      pending <- pendingWebhookSetup(bot)
      _       <- pending.traverse_ { setup =>
        terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, now) *>
          auditWebhookTx(
            actor,
            bot,
            WebhookSetupInvalidateAction,
            context,
            WebhookAuditTransition(bot.revision, nextRevision, beforeRegistrationId, beforeRegistrationId),
            Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "legacy_write".asJson)
          )
      }
      _ <- sql"""INSERT INTO play.bot_webhooks
                    (team, name, url, secret, verified_at, capabilities, registration_id)
                  VALUES (${webhook.team}, ${webhook.name}, ${webhook.url}, ${webhook.secret},
                          ${webhook.verifiedAt}, $capabilities, $registrationId)
                  ON CONFLICT (team, name)
                  DO UPDATE SET url = EXCLUDED.url, secret = EXCLUDED.secret,
                                verified_at = EXCLUDED.verified_at, capabilities = EXCLUDED.capabilities,
                                registration_id = EXCLUDED.registration_id,
                                last_failure_at = NULL, last_failure_reason = NULL""".update.run
      _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                 WHERE team = ${webhook.team} AND name = ${webhook.name}""".update.run
      action = beforeSlot.registration match
        case None                                      => "webhook.activate.create"
        case Some(active) if active.url == webhook.url => "webhook.activate.rotate_secret"
        case Some(_)                                   => "webhook.activate.replace_url"
      afterMetadata = Json.obj(
        "urlFingerprint" -> urlFingerprint(webhook.url).asJson,
        "capabilities"   -> capabilities.asJson
      )
      _ <- auditWebhookTx(
        actor,
        bot,
        action,
        context,
        WebhookAuditTransition(bot.revision, nextRevision, beforeRegistrationId, Some(registrationId)),
        Json.obj(
          "before" -> beforeSlot.registration.map(registrationAuditMetadata).asJson,
          "after"  -> afterMetadata.asJson,
          "legacy" -> true.asJson
        )
      )
    yield ())
      .transact(xa)
      .timeout(SaveTimeout)

  def get(team: String, name: String): IO[Option[BotWebhook]] =
    sql"""SELECT team, name, url, secret, verified_at, capabilities, registration_id FROM play.bot_webhooks
          WHERE team = $team AND name = $name"""
      .query[(String, String, String, String, Instant, List[String], UUID)]
      .map { case (storedTeam, storedName, url, secret, verifiedAt, capabilities, registrationId) =>
        BotWebhook(
          storedTeam,
          storedName,
          url,
          secret,
          verifiedAt,
          webhookCapabilities(capabilities),
          registrationId
        )
      }
      .option
      .transact(xa)
      .timeout(SaveTimeout)

  def delete(team: String, name: String): IO[Boolean] =
    val actor        = WebhookActor(WebhookActorKind.Bot, s"bot:$team:$name")
    val context      = WebhookRequestContext(None)
    val nextRevision = UUID.randomUUID()
    (for
      _      <- webhookFence(team, name)
      locked <- lockWebhookBot(team, name)
      now    <- databaseClock
      botOpt <- locked.traverse(expirePendingWebhookSetup(_, now, context))
      result <- botOpt.fold(false.pure[ConnectionIO]): bot =>
        for
          beforeSlot <- webhookSlotTx(bot, actor)
          beforeRegistrationId = beforeSlot.registration.map(_.registrationId)
          pending <- pendingWebhookSetup(bot)
          deleted <- sql"""DELETE FROM play.bot_webhooks WHERE team = $team AND name = $name""".update.run
          changed = deleted == 1 || pending.isDefined
          _ <- pending.traverse_ { setup =>
            terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, now) *>
              auditWebhookTx(
                actor,
                bot,
                WebhookSetupInvalidateAction,
                context,
                WebhookAuditTransition(bot.revision, nextRevision, beforeRegistrationId, None),
                Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "legacy_delete".asJson)
              )
          }
          _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                     WHERE team = $team AND name = $name""".update.run.whenA(changed)
          _ <- auditWebhookTx(
            actor,
            bot,
            "webhook.delete",
            context,
            WebhookAuditTransition(bot.revision, nextRevision, beforeRegistrationId, None),
            Json.obj(
              "before" -> beforeSlot.registration.map(registrationAuditMetadata).asJson,
              "after"  -> Json.Null,
              "legacy" -> true.asJson
            )
          ).whenA(changed)
        yield deleted == 1
    yield result).transact(xa).timeout(SaveTimeout)

  def enqueueIfCurrent[A](team: String, name: String, registrationId: UUID)(enqueue: IO[A]): IO[Option[A]] =
    xa.liftF: lift =>
      for
        _       <- webhookFence(team, name)
        current <- sql"""SELECT registration_id FROM play.bot_webhooks
                         WHERE team = $team AND name = $name""".query[UUID].option
        result <-
          if current.contains(registrationId) then lift(enqueue).map(Some(_))
          else none[A].pure[ConnectionIO]
      yield result
    .timeout(SaveTimeout)

  def webhookSlot(
      team: String,
      name: String,
      actor: WebhookActor,
      now: Instant,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[ManagedWebhookSlot]] =
    preparedWebhookBot(team, name, actor, context)
      .flatMap:
        case (_, None)      => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (_, Some(bot)) =>
          actorAuthorityLive(bot, actor).flatMap:
            case false => WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
            case true  => webhookSlotTx(bot, actor).map(WebhookManagementResult.Applied.apply)
      .transact(xa)
      .timeout(SaveTimeout)

  def createWebhookSetup(
      team: String,
      name: String,
      actor: WebhookActor,
      expectedRevision: UUID,
      setup: NewWebhookSetup,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[CreatedWebhookSetup]] =
    val nextRevision = UUID.randomUUID()
    val setupTtl     = java.time.Duration.between(setup.createdAt, setup.expiresAt)
    preparedWebhookBot(team, name, actor, context)
      .flatMap:
        case (_, None)          => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (dbNow, Some(bot)) =>
          val authoritativeSetup = setup.copy(createdAt = dbNow, expiresAt = dbNow.plus(setupTtl))
          for
            authorityLive <- actorAuthorityLive(bot, actor)
            slot          <- webhookSlotTx(bot, actor)
            result        <-
              if !authorityLive then WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
              else if bot.revision != expectedRevision then WebhookManagementResult.Stale(slot).pure[ConnectionIO]
              else if slot.pendingSetup.isDefined then
                WebhookManagementResult
                  .Conflict(WebhookManagementConflict.PendingSetupExists)
                  .pure[ConnectionIO]
              else createSetupAgainstSlot(bot, actor, slot, authoritativeSetup, nextRevision, context)
          yield result
      .transact(xa)
      .timeout(SaveTimeout)

  private def createSetupAgainstSlot(
      bot: WebhookBotControl,
      actor: WebhookActor,
      slot: ManagedWebhookSlot,
      setup: NewWebhookSetup,
      nextRevision: UUID,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[CreatedWebhookSetup]] =
    val stateConflict = setup.kind match
      case WebhookSetupKind.Create if slot.registration.isDefined =>
        Some(WebhookManagementConflict.WebhookAlreadyRegistered)
      case WebhookSetupKind.ReplaceUrl | WebhookSetupKind.RotateSecret if slot.registration.isEmpty =>
        Some(WebhookManagementConflict.WebhookNotRegistered)
      case WebhookSetupKind.ReplaceUrl if setup.requestedUrl.exists(url => slot.registration.exists(_.url == url)) =>
        Some(WebhookManagementConflict.ReplacementUrlUnchanged)
      case _ => None
    stateConflict.fold(insertWebhookSetup(bot, actor, slot, setup, nextRevision, context))(conflict =>
      WebhookManagementResult.Conflict(conflict).pure[ConnectionIO]
    )

  private def insertWebhookSetup(
      bot: WebhookBotControl,
      actor: WebhookActor,
      slot: ManagedWebhookSlot,
      setup: NewWebhookSetup,
      nextRevision: UUID,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[CreatedWebhookSetup]] =
    val candidateUrl = setup.kind match
      case WebhookSetupKind.RotateSecret => slot.registration.map(_.url)
      case _                             => setup.requestedUrl
    val candidateCapabilities = Option.when(setup.kind == WebhookSetupKind.Create)(
      setup.capabilities.map(_.wireName)
    )
    candidateUrl.fold(
      new IllegalArgumentException(s"${setup.kind.wireName} setup requires a candidate URL")
        .raiseError[ConnectionIO, WebhookManagementResult[CreatedWebhookSetup]]
    ): url =>
      for
        _ <- sql"""INSERT INTO play.bot_webhook_setups
                      (setup_id, team, name, bot_incarnation_id, kind, actor_kind, actor_id,
                       authority_generation, activation_revision, candidate_url, candidate_secret,
                       candidate_capabilities, created_at, expires_at)
                    VALUES (${setup.setupId}, ${bot.team}, ${bot.name}, ${bot.incarnationId}, ${setup.kind.wireName},
                            ${actor.kind.wireName}, ${actor.id}, ${currentAuthorityGeneration(bot, actor)},
                            $nextRevision, $url, ${setup.secret}, $candidateCapabilities,
                            ${setup.createdAt}, ${setup.expiresAt})""".update.run
        _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                   WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
        registrationId = slot.registration.map(_.registrationId)
        _ <- auditWebhookTx(
          actor,
          bot,
          "webhook.setup.create",
          context,
          WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
          Json.obj(
            "setupId"        -> setup.setupId.toString.asJson,
            "kind"           -> setup.kind.wireName.asJson,
            "urlFingerprint" -> urlFingerprint(url).asJson,
            "capabilities"   -> candidateCapabilities.asJson
          )
        )
      yield WebhookManagementResult.Applied(
        CreatedWebhookSetup(setup.setupId, setup.kind, setup.secret, setup.expiresAt, nextRevision)
      )

  def acquireWebhookActivation(
      botIdentity: Principal.Bot,
      actor: WebhookActor,
      attempt: WebhookActivationAttempt,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[WebhookActivationLease]] =
    val leaseDuration = java.time.Duration.between(attempt.requestedAt, attempt.leaseExpiresAt)
    preparedWebhookBot(botIdentity.team, botIdentity.name, actor, context)
      .flatMap:
        case (_, None)          => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (dbNow, Some(bot)) =>
          acquireWebhookActivationTx(
            bot,
            actor,
            attempt.copy(requestedAt = dbNow, leaseExpiresAt = dbNow.plus(leaseDuration)),
            context
          )
      .transact(xa)
      .timeout(SaveTimeout)

  private def acquireWebhookActivationTx(
      bot: WebhookBotControl,
      actor: WebhookActor,
      attempt: WebhookActivationAttempt,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[WebhookActivationLease]] =
    val setupId          = attempt.setupId
    val expectedRevision = attempt.expectedRevision
    val leaseId          = attempt.leaseId
    val now              = attempt.requestedAt
    val leaseExpiresAt   = attempt.leaseExpiresAt
    (terminalWebhookSetup(bot, setupId), pendingWebhookSetup(bot), actorAuthorityLive(bot, actor)).tupled.flatMap:
      case (_, _, false)        => WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
      case (Some(status), _, _) => WebhookManagementResult.SetupTerminal(status).pure[ConnectionIO]
      case (None, None, _)      => WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(setup), _) if setup.setupId != setupId =>
        WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(_), true) if bot.revision != expectedRevision =>
        webhookSlotTx(bot, actor).map(WebhookManagementResult.Stale.apply)
      case (None, Some(setup), true) if !setupActorMatches(bot, setup, actor) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.SetupActorMismatch)
          .pure[ConnectionIO]
      case (None, Some(setup), true) if setup.leaseExpiresAt.exists(_.isAfter(now)) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.ActivationInProgress)
          .pure[ConnectionIO]
      case (None, Some(setup), true) if setup.attempts >= WebhookManagementStore.MaximumSetupAttempts =>
        val nextRevision = UUID.randomUUID()
        for
          registrationId <- activeRegistrationId(bot)
          _              <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.AttemptsExhausted, now)
          _              <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                     WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
          _ <- auditWebhookTx(
            actor,
            bot,
            "webhook.setup.attempts_exhausted",
            context,
            WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
            Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "lease_expired".asJson)
          )
        yield WebhookManagementResult.SetupTerminal(WebhookSetupTerminalStatus.AttemptsExhausted)
      case (None, Some(setup), true) =>
        sql"""UPDATE play.bot_webhook_setups
              SET activation_attempts = activation_attempts + 1,
                  lease_id = $leaseId, lease_expires_at = $leaseExpiresAt
              WHERE setup_id = $setupId AND status = 'pending'
                AND activation_revision = $expectedRevision
                AND activation_attempts < ${WebhookManagementStore.MaximumSetupAttempts}""".update.run.flatMap:
          case 1 =>
            val attemptNumber = setup.attempts + 1
            for
              registrationId <- activeRegistrationId(bot)
              _              <- auditWebhookTx(
                actor,
                bot,
                "webhook.activation.start",
                context,
                WebhookAuditTransition(bot.revision, bot.revision, registrationId, registrationId),
                Json.obj("setupId" -> setup.setupId.toString.asJson, "attempt" -> attemptNumber.asJson)
              )
            yield WebhookManagementResult.Applied(
              WebhookActivationLease(
                leaseId,
                setup.setupId,
                bot.team,
                bot.name,
                setup.kind,
                setup.activationRevision,
                setup.candidateUrl,
                setup.candidateSecret,
                attemptNumber,
                setup.expiresAt,
                leaseExpiresAt
              )
            )
          case _ =>
            WebhookManagementResult
              .Conflict(WebhookManagementConflict.ActivationInProgress)
              .pure[ConnectionIO]

  def completeWebhookActivation(
      actor: WebhookActor,
      lease: WebhookActivationLease,
      verifiedAt: Instant,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[ManagedWebhookSlot]] =
    preparedWebhookBot(lease.team, lease.name, actor, context)
      .flatMap:
        case (_, None)          => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (dbNow, Some(bot)) => completeWebhookActivationTx(bot, actor, lease, dbNow, context)
      .transact(xa)
      .timeout(SaveTimeout)

  private def completeWebhookActivationTx(
      bot: WebhookBotControl,
      actor: WebhookActor,
      lease: WebhookActivationLease,
      verifiedAt: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[ManagedWebhookSlot]] =
    (terminalWebhookSetup(bot, lease.setupId), pendingWebhookSetup(bot), actorAuthorityLive(bot, actor)).tupled.flatMap:
      case (None, Some(setup), false) if setup.setupId == lease.setupId =>
        invalidateWebhookSetupForAuthority(bot, actor, setup, verifiedAt, context)
      case (_, _, false) => WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
      case (Some(_), _, true) if bot.revision != lease.revision =>
        webhookSlotTx(bot, actor).map(WebhookManagementResult.Stale.apply)
      case (Some(status), _, _) => WebhookManagementResult.SetupTerminal(status).pure[ConnectionIO]
      case (None, None, _)      => WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(setup), _) if setup.setupId != lease.setupId =>
        WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(setup), _) if bot.revision != lease.revision || setup.activationRevision != lease.revision =>
        webhookSlotTx(bot, actor).map(WebhookManagementResult.Stale.apply)
      case (None, Some(setup), _) if !setupActorMatches(bot, setup, actor) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.SetupActorMismatch)
          .pure[ConnectionIO]
      case (None, Some(setup), _) if !setup.leaseId.contains(lease.leaseId) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.ActivationInProgress)
          .pure[ConnectionIO]
      case (None, Some(setup), true) if !setup.leaseExpiresAt.exists(_.isAfter(verifiedAt)) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.ActivationInProgress)
          .pure[ConnectionIO]
      case (None, Some(setup), true) =>
        activateWebhookSetup(bot, actor, setup, verifiedAt, context)

  private def activateWebhookSetup(
      bot: WebhookBotControl,
      actor: WebhookActor,
      setup: PendingWebhookSetupRow,
      verifiedAt: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[ManagedWebhookSlot]] =
    val registrationId = UUID.randomUUID()
    val nextRevision   = UUID.randomUUID()
    for
      beforeSlot   <- webhookSlotTx(bot, actor)
      capabilities <- setup.kind match
        case WebhookSetupKind.Create =>
          webhookCapabilities(setup.candidateCapabilities.getOrElse(Nil)).pure[ConnectionIO]
        case _ =>
          beforeSlot.registration
            .fold(
              new IllegalStateException("active webhook disappeared while its setup fence was held")
                .raiseError[ConnectionIO, List[WebhookCapability]]
            )(_.capabilities.pure[ConnectionIO])
      capabilityNames = capabilities.map(_.wireName)
      _ <- sql"""INSERT INTO play.bot_webhooks
                    (team, name, url, secret, verified_at, capabilities, registration_id,
                     last_failure_at, last_failure_reason)
                  VALUES (${bot.team}, ${bot.name}, ${setup.candidateUrl}, ${setup.candidateSecret},
                          $verifiedAt, $capabilityNames, $registrationId, NULL, NULL)
                  ON CONFLICT (team, name)
                  DO UPDATE SET url = EXCLUDED.url, secret = EXCLUDED.secret,
                                verified_at = EXCLUDED.verified_at, capabilities = EXCLUDED.capabilities,
                                registration_id = EXCLUDED.registration_id,
                                last_failure_at = NULL, last_failure_reason = NULL""".update.run
      _ <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Activated, verifiedAt)
      _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                 WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
      action = setup.kind match
        case WebhookSetupKind.Create       => "webhook.activate.create"
        case WebhookSetupKind.ReplaceUrl   => "webhook.activate.replace_url"
        case WebhookSetupKind.RotateSecret => "webhook.activate.rotate_secret"
      _ <- auditWebhookTx(
        actor,
        bot,
        action,
        context,
        WebhookAuditTransition(
          bot.revision,
          nextRevision,
          beforeSlot.registration.map(_.registrationId),
          Some(registrationId)
        ),
        Json.obj(
          "setupId" -> setup.setupId.toString.asJson,
          "before"  -> beforeSlot.registration.map(registrationAuditMetadata).asJson,
          "after"   -> Json.obj(
            "urlFingerprint" -> urlFingerprint(setup.candidateUrl).asJson,
            "capabilities"   -> capabilityNames.asJson
          )
        )
      )
      slot <- webhookSlotTx(bot.copy(revision = nextRevision), actor)
    yield WebhookManagementResult.Applied(slot)

  def failWebhookActivation(
      actor: WebhookActor,
      lease: WebhookActivationLease,
      reason: WebhookActivationFailureReason,
      now: Instant,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[WebhookActivationFailure]] =
    preparedWebhookBot(lease.team, lease.name, actor, context)
      .flatMap:
        case (_, None)          => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (dbNow, Some(bot)) => failWebhookActivationTx(bot, actor, lease, reason, dbNow, context)
      .transact(xa)
      .timeout(SaveTimeout)

  private def failWebhookActivationTx(
      bot: WebhookBotControl,
      actor: WebhookActor,
      lease: WebhookActivationLease,
      reason: WebhookActivationFailureReason,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[WebhookActivationFailure]] =
    (terminalWebhookSetup(bot, lease.setupId), pendingWebhookSetup(bot), actorAuthorityLive(bot, actor)).tupled.flatMap:
      case (None, Some(setup), false) if setup.setupId == lease.setupId =>
        invalidateWebhookSetupForAuthority(bot, actor, setup, now, context)
      case (_, _, false) => WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
      case (Some(_), _, true) if bot.revision != lease.revision =>
        webhookSlotTx(bot, actor).map(WebhookManagementResult.Stale.apply)
      case (Some(status), _, _) => WebhookManagementResult.SetupTerminal(status).pure[ConnectionIO]
      case (None, None, _)      => WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(setup), _) if setup.setupId != lease.setupId =>
        WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(setup), _) if bot.revision != lease.revision || setup.activationRevision != lease.revision =>
        webhookSlotTx(bot, actor).map(WebhookManagementResult.Stale.apply)
      case (None, Some(setup), _) if !setupActorMatches(bot, setup, actor) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.SetupActorMismatch)
          .pure[ConnectionIO]
      case (None, Some(setup), _) if !setup.leaseId.contains(lease.leaseId) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.ActivationInProgress)
          .pure[ConnectionIO]
      case (None, Some(setup), _) if reason == WebhookActivationFailureReason.AuthorityChanged =>
        invalidateWebhookSetupForAuthority(bot, actor, setup, now, context)
      case (None, Some(setup), true) if !setup.leaseExpiresAt.exists(_.isAfter(now)) =>
        WebhookManagementResult
          .Conflict(WebhookManagementConflict.ActivationInProgress)
          .pure[ConnectionIO]
      case (None, Some(setup), true) =>
        recordWebhookActivationFailure(bot, actor, setup, reason, now, context)

  /** A live account/session is part of a staged credential's authority. If it disappears while the endpoint proof is in
    * flight, scrub the exact leased candidate at commit time instead of merely leaving its secret parked until TTL. The
    * revision and audit event commit with the redacted tombstone.
    */
  private def invalidateWebhookSetupForAuthority[A](
      bot: WebhookBotControl,
      actor: WebhookActor,
      setup: PendingWebhookSetupRow,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[A]] =
    val nextRevision = UUID.randomUUID()
    for
      registrationId <- activeRegistrationId(bot)
      _              <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, now)
      _              <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                 WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
      _ <- auditWebhookTx(
        actor,
        bot,
        WebhookSetupInvalidateAction,
        context,
        WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
        Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "authority_changed".asJson)
      )
    yield WebhookManagementResult.AuthorityChanged

  private def recordWebhookActivationFailure(
      bot: WebhookBotControl,
      actor: WebhookActor,
      setup: PendingWebhookSetupRow,
      reason: WebhookActivationFailureReason,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[WebhookActivationFailure]] =
    val attempts     = setup.attempts
    val exhausted    = attempts >= WebhookManagementStore.MaximumSetupAttempts
    val nextRevision = if exhausted then UUID.randomUUID() else bot.revision
    for
      registrationId <- activeRegistrationId(bot)
      _              <- sql"""UPDATE play.bot_webhook_setups
                 SET lease_id = NULL, lease_expires_at = NULL
                 WHERE setup_id = ${setup.setupId} AND status = 'pending'""".update.run
      _ <- auditWebhookTx(
        actor,
        bot,
        "webhook.activation.failed",
        context,
        WebhookAuditTransition(bot.revision, bot.revision, registrationId, registrationId),
        Json.obj(
          "setupId" -> setup.setupId.toString.asJson,
          "attempt" -> attempts.asJson,
          "reason"  -> reason.wireName.asJson
        )
      )
      _ <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.AttemptsExhausted, now).whenA(exhausted)
      _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                 WHERE team = ${bot.team} AND name = ${bot.name}""".update.run.whenA(exhausted)
      _ <- auditWebhookTx(
        actor,
        bot,
        "webhook.setup.attempts_exhausted",
        context,
        WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
        Json.obj("setupId" -> setup.setupId.toString.asJson)
      ).whenA(exhausted)
      slot <- webhookSlotTx(bot.copy(revision = nextRevision), actor)
    yield WebhookManagementResult.Applied(WebhookActivationFailure(slot, exhausted))

  def cancelWebhookSetup(
      team: String,
      name: String,
      actor: WebhookActor,
      setupId: UUID,
      expectedRevision: UUID,
      now: Instant,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[ManagedWebhookSlot]] =
    preparedWebhookBot(team, name, actor, context)
      .flatMap:
        case (_, None)          => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (dbNow, Some(bot)) => cancelWebhookSetupTx(bot, actor, setupId, expectedRevision, dbNow, context)
      .transact(xa)
      .timeout(SaveTimeout)

  private def cancelWebhookSetupTx(
      bot: WebhookBotControl,
      actor: WebhookActor,
      setupId: UUID,
      expectedRevision: UUID,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[ManagedWebhookSlot]] =
    (terminalWebhookSetup(bot, setupId), pendingWebhookSetup(bot), actorAuthorityLive(bot, actor)).tupled.flatMap:
      case (_, _, false)        => WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
      case (Some(status), _, _) => WebhookManagementResult.SetupTerminal(status).pure[ConnectionIO]
      case (None, None, _)      => WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(setup), _) if setup.setupId != setupId =>
        WebhookManagementResult.SetupNotFound.pure[ConnectionIO]
      case (None, Some(_), true) if bot.revision != expectedRevision =>
        webhookSlotTx(bot, actor).map(WebhookManagementResult.Stale.apply)
      case (None, Some(setup), true) =>
        val nextRevision = UUID.randomUUID()
        for
          registrationId <- activeRegistrationId(bot)
          _              <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Cancelled, now)
          _              <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                     WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
          _ <- auditWebhookTx(
            actor,
            bot,
            "webhook.setup.cancel",
            context,
            WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
            Json.obj("setupId" -> setup.setupId.toString.asJson)
          )
          slot <- webhookSlotTx(bot.copy(revision = nextRevision), actor)
        yield WebhookManagementResult.Applied(slot)

  def updateWebhookCapabilities(
      team: String,
      name: String,
      actor: WebhookActor,
      expectedRevision: UUID,
      capabilities: List[WebhookCapability],
      now: Instant,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[ManagedWebhookSlot]] =
    preparedWebhookBot(team, name, actor, context)
      .flatMap:
        case (_, None)      => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (_, Some(bot)) =>
          for
            authorityLive <- actorAuthorityLive(bot, actor)
            slot          <- webhookSlotTx(bot, actor)
            result        <-
              if !authorityLive then WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
              else if bot.revision != expectedRevision then WebhookManagementResult.Stale(slot).pure[ConnectionIO]
              else if slot.pendingSetup.isDefined then
                WebhookManagementResult
                  .Conflict(WebhookManagementConflict.PendingSetupExists)
                  .pure[ConnectionIO]
              else
                slot.registration match
                  case None =>
                    WebhookManagementResult
                      .Conflict(WebhookManagementConflict.WebhookNotRegistered)
                      .pure[ConnectionIO]
                  case Some(active) =>
                    val nextRevision = UUID.randomUUID()
                    val names        = capabilities.map(_.wireName)
                    for
                      _ <- sql"""UPDATE play.bot_webhooks SET capabilities = $names
                                 WHERE team = $team AND name = $name
                                   AND registration_id = ${active.registrationId}""".update.run
                      _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                                 WHERE team = $team AND name = $name""".update.run
                      _ <- auditWebhookTx(
                        actor,
                        bot,
                        "webhook.capabilities.update",
                        context,
                        WebhookAuditTransition(
                          bot.revision,
                          nextRevision,
                          Some(active.registrationId),
                          Some(active.registrationId)
                        ),
                        Json.obj(
                          "before" -> active.capabilities.map(_.wireName).asJson,
                          "after"  -> names.asJson
                        )
                      )
                      updated <- webhookSlotTx(bot.copy(revision = nextRevision), actor)
                    yield WebhookManagementResult.Applied(updated)
          yield result
      .transact(xa)
      .timeout(SaveTimeout)

  def deleteManagedWebhook(
      team: String,
      name: String,
      actor: WebhookActor,
      expectedRevision: UUID,
      now: Instant,
      context: WebhookRequestContext
  ): IO[WebhookManagementResult[WebhookDeletion]] =
    preparedWebhookBot(team, name, actor, context)
      .flatMap:
        case (_, None)          => WebhookManagementResult.BotNotFound.pure[ConnectionIO]
        case (dbNow, Some(bot)) =>
          for
            authorityLive <- actorAuthorityLive(bot, actor)
            slot          <- webhookSlotTx(bot, actor)
            result        <-
              if !authorityLive then WebhookManagementResult.AuthorityChanged.pure[ConnectionIO]
              else if bot.revision != expectedRevision then WebhookManagementResult.Stale(slot).pure[ConnectionIO]
              else deleteManagedWebhookTx(bot, actor, slot, dbNow, context)
          yield result
      .transact(xa)
      .timeout(SaveTimeout)

  private def deleteManagedWebhookTx(
      bot: WebhookBotControl,
      actor: WebhookActor,
      slot: ManagedWebhookSlot,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[WebhookManagementResult[WebhookDeletion]] =
    if slot.registration.isEmpty && slot.pendingSetup.isEmpty then
      WebhookManagementResult.Applied(WebhookDeletion(slot, changed = false)).pure[ConnectionIO]
    else
      val nextRevision = UUID.randomUUID()
      for
        pending <- pendingWebhookSetup(bot)
        _       <- sql"""DELETE FROM play.bot_webhooks
                   WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
        _ <- pending.traverse_ { setup =>
          terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Cancelled, now) *>
            auditWebhookTx(
              actor,
              bot,
              "webhook.setup.cancel",
              context,
              WebhookAuditTransition(bot.revision, nextRevision, slot.registration.map(_.registrationId), None),
              Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "webhook_delete".asJson)
            )
        }
        _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                   WHERE team = ${bot.team} AND name = ${bot.name}""".update.run
        _ <- auditWebhookTx(
          actor,
          bot,
          "webhook.delete",
          context,
          WebhookAuditTransition(bot.revision, nextRevision, slot.registration.map(_.registrationId), None),
          Json.obj(
            "before" -> slot.registration.map(registrationAuditMetadata).asJson,
            "after"  -> Json.Null
          )
        )
        updated <- webhookSlotTx(bot.copy(revision = nextRevision), actor)
      yield WebhookManagementResult.Applied(WebhookDeletion(updated, changed = true))

  def refreshAdminWebhookAuthority(
      liveAuthorityGeneration: String,
      context: WebhookRequestContext
  ): IO[WebhookAdminAuthorityRefresh] =
    val systemActor        = WebhookActor(WebhookActorKind.System, "webhook-authority-cleanup")
    val purgeAllTombstones =
      for
        now <- databaseClock
        before = now.minusMillis(WebhookManagementStore.TombstoneTtl.toMillis)
        _ <- sql"""DELETE FROM play.bot_webhook_setups
                    WHERE status <> 'pending' AND terminated_at <= $before""".update.run
      yield ()
    val batchSize = WebhookManagementStore.SweepBatchSize

    /** The bots this heartbeat will fence, in ONE query for two reasons.
      *
      * The rows: a pending setup past its TTL, plus — only while this generation is authoritative — a pending admin
      * setup from a dead allow-list generation. Expiry is what destroys a candidate's plaintext secret and URL, and it
      * is otherwise reached only per-bot from `preparedWebhookBot`/`put`/`delete`/ownership, so an owner who stages a
      * setup and then abandons it would leave those columns readable until something happened to touch that bot again.
      * A TTL is not an authority decision, so that half runs on every instance.
      *
      * The order: `ORDER BY team, name`, matching `deleteUser`, which is the other transaction that takes more than one
      * `webhookFence`. Two transactions taking the same fences in different orders deadlock, so the order is part of
      * the contract and must stay in SQL — sorting the ids in Scala instead would use JDK string ordering where
      * `deleteUser` uses the database collation, and the two disagree on case.
      */
    def sweepTargets(now: Instant, includeStaleAdminSetups: Boolean) =
      sql"""SELECT team, name FROM play.bot_webhook_setups
            WHERE status = 'pending'
              AND (expires_at <= $now
                   OR ($includeStaleAdminSetups
                       AND actor_kind = 'admin'
                       AND authority_generation <> $liveAuthorityGeneration))
            ORDER BY team, name
            LIMIT $batchSize""".query[(String, String)].to[List]
    val refresh =
      for
        _   <- adminAuthorityFence
        now <- databaseClock
        _   <- sql"""INSERT INTO play.webhook_admin_authority_generations
                      (authority_generation, heartbeat_at)
                    VALUES ($liveAuthorityGeneration, $now)
                    ON CONFLICT (authority_generation)
                    DO UPDATE SET heartbeat_at = EXCLUDED.heartbeat_at""".update.run
        liveAfter = now.minusMillis(WebhookManagementStore.AdminHeartbeatLiveness.toMillis)
        _ <- sql"""DELETE FROM play.webhook_admin_authority_generations
                    WHERE heartbeat_at <= $liveAfter""".update.run
        liveGeneration <- soleLiveAdminAuthorityGeneration(now)
        authoritative = liveGeneration.contains(liveAuthorityGeneration)
        targets  <- sweepTargets(now, includeStaleAdminSetups = authoritative)
        outcomes <- targets.traverse { case (team, name) =>
          for
            _      <- webhookFence(team, name)
            locked <- lockWebhookBot(team, name)
            botNow <- databaseClock
            bot    <- locked.traverse(expirePendingWebhookSetup(_, botNow, context))
            // Expiry moves the revision only when it actually scrubbed a candidate, so this is the exact count.
            scrubbed = locked.zip(bot).exists(pair => pair._1.revision != pair._2.revision)
            result <- bot.fold(0.pure[ConnectionIO]): current =>
              pendingWebhookSetup(current).flatMap:
                case Some(setup)
                    if setup.actorKind == WebhookActorKind.Admin.wireName &&
                      setup.authorityGeneration != liveAuthorityGeneration =>
                  val nextRevision = UUID.randomUUID()
                  for
                    registrationId <- activeRegistrationId(current)
                    _ <- terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, botNow)
                    _ <- sql"""UPDATE play.bots SET webhook_revision = $nextRevision
                               WHERE team = $team AND name = $name""".update.run
                    _ <- auditWebhookTx(
                      systemActor,
                      current,
                      WebhookSetupInvalidateAction,
                      context,
                      WebhookAuditTransition(current.revision, nextRevision, registrationId, registrationId),
                      Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "admin_authority".asJson)
                    )
                  yield 1
                case _ => 0.pure[ConnectionIO]
          yield (if scrubbed then 1 else 0, result)
        }
        completedAt <- databaseClock
        _           <- sql"""UPDATE play.webhook_admin_authority_generations
                    SET heartbeat_at = $completedAt
                    WHERE authority_generation = $liveAuthorityGeneration""".update.run
      yield WebhookAdminAuthorityRefresh(
        authoritative,
        invalidatedSetups = outcomes.map(_._2).sum,
        expiredSetups = outcomes.map(_._1).sum
      )

    purgeAllTombstones.transact(xa).timeout(SaveTimeout) *> refresh.transact(xa).timeout(BootTimeout)

  def consumeWebhookVerificationBudget(
      kind: WebhookBudgetKind,
      key: String,
      limit: Int,
      window: FiniteDuration,
      now: Instant
  ): IO[WebhookBudgetDecision] =
    if limit <= 0 || window <= Duration.Zero then
      IO.raiseError(new IllegalArgumentException("webhook verification budget must have a positive limit and window"))
    else
      val windowMillis = window.toMillis
      val cleanup      =
        sql"""DELETE FROM play.webhook_verification_budgets
              WHERE ctid IN (
                SELECT ctid
                FROM play.webhook_verification_budgets
                WHERE window_expires_at <= clock_timestamp()
                ORDER BY window_expires_at
                FOR UPDATE SKIP LOCKED
                LIMIT 128
              )""".update.run.void
      val consume = for
        consumed <- sql"""WITH observed AS (SELECT clock_timestamp() AS at)
                           INSERT INTO play.webhook_verification_budgets
                             (budget_kind, budget_key, window_started_at, window_expires_at, attempts)
                           SELECT ${kind.wireName}, $key, at,
                                  at + ($windowMillis * INTERVAL '1 millisecond'), 1
                           FROM observed
                           ON CONFLICT (budget_kind, budget_key)
                           DO UPDATE SET
                             window_started_at = CASE
                               WHEN play.webhook_verification_budgets.window_started_at <=
                                    EXCLUDED.window_started_at - ($windowMillis * INTERVAL '1 millisecond')
                                 THEN EXCLUDED.window_started_at
                               ELSE play.webhook_verification_budgets.window_started_at
                             END,
                             window_expires_at = CASE
                               WHEN play.webhook_verification_budgets.window_started_at <=
                                    EXCLUDED.window_started_at - ($windowMillis * INTERVAL '1 millisecond')
                                 THEN EXCLUDED.window_expires_at
                               ELSE play.webhook_verification_budgets.window_expires_at
                             END,
                             attempts = CASE
                               WHEN play.webhook_verification_budgets.window_started_at <=
                                    EXCLUDED.window_started_at - ($windowMillis * INTERVAL '1 millisecond')
                                 THEN 1
                               ELSE play.webhook_verification_budgets.attempts + 1
                             END
                           RETURNING attempts, window_expires_at"""
          .query[(Int, Instant)]
          .unique
        observedAt <- databaseClock
      yield (consumed._1, consumed._2, observedAt)
      cleanup.transact(xa).timeout(SaveTimeout) *>
        consume.transact(xa).timeout(SaveTimeout).map { case (attempts, expiresAt, observedAt) =>
          if attempts <= limit then WebhookBudgetDecision.Allowed(limit - attempts)
          else
            val remainingMillis = java.time.Duration.between(observedAt, expiresAt).toMillis
            WebhookBudgetDecision.Limited(math.max(1L, (remainingMillis + 999L) / 1000L))
        }

  // ── WebhookStatsStore (#225) ─────────────────────────────────────────────────

  /** One delivery folded into its histogram cell, PLUS — for a genuine fault (`DeliveryOutcome.isFailure`) — the bot's
    * "last failure" columns. `hour` is truncated in SQL (`date_trunc`), not in Scala, so the truncation rule lives in
    * exactly one place and `statsFor`'s own range read reasons about the same column the same way. Both writes are
    * best-effort off the turn path: `Webhooks`'s drain loop is the only caller, and a failure here is dropped, never
    * retried, never allowed to touch a game.
    */
  def recordDelivery(
      team: String,
      name: String,
      outcome: DeliveryOutcome,
      elapsed: FiniteDuration,
      at: Instant
  ): IO[Unit] =
    recordDeliveryTransaction(team, name, None, outcome, elapsed, at)

  override def recordDeliveryFor(
      team: String,
      name: String,
      registrationId: UUID,
      outcome: DeliveryOutcome,
      elapsed: FiniteDuration,
      at: Instant
  ): IO[Unit] =
    recordDeliveryTransaction(team, name, Some(registrationId), outcome, elapsed, at)

  private def recordDeliveryTransaction(
      team: String,
      name: String,
      registrationId: Option[UUID],
      outcome: DeliveryOutcome,
      elapsed: FiniteDuration,
      at: Instant
  ): IO[Unit] =
    val key             = DeliveryOutcome.key(outcome)
    val bucket          = LatencyHistogram.bucketOf(elapsed)
    val upsertHistogram =
      sql"""INSERT INTO play.bot_webhook_stats (team, name, hour, outcome, latency_bucket, count)
            VALUES ($team, $name, date_trunc('hour', $at::timestamptz), $key, $bucket, 1)
            ON CONFLICT (team, name, hour, outcome, latency_bucket)
            DO UPDATE SET count = play.bot_webhook_stats.count + 1""".update.run.void
    val markLastFailure = registrationId match
      case Some(currentRegistrationId) =>
        sql"""UPDATE play.bot_webhooks SET last_failure_at = $at, last_failure_reason = ${DeliveryOutcome.describe(
            outcome
          )}
              WHERE team = $team AND name = $name AND registration_id = $currentRegistrationId
                AND (last_failure_at IS NULL OR last_failure_at <= $at)""".update.run.void
      case None =>
        sql"""UPDATE play.bot_webhooks SET last_failure_at = $at, last_failure_reason = ${DeliveryOutcome.describe(
            outcome
          )}
              WHERE team = $team AND name = $name
                AND (last_failure_at IS NULL OR last_failure_at <= $at)""".update.run.void
    (upsertHistogram *> markLastFailure.whenA(DeliveryOutcome.isFailure(outcome)))
      .transact(xa)
      .timeout(SaveTimeout)

  /** `GET /bot/webhook/stats`'s read: one query covers both windows (7 days is the wider one; the 24h window is
    * re-aggregated from the same rows in Scala, in `DeliveryStatsWindow.aggregate` — no reason to hit Postgres twice
    * for a subset of what the first query already fetched), plus the bot's last-failure columns.
    */
  def statsFor(team: String, name: String, now: Instant): IO[WebhookStats] =
    val since7d  = now.minus(7, java.time.temporal.ChronoUnit.DAYS)
    val since24h = now.minus(24, java.time.temporal.ChronoUnit.HOURS)
    val rows     =
      sql"""SELECT outcome, latency_bucket, hour, count FROM play.bot_webhook_stats
            WHERE team = $team AND name = $name AND hour >= $since7d"""
        .query[(String, Int, Instant, Long)]
        .to[List]
    val lastFailure =
      sql"""SELECT last_failure_at, last_failure_reason FROM play.bot_webhooks
            WHERE team = $team AND name = $name"""
        .query[(Option[Instant], Option[String])]
        .option
    (rows, lastFailure).tupled
      .transact(xa)
      .timeout(SaveTimeout)
      .map { case (all7d, failureRow) =>
        val last24h = all7d.filter { case (_, _, hour, _) => !hour.isBefore(since24h) }
        WebhookStats(
          last24h = DeliveryStatsWindow.aggregate(last24h.map { case (o, b, _, c) => (o, b, c) }),
          last7d = DeliveryStatsWindow.aggregate(all7d.map { case (o, b, _, c) => (o, b, c) }),
          lastFailure = failureRow.flatMap {
            case (Some(at), Some(reason)) => Some(LastFailure(at, reason))
            case _                        => None
          }
        )
      }

  /** Every live game, decoded row by row: one corrupt snapshot is logged and skipped, never aborting the batch — a
    * single bad row must not stop every other game from resuming.
    */
  def loadActive: IO[List[(GameId, GameSnapshot)]] =
    sql"""SELECT id::text, snapshot FROM play.games g WHERE status = 'active'
          AND NOT EXISTS (SELECT 1 FROM play.rematch_successors r
                          WHERE r.game_id = g.id AND r.startup_phase <> 'active')"""
      .query[(String, Json)]
      .to[List]
      .transact(xa)
      .timed("loadActive", BootTimeout)
      .flatMap {
        _.flatTraverse { case (id, json) =>
          json.as[GameSnapshot] match
            case Right(snapshot) => IO.pure(List(GameId(id) -> snapshot))
            case Left(error)     =>
              Console[IO].errorln(s"[play][store] corrupt snapshot for game $id skipped: $error").as(Nil)
        }
      }

  /** The ids of every live showcase game — the singleton table's reconciliation read (ADR-005 §11, #46, #47): on boot
    * the coordinator has to know whether exactly one, none, or (split-brain) several showcase games are active before
    * it may advertise the table as open. Served by the V5 partial index `games_showcase_active_idx`, which is why the
    * predicate is spelled out with literals rather than bound from a `GameOrigin` parameter: PostgreSQL only uses a
    * partial index when it can prove the query's predicate implies the index's, and it cannot for a parameter.
    */
  def activeShowcaseGameIds: IO[List[GameId]] =
    sql"""SELECT id::text FROM play.games WHERE origin = 'showcase' AND status = 'active' ORDER BY created_at"""
      .query[String]
      .to[List]
      .transact(xa)
      .timed("activeShowcaseGameIds", BootTimeout)
      .map(_.map(GameId(_)))

  // ── ShowcaseStore (ADR-005 §5–§7, #46) ─────────────────────────────────────

  private def decodeTableRow(row: (String, Option[String])): ShowcaseTableRecord =
    val (color, current) = row
    ShowcaseTableRecord(
      ShowcaseStore
        .parseColor(color)
        .getOrElse(throw new IllegalStateException(s"invalid stored showcase colour: $color")),
      current.map(GameId(_))
    )

  private val readTableRow =
    sql"""SELECT next_human_color, current_game_id::text FROM play.showcase_table WHERE id = 1"""
      .query[(String, Option[String])]
      .unique

  def showcaseTable: IO[ShowcaseTableRecord] =
    readTableRow.transact(xa).timed("showcaseTable").map(decodeTableRow)

  /** Bounded, opportunistic prune of expired claim records, run inside every claim write so the table never needs a
    * sweeper of its own: at most 128 rows per write, by primary key, so it can never block a live claim for long.
    */
  private val pruneExpiredClaims: ConnectionIO[Int] =
    sql"""DELETE FROM play.showcase_claims
          WHERE (actor_id, idempotency_key) IN (
            SELECT actor_id, idempotency_key FROM play.showcase_claims
            WHERE expires_at <= now()
            LIMIT 128
          )""".update.run

  def findShowcaseClaim(actorId: String, key: UUID): IO[Option[ShowcaseClaimRecord]] =
    sql"""SELECT actor_id, idempotency_key, request_hash, outcome, game_id::text, human_color, created_at, expires_at
          FROM play.showcase_claims
          WHERE actor_id = $actorId AND idempotency_key = $key AND expires_at > now()"""
      .query[(String, UUID, String, String, Option[String], Option[String], Instant, Instant)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { (actor, storedKey, hash, outcome, gameId, color, createdAt, expiresAt) =>
        ShowcaseClaimRecord(
          actorId = actor,
          idempotencyKey = storedKey,
          requestHash = hash,
          outcome = ShowcaseClaimOutcome
            .fromWireName(outcome)
            .getOrElse(throw new IllegalStateException(s"invalid stored showcase claim outcome: $outcome")),
          gameId = gameId.map(GameId(_)),
          humanColor = color.map(c =>
            ShowcaseStore.parseColor(c).getOrElse(throw new IllegalStateException(s"invalid stored colour: $c"))
          ),
          createdAt = createdAt,
          expiresAt = expiresAt
        )
      })

  def commitShowcaseClaim(
      actorId: String,
      key: UUID,
      requestHash: String,
      gameId: GameId,
      humanColor: Side,
      expectedNextHumanColor: Side
  ): IO[Boolean] =
    val expected = ShowcaseStore.colorName(expectedNextHumanColor)
    val advanced = ShowcaseStore.colorName(expectedNextHumanColor.opponent)
    val human    = ShowcaseStore.colorName(humanColor)
    // The fence: the colour must still be the one the coordinator seated the human on, and no game may be current. A
    // zero-row update means the database disagrees with the coordinator, and the transaction then writes nothing.
    val fence =
      sql"""UPDATE play.showcase_table
            SET next_human_color = $advanced, current_game_id = ${gameId.value}::uuid, updated_at = now()
            WHERE id = 1 AND next_human_color = $expected AND current_game_id IS NULL""".update.run
    // An expired row under the same key may have survived the bounded prune; it is replaced, so the replay window
    // restarts with this claim. A live row under the same key cannot be here — the coordinator replays it instead of
    // claiming — so a write that lands on nothing means the transaction must not commit the fence either.
    val record =
      sql"""INSERT INTO play.showcase_claims (actor_id, idempotency_key, request_hash, outcome, game_id, human_color)
            VALUES ($actorId, $key, $requestHash, 'claimed', ${gameId.value}::uuid, $human)
            ON CONFLICT (actor_id, idempotency_key) DO UPDATE
            SET request_hash = EXCLUDED.request_hash, outcome = EXCLUDED.outcome, game_id = EXCLUDED.game_id,
                human_color = EXCLUDED.human_color, created_at = now(), expires_at = now() + interval '24 hours'
            WHERE play.showcase_claims.expires_at <= now()""".update.run
    (pruneExpiredClaims *> fence)
      .flatMap: moved =>
        if moved != 1 then false.pure[ConnectionIO]
        else
          record.flatMap: written =>
            if written == 1 then true.pure[ConnectionIO]
            else
              FC.raiseError(
                new IllegalStateException(
                  s"showcase claim record for game ${gameId.value} conflicts with a live record under the same key"
                )
              )
      .transact(xa)
      .timeout(SaveTimeout)

  def recordSpectatingClaim(actorId: String, key: UUID, requestHash: String, gameId: Option[GameId]): IO[Unit] =
    val game = gameId.map(_.value)
    (pruneExpiredClaims *>
      sql"""INSERT INTO play.showcase_claims (actor_id, idempotency_key, request_hash, outcome, game_id)
            VALUES ($actorId, $key, $requestHash, 'spectating', $game::uuid)
            ON CONFLICT (actor_id, idempotency_key) DO UPDATE
            SET request_hash = EXCLUDED.request_hash, outcome = EXCLUDED.outcome, game_id = EXCLUDED.game_id,
                human_color = NULL, created_at = now(), expires_at = now() + interval '24 hours'
            WHERE play.showcase_claims.expires_at <= now()""".update.run).void
      .transact(xa)
      .timeout(SaveTimeout)

  def adoptShowcaseGame(gameId: GameId, humanColor: Side): IO[ShowcaseTableRecord] =
    val human    = ShowcaseStore.colorName(humanColor)
    val advanced = ShowcaseStore.colorName(humanColor.opponent)
    sql"""UPDATE play.showcase_table
          SET next_human_color = CASE
                WHEN current_game_id IS DISTINCT FROM ${gameId.value}::uuid AND next_human_color = $human
                THEN $advanced
                ELSE next_human_color
              END,
              current_game_id = ${gameId.value}::uuid,
              updated_at = now()
          WHERE id = 1
          RETURNING next_human_color, current_game_id::text"""
      .query[(String, Option[String])]
      .unique
      .transact(xa)
      .timeout(SaveTimeout)
      .map(decodeTableRow)

  def clearShowcaseGame(gameId: GameId): IO[Boolean] =
    sql"""UPDATE play.showcase_table SET current_game_id = NULL, updated_at = now()
          WHERE id = 1 AND current_game_id = ${gameId.value}::uuid""".update.run
      .transact(xa)
      .timed("clearShowcaseGame")
      .map(_ == 1)

  // ── GameResultsStore ──────────────────────────────────────────────────────

  /** Two LIMIT-bounded, already-ordered subqueries (one per side) unioned and re-limited, rather than one `OR` across
    * both columns: an `OR` predicate on two single-column indexes forces Postgres to bitmap-scan and sort ALL of the
    * participant's matching rows before applying LIMIT — O(history size) — whereas each `(participant, finished_at
    * DESC)` composite index below serves its half of this query as a plain bounded index scan. Plain `UNION`, not
    * `UNION ALL`: `GameRegistry.create` doesn't itself forbid seating the same principal on both sides (only its
    * `Lobby`/`Challenges` callers do), so a self-played game would otherwise match both branches and come back twice.
    * The dedupe cost is over at most `2 * limit` rows, not the participant's whole history.
    */
  def recentResultsFor(externalId: String, limit: Int): IO[List[GameResultRow]] =
    sql"""(SELECT game_id::text, white_external_id, black_external_id, result, termination, rated, time_control,
                  server_seed, pairing_id::text, ladder, finished_at, origin, rating_domain
           FROM play.game_results
           WHERE white_external_id = $externalId
           ORDER BY finished_at DESC
           LIMIT ${limit.toLong})
          UNION
          (SELECT game_id::text, white_external_id, black_external_id, result, termination, rated, time_control,
                  server_seed, pairing_id::text, ladder, finished_at, origin, rating_domain
           FROM play.game_results
           WHERE black_external_id = $externalId
           ORDER BY finished_at DESC
           LIMIT ${limit.toLong})
          ORDER BY finished_at DESC
          LIMIT ${limit.toLong}"""
      .query[PgGameStore.ResultTuple]
      .to[List]
      .transact(xa)
      .timed("recentResultsFor")
      .map(_.map(PgGameStore.toRow))

  def finishedRatedSince(since: Instant): IO[List[GameResultRow]] =
    sql"""SELECT game_id::text, white_external_id, black_external_id, result, termination, rated, time_control,
                 server_seed, pairing_id::text, ladder, finished_at, origin, rating_domain
          FROM play.game_results
          WHERE rated = true AND finished_at > $since
          ORDER BY finished_at ASC"""
      .query[PgGameStore.ResultTuple]
      .to[List]
      .transact(xa)
      .timed("finishedRatedSince")
      .map(_.map(PgGameStore.toRow))

  /** Push report category/window selection into PostgreSQL. The global rated maximum (including other categories and
    * undecided games) anchors the window exactly as StrengthReport.build did over the full source. Metadata and rows
    * share one read-only snapshot; omitted history contributes scalar diagnostics without transferring result payloads.
    */
  def strengthReportSource(
      category: RatingCategory,
      windowDays: Option[Int]
  ): IO[Either[GameResultsStore.ReportSourceError, GameResultsStore.ReportSource]] =
    if windowDays.exists(_ <= 0) then IO.pure(Left(GameResultsStore.ReportSourceError.InvalidWindow))
    else
      val tx = for
        _        <- sql"SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY".update.run
        metadata <- sql"""SELECT
            (SELECT COUNT(*) FROM play.game_results WHERE rated = true AND finished_at > ${Instant.EPOCH}),
            (SELECT MAX(finished_at) FROM play.game_results WHERE rated = true AND finished_at > ${Instant.EPOCH})"""
          .query[(Long, Option[Instant])]
          .unique
        (total, latest) = metadata
        // The stored category uses bigint while the Scala control parser accepts Int components. Skip any future or
        // malformed control the model cannot parse, without transferring full result payloads or reimplementing parsing.
        categoryCutoff <- sql"""SELECT time_control, finished_at FROM play.game_results
            WHERE rated = true AND finished_at > ${Instant.EPOCH} AND category = ${category.wireName}
            ORDER BY finished_at DESC"""
          .query[(String, Instant)]
          .streamWithChunkSize(1)
          .find { case (control, _) => RatingCategory.ofStored(control).contains(category) }
          .map(_._2)
          .compile
          .last
        lower = (for
          days <- windowDays
          end  <- latest
        yield end.minus(java.time.Duration.ofDays(days.toLong))).filter(_.isAfter(Instant.EPOCH))
        rows <- strengthReportRowsQuery(category, lower)
          .query[PgGameStore.ResultTuple]
          .to[List]
          .map(_.map(PgGameStore.toRow).filter(row => RatingCategory.ofStored(row.timeControl).contains(category)))
      yield GameResultsStore.ReportSource(rows, Math.toIntExact(total - rows.size.toLong), categoryCutoff)
      tx.transact(xa)
        .timed("strengthReportSource", PgGameStore.BackfillTimeout)
        .map(_.asRight[GameResultsStore.ReportSourceError])

  private[store] def strengthReportRowsQuery(category: RatingCategory, lower: Option[Instant]): Fragment =
    val window = lower.fold(Fragment.empty)(cutoff => fr" AND finished_at >= $cutoff")
    sql"""SELECT game_id::text, white_external_id, black_external_id, result, termination, rated, time_control,
                 server_seed, pairing_id::text, ladder, finished_at, origin, rating_domain
          FROM play.game_results
          WHERE rated = true AND finished_at > ${Instant.EPOCH} AND category = ${category.wireName}""" ++
      window ++ fr" ORDER BY finished_at ASC"

  /** One side's `WHERE` clause: the participant match plus whichever optional filters are present, folded from a list
    * rather than built with always-present `col IS NULL OR ...` guards — the latter risks the planner falling back to a
    * full scan of the participant's matching rows on a parameter it can't prove absent at plan time, defeating the
    * whole point of the composite `(participant, finished_at DESC)` index this shares with `recentResultsFor`.
    * `opponentCol` is the OTHER side's column (the participant's opponent in this branch).
    */
  private def pageSide(
      participantCol: String,
      opponentCol: String,
      externalIds: NonEmptyList[String],
      before: Option[Instant],
      opponent: Option[OpponentFilter],
      povResult: Option[Short],
      fetchLimit: Int
  ): Fragment =
    val opponentFrag = opponent.map:
      case OpponentFilter.Bot(id)   => Fragment.const(opponentCol) ++ fr"= $id"
      case OpponentFilter.HumanOnly => Fragment.const(opponentCol) ++ fr"NOT LIKE 'bot:team:%'"
    // The participant match is always present, so this list is never empty — `reduce` (not `reduceOption`) is safe.
    // `Fragments.in` (not a hand-built IN-list, and not `= ANY(array)`): it keeps every id a bound parameter while
    // needing no Postgres array codec — importing one here would also silently replace the deliberate
    // driver-native java.time mapping this file relies on everywhere else.
    val predicates = fragments.in(Fragment.const(participantCol), externalIds) :: List(
      before.map(b => fr"finished_at < $b"),
      opponentFrag,
      povResult.map(r => fr"result = $r")
    ).flatten
    val where = predicates.reduce(_ ++ fr" AND " ++ _)
    // `.toLong` is not decoration, and it is the convention for EVERY `LIMIT` in this file: PostgreSQL types that
    // parameter as `int8`, so an `Int` binds a type the driver merely happens to widen. `PgQueryCheckSuite` exempts no
    // finding, and it is that strictness — not this conversion — that is the point: the alternative was to stop
    // checking parameter types altogether, which is the only way doobie reports a genuinely wrong binding too. The
    // store's own API keeps `limit: Int`, because a page size is not a Long; only the binding speaks the schema's type.
    fr"""SELECT game_id::text, white_external_id, black_external_id, result, termination, rated, time_control,
                server_seed, pairing_id::text, ladder, finished_at, origin, rating_domain
         FROM play.game_results
          WHERE""" ++ where ++ fr" ORDER BY finished_at DESC LIMIT ${fetchLimit.toLong}"

  /** The requester's own POV result, translated to the white-POV value the `result` column stores for THIS branch —
    * `PovResultFilter.Draw` is its own inverse (`-0 = 0`), so only Win/Loss actually flip between the two branches.
    *
    * `Short` because that is what `game_results.result` is (`smallint`) and this value is bound straight into
    * `result = ?` — same reason as the `LIMIT` above.
    */
  private def povResultValue(result: PovResultFilter, requesterIsWhite: Boolean): Short =
    val whitePov: Short = result match
      case PovResultFilter.Win  => 1
      case PovResultFilter.Draw => 0
      case PovResultFilter.Loss => -1
    if requesterIsWhite then whitePov else (-whitePov).toShort

  def playerGamesPage(
      externalIds: List[String],
      before: Option[Instant],
      opponent: Option[OpponentFilter],
      result: Option[PovResultFilter],
      limit: Int
  ): IO[GameResultsStore.Page] =
    // One row past `limit`, so `hasMore` is exact without a COUNT(*) or a second round trip (same idea as
    // recentResultsFor's own limit-per-branch-then-relimit shape, just with optional filters folded in).
    // No identities means nothing can match — answer an empty page rather than building a predicate-less query that
    // would return every game ever played.
    NonEmptyList.fromList(externalIds) match
      case None      => IO.pure(GameResultsStore.Page(Nil, hasMore = false))
      case Some(ids) => pagedResults(ids, before, opponent, result, limit)

  /** The assembled page query, named rather than inlined into [[pagedResults]] so `PgQueryCheckSuite` can prepare it
    * against a real PostgreSQL for every filter combination. Nothing type-checks a `Fragment`: what a compiler sees
    * here is string concatenation, so the only guard against a malformed one is asking the database.
    */
  private[store] def pagedFragment(
      externalIds: NonEmptyList[String],
      before: Option[Instant],
      opponent: Option[OpponentFilter],
      result: Option[PovResultFilter],
      limit: Int
  ): Fragment =
    val fetchLimit  = limit + 1
    val whiteBranch =
      pageSide(
        "white_external_id",
        "black_external_id",
        externalIds,
        before,
        opponent,
        result.map(povResultValue(_, requesterIsWhite = true)),
        fetchLimit
      )
    val blackBranch =
      pageSide(
        "black_external_id",
        "white_external_id",
        externalIds,
        before,
        opponent,
        result.map(povResultValue(_, requesterIsWhite = false)),
        fetchLimit
      )
    // UNION, not UNION ALL: a game whose BOTH seats belong to the requester satisfies both branches, and that is not an
    // exotic shape — a friend-by-link game records its creator on both sides, and a merged history (#236) puts an
    // account and its own claimed guest id in one id set. `game_id` is in the select list, so the dedupe collapses only
    // a genuinely duplicated game and never two distinct ones. The cost is bounded: each branch is already limited, so
    // it sorts at most 2 * (limit + 1) rows — the same argument spelled out on `recentResultsFor`, which has always
    // deduped for exactly this reason (#98).
    fr"(" ++ whiteBranch ++ fr") UNION (" ++ blackBranch ++ fr") ORDER BY finished_at DESC LIMIT ${fetchLimit.toLong}"

  private def pagedResults(
      externalIds: NonEmptyList[String],
      before: Option[Instant],
      opponent: Option[OpponentFilter],
      result: Option[PovResultFilter],
      limit: Int
  ): IO[GameResultsStore.Page] =
    pagedFragment(externalIds, before, opponent, result, limit)
      .query[PgGameStore.ResultTuple]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map { rows =>
        GameResultsStore.Page(rows.take(limit).map(PgGameStore.toRow), hasMore = rows.length > limit)
      }

  /** Self-play is excluded from both branches — a game against yourself has no opponent to aggregate against, and with
    * several requester identities (#236) that includes a signed-in player against their own claimed guest id. `bot_key`
    * collapses every non-bot opponent onto `NULL`, so `GROUP BY bot_key` yields one row per registered bot plus one row
    * for every human/guest opponent combined.
    */
  def opponentsFor(externalIds: List[String]): IO[List[OpponentAggregateRow]] =
    NonEmptyList.fromList(externalIds).fold(IO.pure(List.empty[OpponentAggregateRow]))(opponentAggregates)

  /** Named for the same reason as [[pagedFragment]]: two hand-assembled branches under a UNION ALL, checkable only by a
    * database.
    */
  private[store] def opponentAggregatesFragment(ids: NonEmptyList[String]): Fragment =
    val mine    = (col: String) => fragments.in(Fragment.const(col), ids)
    val notMine = (col: String) => fr"NOT" ++ fragments.in(Fragment.const(col), ids)
    val asWhite =
      fr"""SELECT CASE WHEN black_external_id LIKE 'bot:team:%' THEN black_external_id END AS bot_key,
                  result AS pov_result, finished_at
           FROM play.game_results
           WHERE""" ++ mine("white_external_id") ++ fr" AND " ++ notMine("black_external_id")
    val asBlack =
      fr"""SELECT CASE WHEN white_external_id LIKE 'bot:team:%' THEN white_external_id END AS bot_key,
                  -result AS pov_result, finished_at
           FROM play.game_results
           WHERE""" ++ mine("black_external_id") ++ fr" AND " ++ notMine("white_external_id")
    fr"""SELECT bot_key, count(*)::int AS games,
                count(*) FILTER (WHERE pov_result = 1)::int AS wins,
                count(*) FILTER (WHERE pov_result = 0)::int AS draws,
                count(*) FILTER (WHERE pov_result = -1)::int AS losses,
                max(finished_at) AS last_played_at
         FROM ((""" ++ asWhite ++ fr")  UNION ALL  (" ++ asBlack ++ fr""")) per_game
         GROUP BY bot_key
         ORDER BY games DESC, last_played_at DESC"""

  private def opponentAggregates(ids: NonEmptyList[String]): IO[List[OpponentAggregateRow]] =
    opponentAggregatesFragment(ids)
      .query[(Option[String], Int, Int, Int, Int, Instant)]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (botKey, games, wins, draws, losses, lastPlayedAt) =>
        OpponentAggregateRow(botKey, games, wins, draws, losses, lastPlayedAt)
      })

  // ── RatingStore (#119) ────────────────────────────────────────────────────

  def unappliedRatedGames(limit: Int): IO[List[GameResultRow]] =
    sql"""SELECT game_id::text, white_external_id, black_external_id, result, termination, rated, time_control,
                 server_seed, pairing_id::text, ladder, finished_at, origin, rating_domain
          FROM play.game_results
          WHERE (rated = true OR rating_domain = 'training') AND rating_applied_at IS NULL
            AND termination <> 'aborted'
          ORDER BY finished_at ASC
          LIMIT ${limit.toLong}"""
      .query[PgGameStore.ResultTuple]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map(PgGameStore.toRow))

  def applyRatingUpdate(gameId: GameId, white: RatingUpdate, black: RatingUpdate): IO[Unit] =
    ratingEpochWrite {
      mayApplyInCurrentEpoch(gameId).flatMap { allowed =>
        (updateCategoryGlicko(white) *> updateCategoryGlicko(black) *>
          incrementEpochCount(gameId, white) *> incrementEpochCount(gameId, black) *>
          stampApplied(gameId, Some(white), Some(black))).whenA(allowed)
      }
    }

  def markRatingApplied(gameId: GameId, reason: String): IO[Unit] =
    ratingEpochWrite {
      sql"SELECT rating_applied_at IS NULL FROM play.game_results WHERE game_id = ${gameId.value}::uuid FOR UPDATE"
        .query[Boolean]
        .option
        .flatMap { pending =>
          stampApplied(gameId, None, None, skipReason = Some(reason)).whenA(pending.contains(true))
        }
    }

  /** A late source-epoch result must not seed a new projection even if it was inserted after cutover. Original
    * creation-time classification and already-recorded movements are never rewritten.
    */
  private def mayApplyInCurrentEpoch(gameId: GameId): ConnectionIO[Boolean] =
    sql"""SELECT g.rating_applied_at IS NULL, c.active_epoch,
                  g.rating_policy_version = 2 AND g.finished_at > r.cutoff
           FROM play.game_results g CROSS JOIN play.rating_epoch_control c
           LEFT JOIN play.rating_epoch_runs r ON r.run_id = c.active_run_id
           WHERE g.game_id = ${gameId.value}::uuid AND c.singleton
           FOR UPDATE OF g"""
      .query[(Boolean, Option[Int], Option[Boolean])]
      .option
      .flatMap {
        case Some((true, Some(_), eligible)) if !eligible.contains(true) =>
          stampApplied(gameId, None, None, Some("game predates the active rating epoch or its eligibility policy")).as(
            false
          )
        case Some((true, _, _)) => true.pure[ConnectionIO]
        case _                  => false.pure[ConnectionIO]
      }

  private def incrementEpochCount(gameId: GameId, update: RatingUpdate): ConnectionIO[Unit] =
    val externalId = update.identity match
      case RatedIdentity.Bot(team, name) => Principal.Bot(team, name).externalId
      case RatedIdentity.User(id)        => Principal.User(id).externalId
    val parentExists = update.identity match
      case RatedIdentity.Bot(team, name) =>
        fr"EXISTS (SELECT 1 FROM play.bots WHERE team = $team AND name = $name)"
      case RatedIdentity.User(id) =>
        fr"EXISTS (SELECT 1 FROM play.users WHERE id = $id::uuid)"
    // The parent may have been removed since the batch's participant read; do not recreate its counts.
    (fr"""INSERT INTO play.rating_epoch_counts (participant_external_id, category, games, wins, draws, losses)
           SELECT $externalId, ${update.category.wireName}, 1,
                  CASE WHEN (g.white_external_id = $externalId AND g.result = 1)
                             OR (g.black_external_id = $externalId AND g.result = -1) THEN 1 ELSE 0 END,
                  CASE WHEN g.result = 0 THEN 1 ELSE 0 END,
                  CASE WHEN (g.white_external_id = $externalId AND g.result = -1)
                             OR (g.black_external_id = $externalId AND g.result = 1) THEN 1 ELSE 0 END
           FROM play.game_results g CROSS JOIN play.rating_epoch_control c
           WHERE g.game_id = ${gameId.value}::uuid AND g.result IS NOT NULL
             AND c.singleton AND c.active_epoch IS NOT NULL AND """ ++ parentExists ++
      fr""" ON CONFLICT (participant_external_id, category) DO UPDATE SET
             games = play.rating_epoch_counts.games + 1,
             wins = play.rating_epoch_counts.wins + EXCLUDED.wins,
             draws = play.rating_epoch_counts.draws + EXCLUDED.draws,
             losses = play.rating_epoch_counts.losses + EXCLUDED.losses""").update.run.void

  /** The recorded movement, or `None` for an id with no result row. `applied` reads the V6 stamp rather than the
    * presence of the V17 numbers, because those two genuinely differ: a skipped game is applied AND has no numbers, and
    * a poller that waited for numbers would wait forever on one (#296).
    */
  def ratingChangeFor(gameId: GameId): IO[Option[GameRatingChange]] =
    sql"""SELECT rating_applied_at IS NOT NULL,
                 white_rating_before, white_rating_after, black_rating_before, black_rating_after,
                 rating_outcome, rating_skip_reason, rating_domain,
                 training_reference_source, training_reference_anchor_set, training_reference_anchor_epoch,
                 training_reference_rating, training_reference_rd, training_reference_vol
          FROM play.game_results
          WHERE game_id = ${gameId.value}::uuid"""
      .query[
        (
            Boolean,
            Option[Double],
            Option[Double],
            Option[Double],
            Option[Double],
            String,
            Option[String],
            String,
            Option[String],
            Option[String],
            Option[Int],
            Option[Double],
            Option[Double],
            Option[Double]
        )
      ]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map {
        case (
              applied,
              whiteBefore,
              whiteAfter,
              blackBefore,
              blackAfter,
              outcome,
              reason,
              domain,
              refSrc,
              refSet,
              refEpoch,
              refRat,
              refRd,
              refVol
            ) =>
          val ref = PgGameStore.ReferenceColumns(refSrc, refSet, refEpoch, refRat, refRd, refVol).captured match
            case CapturedTrainingReference.Recorded(reference) => Some(reference)
            case _                                             => None
          GameRatingChange(
            applied,
            (whiteBefore, whiteAfter).mapN(SeatRatingChange.apply),
            (blackBefore, blackAfter).mapN(SeatRatingChange.apply),
            // The CHECK constraints pin both vocabularies, so an unknown value is a hand-edited row; `legacy` and
            // "no domain" are the honest readings of one rather than a crash on a public route.
            RatingOutcome.fromWireName(outcome).getOrElse(RatingOutcome.Legacy),
            reason,
            RatingDomain.fromWireName(domain),
            ref
          )
      })

  def categoryRatingOf(identity: RatedIdentity, category: RatingCategory): IO[Glicko] =
    val row = identity match
      case RatedIdentity.Bot(team, name) =>
        sql"""SELECT rating, rd, vol FROM play.bot_ratings
              WHERE team = $team AND name = $name AND category = ${category.wireName}"""
      case RatedIdentity.User(id) =>
        sql"""SELECT rating, rd, vol FROM play.user_ratings
              WHERE user_id = $id::uuid AND category = ${category.wireName}"""
    row
      .query[(Double, Double, Double)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      // A missing row IS the fresh state, not a missing participant — see `RatingStore.categoryRatingOf`. The batch
      // has already established that the participant exists (`BotStore`/`UserStore.userById` found it) before it can
      // ever get here, so there is nothing else absence could mean.
      .map(_.fold(Glicko.Initial)((rating, rd, vol) => Glicko(rating, rd, vol)))

  def categoryRatingsOf(identity: RatedIdentity): IO[Map[RatingCategory, Glicko]] =
    val rows = identity match
      case RatedIdentity.Bot(team, name) =>
        sql"""SELECT category, rating, rd, vol FROM play.bot_ratings
              WHERE team = $team AND name = $name"""
      case RatedIdentity.User(id) =>
        sql"""SELECT category, rating, rd, vol FROM play.user_ratings
              WHERE user_id = $id::uuid"""
    rows
      .query[(String, Double, Double, Double)]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      // Unnameable categories drop out rather than crash, the `categoryTalliesFor` rule: this feeds a public profile.
      .map(_.flatMap { case (category, rating, rd, vol) =>
        RatingCategory.fromWireName(category).map(_ -> Glicko(rating, rd, vol))
      }.toMap)

  override def trainingStateOf(userId: String, category: RatingCategory): IO[TrainingState] =
    sql"""SELECT rating, rd, vol, games, wins, draws, losses, updated_at, computed_at
          FROM play.user_training_ratings
          WHERE user_id = $userId::uuid AND category = ${category.wireName}"""
      .query[(Double, Double, Double, Int, Int, Int, Int, Instant, Option[Instant])]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.fold(TrainingState.Initial) { case (r, rd, v, g, w, d, l, u, c) =>
        TrainingState(r, rd, v, g, w, d, l, Some(u), c)
      })

  override def trainingStatesOf(userId: String): IO[Map[RatingCategory, TrainingState]] =
    sql"""SELECT category, rating, rd, vol, games, wins, draws, losses, updated_at, computed_at
          FROM play.user_training_ratings
          WHERE user_id = $userId::uuid"""
      .query[(String, Double, Double, Double, Int, Int, Int, Int, Instant, Option[Instant])]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.flatMap { case (catStr, r, rd, v, g, w, d, l, u, c) =>
        RatingCategory.fromWireName(catStr).map(_ -> TrainingState(r, rd, v, g, w, d, l, Some(u), c))
      }.toMap)

  override def trainingReferenceOf(gameId: GameId): IO[CapturedTrainingReference] =
    sql"""SELECT training_reference_source, training_reference_anchor_set, training_reference_anchor_epoch,
                 training_reference_rating, training_reference_rd, training_reference_vol
          FROM play.game_results
          WHERE game_id = ${gameId.value}::uuid"""
      .query[PgGameStore.ReferenceTuple]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.fold(CapturedTrainingReference.NotRecorded)(PgGameStore.ReferenceColumns.fromTuple(_).captured))

  override def applyTrainingUpdate(
      gameId: GameId,
      userUpdate: RatingUpdate,
      botSeat: Seat,
      botRefRating: Double,
      score: Double,
      finishedAt: Instant
  ): IO[Unit] =
    val glicko = userUpdate.after
    val isWin  = if score > 0.75 then 1 else 0
    val isDraw = if score >= 0.25 && score <= 0.75 then 1 else 0
    val isLoss = if score < 0.25 then 1 else 0

    def updateTrainingState(userId: String): ConnectionIO[Unit] =
      sql"""INSERT INTO play.user_training_ratings (user_id, category, rating, rd, vol, games, wins, draws, losses, updated_at, computed_at)
            SELECT u.id, ${userUpdate.category.wireName},
                   ${glicko.rating}, ${glicko.deviation}, ${glicko.volatility},
                   1, $isWin, $isDraw, $isLoss, $finishedAt, now()
            FROM play.users u WHERE u.id = $userId::uuid
            ON CONFLICT (user_id, category)
            DO UPDATE SET rating = EXCLUDED.rating,
                          rd = EXCLUDED.rd,
                          vol = EXCLUDED.vol,
                          games = play.user_training_ratings.games + 1,
                          wins = play.user_training_ratings.wins + EXCLUDED.wins,
                          draws = play.user_training_ratings.draws + EXCLUDED.draws,
                          losses = play.user_training_ratings.losses + EXCLUDED.losses,
                          updated_at = GREATEST(play.user_training_ratings.updated_at, EXCLUDED.updated_at),
                          computed_at = now()""".update.run.void

    val seats: Either[Throwable, (Option[Double], Option[Double], Option[Double], Option[Double])] = botSeat match
      case Seat.White =>
        Right((Some(botRefRating), Some(botRefRating), Some(userUpdate.before.rating), Some(userUpdate.after.rating)))
      case Seat.Black =>
        Right((Some(userUpdate.before.rating), Some(userUpdate.after.rating), Some(botRefRating), Some(botRefRating)))
      case Seat.Spectator =>
        Left(new IllegalArgumentException("training update needs the bot's playing seat, got Spectator"))

    val userId: Either[Throwable, String] = userUpdate.identity match
      case RatedIdentity.User(id) => Right(id)
      case other => Left(new IllegalArgumentException(s"training update requires a user identity, got: $other"))

    // In IO, not thrown while the effect is being BUILT: an eager throw escapes the error channel every caller
    // composes with, and a store method that can abort before its IO is run cannot be retried or logged like the rest.
    (userId, seats).tupled.fold(
      IO.raiseError,
      { case (id, (wBefore, wAfter, bBefore, bAfter)) =>
        // The claim comes first and only takes an UNAPPLIED row. The competitive path can replay harmlessly because it
        // writes absolute ratings, but these counters are increments: a second drain of the same game (a retry, an
        // overlapping tick) would count the game twice and inflate `games`/W-D-L forever. Zero rows updated means
        // someone else already applied it, and then nothing else in this transaction may run.
        val claimRow: ConnectionIO[Int] =
          sql"""UPDATE play.game_results
                SET rating_applied_at = now(),
                    rating_epoch = (SELECT active_epoch FROM play.rating_epoch_control WHERE singleton),
                    white_rating_before = $wBefore,
                    white_rating_after = $wAfter,
                    black_rating_before = $bBefore,
                    black_rating_after = $bAfter,
                    rating_outcome = ${RatingOutcome.Applied.wireName},
                    rating_skip_reason = NULL
                WHERE game_id = ${gameId.value}::uuid AND rating_applied_at IS NULL""".update.run

        ratingEpochWrite {
          mayApplyInCurrentEpoch(gameId).flatMap { allowed =>
            claimRow.flatMap(claimed => updateTrainingState(id).whenA(claimed > 0)).whenA(allowed)
          }
        }
      }
    )

  /** One participant's rating write (#280), an upsert because the tables are sparse: the first rated game a participant
    * plays in a category creates its row, every later one updates it.
    *
    * '''`INSERT … SELECT` from the parent table, not `VALUES`''', so that a participant which vanished between the
    * batch's read and this write is a NO-OP. With bare `VALUES` the foreign key would raise instead, and the
    * consequences are out of all proportion to the race: the transaction aborts, the game is never stamped, and since
    * `drainQueue` has no per-row recovery it sits at the head of the queue failing every tick from then on — for an
    * account that is gone and is never coming back (`DELETE /auth/me`, #237, leaves the `user:` id in `game_results`
    * forever). The bot branch has no such delete path today; it is written the same way because the asymmetry, not the
    * guard, is what a future one would trip on.
    */
  private def updateCategoryGlicko(update: RatingUpdate): ConnectionIO[Unit] =
    val glicko = update.after
    update.identity match
      case RatedIdentity.Bot(team, name) =>
        sql"""INSERT INTO play.bot_ratings (team, name, category, rating, rd, vol)
              SELECT b.team, b.name, ${update.category.wireName},
                     ${glicko.rating}, ${glicko.deviation}, ${glicko.volatility}
              FROM play.bots b WHERE b.team = $team AND b.name = $name
              ON CONFLICT (team, name, category)
              DO UPDATE SET rating = EXCLUDED.rating, rd = EXCLUDED.rd, vol = EXCLUDED.vol""".update.run.void
      case RatedIdentity.User(id) =>
        sql"""INSERT INTO play.user_ratings (user_id, category, rating, rd, vol)
              SELECT u.id, ${update.category.wireName},
                     ${glicko.rating}, ${glicko.deviation}, ${glicko.volatility}
              FROM play.users u WHERE u.id = $id::uuid
              ON CONFLICT (user_id, category)
              DO UPDATE SET rating = EXCLUDED.rating, rd = EXCLUDED.rd, vol = EXCLUDED.vol""".update.run.void

  /** The claim stamp, carrying the movement it was stamped for (#296). One statement rather than a second UPDATE on the
    * same row: the numbers and the stamp describe the same event, and a skip passes `None` twice precisely so a skipped
    * game reads back as applied-with-no-movement instead of never-applied.
    */
  private def stampApplied(
      gameId: GameId,
      white: Option[RatingUpdate],
      black: Option[RatingUpdate],
      skipReason: Option[String] = None
  ): ConnectionIO[Unit] =
    def before(update: Option[RatingUpdate])   = update.map(_.before.rating)
    def after(update: Option[RatingUpdate])    = update.map(_.after.rating)
    def rdBefore(update: Option[RatingUpdate]) = update.map(_.before.deviation)
    def rdAfter(update: Option[RatingUpdate])  = update.map(_.after.deviation)
    // The outcome travels with the stamp (#146): `applied` when both seats' updates are written, `skipped` with the
    // batch's reason otherwise — so the stamp is never the only evidence of what happened to the row.
    val outcome =
      if white.isDefined && black.isDefined then RatingOutcome.Applied.wireName else RatingOutcome.Skipped.wireName
    sql"""UPDATE play.game_results
          SET rating_applied_at = now(),
              rating_epoch = (SELECT active_epoch FROM play.rating_epoch_control WHERE singleton),
              white_rating_before = ${before(white)},
              white_rating_after = ${after(white)},
              black_rating_before = ${before(black)},
              black_rating_after = ${after(black)},
              white_rd_before = ${rdBefore(white)},
              white_rd_after = ${rdAfter(white)},
              black_rd_before = ${rdBefore(black)},
              black_rd_after = ${rdAfter(black)},
              rating_outcome = $outcome,
              rating_skip_reason = $skipReason
          WHERE game_id = ${gameId.value}::uuid""".update.run.void

  // ── FinishedGamesStore (#343) ─────────────────────────────────────────────

  /** See [[FinishedGamesStore.finishedGamesPage]]. The count and the page are read from ONE snapshot (`REPEATABLE
    * READ`, read only): under the default `READ COMMITTED` each statement sees its own, so a game saved between the two
    * would be on the page and missing from `total`. `limit = 0` asks for the count alone and skips the page read.
    */
  def finishedGamesPage(query: FinishedGamesStore.Query): IO[FinishedGamesStore.Page] =
    val rows =
      if query.limit == 0 then List.empty[FinishedGameRow].pure[ConnectionIO]
      else
        finishedGamesPageFragment(query)
          .query[PgGameStore.FinishedListingTuple]
          .to[List]
          .map(_.flatMap(PgGameStore.finishedGameRow))
    (
      sql"SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY".update.run,
      finishedGamesCountFragment(query).query[Long].unique,
      rows
    ).mapN((_, total, page) => FinishedGamesStore.Page(page, total))
      .transact(xa)
      .timeout(SaveTimeout)

  /** The page read, named so `PgQueryCheckSuite` can prepare every filter combination (see [[pagedFragment]]). The
    * account joins are always present here because the page shows names; with `LIMIT` they run once per listed row.
    */
  private[store] def finishedGamesPageFragment(query: FinishedGamesStore.Query): Fragment =
    PgGameStore.FinishedListing.select ++ PgGameStore.FinishedListing.from ++ PgGameStore.FinishedListing.accounts ++
      PgGameStore.FinishedListing.where(query) ++ PgGameStore.FinishedListing.order ++
      fr"LIMIT ${query.limit.toLong} OFFSET ${query.offset.toLong}"

  /** The total the page is cut from. It joins the accounts only when a search needs their names: every other filter
    * reads `game_results` alone, so the default request counts straight off the window index.
    */
  private[store] def finishedGamesCountFragment(query: FinishedGamesStore.Query): Fragment =
    val joins = if query.search.isDefined then PgGameStore.FinishedListing.accounts else Fragment.empty
    fr"SELECT count(*)" ++ PgGameStore.FinishedListing.from ++ joins ++ PgGameStore.FinishedListing.where(query)

  // ── LeaderboardStore (#103) ───────────────────────────────────────────────

  /** Registered bots joined against transactionally maintained lifetime W-D-L before cutover, or the selected epoch's
    * counters afterwards. Live reads never aggregate result history. Historical cutoffs retain their original bounded
    * history semantics; published epoch snapshots are immutable.
    *
    * Ordered by the conservative estimate `rating − k·RD` (#169), not the raw rating — see
    * [[dicechess.play.rating.Glicko2.ConservativeOrderingK]] for the k and its justification. The routes' merged
    * re-sort (`LeaderboardRoutes`) uses the same key via `Glicko2.conservativeRating`, so this ORDER BY is really the
    * deterministic fetch order for the single-population case; keeping the two identical is what makes that harmless.
    */
  override def leaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int
  ): IO[List[LeaderboardEntry]] = leaderboard(category, maxRd, limit, None)

  override def leaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[Instant]
  ): IO[List[LeaderboardEntry]] =
    leaderboardSql(category, maxRd, limit, asOfCutoff).transact(xa).timeout(SaveTimeout)

  private[store] def leaderboardSql(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[Instant]
  ): ConnectionIO[List[LeaderboardEntry]] =
    activeRatingEpochSql.flatMap {
      case None                            => legacyLeaderboardSql(category, maxRd, limit, asOfCutoff)
      case Some(_) if asOfCutoff.isDefined =>
        new IllegalArgumentException("Use immutable snapshots for earlier rating epochs/cutoffs").raiseError
      case Some(_) =>
        sql"""SELECT b.team, b.name, r.rating, r.rd, b.on_ladder,
                      COALESCE(t.wins, 0), COALESCE(t.draws, 0), COALESCE(t.losses, 0)
               FROM play.bots b JOIN play.bot_ratings r
                 ON r.team = b.team AND r.name = b.name AND r.category = ${category.wireName}
               LEFT JOIN play.rating_epoch_counts t
                 ON t.participant_external_id = 'bot:team:' || b.team || ':' || b.name
                AND t.category = r.category
               WHERE r.rd <= $maxRd
               ORDER BY r.rating - ${Glicko2.ConservativeOrderingK} * r.rd DESC, r.rd, b.team, b.name
               LIMIT ${limit.toLong}"""
          .query[(String, String, Double, Double, Boolean, Int, Int, Int)]
          .to[List]
          .map(_.map { case (team, name, rating, rd, onLadder, wins, draws, losses) =>
            LeaderboardEntry(team, name, rating, rd, onLadder, ResultTally(wins, draws, losses))
          })
    }

  private def activeRatingEpochSql: ConnectionIO[Option[Int]] =
    sql"SELECT active_epoch FROM play.rating_epoch_control WHERE singleton".query[Option[Int]].unique

  private def legacyLeaderboardSql(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[Instant]
  ): ConnectionIO[List[LeaderboardEntry]] =
    asOfCutoff match
      case None =>
        sql"""SELECT b.team, b.name, r.rating, r.rd, b.on_ladder,
                     COALESCE(t.wins, 0), COALESCE(t.draws, 0), COALESCE(t.losses, 0)
              FROM play.bots b
              JOIN play.bot_ratings r
                ON r.team = b.team AND r.name = b.name AND r.category = ${category.wireName}
              LEFT JOIN play.leaderboard_lifetime_counts t
                ON t.participant_external_id = 'bot:team:' || b.team || ':' || b.name
               AND t.category = r.category
              WHERE r.rd <= $maxRd
              ORDER BY r.rating - ${Glicko2.ConservativeOrderingK} * r.rd DESC,
                       r.rd ASC, b.team, b.name
              LIMIT ${limit.toLong}"""
          .query[(String, String, Double, Double, Boolean, Int, Int, Int)]
          .to[List]
          .map(_.map { case (team, name, rating, rd, onLadder, wins, draws, losses) =>
            LeaderboardEntry(team, name, rating, rd, onLadder, ResultTally(wins, draws, losses))
          })

      case Some(cut) =>
        sql"""SELECT b.team, b.name,
                     COALESCE(latest_game.rating_after, 1500.0) AS effective_rating,
                     COALESCE(latest_game.rd_after, 350.0) AS effective_rd,
                     b.on_ladder,
                     COALESCE(t.wins, 0), COALESCE(t.draws, 0), COALESCE(t.losses, 0)
              FROM play.bots b
              JOIN play.bot_ratings r
                ON r.team = b.team AND r.name = b.name AND r.category = ${category.wireName}
              LEFT JOIN LATERAL (
                SELECT CASE
                         WHEN white_external_id = 'bot:team:' || b.team || ':' || b.name THEN white_rating_after
                         ELSE black_rating_after
                       END AS rating_after,
                       CASE
                         WHEN white_external_id = 'bot:team:' || b.team || ':' || b.name THEN white_rd_after
                         ELSE black_rd_after
                       END AS rd_after
                FROM play.game_results
                WHERE rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'
                  AND result IS NOT NULL AND category = ${category.wireName}
                  AND finished_at <= $cut
                  AND (white_external_id = 'bot:team:' || b.team || ':' || b.name
                       OR black_external_id = 'bot:team:' || b.team || ':' || b.name)
                  AND (
                    (white_external_id = 'bot:team:' || b.team || ':' || b.name AND white_rating_after IS NOT NULL)
                    OR
                    (black_external_id = 'bot:team:' || b.team || ':' || b.name AND black_rating_after IS NOT NULL)
                  )
                ORDER BY finished_at DESC, rating_applied_at DESC NULLS LAST, game_id DESC
                LIMIT 1
              ) latest_game ON true
              LEFT JOIN (
                SELECT external_id, SUM(win) AS wins, SUM(draw) AS draws, SUM(loss) AS losses
                FROM (
                  SELECT white_external_id AS external_id,
                         CASE WHEN result = 1  THEN 1 ELSE 0 END AS win,
                         CASE WHEN result = 0  THEN 1 ELSE 0 END AS draw,
                         CASE WHEN result = -1 THEN 1 ELSE 0 END AS loss
                  FROM play.game_results
                  WHERE rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'
                    AND result IS NOT NULL AND category = ${category.wireName}
                    AND finished_at <= $cut
                  UNION ALL
                  SELECT black_external_id,
                         CASE WHEN result = -1 THEN 1 ELSE 0 END,
                         CASE WHEN result = 0  THEN 1 ELSE 0 END,
                         CASE WHEN result = 1  THEN 1 ELSE 0 END
                  FROM play.game_results
                  WHERE rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'
                    AND result IS NOT NULL AND category = ${category.wireName}
                    AND finished_at <= $cut
                ) sides
                GROUP BY external_id
              ) t ON t.external_id = 'bot:team:' || b.team || ':' || b.name
              WHERE COALESCE(latest_game.rd_after, 350.0) <= $maxRd
              ORDER BY (COALESCE(latest_game.rating_after, 1500.0)) - ${Glicko2.ConservativeOrderingK} * (COALESCE(latest_game.rd_after, 350.0)) DESC,
                       (COALESCE(latest_game.rd_after, 350.0)) ASC,
                       b.team, b.name
              LIMIT ${limit.toLong}"""
          .query[(String, String, Double, Double, Boolean, Int, Int, Int)]
          .to[List]
          .map(_.map { case (team, name, rating, rd, onLadder, wins, draws, losses) =>
            LeaderboardEntry(team, name, rating, rd, onLadder, ResultTally(wins, draws, losses))
          })

  /** The account half of the same board (#249) — deliberately the SAME shape of query as `leaderboard` above, joining
    * `users` against the rated W-D-L aggregated from `game_results` by the account's `user:` external id. A player's
    * CLAIMED guest games are not counted here even though `/me/games` merges them: this is a public read, and folding
    * that history in would retroactively deanonymise every anonymous game the id ever played (#236).
    */
  override def playerLeaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int
  ): IO[List[PlayerLeaderboardEntry]] = playerLeaderboard(category, maxRd, limit, None)

  override def playerLeaderboard(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[Instant]
  ): IO[List[PlayerLeaderboardEntry]] =
    playerLeaderboardSql(category, maxRd, limit, asOfCutoff).transact(xa).timeout(SaveTimeout)

  private[store] def playerLeaderboardSql(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[Instant]
  ): ConnectionIO[List[PlayerLeaderboardEntry]] =
    activeRatingEpochSql.flatMap {
      case None                            => legacyPlayerLeaderboardSql(category, maxRd, limit, asOfCutoff)
      case Some(_) if asOfCutoff.isDefined =>
        new IllegalArgumentException("Use immutable snapshots for earlier rating epochs/cutoffs").raiseError
      case Some(_) =>
        sql"""SELECT u.nickname, r.rating, r.rd,
                      COALESCE(t.wins, 0), COALESCE(t.draws, 0), COALESCE(t.losses, 0)
               FROM play.users u JOIN play.user_ratings r
                 ON r.user_id = u.id AND r.category = ${category.wireName}
               LEFT JOIN play.rating_epoch_counts t
                 ON t.participant_external_id = 'user:' || u.id::text AND t.category = r.category
               WHERE r.rd <= $maxRd AND u.is_active
               ORDER BY r.rating - ${Glicko2.ConservativeOrderingK} * r.rd DESC, r.rd, u.nickname
               LIMIT ${limit.toLong}"""
          .query[(String, Double, Double, Int, Int, Int)]
          .to[List]
          .map(_.map { case (nickname, rating, rd, wins, draws, losses) =>
            PlayerLeaderboardEntry(nickname, rating, rd, ResultTally(wins, draws, losses))
          })
    }

  private def legacyPlayerLeaderboardSql(
      category: RatingCategory,
      maxRd: Double,
      limit: Int,
      asOfCutoff: Option[Instant]
  ): ConnectionIO[List[PlayerLeaderboardEntry]] =
    asOfCutoff match
      case None =>
        sql"""SELECT u.nickname, r.rating, r.rd,
                     COALESCE(t.wins, 0), COALESCE(t.draws, 0), COALESCE(t.losses, 0)
              FROM play.users u
              JOIN play.user_ratings r ON r.user_id = u.id AND r.category = ${category.wireName}
              LEFT JOIN play.leaderboard_lifetime_counts t
                ON t.participant_external_id = 'user:' || u.id::text
               AND t.category = r.category
              WHERE r.rd <= $maxRd AND u.is_active
              ORDER BY r.rating - ${Glicko2.ConservativeOrderingK} * r.rd DESC,
                       r.rd ASC, u.nickname
              LIMIT ${limit.toLong}"""
          .query[(String, Double, Double, Int, Int, Int)]
          .to[List]
          .map(_.map { case (nickname, rating, rd, wins, draws, losses) =>
            PlayerLeaderboardEntry(nickname, rating, rd, ResultTally(wins, draws, losses))
          })

      case Some(cut) =>
        sql"""SELECT u.nickname,
                     COALESCE(latest_game.rating_after, 1500.0) AS effective_rating,
                     COALESCE(latest_game.rd_after, 350.0) AS effective_rd,
                     COALESCE(t.wins, 0), COALESCE(t.draws, 0), COALESCE(t.losses, 0)
              FROM play.users u
              JOIN play.user_ratings r ON r.user_id = u.id AND r.category = ${category.wireName}
              LEFT JOIN LATERAL (
                SELECT CASE
                         WHEN white_external_id = 'user:' || u.id::text THEN white_rating_after
                         ELSE black_rating_after
                       END AS rating_after,
                       CASE
                         WHEN white_external_id = 'user:' || u.id::text THEN white_rd_after
                         ELSE black_rd_after
                       END AS rd_after
                FROM play.game_results
                WHERE rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'
                  AND result IS NOT NULL AND category = ${category.wireName}
                  AND finished_at <= $cut
                  AND (white_external_id = 'user:' || u.id::text
                       OR black_external_id = 'user:' || u.id::text)
                  AND (
                    (white_external_id = 'user:' || u.id::text AND white_rating_after IS NOT NULL)
                    OR
                    (black_external_id = 'user:' || u.id::text AND black_rating_after IS NOT NULL)
                  )
                ORDER BY finished_at DESC, rating_applied_at DESC NULLS LAST, game_id DESC
                LIMIT 1
              ) latest_game ON true
              LEFT JOIN (
                SELECT external_id, SUM(win) AS wins, SUM(draw) AS draws, SUM(loss) AS losses
                FROM (
                  SELECT white_external_id AS external_id,
                         CASE WHEN result = 1  THEN 1 ELSE 0 END AS win,
                         CASE WHEN result = 0  THEN 1 ELSE 0 END AS draw,
                         CASE WHEN result = -1 THEN 1 ELSE 0 END AS loss
                  FROM play.game_results
                  WHERE rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'
                    AND result IS NOT NULL AND category = ${category.wireName}
                    AND finished_at <= $cut
                  UNION ALL
                  SELECT black_external_id,
                         CASE WHEN result = -1 THEN 1 ELSE 0 END,
                         CASE WHEN result = 0  THEN 1 ELSE 0 END,
                         CASE WHEN result = 1  THEN 1 ELSE 0 END
                  FROM play.game_results
                  WHERE rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'
                    AND result IS NOT NULL AND category = ${category.wireName}
                    AND finished_at <= $cut
                ) sides
                GROUP BY external_id
              ) t ON t.external_id = 'user:' || u.id::text
              WHERE COALESCE(latest_game.rd_after, 350.0) <= $maxRd AND u.is_active
              ORDER BY (COALESCE(latest_game.rating_after, 1500.0)) - ${Glicko2.ConservativeOrderingK} * (COALESCE(latest_game.rd_after, 350.0)) DESC,
                       (COALESCE(latest_game.rd_after, 350.0)) ASC,
                       u.nickname
              LIMIT ${limit.toLong}"""
          .query[(String, Double, Double, Int, Int, Int)]
          .to[List]
          .map(_.map { case (nickname, rating, rd, wins, draws, losses) =>
            PlayerLeaderboardEntry(nickname, rating, rd, ResultTally(wins, draws, losses))
          })

  /** One participant's rated, decided record grouped by the row's stored `category` (V22, #335 — never by calling
    * `rating_category` per row; see that migration for the 28-second reason). Rows whose control categorises to NULL
    * are dropped rather than bucketed: an uncategorised game is casual from #280 on, and the historical ones that were
    * rated belong to no scale to be counted on.
    */
  def categoryTalliesFor(externalId: String): IO[Map[RatingCategory, ResultTally]] =
    activeRatingEpochSql
      .flatMap {
        case None    => legacyCategoryTalliesSql(externalId)
        case Some(_) =>
          sql"""SELECT category, wins, draws, losses FROM play.rating_epoch_counts
               WHERE participant_external_id = $externalId"""
            .query[(String, Int, Int, Int)]
            .to[List]
            .map(_.flatMap { case (category, wins, draws, losses) =>
              RatingCategory.fromWireName(category).map(_ -> ResultTally(wins, draws, losses))
            }.toMap)
      }
      .transact(xa)
      .timeout(SaveTimeout)

  private def legacyCategoryTalliesSql(externalId: String): ConnectionIO[Map[RatingCategory, ResultTally]] =
    // The tally is the COMPETITIVE record. A training row (#149) is stamped `applied` because the batch really
    // did apply a training update, so filtering on the outcome alone would start counting human-vs-bot games
    // in this record — the one thing ADR 008's domain separation exists to prevent.
    sql"""SELECT category,
            COALESCE(SUM(CASE WHEN (white_external_id = $externalId AND result = 1)
                               OR (black_external_id = $externalId AND result = -1) THEN 1 ELSE 0 END), 0),
            COALESCE(SUM(CASE WHEN result = 0 THEN 1 ELSE 0 END), 0),
            COALESCE(SUM(CASE WHEN (white_external_id = $externalId AND result = -1)
                               OR (black_external_id = $externalId AND result = 1) THEN 1 ELSE 0 END), 0)
          FROM play.game_results
          WHERE rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'
            AND result IS NOT NULL AND category IS NOT NULL
            AND (white_external_id = $externalId OR black_external_id = $externalId)
          GROUP BY 1"""
      .query[(String, Int, Int, Int)]
      .to[List]
      .map(_.flatMap { case (category, wins, draws, losses) =>
        // `flatMap` over the parse, not `get`: the column is generated by `rating_category`, so it can only hold a
        // name this server knows — but a value it cannot name must drop out of a public tally rather than crash the
        // profile it feeds.
        RatingCategory.fromWireName(category).map(_ -> ResultTally(wins, draws, losses))
      }.toMap)

  /** The same participant predicate as [[categoryTalliesFor]] minus `rated = true` and the category split —
    * deliberately not derived from it (no `+casualCount` arithmetic on two separate queries): a plain COUNT is the
    * whole answer, and matching the sibling query's shape makes the relationship visible rather than implied.
    */
  def totalGamesFor(externalId: String): IO[Int] =
    sql"""SELECT count(*)
          FROM play.game_results
          WHERE result IS NOT NULL AND (white_external_id = $externalId OR black_external_id = $externalId)"""
      .query[Int]
      .unique
      .transact(xa)
      .timeout(SaveTimeout)

  override def liveLeaderboardView(
      category: RatingCategory,
      wantedBots: Boolean,
      wantedPlayers: Boolean,
      maxRd: Double,
      limit: Int
  ): IO[LeaderboardStore.LiveLeaderboardView] =
    val tx: ConnectionIO[LeaderboardStore.LiveLeaderboardView] = for
      _    <- sql"SET TRANSACTION ISOLATION LEVEL REPEATABLE READ".update.run
      bots <-
        if wantedBots then leaderboardSql(category, maxRd, limit, None)
        else List.empty[LeaderboardEntry].pure[ConnectionIO]
      players <-
        if wantedPlayers then playerLeaderboardSql(category, maxRd, limit, None)
        else List.empty[PlayerLeaderboardEntry].pure[ConnectionIO]
      snapshot <- latestBotStrengthSnapshotMetadataSql(category)
      cutoff   <- latestAppliedCutoffSql(category)
    yield LeaderboardStore.LiveLeaderboardView(bots, players, snapshot, cutoff._1, cutoff._2)

    tx.transact(xa).timeout(SaveTimeout)

  private def latestBotStrengthSnapshotMetadataSql(category: RatingCategory): ConnectionIO[Option[RatingSnapshot]] =
    activeRatingEpochSql.flatMap {
      case None        => legacyLatestSnapshotMetadataSql(category)
      case Some(epoch) =>
        sql"""SELECT r.anchor_set_version, r.cutoff, r.applied_at
               FROM play.rating_epoch_control c JOIN play.rating_epoch_runs r ON r.run_id = c.active_run_id
               WHERE c.singleton"""
          .query[(String, Instant, Instant)]
          .option
          .map(_.map { case (anchors, cutoff, computedAt) =>
            RatingSnapshot(category.wireName, epoch, anchors, cutoff, computedAt, true, Nil)
          })
    }

  private def legacyLatestSnapshotMetadataSql(category: RatingCategory): ConnectionIO[Option[RatingSnapshot]] =
    sql"""SELECT category, epoch, anchor_set_version, cutoff, computed_at, is_current
          FROM play.bot_strength_snapshots
          WHERE category = ${category.wireName} AND is_current = TRUE
          ORDER BY epoch DESC, computed_at DESC
          LIMIT 1"""
      .query[(String, Int, String, Instant, Instant, Boolean)]
      .option
      .map(_.map { case (cat, ep, anchorSetVer, cutoff, computedAt, isCurrent) =>
        RatingSnapshot(cat, ep, anchorSetVer, cutoff, computedAt, isCurrent, Nil)
      })

  private def latestBotStrengthSnapshotSql(category: RatingCategory): ConnectionIO[Option[RatingSnapshot]] =
    sql"""SELECT category, epoch, anchor_set_version, cutoff, computed_at, is_current, payload
          FROM play.bot_strength_snapshots
          WHERE category = ${category.wireName} AND is_current = TRUE
            AND ((SELECT active_epoch FROM play.rating_epoch_control WHERE singleton) IS NULL
                 OR epoch = (SELECT active_epoch FROM play.rating_epoch_control WHERE singleton))
          ORDER BY epoch DESC, computed_at DESC
          LIMIT 1"""
      .query[(String, Int, String, Instant, Instant, Boolean, Json)]
      .option
      .map(_.flatMap { case (cat, ep, anchorSetVer, cutoff, computedAt, isCurrent, payload) =>
        payload.hcursor.downField("leaders").as[List[dicechess.play.server.LeaderRow]].toOption.map { leaders =>
          RatingSnapshot(cat, ep, anchorSetVer, cutoff, computedAt, isCurrent, leaders)
        }
      })

  override def latestBotStrengthSnapshot(category: RatingCategory): IO[Option[RatingSnapshot]] =
    latestBotStrengthSnapshotSql(category).transact(xa).timeout(SaveTimeout)

  override def botStrengthSnapshotAt(
      category: RatingCategory,
      epoch: Int,
      cutoff: Instant
  ): IO[Option[RatingSnapshot]] =
    sql"""SELECT category, epoch, anchor_set_version, cutoff, computed_at, is_current, payload
          FROM play.bot_strength_snapshots
          WHERE category = ${category.wireName} AND epoch = $epoch AND cutoff = $cutoff"""
      .query[(String, Int, String, Instant, Instant, Boolean, Json)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.flatMap { case (cat, ep, anchorSetVer, cut, computedAt, isCurrent, payload) =>
        payload.hcursor.downField("leaders").as[List[dicechess.play.server.LeaderRow]].toOption.map { leaders =>
          RatingSnapshot(cat, ep, anchorSetVer, cut, computedAt, isCurrent, leaders)
        }
      })

  override def listBotStrengthSnapshots(
      category: RatingCategory,
      epoch: Option[Int]
  ): IO[List[RatingSnapshotSummary]] =
    val query = epoch match
      case Some(ep) =>
        sql"""SELECT category, epoch, anchor_set_version, cutoff, computed_at, is_current,
                     COALESCE(jsonb_array_length(payload->'leaders'), 0)
              FROM play.bot_strength_snapshots
              WHERE category = ${category.wireName} AND epoch = $ep
              ORDER BY computed_at DESC LIMIT 50"""
      case None =>
        sql"""SELECT category, epoch, anchor_set_version, cutoff, computed_at, is_current,
                     COALESCE(jsonb_array_length(payload->'leaders'), 0)
              FROM play.bot_strength_snapshots
              WHERE category = ${category.wireName}
              ORDER BY epoch DESC, computed_at DESC LIMIT 50"""
    query
      .query[(String, Int, String, Instant, Instant, Boolean, Int)]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map { case (cat, ep, anchorSetVer, cutoff, computedAt, isCurrent, count) =>
        RatingSnapshotSummary(cat, ep, anchorSetVer, cutoff, computedAt, isCurrent, count)
      })

  private def latestAppliedCutoffSql(category: RatingCategory): ConnectionIO[(Option[Instant], Option[Instant])] =
    activeRatingEpochSql.flatMap {
      case None        => legacyLatestAppliedCutoffSql(category)
      case Some(epoch) =>
        epochProvenanceQuery(category, epoch)
          .query[(Option[Instant], Option[Instant])]
          .unique
    }

  private def legacyLatestAppliedCutoffSql(category: RatingCategory): ConnectionIO[(Option[Instant], Option[Instant])] =
    lifetimeProvenanceQuery(category)
      .query[(Option[Instant], Option[Instant])]
      .unique

  private[store] def epochProvenanceQuery(category: RatingCategory, epoch: Int): Fragment =
    sql"""SELECT GREATEST(r.cutoff, g.cutoff), GREATEST(r.applied_at, g.computed_at)
               FROM play.rating_epoch_control c JOIN play.rating_epoch_runs r ON r.run_id = c.active_run_id
               CROSS JOIN (
                 SELECT
                   (SELECT MAX(finished_at) FROM play.game_results
                    WHERE rating_epoch = $epoch AND category = ${category.wireName}
                      AND rating_outcome = 'applied' AND rating_domain <> 'training') AS cutoff,
                   (SELECT MAX(rating_applied_at) FROM play.game_results
                    WHERE rating_epoch = $epoch AND category = ${category.wireName}
                      AND rating_outcome = 'applied' AND rating_domain <> 'training') AS computed_at
               ) g WHERE c.singleton"""

  private[store] def lifetimeProvenanceQuery(category: RatingCategory): Fragment =
    sql"""SELECT
          (SELECT MAX(finished_at) FROM play.game_results
           WHERE category = ${category.wireName}
             AND rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training'),
          (SELECT MAX(COALESCE(rating_applied_at, finished_at)) FROM play.game_results
           WHERE category = ${category.wireName}
             AND rating_outcome IN ('applied', 'legacy') AND rating_domain <> 'training')"""

  override def latestAppliedCutoff(category: RatingCategory): IO[(Option[Instant], Option[Instant])] =
    latestAppliedCutoffSql(category).transact(xa).timeout(SaveTimeout)

  override def saveBotStrengthSnapshot(
      category: RatingCategory,
      epoch: Int,
      anchorSetVersion: String,
      cutoff: Instant,
      leaders: List[dicechess.play.server.LeaderRow]
  ): IO[LeaderboardStore.SnapshotSaveResult] =
    if epoch < 1 then IO.raiseError(new IllegalArgumentException(s"Cannot save snapshot with epoch $epoch < 1"))
    else
      val payload = io.circe.Json.obj("leaders" -> io.circe.syntax.EncoderOps(leaders).asJson)
      val lockKey = s"bot_strength_snapshots:${category.wireName}:$epoch"
      val tx      = for
        _ <- sql"""SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($lockKey, 0))""".query[Int].unique.void
        insertedIdOpt <- sql"""INSERT INTO play.bot_strength_snapshots
                                 (category, epoch, anchor_set_version, cutoff, computed_at, is_current, payload)
                               VALUES (${category.wireName}, $epoch, $anchorSetVersion, $cutoff, clock_timestamp(), FALSE, $payload)
                               ON CONFLICT (category, epoch, cutoff) DO NOTHING
                               RETURNING id""".query[Long].option
        id <- insertedIdOpt match
          case Some(newId) => newId.pure[ConnectionIO]
          case None        =>
            sql"""SELECT id FROM play.bot_strength_snapshots
                  WHERE category = ${category.wireName} AND epoch = $epoch AND cutoff = $cutoff""".query[Long].unique
        currentCutoffOpt <- sql"""SELECT cutoff FROM play.bot_strength_snapshots
                                  WHERE category = ${category.wireName} AND epoch = $epoch AND is_current = TRUE"""
          .query[Instant]
          .option
        shouldBeCurrent = currentCutoffOpt.forall(curCutoff => !cutoff.isBefore(curCutoff))
        _ <-
          if shouldBeCurrent then
            for
              _ <- sql"""UPDATE play.bot_strength_snapshots
                       SET is_current = FALSE
                       WHERE category = ${category.wireName} AND epoch = $epoch AND is_current = TRUE AND id <> $id""".update.run
              _ <- sql"""UPDATE play.bot_strength_snapshots
                       SET is_current = TRUE
                       WHERE id = $id""".update.run
            yield ()
          else ().pure[ConnectionIO]
      yield LeaderboardStore.SnapshotSaveResult(id, insertedIdOpt.isDefined)
      tx.transact(xa).timeout(SaveTimeout)

  // ── UserStore (#232) ────────────────────────────────────────────────────────

  /** See [[UserStore.upsertOnLogin]]. The find-or-create runs in one transaction; the three ways it can be forced to
    * retry are all resolved by retrying the WHOLE transaction rather than handling them inline (an aborted transaction
    * leaves nothing useful to run after it anyway): a nickname collision or a name currently on hold (#275) retries
    * with the next candidate, and a lost race on the `(provider, subject)` primary key retries into the winner's
    * identity via the initial find.
    */
  def upsertOnLogin(
      provider: String,
      subject: String,
      email: Option[String],
      freshNickname: IO[String]
  ): IO[UserAccount] =
    def attempt(remaining: Int): IO[UserAccount] =
      (freshNickname, IO(UUID.randomUUID().toString)).flatMapN { (nickname, newId) =>
        signIn(provider, subject, email, newId, nickname)
          .transact(xa)
          .timeout(SaveTimeout)
          .flatMap {
            case SignInOutcome.Created(user) => IO.pure(user)
            case SignInOutcome.NicknameHeld  =>
              if remaining > 1 then attempt(remaining - 1)
              else
                IO.raiseError(
                  RuntimeException(s"upsertOnLogin: $NicknameRetries candidates in a row were all on hold (#275)")
                )
          }
          .recoverWith {
            case e: SQLException if e.getSQLState == UniqueViolation && remaining > 1 => attempt(remaining - 1)
          }
      }
    attempt(NicknameRetries)

  /** `signIn`'s two outcomes (#275), spelled as data rather than an exception: a held candidate is expected, routine
    * control flow — `upsertOnLogin` is the only reader, and it just picks the next candidate — not the kind of failure
    * an exception should model.
    */
  private enum SignInOutcome:
    case Created(user: UserAccount)
    case NicknameHeld

  private def signIn(
      provider: String,
      subject: String,
      email: Option[String],
      newId: String,
      nickname: String
  ): ConnectionIO[SignInOutcome] =
    sql"""SELECT user_id::text FROM play.user_identities
          WHERE provider = $provider AND subject = $subject""".query[String].option.flatMap {
      case Some(id) =>
        // COALESCE keeps a previously-known email when the provider omits it on a later login,
        // instead of blanking the owner's own profile view.
        (sql"""UPDATE play.users SET last_login_at = now() WHERE id = $id::uuid""".update.run *>
          sql"""UPDATE play.user_identities SET email = COALESCE($email, email)
                WHERE provider = $provider AND subject = $subject""".update.run) *>
          userRow(id).map(SignInOutcome.Created.apply)
      case None =>
        // The hold (#275) must bind fresh registrations too, or a lucky word-list draw could hand a brand-new
        // account someone else's just-vacated name — the exact grab the hold exists to prevent, just via the
        // generator instead of a manual rename. `newId` is freshly minted, so it can never match a hold's own
        // `previous_owner_id`: this is equivalent to "is ANY hold on this name still active", spelled with the same
        // helper `renameTx` uses to exempt reclaiming your own just-vacated name.
        //
        // The advisory lock (same one `renameTx` takes on the name it vacates) closes the race where THIS check runs
        // moments before a rename's vacate-and-hold commits: without it, this transaction could read "not held" and
        // still finish its INSERT after that commit, handing the fresh account a name the hold now (correctly)
        // protects. See `lockNicknames` for why an advisory lock, not a row lock, is what serializes a check against a
        // name that has no row of its own to lock.
        lockNicknames(nickname) *>
          nicknameHeldByOther(nickname, requester = newId).flatMap {
            case true  => SignInOutcome.NicknameHeld.pure[ConnectionIO]
            case false =>
              (sql"""INSERT INTO play.users (id, nickname, last_login_at)
                    VALUES ($newId::uuid, $nickname, now())""".update.run *>
                sql"""INSERT INTO play.user_identities (provider, subject, user_id, email)
                      VALUES ($provider, $subject, $newId::uuid, $email)""".update.run) *>
                userRow(newId).map(SignInOutcome.Created.apply)
          }
    }

  /** The one projection both account reads share — a single site to extend when `users` grows a column, so the SELECT
    * list and the read tuple cannot drift apart between `.unique` and `.option` call sites.
    */
  private def selectUser(id: String): Query0[UserAccount] =
    sql"""SELECT id::text, nickname, created_at, last_login_at, is_active
          FROM play.users WHERE id = $id::uuid"""
      .query[(String, String, Instant, Option[Instant], Boolean)]
      .map(UserAccount.apply.tupled)

  /** `.unique` on purpose: within `signIn`'s own transaction the row it just touched cannot be absent, so a miss here
    * is a genuine invariant break worth raising, not an `Option` for callers to shrug at.
    */
  private def userRow(id: String): ConnectionIO[UserAccount] =
    selectUser(id).unique

  def userById(id: String): IO[Option[UserAccount]] =
    selectUser(id).option
      .transact(xa)
      .timeout(SaveTimeout)

  /** Case-insensitive by `lower(nickname)` — the same expression V14's unique index is built on, so this lookup uses
    * that index rather than scanning.
    */
  def byNickname(nickname: String): IO[Option[UserAccount]] =
    sql"""SELECT id::text, nickname, created_at, last_login_at, is_active
          FROM play.users WHERE lower(nickname) = lower($nickname)"""
      .query[(String, String, Instant, Option[Instant], Boolean)]
      .option
      .transact(xa)
      .timeout(SaveTimeout)
      .map(_.map(UserAccount.apply.tupled))

  /** Account external ids to nicknames, for the public seat/opponent faces (#194 step 4).
    *
    * Only `user:` ids are looked at — a `guest:` id is dropped before the query is even built, because resolving one to
    * the nickname of the account that claimed it would deanonymise that id's whole past (see the trait's contract).
    *
    * Parsing goes through `Principal.fromUserExternalId`, which owns the format and verifies the uuid shape — these ids
    * come out of `game_results`, so the list can hold anything a client ever wrote, and a malformed one must yield "no
    * name" rather than reach a `::uuid` cast and fail the transaction, taking a whole history page with it.
    *
    * `is_active` filters deactivated accounts, which this public surface treats as absent everywhere else too.
    */
  private[store] def nicknameFragment(ids: NonEmptyList[String]): Fragment =
    fr"SELECT id::text, nickname FROM play.users WHERE is_active AND " ++ fragments.in(fr"id::text", ids)

  override def nicknamesByExternalId(externalIds: List[String]): IO[Map[String, String]] =
    val userIds = externalIds.flatMap(Principal.fromUserExternalId).distinct
    NonEmptyList
      .fromList(userIds)
      .fold(IO.pure(Map.empty[String, String])): ids =>
        nicknameFragment(ids)
          .query[(String, String)]
          .to[List]
          .transact(xa)
          .timeout(SaveTimeout)
          .map(_.map((id, nickname) => Principal.User(id).externalId -> nickname).toMap)

  /** Settled ratings for a mixed bag of seat external ids, keyed back by external id (#290) — the batched read the
    * registry samples once per game creation, same shape as [[nicknamesByExternalId]] right above.
    *
    * "Settled" is the leaderboard's own visibility rule (`rd <= maxRd`, plus `is_active` for accounts), applied here so
    * the live board can never show a rating the board itself would hide. Ids that are neither `user:<uuid>` nor
    * `bot:team:...` (guests in particular) are never queried, so they cannot come back rated no matter what is in the
    * tables.
    *
    * The rating is read in the CATEGORY OF THE GAME BEING CREATED (#280), which is what makes a seat's badge answer the
    * question a player is actually asking — "how good is this opponent at THIS speed". A participant with no row in
    * that category simply has no settled rating there, so the seat renders bare, the same as a guest's: the inner-join
    * semantics come for free from the sparse tables (V21).
    */
  private[store] def settledUserRatingsFragment(
      ids: NonEmptyList[String],
      category: RatingCategory,
      maxRd: Double
  ): Fragment =
    fr"""SELECT u.id::text, r.rating FROM play.users u
         JOIN play.user_ratings r ON r.user_id = u.id AND r.category = ${category.wireName}
         WHERE u.is_active AND r.rd <= $maxRd AND """ ++ fragments.in(fr"u.id::text", ids)

  private[store] def settledBotRatingsFragment(
      ids: NonEmptyList[String],
      category: RatingCategory,
      maxRd: Double
  ): Fragment =
    fr"""SELECT 'bot:team:' || b.team || ':' || b.name, r.rating FROM play.bots b
         JOIN play.bot_ratings r
           ON r.team = b.team AND r.name = b.name AND r.category = ${category.wireName}
         WHERE r.rd <= $maxRd AND """ ++
      fragments.in(fr"'bot:team:' || b.team || ':' || b.name", ids)

  def settledRatingsByExternalId(
      externalIds: List[String],
      category: RatingCategory,
      maxRd: Double
  ): IO[Map[String, Double]] =
    val userIds = externalIds.flatMap(Principal.fromUserExternalId).distinct
    val botIds  = externalIds.filter(id => Principal.fromBotExternalId(id).isDefined).distinct
    val users   = NonEmptyList
      .fromList(userIds)
      .fold(IO.pure(Map.empty[String, Double])): ids =>
        settledUserRatingsFragment(ids, category, maxRd)
          .query[(String, Double)]
          .to[List]
          .transact(xa)
          .timeout(SaveTimeout)
          .map(_.map((id, rating) => Principal.User(id).externalId -> rating).toMap)
    val bots = NonEmptyList
      .fromList(botIds)
      .fold(IO.pure(Map.empty[String, Double])): ids =>
        settledBotRatingsFragment(ids, category, maxRd)
          .query[(String, Double)]
          .to[List]
          .transact(xa)
          .timeout(SaveTimeout)
          .map(_.toMap)
    // Independent tables, independent reads — combine in parallel so a mixed human-vs-bot game costs one round-trip.
    (users, bots).parMapN(_ ++ _)

  /** See [[UserStore.updateNickname]]. `now` is sampled once, outside the transaction, so the cooldown check, the
    * write, and the hold/history rows it produces all agree on one instant — the same reason `Retention.tick` samples
    * its own cutoff before touching the database.
    */
  def updateNickname(userId: String, nickname: String): IO[NicknameUpdate] =
    IO.realTimeInstant.flatMap { now =>
      renameTx(userId, nickname, now)
        .transact(xa)
        .timeout(SaveTimeout)
        .recover { case e: SQLException if e.getSQLState == UniqueViolation => NicknameUpdate.Taken }
    }

  /** Serializes any two transactions contending for the SAME nickname(s) (#275) — a fresh registration's hold check
    * racing the exact commit of the rename that creates that hold, or two renames racing to swap the same pair of
    * names. `released_nicknames` has no row for a name that has never been vacated, and `users` has no row for a name
    * nobody has claimed yet, so there is nothing to `SELECT ... FOR UPDATE` on for either side of that check — a
    * Postgres advisory lock, keyed by the name itself rather than any row, is what closes that gap.
    * `pg_advisory_xact_lock` (not the session-scoped variant) so it releases automatically at this transaction's commit
    * or rollback, exactly when the state it protects becomes visible to whoever was waiting.
    *
    * Locks are acquired case-insensitively, sorted, one at a time: sorting makes two contending transactions request
    * the SAME names in the SAME order, so one fully finishes before the other proceeds instead of each holding one lock
    * while waiting on the other's.
    */
  private def lockNicknames(names: String*): ConnectionIO[Unit] =
    names.map(_.toLowerCase).distinct.sorted.traverse_ { name =>
      sql"SELECT pg_advisory_xact_lock(hashtext($name))".query[Unit].unique
    }

  /** Is `nickname` currently held (#275) for someone other than `requester`? `requester` is the account asking — either
    * an existing owner reclaiming their own just-vacated name (never blocked by their own hold), or a brand-new
    * `upsertOnLogin` id that cannot possibly match an existing hold's `previous_owner_id`, which makes this the same
    * check as "is ANY hold on this name still active" for a fresh registration. Callers must hold `lockNicknames` on
    * `nickname` first — this check alone is not atomic with whatever the caller does with its answer.
    */
  private def nicknameHeldByOther(nickname: String, requester: String): ConnectionIO[Boolean] =
    sql"""SELECT 1 FROM play.released_nicknames
          WHERE nickname_lower = lower($nickname) AND expires_at > now() AND previous_owner_id <> $requester::uuid
          LIMIT 1""".query[Int].option.map(_.isDefined)

  /** The rename write itself (#275): cooldown, then hold, then — only past both gates — the update plus its two
    * side-effect rows, all one transaction so a crash between them can never leave a rename applied without its history
    * entry or its old name's hold.
    *
    * `FOR UPDATE` on the account's own row closes the OTHER race (#275): without it, two concurrent renames by the SAME
    * account each read `nickname_changed_at` before either writes, both see no cooldown, and both succeed — a
    * self-inflicted double rename inside the 90-day window. The second transaction's `SELECT ... FOR UPDATE` instead
    * blocks until the first commits, then re-reads the row it's about to act on and finds the cooldown the first rename
    * just started.
    *
    * A pure case change (old and new agree case-insensitively) skips every check and every side effect: nothing is
    * actually vacated, so gating it on the cooldown would let one cosmetic re-case burn the budget for a real rename —
    * and it would release the "old" name into its own hold while the same account still holds it, a hold entry that
    * describes nothing that happened.
    */
  private def renameTx(userId: String, nickname: String, now: Instant): ConnectionIO[NicknameUpdate] =
    sql"""SELECT nickname, nickname_changed_at FROM play.users WHERE id = $userId::uuid FOR UPDATE"""
      .query[(String, Option[Instant])]
      .option
      .flatMap {
        case None => NicknameUpdate.UserNotFound.pure[ConnectionIO]
        case Some((oldNickname, _)) if oldNickname.equalsIgnoreCase(nickname) =>
          sql"""UPDATE play.users SET nickname = $nickname WHERE id = $userId::uuid""".update.run
            .as(NicknameUpdate.Updated)
        case Some((oldNickname, changedAt)) =>
          val cooldownEnds = changedAt.map(_.plusSeconds(RenameCooldown.toSeconds))
          cooldownEnds match
            case Some(until) if until.isAfter(now) =>
              NicknameUpdate.CooldownActive((until.getEpochSecond - now.getEpochSecond).seconds).pure[ConnectionIO]
            case _ =>
              lockNicknames(oldNickname, nickname) *>
                nicknameHeldByOther(nickname, requester = userId).flatMap {
                  case true  => NicknameUpdate.Held.pure[ConnectionIO]
                  case false =>
                    for
                      rows <- sql"""UPDATE play.users SET nickname = $nickname, nickname_changed_at = $now
                                    WHERE id = $userId::uuid""".update.run
                      _ <- sql"""INSERT INTO play.nickname_history (user_id, old_nickname, new_nickname, changed_at)
                                    VALUES ($userId::uuid, $oldNickname, $nickname, $now)""".update.run
                      _ <- sql"""INSERT INTO play.released_nicknames (nickname_lower, previous_owner_id, released_at, expires_at)
                                    VALUES (lower($oldNickname), $userId::uuid, $now, ${now.plusSeconds(
                          NicknameHold.toSeconds
                        )})""".update.run
                    yield if rows == 0 then NicknameUpdate.UserNotFound else NicknameUpdate.Updated
                }
      }

  /** See [[UserStore.linkGuest]]. The no-op `DO UPDATE` is deliberate — unlike `DO NOTHING` it returns (and locks) the
    * existing row, so one statement answers both "claimed it" and "who already had it" without a second, racy SELECT.
    * The claim being keyed on `guest_id` alone is what makes `ClaimedByAnother` terminal.
    */
  def linkGuest(userId: String, guestId: String): IO[GuestLink] =
    sql"""INSERT INTO play.user_guest_links (guest_id, user_id)
          VALUES ($guestId::uuid, $userId::uuid)
          ON CONFLICT (guest_id) DO UPDATE SET guest_id = EXCLUDED.guest_id
          RETURNING user_id::text"""
      .query[String]
      .unique
      .transact(xa)
      .timeout(SaveTimeout)
      .map(owner => if owner == userId then GuestLink.Linked else GuestLink.ClaimedByAnother)
      .recover { case e: SQLException if e.getSQLState == ForeignKeyViolation => GuestLink.UserNotFound }

  def guestsOf(userId: String): IO[List[String]] =
    sql"""SELECT guest_id::text FROM play.user_guest_links
          WHERE user_id = $userId::uuid
          ORDER BY linked_at, guest_id"""
      .query[String]
      .to[List]
      .transact(xa)
      .timeout(SaveTimeout)

  private def revokeDeletedUserFromBot(
      ownerExternalId: String,
      team: String,
      name: String,
      context: WebhookRequestContext
  ): ConnectionIO[Unit] =
    for
      _      <- webhookFence(team, name)
      locked <- lockWebhookBot(team, name)
      now    <- databaseClock
      _      <- locked.traverse_ { rawBot =>
        expirePendingWebhookSetup(rawBot, now, context).flatMap { bot =>
          revokeDeletedUserAuthority(ownerExternalId, bot, now, context)
        }
      }
    yield ()

  private def revokeDeletedUserAuthority(
      ownerExternalId: String,
      bot: WebhookBotControl,
      now: Instant,
      context: WebhookRequestContext
  ): ConnectionIO[Unit] =
    val actor = WebhookActor(WebhookActorKind.System, s"account-deletion:$ownerExternalId")
    pendingWebhookSetup(bot).flatMap { pending =>
      val releasesOwnership = bot.ownerExternalId.contains(ownerExternalId)
      val revokedSetup      =
        pending.filter(setup => releasesOwnership || sameUserAuthority(setup.actorId, ownerExternalId))
      if !releasesOwnership && revokedSetup.isEmpty then ().pure[ConnectionIO]
      else
        val nextRevision = UUID.randomUUID()
        for
          registrationId <- activeRegistrationId(bot)
          _              <- revokedSetup.traverse_ { setup =>
            terminateWebhookSetup(setup.setupId, WebhookSetupTerminalStatus.Invalidated, now) *>
              auditWebhookTx(
                actor,
                bot,
                WebhookSetupInvalidateAction,
                context,
                WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
                Json.obj("setupId" -> setup.setupId.toString.asJson, "reason" -> "account_deletion".asJson)
              )
          }
          _ <- releaseDeletedUserOwnership(bot, ownerExternalId, nextRevision, releasesOwnership)
          _ <- auditWebhookTx(
            actor,
            bot,
            "webhook.authority.owner_release",
            context,
            WebhookAuditTransition(bot.revision, nextRevision, registrationId, registrationId),
            Json.obj(
              "ownershipGenerationBefore" -> bot.ownershipGeneration.asJson,
              "ownershipGenerationAfter"  -> (bot.ownershipGeneration + 1L).asJson,
              "reason"                    -> "account_deletion".asJson
            )
          ).whenA(releasesOwnership)
        yield ()
    }

  private def releaseDeletedUserOwnership(
      bot: WebhookBotControl,
      ownerExternalId: String,
      nextRevision: UUID,
      releasesOwnership: Boolean
  ): ConnectionIO[Unit] =
    if releasesOwnership then sql"""UPDATE play.bots
             SET owner_external_id = NULL,
                 ownership_generation = ownership_generation + 1,
                 webhook_revision = $nextRevision
             WHERE team = ${bot.team} AND name = ${bot.name} AND owner_external_id = $ownerExternalId""".update.run.void
    else sql"""UPDATE play.bots SET webhook_revision = $nextRevision
             WHERE team = ${bot.team} AND name = ${bot.name}""".update.run.void

  def deleteUser(userId: String): IO[Boolean] =
    val ownerExternalId = s"user:$userId"
    val actorId         = userAuthorityId(ownerExternalId).fold(userId)(_.toString)
    val context         = WebhookRequestContext(None)
    (for
      _      <- userAuthorityFence(ownerExternalId)
      exists <- sql"""SELECT 1 FROM play.users WHERE id = $userId::uuid FOR UPDATE""".query[Int].option
      result <- exists.fold(false.pure[ConnectionIO]): _ =>
        for
          targets <- sql"""SELECT team, name
                            FROM (
                              SELECT team, name FROM play.bots
                              WHERE owner_external_id = $ownerExternalId
                              UNION
                              SELECT team, name FROM play.bot_webhook_setups
                              WHERE status = 'pending'
                                AND (actor_id = $ownerExternalId OR actor_id = $actorId)
                            ) affected
                            ORDER BY team, name""".query[(String, String)].to[List]
          _ <- targets.traverse_ { case (team, name) =>
            revokeDeletedUserFromBot(ownerExternalId, team, name, context)
          }
          deleted <- sql"""DELETE FROM play.users WHERE id = $userId::uuid""".update.run
        yield deleted == 1
    yield result)
      .transact(xa)
      .timeout(SaveTimeout)

object PgGameStore:

  /** The `game_results` fields derivable from a snapshot alone — everything except `finished_at`, which the INSERT
    * leaves to the column's own `DEFAULT now()` rather than threading a captured instant through.
    */
  final private case class FinishedGame(
      whiteExternalId: String,
      blackExternalId: String,
      result: Option[Int],
      termination: String,
      rated: Boolean,
      timeControl: String,
      serverSeed: String,
      ladder: Boolean,
      // The classification columns (#146). Kinds come from the principals' identity shape — a fact of the row. The
      // domain and policy version come from the snapshot and are `legacy`/0 for a snapshot written before they
      // existed: unknown is recorded as unknown. `ratingOutcome` starts `pending` for competitive or training work
      // the batch has not visited, and `casual` for one that will never be queued; the batch writes `applied`/`skipped`.
      whiteKind: String,
      blackKind: String,
      ratedRequested: Option[Boolean],
      ratingDomain: String,
      ratingPolicyVersion: Int,
      ratingOutcome: String,
      // One record per turn of a side (#343), counted here so the public listing never decodes an archive payload.
      turns: Int
  )

  /** `None` while the game is still active (or, for an ended snapshot, if `players` is unexpectedly missing a seat —
    * `save` logs that case separately, since it's a malformed row, not the normal "still active" path). Unlike
    * `PlaysiteIngest.payload`, this does NOT exclude aborted games from the table entirely: `game_results` is an
    * operational projection the scheduler/rating batch query, not the analytics corpus, so an aborted game is still a
    * real row (`termination = "aborted"`). It IS excluded from rating eligibility specifically — `result = None` and
    * `rated = false` regardless of what was decided at creation — since an aborted game has no sporting outcome and
    * must never hand `finishedRatedSince`'s caller a fabricated win/loss/draw.
    */
  private def finishedGameOf(snapshot: GameSnapshot): Option[FinishedGame] =
    snapshot.status match
      case GameStatus.Active                               => None
      case GameStatus.Ended(GameOver(result, termination)) =>
        val aborted = termination == Termination.Aborted
        (snapshot.players.get(Seat.White), snapshot.players.get(Seat.Black)).mapN { (white, black) =>
          val rated = !aborted && snapshot.rated.getOrElse(false)
          FinishedGame(
            whiteExternalId = white.externalId,
            blackExternalId = black.externalId,
            result = Option.unless(aborted)(PlaysiteIngest.resultOf(result)),
            termination = PlaysiteIngest.terminationOf(termination),
            rated = rated,
            timeControl = snapshot.timeControl.toString,
            serverSeed = snapshot.serverSeed,
            ladder = snapshot.ladder.getOrElse(false),
            whiteKind = ParticipantKind.of(white).wireName,
            blackKind = ParticipantKind.of(black).wireName,
            ratedRequested = snapshot.ratedRequested,
            // A technical abort has no sporting outcome, so it can move nothing: its domain is recorded as classified
            // (the classification is a creation-time fact) but its outcome is `casual`, like every other row that
            // never enters the queue.
            ratingDomain = snapshot.ratingDomain.map(_.wireName).getOrElse(PgGameStore.LegacyDomain),
            ratingPolicyVersion = snapshot.ratingPolicyVersion.getOrElse(0),
            // Training is deliberately not competitive-rated, but still awaits the asynchronous training worker.
            ratingOutcome =
              if !aborted && (rated || snapshot.ratingDomain.contains(RatingDomain.Training)) then
                RatingOutcome.Pending.wireName
              else RatingOutcome.Casual.wireName,
            turns = snapshot.turns.size
          )
        }

  /** A stored snapshot's archive entry, or `Left(reason)` naming WHY there isn't one (#199). The causes are not
    * equivalent to whoever is watching a backfill run: a non-classic or aborted game is an expected skip, whereas a
    * snapshot that will not decode or is missing a seat is a data problem worth looking at. Collapsing them into one
    * message — and swallowing circe's decode error — would leave an operator scanning tens of thousands of rows with no
    * way to tell the two apart, which is exactly why `loadActive` logs its own decode failures in full.
    */
  private[store] def archivableEntry(json: Json): Either[String, GameArchive.Entry] =
    json.as[GameSnapshot] match
      case Left(error)     => Left(s"snapshot does not decode — investigate ($error)")
      case Right(snapshot) =>
        GameArchive.entry(snapshot) match
          case Some(entry)                 => Right(entry)
          case None if !snapshot.isClassic =>
            Left("non-classic — expected, only classic games are archived")
          case None =>
            snapshot.status match
              case GameStatus.Ended(GameOver(_, Termination.Aborted)) =>
                Left("aborted — expected, aborted games outside the showcase are never archived")
              // The SQL filters on `status = 'ended'`, so an active snapshot here means the column and the JSON
              // disagree — impossible through `save`, hence worth surfacing rather than quietly counting.
              case GameStatus.Active   => Left("column says ended but the snapshot says active — investigate")
              case GameStatus.Ended(_) =>
                Left(s"ended but missing a player seat (${snapshot.players.keySet}) — investigate")

  /** The `bots` ladder projection, in one place: the column list appears in three statements (one read, two updates)
    * and the tuple shape must not drift between them.
    */
  private def toBotRating(row: (Boolean, Option[String])): BotRating =
    val (onLadder, owner) = row
    BotRating(onLadder, owner)

  /** The SQL of the finished-games listing (#343), assembled from named parts so the page and its count cannot drift
    * apart: both read the same rows through [[FinishedListing.where]].
    */
  private[store] object FinishedListing:

    /** `Principal.fromBotExternalId` in SQL: `bot:team:<team>:<name>`, both parts present, and nothing after them.
      * Prefix and `split_part` tests rather than a regular expression: a search evaluates this for every seat of the
      * window, and the pattern match was most of that request's cost.
      */
    private def isBot(column: String): String =
      s"(g.$column LIKE 'bot:team:%' AND split_part(g.$column, ':', 3) <> '' " +
        s"AND split_part(g.$column, ':', 4) <> '' AND split_part(g.$column, ':', 5) = '')"

    /** `Principal.fromUserExternalId` in SQL: `user:` followed by a uuid. It guards the `::uuid` cast in [[account]],
      * so a stored id of any other shape resolves to no account instead of failing the query.
      */
    private def isUser(column: String): String =
      s"(g.$column LIKE 'user:%' AND pg_input_is_valid(substr(g.$column, 6), 'uuid'))"

    /** A seat's public name: a bot's `<team> <name>`, an active account's current nickname, otherwise NULL — the same
      * three cases as `PublicPlayer.ofExternalId`, which is what the route renders the row with.
      */
    private def name(column: String, account: String): String =
      s"CASE WHEN ${isBot(column)} THEN split_part(g.$column, ':', 3) || ' ' || split_part(g.$column, ':', 4) " +
        s"ELSE $account.nickname END"

    private def account(alias: String, column: String): String =
      s"LEFT JOIN play.users $alias ON $alias.is_active AND $alias.id = " +
        s"CASE WHEN ${isUser(column)} THEN substr(g.$column, 6)::uuid END "

    val select: Fragment = Fragment.const(
      "SELECT g.game_id::text, g.white_external_id, g.black_external_id, wu.nickname, bu.nickname, g.result, " +
        "g.termination, g.time_control, g.turns, g.finished_at, " +
        "g.white_rating_before, g.white_rd_before, g.black_rating_before, g.black_rd_before"
    )

    val from: Fragment = Fragment.const("FROM play.game_results g")

    val accounts: Fragment =
      Fragment.const(account("wu", "white_external_id") + account("bu", "black_external_id"))

    /** The window and the rows it never shows. The window boundary is this one comparison against the database clock.
      * `termination <> 'aborted'` is spelled as the literal V16's partial index is declared with, so the planner can
      * match the two; a game without an outcome has nothing to list either.
      */
    private val window: Fragment = Fragment.const(
      s"WHERE g.finished_at >= now() - interval '${FinishedGamesStore.WindowDays} days' " +
        s"AND g.termination <> '$AbortedTermination' AND g.result IS NOT NULL"
    )

    /** Newest first, then the game id: a total order, served by V16's index. */
    val order: Fragment = Fragment.const("ORDER BY g.finished_at DESC, g.game_id DESC")

    def where(query: FinishedGamesStore.Query): Fragment =
      val bothBots = s"(${isBot("white_external_id")} AND ${isBot("black_external_id")})"
      val seats    = query.seats match
        case FinishedGamesStore.Seats.All       => Fragment.empty
        case FinishedGamesStore.Seats.WithHuman => Fragment.const(s"AND NOT $bothBots")
        case FinishedGamesStore.Seats.BotsOnly  => Fragment.const(s"AND $bothBots")
      // The stored column, never the function that generates it: see `StoreQueryShapeSuite`.
      val category = query.category.fold(Fragment.empty)(c => fr"AND g.category = ${c.wireName}")
      val outcome  = query.outcome.fold(Fragment.empty)(o => fr"AND g.result = ${o.stored}")
      val search   = query.search.fold(Fragment.empty) { text =>
        val pattern = s"%${escapeLike(text)}%"
        Fragment.const(s"AND (lower(${name("white_external_id", "wu")}) LIKE lower(") ++ fr"$pattern)" ++
          Fragment.const(s"OR lower(${name("black_external_id", "bu")}) LIKE lower(") ++ fr"$pattern))"
      }
      window ++ seats ++ category ++ outcome ++ search

    /** What the caller typed is data, not a pattern: `%`, `_` and the escape character itself match themselves. The
      * backslash is PostgreSQL's default `LIKE` escape, and the pattern is bound, never spliced.
      */
    private[store] def escapeLike(text: String): String =
      text.flatMap:
        case c @ ('\\' | '%' | '_') => s"\\$c"
        case c                      => c.toString

  /** `game_results.termination` of a technically aborted game — the value the listing's index predicate is written with
    * (V16).
    */
  private[store] val AbortedTermination: String = PlaysiteIngest.terminationOf(Termination.Aborted)

  /** [[FinishedListing.select]]'s columns, in order. */
  private[store] type FinishedListingTuple = (
      String,
      String,
      String,
      Option[String],
      Option[String],
      Option[Short],
      String,
      String,
      Option[Int],
      Instant,
      Option[Double],
      Option[Double],
      Option[Double],
      Option[Double]
  )

  /** `None` only for a row without an outcome, which [[FinishedListing]]'s own predicate already leaves out: the column
    * is nullable, so it is read as such rather than trusted.
    */
  private def finishedGameRow(row: FinishedListingTuple): Option[FinishedGameRow] =
    val (id, white, black, whiteNick, blackNick, result, termination, control, turns, finishedAt, wr, wrd, br, brd) =
      row
    result.map: outcome =>
      FinishedGameRow(
        GameId(id),
        white,
        black,
        whiteNick,
        blackNick,
        outcome.toInt,
        termination,
        control,
        turns,
        finishedAt,
        wr,
        wrd,
        br,
        brd
      )

  /** The `rating_domain` written for a row whose snapshot predates classification (#146): unknown, never inferred. */
  private val LegacyDomain: String = "legacy"

  /** The six `training_reference_*` columns (V11, #189) in select order. */
  private type ReferenceTuple =
    (Option[String], Option[String], Option[Int], Option[Double], Option[Double], Option[Double])

  /** A training row's captured reference as the columns V11 adds to `game_results` — all `NULL` when the row recorded
    * none. The one place the stored vocabulary is spelled, for both directions.
    */
  final private case class ReferenceColumns(
      source: Option[String],
      anchorSet: Option[String],
      anchorEpoch: Option[Int],
      rating: Option[Double],
      rd: Option[Double],
      vol: Option[Double]
  ):
    /** Decoded at the persistence boundary. The V11 CHECK constraints pin every combination below, so anything else is
      * a hand-edited row, and it fails loudly like `storedOrigin` rather than being applied against a guess.
      */
    def captured: CapturedTrainingReference = this match
      case ReferenceColumns(None, None, None, None, None, None) => CapturedTrainingReference.NotRecorded
      case ReferenceColumns(Some(ReferenceColumns.UnavailableSource), None, None, None, None, None) =>
        CapturedTrainingReference.Unavailable
      case ReferenceColumns(Some(ReferenceColumns.BotRatingSource), None, None, Some(rating), Some(rd), Some(vol)) =>
        CapturedTrainingReference.Recorded(
          TrainingReference(TrainingReferenceSource.BotRating, Glicko(rating, rd, vol))
        )
      case ReferenceColumns(
            Some(ReferenceColumns.AnchorSource),
            Some(version),
            Some(epoch),
            Some(rating),
            Some(rd),
            Some(vol)
          ) =>
        CapturedTrainingReference.Recorded(
          TrainingReference(TrainingReferenceSource.Anchor(version, epoch), Glicko(rating, rd, vol))
        )
      case other => throw new IllegalStateException(s"invalid stored training reference: $other")

  private object ReferenceColumns:
    val AnchorSource: String      = "anchor"
    val BotRatingSource: String   = "bot_rating"
    val UnavailableSource: String = "unavailable"

    private val NoReference: ReferenceColumns = ReferenceColumns(None, None, None, None, None, None)

    def fromTuple(columns: ReferenceTuple): ReferenceColumns =
      val (source, anchorSet, anchorEpoch, rating, rd, vol) = columns
      ReferenceColumns(source, anchorSet, anchorEpoch, rating, rd, vol)

    /** `None` is a row that is not a training row; `NotRecorded` never comes out of a capture, and would mean the same
      * columns anyway.
      */
    def of(capture: Option[CapturedTrainingReference]): ReferenceColumns = capture match
      case None | Some(CapturedTrainingReference.NotRecorded) => NoReference
      case Some(CapturedTrainingReference.Unavailable)        => NoReference.copy(source = Some(UnavailableSource))
      case Some(CapturedTrainingReference.Recorded(TrainingReference(source, glicko))) =>
        val measured = NoReference.copy(
          rating = Some(glicko.rating),
          rd = Some(glicko.deviation),
          vol = Some(glicko.volatility)
        )
        source match
          case TrainingReferenceSource.Anchor(version, epoch) =>
            measured.copy(source = Some(AnchorSource), anchorSet = Some(version), anchorEpoch = Some(epoch))
          case TrainingReferenceSource.BotRating => measured.copy(source = Some(BotRatingSource))

  private[store] type ResultTuple =
    (
        String,
        String,
        String,
        Option[Short],
        String,
        Boolean,
        String,
        String,
        Option[String],
        Boolean,
        Instant,
        String,
        String
    )

  private def toRow(t: ResultTuple): GameResultRow =
    val (
      gameId,
      white,
      black,
      result,
      termination,
      rated,
      timeControl,
      serverSeed,
      pairingId,
      ladder,
      finishedAt,
      origin,
      ratingDomain
    ) = t
    // `game_results.result` is a smallint, read as such so the checker holds every query to the schema's own types;
    // the domain row exposes the Int the rest of the server reasons in.
    // Named, not positional: thirteen arguments of which six are String and two Boolean, so a field reorder in
    // `GameResultRow` would bind the wrong values here and still compile.
    GameResultRow(
      gameId = GameId(gameId),
      whiteExternalId = white,
      blackExternalId = black,
      result = result.map(_.toInt),
      termination = termination,
      rated = rated,
      timeControl = timeControl,
      serverSeed = serverSeed,
      pairingId = pairingId,
      ladder = ladder,
      finishedAt = finishedAt,
      origin = storedOrigin(origin),
      ratingDomain = RatingDomain.fromWireName(ratingDomain)
    )

  /** Decode an `origin` column at the persistence boundary. The V5 CHECK constraints pin the column to
    * `GameOrigin.wireName`'s vocabulary, so a value that does not parse is a hand-edited or half-migrated row — failed
    * loudly, exactly like [[PgGameStore.webhookCapabilities]] does for its constrained array, rather than quietly read
    * as `Legacy` and given semantics the typed model never assigned it.
    */
  private def storedOrigin(value: String): GameOrigin =
    GameOrigin
      .fromWireName(value)
      .getOrElse(throw new IllegalStateException(s"invalid stored game origin: '$value'"))

  /** Bound on a per-event snapshot write: long enough for a slow LAN round trip, short enough that a stalled database
    * degrades the game to in-memory play instead of freezing its writer fiber.
    */
  private val SaveTimeout: FiniteDuration = 5.seconds

  /** Bound on the boot-time resume scan (one query for all live games). */
  private val BootTimeout: FiniteDuration = 30.seconds

  /** Queries exceeding this threshold log a WARN with execution duration and pool diagnostics (#120). */
  private val SlowStatementThreshold: FiniteDuration = 1.second

  /** Snapshot of Hikari pool utilization and connection acquisition latency (#120). */
  final case class PoolStats(
      active: Int,
      idle: Int,
      waiting: Int,
      total: Int,
      acquireTimeMs: Option[Long] = None
  ):
    override def toString: String =
      s"active=$active, idle=$idle, waiting=$waiting, total=$total" +
        acquireTimeMs.fold("")(ms => s", acquire=${ms}ms")

  private[store] def attributeDelay(stats: PgGameStore.PoolStats, timeout: Boolean): String =
    if stats.waiting > 0 then s"pool exhaustion (waiting=${stats.waiting})"
    else if stats.active >= stats.total && stats.total > 0 then s"pool saturated (active=${stats.active})"
    else if timeout then "slow statement, db contention or connectEC starvation"
    else "slow statement or db contention"

  /** SQLSTATE values the user-account writes branch on (#232). Named string constants rather than doobie's `sqlstate`
    * catalogue because the recovery runs at the `IO` level, after `transact` — a unique violation aborts the
    * transaction, so nothing useful can be handled inside `ConnectionIO` anyway.
    */
  private val UniqueViolation: String     = "23505"
  private val ForeignKeyViolation: String = "23503"

  /** How many nickname candidates `upsertOnLogin` burns through before giving up and surfacing the violation. Distinct
    * candidates make repeat collisions geometrically unlikely; a run of five means the generator itself is broken (or
    * an identity race is livelocking, which the retry-into-find path prevents), and THAT should fail loudly.
    */
  private val NicknameRetries: Int = 5

  /** The rename guard's two windows (#275), kept equal on purpose: the fastest a freed name can legitimately reach
    * someone else is exactly as long as its previous owner would have to wait to want it back anyway.
    */
  private val RenameCooldown: FiniteDuration = 90.days
  private val NicknameHold: FiniteDuration   = 90.days

  /** Bound on one backfill batch's query/insert (#199). Generous compared with `SaveTimeout`: this is an offline
    * maintenance run scanning a large table, and unlike a live snapshot write there is no game waiting on it — a
    * spurious timeout here would just make the operator re-run a batch.
    */
  private val BackfillTimeout: FiniteDuration = 60.seconds

  /** The keyset cursor's starting point — `uuid` has no `-infinity`, so the first batch compares against the lowest
    * possible value rather than special-casing the predicate away.
    */
  private val ZeroUuid: String = "00000000-0000-0000-0000-000000000000"

  /** Connection and pool settings, from the environment (#120). Persistence is opt-in: with `PLAY_DB_URL` unset the
    * server runs in-memory exactly as before (games do not survive a restart).
    *
    * `poolSize` configures maximum pool size in Hikari and sizes the dedicated `connectEC` pool to match, preventing
    * thread starvation where waiting tasks block all compute/connect threads.
    */
  final case class Config(url: String, user: String, password: String, poolSize: Int = 10)

  def parseConfig(env: Map[String, String]): Option[Config] =
    env.get("PLAY_DB_URL").filter(_.nonEmpty).map { url =>
      val poolSize = env.get("PLAY_DB_POOL_SIZE").flatMap(_.toIntOption).filter(_ > 0).getOrElse(10)
      Config(url, env.getOrElse("PLAY_DB_USER", "play"), env.getOrElse("PLAY_DB_PASSWORD", ""), poolSize)
    }

  def configFromEnv: Option[Config] = parseConfig(sys.env)

  /** Migrate (Flyway owns schema `play`, creating it if absent) and open a pooled transactor. Returns the concrete
    * type: the caller wires it as the registry's `GameStore` and the deliverer's `OutboxStore`.
    *
    * Sizing reasoning (#120): `connectEC` must match `maximumPoolSize`. If `connectEC` has fewer threads than the pool
    * (or fewer than concurrent tasks seeking connections), all `connectEC` threads block waiting for Hikari
    * connections, preventing subsequent queries from even queueing in Hikari. Additionally, `connectionTimeout` is
    * capped at 5 seconds (matching `SaveTimeout`) so acquisition stalls fail fast with telemetry rather than stalling
    * for Hikari's 30s default.
    *
    * `anchorSet` defaults to the one `RatingBatch.create` defaults to, so a training row is captured against the same
    * calibration the batch would otherwise have resolved it with (#189).
    */
  def resource(config: Config, anchorSet: AnchorSet = AnchorSet.Default): Resource[IO, PgGameStore] =
    for
      _             <- Resource.eval(migrate(config))
      epochRevision <- Resource.eval(IOLocal(Option.empty[Long]))
      connectEC     <- ExecutionContexts.fixedThreadPool[IO](config.poolSize)
      xa            <- HikariTransactor.newHikariTransactor[IO](
        driverClassName = "org.postgresql.Driver",
        url = config.url,
        user = config.user,
        pass = config.password,
        connectEC = connectEC
      )
      _ <- Resource.eval(xa.configure { ds =>
        IO.delay {
          ds.setPoolName("play-pool")
          ds.setMaximumPoolSize(config.poolSize)
          ds.setConnectionTimeout(5000)
        }
      })
    yield new PgGameStore(xa, anchorSet, epochRevision)

  /** Boot-time connect races are normal (compose may start the app before Postgres accepts connections; the
    * testcontainers port-forward on Rancher lags a moment), so the initial migration retries briefly before failing the
    * boot for real.
    */
  private def migrate(config: Config): IO[Unit] =
    def attempt(remaining: Int): IO[Unit] =
      IO.blocking {
        Flyway
          .configure()
          .dataSource(config.url, config.user, config.password)
          .schemas("play") // migrations and their history live in schema `play`
          .createSchemas(true)
          .load()
          .migrate()
        ()
      }.handleErrorWith { error =>
        if remaining <= 1 then IO.raiseError(error)
        else
          Console[IO].errorln(s"[play][store] database not ready (${error.getClass.getSimpleName}), retrying…") *>
            IO.sleep(1.second) *> attempt(remaining - 1)
      }
    attempt(10)
