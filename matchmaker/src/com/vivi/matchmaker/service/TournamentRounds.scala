package com.vivi.matchmaker.service

import com.vivi.matchmaker.ErrorText
import cats.effect.IO
import cats.syntax.all._
import java.time.{Duration, Instant}
import com.vivi.matchmaker.engine.GameEngineError
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.notify.Notifications
import com.vivi.matchmaker.model.tournament.{
    Clock,
    Draw,
    Env,
    MatchClock,
    MultipleEntries,
    RoleBidding,
    Tournament as Progress,
    TournamentDesign,
    TournamentGame,
    TournamentState
}
import com.vivi.matchmaker.model.tournament.standard.SingleMatch
import com.vivi.matchmaker.persistence._
import com.vivi.matchmaker.persistence.TournamentStateRepo.Loaded

/** A tournament's rounds (`design/new-tournament-plan.md`, Phase 6): beginning each, its seats choosing their roles,
  * its matches being created and played, and the tournament advancing past what they finish.
  *
  * A tournament's matches are `match` rows from the moment their pools are formed, scheduled until a round takes them,
  * and their seats `participant` rows:
  *
  *   - A round is begun by its owner, or by its last match ending in a tournament with automatic rounds. Beginning it
  *     gives the next slot of each pool's schedule its round, settles who forfeits before play, and starts the first
  *     seat choosing where roles are to be chosen.
  *   - A match whose roles are settled is due, and is created by the call that made it due, when it is the only one,
  *     and from the ending queue (`MatchEndings.tournamentMatchDue`) otherwise, or when that fails: it begins under its
  *     own id, its seats rated as they are then, and its engine's game is made by
  *     [[GameEngineService.launchTournamentMatch]] with no transaction open across the call. An engine that could not
  *     be reached leaves it due under the same id, which the engine answers as the game it already made if it did.
  *   - A match's end reaches the tournament through `EndingService.settle`, which every ending passes through. Its
  *     results are its outcome, so recording it is reading it: the last match of a round completes the round, the
  *     tournament advances, and the round is marked complete once, which is when automatic rounds begin the next or the
  *     owner is mailed.
  *
  * Every change is one transaction that locks the tournament first and then whichever of its matches it touches, in
  * that order, so that two of them cannot deadlock. The game is read plainly, as a reference table.
  */
