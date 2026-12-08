package com.vivi.engine

import java.time.Instant
import scala.util.control.NonFatal
import Protocol._

/** What a successful move produced, for the caller to answer with and for the callbacks that report it.
  *
  * `turn` is the record the move just wrote — when it was made and when the mover's clock started for it. `next` is who
  * the move callback names, and `isFinished` means this move ended the match.
  */
/* `message` is what the mover wrote with the move, cleaned: sent on to matchmaker with the move, and never stored. */
case class MoveApplied[M, S, T](
    state: M,
    moved: S,
    turn: T,
    next: List[S],
    isFinished: Boolean,
    message: Option[String] = None
)

/** A match as it stands once a read has recorded what it found — a turn that had run out ([[GameEngine.current]]), or a
  * player opening the board ([[GameEngine.opened]]). `isChanged` is whether this read is what recorded it, which is
  * what decides whether anybody watching is told.
  */
case class Settled[M](state: M, isChanged: Boolean)

/* What one attempt at recording matchmaker's forfeit decided: the match as it then stood, whether this attempt changed
 * it, and whether the change overrode an ending by play. */
private case class ForfeitDecided[M](settled: Settled[M], isOverridingPlay: Boolean)

/** The four exchanges of `interaction-design.txt` from an engine's side, for any [[Game]], and matchmaker's word that
  * it has ended a match by forfeit ([[forfeit]]).
  *
  * Knows nothing about HTTP — an engine's `Routes` is what turns requests into these calls — and nothing about where
  * matches are kept or how matchmaker is reached, which is what lets a whole match be played through in a test with a
  * map and a recorder. What a move *is* belongs to the game: each engine decides its own moves through [[applyMove]].
  *
  * @param baseUrl
  *   the engine's own public base url, which is what the urls handed back to matchmaker in step 1 are built from. The
  *   engine cannot infer it: behind API Gateway the request's host is the gateway's, and matchmaker must be given a url
  *   that it and the players can actually reach.
  * @param announce
  *   called once with each new match, which is how the local server prints the play url and who is seated where.
  *
  * A live match (see [[Protocol.LiveTerms]]) differs in two ways, both kept here rather than in any game: no move is
  * reported to matchmaker, and its [[TurnClock]] is enforced. A player's clock starts only once they have opened the
  * board, which [[opened]] records. There is no timer to enforce it with — an engine runs only when asked something —
  * so a turn that has run out is noticed by the first request to look at the match: a read of any kind, matchmaker's
  * status call, or the late move itself. The play page counts down and asks again the moment its clock reaches nothing,
  * which is what makes "the first request" arrive on time while anybody is watching.
  *
  * A match that is not live has matchmaker's time limit instead, and when that runs out matchmaker ends the match and
  * tells the engine ([[forfeit]]). The engine stores it beside where a clock would be, and every game reads the two
  * alike, through [[Forfeit.of]].
  *
  * A move may carry what its player wrote with it, which goes to matchmaker in the move callback for the mail about the
  * move. [[MoveMessage]] says how an engine offers it.
  */
