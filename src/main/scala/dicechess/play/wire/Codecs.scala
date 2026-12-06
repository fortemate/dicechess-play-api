package dicechess.play.wire

import dicechess.play.core.*
import io.circe.derivation.{Configuration, ConfiguredCodec}
import io.circe.generic.semiauto.deriveCodec
import io.circe.{Codec, Decoder, DecodingFailure, Encoder, Json, KeyDecoder}
import io.circe.syntax.*

import java.time.Instant

/** JSON wire codecs for the transport-neutral protocol. The WebSocket edge (and later the Bot API) are codecs over
  * these types — the game core never imports JSON.
  *
  * Simple enums serialize as their case name; ADTs use Circe's discriminated-object form (e.g.
  * `{"SubmitTurn":{"moves":[...]}}`).
  */
object Codecs:

  /** Makes a case class's DEFAULT VALUES actually apply when a field is missing from the JSON, for request types that
    * derive `ConfiguredCodec` instead of `Codec.AsObject`.
    *
    * This is not a style preference. Circe's Scala 3 derivation ignores default values: with plain `Codec.AsObject`, a
    * `rated: Boolean = false` field is *required* on the wire and a body omitting it fails to decode with "Missing
    * required field". Only `Option` fields tolerate absence. #279 added exactly such a field to three request bodies
    * and shipped it, which made `POST /bot/seeks`, `POST /lobby/seeks` and `POST /lobby/play-bot` answer 400 to any
    * client that had not been updated — while the published OpenAPI described the field as optional.
    *
    * `withDefaults` only affects DECODING; the encoded shape is unchanged, so it is safe to switch an existing type.
    */
  given Configuration = Configuration.default.withDefaults

  // Total, exception-free enum codec: decode by name lookup, encode as the case name.
  private def nameCodec[A](label: String, values: Array[A]): Codec[A] =
    val byName = values.iterator.map(v => v.toString -> v).toMap
    Codec.from(
      Decoder.decodeString.emap(s => byName.get(s).toRight(s"invalid $label: $s")),
      Encoder.encodeString.contramap(_.toString)
    )

  private def wireNameCodec[A](label: String, values: List[A], wireName: A => String): Codec[A] =
    val byName = values.iterator.map(value => wireName(value) -> value).toMap
    Codec.from(
      Decoder.decodeString.emap(name => byName.get(name).toRight(s"invalid $label: $name")),
      Encoder.encodeString.contramap(wireName)
    )

  given Codec[Side]              = nameCodec("Side", Side.values)
  given Codec[Seat]              = nameCodec("Seat", Seat.values)
  given Codec[Termination]       = nameCodec("Termination", Termination.values)
  given Codec[PlayerKind]        = nameCodec("PlayerKind", PlayerKind.values)
  given Codec[WebhookCapability] =
    wireNameCodec("WebhookCapability", WebhookCapability.registry, _.wireName)
  given Codec[WebhookCapabilityStatus] =
    wireNameCodec("WebhookCapabilityStatus", WebhookCapabilityStatus.values.toList, _.wireName)
  given Codec[GameOrigin] =
    wireNameCodec("GameOrigin", GameOrigin.valuesList, _.wireName)
  given Codec[RatingDomain] =
    wireNameCodec("RatingDomain", RatingDomain.values.toList, _.wireName)

  // MoveTree is recursive, so it can't be derived: a node encodes as the plain object of its children (sorted for a
  // stable wire), and any JSON object decodes back into nodes.
  private def encodeMoveTree(node: MoveTree): Json =
    Json.obj(node.children.toList.sortBy(_._1).map((move, child) => move -> encodeMoveTree(child))*)

  given Codec[MoveTree] = Codec.from(
    Decoder.recursive(rec => Decoder.decodeMap(using KeyDecoder.decodeKeyString, rec).map(MoveTree.apply)),
    Encoder.instance(encodeMoveTree)
  )

  given Codec[GameResult]                = deriveCodec
  given Codec[GameOver]                  = deriveCodec
  given Codec[GameStatus]                = deriveCodec
  given Codec[TimeControl]               = deriveCodec
  given Codec[Seek]                      = deriveCodec
  given Codec[Clocks]                    = deriveCodec
  given Codec[ClientSeeds]               = deriveCodec
  given Codec[Principal]                 = deriveCodec
  given Codec[DrawOffer]                 = deriveCodec
  given Codec[MayOfferDrawBy]            = deriveCodec
  given Codec[PublicRematchStartupPhase] = wireNameCodec(
    "PublicRematchStartupPhase",
    PublicRematchStartupPhase.values.toList,
    _.wireName
  )
  given Codec[PublicRematchStartup] = Codec.from(
    Decoder.instance { cursor =>
      val instantDecoder =
        Decoder.decodeString.emap(value => scala.util.Try(Instant.parse(value)).toEither.left.map(_.getMessage))
      for
        phase    <- cursor.downField("phase").as[PublicRematchStartupPhase]
        deadline <- cursor
          .downField("joinDeadlineAt")
          .as[Option[Instant]](using Decoder.decodeOption(using instantDecoder))
      yield PublicRematchStartup(phase, deadline)
    },
    Encoder.instance { startup =>
      val fields = List(
        Some("phase" -> startup.phase.asJson),
        startup.joinDeadlineAt.map(at => "joinDeadlineAt" -> at.toString.asJson)
      ).flatten
      Json.obj(fields*)
    }
  )
  given Codec[JoinDeadlinePolicy] = wireNameCodec(
    "JoinDeadlinePolicy",
    JoinDeadlinePolicy.values.toList,
    _.wireName
  )
  given Codec[PublicStartup] = Codec.from(
    Decoder.instance { cursor =>
      val instantDecoder =
        Decoder.decodeString.emap(value => scala.util.Try(Instant.parse(value)).toEither.left.map(_.getMessage))
      for
        phase       <- cursor.downField("phase").as[PublicRematchStartupPhase]
        onDeadline  <- cursor.downField("onDeadline").as[JoinDeadlinePolicy]
        cancellable <- cursor.downField("cancellable").as[Boolean]
        deadline    <- cursor
          .downField("joinDeadlineAt")
          .as[Option[Instant]](using Decoder.decodeOption(using instantDecoder))
      yield PublicStartup(phase, onDeadline, cancellable, deadline)
    },
    Encoder.instance { startup =>
      val fields = List(
        Some("phase" -> startup.phase.asJson),
        startup.joinDeadlineAt.map(at => "joinDeadlineAt" -> at.toString.asJson),
        Some("onDeadline"  -> startup.onDeadline.asJson),
        Some("cancellable" -> startup.cancellable.asJson)
      ).flatten
      Json.obj(fields*)
    }
  )
  given Codec[PublicPlayer] = deriveCodec
  given Codec[Players]      = deriveCodec

  // Resolve validated laboratory codecs only when a public lab field is actually encoded or decoded. LaboratoryCodecs
  // imports the classic codecs for Seat/Clocks, so resolving these codecs while either object initializes would form
  // an eager initialization cycle.
  private def validatedLabState: LaboratoryCodecs.ValidatedCodec[LaboratoryProtocol.PublicState] =
    import LaboratoryCodecs.given
    summon[LaboratoryCodecs.ValidatedCodec[LaboratoryProtocol.PublicState]]
  private def validatedLabChoice: LaboratoryCodecs.ValidatedCodec[LaboratoryProtocol.HistoryChoice] =
    import LaboratoryCodecs.given
    summon[LaboratoryCodecs.ValidatedCodec[LaboratoryProtocol.HistoryChoice]]

  given Codec[LaboratoryProtocol.PublicState] = Codec.from(
    Decoder.instance(cursor => validatedLabState(cursor)),
    Encoder.instance(value => validatedLabState(value))
  )
  given Codec[LaboratoryProtocol.HistoryChoice] = Codec.from(
    Decoder.instance(cursor => validatedLabChoice(cursor)),
    Encoder.instance(value => validatedLabChoice(value))
  )

  private val publicGameStateDerived: Codec[PublicGameState] = deriveCodec
  given Codec[PublicGameState]                               = Codec.from(
    Decoder.instance { cursor =>
      cursor.downField("lab").focus match
        case Some(Json.Null) => Left(DecodingFailure("lab must be omitted or a laboratory state", cursor.history))
        case _               => publicGameStateDerived(cursor)
    },
    Encoder.instance(state =>
      publicGameStateDerived(state).mapObject(raw =>
        val fields         = raw.remove("legalMoves")
        val withoutRematch = if state.rematchStartup.isDefined then fields else fields.remove("rematchStartup")
        val withoutStartup = if state.startup.isDefined then withoutRematch else withoutRematch.remove("startup")
        val withoutLab     = if state.lab.isDefined then withoutStartup else withoutStartup.remove("lab")
        if state.gameRules.isDefined then withoutLab else withoutLab.remove("gameRules")
      )
    )
  )
  given Codec[GameMoves]                               = deriveCodec
  private val snapshotTurnDerived: Codec[SnapshotTurn] = deriveCodec
  given Codec[SnapshotTurn]                            = Codec.from(
    Decoder.instance { cursor =>
      cursor.downField("labChoice").focus match
        case Some(Json.Null) =>
          Left(DecodingFailure("labChoice must be omitted or a laboratory history choice", cursor.history))
        case _ => snapshotTurnDerived(cursor)
    },
    Encoder.instance(turn =>
      snapshotTurnDerived(turn).mapObject(fields =>
        if turn.labChoice.isDefined then fields else fields.remove("labChoice")
      )
    )
  )
  given Codec[DrawOfferArmed]      = deriveCodec
  given Codec[DrawOfferArmedFrame] = deriveCodec
  // ConfiguredCodec, not deriveCodec: `SubmitTurn.offerDraw` (#327) is a defaulted non-Option field.
  given Codec[GameCommand]                       = ConfiguredCodec.derived
  private val gameEventDerived: Codec[GameEvent] = deriveCodec
  given Codec[GameEvent]                         = Codec.from(
    gameEventDerived,
    Encoder.instance {
      case event: GameEvent.DiceRolled =>
        val encoded = gameEventDerived(event)
        encoded.mapObject(_.mapValues(_.mapObject(_.remove("legalMoves"))))
      case event => gameEventDerived(event)
    }
  )
  // ConfiguredCodec, not deriveCodec: `Challenge.rated` (#282) is a defaulted non-Option field, and the rule is about
  // the field rather than the direction of travel — see the `Configuration` given above.
  given Codec[Challenge] = ConfiguredCodec.derived
  given Codec[BotEvent]  = deriveCodec
