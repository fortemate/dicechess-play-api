package dicechess.play.core

import dicechess.engine.domain.{Chess960Dfen, FenParser, RulesConfig}
import io.circe.{Codec, Encoder}
import io.circe.generic.semiauto.deriveCodec

/** The resolved rules and starting position of a game by link, fixed when the game is created. */
final case class GameRules(
    presetId: String,
    profile: String,
    layout: String,
    rollPolicy: String,
    revision: Int,
    initialDfen: String,
    scharnaglNumber: Option[Int] = None
):
  def engineConfig: Either[String, RulesConfig] =
    GameRules
      .create(presetId, scharnaglNumber.getOrElse(-1))
      .flatMap: expected =>
        if this != expected then Left("Invalid or unsupported recorded game rules")
        else RulesConfig.parse(profile, layout, rollPolicy)

object GameRules:
  private val codec: Codec.AsObject[GameRules] = deriveCodec
  given Codec[GameRules]                       = Codec.from(
    codec,
    Encoder.instance(value =>
      codec(value).mapObject(fields =>
        if value.scharnaglNumber.isEmpty then fields.remove("scharnaglNumber") else fields
      )
    )
  )

  /** Draw the supplied number only for a Chess960 game. */
  def create(presetId: String, scharnaglNumber: => Int): Either[String, GameRules] =
    val config = presetId match
      case "dice-chess"       => Right(RulesConfig.Standard)
      case "dice-chess-960"   => Right(RulesConfig.Chess960)
      case "opening-pawn"     => Right(RulesConfig.OpeningPawn)
      case "opening-pawn-960" => Right(RulesConfig.Chess960OpeningPawn)
      case _                  => Left("Unsupported game variant")

    config.flatMap: rules =>
      val number  = Option.when(rules.isChess960)(scharnaglNumber)
      val initial = number.fold(Right(FenParser.InitialPosition): Either[String, String])(Chess960Dfen.startingPosition)
      initial.map(dfen =>
        GameRules(presetId, rules.profileId, rules.layoutId, rules.rollPolicyId, rules.revision, dfen, number)
      )
