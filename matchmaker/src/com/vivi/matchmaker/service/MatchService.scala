package com.vivi.matchmaker.service

import com.vivi.matchmaker.ErrorText
import cats.effect.IO
import cats.syntax.all._
import java.time.{Duration, Instant}
import com.vivi.matchmaker.model.{
    CharacterId,
    CompletedPage,
    CompletedQuery,
    CompletedWithResults,
    EloRating,
    GameId,
    GameScope,
    GameMatch,
    Match,
    MatchId,
    MatchOutcome,
    MatchParameter,
    MatchSummary,
    Opponent,
    OwedChecked,
    PublicMatches,
    OwedMatch,
    RunningMatches,
    ParticipantResult,
    Player,
    PlayerClock,
    PlayerId,
    PublicPlayer,
    TimeLimitKind
}
import com.vivi.matchmaker.notify.{MatchEnding, Notifications}
import com.vivi.matchmaker.ending.MatchEndings
import com.vivi.matchmaker.util.ChallengeSettings
import com.vivi.matchmaker.persistence.{MatchRepo, Repos}

/** Lists a player's matches, and lets the owner of one's tournament call it off.
  *
  * Every list is scoped to the caller's own player id — there is no way to ask for someone else's matches, so no
  * authorization rule beyond identifying the caller is needed. [[cancel]] is the exception: it names a match, so it has
  * a rule of its own.
  */