class TournamentRounds[T](
    sessionPool: SessionPool,
    engine: GameEngineService[T],
    endings: MatchEndings,
    notifications: Notifications = Notifications.disabled,
    now: () => Instant = () => Instant.now(),
    /* What settles a tie between bids for a role, and draws the roles nobody claimed. */
    draw: Draw = SecureDraw
)(using codec: TextCodec[T]) {

    /** How long after one Check round another is refused, so that a burst of presses is one check. */
    val checkInterval: Duration = Duration.ofMinutes(1)

    /** How long a begun match may go without its engine's game before Check round creates it again: longer than either
      * function creating it may run -- the ending function (`ending_timeout_s`, 15 minutes), or the API function, which
      * creates the one match a request makes due -- so that a creation still under way is never overtaken.
      */
    val relaunchAfter: Duration = Duration.ofMinutes(20)

    // ---- beginning a round -----------------------------------------------------------------

    /** The owner beginning the next round, for the tournament's round duration. Its matches whose roles are settled are
      * created at once -- in this call when there is only one ([[createDue]]), from the queue otherwise; the rest wait
      * on their seats' choices. The number of the round begun, or none if that finished the tournament.
      */
    def startRound(
        gameId: GameId,
        tournamentId: TournamentId,
        callerExternalId: String
    ): IO[Option[Int]] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    for {
                        caller <- requireCaller(repos, callerExternalId)
                        t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                        _ <- IO.raiseUnless(t.owner == caller.playerId)(
                          UnauthorizedError(ErrorText.round.startNotOwner)
                        )
                        _ <- IO.raiseUnless(t.status == TournamentStatus.Running)(
                          ConflictError(ErrorText.round.notUnderWayIs(t.status.label.toLowerCase))
                        )
                        begun <- begin(repos, t)
                    } yield begun
                }
            }
            .flatMap((round, due) => createDue(gameId = gameId, tournamentId = tournamentId, due = due).as(round))

    /** The next round of a tournament with automatic rounds, begun because its last finished — or its first, when it
      * starts, in the call that starts it. Nothing, if its owner has turned automatic rounds off, or the round being
      * played is not over. Its due matches are created as [[startRound]]'s are.
      */
    def autoStart(gameId: GameId, tournamentId: TournamentId): IO[Settlement] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    repos.tournaments.readForUpdate(gameId, tournamentId).flatMap {
                        case Some(t) if isAutoStartable(t) =>
                            repos.tournamentStates.isRoundComplete(gameId, tournamentId).flatMap { isComplete =>
                                if (isComplete) begin(repos, t).map(_._2)
                                else IO.pure(Nil)
                            }
                        case _ => IO.pure(Nil)
                    }
                }
            }
            .flatMap(due => createDue(gameId = gameId, tournamentId = tournamentId, due = due))
            .as(Settlement.Settled)

    /** Whether a tournament is running with automatic rounds on and has not been stopped. */
    private def isAutoStartable(t: Tournament): Boolean =
        t.status == TournamentStatus.Running && t.settings.isAutoStarted && !t.isStopped

    /** Begins the next round, under the tournament's lock, which the caller holds: advances the state past the last and
      * gives the next slot of every pool's schedule the new round, then seats each of its matches. The round's number
      * and the matches due to be created now. A tournament that advancing finishes is marked finished, and has no
      * round.
      */
    private def begin(
        repos: Repos,
        t: Tournament
    ): IO[(Option[Int], List[MatchId])] =
        for {
            _ <- IO.raiseWhen(t.isStopped)(ConflictError(ErrorText.round.stopped))
            game <- requireGame(repos, t.gameId)
            open <- requireOpenLoaded(repos, t)
            _ <- IO.raiseUnless(Progress.isRoundComplete(open.state))(
              ConflictError(ErrorText.round.unfinished)
            )
            env <- envFor(repos = repos, t = t, game = game, design = open.design)
            worked <- workedOut(repos = repos, t = t, open = open)(Progress.nextRound(_, env)._1)
            (loaded, next) = worked
            result <-
                if (next.isFinished) finish(repos = repos, t = t, loaded = loaded, state = next).as((None, Nil))
                else
                    for {
                        _ <- repos.tournamentStates.save(
                          game = t.gameId,
                          tournament = t.tournamentId,
                          before = loaded,
                          after = next
                        )
                        at = now()
                        _ <- repos.tournamentStates.beginRound(
                          game = t.gameId,
                          tournament = t.tournamentId,
                          round = next.round,
                          at = at,
                          deadline = t.settings.roundDuration.map(at.plus)
                        )
                        matches <- repos.tournamentMatches.listRound(
                          game = t.gameId,
                          tournament = t.tournamentId,
                          round = next.round
                        )
                        players <- repos.entrants.players(t.gameId, t.tournamentId)
                        seeds <- seedsIn(repos, t)
                        // What each entry stated as it entered, for its seats to start from: only in a bidding game.
                        stated <-
                            if (game.hasRoleBids) repos.entrants.preferences(t.gameId, t.tournamentId)
                            else IO.pure(Map.empty[EntrantId, List[RolePreference]])
                        seatedMatches <- matches.traverse(m =>
                            seat(
                              repos = repos,
                              game = game,
                              state = next,
                              players = players,
                              seeds = seeds,
                              stated = stated,
                              m = m,
                              at = at
                            )
                        )
                        // The round's stated rankings in one write rather than one per seat: none of these seats has
                        // one yet, since each is only now seated.
                        _ <- repos.tournamentMatches.insertPreferences(
                          game = t.gameId,
                          seats = seatedMatches.flatMap(_.ranked).map(s => (s.participantId, s.preferences))
                        )
                        // Likewise each match's status, but for those whose bids were settled as they were seated,
                        // which settling wrote.
                        _ <- repos.tournamentMatches.setStatuses(
                          game = t.gameId,
                          statuses = seatedMatches.flatMap(_.status)
                        )
                    } yield (Some(next.round), seatedMatches.flatMap(_.due))
        } yield result

    /* Each member's seed in the pool their match is in, for who keeps their seat when one player holds two. Read
     * again, now that the round's pools have their real ids; only the runs being played, which are the round's. */
    private def seedsIn(repos: Repos, t: Tournament): IO[Map[(Int, Long), Int]] =
        requireOpenLoaded(repos, t).map { loaded =>
            Progress.allPools(loaded.state.root).flatMap(p => p.members.map(m => (p.id, m.entrant) -> m.seedIn)).toMap
        }

    /** Seats a match of the round as it begins: the seats that forfeit before play — an entrant who has withdrawn, a
      * second entry of a player already seated, or a character with nobody to play it — and the first seat's turn to
      * choose. The match, if it is due to be created now.
      *
      * In a match whose roles are bid for, a seat whose entry has stated its preferences (`stated`, by entry) starts
      * with them, reduced to the roles this match hands out, and has answered; it may still change them until the roles
      * are settled. A match all of whose seats still playing have answered is settled at once. Those seats' rankings
      * are returned, not written, for the round to write together, and so is the status of a match not settled here.
      */
    private def seat(
        repos: Repos,
        game: Game,
        state: TournamentState,
        players: Map[EntrantId, Option[PlayerId]],
        seeds: Map[(Int, Long), Int],
        stated: Map[EntrantId, List[RolePreference]],
        m: TournamentMatch,
        at: Instant
    ): IO[TournamentRounds.Seated] = {
        val owners = m.seats.map(s => (s.entrantId.value, players.get(s.entrantId).flatten))
        val doubled = MultipleEntries.forfeits(owners.collect { case (e, Some(p)) =>
            (e, p.value, seeds.getOrElse((m.poolId, e), Int.MaxValue))
        })
        def forfeits(e: Long) = state.withdrawn(e) || doubled(e) || owners.exists((x, p) => x == e && p.isEmpty)
        val marked =
            m.seats.map(s => if (forfeits(s.entrantId.value)) s.copy(isForfeit = true, chooseOrder = None) else s)
        val allowed = allowedRoles(game, m.seats.size)
        val bids = game.roleBids.filter(_ => TournamentRounds.isBidding(game, marked))
        val settled =
            // Every seat of a match whose roles are bid for states its preferences at once, from now, unless its entry
            // already has.
            if (bids.isDefined)
                marked.map(s =>
                    if (!TournamentRounds.isAwaitingPreferences(s)) s
                    else
                        stated.get(s.entrantId) match {
                            case Some(preferences) =>
                                s.copy(
                                  chooseStartedAt = Some(at),
                                  chosenAt = Some(at),
                                  preferences = preferences.filter(p => allowed.contains(p.gameRoleId))
                                )
                            case None => s.copy(chooseStartedAt = Some(at))
                        }
                )
            else TournamentRounds.settleChoices(seats = marked, allowed = allowed, at = at)
        val status = TournamentRounds.statusOf(settled, game.requiredSeats)
        for {
            _ <- settled.filterNot(m.seats.contains).traverse_(repos.tournamentMatches.updateSeat(m.gameId, _))
            seated <- bids match {
                // Settling writes the match's status itself.
                case Some(b)
                    if status == TournamentMatchStatus.Choosing &&
                        TournamentRounds.awaitingPreferences(settled).isEmpty =>
                    settleBids(repos = repos, game = game, tm = m.copy(seats = settled), bids = b).map(settledTo =>
                        TournamentRounds.Seated(
                          due = Option.when(settledTo == TournamentMatchStatus.Due)(m.matchId).toList,
                          ranked = Nil,
                          status = None
                        )
                    )
                case _ =>
                    IO.pure(
                      TournamentRounds.Seated(
                        due = Option.when(status == TournamentMatchStatus.Due)(m.matchId).toList,
                        ranked = settled
                            .filter(s => s.chosenAt.contains(at) && s.gameRoleId.isEmpty && s.preferences.nonEmpty),
                        status = Some(m.matchId -> status)
                      )
                    )
            }
        } yield seated
    }

    // ---- choosing roles --------------------------------------------------------------------

    /** The seat whose turn it is choosing its role. The last seat left to choose is given the last role left; a match
      * whose roles are then all settled is due, and created in this call ([[createDue]]).
      */
    def chooseRole(
        gameId: GameId,
        tournamentId: TournamentId,
        matchId: MatchId,
        role: GameRoleId,
        callerExternalId: String
    ): IO[TournamentMatchView] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    for {
                        caller <- requireCaller(repos, callerExternalId)
                        t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                        tm <- requireMatchForUpdate(repos = repos, t = t, matchId = matchId)
                        _ <- IO.raiseUnless(tm.status == TournamentMatchStatus.Choosing)(
                          ConflictError(ErrorText.round.notChoosingRoles)
                        )
                        game <- requireGame(repos, gameId)
                        _ <- IO.raiseWhen(TournamentRounds.isBidding(game, tm.seats))(
                          ConflictError(ErrorText.round.useBids)
                        )
                        // Only the match's seats', not every entry's: this is read under the tournament's lock.
                        players <- repos.entrants.playersOf(gameId, tournamentId, tm.seats.map(_.entrantId))
                        turn = TournamentRounds.nextChooser(tm.seats)
                        seat <- turn match {
                            case Some(s) if players.get(s.entrantId).flatten.contains(caller.playerId) => IO.pure(s)
                            case _ =>
                                IO.raiseError(UnauthorizedError(ErrorText.round.notYourChoice))
                        }
                        allowed = allowedRoles(game, tm.seats.size)
                        taken = tm.seats.flatMap(_.gameRoleId).toSet
                        _ <- IO.raiseUnless(allowed.contains(role) && !taken(role))(
                          ValidationError(ErrorText.round.roleTaken)
                        )
                        at = now()
                        picked = tm.seats.map(s =>
                            if (s.entrantId == seat.entrantId) s.copy(gameRoleId = Some(role), chosenAt = Some(at))
                            else s
                        )
                        settled = TournamentRounds.settleChoices(seats = picked, allowed = allowed, at = at)
                        _ <- settled
                            .filterNot(tm.seats.contains)
                            .traverse_(repos.tournamentMatches.updateSeat(gameId, _))
                        status = TournamentRounds.statusOf(settled, game.requiredSeats)
                        _ <- repos.tournamentMatches.setStatus(game = gameId, id = matchId, to = status)
                    } yield tm.copy(seats = settled, status = status)
                }
            }
            .flatTap(chosen =>
                IO.whenA(chosen.status == TournamentMatchStatus.Due)(
                  createDue(gameId = gameId, tournamentId = tournamentId, due = List(matchId))
                )
            )
            .map(TournamentService.view)

    /** A seat stating its preferences for the roles of a match whose roles are bid for: its ranking of them, best
      * first, and its bid on any it ranks, an empty list being no preference. It may send them again, as often as it
      * likes, while the match is still choosing; each answer replaces the last whole.
      *
      * Under the tournament's lock and then the match's, as [[chooseRole]], and checked against the seats as read under
      * them: the match must be bidding and still choosing, the caller must hold a seat still without a role, every role
      * must be one the match hands out and ranked once, every bid within the game's range, and the bids must follow the
      * ranking -- no role may carry a better bid than one ranked above it, so that a ranked role with no bid comes
      * after every role with one.
      *
      * The last seat still to answer settles the roles with its first answer, in the same transaction
      * ([[RoleBidding.resolve]]): a change by a seat that had answered never does, since the match would be settled if
      * every seat had. A change that loses that race finds the match no longer choosing and is refused, never lost. A
      * match then due is created in this call ([[createDue]]). The answer is the seat's preferences as saved.
      */
    def statePreferences(
        gameId: GameId,
        tournamentId: TournamentId,
        matchId: MatchId,
        preferences: List[RolePreference],
        callerExternalId: String
    ): IO[SeatPreferences] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    for {
                        caller <- requireCaller(repos, callerExternalId)
                        t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                        tm <- requireMatchForUpdate(repos = repos, t = t, matchId = matchId)
                        game <- requireGame(repos, gameId)
                        bids <- game.roleBids.filter(_ => TournamentRounds.isBidding(game, tm.seats)) match {
                            case Some(b) => IO.pure(b)
                            case None    => IO.raiseError(ConflictError(ErrorText.round.noBids))
                        }
                        _ <- IO.raiseUnless(tm.status == TournamentMatchStatus.Choosing)(
                          ConflictError(ErrorText.round.rolesSettled)
                        )
                        // Only the match's seats', not every entry's: this is read under the tournament's lock.
                        players <- repos.entrants.playersOf(gameId, tournamentId, tm.seats.map(_.entrantId))
                        seat <- tm.seats.find(s =>
                            s.gameRoleId.isEmpty && !s.isForfeit && s.chooseOrder.isDefined &&
                                players.get(s.entrantId).flatten.contains(caller.playerId)
                        ) match {
                            case Some(s) => IO.pure(s)
                            case None    => IO.raiseError(UnauthorizedError(ErrorText.round.notYourChoice))
                        }
                        _ <- TournamentRounds.checkPreferences(
                          game = game,
                          bids = bids,
                          allowed = allowedRoles(game, tm.seats.size),
                          preferences = preferences
                        )
                        at = now()
                        answered = seat.copy(chosenAt = Some(at), preferences = preferences)
                        _ <- repos.tournamentMatches.updateSeat(gameId, answered)
                        _ <- repos.tournamentMatches.replacePreferences(
                          game = gameId,
                          seat = seat.participantId,
                          preferences = preferences
                        )
                        seats = tm.seats.map(s => if (s.participantId == seat.participantId) answered else s)
                        isLast = seat.chosenAt.isEmpty && TournamentRounds.awaitingPreferences(seats).isEmpty
                        status <-
                            if (isLast) settleBids(repos = repos, game = game, tm = tm.copy(seats = seats), bids = bids)
                            else IO.pure(tm.status)
                    } yield status
                }
            }
            .flatMap(status =>
                IO.whenA(status == TournamentMatchStatus.Due)(
                  createDue(gameId = gameId, tournamentId = tournamentId, due = List(matchId))
                )
            )
            .as(SeatPreferences(matchId = matchId, preferences = preferences))

    /* Settles the roles of a match whose roles are bid for, from the preferences its seats stated, under the caller's
     * locks: every seat's role and price written, the rankings deleted, and the match due -- unless too few are left to
     * play, when it is due to be decided as it is created. The status it is left in. */
    private def settleBids(repos: Repos, game: Game, tm: TournamentMatch, bids: RoleBids): IO[TournamentMatchStatus] = {
        val resolved = RoleBidding.resolve(
          seats = tm.seats,
          allowed = TournamentGame.of(game).seatingRoles.take(tm.seats.size),
          bids = bids,
          draw = draw
        )
        val status = TournamentRounds.statusOf(resolved, game.requiredSeats)
        resolved
            .filterNot(s => tm.seats.exists(_.copy(preferences = Nil) == s))
            .traverse_(repos.tournamentMatches.updateSeat(tm.gameId, _)) *>
            repos.tournamentMatches.deletePreferences(tm.gameId, tm.matchId) *>
            repos.tournamentMatches.setStatus(game = tm.gameId, id = tm.matchId, to = status).as(status)
    }

    /** The roles a match of `seats` seats hands out: the game's required roles, then its recommended ones, as many as
      * there are seats.
      */
    private def allowedRoles(game: Game, seats: Int): List[GameRoleId] =
        TournamentGame.of(game).seatingRoles.take(seats).map(r => GameRoleId(r.id))

    /** Every seat whose turn it is to choose a role, across the caller's tournaments, with when their time runs out.
      * Its matches, their tournaments and their games are each read once for the whole list. In the games `games`
      * allows.
      */
    def choicesFor(callerExternalId: String, games: GameScope): IO[List[TournamentChoice]] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                caller <- requireCaller(repos, callerExternalId)
                waiting <- repos.tournamentMatches.choosingFor(player = caller.playerId, games = games)
                tournaments <- repos.tournaments.readFor(
                  waiting.map(tm => TournamentKey(tm.gameId, tm.tournamentId)).distinct
                )
                // The few games they are in, read plainly, as everywhere here: see requireGame.
                gamesById <- waiting
                    .map(_.gameId)
                    .distinct
                    .traverse(g => repos.games[T].read(g).map(_.map(g -> _)))
                    .map(_.flatten.toMap)
            } yield waiting.flatMap { tm =>
                for {
                    t <- tournaments.get(TournamentKey(tm.gameId, tm.tournamentId))
                    game <- gamesById.get(tm.gameId)
                } yield TournamentChoice(
                  gameId = tm.gameId,
                  tournamentId = tm.tournamentId,
                  tournamentName = t.name,
                  gameName = game.displayName,
                  matchId = tm.matchId,
                  chooseBy = TournamentRounds.chooseBy(t = t, game = game, tm = tm),
                  hasRoleBids = TournamentRounds.isBidding(game, tm.seats)
                )
            }
        }

    // ---- creating a match ------------------------------------------------------------------

    /** Creates a due match's engine game: begins it under its claim, its seats rated as they are now, then makes the
      * game with no transaction open. A match whose seats are too few to play once the forfeits are taken out is
      * decided there and then. Owed, and so tried again, if the engine could not be reached; anything not due is
      * settled already.
      */
    def createMatch(gameId: GameId, tournamentId: TournamentId, matchId: MatchId): IO[Settlement] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                prepared <- session.transaction.use(_ =>
                    prepare(repos = repos, gameId = gameId, tournamentId = tournamentId, matchId = matchId)
                )
                settled <- prepared match {
                    case Prepared.Nothing               => IO.pure(Settlement.Settled)
                    case Prepared.Decided(t, roundDone) => afterRecording(t, roundDone).as(Settlement.Settled)
                    case Prepared.Launch(saved, game, players, tiesAllowed) =>
                        engine
                            .launchTournamentMatch(
                              repos = repos,
                              saved = saved,
                              game = game,
                              players = players,
                              tiesAllowed = tiesAllowed,
                              undo = undo(repos = repos, gameId = gameId, matchId = matchId)
                            )
                            .attempt
                            .flatMap {
                                case Right(_) =>
                                    repos.tournamentMatches.created(gameId, matchId).as(Settlement.Settled)
                                case Left(e) =>
                                    createFailed(repos = repos, saved = saved, game = game, error = e)
                            }
                }
            } yield settled
        }

    /* Matches made due by a call that has committed and released its session: one is created now, and is queued only if
     * that is owed or fails; several are queued, so that no request waits on more than one engine. Run outside the
     * caller's `sessionPool.use`, because `createMatch` borrows a session of its own, and borrowing one while holding
     * another counts against the pool (see `MatchEndings.inline`). Never fails the caller, which has already committed.
     * A queued try racing this one is harmless: `createMatch` claims the match under its lock and acts only on one still
     * due, so the engine is asked once. */
    private def createDue(gameId: GameId, tournamentId: TournamentId, due: List[MatchId]): IO[Unit] =
        due match {
            case List(matchId) =>
                val queue = endings.tournamentMatchDue(gameId = gameId, tournamentId = tournamentId, matchId = matchId)
                createMatch(gameId = gameId, tournamentId = tournamentId, matchId = matchId).attempt.flatMap {
                    case Right(Settlement.Settled) => IO.unit
                    case Right(Settlement.Owed(_)) => queue
                    case Left(e) =>
                        IO.blocking(
                          System.err.println(
                            s"creating match ${matchId.value} of tournament ${tournamentId.value} failed: $e"
                          )
                        ) *> queue
                }
            case _ => due.traverse_(endings.tournamentMatchDue(gameId, tournamentId, _))
        }

    /* A failed try at creating a match, recorded where its owner and admins will see it, and mailed to them the first
     * time. Owed, and so tried again, until it has failed [[CreateFailure.maxTries]] times in a row; then settled, and
     * the owner's Check round is what tries again. Settled, with nothing recorded, if another try has claimed or
     * created the match since this one gave it back. */
    private def createFailed(repos: Repos, saved: Match, game: Game, error: Throwable): IO[Settlement] =
        repos.tournamentMatches
            .createFailed(
              game = game.gameId,
              id = saved.matchId,
              at = now(),
              // What the owner reads, said plainly: the exception goes to the log, in the settlement's reason.
              error = error match {
                  case _: GameEngineError => ErrorText.round.engineFailed
                  case _                  => ErrorText.round.failedHere
              }
            )
            .flatTap(tries =>
                IO.whenA(tries.contains(1))(
                  repos.tournaments
                      .read(game.gameId, saved.tournamentId)
                      .flatMap(
                        _.traverse_(t => notifications.matchNotCreated(repos = repos, tournament = t, game = game))
                      )
                )
            )
            .map {
                case None => Settlement.Settled
                case Some(tries) =>
                    val why = s"its engine could not create it: $error"
                    if (tries >= CreateFailure.maxTries) {
                        System.err.println(s"$why; $tries tries have failed, so it waits on its owner's Check round")
                        Settlement.Settled
                    } else Settlement.Owed(why)
            }

    private enum Prepared {
        case Nothing
        case Decided(t: Tournament, roundDone: Option[Int])
        case Launch(
            saved: Match,
            game: Game,
            players: List[com.vivi.matchmaker.engine.EnginePlayer],
            canTie: Boolean
        )
    }

    private def prepare(
        repos: Repos,
        gameId: GameId,
        tournamentId: TournamentId,
        matchId: MatchId
    ): IO[Prepared] =
        repos.tournaments.readForUpdate(gameId, tournamentId).flatMap {
            case None => IO.pure(Prepared.Nothing)
            case Some(t) =>
                repos.tournamentMatches.readForUpdate(gameId, matchId).flatMap {
                    case Some(tm) if tm.status == TournamentMatchStatus.Due =>
                        seatsFor(repos = repos, t = t, tm = tm)
                    case _ => IO.pure(Prepared.Nothing)
                }
        }

    private def seatsFor(repos: Repos, t: Tournament, tm: TournamentMatch): IO[Prepared] =
        for {
            game <- requireGame(repos, t.gameId)
            players <- repos.entrants.players(t.gameId, t.tournamentId)
            active = tm.seats.filter { s =>
                val isSeated = players.get(s.entrantId).flatten.isDefined
                // A seat of a match seated without roles has no role to wait for.
                !s.isForfeit && (s.gameRoleId.isDefined || game.isSeatedWithoutRoles) && isSeated
            }
            prepared <-
                if (active.sizeIs < math.max(game.requiredSeats, 2) || active.sizeIs < tm.seats.count(!_.isForfeit)) {
                    // Too few left to play: those still seated share first place, and everyone else is last.
                    val ranks =
                        tm.seats.map(s => s -> (if (active.exists(_.entrantId == s.entrantId)) 1 else active.size + 1))
                    decideUnplayed(repos = repos, t = t, game = game, tm = tm, ranks = ranks).map(done =>
                        Prepared.Decided(t, done)
                    )
                } else launch(repos = repos, t = t, game = game, players = players, tm = tm, active = active)
        } yield prepared

    private def launch(
        repos: Repos,
        t: Tournament,
        game: Game,
        players: Map[EntrantId, Option[PlayerId]],
        tm: TournamentMatch,
        active: List[TournamentSeat]
    ): IO[Prepared] = {
        val clock = TournamentRounds.clockOf(t = t, game = game, tm = tm)
        val at = now()
        val roleName = game.roles.map(r => r.gameRoleId -> r.name).toMap
        // Roles nobody plays, for the seats that forfeit: a seat of a match being played always has one, in a game
        // that has roles.
        val spare = allowedRoles(game, tm.seats.size).filterNot(active.flatMap(_.gameRoleId).toSet)
        val forfeited = tm.seats.filterNot(s => active.exists(_.participantId == s.participantId))
        for {
            entries <- repos.entrants.list(t.gameId, t.tournamentId)
            characterOf = entries.map(e => e.entrantId -> e.characterId).toMap
            _ <- repos.tournamentMatches.launch(
              game = t.gameId,
              id = tm.matchId,
              at = at,
              // A challenge is one match, which its tournament's name and round would only describe as such.
              description = if (t.tournamentModelId == SingleMatch.modelId) "" else s"${t.name}, round ${tm.round}",
              limit = clock.map(_.limit),
              kind = clock.map(_.kind).getOrElse(TimeLimitKind.PerTurn),
              unit = TournamentRounds.unitFor(clock.map(_.limit)),
              friendly = t.settings.isFriendly,
              settings = t.settings.gameSettings,
              // Live only with a clock for the engine to run, which a live tournament always has.
              live = t.settings.isLive && clock.isDefined
            )
            seatsOf = active.map(s => (players(s.entrantId).get, s.gameRoleId))
            starting <- EloRatingService.startingRatings(
              repos = repos,
              gameId = t.gameId,
              seats = seatsOf,
              byRole = !game.isSeatedWithoutRoles
            )
            _ <- active.traverse_ { s =>
                val player = players(s.entrantId).get
                repos.tournamentMatches.launchSeat(
                  game = t.gameId,
                  seat = s.participantId,
                  player = player,
                  eloStart = Some(starting.overall(player)),
                  eloRoleStart = starting.inRole(player, s.gameRoleId)
                )
            }
            // A forfeit is a last place, the worst any seat could finish, recorded now: the engine reports only the
            // seats it was told of.
            _ <- forfeited.zipWithIndex.traverse_ { (s, i) =>
                repos.tournamentMatches.retireSeat(game = t.gameId, seat = s.participantId, role = spare.lift(i)) *>
                    repos.results.createManual(
                      gameId = t.gameId,
                      id = s.participantId,
                      rank = tm.seats.size,
                      isWinner = false
                    )
            }
            // What choosing cost each seat is a turn of theirs, charged to their clock like any other.
            _ <- active.traverse_ { s =>
                (s.chooseStartedAt, s.chosenAt).tupled.traverse_((from, to) =>
                    repos.turns.create(
                      Turn(
                        gameId = t.gameId,
                        matchId = tm.matchId,
                        participantId = s.participantId,
                        takenAt = to,
                        startedAt = from
                      )
                    )
                )
            }
            saved <- repos.matches.read(t.gameId, tm.matchId).flatMap {
                case Some(m) => IO.pure(m)
                case None    => IO.raiseError(NotFoundError(ErrorText.matches.notFound))
            }
            seated <- repos.participants.listForMatch(t.gameId, tm.matchId)
            enginePlayers <- active.traverse { s =>
                val participant = seated.map(_._1).find(_.participantId == s.participantId).get
                repos.players.read(participant.playerId).flatMap {
                    case Some(player) =>
                        engine.tournamentPlayer(
                          repos = repos,
                          participant = participant,
                          player = player,
                          roleName = s.gameRoleId.map(roleName),
                          characterId = characterOf.get(s.entrantId).flatten,
                          // The price it holds its role at, in a game whose roles are bid for: 0 where nobody bid.
                          bid = Option.when(game.hasRoleBids)(s.bid.getOrElse(0))
                        )
                    case None => IO.raiseError(NotFoundError(ErrorText.player.notFound))
                }
            }
        } yield Prepared.Launch(saved = saved, game = game, players = enginePlayers, canTie = tm.canTie)
    }

    /** Puts back a match whose engine would not create it, so that it is due again under the same id: its turns and its
      * forfeited seats' last places gone, as [[launch]] will write them again. Only while it is still being launched,
      * read under its lock: one its owner called off or decided meanwhile keeps what that wrote. Swallowed: the
      * engine's failure is the news.
      */
    private def undo(repos: Repos, gameId: GameId, matchId: MatchId): IO[Unit] =
        repos.session.transaction
            .use { _ =>
                repos.matches.readForUpdate(gameId, matchId).flatMap {
                    case Some(m) if m.status == MatchStatus.InProgress =>
                        backToDue(repos = repos, gameId = gameId, matchId = matchId)
                    case _ => IO.unit
                }
            }
            .handleError(_ => ())

    /* A begun match due again, its turns and its forfeited seats' last places gone, under the lock its caller holds. */
    private def backToDue(repos: Repos, gameId: GameId, matchId: MatchId): IO[Unit] =
        repos.turns.deleteForMatch(gameId, matchId) *>
            repos.results.deleteManualForMatch(gameId, matchId) *>
            repos.tournamentMatches.backToDue(gameId, matchId)

    // ---- a match's end ---------------------------------------------------------------------

    /** A tournament match's end, reaching its tournament: its results are its outcome, so the tournament is read with
      * them and advanced past them if they complete its round. Nothing, for a match that is not a tournament's.
      */
    def recordEnding(gameId: GameId, matchId: MatchId): IO[Unit] =
        sessionPool.use { session =>
            val repos = Repos(session)
            repos.tournamentMatches.tournamentOf(gameId, matchId).flatMap {
                case None => IO.unit
                case Some(tournamentId) =>
                    session.transaction
                        .use { _ =>
                            for {
                                t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                                done <-
                                    if (t.status != TournamentStatus.Running) IO.pure(None)
                                    else requireGame(repos, gameId).flatMap(settle(repos, t, _))
                            } yield done.map(t -> _)
                        }
                        .flatMap {
                            case Some((t, round)) => afterRecording(t, Some(round))
                            case None             => IO.unit
                        }
            }
        }

    /** [[recordEnding]] for a call that ended the match and is about to answer a player waiting on it -- a check, a
      * Refresh, a cancel, a Play that found a clock run out -- so that the lists read for that answer show the
      * competition as the ending left it: a challenge over, a round complete. Left to the ending queue alone, they were
      * read before the queue got to it, and a challenge ended by forfeit stayed under its owner's running ones.
      *
      * Unable to fail that call, which has already ended the match: the queue records the ending too, and recording it
      * twice changes nothing, as a message the queue delivers twice does not. Called with no session held, since it
      * takes one of its own.
      */
    def recordEndingNow(gameId: GameId, matchId: MatchId): IO[Unit] =
        recordEnding(gameId, matchId).handleErrorWith(e =>
            IO.blocking(
              System.err.println(
                s"recording the end of match ${matchId.value} in its tournament failed, and is left to the queue: $e"
              )
            )
        )

    /** Reads the tournament with every result in, under its lock, and if the round being played is complete advances it
      * and finishes it if that ends it, or if its owner has stopped it. The round's number, if this is what completed
      * it and the tournament goes on: a round is marked complete once, however many endings find it so.
      */
    private def settle(repos: Repos, t: Tournament, game: Game): IO[Option[Int]] =
        // Asked of the round's rows first: most endings leave the round going, and reading the whole tournament under
        // its lock to find that out made each ending cost as much as the tournament had matches.
        repos.tournamentStates.isRoundComplete(t.gameId, t.tournamentId).flatMap { isComplete =>
            if (isComplete) settleLoaded(repos = repos, t = t, game = game) else IO.pure(None)
        }

    private def settleLoaded(repos: Repos, t: Tournament, game: Game): IO[Option[Int]] =
        requireOpenLoaded(repos, t).flatMap { open =>
            if (!Progress.isRoundComplete(open.state) || open.state.round == 0) IO.pure(None)
            else
                for {
                    env <- envFor(repos = repos, t = t, game = game, design = open.design)
                    worked <- workedOut(repos = repos, t = t, open = open)(Progress.advance(_, env))
                    (loaded, advanced) = worked
                    first <- repos.tournamentStates.markRoundComplete(
                      game = t.gameId,
                      tournament = t.tournamentId,
                      round = loaded.state.round
                    )
                    finished <-
                        if (advanced.isFinished || t.isStopped)
                            finish(repos = repos, t = t, loaded = loaded, state = advanced).as(true)
                        else
                            repos.tournamentStates
                                .save(game = t.gameId, tournament = t.tournamentId, before = loaded, after = advanced)
                                .as(false)
                } yield Option.when(first && !finished)(loaded.state.round)
        }

    /** A match decided without being played, under the tournament's and the match's locks: each seat ranked as given,
      * as a result marked manual, which moves nobody's rating, and the match over -- called off, since it was never
      * played. The round's number, if this completed it.
      */
    private def decideUnplayed(
        repos: Repos,
        t: Tournament,
        game: Game,
        tm: TournamentMatch,
        ranks: List[(TournamentSeat, Int)]
    ): IO[Option[Int]] = {
        val best = ranks.map(_._2).minOption.getOrElse(1)
        val alone = ranks.count(_._2 == best) == 1
        for {
            _ <- ranks.traverse_((s, rank) =>
                repos.results.createManual(
                  gameId = t.gameId,
                  id = s.participantId,
                  rank = rank,
                  isWinner = alone && rank == best
                )
            )
            _ <- callOff(repos = repos, gameId = t.gameId, matchId = tm.matchId)
            done <- settle(repos = repos, t = t, game = game)
        } yield done
    }

    /* A tournament match over without being played to an end: called off, its seats finished with. */
    private def callOff(repos: Repos, gameId: GameId, matchId: MatchId): IO[Unit] =
        repos.matches.readForUpdate(gameId, matchId).flatMap {
            case Some(m) if !m.isCancelled && !m.isCompleted =>
                repos.matches.update(m.copy(isCancelled = true)) *>
                    repos.participants.completeForMatch(gameId, matchId)
            case _ => IO.unit
        }

    /** After a round is completed and committed: in a tournament with automatic rounds the next begins, and in one
      * whose owner starts them the owner is told it is waiting on them.
      */
    private def afterRecording(t: Tournament, roundDone: Option[Int]): IO[Unit] =
        roundDone.traverse_ { round =>
            if (t.settings.isAutoStarted) endings.tournamentRoundDue(t.gameId, t.tournamentId)
            else sessionPool.use(session => notifications.tournamentRoundDone(Repos(session), t, round))
        }

    private def finish(repos: Repos, t: Tournament, loaded: Loaded, state: TournamentState): IO[Unit] =
        repos.tournamentStates.save(game = t.gameId, tournament = t.tournamentId, before = loaded, after = state) *>
            repos.tournaments.update(t.copy(status = TournamentStatus.Finished, endedAt = Some(now())))

    // ---- the owner's tools -----------------------------------------------------------------

    /** The owner's Check round. Records when it was asked for and queues the check itself ([[runCheck]]), which the
      * ending function carries out: each match may be a call to its engine, and a round of many could outlast the
      * request. Refused within [[checkInterval]] of the last check.
      */
    def checkRound(gameId: GameId, tournamentId: TournamentId, callerExternalId: String): IO[Unit] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    for {
                        caller <- requireCaller(repos, callerExternalId)
                        t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                        _ <- IO.raiseUnless(t.owner == caller.playerId)(
                          UnauthorizedError(ErrorText.round.checkNotOwner)
                        )
                        _ <- IO.raiseUnless(t.status == TournamentStatus.Running)(
                          ConflictError(ErrorText.round.notUnderWay)
                        )
                        at = now()
                        _ <- IO.raiseWhen(t.checkedAt.exists(c => at.isBefore(c.plus(checkInterval))))(
                          ConflictError(ErrorText.round.justChecked)
                        )
                        _ <- repos.tournaments.update(t.copy(checkedAt = Some(at)))
                    } yield at
                }
            }
            .flatMap(at => endings.tournamentRoundCheck(gameId = gameId, tournamentId = tournamentId, checkedAt = at))

    /** A queued Check round: enforces the clocks of the round's matches being played, forfeits any seat whose time to
      * choose a role has run out, queues again any match left due, and creates again any begun match whose engine game
      * was never made ([[relaunchStranded]]). Nothing, for a tournament no longer under way.
      *
      * Each match is its own transaction, under the locks every change takes, and re-decides there what it acts on: the
      * list read here is only where to look, and a message the queue delivers twice must not forfeit twice.
      */
    def runCheck(gameId: GameId, tournamentId: TournamentId): IO[Settlement] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                // Read plainly: nothing here is written from it. Each match is re-read under lock below.
                repos.tournaments.read(gameId, tournamentId).flatMap {
                    case Some(t) if t.status == TournamentStatus.Running =>
                        repos.tournamentMatches.listUnfinished(gameId, tournamentId)
                    case _ => IO.pure(Nil)
                }
            }
            .flatMap(
              _.traverse_ { tm =>
                  tm.status match {
                      case TournamentMatchStatus.Started =>
                          // One match whose engine cannot be reached does not stop the rest being looked at.
                          relaunchStranded(gameId = gameId, tournamentId = tournamentId, matchId = tm.matchId)
                              .flatMap(isRelaunched => IO.unlessA(isRelaunched)(engine.enforceNow(gameId, tm.matchId)))
                              .attempt
                              .void
                      case TournamentMatchStatus.Due =>
                          // A match the queue gave up creating gets its full count of tries again.
                          sessionPool.use(session =>
                              Repos(session).tournamentMatches.retryCreate(gameId, tm.matchId)
                          ) *>
                              endings.tournamentMatchDue(
                                gameId = gameId,
                                tournamentId = tournamentId,
                                matchId = tm.matchId
                              )
                      case TournamentMatchStatus.Choosing =>
                          forfeitChooser(gameId = gameId, tournamentId = tournamentId, matchId = tm.matchId)
                      case TournamentMatchStatus.Done => IO.unit
                  }
              }
            )
            .as(Settlement.Settled)

    /** A match begun at least [[relaunchAfter]] ago that has no engine game -- the function creating it stopped, or
      * lost its database connection, before it could record the game or put the match back -- made due again and queued
      * to be created: the engine answers a create it has already made with that game, so nothing is played twice.
      * Decided under the tournament's lock and the match's. Whether it was relaunched.
      */
    private def relaunchStranded(gameId: GameId, tournamentId: TournamentId, matchId: MatchId): IO[Boolean] =
        sessionPool
            .use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    for {
                        _ <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                        m <- repos.matches.readForUpdate(gameId, matchId)
                        at = now()
                        isStranded = m.exists(m =>
                            m.status == MatchStatus.InProgress && m.statusUrl.isEmpty &&
                                m.start.exists(s => !at.isBefore(s.plus(relaunchAfter)))
                        )
                        _ <- IO.whenA(isStranded)(backToDue(repos = repos, gameId = gameId, matchId = matchId))
                    } yield isStranded
                }
            }
            .flatTap(isRelaunched =>
                IO.whenA(isRelaunched)(
                  endings.tournamentMatchDue(gameId = gameId, tournamentId = tournamentId, matchId = matchId)
                )
            )

    /** The seat whose time to choose has run out forfeits, and the choosing moves on without it. Whether its time has
      * run out is decided here, under the match's lock: a seat that has chosen meanwhile, or whose turn has only just
      * begun, is left alone. In a match whose roles are bid for, every seat still to state its preferences forfeits,
      * and the roles are settled from the preferences the others stated.
      */
    private def forfeitChooser(gameId: GameId, tournamentId: TournamentId, matchId: MatchId): IO[Unit] =
        sessionPool.use { session =>
            val repos = Repos(session)
            session.transaction
                .use { _ =>
                    for {
                        t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                        tm <- requireMatchForUpdate(repos = repos, t = t, matchId = matchId)
                        game <- requireGame(repos, gameId)
                        at = now()
                        late = TournamentRounds.chooseBy(t = t, game = game, tm = tm).exists(!at.isBefore(_))
                        status <-
                            if (tm.status != TournamentMatchStatus.Choosing || !late) IO.pure(tm.status)
                            else if (TournamentRounds.isBidding(game, tm.seats)) {
                                val out = TournamentRounds.awaitingPreferences(tm.seats).map(_.participantId).toSet
                                val forfeited = tm.seats.map(s =>
                                    if (out(s.participantId)) s.copy(isForfeit = true, chooseOrder = None) else s
                                )
                                // Written first, so that settling sees them as changed from what was read.
                                forfeited
                                    .filterNot(tm.seats.contains)
                                    .traverse_(repos.tournamentMatches.updateSeat(gameId, _)) *>
                                    game.roleBids.fold(IO.pure(tm.status))(bids =>
                                        settleBids(
                                          repos = repos,
                                          game = game,
                                          tm = tm.copy(seats = forfeited),
                                          bids = bids
                                        )
                                    )
                            } else {
                                val out = TournamentRounds.nextChooser(tm.seats).map(_.entrantId)
                                val forfeited = tm.seats.map(s =>
                                    if (out.contains(s.entrantId)) s.copy(isForfeit = true, chooseOrder = None) else s
                                )
                                val settled =
                                    TournamentRounds.settleChoices(
                                      seats = forfeited,
                                      allowed = allowedRoles(game, tm.seats.size),
                                      at = at
                                    )
                                val status = TournamentRounds.statusOf(settled, game.requiredSeats)
                                settled
                                    .filterNot(tm.seats.contains)
                                    .traverse_(repos.tournamentMatches.updateSeat(gameId, _)) *>
                                    repos.tournamentMatches
                                        .setStatus(game = gameId, id = matchId, to = status)
                                        .as(status)
                            }
                    } yield status
                }
                .flatMap(status =>
                    IO.whenA(status == TournamentMatchStatus.Due)(
                      endings.tournamentMatchDue(gameId = gameId, tournamentId = tournamentId, matchId = matchId)
                    )
                )
        }

    /** The owner stopping a tournament, so that no match of it is scheduled from now on.
      *
      * One that has not started, or none of whose matches has begun ([[TournamentRepo.hasBegunMatch]]), is deleted,
      * matches, entries and all: nothing has been played that anybody would look for. One under way is marked stopped:
      * its matches already scheduled are played out, no further round is begun, and it finishes as the round being
      * played completes ([[settle]]) -- at once, if that round is already over. Its matches of later rounds are left
      * scheduled and never played, as are those of every tournament that finishes before its pools do. A tournament
      * that is over cannot be stopped, and neither can one stopped already.
      */
    def stop(gameId: GameId, tournamentId: TournamentId, callerExternalId: String): IO[Unit] =
        sessionPool.use { session =>
            val repos = Repos(session)
            session.transaction.use { _ =>
                for {
                    caller <- requireCaller(repos, callerExternalId)
                    t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                    _ <- IO.raiseUnless(t.owner == caller.playerId)(
                      UnauthorizedError(ErrorText.round.stopNotOwner)
                    )
                    hasBegun <-
                        if (t.status == TournamentStatus.Running)
                            repos.tournaments.hasBegunMatch(gameId, tournamentId)
                        else IO.pure(false)
                    _ <- t.status match {
                        case TournamentStatus.Open | TournamentStatus.Running if !hasBegun =>
                            repos.tournaments.delete(gameId, tournamentId)
                        case TournamentStatus.Running if t.isStopped =>
                            IO.raiseError(ConflictError(ErrorText.round.alreadyStopped))
                        case TournamentStatus.Running =>
                            repos.tournaments.stop(gameId, tournamentId) *>
                                requireLoaded(repos, t).flatMap { loaded =>
                                    IO.whenA(Progress.isRoundComplete(loaded.state))(
                                      requireGame(repos, gameId)
                                          .flatMap(game =>
                                              envFor(repos = repos, t = t, game = game, design = loaded.design)
                                          )
                                          .flatMap(env =>
                                              finish(
                                                repos = repos,
                                                t = t,
                                                loaded = loaded,
                                                state = Progress.advance(loaded.state, env)
                                              )
                                          )
                                    )
                                }
                        case _ => IO.raiseError(ConflictError(ErrorText.round.alreadyOver))
                    }
                } yield ()
            }
        }

    /** The owner asking a stage that repeats until stopped to stop, after the run being played. */
    def stopRepeating(gameId: GameId, tournamentId: TournamentId, callerExternalId: String): IO[Unit] =
        sessionPool.use { session =>
            val repos = Repos(session)
            session.transaction.use { _ =>
                for {
                    caller <- requireCaller(repos, callerExternalId)
                    t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                    _ <- IO.raiseUnless(t.owner == caller.playerId)(
                      UnauthorizedError(ErrorText.round.stopNotOwner)
                    )
                    _ <- IO.raiseUnless(t.status == TournamentStatus.Running)(
                      ConflictError(ErrorText.round.notUnderWay)
                    )
                    loaded <- requireLoaded(repos, t)
                    _ <- repos.tournamentStates.save(
                      game = gameId,
                      tournament = tournamentId,
                      before = loaded,
                      after = Progress.requestStop(loaded.state)
                    )
                } yield ()
            }
        }

    /** The owner deciding a match of the round by hand — a player who never turned up — with a rank for each of its
      * seats (new-design.md, D12). A match being played is called off, and one not yet created simply decided; either
      * way each seat's rank is a result marked manual, which moves nobody's rating. A match played to an end keeps its
      * result.
      */
    def decide(
        gameId: GameId,
        tournamentId: TournamentId,
        matchId: MatchId,
        ranks: Map[EntrantId, Int],
        callerExternalId: String
    ): IO[Unit] =
        sessionPool.use { session =>
            val repos = Repos(session)
            session.transaction
                .use { _ =>
                    for {
                        caller <- requireCaller(repos, callerExternalId)
                        t <- requireTournamentForUpdate(repos = repos, gameId = gameId, id = tournamentId)
                        _ <- IO.raiseUnless(t.owner == caller.playerId)(
                          UnauthorizedError(ErrorText.round.decideNotOwner)
                        )
                        tm <- requireMatchForUpdate(repos = repos, t = t, matchId = matchId)
                        _ <- IO.raiseUnless(
                          ranks.keySet == tm.seats.map(_.entrantId).toSet && ranks.values.forall(_ >= 1)
                        )(
                          ValidationError(ErrorText.round.badRanks)
                        )
                        game <- requireGame(repos, gameId)
                        m <- repos.matches.readForUpdate(gameId, matchId)
                        _ <- IO.raiseWhen(m.exists(_.isCompleted))(
                          ConflictError(ErrorText.round.playedToEnd)
                        )
                        resultRepo = repos.results
                        byParticipant <- resultRepo
                            .forMatch(gameId, matchId)
                            .map(_.map(r => r.participantId -> r).toMap)
                        found = tm.seats.map(s => byParticipant.get(s.participantId))
                        // A cancel's forfeits are no result to the tournament, and the owner's ranks replace them.
                        cancelForfeit = (r: ResultRepo.RatedResultRow) => m.exists(_.isCancelled) && r.isForfeit
                        recorded = found.map(_.filterNot(cancelForfeit))
                        _ <- IO.raiseWhen(m.exists(_.isCancelled) && recorded.forall(_.isDefined))(
                          ConflictError(ErrorText.round.resultIn)
                        )
                        best = ranks.values.min
                        alone = ranks.values.count(_ == best) == 1
                        // Begun, and so to be told to its engine as called off; otherwise there is no engine game.
                        begun = tm.status == TournamentMatchStatus.Started
                        // Every seat with no result, or only a cancel's forfeit; a seat with a result keeps it.
                        _ <- resultRepo.setManual(
                          gameId = gameId,
                          ranks = tm.seats.zip(recorded).collect { case (s, None) =>
                              val rank = ranks(s.entrantId)
                              ResultRepo.ManualRank(
                                participantId = s.participantId,
                                rank = rank,
                                isWinner = alone && rank == best
                              )
                          }
                        )
                        _ <- callOff(repos = repos, gameId = gameId, matchId = matchId)
                        done <- settle(repos = repos, t = t, game = game)
                    } yield (t, Option.when(begun)(matchId), done)
                }
                .flatMap { (t, cancelled, done) =>
                    // The engine is told of the cancel by the ending, which finds the match recorded already.
                    cancelled.traverse_(endings.ended(gameId, _)) *> afterRecording(t, done)
                }
        }

    // ---- shared ----------------------------------------------------------------------------

    /** Everyone's rating now, by entrant: a character entry's owner's, and the starting rating for anyone with none. */
    private def envFor(repos: Repos, t: Tournament, game: Game, design: TournamentDesign): IO[Env] =
        for {
            ratings <- repos.entrants.ratingsNow(t.gameId, t.tournamentId)
        } yield Env(
          design = design,
          game = TournamentGame.of(game, t.settings.playersPerMatch).copy(hasRoleChoice = t.settings.hasRoleChoice),
          ratings = ratings.map((id, r) => id.value -> r),
          defaultPoolSize = t.defaultPoolSize,
          hasConcurrentRounds = t.settings.hasConcurrentRounds
        )

    private def requireLoaded(repos: Repos, t: Tournament): IO[Loaded] =
        requireState(t)(repos.tournamentStates.load(t.gameId, t.tournamentId))

    /* The state without the runs its (sub)tournaments have completed (`TournamentStateRepo.loadOpen`): what a round's
     * end and the next round's start read, rather than every match the tournament has played. */
    private def requireOpenLoaded(repos: Repos, t: Tournament): IO[Loaded] =
        requireState(t)(repos.tournamentStates.loadOpen(t.gameId, t.tournamentId))

    private def requireState(t: Tournament)(read: IO[Option[Loaded]]): IO[Loaded] =
        IO.raiseWhen(t.startedAt.isEmpty)(ConflictError(ErrorText.round.notStarted)) *>
            read.flatMap {
                case Some(l) => IO.pure(l)
                case None    => IO.raiseError(NotFoundError(ErrorText.tournament.notFound))
            }

    /* The rules' next state worked out from `open`, and the state to save it against -- or, where that finished a part
     * of the tournament whose completed runs `open` left out, which is ranked from every run it played, both worked
     * out again from the whole state: once for each (sub)tournament, as it ends. */
    private def workedOut(repos: Repos, t: Tournament, open: Loaded)(
        next: TournamentState => TournamentState
    ): IO[(Loaded, TournamentState)] = {
        val fromOpen = next(open.state)
        if (!TournamentStateRepo.isWholeLoadNeeded(open, fromOpen)) IO.pure((open, fromOpen))
        else requireLoaded(repos, t).map(whole => (whole, next(whole.state)))
    }

    private def requireCaller(repos: Repos, externalId: String): IO[Player] =
        repos.players.readByExternalId(externalId).flatMap {
            case Some(p) => IO.pure(p)
            case None    => IO.raiseError(UnauthorizedError(ErrorText.caller.unregistered))
        }

    // Read plainly, as a reference table on the way to writes elsewhere: see the class's note.
    private def requireGame(repos: Repos, gameId: GameId): IO[Game] =
        repos.games[T].read(gameId).flatMap {
            case Some(g) => IO.pure(g)
            case None    => IO.raiseError(NotFoundError(ErrorText.game.notFound))
        }

    private def requireTournamentForUpdate(repos: Repos, gameId: GameId, id: TournamentId): IO[Tournament] =
        repos.tournaments.readForUpdate(gameId, id).flatMap {
            case Some(t) => IO.pure(t)
            case None    => IO.raiseError(NotFoundError(ErrorText.tournament.notFound))
        }

    private def requireMatchForUpdate(repos: Repos, t: Tournament, matchId: MatchId): IO[TournamentMatch] =
        repos.tournamentMatches.readForUpdate(t.gameId, matchId).flatMap {
            case Some(m) if m.tournamentId == t.tournamentId => IO.pure(m)
            case _ => IO.raiseError(NotFoundError(ErrorText.round.noSuchMatch))
        }
}

