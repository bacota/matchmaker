package com.vivi.matchmaker.service

import cats.effect.IO
import cats.syntax.traverse._
import com.vivi.matchmaker.model._

/** Everything the main page shows from its lists, for [[HomeScreenService.home]], apart from the caller themselves
  * (`/me`).
  *
  * `running` is the caller's running matches, with those that may have ended. `history` is the caller's completed list,
  * a window with its matches' result rows: every game's, or one game's when the query names it; none when none was
  * asked for. `myEndedTournaments` are the competitions the caller owns that ended within the frame asked for. `games`
  * are the active games, for the menu.
  */
case class HomeSections(
    due: List[MatchSummary],
    running: RunningMatches,
    history: Option[CompletedWithResults],
    myTournaments: List[TournamentSummary],
    myEndedTournaments: List[TournamentSummary],
    tournamentChoices: List[TournamentChoice],
    tournamentStandings: List[TournamentStanding],
    games: Option[List[Game]]
)

/** The main page's lists in one call: what signing in used to ask for in eight requests, each a gateway and Lambda
  * invocation of its own.
  *
  * Shaped as [[GameScreenService]] is. Composed from the services each list's own route calls, with the scope that
  * route passes, so that what a list may show is decided in one place, theirs. Read-only, so no transaction; one call
  * after another, since each borrows a session of its own; all or nothing.
  *
  * One list stays out: `/me`, because its 403 is how an unregistered player is recognised, and folded in here any
  * section's failure would look like that. No section asks an engine, so none waits on one: the running matches and the
  * history report the matches an engine should be asked about, and `POST /me/matches/check` asks
  * (design/engine-checks-follow-up-plan.md).
  */
class HomeScreenService[T](
    players: PlayerService,
    matches: MatchService,
    tournaments: TournamentService[T],
    rounds: TournamentRounds[T],
    games: GameService[T]
) {

    /** The main page's lists for the caller, in the games `scope` allows: the completed window `query` names (its
      * `gameId` narrowing it to one game, for a game's screen), and the ended competitions of the last `endedFrame`.
      *
      * No `query`, no history: a screen that shows none of the caller's completed lists reloads the rest without paying
      * for the heaviest read here, a window of matches with every result row of each. Without `withGames`, no games: a
      * reload because a match has ended asks again only for what an ending can change.
      *
      * A caller with no player fails as `/me` does, which is the first thing asked.
      */
    def home(
        callerExternalId: String,
        scope: GameScope,
        query: Option[CompletedQuery],
        endedFrame: CompletedFrame,
        withGames: Boolean = true
    ): IO[HomeSections] =
        for {
            _ <- players.me(callerExternalId)
            due <- matches.due(callerExternalId, scope)
            running <- matches.running(callerExternalId, scope)
            history <- query.traverse(window =>
                matches.completedWithResults(callerExternalId = callerExternalId, games = scope, query = window)
            )
            mine <- tournaments.mine(callerExternalId, scope)
            ended <- tournaments.endedOwned(callerExternalId = callerExternalId, frame = endedFrame, games = scope)
            choices <- rounds.choicesFor(callerExternalId, scope)
            standings <- tournaments.standings(callerExternalId, scope)
            active <- Option
                .when(withGames)(games.list(callerExternalId = callerExternalId, games = scope, activeOnly = true))
                .sequence
        } yield HomeSections(
          due = due,
          running = running,
          history = history,
          myTournaments = mine,
          myEndedTournaments = ended,
          tournamentChoices = choices,
          tournamentStandings = standings,
          games = active
        )
}