class MatchService(
    sessionPool: SessionPool,
    /* Silent by default, as in the other services that send mail: see `Notifications`. */
    notifications: Notifications = Notifications.disabled,
    /* For the finished lists: whether a friendly match's archive is still there to be watched. */
    archives: Option[ArchiveService] = None,
    /* For a cancel: saying the match has ended, so that its engine is told and can drop it. */
    endings: MatchEndings = MatchEndings.disabled,
    /* For `checkOwed`: asking the engines for the results finished matches are missing, and whether any arrived. See
     * `GameEngineService.recoverResults`. */
    recoverResults: List[(GameId, MatchId, String)] => IO[Boolean] = _ => IO.pure(false),
    /* For `checkOwed`: asking the engines whether matches listed as running have ended, and whether any had. See
     * `GameEngineService.recoverEndings`. */
    recoverEndings: List[(GameId, MatchId, String)] => IO[Boolean] = _ => IO.pure(false),
    /* For a cancel: the match's end recorded in its tournament before the cancel answers, so that the lists read for
     * the answer show the competition as the cancel left it. See `TournamentRounds.recordEndingNow`. */
    tournamentEnding: (GameId, MatchId) => IO[Unit] = (_, _) => IO.unit
) {

    /** Matches in which it is the caller's turn, in the games `games` allows. */
    def due(callerExternalId: String, games: GameScope): IO[List[MatchSummary]] =
        forCaller(callerExternalId)((repo, playerId) =>
            repo.listDueForPlayer(playerId = playerId, games = games).flatMap(summarised(repo, _))
        )

    /** Matches the caller is in that are still being played, each with what every seat has left of a chess clock where
      * the match is played under one; and those of them that may have ended without matchmaker hearing (see
      * [[owedEndings]]), for the caller to have their engines asked about with [[checkOwed]].
      *
      * From the database only: no engine is asked, and nothing is written, so a list waits on nothing but its read.
      *
      * With them, the challenges' matches the caller is seated in that have not begun (`RunningMatches.pending`): a
      * player who has joined one sees it here while its sides are chosen and its engine makes it.
      *
      * In the games `games` allows.
      */
    def running(callerExternalId: String, games: GameScope): IO[RunningMatches] =
        sessionPool.use { session =>
            val repos = Repos(session)
            val repo = repos.matches
            for {
                playerId <- resolveCaller(repos, callerExternalId).map(_.playerId)
                rows <- repo.listActiveForPlayer(playerId = playerId, games = games)
                summaries <- summarised(repo, rows)
                // Asked for at all only when one of these matches is played under a chess clock, which most are not.
                clocked <-
                    if (summaries.exists(s => s.timeLimit.isDefined && s.timeLimitKind == TimeLimitKind.Total))
                        withClocks(repo, summaries)
                    else IO.pure(summaries)
                pending <- repos.tournamentMatches.pendingFor(player = playerId, games = games)
            } yield RunningMatches(matches = clocked, mayHaveEnded = owedEndings(rows).map(owedOf), pending = pending)
        }

    /* The running matches that may have ended without matchmaker hearing, and whose engine may be asked: a live match,
     * whose ending is the only thing its engine tells matchmaker; one whose turn has run out, whose clock is then
     * matchmaker's to enforce; and one waiting on nobody, which is what a match looks like whose last move arrived and
     * whose results did not. Not one asked about within five minutes, nor one with no status url. Most urgent first, as
     * the list is, and a few at most; one row of each. */
    private def owedEndings(rows: List[MatchRepo.MatchSeatRow]): List[MatchRepo.MatchSeatRow] = {
        val now = java.time.Instant.now()
        rows
            .foldRight(List.empty[List[MatchRepo.MatchSeatRow]]) {
                case (row, (seats @ head :: _) :: rest) if head.gameId == row.gameId && head.matchId == row.matchId =>
                    (row :: seats) :: rest
                case (row, groups) => List(row) :: groups
            }
            .filter { seats =>
                val onTheClock = seats.filter(seat => seat.isSeatPending && !seat.isSeatCompleted)
                seats.head.isResultsAskable && seats.head.statusUrl.isDefined &&
                (seats.head.isLive || onTheClock.isEmpty || onTheClock.exists(_.seatDue.exists(_.isBefore(now))))
            }
            .take(OwedResultsLimit)
            .map(_.head)
    }

    /** One window of the matches the caller has finished: see [[CompletedQuery]] and [[CompletedPage]]. Never a
      * cancelled match.
      *
      * No clocks: a finished match's budgets are not something anybody can spend, and what each player *did* spend is
      * on the result rows instead.
      *
      * In the games `games` allows, narrowed to the query's one game where it names one.
      */
    def completed(
        callerExternalId: String,
        games: GameScope,
        query: CompletedQuery = CompletedQuery()
    ): IO[CompletedPage] =
        completedAndOwed(callerExternalId = callerExternalId, games = games, query = query).map(_._1)

    /* A window of the caller's completed list, and the matches in it owed their results. From the database only: no
     * engine is asked, and nothing is written. */
    private def completedAndOwed(
        callerExternalId: String,
        games: GameScope,
        query: CompletedQuery
    ): IO[(CompletedPage, List[OwedMatch])] = {
        val scope = games.narrowedTo(query.gameId)
        for {
            read <- forCaller(callerExternalId) { (repo, playerId) =>
                completedPage(repo = repo, query = query, games = scope)(
                  span => repo.listCompletedForPlayer(playerId, span),
                  from => repo.hasCompletedBefore(playerId = playerId, games = scope, before = from)
                )
            }
            (page, rows) = read
            viewed <- viewedPage(page)
        } yield (viewed, owedResults(rows).map(owedOf))
    }

    /* The matches of a completed window that have no results and whose engine may be asked for them -- their
     * results callback was lost -- most recently finished first and a few at most; one row of each. Not one asked about
     * within the hour, nor one with no status url. A match with a result on every seat has its results -- not on any
     * one, since a seat forfeited before a tournament match began has its last place from the start -- and a match
     * called off is not on the list. */
    private def owedResults(rows: List[MatchRepo.MatchSeatRow]): List[MatchRepo.MatchSeatRow] =
        rows
            .groupBy(r => (r.gameId, r.matchId))
            .values
            .filter(seats =>
                seats.exists(_.seatRank.isEmpty) && seats.head.isResultsAskable && seats.head.statusUrl.isDefined
            )
            .map(_.head)
            .toList
            .sortBy(_.completedAt)(using Ordering[Option[java.time.Instant]].reverse)
            .take(OwedResultsLimit)

    private def owedOf(row: MatchRepo.MatchSeatRow): OwedMatch = OwedMatch(gameId = row.gameId, matchId = row.matchId)

    /* What the recoveries are passed: each match's game, id and status url. */
    private def askable(rows: List[MatchRepo.MatchSeatRow]): List[(GameId, MatchId, String)] =
        rows.flatMap(r => r.statusUrl.map(url => (r.gameId, r.matchId, url)))

    /** Asks the engines about the matches the caller's lists reported -- running ones that may have ended
      * ([[RunningMatches.mayHaveEnded]]) and finished ones owed their results ([[CompletedWithResults.owedResults]]) --
      * and answers whether any had ended or now has its results, and so whether those lists have changed.
      *
      * What the caller names is only where to look. Each match is read again, and kept only if the caller is seated in
      * it, it is in the games `games` allows, and it still qualifies as its list decides: so a client cannot make
      * matchmaker call an engine about any other match, nor about one asked about lately. Each recovery claims its
      * matches before asking, so two checks at once ask an engine once. Neither is called when it has nothing left to
      * ask about.
      *
      * More than [[OwedResultsLimit]] of either is refused, as no list reports more.
      */
    def checkOwed(
        callerExternalId: String,
        games: GameScope,
        running: List[OwedMatch],
        completed: List[OwedMatch]
    ): IO[OwedChecked] =
        if (running.size > OwedResultsLimit || completed.size > OwedResultsLimit)
            IO.raiseError(ValidationError(ErrorText.request.tooManyOwed(limit = OwedResultsLimit.toString)))
        else
            for {
                rows <- forCaller(callerExternalId) { (repo, playerId) =>
                    for {
                        active <- repo.listActiveForPlayerAmong(
                          playerId = playerId,
                          matches = running.map(m => (m.gameId, m.matchId)).distinct,
                          games = games
                        )
                        over <- repo.listCompletedForPlayerAmong(
                          playerId = playerId,
                          matches = completed.map(m => (m.gameId, m.matchId)).distinct,
                          games = games
                        )
                    } yield (active, over)
                }
                (active, over) = rows
                // Asked with the session given back, since an engine may be slow.
                endings = askable(owedEndings(active))
                results = askable(owedResults(over))
                isEnded <- if (endings.isEmpty) IO.pure(false) else recoverEndings(endings)
                isRecovered <- if (results.isEmpty) IO.pure(false) else recoverResults(results)
            } yield OwedChecked(isEnded = isEnded, isRecovered = isRecovered)

    /** The most of either kind of match a list reports as owed, and [[checkOwed]] asks about at once. */
    val OwedResultsLimit = 4

    /** The matches another player has marked public that are still running.
      *
      * The one kind of list here that is not about the caller, and so the one with a visibility rule: only matches
      * whose challenge or tournament was offered as public. That rule lives in the queries
      * (`MatchRepo.listPublicActiveForPlayer` and its counterparts) rather than here, so a private match is never read
      * at all.
      *
      * The caller still has to be a registered player -- who plays here is for the people who play here -- but there is
      * nothing else to authorize: a public match is public to all of them, and the caller's own relationship to it
      * makes no difference to what this says.
      *
      * No clocks. A chess clock is a thing its owner spends, `withClocks` reads the caller's own budgets, and a
      * stranger's remaining seconds are not what somebody reading their page came for.
      *
      * In the games `games` allows.
      */
    def publicActive(callerExternalId: String, playerId: PlayerId, games: GameScope): IO[List[MatchSummary]] =
        forRegistered(callerExternalId)(repo =>
            repo.listPublicActiveForPlayer(playerId = playerId, games = games).flatMap(summarised(repo, _))
        ).flatMap(viewed)

    /** A page of another player's public matches, running and finished, from `page` 0, by their seat's (completed_at,
      * due) descending -- the ones still being played first: the list on their page, under the same rule as
      * [[publicActive]] -- only matches marked public -- and in the games `games` allows. One more than a page is read,
      * to say whether there is another.
      */
    def playerPublic(callerExternalId: String, playerId: PlayerId, games: GameScope, page: Int): IO[PublicMatches] =
        checkPublicPage(page) >>
            forRegistered(callerExternalId)(repo =>
                repo
                    .listPublicForPlayer(
                      playerId = playerId,
                      games = games,
                      offset = page * PublicMatches.pageSize,
                      limit = PublicMatches.pageSize + 1
                    )
                    .flatMap(summarised(repo, _))
            ).flatMap(publicPage)

    /** A page of a character's public matches, running and finished, whoever owned it for each, from `page` 0, in the
      * order of [[playerPublic]]: a character's page, as [[playerPublic]] is a player's, and under the same rule --
      * only matches marked public.
      */
    def characterPublic(
        callerExternalId: String,
        gameId: GameId,
        characterId: CharacterId,
        page: Int
    ): IO[PublicMatches] =
        checkPublicPage(page) >>
            forRegistered(callerExternalId)(repo =>
                repo
                    .listPublicForCharacter(
                      game = gameId,
                      character = characterId,
                      offset = page * PublicMatches.pageSize,
                      limit = PublicMatches.pageSize + 1
                    )
                    .flatMap(summarised(repo, _))
            ).flatMap(publicPage)

    /** A page of the game's public matches, running and finished, from `page` 0, the one that last moved first: the
      * list anybody registered may watch them from, under the same rule as [[publicActive]] -- only matches marked
      * public. One more than a page is read, to say whether there is another.
      */
    def gamePublic(callerExternalId: String, gameId: GameId, page: Int): IO[PublicMatches] =
        checkPublicPage(page) >>
            forRegistered(callerExternalId)(repo => gamePublicRows(repo = repo, gameId = gameId, page = page))
                .flatMap(publicPage)

    /** [[gamePublic]] for a caller already resolved, as the game screen has done before it asks: the same page, without
      * looking the caller up again in a session of its own.
      */
    def gamePublicFor(caller: Player, gameId: GameId, page: Int): IO[PublicMatches] =
        checkPublicPage(page) >>
            sessionPool
                .use(session => gamePublicRows(repo = Repos(session).matches, gameId = gameId, page = page))
                .flatMap(publicPage)

    // Capped so that the offset and the one row past the page are still numbers.
    private def checkPublicPage(page: Int): IO[Unit] =
        IO.raiseWhen(page < 0 || page >= Int.MaxValue / PublicMatches.pageSize - 1)(
          ValidationError(ErrorText.matches.noSuchPage(page.toString))
        )

    private def gamePublicRows(repo: MatchRepo, gameId: GameId, page: Int): IO[List[MatchSummary]] =
        repo
            .listPublicForGame(
              game = gameId,
              offset = page * PublicMatches.pageSize,
              limit = PublicMatches.pageSize + 1
            )
            .flatMap(summarised(repo, _))

    private def publicPage(summaries: List[MatchSummary]): IO[PublicMatches] =
        viewed(summaries).map(found =>
            PublicMatches(
              matches = found.take(PublicMatches.pageSize),
              hasMore = found.sizeIs > PublicMatches.pageSize
            )
        )

    /* One window of a completed list, whoever's it is: the window the query names, the matches in
     * it, and whether the list holds anything older -- which is what says the oldest match the list
     * could ever show is already on screen.
     *
     * The window is measured back from `asOf`, which the server sets on a first ask from the
     * database's own clock, and which is then sent back for every later window of the same list.
     * Every window ends where the next newer one begins, the most recent included: a list paged
     * back and forth from one `asOf` shows the same windows each time. A match finished since then
     * is shown by asking afresh -- a refresh, or a change of frame -- which takes a new `asOf`.
     *
     * `games` is the scope already narrowed to the query's game: the query's own `gameId` is not read here. */
    private def completedPage(repo: MatchRepo, query: CompletedQuery, games: GameScope)(
        rows: MatchRepo.CompletedSpan => IO[List[MatchRepo.MatchSeatRow]],
        olderThan: Instant => IO[Boolean]
    ): IO[(CompletedPage, List[MatchRepo.MatchSeatRow])] =
        for {
            asOf <- query.asOf.fold(repo.now)(IO.pure)
            until = query.until(asOf)
            from = query.from(asOf)
            found <- rows(MatchRepo.CompletedSpan(from = from, until = until, games = games))
            summaries <- summarised(repo, found)
            older <- olderThan(from)
        } yield (
          CompletedPage(
            matches = summaries,
            frame = query.frame,
            page = query.page,
            asOf = asOf,
            from = from,
            until = until,
            hasOlder = older
          ),
          found
        )

    private def viewedPage(page: CompletedPage): IO[CompletedPage] =
        viewed(page.matches.toList).map(matches => page.copy(matches = matches))

    /* A list that may be about anybody: the caller only has to be a registered player. */
    private def forRegistered[A](callerExternalId: String)(query: MatchRepo => IO[A]): IO[A] =
        sessionPool.use { session =>
            val repos = Repos(session)
            resolveCaller(repos, callerExternalId).flatMap(_ => query(repos.matches))
        }

    /** A finished list as a player is shown it: any friendly archive that may have expired checked, and the links of an
      * archived match marked as such — see [[ArchiveService.settle]].
      *
      * After the list's session is given back, not inside it: the check asks S3, and a pooled connection held across
      * that is one nobody else can use meanwhile — and the check borrows one of its own to record what it found.
      */
    private def viewed(summaries: List[MatchSummary]): IO[List[MatchSummary]] =
        archives
            .fold(IO.pure(summaries))(_.settle(summaries))
            .map(_.map(ArchiveService.forViewer))

    /** The summaries of these rows, each with the parameter values its match is played under.
      *
      * The values are resolved here, as `GameEngineService` resolved them for the engine: the tournament's choice where
      * the game still allows it, the default otherwise. Every parameter is listed, chosen or not — a match played at
      * the default is played under that value just the same, and "12 rounds" is what a player wants to see either way.
      */
    private def summarised(repo: MatchRepo, rows: List[MatchRepo.MatchSeatRow]): IO[List[MatchSummary]] =
        repo.parametersForGames(rows.map(_.gameId).toSet).map { parameters =>
            val byGame = parameters.groupBy(_.gameId)
            val settingsOf = rows.map(row => (row.gameId, row.matchId) -> row.settings).toMap
            summarise(rows).map { summary =>
                val ofGame = byGame.getOrElse(summary.gameId, Nil)
                val resolved = ChallengeSettings.resolve(
                  defaults = ofGame.map(p => p.name -> p.defaultValue.getOrElse("")).toMap,
                  allowed = ofGame.map(p => p.name -> p.values).toMap,
                  settings = settingsOf.getOrElse((summary.gameId, summary.matchId), "{}")
                )
                summary.copy(parameters =
                    ofGame
                        .map { p =>
                            val value = resolved.getOrElse(p.name, "")
                            // Shown as the game shows it in the dropdown it was chosen from.
                            MatchParameter(p.displayName, p.valueDisplayNames.getOrElse(value, value))
                        }
                        .filter(_.value.nonEmpty)
                )
            }
        }

    /** Folds one row per seat into one summary per match.
      *
      * This is where a list of matches is actually decided, rather than in the SQL that fetched it. What a row carries
      * is a fact -- this seat is pending, this is its deadline -- and what a summary carries is a reading of them: who
      * the match is waiting for, and when the turn being taken runs out. Those readings are rules, they will grow, and
      * they belong somewhere they can be read and changed without touching three queries.
      *
      * The rows arrive grouped by match and in the order the list wants, so this preserves both: `groupBy` would not,
      * and re-sorting afterwards would mean restating in Scala the ORDER BY the database has already applied.
      *
      * Grouped by the match alone, not by the match and the caller's seat, because a player plays at most one seat in a
      * match: a challenge takes one entry per player, and a tournament that takes more forfeits every seat of a player
      * but their strongest before play (`MultipleEntries`).
      */
    private def summarise(rows: List[MatchRepo.MatchSeatRow]): List[MatchSummary] =
        rows
            // Adjacent rows of the same match, which is what the queries' ORDER BY guarantees.
            .foldRight(List.empty[(MatchRepo.MatchSeatRow, List[MatchRepo.MatchSeatRow])]) {
                case (row, (head, seats) :: rest) if head.gameId == row.gameId && head.matchId == row.matchId =>
                    (row, row :: seats) :: rest
                case (row, groups) => (row, List(row)) :: groups
            }
            .map { (first, seats) =>
                // Whose turn it is: every seat still waited on. Usually one, but a game where several
                // players move at once has several, and a match that is over has none.
                val onTheClock = seats.filter(seat => seat.isSeatPending && !seat.isSeatCompleted)
                // The caller's seat and everyone else's: who they played, and where each finished.
                val (own, others) = seats.partition(_.seatParticipantId == first.callerParticipantId)
                MatchSummary(
                  gameId = first.gameId,
                  matchId = first.matchId,
                  gameName = first.gameName,
                  description = first.description,
                  completedAt = first.completedAt,
                  isCancelled = first.isCancelled,
                  isOwner = first.isOwner,
                  start = first.start,
                  // `due` is kept after a turn ends, so it is the caller's deadline only while it is their turn.
                  due = first.callerDue.filter(_ => first.isCallerPending),
                  isPending = first.isCallerPending,
                  participantId = first.callerParticipantId,
                  characterId = first.callerCharacterId,
                  timeLimit = first.timeLimit,
                  timeLimitKind = first.timeLimitKind,
                  timeLimitUnit = first.timeLimitUnit,
                  isLive = first.isLive,
                  whoseTurn = onTheClock.flatMap(_.seatNickname),
                  // The earliest, so a game where several move at once counts down to the first clock to
                  // run out, which is the first one anything happens on.
                  turnDue = onTheClock.flatMap(_.seatDue).minOption,
                  // A fact about the match, so it is the same on every row of it and comes off the
                  // first like the rest of them.
                  publicUrl = first.publicUrl,
                  hasPlayUrl = first.hasPlayUrl,
                  isFriendly = first.isFriendly,
                  archivedAt = first.archivedAt,
                  isArchiveExpired = first.isArchiveExpired,
                  resultSummary = first.resultSummary,
                  opponents = others
                      .map { seat =>
                          val player = seat.seatPlayerId.zip(seat.seatNickname).map(PublicPlayer.apply)
                          Opponent(player, seat.seatCharacter)
                      },
                  // Not for a match called off, whose results -- if any -- are not how it ended.
                  outcome =
                      if (first.isCancelled) None
                      else MatchOutcome.of(own.headOption.flatMap(_.seatRank), seats.flatMap(_.seatRank)),
                  eloDelta = if (first.isCancelled) None else own.headOption.flatMap(_.seatEloDelta),
                  character = own.headOption.flatMap(_.seatCharacter),
                  lastTurn = first.lastTurn
                )
            }

    private def withClocks(repo: MatchRepo, summaries: List[MatchSummary]): IO[List[MatchSummary]] =
        repo.clocksFor(summaries.map(s => (s.gameId, s.matchId))).map { rows =>
            val byMatch = rows
                .groupBy(row => (row.gameId, row.matchId))
                .view
                .mapValues(
                  _.map(row => PlayerClock(nickname = row.nickname, remaining = row.remaining, deadline = row.due))
                )
                .toMap
            summaries.map(s => byMatch.get((s.gameId, s.matchId)).fold(s)(clocks => s.copy(clocks = clocks)))
        }

    /** A window of the caller's completed list and the result rows of its matches, measured from the same `asOf`: the
      * page's own, which on a first ask only its answer says. The caller's completed list in one call, where it used to
      * take two in a row.
      */
    def completedWithResults(
        callerExternalId: String,
        games: GameScope,
        query: CompletedQuery
    ): IO[CompletedWithResults] =
        for {
            first <- completedAndOwed(callerExternalId = callerExternalId, games = games, query = query)
            (page, owed) = first
            rows <- results(
              callerExternalId = callerExternalId,
              games = games,
              query = query.copy(asOf = Some(page.asOf))
            )
        } yield CompletedWithResults(page = page, results = rows, owedResults = owed)

    /** How the caller's finished matches in one window of their completed list turned out: every seat, the winner
      * first. The window is read as [[completed]] reads it, so a query with the `asOf` that list answered with names
      * the same matches it showed.
      *
      * Scoped to the caller's own participation like the three lists above, so it needs no authorization rule of its
      * own — there is no parameter that could ask for anyone else's. Two queries for the whole window, not two per
      * match: the rows of the table, and what each seat spent getting there.
      */
    def results(
        callerExternalId: String,
        games: GameScope,
        query: CompletedQuery = CompletedQuery()
    ): IO[List[ParticipantResult]] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                caller <- resolveCaller(repos, callerExternalId)
                asOf <- query.asOf.fold(repos.matches.now)(IO.pure)
                span = MatchRepo.CompletedSpan(
                  from = query.from(asOf),
                  until = query.until(asOf),
                  games = games.narrowedTo(query.gameId)
                )
                rows <- repos.results.listForPlayer(caller.playerId, span)
                spent <- repos.results.timeTakenForPlayer(caller.playerId, span)
            } yield {
                val byParticipant = spent.map(row => (row.gameId, row.participantId) -> row.timeTaken).toMap
                rows.map { row =>
                    ParticipantResult(
                      gameId = row.gameId,
                      matchId = row.matchId,
                      participantId = row.participantId,
                      nickname = row.nickname,
                      roleName = row.roleName,
                      rank = row.rank,
                      scores = row.scores,
                      isWinner = row.isWinner,
                      isForfeit = row.isForfeit,
                      // Absent means nothing was recorded against this seat, which reads as zero — both
                      // for a player who never moved and for a match played before turns were kept.
                      timeTaken = byParticipant.getOrElse((row.gameId, row.participantId), Duration.ZERO),
                      eloStart = row.eloStart,
                      eloDelta = row.eloDelta
                    )
                }
            }
        }

    /** Calls a match off, at the request of the owner of the tournament it is played in -- a challenge's being its
      * challenger. A participant who merely entered cannot cancel: they agreed to play, which is not the same as having
      * called the match into being.
      *
      * Cancelling is refused once the match is over, in either sense. A completed match has a result and cancelling it
      * would contradict a fact the engine reported; a cancelled one is already cancelled, and saying so is more useful
      * than silently doing nothing.
      *
      * A cancel is two things done at once. The match becomes friendly, so that nothing it records moves a rating; and
      * every seat forfeits, so that it ends with a result as any other match does -- a loss by forfeit for everyone,
      * and no winner. It is also marked cancelled, which is what keeps it from being archived and has its engine told.
      * A tournament reads a forfeit in a cancelled match as no result at all (`TournamentStateRepo`), so that a match
      * called off scores nothing for anybody, and its owner may still rank it by hand (`TournamentRounds.decide`).
      *
      * The game engine is told afterwards, at the cancel url it gave when it created the game, so that it can drop the
      * match — by the listener the match's ending is queued to (`EndingService`), which tries again until it hears.
      * Whether or not it hears, matchmaker stops listening: [[GameEngineService]] refuses the move and result callbacks
      * for a cancelled match, and refuses to refresh it.
      *
      * Under the match's row lock, so that a cancel racing a result callback resolves one way or the other rather than
      * both writing; and under its tournament's before that, so that the owner who is allowed is the owner still, taken
      * in the order the rounds take them.
      */
    def cancel(gameId: GameId, matchId: MatchId, callerExternalId: String): IO[Match] =
        sessionPool
            .use { session =>
                val repos = Repos(session)

                session.transaction
                    .use { _ =>
                        for {
                            caller <- resolveCaller(repos, callerExternalId)
                            missing = NotFoundError(ErrorText.matches.notInGame)
                            // Read plainly for its tournament, which a match never changes, so that the tournament
                            // can be locked before the match is.
                            found <- repos.matches.read(gameId, matchId).flatMap(IO.fromOption(_)(missing))
                            tournament <- repos.tournaments
                                .readForUpdate(gameId, found.tournamentId)
                                .flatMap(IO.fromOption(_)(missing))
                            existing <- repos.matches.readForUpdate(gameId, matchId).flatMap(IO.fromOption(_)(missing))
                            _ <- IO.raiseUnless(tournament.owner == caller.playerId)(
                              UnauthorizedError(ErrorText.matches.cancelNotOwner)
                            )
                            // A tournament's match that has not begun is its tournament's to call off.
                            _ <- IO.raiseUnless(existing.status.hasBegun)(
                              ConflictError(ErrorText.matches.cancelNotBegun)
                            )
                            _ <- IO.raiseWhen(existing.isCompleted)(
                              ConflictError(ErrorText.matches.cancelCompleted)
                            )
                            _ <- IO.raiseWhen(existing.isCancelled)(
                              ConflictError(ErrorText.matches.alreadyCancelled)
                            )
                            cancelled = existing.copy(isFriendly = true, isCancelled = true)
                            _ <- repos.matches.update(cancelled)
                            // And the seats, in the same lock: a cancelled match is over, so nobody's turn
                            // is pending in it and no clock is still running. Completion says this seat by
                            // seat as it records what each player scored; a cancellation has nothing to
                            // record, so it says the one thing true of every seat at once.
                            //
                            // Not merely tidiness. Anything asking "is this seat still in play" could
                            // otherwise only answer it by joining `match` for the cancelled flag, because
                            // the seat did not know -- see `NotificationRepo.restampParticipants`.
                            _ <- repos.participants.completeForMatch(gameId, matchId)
                            /* Every seat loses by forfeit, tied for last and none of them a winner, as a timeout
                             * that catches every seat at once ends one. No rating change: the match was made
                             * friendly first. */
                            _ <- repos.results.createForfeitsForMatch(gameId, matchId)
                        } yield (cancelled, caller)
                    }
                    .flatMap { (cancelled, caller) =>
                        /* After the commit and outside the lock, and unable to fail the cancel -- the same
                         * terms every notification in this codebase is sent on. Everyone in the match except
                         * the owner, who called it off and is looking at the answer. */
                        notifications
                            .matchEnded(
                              repos = repos,
                              played = cancelled,
                              ending = MatchEnding.Cancelled,
                              except = Some(caller.playerId)
                            )
                            .as(cancelled)
                    }
            }
            // And the engine, by way of the match's ending: telling it is the listener's to do, and to try
            // again until it hears.
            .flatTap(cancelled => endings.ended(cancelled.gameId, cancelled.matchId))
            // And its tournament, with the session given back, since recording takes one of its own.
            .flatTap(cancelled => tournamentEnding(cancelled.gameId, cancelled.matchId))

    private def forCaller[A](
        callerExternalId: String
    )(query: (MatchRepo, PlayerId) => IO[A]): IO[A] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                player <- resolveCaller(repos, callerExternalId)
                result <- query(repos.matches, player.playerId)
            } yield result
        }

    /** The game's matches, for its admins to manage them from: an overall admin's or the game's own admins' to read,
      * since these are matches they may have no seat in. The running ones first, and at most
      * [[MatchService.gameMatchLimit]] of them altogether, so that a game with a long history answers with what is
      * being played and what was played lately rather than with everything. Given a player, only the matches they have
      * a seat in: what an admin manages from that player's page.
      */
    def listForGame(gameId: GameId, callerExternalId: String, player: Option[PlayerId] = None): IO[List[GameMatch]] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                caller <- resolveCaller(repos, callerExternalId)
                // Read plainly, like the list: nothing is written on the strength of it.
                allowed <-
                    if (caller.isAdmin) IO.pure(true)
                    else repos.gameAdmins.isAdmin(caller.playerId, gameId)
                _ <- IO.raiseUnless(allowed)(UnauthorizedError(ErrorText.matches.listNotAdmin))
                matches <- repos.matches.listForGame(
                  gameId = gameId,
                  limit = MatchService.gameMatchLimit,
                  player = player
                )
            } yield matches
        }

    /** Says whether the match is friendly: a game admin's to decide, or an overall admin's, and nobody else's — not
      * even the owner of the match's tournament. Saying what it already is changes nothing.
      *
      * A completed match may change too, and is re-rated when it does — see [[EloRatingService.reclassify]], which
      * refuses a change that would cascade into another match's rating. A match with a player in two of its seats can
      * only be friendly, since rating it would rate that player against themselves.
      *
      * Under the match's row lock, which [[MatchRepo.update]] rewrites whole, and with the caller's admin held FOR
      * SHARE so that losing it waits for this to land.
      *
      * A completed match made not friendly has its archive moved from the friendly bucket, which expires it, to the
      * permanent one — as part of this request, and before the change: the archive is copied first
      * ([[ArchiveService.prepareMove]]), the copy is recorded in the transaction that makes the change
      * ([[ArchiveService.recordMove]]), and the original is deleted once that has committed
      * ([[ArchiveService.finishMove]]). If the copy fails, or the change does, the request fails and the archive is
      * where it was. The copy is not made inside the transaction: S3 is not a thing to hold a transaction open across.
      * A match made friendly keeps its archive where it is — moving it would only put it where it can expire.
      */
    def setFriendly(gameId: GameId, matchId: MatchId, friendly: Boolean, callerExternalId: String): IO[Match] =
        for {
            // Whether to copy, decided before the transaction and without its locks, so that a caller the
            // transaction would refuse has nothing copied for them. Everything here is asked again under
            // the lock, and an answer that has changed is handled there.
            wanted <-
                if (friendly) IO.pure(false)
                else
                    sessionPool.use(session =>
                        val repos = Repos(session)
                        mayMoveArchive(
                          repos = repos,
                          gameId = gameId,
                          matchId = matchId,
                          callerExternalId = callerExternalId
                        )
                    )
            prepared <-
                if (wanted) archives.flatTraverse(_.prepareMove(gameId, matchId))
                else IO.pure(Option.empty[PreparedMove])
            decided <- sessionPool.use { session =>
                val repos = Repos(session)
                session.transaction.use { _ =>
                    for {
                        caller <- repos.players.readByExternalIdForShare(callerExternalId).flatMap {
                            case Some(player) => IO.pure(player)
                            case None         => IO.raiseError(UnauthorizedError(ErrorText.caller.unregistered))
                        }
                        allowed <-
                            if (caller.isAdmin) IO.pure(true)
                            else repos.gameAdmins.isAdminForShare(caller.playerId, gameId)
                        _ <- IO.raiseUnless(allowed)(
                          UnauthorizedError(ErrorText.matches.friendlyNotAdmin)
                        )
                        existing <- repos.matches.readForUpdate(gameId, matchId).flatMap {
                            case Some(m) => IO.pure(m)
                            case None =>
                                IO.raiseError(NotFoundError(ErrorText.matches.notInGame))
                        }
                        // Its seats are not yet rated before it begins, and rating is what this changes.
                        _ <- IO.raiseUnless(existing.status.hasBegun)(
                          ConflictError(ErrorText.matches.notBegun)
                        )
                        changed = existing.isFriendly != friendly
                        // A match that is not friendly is rated, and cannot rate a player against
                        // themselves. Its seats are written once, at its start, so read under the match's
                        // lock they are what they will be when it ends.
                        players <- repos.participants
                            .listForMatch(gameId, matchId)
                            .map(_.map((p, _, _) => p.playerId))
                        _ <- IO.raiseWhen(changed && !friendly && !EloRating.hasDistinctPlayers(players))(
                          ConflictError(ErrorText.matches.mustBeFriendly)
                        )
                        _ <- IO.whenA(changed && existing.isCompleted)(
                          EloRatingService.reclassify(
                            repos = repos,
                            gameId = gameId,
                            matchId = matchId,
                            friendly = friendly
                          )
                        )
                        moved <-
                            if (changed && existing.isCompleted && !friendly)
                                archives.fold(IO.pure(false))(
                                  _.recordMove(
                                    repos = repos,
                                    prepared = prepared,
                                    gameId = gameId,
                                    matchId = matchId
                                  )
                                )
                            else IO.pure(false)
                        classified = existing.copy(isFriendly = friendly)
                        _ <- IO.whenA(changed)(repos.matches.update(classified))
                    } yield (classified, moved, changed && existing.isCompleted)
                }
            }
            (classified, moved, rerated) = decided
            _ <- prepared.filter(_ => moved).traverse_(p => archives.traverse_(_.finishMove(p)))
            // Its players' ratings moved, and the leaderboard follows them in the listener, as it does a match's end.
            _ <- IO.whenA(rerated)(endings.ratingsChanged(gameId))
        } yield classified

    /* Whether this caller may make this match not friendly and it would then owe its archive a move:
     * read plainly, for deciding whether to copy before the transaction that decides everything again.
     * Whether the archive is in the friendly bucket is `ArchiveService.prepareMove`'s to ask. */
    private def mayMoveArchive(
        repos: Repos,
        gameId: GameId,
        matchId: MatchId,
        callerExternalId: String
    ): IO[Boolean] =
        repos.players.readByExternalId(callerExternalId).flatMap {
            case None => IO.pure(false)
            case Some(caller) =>
                for {
                    allowed <-
                        if (caller.isAdmin) IO.pure(true)
                        else repos.gameAdmins.isAdmin(caller.playerId, gameId)
                    found <- repos.matches.read(gameId, matchId)
                } yield allowed && found.exists(m => m.isCompleted && m.isFriendly)
        }

    private def resolveCaller(repos: Repos, callerExternalId: String) =
        repos.players.readByExternalId(callerExternalId).flatMap {
            case Some(player) => IO.pure(player)
            case None         => IO.raiseError(UnauthorizedError(ErrorText.caller.unregistered))
        }
}

object MatchService {

    /** How many matches [[MatchService.listForGame]] answers with at most. */
    val gameMatchLimit: Int = 50
}
