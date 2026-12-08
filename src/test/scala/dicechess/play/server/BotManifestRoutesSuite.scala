package dicechess.play.server

import cats.effect.IO
import dicechess.play.core.{BotManifest, GameRuleset}
import dicechess.play.store.BotStore
import io.circe.Json
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import org.http4s.{AuthScheme, Credentials, Header, HttpApp, Method, Request, Response, Status}
import org.typelevel.ci.*

class BotManifestRoutesSuite extends munit.CatsEffectSuite:
  private val chess960 = GameRuleset("dice-chess-960", 1)
  private val pilot    = BotManifest(1, Some(List(GameRuleset.Classical, chess960)))

  private def app: IO[(BotAuth, HttpApp[IO])] =
    for
      bots <- BotStore.inMemory
      auth <- BotAuth.fromSpec("house|greedy|static-greedy", bots)
    yield (auth, BotManifestRoutes(auth, bots).orNotFound)

  private def register(auth: BotAuth, name: String): IO[String] =
    auth.register("example", name).map(_.fold(error => fail(error.toString), _._1))

  private def authenticated(method: Method, token: String): Request[IO] =
    Request[IO](method, uri"/bot/manifest").putHeaders(Authorization(Credentials.Token(AuthScheme.Bearer, token)))

  private def tag(response: Response[IO]): String = response.headers.get(ci"ETag").get.head.value

  private def publish(service: HttpApp[IO], token: String, etag: String, manifest: BotManifest): IO[Response[IO]] =
    service.run(authenticated(Method.PUT, token).putHeaders(Header.Raw(ci"If-Match", etag)).withEntity(manifest.asJson))

  test("a registered bot publishes, reads back and replaces only its own manifest"):
    app.flatMap { (auth, service) =>
      for
        token     <- register(auth, "pilot")
        other     <- register(auth, "other")
        empty     <- service.run(authenticated(Method.GET, token))
        emptyBody <- empty.as[Json]
        created   <- publish(service, token, tag(empty), pilot)
        read      <- service.run(authenticated(Method.GET, token))
        body      <- read.as[Json]
        same      <- publish(
          service,
          token,
          tag(created),
          pilot.copy(supportedRulesets = pilot.supportedRulesets.map(_.reverse))
        )
        stale       <- publish(service, token, tag(empty), BotManifest(1, Some(Nil)))
        staleBody   <- stale.as[Json]
        invalid     <- publish(service, token, tag(created), BotManifest(1, Some(List(chess960.copy(revision = 2)))))
        invalidType <- service.run(
          authenticated(Method.PUT, token)
            .putHeaders(Header.Raw(ci"If-Match", tag(created)))
            .withEntity(Json.obj("schemaVersion" -> "1".asJson))
        )
        unchanged <- service.run(authenticated(Method.GET, token))
        otherBody <- service.run(authenticated(Method.GET, other)).flatMap(_.as[Json])
      yield
        assertEquals(emptyBody, Json.obj("manifest" -> Json.Null))
        assertEquals(created.status, Status.Ok)
        assertEquals(read.headers.get(ci"Cache-Control").map(_.head.value), Some("no-store"))
        assertEquals(body, Json.obj("manifest" -> pilot.asJson))
        assertEquals(tag(read), tag(created))
        assertEquals(tag(same), tag(created))
        assertEquals(stale.status, Status.PreconditionFailed)
        assertEquals(staleBody, body)
        assertEquals(tag(stale), tag(created))
        assertEquals(invalid.status.code, 422)
        assertEquals(invalidType.status.code, 422)
        assertEquals(tag(unchanged), tag(created))
        assertEquals(otherBody, emptyBody)
    }

  test("publishing requires a registered credential and one strong If-Match header"):
    app.flatMap { (auth, service) =>
      for
        token          <- register(auth, "pilot")
        (anonymous, _) <- auth.mintAnon(None)
        noToken        <- service.run(Request[IO](Method.GET, uri"/bot/manifest"))
        static         <- service.run(authenticated(Method.GET, "static-greedy"))
        anon           <- service.run(authenticated(Method.GET, anonymous))
        missing        <- service.run(authenticated(Method.PUT, token).withEntity(pilot.asJson))
        weak           <- publish(service, token, """W/"manifest-empty"""", pilot)
      yield
        assertEquals(noToken.status, Status.Unauthorized)
        assertEquals(static.status, Status.Forbidden)
        assertEquals(anon.status, Status.Forbidden)
        assertEquals(missing.status, Status.PreconditionRequired)
        assertEquals(weak.status, Status.BadRequest)
    }