object TournamentRounds {

    /** A match of a round as `seat` left it: itself, if it is due to be created now, its seats whose stated rankings
      * are still to be written, and its status, if that is still to be written too.
      */
    private[service] case class Seated(
        due: List[MatchId],
        ranked: List[TournamentSeat],
        status: Option[(MatchId, TournamentMatchStatus)]
    )

    /** What is refused in a seat's or an entry's preferences, the server's half of what the form refuses: a role not
      * among `allowed` or ranked twice, a bid out of the game's range, or bids that do not follow the ranking.
      */
    def checkPreferences(
        game: Game,
        bids: RoleBids,
        allowed: List[GameRoleId],
        preferences: List[RolePreference]
    ): IO[Unit] = {
        val nameOf = game.roles.map(r => r.gameRoleId -> r.displayName).toMap
        val ranked = preferences.map(_.gameRoleId)
        val outOfOrder =
            preferences.zip(preferences.drop(1)).find((above, below) => bids.compare(below.bid, above.bid) > 0)
        for {
            _ <- IO.raiseUnless(ranked.forall(allowed.contains))(ValidationError(ErrorText.round.roleTaken))
            _ <- IO.raiseUnless(ranked.distinct.sizeIs == ranked.size)(ValidationError(ErrorText.round.roleRankedTwice))
            _ <- IO.raiseUnless(preferences.flatMap(_.bid).forall(bids.isAllowed))(
              ValidationError(bids.maxBid match {
                  case Some(most) => ErrorText.round.bidOutOfRange(min = bids.minBid.toString, max = most.toString)
                  case None       => ErrorText.round.bidOutOfRangeNoMax(min = bids.minBid.toString)
              })
            )
            _ <- outOfOrder.traverse_((above, below) =>
                IO.raiseError(
                  ValidationError(
                    ErrorText.round.bidsOutOfOrder(
                      lower = nameOf.getOrElse(below.gameRoleId, ""),
                      higher = nameOf.getOrElse(above.gameRoleId, "")
                    )
                  )
                )
            )
        } yield ()
    }

