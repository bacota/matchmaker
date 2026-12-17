package com.vivi.boxing

import scala.util.control.NonFatal
import upickle.default.{ReadWriter, macroRW}
import java.time.Instant
import com.vivi.engine.{Forfeit, Game, MatchLike, Outcome, ResultText, SeatLike, TurnClock, TurnLike}

/** One corner of a bout.
  *
  * `cognitoId` is who may fight from it — the subject the player signs in as. `participantId` is matchmaker's key for
  * the seat and is what every callback quotes back. `characterId` is the fighter, which is a matchmaker character, and
  * `fighter` its characteristics: `None` until the player has built it, which a fighter's first bout is where they do.
  */
/* `nickname` is what the player is shown as, and `fighterName` what their fighter is, as matchmaker named them when the
 * bout was created. Defaulted, so a bout stored before either was kept reads as it was written, and is shown without
 * it. */
case class Corner(
    side: Side,
    cognitoId: String,
    participantId: Long,
    characterId: Long,
    fighter: Option[Fighter],
    nickname: Option[String] = None,
    fighterName: Option[String] = None
) extends SeatLike

/** One corner's plan for one round: how the workrate was spent, when it was submitted, and when that player's clock
  * started for it — the moment the round began, for both corners, since neither waits for the other.
  */
case class Plan(participantId: Long, round: Int, allocation: Allocation, takenAt: Instant, startedAt: Instant)
    extends TurnLike

/** A round both corners have planned, and therefore resolved. */
case class Round(
    number: Int,
    red: Plan,
    blue: Plan,
    redEffective: Effective,
    blueEffective: Effective,
    outcome: RoundOutcome
) {

    /** When the round resolved, which is when the second plan came in — and when the next round began. */
    def resolvedAt: Instant = if (red.takenAt.isAfter(blue.takenAt)) red.takenAt else blue.takenAt
}

/** A bout in progress, and everything needed to answer for it or to call matchmaker back.
  *
  * What is stored is the corners and the plans; the rounds are derived from them, since a round's result is a function
  * of the two fighters and the two plans and storing it beside them would be a second copy that could disagree.
  *
  * Like rock-paper-scissors, and unlike tic-tac-toe, both corners move at once: each round, both players plan, neither
  * sees the other's plan, and the round resolves on whichever plan arrives second.
  *
  * `canTie` is false for a bout that must not end in a draw. Then a bout level on points after its scheduled rounds
  * fights one more, and if that round is level too, its winner is drawn by lot. Defaulted, so a bout stored before it
  * existed is the bout it always was.
  */
