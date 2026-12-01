package com.vivi.rps

import upickle.default.{ReadWriter, macroRW}
import java.time.Instant
import com.vivi.engine.{Forfeit, Game, MatchLike, Outcome, ResultText, SeatLike, TurnClock, TurnLike}

/** One player's seat in a match.
  *
  * `cognitoId` is who may throw in it — the same subject the player signs in as, which is how matchmaker named them and
  * how the engine recognises them. `participantId` is matchmaker's key for the seat and is what every callback quotes
  * back.
  */
/* `nickname` is what the player is shown as, as matchmaker named them when the match was created; defaulted, so a match
 * stored before it was kept reads as it was written. */
case class Seat(side: Side, cognitoId: String, participantId: Long, nickname: Option[String] = None) extends SeatLike

/** One throw that was made: by whom, what it was, when it was made, and when that player's clock started for it.
  *
  * A throw is this game's whole turn, so this is both the move and the turn record. `startedAt` is the match's creation
  * for both seats rather than the move before, because nobody here waits for anybody: both clocks start when the match
  * does.
  */
case class ThrowRecord(participantId: Long, shape: Shape, takenAt: Instant, startedAt: Instant) extends TurnLike

/** A match in progress, and everything needed to answer for it or to call matchmaker back.
  *
  * The state is just the two seats and whatever has been thrown into it. There is no turn to store: whose turn it is,
  * in a game where both players move at once, is "everyone who has not moved" — so it is derived from `throws` rather
  * than kept beside them, where the two could disagree.
  *
  * The callback urls are stored per match rather than configured once because matchmaker sends them with the game: they
  * carry its game id and match id, and an engine serving several matchmaker installations would get different bases for
  * each.
  *
  * `clock` is a live match's turn clock, and `None` for every other match — defaulted, so that a match stored before
  * live matches existed reads back as the match it was. `forfeit` is matchmaker's forfeit of a match that is not live,
  * defaulted for the same reason.
  *
  * `canTie` is false for a match that must not end in a draw. Then a tied throw starts another: `throws` holds every
  * throw of every round, a round being each seat's next throw, and the match is over at the first round somebody wins.
  * Defaulted, so a match stored before it existed is the one-throw match it always was.
  */
