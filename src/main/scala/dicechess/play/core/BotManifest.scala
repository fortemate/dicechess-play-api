package dicechess.play.core

import cats.syntax.all.*
import io.circe.{Codec, Decoder, DecodingFailure, Encoder, HCursor, JsonNumber}
import io.circe.generic.semiauto.deriveEncoder

/** The versioned declaration a registered bot publishes. An absent ruleset list uses the classical default. */
final case class BotManifest(schemaVersion: Int, supportedRulesets: Option[List[GameRuleset]])

object BotManifest:
  private val encoder: Encoder.AsObject[BotManifest] = deriveEncoder[BotManifest].mapJsonObject: obj =>
    if obj("supportedRulesets").exists(_.isNull) then obj.remove("supportedRulesets") else obj

  private val decoder: Decoder[BotManifest] = Decoder.instance: cursor =>
    for
      _       <- knownFields(cursor, Set("schemaVersion", "supportedRulesets"))
      version <- cursor.get[JsonNumber]("schemaVersion")
      _       <- Either.cond(
        version.toInt.contains(1),
        (),
        DecodingFailure("unsupported manifest schemaVersion", cursor.history)
      )
      rulesets <- cursor
        .downField("supportedRulesets")
        .success
        .traverse(
          _.as[List[GameRuleset]](using
            Decoder.decodeList(using rulesetDecoder)
          )
        )
    yield BotManifest(1, rulesets.map(_.distinct.sortBy(r => (r.presetId, r.revision))))

  private val rulesetDecoder: Decoder[GameRuleset] = Decoder.instance: cursor =>
    knownFields(cursor, Set("presetId", "revision")) *> cursor.get[JsonNumber]("revision") *> cursor.as[GameRuleset]

  private def knownFields(cursor: HCursor, allowed: Set[String]): Decoder.Result[Unit] =
    Either.cond(
      cursor.keys.exists(_.forall(allowed.contains)),
      (),
      DecodingFailure("unknown manifest field or expected object", cursor.history)
    )

  given Codec.AsObject[BotManifest] = Codec.AsObject.from(decoder, encoder)

  def availableRulesets(manifest: Option[BotManifest]): List[GameRuleset] =
    manifest.flatMap(_.supportedRulesets).fold(List(GameRuleset.Classical))(_.filter(GameRules.supports))
