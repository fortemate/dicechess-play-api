package dicechess.play.server

import cats.effect.IO
import cats.effect.std.Console
import cats.syntax.all.*
import dicechess.play.core.*
import dicechess.play.core.LaboratoryProtocol as Lab
import dicechess.play.game.GameRoom
import dicechess.play.store.FinishedGamesStore
import dicechess.play.wire.Codecs.given
import fs2.{Pipe, Stream}
import io.circe.{Codec, Decoder, DecodingFailure, Encoder}
import io.circe.generic.semiauto.deriveCodec
import dicechess.play.wire.LaboratoryCodecs.given
import io.circe.parser.decode
import io.circe.syntax.*
import org.http4s.circe.CirceEntityCodec.given
import org.http4s.dsl.io.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.http4s.websocket.WebSocketFrame
import org.http4s.{HttpRoutes, Request, Response}
import scodec.bits.ByteVector

import scala.concurrent.duration.*

/** `POST /games` (friend-by-link). `white`/`black` are the anonymous fallback (#235): a signed-in caller is seated from
  * the session on BOTH sides (the creator holds both join tokens and hands one to a friend — token possession, not the
  * label, is what grants the seat) and the fields are ignored; without a session both are required.
  */
final case class CreateGame(
    white: Option[String] = None,
    black: Option[String] = None,
    timeControl: Option[TimeControl] = None,
    variant: Option[Lab.VariantIdentity] = None,
    labProtocolVersion: Option[Int] = None,
    rated: Option[Boolean] = None,
    // Asks for the waiting phase of a game by link (#334): no roll and no clock until both seats have connected. The
    // response's `startup` says whether the server granted it; a server that does not grant it starts as before.
    awaitJoins: Option[Boolean] = None,
    variantId: Option[String] = None
)
object CreateGame:
  private val codec: Codec[CreateGame] = deriveCodec
  given Codec[CreateGame]              = Codec.from(
    Decoder.instance(c =>
      if List("variant", "labProtocolVersion", "variantId").exists(key => c.downField(key).focus.exists(_.isNull)) then
        Left(DecodingFailure("explicit mode fields cannot be null", c.history))
      else codec(c)
    ),
    Encoder.instance(value =>
      codec(value).mapObject { fields =>
        val withVariant  = if value.variant.isEmpty then fields.remove("variant") else fields
        val withProtocol =
          if value.labProtocolVersion.isEmpty then withVariant.remove("labProtocolVersion") else withVariant
        val withRated      = if value.rated.isEmpty then withProtocol.remove("rated") else withProtocol
        val withAwaitJoins = if value.awaitJoins.isEmpty then withRated.remove("awaitJoins") else withRated
        if value.variantId.isEmpty then withAwaitJoins.remove("variantId") else withAwaitJoins
      }
    )
  )
final case class SeatToken(seat: Seat, token: String) derives Codec.AsObject

/** The created game plus a per-seat join token: the creator distributes each token to the player who should hold that
  * seat, and the WebSocket upgrade authorizes the seat from the token (never a trusted `?seat=` param).
  */
final case class CreatedGame(
    gameId: String,
    commit: String,
    tokens: List[SeatToken],
    variant: Option[Lab.VariantIdentity] = None,
    labProtocolVersion: Option[Int] = None,
    provenance: Option[Lab.Provenance] = None,
    // Present only when the game waits for both seats (#334). Its absence tells a client that asked for `awaitJoins`
    // that this server started the game at once.
    startup: Option[PublicStartup] = None,
    gameRules: Option[GameRules] = None
)
object CreatedGame:
  private val codec: Codec[CreatedGame] = deriveCodec
  given Codec[CreatedGame]              = Codec.from(
    codec,
    Encoder.instance(value =>
      codec(value).mapObject { obj =>
        val classic =
          if value.variant.isEmpty then obj.remove("variant").remove("labProtocolVersion").remove("provenance") else obj
        val withStartup = if value.startup.isEmpty then classic.remove("startup") else classic
        if value.gameRules.isEmpty then withStartup.remove("gameRules") else withStartup
      }
    )
  )

/** One live game in the public listing — who plays, how far along it is, and the position itself (`dfen`, so a lobby
  * can render live mini-boards without a per-game round trip). The legal-move tree is deliberately not carried here.
  */
