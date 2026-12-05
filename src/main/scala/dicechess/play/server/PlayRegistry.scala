package dicechess.play.server

import cats.effect.IO
import dicechess.play.core.*
import dicechess.play.core.LaboratoryProtocol.VariantIdentity
import dicechess.play.game.GameRoom

/** The play routes' shared registry surface for classic and isolated laboratory games. */
trait PlayRegistry:
  def get(id: GameId): IO[Option[GameRoom]]
  def list: IO[List[(GameId, GameRoom)]]
  def claimSeat(id: GameId, seat: Seat, claimer: Principal): IO[Boolean]
  def createFriend(
      white: Principal,
      black: Principal,
      options: PlayRegistry.FriendGameOptions
  ): IO[Either[String, (GameId, GameRoom)]]

object PlayRegistry:
  final case class FriendGameOptions(
      timeControl: TimeControl,
      labVariant: Option[VariantIdentity] = None,
      labProtocolVersion: Option[Int] = None,
      requestedRated: Boolean = false,
      // The waiting phase of a game by link (#334). Laboratory games always wait and ignore it.
      awaitJoins: Boolean = false,
      variantId: Option[String] = None
  )

  /** The refusal of a game by link whose creator already has the most waiting games allowed (#334). `POST /games`
    * answers it with `429 Too Many Requests` rather than `400`.
    */
  val TooManyOpenInvitations: String = "too many games by link are waiting for a friend"
