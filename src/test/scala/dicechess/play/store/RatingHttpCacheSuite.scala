package dicechess.play.store

import cats.data.Kleisli
import cats.effect.{IO, Ref, Resource}
import cats.syntax.all.*
import com.comcast.ip4s.*
import com.dimafeng.testcontainers.PostgreSQLContainer
import com.dimafeng.testcontainers.munit.TestContainerForAll
import dicechess.play.core.*
import dicechess.play.game.GameRoom
import dicechess.play.rating.{Anchor, AnchorSet, RatingBatch}
import dicechess.play.rating.migration.RatingEpochPlan
import dicechess.play.rating.migration.RatingEpochPlan.{ApprovedReset, Config}
import dicechess.play.server.{GameRegistry, LeaderboardRoutes, RatingRoutes}
import doobie.implicits.*
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.http4s.{HttpApp, Method, Request, Status, Uri}
import org.http4s.client.Client
import org.http4s.ember.client.EmberClientBuilder
import org.http4s.ember.server.EmberServerBuilder
import org.http4s.headers.`Cache-Control`
import org.http4s.implicits.*
import org.testcontainers.Testcontainers
import org.testcontainers.containers.GenericContainer
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.DockerImageName
import org.typelevel.ci.*

import java.nio.charset.StandardCharsets
import java.time.Instant
import scala.concurrent.duration.*