case class RpsMatch(
    matchId: String,
    seats: List[Seat],
    throws: List[ThrowRecord],
    isPublic: Boolean,
    isCompleted: Boolean,
    createdAt: Instant,
    moveCallbackUrl: Option[String],
    resultsCallbackUrl: Option[String],
    clock: Option[TurnClock] = None,
    // What the match's pages are titled by (`MatchTitle`). Defaulted, so a match stored before they
    // were kept reads back as it was, and is titled by the game alone.
    override val gameDisplayName: Option[String] = None,
    override val description: Option[String] = None,
    canTie: Boolean = true,
    forfeit: Option[Forfeit] = None
) extends MatchLike {

    def seatOf(side: Side): Option[Seat] = seats.find(_.side == side)

    /** The seat belonging to a signed-in player, if they have one in this match. */
    def seatFor(cognitoId: String): Option[Seat] = seats.find(_.cognitoId == cognitoId)

    /** Every throw a seat has made, one per round, in order. */
    def throwsOf(seat: Seat): List[ThrowRecord] = throws.filter(_.participantId == seat.participantId)

    /** The rounds both seats have thrown in: one, at most, unless ties are not allowed. */
    def completeRounds: Int = if (seats.isEmpty) 0 else seats.map(throwsOf(_).size).min

    /** The throws of a round both seats have thrown in, in seat order. */
    private def round(index: Int): List[ThrowRecord] = seats.flatMap(throwsOf(_).lift(index))

    /** The last complete round's two throws, if there is one: the round that decided the match, once it is over. */
    private def lastRound: List[ThrowRecord] = if (completeRounds == 0) Nil else round(completeRounds - 1)

    /** The shapes of the rounds that were thrown and tied before the current one, oldest first. In this game a tie is
      * the same shape twice, so one shape says what both threw.
      */
    def tiedRounds: List[Shape] = {
        val tied = (0 until completeRounds).toList.map(round).filter(r => decide(r).isEmpty).flatMap(_.headOption)
        tied.map(_.shape)
    }

    /** The round being thrown now, counting from 0: past the last one once the match is over. */
    def currentRound: Int = completeRounds

    /** When the current round began: the match's creation for the first, and the moment the round before resolved — its
      * second throw — after that.
      */
    def roundStartedAt: Instant = lastRound.map(_.takenAt).maxOption.getOrElse(createdAt)

    /** A seat's throw in the round being played, or once the match is over, in the round that decided it. */
    def throwOf(seat: Seat): Option[ThrowRecord] =
        throwsOf(seat).lift(if (isOver) completeRounds - 1 else currentRound)

    /** Whether a seat has thrown in the round being played. */
    def hasThrown(seat: Seat): Boolean = throwOf(seat).isDefined

    /** The seat whose throw won a round, or `None` for a tie or a round not yet thrown. */
    private def decide(round: List[ThrowRecord]): Option[Seat] =
        round match {
            case x :: y :: Nil if x.shape.canBeat(y.shape) => seats.find(_.participantId == x.participantId)
            case x :: y :: Nil if y.shape.canBeat(x.shape) => seats.find(_.participantId == y.participantId)
            case _                                         => None
        }

    /** The seats still being waited on — all of them at the start, and none once the match is over.
      *
      * This is the whole of "whose turn it is" here, and it is a list because it is genuinely more than one:
      * matchmaker's move callback and status response both take several pending seats, and this is the game that uses
      * them.
      */
    def pending: List[Seat] = if (isOver) Nil else seats.filterNot(hasThrown)

    /** Over the moment both players have thrown, which is the rule the game is: nobody waits for a turn, so there is
      * nothing to end but the pair being complete — or, when ties are not allowed, the moment a pair is thrown that
      * somebody wins. Or the moment a forfeit ended it: a live match's clock, or matchmaker's time limit, ran out on
      * whoever had not thrown.
      */
    def isOver: Boolean = isForfeited || (completeRounds > 0 && (canTie || decide(lastRound).isDefined))

    /** How a forfeit ended this match, if one did: matchmaker's, or a live match's clock. */
    def ended: Option[Forfeit] = Forfeit.of(forfeit, clock)

    /** Whether a forfeit ended this match. */
    def isForfeited: Boolean = ended.isDefined

    /** The winning seat, once there is one. `None` while a throw is still to come, and `None` for a draw — which
      * [[isDrawn]] is how to tell apart from an unfinished match. In a match a forfeit ended, whoever threw in time.
      */
    def winner: Option[Seat] =
        if (isForfeited) seats.find(s => ended.exists(_.outcomeOf(s.participantId) == Outcome.Win))
        else if (isOver) decide(lastRound)
        else None

    /** Not a match a forfeit ended with nobody winning: two players who both ran out both lost. */
    def isDrawn: Boolean = isOver && !isForfeited && winner.isEmpty

    /** How the match came out for one seat. Only meaningful once it is over. */
    def outcomeFor(seat: Seat): Outcome =
        ended
            .map(_.outcomeOf(seat.participantId))
            .getOrElse(winner match {
                case Some(w) if w.participantId == seat.participantId => Outcome.Win
                case Some(_)                                          => Outcome.Loss
                case None                                             => Outcome.Draw
            })

}

/** Rock-paper-scissors as matchmaker sees it.
  *
  * Nobody waits for anybody: both seats are pending from the moment the match is created, either may throw first, and
  * the match resolves on the second throw rather than on anybody's move in particular. So both clocks start when the
  * match does and stay that way, however late either player throws — the move before says nothing about when a player
  * who was never waiting began to think, and charging the slower player from the faster one's throw would bill them for
  * somebody else's thinking.
  */
object RpsMatch extends Game[RpsMatch, Seat, ThrowRecord] {

    /** Seats the players: the first named takes One, the second Two.
      *
      * Matchmaker registers this game without roles, two players a match, so it sends none — and needs none: unlike X
      * and O, neither side of this game has any advantage over the other, and both throw at once. One and Two are only
      * how the engine tells the seats apart.
      */
    def seat(players: List[Protocol.EnginePlayer]): Either[String, List[Seat]] =
        if (players.sizeIs != 2)
            Left(ErrorText.matches.twoPlayers(game = "rock-paper-scissors", sent = players.size.toString))
        else if (players.map(_.cognitoId).distinct.sizeIs != 2)
            // Both seats are found by the caller's subject, so one player holding both would make the
            // match unplayable in a way that is much harder to diagnose later than here — and in this
            // game it would also mean one person seeing both throws.
            Left(ErrorText.matches.samePlayer)
        else {
            Right(
              players
                  .zip(List(Side.One, Side.Two))
                  .map((p, side) =>
                      Seat(side = side, cognitoId = p.cognitoId, participantId = p.participantId, nickname = p.nickname)
                  )
            )
        }