class GameEngine[M <: MatchLike, S <: SeatLike, T <: TurnLike](
    game: Game[M, S, T],
    store: MatchStore[M],
    matchmaker: Matchmaker,
    baseUrl: String,
    now: () => Instant = () => Instant.now(),
    announce: M => Unit = (_: M) => ()
) {

    private val base = baseUrl.stripSuffix("/")

    /** Step 1: create a game. The urls handed back are where matchmaker checks status, where the players play, and —
      * for a public game — where anyone may watch.
      *
      * One play url serves every player: it names the match and nothing else, and the engine works out whose seat it is
      * from whoever signed in. So matchmaker can hand the same url to everyone in the match, and a url that leaks is
      * not a seat that leaks — which matters all the more in a game where a seat is also the right to see a move the
      * other player cannot.
      *
      * Matchmaker chooses the match id and keeps it across attempts, so a create whose answer was lost on the way back
      * is sent again with the same id. That repeat is answered as the first create was, with the stored match's urls,
      * and changes nothing. A create for a stored id that names different players is a second match claiming the first
      * one's id, and is refused.
      */
    def createGame(request: CreateGameRequest): Either[Refusal, CreateGameResponse] =
        (for {
            clock <- TurnClock.of(request)
            made <- game.create(request, now())
        } yield clock.fold(made)(game.withClock(made, _))) match {
            case Left(why) => Left(Refusal.Invalid(why))
            case Right(created) =>
                try {
                    store.create(created)
                    announce(created)
                    Right(responseFor(created))
                } catch {
                    case _: ConcurrentModification =>
                        store.get(created.matchId) match {
                            case Some(stored) if hasSameSeats(stored, request) => Right(responseFor(stored))
                            case Some(_) =>
                                Left(Refusal.Conflict(ErrorText.matches.otherPlayers))
                            // Gone between the failed create and this read: cancelled in the meantime.
                            case None => Left(Refusal.Conflict(ErrorText.matches.removed))
                        }
                }
        }

    private def responseFor(m: M): CreateGameResponse =
        CreateGameResponse(
          statusUrl = s"$base/matches/${m.matchId}/status",
          playUrl = playUrl(m),
          publicUrl = Option.when(m.isPublic)(s"$base/matches/${m.matchId}/board"),
          cancelUrl = Some(s"$base/matches/${m.matchId}/cancel"),
          forfeitUrl = Some(s"$base/matches/${m.matchId}/forfeit")
        )

    /** Whether a stored match seats exactly the players `request` names: the same create sent again. */
    private def hasSameSeats(stored: M, request: CreateGameRequest): Boolean =
        game.seats(stored).map(s => (s.participantId, s.cognitoId)).toSet ==
            request.players.map(p => (p.participantId, p.cognitoId)).toSet

    def playUrl(m: M): String = s"$base/matches/${m.matchId}/play"

    /** Matchmaker has cancelled match `matchId`: it will never be played or archived, and is dropped. Answered the same
      * whether or not there was anything to drop, so that matchmaker retrying a cancel it did not hear answered is
      * harmless.
      */
    def cancel(matchId: String): Unit = store.delete(matchId)

    /** Matchmaker has ended match `matchId` by forfeit: `lost` are the seats whose time limit ran out, and every other
      * seat won. The engine's copy is brought into line — the forfeit stored and the match marked complete — so that
      * its pages show the end and refuse any later move.
      *
      * It is not archived here. Matchmaker refuses the archive of a match whose forfeit it has not yet heard the engine
      * acknowledge, so that a copy that ended by play is never the one archived, and once this call has answered it
      * prompts the archive through the status route ([[archiveIfFinished]]).
      *
      * Recorded through `store.modify`, so a forfeit and a move cannot both land, and decided again against the latest
      * copy. `None` for a match not held here — never created, or cancelled. Because of the refusal above, the engine
      * cannot have archived and dropped a match matchmaker has forfeited before hearing so. A match already ended by a
      * forfeit, matchmaker's or its own clock's, is answered as it stands: a repeat, which matchmaker's at-least-once
      * delivery makes ordinary.
      *
      * A match that ended by play is overridden on purpose. Matchmaker checks the engine's status before it forfeits,
      * so a match can only have ended by play if a move landed after that check, and matchmaker's forfeit is the
      * record: its results, ratings and mail have gone out. That is logged, with the match id.
      *
      * No results callback is sent: matchmaker has the results already.
      */
    def forfeit(matchId: String, lost: List[Long]): Either[Refusal, Option[Settled[M]]] =
        if (lost.isEmpty) Left(Refusal.Invalid(ErrorText.matches.forfeitNamesNobody))
        else {
            val decided = store.modify(matchId) { latest =>
                val seated = game.seats(latest).map(_.participantId).toSet
                if (!lost.forall(seated)) (None, Left(Refusal.Invalid(ErrorText.matches.forfeitStranger)))
                else if (Forfeit.of(game.forfeit(latest), game.clock(latest)).isDefined)
                    (None, Right(ForfeitDecided(Settled(latest, isChanged = false), isOverridingPlay = false)))
                else {
                    val ended = game.markCompleted(game.withForfeit(latest, Forfeit(lost.distinct)))
                    (
                      Some(ended),
                      Right(ForfeitDecided(Settled(ended, isChanged = true), isOverridingPlay = game.isOver(latest)))
                    )
                }
            }
            decided match {
                case None                => Right(None)
                case Some(Left(refusal)) => Left(refusal)
                case Some(Right(d)) =>
                    if (d.isOverridingPlay)
                        Log.note(
                          s"match '$matchId' had ended by play when matchmaker's forfeit arrived; the forfeit stands"
                        )
                    Right(Some(d.settled))
            }
        }

    private def isForfeited(m: M): Boolean = Forfeit.of(game.forfeit(m), game.clock(m)).isDefined

    /** The match as it stands now, with any turn that has run out recorded. `archived` is a request's word that the
      * match has been archived, which reads the archive first — see [[MatchStore.getArchived]].
      */
    def read(matchId: String, archived: Boolean = false): Either[Refusal, M] = current(matchId, archived).map(_.state)

    /** The match as it stands now: if this is a live match whose pending turn has run out, the forfeit is recorded —
      * atomically, so that it and a move racing it cannot both land — and the result reported to matchmaker.
      *
      * The answer says whether this call is what recorded it, because that is news to whoever else is watching the
      * match, and telling them is the caller's: see `EngineRoutes`.
      */
    def current(matchId: String, archived: Boolean = false): Either[Refusal, Settled[M]] = {
        // The time is asked for only of a live match: nothing else depends on it.
        lazy val at = now()
        (if (archived) store.getArchived(matchId) else store.get(matchId)) match {
            case None => Left(Refusal.NotFound(ErrorText.matches.notFound))
            case Some(m) if game.clock(m).isEmpty || timedOut(m, at).isEmpty => Right(Settled(m, isChanged = false))
            case Some(_) =>
                store
                    .modify(matchId) { latest =>
                        // Decided again against the stored match: a move may have landed since the read above,
                        // and a request racing this one may have recorded the same forfeit already.
                        timedOut(latest, at) match {
                            case Some(ended) => (Some(ended), Settled(ended, isChanged = true))
                            case None        => (None, Settled(latest, isChanged = false))
                        }
                    }
                    .toRight(Refusal.NotFound(ErrorText.matches.notFound))
                    .map { settled =>
                        if (settled.isChanged) reportResults(settled.state)
                        settled
                    }
        }
    }

    /** The match ended by its clock, if it is a live match in which some pending seat has run out of time at `at`.
      *
      * The match ended the moment the first clock ran out, however much later this is noticed — nothing runs to notice
      * it sooner. So the seat whose deadline came first loses, and every other seat wins: one whose clock ran out after
      * that moment, one still running, and one that has not started because its player has not opened the board. Two
      * seats that ran out at the same instant both lose.
      */
    private def timedOut(m: M, at: Instant): Option[M] =
        for {
            clock <- game.clock(m)
            if !game.isOver(m)
            due = game.pending(m).flatMap(seat => deadlineOf(m = m, clock = clock, seat = seat).map(seat -> _))
            first <- due.map(_._2).minOption
            if !at.isBefore(first)
            late = due.collect { case (seat, d) if d == first => seat }
        } yield game.markCompleted(game.withClock(m, clock.copy(timedOut = late.map(_.participantId))))

    /** When a seat's clock runs out on the turn now being played; `None` while its player has not opened the board. */
    private def deadlineOf(m: M, clock: TurnClock, seat: S): Option[Instant] =
        clock.deadlineFor(
          participantId = seat.participantId,
          turnStartedAt = game.clockStartedAt(m),
          turns = game.turns(m)
        )

    /** A seated player has opened the board of match `matchId`: in a live match, the moment their clock may start.
      *
      * Recorded once, the first time, atomically with any other change; a match that is not live, is over, or has seen
      * this player already is answered as it stands. Like [[current]], the answer says whether this call recorded it,
      * since a clock starting is news to the other players watching.
      */
    def opened(matchId: String, seat: S): Either[Refusal, Settled[M]] = {
        lazy val at = now()
        def opening(m: M): Option[M] =
            for {
                clock <- game.clock(m)
                if !game.isOver(m) && !clock.hasOpened(seat.participantId)
            } yield game.withClock(m, clock.opening(seat.participantId, at))

        store.get(matchId) match {
            case None                          => Left(Refusal.NotFound(ErrorText.matches.notFound))
            case Some(m) if opening(m).isEmpty => Right(Settled(m, isChanged = false))
            case Some(_) =>
                store
                    .modify(matchId) { latest =>
                        opening(latest) match {
                            case Some(seen) => (Some(seen), Settled(seen, isChanged = true))
                            case None       => (None, Settled(latest, isChanged = false))
                        }
                    }
                    .toRight(Refusal.NotFound(ErrorText.matches.notFound))
        }
    }

    /** The clock of a live match as its play page shows it, as of now; `None` for a match that is not live. */
    def clockView(m: M): Option[ClockView] =
        game.clock(m).map { clock =>
            val over = game.isOver(m)
            val waiting = if (over) Set.empty[Long] else game.pending(m).map(_.participantId).toSet
            // Every seat under a chess clock, whose budget is worth showing running or not; only the seats being
            // waited on under a per-turn clock, since everyone else's next turn will get the whole limit anyway.
            val shown =
                if (over) Nil
                else if (clock.kind == ClockKind.Total) game.seats(m)
                else game.seats(m).filter(s => waiting(s.participantId))
            lazy val at = now()
            def millis(d: java.time.Duration) = math.max(0L, d.toMillis)
            ClockView(
              limitSeconds = clock.limitSeconds,
              kind = clock.kind.code,
              seats = shown.map { seat =>
                  val id = seat.participantId
                  val started = Option.when(waiting(id))(clock.startedFor(id, game.clockStartedAt(m))).flatten
                  val deadline = Option.when(waiting(id))(deadlineOf(m = m, clock = clock, seat = seat)).flatten
                  SeatClock(
                    participantId = id,
                    isWaiting = waiting(id),
                    isRunning = deadline.isDefined,
                    startedAt = started,
                    remainingMillis = deadline
                        .map(d => millis(java.time.Duration.between(at, d)))
                        .orElse(
                          Option.when(clock.kind == ClockKind.Total)(millis(clock.allowance(id, game.turns(m))))
                        )
                  )
              },
              timedOut = clock.timedOut
            )
        }

    /** The signed-in player's seat in this match.
      *
      * Not found is a 403 rather than a 404: the caller is somebody, just not somebody playing this match, and a
      * spectator asking for a player's view is refused rather than told the match does not exist.
      */
    def seatOf(m: M, cognitoId: String): Either[Refusal, S] =
        game
            .seats(m)
            .find(_.cognitoId == cognitoId)
            .toRight(Refusal.NotYours(ErrorText.matches.noSeat(game.seatName)))

    /** Step 4's other half: what matchmaker asks for when a participant hits refresh.
      *
      * Every seat the game says is pending is reported so — one in a game of turns, both at once in a game where nobody
      * waits — and `prevMoveAt` is when the clock started for them, which matchmaker turns into a deadline using the
      * match's own time limit.
      *
      * `since` is the last turn matchmaker has recorded; the moves made after it come back in `turns`. That is how a
      * chess-clock limit is charged — matchmaker needs every move's cost, not just the current one — and it is also how
      * a move callback that was lost is recovered as more than a corrected deadline.
      */
    def status(matchId: String, since: Option[Instant] = None): Either[Refusal, GameStatusResponse] =
        read(matchId).map(statusOf(_, since))

    /** [[status]], of a match already in hand. */
    def statusOf(m: M, since: Option[Instant] = None): GameStatusResponse = {
        val over = game.isOver(m)
        val pending = game.pending(m).map(_.participantId).toSet
        GameStatusResponse(
          isCompleted = over,
          participants = game.seats(m).map { seat =>
              EngineParticipantStatus(
                participantId = seat.participantId,
                isPending = pending.contains(seat.participantId),
                isCompleted = over,
                prevMoveAt = Some(game.clockStartedAt(m))
              )
          },
          // Strictly after `since`, so the turn matchmaker already has is not sent again — it
          // would be discarded there anyway, and the point of asking is to send what was missed.
          // No `since` means the whole game, which is what a matchmaker with nothing recorded for
          // this match is asking for.
          turns = engineTurns(game.turns(m).filter(t => since.forall(at => t.takenAt.isAfter(at)))),
          sequence = Some(game.sequence(m)),
          results = Option.when(over)(resultsOf(m).copy(turns = None))
        )
    }

    /** A player's move, decided by `decide` against the stored match — atomically, so that two players moving at once
      * cannot both be told they were first — and then, having committed, reported to matchmaker.
      *
      * `decide` is given the match, the caller's seat in it and the time of the move, and answers with the match as the
      * move leaves it and the record of the move, or why the move is refused. It must decide and nothing else: the
      * store may run it more than once under contention, which is the whole point of re-reading.
      *
      * The callbacks are made after the write rather than inside it, since a callback is not something to make twice.
      * The cost is that a crash between the two leaves matchmaker behind, which is exactly what its `refresh` exists to
      * repair — step 4 is the engine's permission to be imperfect here.
      *
      * In a live match, a move made once the turn has run out is refused with [[Refusal.TimedOut]], and the forfeit it
      * found is recorded in its place — in the same write, so that a move and the clock cannot both win. A move on a
      * match matchmaker has ended by forfeit ([[forfeit]]) is refused with [[ErrorText.matches.forfeited]].
      *
      * `message` is what the player wrote with the move, from a page that offers it ([[MoveMessage]]). It is not part
      * of the match: `decide` never sees it and the store never keeps it. It goes to matchmaker in the move callback,
      * cleaned and capped, and so not in a live match, which sends none.
      */
    def applyMove(matchId: String, cognitoId: String, message: Option[String] = None)(
        decide: (M, S, Instant) => Either[Refusal, (M, T)]
    ): Either[Refusal, MoveApplied[M, S, T]] = {
        val at = now()

        def attempt(stored: M): (Option[M], Either[Refusal, MoveApplied[M, S, T]]) = {
            val decision =
                for {
                    seat <- seatOf(stored, cognitoId)
                    // A move is made from the board, so a mover who had not been seen to open it has now.
                    current = game
                        .clock(stored)
                        .fold(stored)(c => game.withClock(stored, c.opening(seat.participantId, at)))
                    decided <- decide(current, seat, at)
                } yield {
                    val (played, turn) = decided
                    val finished = game.isOver(played)
                    val settled = if (finished) game.markCompleted(played) else played
                    MoveApplied(
                      state = settled,
                      moved = seat,
                      turn = turn,
                      next = next(before = current, after = settled, mover = seat),
                      isFinished = finished,
                      message = MoveMessage.clean(message)
                    )
                }

            decision match {
                case Right(applied) => (Some(applied.state), Right(applied))
                case Left(refusal)  => (None, Left(refusal))
            }
        }

        val outcome = store.modify(matchId) { current =>
            // Matchmaker ended it by forfeit: refused before the game decides anything, and in words of its own,
            // since a game's "match is over" would not say why.
            if (game.forfeit(current).isDefined) (None, Left(Refusal.Conflict(ErrorText.matches.forfeited)))
            else
                timedOut(current, at) match {
                    case Some(ended) =>
                        (
                          Some(ended),
                          Left(Refusal.TimedOut(ErrorText.clock.ranOut))
                        )
                    case None => attempt(current)
                }
        }

        outcome.toRight(Refusal.NotFound(ErrorText.matches.notFound)).flatten match {
            case Right(applied) =>
                notify(applied)
                Right(applied)
            case Left(refusal: Refusal.TimedOut) =>
                // Read back rather than carried out of the write: the match is over, so nothing can have
                // changed it since, and the results are what the forfeit owes matchmaker.
                store.get(matchId).foreach(reportResults)
                Left(refusal)
            case Left(refusal) => Left(refusal)
        }
    }

    /** Who a move callback names, from the pending seats before the move and after it.
      *
      * Matchmaker clears the mover, makes everyone named pending from the move, and leaves everyone else alone. So a
      * seat is named when it has to be for matchmaker to arrive at the game's own answer: the mover, if it is to move
      * again; a seat that was not waiting before; and a seat whose clock has started again. A seat that was already
      * waiting, on a clock that has not restarted, keeps it by not being named.
      *
      * That is the next player in a game of turns, nobody on the first throw of a simultaneous game, and both corners
      * when a round resolves and the next begins. It is decided from the pending lists and the clock rather than from
      * the clock alone, since on a clock that does not move — as in a test — a move made at the instant the match was
      * created would otherwise look like one that restarted everybody's.
      */
    private def next(before: M, after: M, mover: S): List[S] = {
        val waiting = game.pending(before).map(_.participantId).toSet
        val restarted = game.clockStartedAt(after) != game.clockStartedAt(before)
        game
            .pending(after)
            .filter(s => s.participantId == mover.participantId || !waiting.contains(s.participantId) || restarted)
    }

    /** Steps 2 and 3, in that order: every move is reported, and the move that ends the match is followed by the
      * results.
      *
      * The move callback is sent for the last move too — with nobody in `next` — since matchmaker clears the mover's
      * pending flag from it, and the results callback that follows completes every seat.
      *
      * Neither callback may fail the move. It is committed by the time they are sent, so a failure that escaped here
      * would answer the player with a 500 for a move that stands — and their retry would then be refused. A lost
      * callback is what matchmaker's `refresh` repairs, so each is logged and dropped on its own: the results must
      * still be sent when the move before them could not be.
      *
      * A live match reports no moves at all, whatever url it was given: its turns are the engine's to run, and
      * matchmaker hears about it once it is over. The url is kept all the same, since boxing finds matchmaker by it.
      */
    private def notify(applied: MoveApplied[M, S, T]): Unit = {
        val m = applied.state
        val clock = game.clockStartedAt(m)

        m.moveCallbackUrl.filter(_ => game.clock(m).isEmpty).foreach { url =>
            bestEffort(s"reporting a move in match '${m.matchId}'")(
              matchmaker.recordMove(
                url,
                MoveNotification(
                  participantId = applied.moved.participantId,
                  next = applied.next.map(_.participantId),
                  takenAt = applied.turn.takenAt,
                  startedAt = applied.turn.startedAt,
                  // The whole of who is to move now, numbered: what lets matchmaker ignore this callback
                  // if it lands after a later one. See `Protocol.MoveState`.
                  state =
                      Some(MoveState(game.sequence(m), game.pending(m).map(s => PendingSeat(s.participantId, clock)))),
                  message = applied.message
                )
              )
            )
        }

        if (applied.isFinished) reportResults(m)
    }

    /** Step 3, for a match that has just ended — by a move, or by its clock — and then its archive.
      *
      * In that order, and the archive only after the results have been sent: matchmaker archives only a match it knows
      * is over. A results callback that failed leaves the archive refused too, and both are repaired later — the
      * results by matchmaker's refresh, the archive by [[archiveIfFinished]] when matchmaker next asks for the status.
      */
    private def reportResults(m: M): Unit = {
        m.resultsCallbackUrl.foreach(url =>
            bestEffort(s"reporting the result of match '${m.matchId}'")(matchmaker.recordResults(url, resultsOf(m)))
        )
        ArchivingMatchStore.bestEffort(m.matchId)(store.finished(m.matchId))
    }

    /** Archives `m` if it is over and still has a live copy here — for a status call, which is how matchmaker prompts
      * an engine whose archiving failed when the match ended. Nothing, for a match still being played or already
      * archived.
      */
    def archiveIfFinished(m: M): Unit =
        if (game.isOver(m)) ArchivingMatchStore.bestEffort(m.matchId)(store.finished(m.matchId))

    private def bestEffort(what: String)(call: => Unit): Unit =
        try call
        catch { case NonFatal(e) => Log.failure(e, what) }

    /** The finished match as matchmaker records it: rank 1 for the winner and 2 for the loser, or rank 1 for both in a
      * draw, which is what a rank means when nobody placed above anyone else — unless the game ranks its seats itself
      * ([[Game.rank]]).
      *
      * Every seat's scores carry its `outcome` (win/loss/draw), and whatever else the game keeps about it. A match
      * ended by forfeit — its clock's or matchmaker's — is a forfeit on every seat, as matchmaker records its own.
      */
    def resultsOf(m: M): MatchResults = {
        val forfeit = isForfeited(m)
        MatchResults(
          results = game.seats(m).map { seat =>
              val outcome = game.outcome(m, seat)
              ResultEntry(
                participantId = seat.participantId,
                rank = game.rank(m, seat).getOrElse(if (outcome == Outcome.Loss) 2 else 1),
                scores = Map("outcome" -> ujson.Str(outcome.label)) ++ game.scores(m, seat),
                isWinner = outcome == Outcome.Win,
                isForfeit = forfeit
              )
          },
          // Every turn, so that matchmaker records them with the results rather than relying on each
          // move callback having arrived. See `Protocol.MatchResults`.
          turns = Some(engineTurns(game.turns(m))),
          summary = game.summary(m)
        )
    }

    private def engineTurns(turns: List[T]): List[EngineTurn] =
        turns
            .sortBy(_.takenAt)
            .map(t => EngineTurn(participantId = t.participantId, takenAt = t.takenAt, startedAt = Some(t.startedAt)))
}
