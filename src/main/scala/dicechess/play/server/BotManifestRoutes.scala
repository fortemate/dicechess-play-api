package dicechess.play.server

import cats.effect.IO
import cats.syntax.all.*
import dicechess.play.core.{BotManifest, GameRules, Principal}
import dicechess.play.store.{BotManifestState, BotManifestWrite, BotStore}
import io.circe.Json
import io.circe.parser.parse
import io.circe.syntax.*
import org.http4s.{Header, HttpRoutes, MediaType, Request, Response, Status}
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.dsl.io.*
import org.typelevel.ci.*

import java.nio.charset.StandardCharsets.UTF_8

/** Transport-independent, private publication of a registered bot's declaration. */
object BotManifestRoutes:
  private val StrongTag                    = """\"([A-Za-z0-9_-]+)\"""".r
  private val MaxBytes                     = 4096
  private val RegisteredBotRequiredMessage = "only a registered bot has a manifest"

  def apply(auth: BotAuth, store: BotStore): HttpRoutes[IO] = HttpRoutes.of[IO]:
    case req @ GET -> Root / "bot" / "manifest" =>
      withRegisteredBot(auth, req): bot =>
        store
          .botManifest(bot)
          .flatMap:
            case Some(state) => respond(Status.Ok, state)
            case None        => Forbidden(RegisteredBotRequiredMessage)

    case req @ PUT -> Root / "bot" / "manifest" =>
      withRegisteredBot(auth, req): bot =>
        req.headers.get(ci"If-Match").map(_.toList.map(_.value)) match
          case None => IO.pure(Response[IO](Status.PreconditionRequired).withEntity("If-Match is required"))
          case Some(List(StrongTag(revision))) => publish(req, store, bot, revision)
          case _                               => BadRequest("If-Match must contain one strong manifest ETag")

  private def withRegisteredBot(auth: BotAuth, req: Request[IO])(
      action: Principal.Bot => IO[Response[IO]]
  ): IO[Response[IO]] =
    BotRoutes
      .bearer(req)
      .traverse(auth.authenticateRegistered)
      .map(_.flatten)
      .flatMap:
        case Some(bot) => action(bot)
        case None      => BotRoutes.withBot(auth, req)(_ => Forbidden(RegisteredBotRequiredMessage))
      .map(_.putHeaders(Header.Raw(ci"Cache-Control", "no-store")))

  private def publish(
      req: Request[IO],
      store: BotStore,
      bot: Principal.Bot,
      revision: String
  ): IO[Response[IO]] =
    if !req.contentType.exists(_.mediaType == MediaType.application.json) then
      UnsupportedMediaType("a manifest must use application/json")
    else
      req.body
        .take(MaxBytes.toLong + 1)
        .compile
        .toVector
        .flatMap: bytes =>
          if bytes.size > MaxBytes then IO.pure(Response[IO](Status.PayloadTooLarge))
          else
            parse(new String(bytes.toArray, UTF_8)) match
              case Left(_)     => BadRequest("invalid manifest JSON")
              case Right(json) =>
                json.as[BotManifest] match
                  case Left(error) => UnprocessableContent(error.message)
                  case Right(manifest) if manifest.supportedRulesets.exists(_.exists(r => !GameRules.supports(r))) =>
                    UnprocessableContent("unsupported ruleset")
                  case Right(manifest) =>
                    store
                      .replaceBotManifest(bot, revision, manifest)
                      .flatMap:
                        case BotManifestWrite.Accepted(state) => respond(Status.Ok, state)
                        case BotManifestWrite.Stale(state)    => respond(Status.PreconditionFailed, state)
                        case BotManifestWrite.NotRegistered   => Forbidden(RegisteredBotRequiredMessage)

  private def respond(status: Status, state: BotManifestState): IO[Response[IO]] =
    IO.pure(
      Response[IO](status)
        .withEntity(Json.obj("manifest" -> state.manifest.asJson))
        .putHeaders(Header.Raw(ci"ETag", s"\"${state.revision}\""))
    )