/** Real HTTP caching over the real routes, worker, epoch executor and migrated PostgreSQL. */
class RatingHttpCacheSuite extends munit.CatsEffectSuite with TestContainerForAll:
  override val munitIOTimeout: FiniteDuration        = 3.minutes
  override val containerDef: PostgreSQLContainer.Def =
    PostgreSQLContainer.Def(DockerImageName.parse("postgres:18-alpine"))

  private class Cache
      extends GenericContainer[Cache](
        DockerImageName.parse("varnish@sha256:f97e894d90bccc585e5847e766696b7785c98046c29f76007f06d2e2c3228a4e")
      )

  private case class Reply(status: Status, policy: Option[String], hit: Boolean, body: Json)

  private def cache(app: HttpApp[IO], unavailable: Ref[IO, Boolean]): Resource[IO, Uri] =
    val guarded: HttpApp[IO] = Kleisli { request =>
      unavailable.get.flatMap { down =>
        if down then IO.raiseError(new RuntimeException("Injected origin failure")) else app.run(request)
      }
    }
    for
      server <- EmberServerBuilder.default[IO].withHost(ipv4"0.0.0.0").withPort(port"0").withHttpApp(guarded).build
      _      <- Resource.eval(IO.blocking(Testcontainers.exposeHostPorts(server.address.getPort)))
      proxy  <- Resource.make(IO.blocking {
        val vcl = s"""vcl 4.1;
          |backend default { .host = "host.testcontainers.internal"; .port = "${server.address.getPort}"; }
          |sub vcl_deliver {
          |  if (obj.hits > 0 && !obj.uncacheable) { set resp.http.X-Test-Cache = "HIT"; }
          |  else { set resp.http.X-Test-Cache = "MISS-OR-PASS"; }
          |}
          |""".stripMargin
        val container = new Cache()
          .withExposedPorts(Integer.valueOf(8080))
          .withAccessToHost(true)
          .withCopyToContainer(Transferable.of(vcl.getBytes(StandardCharsets.UTF_8)), "/etc/varnish/default.vcl")
          .withCommand("-F", "-a", ":8080", "-f", "/etc/varnish/default.vcl", "-s", "malloc,32m")
        container.start()
        container
      })(container => IO.blocking(container.stop()))
    yield Uri.unsafeFromString(s"http://${proxy.getHost}:${proxy.getMappedPort(8080)}")

  private def read(client: Client[IO], base: Uri, path: String): IO[Reply] =
    client.run(Request[IO](Method.GET, base.resolve(Uri.unsafeFromString(path)))).use { response =>
      response.bodyText.compile.string.flatMap { text =>
        val body = if text.isEmpty then Right(Json.Null) else parse(text)
        IO.fromEither(body)
          .map(json =>
            Reply(
              response.status,
              response.headers.get[`Cache-Control`].map(_.value),
              response.headers.get(ci"X-Test-Cache").exists(_.head.value == "HIT"),
              json
            )
          )
      }
    }

  private def fresh(client: Client[IO], base: Uri, path: String): IO[Json] =
    read(client, base, path).map { response =>
      assertEquals(response.status, Status.Ok, path)
      assertEquals(response.policy, Some("no-store"), path)
      response.body
    }

  private def start(registry: GameRegistry, white: Principal, black: Principal): IO[(GameId, GameRoom)] =
    registry
      .create(white, black, TimeControl.Fischer(60, 1), requestedRated = true)
      .flatMap(value => IO.fromEither(value.left.map(RuntimeException(_))))

  private def finish(db: PgGameStore, id: GameId, room: GameRoom): IO[Unit] =
    room.resign(Seat.Black) *> room.result.timeout(10.seconds) *>
      db.ratingChangeFor(id).iterateUntil(_.isDefined).timeout(10.seconds).void

  test("shared cache follows publication, game processing and guarded epoch changes without stale success or 404"):
    withContainers { pg =>
      val anchors = AnchorSet("cache-fixture", 1, "blitz", List(Anchor("fixture/reference", 0.0)))
      PgGameStore.resource(PgGameStore.Config(pg.jdbcUrl, pg.username, pg.password), anchors).use { db =>
        val app  = (RatingRoutes(db) <+> LeaderboardRoutes(db, db, db, db, Some(db))).orNotFound
        val http = for
          unavailable <- Resource.eval(Ref.of[IO, Boolean](false))
          base        <- cache(app, unavailable)
          client      <- EmberClientBuilder.default[IO].build
        yield (base, client, unavailable)
        http.use { (base, client, unavailable) =>
          val cutoff     = Instant.parse("2026-01-01T00:00:00Z")
          val oldPath    = s"/leaderboard/snapshots/blitz/1/$cutoff"
          val oldLeaders = List(
            LeaderboardRoutes
              .botRow(LeaderboardEntry("fixture", "cache-first", 1500.0, 60.0, true, ResultTally(3, 1, 2)), Some(1))
              .copy(rank = 1)
          )
          val newLeaders = List(
            LeaderboardRoutes
              .botRow(LeaderboardEntry("fixture", "cache-second", 1600.0, 50.0, true, ResultTally(5, 0, 1)), Some(1))
              .copy(rank = 1)
          )
          for
            alice    <- db.upsertOnLogin("fixture", "cache-alice", None, IO.pure("CacheAlice"))
            bob      <- db.upsertOnLogin("fixture", "cache-bob", None, IO.pure("CacheBob"))
            carol    <- db.upsertOnLogin("fixture", "cache-carol", None, IO.pure("CacheCarol"))
            registry <- GameRegistry.create(
              store = db,
              tuning = GameRoom.RoomTuning(seedGrace = 10.millis),
              ratingPolicy = RatingPolicy.Matrix
            )
            batch      <- RatingBatch.create(db, db, db, db, RatingBatch.Config.Default, RatingPolicy.Matrix, anchors)
            _          <- db.saveBotStrengthSnapshot(RatingCategory.Blitz, 1, anchors.version, cutoff, oldLeaders)
            old        <- fresh(client, base, oldPath)
            _          <- fresh(client, base, "/leaderboard/snapshots/blitz/latest")
            beforeList <- fresh(client, base, "/leaderboard/snapshots?category=blitz")
            _ <- db.saveBotStrengthSnapshot(RatingCategory.Blitz, 1, anchors.version, cutoff.plusSeconds(1), newLeaders)
            latest    <- fresh(client, base, "/leaderboard/snapshots/blitz/latest")
            oldAfter  <- fresh(client, base, oldPath)
            afterList <- fresh(client, base, "/leaderboard/snapshots?category=blitz")
            _         <- IO {
              assertNotEquals(beforeList, afterList)
              assertEquals(latest.hcursor.get[String]("cutoff"), Right(cutoff.plusSeconds(1).toString))
              assertEquals(old.hcursor.get[Json]("leaders"), Right(oldLeaders.asJson))
              assertEquals(latest.hcursor.get[Json]("leaders"), Right(newLeaders.asJson))
              assertEquals(old.hcursor.get[Boolean]("isCurrent"), Right(true))
              assertEquals(oldAfter.hcursor.get[Boolean]("isCurrent"), Right(false))
              List("leaders", "cutoff", "computedAt").foreach(field =>
                assertEquals(oldAfter.hcursor.downField(field).focus, old.hcursor.downField(field).focus)
              )
            }
            beforeProfile <- fresh(client, base, "/players/by-nickname/CacheAlice")
            created       <- start(registry, Principal.User(alice.id), Principal.User(bob.id))
            (id, room) = created
            absent <- read(client, base, s"/games/${id.value}/rating")
            _      <- IO { assertEquals(absent.status, Status.NotFound); assertEquals(absent.policy, Some("no-store")) }
            _      <- finish(db, id, room)
            pending <- read(client, base, s"/games/${id.value}/rating")
            _       <- IO {
              assertEquals(pending.status, Status.Ok); assertEquals(pending.policy, Some("no-store"))
              assertEquals(pending.body.hcursor.get[Boolean]("applied"), Right(false))
            }
            _       <- batch.tick
            applied <- read(client, base, s"/games/${id.value}/rating")
            hit     <- read(client, base, s"/games/${id.value}/rating")
            stored  <- db.ratingChangeFor(id).map(_.get)
            profile <- fresh(client, base, "/players/by-nickname/CacheAlice")
            _       <- IO {
              assertEquals(applied.policy, Some("public, max-age=31536000"))
              assert(hit.hit, "the immutable control must be a genuine shared-cache HIT")
              assertEquals(hit.body, applied.body)
              assertEquals(applied.body.hcursor.downField("white").get[Double]("after"), Right(stored.white.get.after))
              assertEquals(applied.body.hcursor.downField("black").get[Double]("after"), Right(stored.black.get.after))
              assertNotEquals(profile, beforeProfile)
              val bullet = profile.hcursor
                .get[List[Json]]("ratings")
                .toOption
                .get
                .find(_.hcursor.get[String]("category") == Right("bullet"))
                .get
              assertEquals(bullet.hcursor.get[Double]("rating"), Right(stored.white.get.after))
            }
            skippedGame <- start(registry, Principal.User(carol.id), Principal.User(bob.id))
            (skippedId, skippedRoom) = skippedGame
            skippedAbsent <- read(client, base, s"/games/${skippedId.value}/rating")
            _             <- IO(assertEquals(skippedAbsent.status, Status.NotFound))
            _             <- finish(db, skippedId, skippedRoom)
            _             <- db.deleteUser(carol.id)
            _             <- batch.tick
            skipped       <- read(client, base, s"/games/${skippedId.value}/rating")
            skippedHit    <- read(client, base, s"/games/${skippedId.value}/rating")
            _             <- IO {
              assertEquals(skipped.status, Status.Ok)
              assertEquals(skipped.body.hcursor.get[String]("outcome"), Right("skipped"))
              assertEquals(skipped.policy, Some("public, max-age=31536000"))
              assert(skippedHit.hit)
              assertEquals(skippedHit.body, skipped.body)
            }
            historyBefore <- sql"SELECT to_jsonb(g)::text FROM play.game_results g ORDER BY game_id"
              .query[String]
              .to[List]
              .transact(db.xa)
            boardBefore <- fresh(client, base, "/leaderboard?category=blitz")
            preservedPath = s"/leaderboard/snapshots/blitz/1/${cutoff.plusSeconds(1)}"
            preserved <- fresh(client, base, preservedPath)
            _         <- IO(assertEquals(preserved.hcursor.get[Json]("leaders"), Right(newLeaders.asJson)))
            tool = PgRatingEpochMigration.fromStore(db)
            initial <- tool.probe
            paused  <- tool.setPaused(initial.revision, true)
            config = Config(
              "a" * 64,
              2,
              anchors.version,
              Instant.parse("2100-01-01T00:00:00Z"),
              approvedReset = Some(ApprovedReset("Isolated cache regression reset", "synthetic-owner", "b" * 64)),
              databaseSourceSha256 = Some(paused.sourceSha256)
            )
            plan <- IO.fromEither(
              RatingEpochPlan.build(config, Iterator.empty).left.map(error => RuntimeException(error.toString))
            )
            staged         <- tool.stage(plan, paused.revision, paused.sourceSha256)
            _              <- tool.activate(staged.runId, paused.revision, staged.planSha256)
            active         <- tool.probe
            _              <- tool.setPaused(active.revision, false)
            boardAfter     <- fresh(client, base, "/leaderboard?category=blitz")
            latestEpoch    <- fresh(client, base, "/leaderboard/snapshots/blitz/latest")
            preservedAfter <- fresh(client, base, preservedPath)
            historyAfter   <- sql"SELECT to_jsonb(g)::text FROM play.game_results g ORDER BY game_id"
              .query[String]
              .to[List]
              .transact(db.xa)
            _ <- IO {
              assertEquals(boardBefore.hcursor.get[Int]("epoch"), Right(1))
              assertEquals(boardAfter.hcursor.get[Int]("epoch"), Right(2))
              assertEquals(latestEpoch.hcursor.get[Int]("epoch"), Right(2))
              assertEquals(preservedAfter, preserved, "historical isCurrent remains scoped to its own epoch")
              assertEquals(historyAfter, historyBefore, "cutover preserves complete original game facts")
            }
            _       <- unavailable.set(true)
            failure <- client.status(Request[IO](Method.GET, base.resolve(uri"/leaderboard?category=blitz")))
            _       <- IO(
              assertEquals(failure, Status.InternalServerError, "a warm mutable read must not mask origin failure")
            )
            _         <- unavailable.set(false)
            recovered <- fresh(client, base, "/leaderboard?category=blitz")
            _         <- IO(assertEquals(recovered.hcursor.get[Int]("epoch"), Right(2)))
          yield ()
        }
      }
    }