    /** Whether a match's seats bid for their roles: the game's roles are bid for, and the match did not seat them by
      * rotation, which gives no seat a turn to choose.
      */
    def isBidding(game: Game, seats: List[TournamentSeat]): Boolean =
        game.hasRoleBids && seats.exists(_.chooseOrder.isDefined)

    /** Whether a seat of a match whose roles are bid for is still to state its preferences: no role, not answered, not
      * forfeited, and in the choosing.
      */
    def isAwaitingPreferences(seat: TournamentSeat): Boolean =
        seat.gameRoleId.isEmpty && seat.chosenAt.isEmpty && !seat.isForfeit && seat.chooseOrder.isDefined

    /** The seats of a match whose roles are bid for still to state their preferences. */
    def awaitingPreferences(seats: List[TournamentSeat]): List[TournamentSeat] = seats.filter(isAwaitingPreferences)

    /** The seat whose turn it is to choose: the earliest in the order of choosing that has not, and has not forfeited.
      */
    def nextChooser(seats: List[TournamentSeat]): Option[TournamentSeat] =
        seats.filter(s => s.gameRoleId.isEmpty && !s.isForfeit && s.chooseOrder.isDefined).minByOption(_.chooseOrder)

    /** Seats after a choice: when one seat is left to choose and one role is left, it is given that role; otherwise the
      * next seat to choose has its clock started now.
      */
    def settleChoices(seats: List[TournamentSeat], allowed: List[GameRoleId], at: Instant): List[TournamentSeat] = {
        val left = seats.filter(s => s.gameRoleId.isEmpty && !s.isForfeit && s.chooseOrder.isDefined)
        val free = allowed.filterNot(seats.flatMap(_.gameRoleId).toSet)
        if (left.sizeIs == 1 && free.sizeIs == 1)
            seats.map(s =>
                if (s.entrantId == left.head.entrantId)
                    s.copy(
                      gameRoleId = Some(free.head),
                      chooseStartedAt = s.chooseStartedAt.orElse(Some(at)),
                      chosenAt = Some(at)
                    )
                else s
            )
        else
            nextChooser(seats) match {
                case Some(next) if next.chooseStartedAt.isEmpty =>
                    seats.map(s => if (s.entrantId == next.entrantId) s.copy(chooseStartedAt = Some(at)) else s)
                case _ => seats
            }
    }