final case class LiveGame(
    gameId: String,
    players: Option[Players],
    timeControl: TimeControl,
    activeSeat: Seat,
    dicePending: Boolean,
    clocks: Option[Clocks],
    version: Long,
    dfen: String
) derives Codec.AsObject

/** The public games listing: one page of live games plus `total`, the number of games the request's filters keep (every
  * live game when it names none). See [[LiveGamesListing]] for the order, the filters and the paging.
  */
final case class LiveGames(games: List[LiveGame], total: Int) derives Codec.AsObject

object PlayRoutes:

  /** WebSocket heartbeat interval — comfortably under Ember's 60s read-idle timeout so the client's pong keeps the
    * connection alive between game events.
    */
  val DefaultKeepAlive: FiniteDuration = 25.seconds

  private object TokenParam extends OptionalQueryParamDecoderMatcher[String]("token")
  private object ModeParam  extends OptionalQueryParamDecoderMatcher[String]("mode")

  /** The anonymous fallback for identifying whoever redeems a join token (#285): a browser with no account session has
    * only its stable per-visit guest uuid, and the WebSocket handshake carries no body to put it in. Validated as a
    * guest principal exactly like the equivalent body fields, so a malformed value is ignored rather than trusted.
    */
  private object GuestParam extends OptionalQueryParamDecoderMatcher[String]("guest")

  def apply(
      registry: PlayRegistry,
      wsb: WebSocketBuilder2[IO],
      session: Option[AuthSession] = None,
      keepAlive: FiniteDuration = DefaultKeepAlive,
      finished: FinishedGamesStore = FinishedGamesStore.empty
  ): HttpRoutes[IO] =
    HttpRoutes.of[IO]:
      case req @ POST -> Root / "games" =>
        createGame(registry, session, req)

      // Public like the per-game snapshot: everything here is already public information. Feeds the Watch page, the
      // Arena overview and its list of all live games, and the live-games counter. Without parameters: sorted by
      // version (most action first) and capped at one page, with `total` carrying the real count. The parameters
      // (#332) order by rating, filter, search and page; see LiveGamesListing.
      case req @ GET -> Root / "games" =>
        LiveGamesListing.parse(req.uri.query.params) match
          case Left(error)  => BadRequest(error)
          case Right(query) =>
            registry.list
              .flatMap(_.traverse { (id, room) =>
                room.snapshot.map { s =>
                  // A game still waiting for both seats (#334) is not being played: no moves to watch, so it stays
                  // off the Arena list, the live counter and the featured game, whichever kind of gate holds it.
                  val waiting = s.startup.exists(_.phase == PublicRematchStartupPhase.AwaitingJoins)
                  Option.when(s.status == GameStatus.Active && !waiting):
                    LiveGame(
                      id.value,
                      s.players,
                      s.timeControl,
                      s.activeSeat,
                      s.dicePending,
                      s.clocks,
                      s.version,
                      s.dfen
                    )
                }
              })
              .flatMap(entries => Ok(LiveGamesListing.page(entries.flatten, query)))

      // Recently finished games (#343): public for the reason the live listing is, and the same parameters. It MUST
      // stay above `GET /games/{id}`, which would otherwise take `finished` for a game id and answer 404. Without a
      // database `finished` is the empty store, so the route answers an empty page rather than being absent.
      case req @ GET -> Root / "games" / "finished" =>
        FinishedGamesListing.parse(req.uri.query.params) match
          case Left(error)  => BadRequest(error)
          case Right(query) => finished.finishedGamesPage(query).flatMap(found => Ok(FinishedGamesListing.page(found)))

      case GET -> Root / "games" / id =>
        registry
          .get(GameId(id))
          .flatMap:
            case None       => NotFound()
            case Some(room) => room.snapshot.flatMap(Ok(_))

      // Public like the state snapshot above — legal moves are a pure function of the already-public DFEN. Always the
      // full tree: the single source for clients. Deprecated inline copies are null at the default configuration.
      case GET -> Root / "games" / id / "moves" =>
        registry
          .get(GameId(id))
          .flatMap:
            case None       => NotFound()
            case Some(room) => room.legalMoves.flatMap(Ok(_))

      // The seat is resolved from a verified join token. A tokenless connection falls back to the session (#235):
      // a signed-in player occupying EXACTLY one seat reconnects to it — the fix for "lost the ?seat= URL, demoted
      // to spectator forever". Ambiguity (friend-by-link seats the creator on both sides until the link is used)
      // means the session cannot name a seat, so the token stays required there. Anything else spectates, as before.
      case req @ GET -> Root / "games" / id / "ws" :? TokenParam(token) +& GuestParam(guest) +& ModeParam(mode) =>
        registry
          .get(GameId(id))
          .flatMap:
            case None       => NotFound()
            case Some(room) =>
              openSocket(registry, wsb, session, keepAlive, req, room, SocketJoin(GameId(id), token, guest, mode))

  private case class SocketJoin(id: GameId, token: Option[String], guest: Option[String], mode: Option[String])

  private def openSocket(
      registry: PlayRegistry,
      wsb: WebSocketBuilder2[IO],
      session: Option[AuthSession],
      keepAlive: FiniteDuration,
      req: Request[IO],
      room: GameRoom,
      join: SocketJoin
  ): IO[Response[IO]] =
    cats.effect.std.Queue.unbounded[IO, WebSocketFrame].flatMap { privateQueue =>
      // The seat-private channel, alongside the room's broadcast: it carries the standing draw-offer status,
      // which belongs to one seat and must never reach the other or a spectator. Seeding it with the seat's
      // current status BEFORE the socket opens is what makes the channel's order meaningful — the greeting
      // can never be overtaken by the answer to a command sent the instant the socket came up, so the last
      // `DrawOfferArmed` a client received is always its true state.
      def open(seat: Seat): IO[Response[IO]] =
        room
          .drawOfferArmedStatus(seat)
          .flatMap(status => privateQueue.offer(armedFrame(status)))
          .whenA(seat.side.isDefined) *>
          wsb.build(
            clientFrames(room, keepAlive, Stream.fromQueueUnterminated(privateQueue)),
            fromClient(room, seat, Some(privateQueue))
          )

      if join.mode.contains("spectator") then open(Seat.Spectator)
      else
        join.token match
          case Some(t) =>
            room.seatFor(t) match
              case None       => Forbidden()
              case Some(seat) =>
                // #285: redeeming a join token is the only moment the second player of a friend-by-link game is
                // ever identifiable, so bind the seat to them before the socket opens. `claimSeat` is a no-op for
                // every game that already has two distinct players, so this costs one seating read otherwise.
                // The session wins over `guest` (the #235 idiom); a game whose seats already differ ignores both.
                claimSeatQuietly(registry, session, req, join.id, seat, join.guest) *> open(seat)
          case None =>
            sessionSeat(room, session, req).flatMap(open)
    }

  private def sessionSeat(room: GameRoom, session: Option[AuthSession], req: Request[IO]): IO[Seat] =
    AuthSession.principalFor(session, req).flatMap {
      case None       => IO.pure(Seat.Spectator)
      case Some(user) =>
        room.seating.map { seats =>
          val owned = seats.collect { case (seat, p) if p == user => seat }.toList
          owned match
            case only :: Nil => only
            case _           => Seat.Spectator
        }
    }

  private def createGame(
      registry: PlayRegistry,
      session: Option[AuthSession],
      req: Request[IO]
  ): IO[Response[IO]] =
    // attemptAs (not as): a malformed body is the client's fault, so answer 400, not 500.
    req
      .attemptAs[CreateGame]
      .value
      .flatMap:
        case Left(failure) => BadRequest(failure.message)
        case Right(body)   =>
          AuthSession.principalFor(session, req).flatMap { signedIn =>
            val seats: Either[String, (Principal, Principal)] = signedIn match
              // Session wins (#235): the creator owns both seats until the share link is used, exactly as the
              // anonymous flow already seats one guest id on both sides.
              case Some(user) => Right((user, user))
              case None       =>
                def required(field: String, value: Option[String]) =
                  value
                    .toRight(s"$field: required when not signed in")
                    .flatMap(id => Principal.guest(id).left.map(err => s"$field: $err"))
                for
                  white <- required("white", body.white)
                  black <- required("black", body.black)
                yield (white, black)
            seats match
              case Left(err)             => BadRequest(err)
              case Right((white, black)) =>
                registry
                  // Friend-by-link games are ALWAYS casual, and #282 decided this deliberately rather than
                  // leaving the default to speak for itself. Both seats belong to the same principal here (the
                  // creator, or — from the SPA's anonymous path — one guest id passed twice), because a friend is
                  // authorized by POSSESSING a seat token, never by being named. So the second player's identity
                  // is not known at creation and is never recorded at all: `game_results` stores the creator on
                  // both sides. Adding a `rated` flag would therefore stamp `rated = true` on a row the batch then
                  // skips as self-play — a lie in the column #279 exists to keep honest. Making these ratable
                  // needs identity-on-seat-claim first, which is a feature, not a flag.
                  .createFriend(
                    white,
                    black,
                    PlayRegistry.FriendGameOptions(
                      timeControl = body.timeControl.getOrElse(TimeControl.Default),
                      labVariant = body.variant,
                      labProtocolVersion = body.labProtocolVersion,
                      requestedRated = body.rated.getOrElse(false),
                      awaitJoins = body.awaitJoins.getOrElse(false),
                      variantId = body.variantId
                    )
                  )
                  .flatMap:
                    case Left(PlayRegistry.TooManyOpenInvitations) =>
                      TooManyRequests(PlayRegistry.TooManyOpenInvitations)
                    case Left(error)       => BadRequest(error)
                    case Right((id, room)) =>
                      val tokens = room.joinTokens.toList.map((seat, token) => SeatToken(seat, token))
                      (room.diceCommit, room.snapshot).flatMapN((c, snapshot) =>
                        Created(
                          CreatedGame(
                            id.value,
                            c,
                            tokens,
                            snapshot.lab.map(_.variant),
                            snapshot.lab.map(_.protocolVersion),
                            snapshot.lab.map(_.provenance),
                            // Present only when the game waits for both seats (#334); a client that asked for the
                            // wait and finds no `startup` here is talking to a game that has already started.
                            snapshot.startup,
                            snapshot.gameRules
                          )
                        )
                      )
          }

  /** Who is redeeming a join token, for the seat-claim in #285: the account session if there is one, otherwise the
    * `guest` query param — the same "session wins, the anonymous id is only a fallback" order #235 established for the
    * game-start bodies. `None` means nobody identifiable, so nothing is claimed and the socket opens exactly as before.
    *
    * A malformed guest id is dropped rather than rejected: it would only ever cost the caller its own attribution, and
    * failing the WebSocket upgrade over it would break play for a client that got the parameter wrong.
    */
  private def claimerOf(
      session: Option[AuthSession],
      req: Request[IO],
      guest: Option[String]
  ): IO[Option[Principal]] =
    AuthSession.principalFor(session, req).map {
      case some @ Some(_) => some
      case None           => guest.flatMap(Principal.guest(_).toOption)
    }

  /** Attribution must never gate play. Resolving the claimer reads the session store and the claim itself resolves a
    * nickname, so both touch Postgres — and a valid join token has to keep opening its socket through an outage of
    * either. Availability-first, exactly like `GameRoom.persistQuietly`: log and carry on.
    *
    * The log line names the game and seat but never the identity: this runs on an unauthenticated-looking upgrade and a
    * failure is not a reason to write who was trying to sit down.
    */
  private[server] def claimSeatQuietly(
      registry: PlayRegistry,
      session: Option[AuthSession],
      req: Request[IO],
      id: GameId,
      seat: Seat,
      guest: Option[String]
  ): IO[Unit] =
    claimerOf(session, req, guest)
      .flatMap(_.traverse_(registry.claimSeat(id, seat, _)))
      .handleErrorWith: e =>
        Console[IO].errorln(s"[play][claim] game ${id.value} seat $seat not attributed: $e")

  /** Frames pushed to a client: the room's event feed merged with periodic WebSocket pings. The browser auto-replies
    * with a pong, and that inbound frame resets the server's read-idle timeout — so a quiet but live game (a player
    * thinking, or the opening dice auto-passing) is not dropped at the 60s idle deadline. Halts with the event feed
    * (which completes on the terminal event), appending an explicit WebSocket Close frame so the socket closes cleanly
    * when the game ends rather than idling out.
    */
  private[server] def clientFrames(
      room: GameRoom,
      keepAlive: FiniteDuration,
      privates: Stream[IO, WebSocketFrame] = Stream.empty
  ): Stream[IO, WebSocketFrame] =
    Stream
      .eval(room.isLaboratory)
      .flatMap: laboratory =>
        val events = room.subscribe.map(event => WebSocketFrame.Text(event.asJson.noSpaces))
        // A terminal broadcast can race its private receipt. Also allow a rejoining lab client to retry the command
        // after the terminal greeting. Keep this window bounded; classic transports retain their immediate close.
        val feed       = if laboratory then events ++ Stream.sleep[IO](2.seconds).drain else events
        val keepAlives = Stream.awakeEvery[IO](keepAlive).as(WebSocketFrame.Ping())
        feed.mergeHaltL(keepAlives).mergeHaltL(privates) ++ Stream.emit(
          WebSocketFrame.Close(ByteVector.fromShort(1000.toShort))
        )

  private[server] def armedFrame(response: DrawOfferArmed): WebSocketFrame =
    WebSocketFrame.Text(DrawOfferArmedFrame(response).asJson.noSpaces)

  private[server] def fromClient(
      room: GameRoom,
      seat: Seat,
      privateQueue: Option[cats.effect.std.Queue[IO, WebSocketFrame]] = None
  ): Pipe[IO, WebSocketFrame, Unit] =
    in =>
      val commands = in.evalMap {
        case WebSocketFrame.Text(txt, _) =>
          decode[Lab.CommandFrame](txt) match
            case Right(frame) =>
              room.submitLaboratory(seat, frame.LabCommand).flatMap { result =>
                val json =
                  result.fold(error => Lab.RejectionFrame(error).asJson, receipt => Lab.ReceiptFrame(receipt).asJson)
                privateQueue.traverse_(_.offer(WebSocketFrame.Text(json.noSpaces))) *>
                  room.resync
                    .flatMap(event => privateQueue.traverse_(_.offer(WebSocketFrame.Text(event.asJson.noSpaces))))
              }
            case Left(_) if io.circe.parser.parse(txt).toOption.exists(_.hcursor.downField("LabCommand").succeeded) =>
              val cursor       = io.circe.parser.parse(txt).toOption.get.hcursor.downField("LabCommand")
              val id           = cursor.get[String]("commandId").toOption
              val invalidIndex = cursor
                .downField("action")
                .downField("ChoosePair")
                .get[Int]("pairIndex")
                .toOption
                .exists(i => i < 0 || i > 1)
              room
                .rejectLaboratory(
                  id,
                  if invalidIndex then Lab.ErrorCode.InvalidPairIndex else Lab.ErrorCode.InvalidCommand
                )
                .flatMap(error =>
                  privateQueue.traverse_(_.offer(WebSocketFrame.Text(Lab.RejectionFrame(error).asJson.noSpaces)))
                )
            case Left(_) => fromClassicClient(room, seat, txt, privateQueue)
        case _ => IO.unit
      }
      Stream.resource(room.connection(seat)) >> commands

  private def fromClassicClient(
      room: GameRoom,
      seat: Seat,
      txt: String,
      privateQueue: Option[cats.effect.std.Queue[IO, WebSocketFrame]]
  ): IO[Unit] =
    decode[GameCommand](txt) match
      case Right(_: GameCommand.SubmitTurn) =>
        room.isLaboratory.flatMap {
          case true =>
            room
              .rejectLaboratory(None)
              .flatMap(error =>
                privateQueue.traverse_(_.offer(WebSocketFrame.Text(Lab.RejectionFrame(error).asJson.noSpaces)))
              )
          case false if seat.side.isDefined => decode[GameCommand](txt).toOption.traverse_(room.submit(seat, _))
          case _                            => IO.unit
        }
      case Right(GameCommand.ArmDrawOffer(armed)) =>
        // Unlike every other command here, arming needs a private answer, so it awaits the room rather than
        // being posted fire-and-forget. Two consequences are deliberate. A spectator is refused AT THIS EDGE:
        // the room would refuse it too, but a frame anyone can send must never reach the single-writer fiber.
        // And the await is sequential, which keeps a burst of toggles answered in the order they were sent;
        // it can only stall behind a writer that is already stalled, in which case this seat's next move would
        // not have been processed either.
        privateQueue match
          case None                         => IO.unit
          case Some(q) if seat.side.isEmpty =>
            q.offer(armedFrame(DrawOfferArmed(armed = false, reason = Some(GameRoom.SpectatorCannotArmReason))))
          case Some(q) =>
            room.armDrawOffer(seat, armed).flatMap(response => q.offer(armedFrame(response)))
      case Right(cmd) if seat.side.isDefined =>
        room.submit(seat, cmd)
      case _ => IO.unit