    def seats(m: RpsMatch): List[Seat] = m.seats

    def isOver(m: RpsMatch): Boolean = m.isOver

    def markCompleted(m: RpsMatch): RpsMatch = m.copy(isCompleted = true)

    def pending(m: RpsMatch): List[Seat] = m.pending

    /** The start of the round being thrown: the match's creation, unless a tie has started another. */
    def clockStartedAt(m: RpsMatch): Instant = m.roundStartedAt

    def turns(m: RpsMatch): List[ThrowRecord] = m.throws

    def sequence(m: RpsMatch): Long = m.throws.size.toLong

    def outcome(m: RpsMatch, seat: Seat): Outcome = m.outcomeFor(seat)

    def clock(m: RpsMatch): Option[TurnClock] = m.clock

    def withClock(m: RpsMatch, clock: TurnClock): RpsMatch = m.copy(clock = Some(clock))

    override def forfeit(m: RpsMatch): Option[Forfeit] = m.forfeit

    override def withForfeit(m: RpsMatch, f: Forfeit): RpsMatch = m.copy(forfeit = Some(f))

    /** The throws are in the scores, because this is the first moment they may be told at all and because a result
      * nobody can read back is not much of a record.
      */
    /** "<strong>alice</strong>'s rock beat <strong>bob</strong>'s scissors." — both throws, and which won. */
    override def summary(m: RpsMatch): Option[String] =
        Option.when(m.isOver) {
            def who(s: Seat) = ResultText.name(s.nickname, s"Player ${s.side}")
            def threw(s: Seat) = m.throwOf(s).map(_.shape.toString.toLowerCase).getOrElse("nothing")
            // When ties were not allowed and some were thrown first, how many.
            val after = m.tiedRounds.size match {
                case 0 => ""
                case 1 => ", after a tied throw"
                case n => s", after $n tied throws"
            }
            (m.winner, m.seats) match {
                case (Some(w), _) if m.isForfeited =>
                    m.seats
                        .find(_ != w)
                        .fold(s"${who(w)} won by forfeit.")(l =>
                            s"${who(w)} won by forfeit: ${who(l)} did not throw in time."
                        )
                case (None, _) if m.isForfeited => "Neither player threw in time. Nobody wins."
                case (Some(w), _) =>
                    m.seats
                        .find(_ != w)
                        .fold(s"${who(w)} wins$after.")(l =>
                            s"${who(w)}'s ${threw(w)} beat ${who(l)}'s ${threw(l)}$after."
                        )
                case (None, a :: b :: Nil) => s"${who(a)} and ${who(b)} both threw ${threw(a)}. A draw."
                case (None, _)             => "A draw."
            }
        }

    def scores(m: RpsMatch, seat: Seat): Map[String, ujson.Value] =
        Map(
          "throw" -> m.throwOf(seat).map(t => ujson.Str(t.shape.toString)).getOrElse(ujson.Null),
          "side" -> ujson.Str(seat.side.toString),
          // The number a tournament's score tiebreak reads: rounds this seat's throw won, which is 1 for the
          // winner and 0 for everyone else, ties and all.
          "score" -> ujson.Num(if (m.winner.exists(_.participantId == seat.participantId)) 1 else 0)
        )

    def create(request: Protocol.CreateGameRequest, now: Instant): Either[String, RpsMatch] =
        seat(request.players).map { seats =>
            RpsMatch(
              matchId = request.matchId,
              seats = seats,
              throws = Nil,
              isPublic = request.isPublic,
              isCompleted = false,
              createdAt = now,
              moveCallbackUrl = request.moveCallbackUrl,
              resultsCallbackUrl = request.resultsCallbackUrl,
              gameDisplayName = request.gameDisplayName,
              description = request.description,
              canTie = Protocol.canTie(request)
            )
        }

    // Stored as JSON, which is what both stores hold: the in-memory one keeps the object itself,
    // and DynamoDB keeps this string in one attribute rather than a modelled item — the engine
    // never queries by anything but the match id.
    given ReadWriter[Shape] = upickle.default.readwriter[String].bimap(_.toString, s => Shape.valueOf(s))
    given ReadWriter[Side] = upickle.default.readwriter[String].bimap(_.toString, s => Side.valueOf(s))
    given ReadWriter[Instant] = upickle.default.readwriter[String].bimap(_.toString, Instant.parse)
    given ReadWriter[Seat] = macroRW
    given ReadWriter[ThrowRecord] = macroRW
    given ReadWriter[RpsMatch] = macroRW
}