case class Bout(
    matchId: String,
    corners: List[Corner],
    scheduledRounds: Int,
    plans: List[Plan],
    isPublic: Boolean,
    isCompleted: Boolean,
    createdAt: Instant,
    moveCallbackUrl: Option[String],
    resultsCallbackUrl: Option[String],
    /** A live bout's turn clock, which every round is fought against; `None` for every other bout, and defaulted so
      * that a bout stored before live matches existed reads back as the bout it was.
      */
    clock: Option[TurnClock] = None,
    // What the match's pages are titled by (`MatchTitle`). Defaulted, so a match stored before they
    // were kept reads back as it was, and is titled by the game alone.
    override val gameDisplayName: Option[String] = None,
    override val description: Option[String] = None,
    canTie: Boolean = true,
    /** Matchmaker's forfeit of a bout that is not live; defaulted, so a bout stored before it existed reads back as it
      * was. An unfinished round is never resolved: neither corner's plan for it is shown.
      */
    forfeit: Option[Forfeit] = None
) extends MatchLike {

    def cornerOf(side: Side): Option[Corner] = corners.find(_.side == side)

    def cornerFor(cognitoId: String): Option[Corner] = corners.find(_.cognitoId == cognitoId)

    def planOf(corner: Corner, round: Int): Option[Plan] =
        plans.find(p => p.participantId == corner.participantId && p.round == round)

    /** Every round both corners have planned, in order. */
    def rounds: List[Round] =
        (for {
            red <- cornerOf(Side.Red).toList
            blue <- cornerOf(Side.Blue).toList
            redFighter <- red.fighter.toList
            blueFighter <- blue.fighter.toList
            // One past the schedule, for the extra round a bout that may not be drawn can need: its plans
            // exist only if that round was fought.
            number <- 1 to scheduledRounds + 1
            redPlan <- planOf(red, number).toList
            bluePlan <- planOf(blue, number).toList
        } yield {
            val redEffective = Effective.of(redFighter, redPlan.allocation)
            val blueEffective = Effective.of(blueFighter, bluePlan.allocation)
            Round(
              number = number,
              red = redPlan,
              blue = bluePlan,
              redEffective = redEffective,
              blueEffective = blueEffective,
              outcome = Rules.resolve(redEffective, blueEffective)
            )
        }).sortBy(_.number)

    def knockout: Option[Round] = rounds.find(_.outcome.decision == Decision.Knockout)

    /** Over on a knockout, or once every scheduled round has been fought — or, in a live bout, once a corner has let a
      * round's clock run out. A bout that may not be drawn and is level after its schedule fights [[roundLimit]]'s one
      * more.
      */
    def isOver: Boolean = isForfeited || knockout.isDefined || rounds.size >= roundLimit

    /** Whether the scheduled rounds have all been fought, and left the cards level. */
    private def isLevelAfterSchedule: Boolean =
        rounds.size >= scheduledRounds && {
            val scheduled = rounds.take(scheduledRounds).flatMap(_.outcome.score)
            scheduled.map(_.red).sum == scheduled.map(_.blue).sum
        }

    /** How many rounds this bout can last: its schedule, and one more when ties are not allowed and the schedule left
      * it level.
      */
    def roundLimit: Int = if (!canTie && isLevelAfterSchedule) scheduledRounds + 1 else scheduledRounds

    /** Whether the bout went to an extra round because it may not be drawn. */
    def hasExtraRound: Boolean = rounds.size > scheduledRounds

    /** The corner a lot gives an extra round that was level too. Fixed by the match id, so it is the same every time
      * the bout is read rather than drawn again on each, and nothing either player chose can steer it.
      */
    private def lot: Side = if ((matchId.hashCode & 1) == 0) Side.Red else Side.Blue

    /** Whether the bout was decided by lot: an extra round that was itself level. */
    def isDecidedByLot: Boolean =
        isOver && !isForfeited && knockout.isEmpty && hasExtraRound && points(Side.Red) == points(Side.Blue)

    /** How a forfeit ended this bout, if one did: matchmaker's, or a live bout's clock. */
    def ended: Option[Forfeit] = Forfeit.of(forfeit, clock)

    /** Whether a forfeit ended this bout. */
    def isForfeited: Boolean = ended.isDefined

    /** The round being planned now. Past the last one once the bout is over. */
    def currentRound: Int = rounds.size + 1

    /** When the current round began: the bout's creation for round one, and the previous round's resolution after. */
    def roundStartedAt: Instant = rounds.lastOption.map(_.resolvedAt).getOrElse(createdAt)

    /** The corners still to plan the current round — both at the start of every round, and none once the bout is over.
      */
    def pending: List[Corner] = if (isOver) Nil else corners.filterNot(c => planOf(c, currentRound).isDefined)

    /** Points on the cards so far. A knockout round is not scored. */
    def points(side: Side): Int = rounds.flatMap(_.outcome.score).map(_.of(side)).sum

    def knockdownsScored(side: Side): Int =
        rounds.count(r => r.outcome.decision == Decision.Knockdown && r.outcome.winner.contains(side))

    /** The winning corner once the bout is over: whoever scored the knockout, or failing one whoever is ahead on
      * points. `None` while the bout goes on, and `None` for a draw on points, which [[isDrawn]] tells apart. In a bout
      * a forfeit ended, whichever corner did not run out — and nobody, if both did.
      */
    def winner: Option[Corner] =
        if (!isOver) None
        else if (isForfeited) corners.find(c => ended.exists(_.outcomeOf(c.participantId) == Outcome.Win))
        else
            knockout.flatMap(_.outcome.winner) match {
                case Some(side) => cornerOf(side)
                case None =>
                    val (red, blue) = (points(Side.Red), points(Side.Blue))
                    if (red > blue) cornerOf(Side.Red)
                    else if (blue > red) cornerOf(Side.Blue)
                    else if (isDecidedByLot) cornerOf(lot)
                    else None
            }

    def isDrawn: Boolean = isOver && !isForfeited && winner.isEmpty

    /** How a finished bout was won — "knockout", "points" or, in a bout a forfeit ended, "forfeit" — as matchmaker
      * records it and as the page says it.
      */
    def method: Option[String] =
        Option.when(isOver)(
          if (isForfeited) "forfeit"
          else if (knockout.isDefined) "knockout"
          else if (isDecidedByLot) "lot"
          else "points"
        )

    /** The number a tournament's score tiebreak reads for a corner: its points on the cards, and 25 more for a corner
      * that won by knockout, which ends a bout before the cards can say how far ahead it was.
      */
    def score(side: Side): Int =
        points(side) + (if (knockout.flatMap(_.outcome.winner).contains(side)) Bout.KnockoutScore else 0)

    def outcomeFor(corner: Corner): Outcome =
        ended
            .map(_.outcomeOf(corner.participantId))
            .getOrElse(winner match {
                case Some(w) if w.participantId == corner.participantId => Outcome.Win
                case Some(_)                                            => Outcome.Loss
                case None                                               => Outcome.Draw
            })
}

