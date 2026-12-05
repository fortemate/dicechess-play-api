package dicechess.play.game

import dicechess.engine.domain.*
import dicechess.engine.search.{Chess960TurnGenerator, ConfiguredTurns, TurnGenerator}
import dicechess.play.core.{Seat, Side}

/** Thin, centralized wrapper over the dice-chess engine's JVM API. Everything that touches engine internals (FEN/DFEN,
  * dice injection, turn generation, move application, king-capture detection) lives here so the rest of the server
  * stays engine-agnostic and the rules never drift from the analytics replay gate.
  */
object EngineOps:

  val InitialDfen: String = FenParser.InitialPosition

  def parse(dfen: String): Either[String, GameState] = FenParser.parse(dfen)

  def serialize(state: GameState): String = FenParser.serialize(state)

  /** The room uses the ordinary board for clocks and dice. Preserve Chess960 rook origins alongside it. */
  def roomPosition(dfen: String, rules: RulesConfig): Either[String, (GameState, Option[String])] =
    if !rules.isChess960 then parse(dfen).map(_ -> None)
    else
      Chess960Dfen
        .parse(dfen)
        .flatMap: snapshot =>
          val fields = snapshot.serialize.split(" ")
          val rights = fields(2)
          fields(2) = "-"
          parse(fields.mkString(" ")).map(_ -> Some(rights))

  def roomDfen(state: GameState, chess960Rights: Option[String]): String =
    val dfen = serialize(state)
    chess960Rights.fold(dfen): rights =>
      val fields = dfen.split(" ")
      fields(2) = rights
      fields.mkString(" ")

  def chess960Paths(state: GameState, rights: String): Either[String, List[List[String]]] =
    Chess960Dfen.parse(roomDfen(state, Some(rights))).map(Chess960TurnGenerator.legalPaths)

  final case class CompletedTurn(state: GameState, chess960Rights: Option[String], winner: Option[Side]):
    def dfen: String = roomDfen(state, chess960Rights)

  def applyChess960Path(
      state: GameState,
      rights: String,
      path: List[String],
      rules: RulesConfig
  ): Either[String, CompletedTurn] =
    for
      dfen <- ConfiguredTurns.applyTurn(roomDfen(state, Some(rights)), path, rules)
      next <- roomPosition(dfen, rules)
    yield CompletedTurn(next._1, next._2, kingCaptureWinner(next._1))

  def kingCaptureWinner(board: GameState): Option[Side] =
    val white = !(board.kings & board.whitePieces).isEmpty
    val black = !(board.kings & board.blackPieces).isEmpty
    Option.when(white != black)(if white then Side.White else Side.Black)

  /** First-turn variants use the first two faces of the same committed draw as the classic game. */
  def playableRoll(draw: List[Int], firstTurnForSeat: Boolean, rules: RulesConfig): Either[String, List[Int]] =
    rules
      .prepareRoll(draw.take(rules.requiredRandomDice(firstTurnForSeat)), firstTurnForSeat)
      .flatMap:
        case pool: PreparedRoll.Pool => Right(pool.dice)
        case _: PreparedRoll.Offers  => Left("This game requires a dice selection")

  /** Inject the server-rolled dice into the position (the authoritative RNG seam). */
  def withDice(state: GameState, dice: List[Int]): GameState = state.withDicePool(dice)

  def activeSide(state: GameState): Side =
    if state.activeColor.isWhite then Side.White else Side.Black

  def activeSeat(state: GameState): Seat =
    if state.activeColor.isWhite then Seat.White else Seat.Black

  /** UCI for a search-layer `Move` (which has no `toNotation` of its own). */
  def toUci(move: Move): String =
    move.fromSquare.toNotation + move.toSquare.toNotation +
      move.promotionPieceType.map(_.asNotation).getOrElse("")

  /** All legal turns for the current dice pool, as engine `Move` paths. Enumerated once per roll by the room (which
    * caches the result for wire exposure and submit validation) — never per submitted command.
    */
  def legalMovePaths(state: GameState): List[List[Move]] =
    TurnGenerator.generateAllLegalTurnPaths(state)

  /** Applies a chosen path of micro-moves. Returns the resulting state and the winning side if the opponent's king was
    * captured — in which case `endTurn()` is deliberately NOT called, because the game is already over.
    */
  def applyPath(state: GameState, path: List[Move]): (GameState, Option[Side]) =
    var current              = state
    var winner: Option[Side] = None
    val moves                = path.iterator
    while moves.hasNext && winner.isEmpty do
      val move   = moves.next()
      val target = current.mailbox(move.toSquare)
      if !target.isEmpty && target.pieceType == PieceType.King && target.color != current.activeColor
      then winner = Some(if current.activeColor.isWhite then Side.White else Side.Black)
      current = current.makeMove(move)
    if winner.isDefined then (current, winner) else (current.endTurn(), None)
