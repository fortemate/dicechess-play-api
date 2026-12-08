package dicechess.play.store

import dicechess.play.core.BotManifest

/** The private declaration and its strong validator. The empty representation also has a validator. */
final case class BotManifestState(revision: String, manifest: Option[BotManifest]):
  def replace(expectedRevision: String, nextRevision: String, next: BotManifest): BotManifestWrite =
    if revision != expectedRevision then BotManifestWrite.Stale(this)
    else if manifest.contains(next) then BotManifestWrite.Accepted(this)
    else BotManifestWrite.Accepted(BotManifestState(nextRevision, Some(next)))

object BotManifestState:
  val empty: BotManifestState = BotManifestState("manifest-empty", None)

enum BotManifestWrite:
  case Accepted(state: BotManifestState)
  case Stale(state: BotManifestState)
  case NotRegistered