/** Boxing as matchmaker sees it: rounds that are each simultaneous, one after another.
  *
  * Both corners are pending from the moment a round begins, either may plan first, and the round resolves on the second
  * plan. Their clocks start when the round does — the bout's creation for round one, and the moment the round before it
  * resolved after that — however late either of them plans. So the first plan of a round names nobody, and the plan
  * that resolves one names both corners, the mover included, because that is a new round starting.
  */
object Bout extends Game[Bout, Corner, Plan] {

    /** How many rounds a bout is scheduled for, when nothing says otherwise. */
    val DefaultRounds = 10

    /** What a knockout adds to the winner's score (`Bout.score`). */
    val KnockoutScore = 25
    val MinRounds = 3
    val MaxRounds = 25

    /** Seats the fighters: the first named in the red corner, the second in the blue. Matchmaker registers boxing
      * without roles, two fighters a bout, so it sends none: the corners are alike, and both fighters plan each round
      * at once.
      *
      * Every corner must carry a character: this is a character game, and the fighter *is* the character. A seat
      * without one means the game was registered in matchmaker as a plain game, which is a mistake to report at the
      * start rather than a bout to fight with nobody in one corner.
      *
      * And every character must arrive already built, its characteristics in its `characterState`. Building a fighter
      * is not part of a bout: a bout is fought by the fighters the two characters already are, so one that is not a
      * fighter yet — no state, or state this engine could not have built — refuses the bout.
      */
    def seat(players: List[Protocol.EnginePlayer]): Either[String, List[Corner]] =
        if (players.sizeIs != 2) Left(ErrorText.boxing.twoFighters(players.size.toString))
        else if (players.map(_.cognitoId).distinct.sizeIs != 2)
            // A corner is found by the caller's subject, so one player holding both would be one person
            // seeing both plans.
            Left(ErrorText.boxing.samePlayer)
        else if (players.exists(_.characterId.isEmpty))
            Left(ErrorText.boxing.noFighters)
        else if (players.exists(_.characterState.flatMap(Fighter.fromState).isEmpty))
            Left(
              ErrorText.boxing.unbuiltFighters(
                players
                    .filter(_.characterState.flatMap(Fighter.fromState).isEmpty)
                    .map(_.characterName.getOrElse(ErrorText.boxing.unnamedFighter))
                    .mkString(", ")
              )
            )
        else {
            Right(players.zip(List(Side.Red, Side.Blue)).map { (p, side) =>
                Corner(
                  side = side,
                  cognitoId = p.cognitoId,
                  participantId = p.participantId,
                  characterId = p.characterId.get,
                  fighter = p.characterState.flatMap(Fighter.fromState),
                  nickname = p.nickname,
                  fighterName = p.characterName
                )
            })
        }

    /** How many rounds this bout is scheduled for: `rounds` in the challenge's settings if it names one, else the
      * game's `rounds` parameter, else [[DefaultRounds]].
      *
      * Settings first because they are the challenge's own. Matchmaker's challenge form stores the challenger's pick
      * there and also sends it as the parameter, so the two agree; the parameter alone is the game's default.
      */
    def scheduledRounds(request: Protocol.CreateGameRequest): Either[String, Int] = {
        val fromSettings =
            try
                ujson.read(request.settings).obj.get("rounds").map {
                    case ujson.Num(n) => n.toInt.toString
                    case other        => other.str
                }
            catch { case NonFatal(_) => None }
        val fromParameters = request.parameters.collectFirst { case (k, v) if k.trim.equalsIgnoreCase("rounds") => v }

        fromSettings.orElse(fromParameters).map(_.trim).filter(_.nonEmpty) match {
            case None => Right(DefaultRounds)
            case Some(raw) =>
                raw.toIntOption
                    .filter(n => n >= MinRounds && n <= MaxRounds)
                    .toRight(ErrorText.boxing.rounds(least = MinRounds.toString, most = MaxRounds.toString, raw = raw))
        }
    }

    override def seatName: String = "corner"

    def seats(m: Bout): List[Corner] = m.corners

    def isOver(m: Bout): Boolean = m.isOver

    def markCompleted(m: Bout): Bout = m.copy(isCompleted = true)

