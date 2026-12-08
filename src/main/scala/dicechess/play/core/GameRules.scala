package dicechess.play.core

import dicechess.engine.domain.{Chess960Dfen, FenParser, RulesConfig}
import io.circe.{Codec, Encoder}
import io.circe.generic.semiauto.deriveCodec

/** The resolved rules and starting position, fixed when a configured game is created. */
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

  private val presets = Map(
    "dice-chess"       -> RulesConfig.Standard,
    "dice-chess-960"   -> RulesConfig.Chess960,
    "opening-pawn"     -> RulesConfig.OpeningPawn,
    "opening-pawn-960" -> RulesConfig.Chess960OpeningPawn
  )

  def supports(ruleset: GameRuleset): Boolean = presets.get(ruleset.presetId).exists(_.revision == ruleset.revision)

  /** Draw the supplied number only for a Chess960 game. */
  def create(presetId: String, scharnaglNumber: => Int): Either[String, GameRules] =
    presets
      .get(presetId)
      .toRight("Unsupported game variant")
      .flatMap: rules =>
        val number  = Option.when(rules.isChess960)(scharnaglNumber)
        val initial =
          number.fold(Right(FenParser.InitialPosition): Either[String, String])(Chess960Dfen.startingPosition)
        initial.map(dfen =>
          GameRules(presetId, rules.profileId, rules.layoutId, rules.rollPolicyId, rules.revision, dfen, number)
        )

/** A declaration or request names a preset and its revision. Play API supplies the resolved board and dice rules. */
final case class GameRuleset(presetId: String, revision: Int) derives Codec.AsObject

object GameRuleset:
  val Classical: GameRuleset = GameRuleset("dice-chess", RulesConfig.Standard.revision)