    /** Due once every seat still playing has its role — or once too few are left playing to fill the game's `required`
      * roles, when there is nothing left to choose for and the match is decided as it is created. Choosing until then.
      */
    def statusOf(seats: List[TournamentSeat], required: Int): TournamentMatchStatus =
        if (nextChooser(seats).isEmpty || seats.count(!_.isForfeit) < math.max(required, 2)) TournamentMatchStatus.Due
        else TournamentMatchStatus.Choosing

    /** A match's clock: the tournament's round or turn duration, as the game spends time (`Clock.forMatch`). `None` for
      * a tournament that gives the game neither.
      */
    def clockOf(t: Tournament, game: Game, tm: TournamentMatch): Option[MatchClock] =
        Clock.forMatch(
          game = TournamentGame.of(game, t.settings.playersPerMatch),
          round = t.settings.roundDuration,
          turn = t.settings.turnDuration,
          seats = tm.seats.count(!_.isForfeit)
        )

    /** When the seat whose turn it is to choose runs out of time to -- or, in a match whose roles are bid for, when the
      * seats still to state their preferences do, from when bidding opened for them all.
      */
    def chooseBy(t: Tournament, game: Game, tm: TournamentMatch): Option[Instant] =
        for {
            from <-
                if (isBidding(game, tm.seats)) awaitingPreferences(tm.seats).flatMap(_.chooseStartedAt).minOption
                else nextChooser(tm.seats).flatMap(_.chooseStartedAt)
            clock <- clockOf(t = t, game = game, tm = tm)
        } yield from.plus(Clock.toChoose(clock))

    /** The unit a tournament match's limit is shown in. */
    def unitFor(limit: Option[Duration]): TimeLimitUnit =
        limit match {
            case Some(d) if d.toHours >= 48 => TimeLimitUnit.Hours
            case _                          => TimeLimitUnit.Minutes
        }
}