    def pending(m: Bout): List[Corner] = m.pending

    def clockStartedAt(m: Bout): Instant = m.roundStartedAt

    def turns(m: Bout): List[Plan] = m.plans

    def sequence(m: Bout): Long = m.plans.size.toLong

    def outcome(m: Bout, corner: Corner): Outcome = m.outcomeFor(corner)

    def clock(m: Bout): Option[TurnClock] = m.clock

    def withClock(m: Bout, clock: TurnClock): Bout = m.copy(clock = Some(clock))

    override def forfeit(m: Bout): Option[Forfeit] = m.forfeit

    override def withForfeit(m: Bout, f: Forfeit): Bout = m.copy(forfeit = Some(f))

    /** What a record of a fight would carry: how it ended and when, and each corner's points and knockdowns. */
    def scores(m: Bout, corner: Corner): Map[String, ujson.Value] =
        Map(
          "method" -> m.method.map(ujson.Str(_)).getOrElse(ujson.Null),
          "rounds" -> ujson.Num(m.rounds.size),
          "points" -> ujson.Num(m.points(corner.side)),
          "knockdowns" -> ujson.Num(m.knockdownsScored(corner.side)),
          "corner" -> ujson.Str(corner.side.toString),
          "score" -> ujson.Num(m.score(corner.side))
        )

    /** "<strong>Iron Mike</strong> knocked out <strong>Glass Joe</strong> in round 4." — who won, how, and when or by
      * how much. Each corner by its fighter, since the fighters are who boxed; by the player's nickname for a bout
      * stored before fighters' names were kept.
      */
    override def summary(m: Bout): Option[String] =
        Option.when(m.isOver) {
            def who(c: Corner) = ResultText.name(c.fighterName.orElse(c.nickname), s"${c.side} corner")
            def rounds(n: Int) = if (n == 1) "1 round" else s"$n rounds"
            val fought = m.rounds.size
            (m.winner, m.corners.find(c => !m.winner.contains(c))) match {
                case (Some(w), Some(l)) if m.isForfeited && fought == 0 =>
                    s"${who(w)} won by forfeit: ${who(l)} ran out of time before the first round."
                case (Some(w), Some(l)) if m.isForfeited =>
                    s"${who(w)} won by forfeit: ${who(l)} ran out of time after ${rounds(fought)}."
                case (Some(w), Some(l)) if m.knockout.isDefined =>
                    s"${who(w)} knocked out ${who(l)} in round ${m.knockout.map(_.number).getOrElse(fought)}."
                case (Some(w), Some(l)) if m.isDecidedByLot =>
                    s"${who(w)} and ${who(l)} were level after an extra round, ${m.points(w.side)}–${m.points(l.side)}. " +
                        s"${who(w)} won the bout by lot."
                case (Some(w), Some(l)) if m.hasExtraRound =>
                    s"${who(w)} beat ${who(l)} on points in an extra round, ${m.points(w.side)}–${m.points(l.side)} " +
                        s"after ${rounds(fought)}."
                case (Some(w), Some(l)) =>
                    s"${who(w)} beat ${who(l)} on points, ${m.points(w.side)}–${m.points(l.side)} after ${rounds(fought)}."
                case _ if m.isForfeited => "Both corners ran out of time. Nobody wins."
                case _ =>
                    val names = m.corners.map(who).mkString(" and ")
                    val each = m.corners.headOption.map(c => m.points(c.side)).getOrElse(0)
                    s"$names fought to a draw, $each–$each after ${rounds(fought)}."
            }
        }

    def create(request: Protocol.CreateGameRequest, now: Instant): Either[String, Bout] =
        for {
            corners <- seat(request.players)
            rounds <- scheduledRounds(request)
        } yield Bout(
          matchId = request.matchId,
          corners = corners,
          scheduledRounds = rounds,
          plans = Nil,
          isPublic = request.isPublic,
          isCompleted = false,
          createdAt = now,
          moveCallbackUrl = request.moveCallbackUrl,
          resultsCallbackUrl = request.resultsCallbackUrl,
          gameDisplayName = request.gameDisplayName,
          description = request.description,
          canTie = Protocol.canTie(request)
        )

    // Stored as JSON, as rock-paper-scissors stores its matches: the whole bout is one attribute.
    given ReadWriter[Side] = upickle.default.readwriter[String].bimap(_.toString, s => Side.valueOf(s))
    given ReadWriter[Instant] = upickle.default.readwriter[String].bimap(_.toString, Instant.parse)
    given ReadWriter[Corner] = macroRW
    given ReadWriter[Plan] = macroRW
    given ReadWriter[Bout] = macroRW
}
