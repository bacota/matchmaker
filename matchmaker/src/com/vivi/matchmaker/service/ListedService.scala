package com.vivi.matchmaker.service

import scala.util.Try
import cats.effect.IO
import cats.syntax.traverse._
import com.vivi.matchmaker.model._

/** One list read by [[ListedService]]: what was asked, and what its own service call answered, or how it failed.
  *
  * One case per [[Listed]] case, each holding the model its route answers with, which the API writes out as that route
  * would.
  */
enum ListedRead[T] {
    case Home(asked: Listed.Home, read: Try[HomeSections])
    case GameScreen(asked: Listed.GameScreen, read: Try[GameScreenSections[T]])
    case TournamentScreen(asked: Listed.TournamentScreen, read: Try[TournamentScreenSections[T]])
    case Due(read: Try[List[MatchSummary]])
    case Running(read: Try[RunningMatches])
    case History(asked: Listed.History, read: Try[CompletedWithResults])
    case TournamentStandings(read: Try[List[TournamentStanding]])
    case MyTournaments(read: Try[List[TournamentSummary]])
    case MyEndedTournaments(asked: Listed.MyEndedTournaments, read: Try[List[TournamentSummary]])
    case TournamentChoices(read: Try[List[TournamentChoice]])
    case Tournaments(asked: Listed.Tournaments, read: Try[List[TournamentSummary]])
    case OneTournament(asked: Listed.OneTournament, read: Try[TournamentDetail])
    case TournamentModels(asked: Listed.TournamentModels, read: Try[List[TournamentModel]])
    case AllTournamentModels(read: Try[List[TournamentModel]])
    case BarredGames(read: Try[List[GameId]])
    case EngineAccess(asked: Listed.EngineAccess, read: Try[com.vivi.matchmaker.model.EngineAccess])
    case Games(read: Try[List[Game]])
    case NotificationSettings(read: Try[com.vivi.matchmaker.model.NotificationSettings])
}

/** The lists an action's caller names in `include`, read back for them after the action has committed
  * (design/one-request-per-action-plan.md): one request for an action and what it changed, in place of the action and a
  * reload of each list.
  *
  * Each list is read by the service call its own route makes, with the same scope and arguments, so what it may show is
  * decided in one place, theirs; the three screens go through their screen services. Read-only, so no transaction, and
  * never inside the action's: the lists see what it wrote and widen none of its locks. One after another, as
  * [[HomeScreenService]] reads, and each on its own: a list that fails fails only its own answer, since the action is
  * committed by then.
  *
  * It knows how to read each list, not which action changes which: the caller names them.
  */
class ListedService[T](
    matches: MatchService,
    tournaments: TournamentService[T],
    tournamentModels: TournamentModelService[T],
    rounds: TournamentRounds[T],
    engineAccess: EngineAccessService[T],
    games: GameService[T],
    notifications: NotificationService,
    homeScreen: HomeScreenService[T],
    gameScreen: GameScreenService[T],
    tournamentScreen: TournamentScreenService[T]
) {

    /** Every list `wanted` names, for the caller in the games `scope` allows, in the order asked. `made` is the
      * competition the action made, for a `TournamentScreen` with no competition of its own; with none, that list fails
      * as a request that names no competition would. `madeGame` is the game the action saved, for a `GameScreen` with
      * no game of its own, and the answer names it.
      */
    def read(
        callerExternalId: String,
        scope: GameScope,
        wanted: Seq[Listed],
        made: Option[TournamentId],
        madeGame: Option[GameId] = None
    ): IO[Seq[ListedRead[T]]] =
        wanted.toList.traverse(
          one(callerExternalId = callerExternalId, scope = scope, made = made, madeGame = madeGame)
        )

    private def one(
        callerExternalId: String,
        scope: GameScope,
        made: Option[TournamentId],
        madeGame: Option[GameId]
    )(
        listed: Listed
    ): IO[ListedRead[T]] = {
        def attempt[A](io: IO[A]): IO[Try[A]] = io.attempt.map(_.toTry)
        listed match {
            case asked: Listed.Home =>
                attempt(
                  homeScreen.home(
                    callerExternalId = callerExternalId,
                    scope = scope,
                    query = asked.query,
                    endedFrame = asked.endedFrame,
                    withGames = asked.isWithGames
                  )
                ).map(ListedRead.Home(asked, _))
            case asked: Listed.GameScreen =>
                asked.gameId.orElse(madeGame) match {
                    case Some(id) =>
                        attempt(
                          gameScreen.screen(
                            gameId = id,
                            callerExternalId = callerExternalId,
                            games = scope,
                            query = CompletedQuery(frame = asked.frame)
                          )
                        ).map(ListedRead.GameScreen(asked.copy(gameId = Some(id)), _))
                    case None =>
                        attempt(
                          IO.raiseError(
                            ValidationError(com.vivi.matchmaker.ErrorText.request.includeGameMadeElsewhere)
                          )
                        ).map(ListedRead.GameScreen(asked, _))
                }
            case asked: Listed.TournamentScreen =>
                attempt(
                  asked.tournamentId.orElse(made) match {
                      case Some(id) =>
                          tournamentScreen.screen(
                            gameId = asked.gameId,
                            tournamentId = id,
                            callerExternalId = callerExternalId,
                            games = scope
                          )
                      case None =>
                          IO.raiseError(ValidationError(com.vivi.matchmaker.ErrorText.request.includeMadeElsewhere))
                  }
                ).map(ListedRead.TournamentScreen(asked, _))
            case Listed.Due =>
                attempt(matches.due(callerExternalId, scope)).map(ListedRead.Due(_))
            case Listed.Running =>
                attempt(matches.running(callerExternalId, scope)).map(ListedRead.Running(_))
            case asked: Listed.History =>
                attempt(
                  matches.completedWithResults(callerExternalId = callerExternalId, games = scope, query = asked.query)
                ).map(ListedRead.History(asked, _))
            case Listed.TournamentStandings =>
                attempt(tournaments.standings(callerExternalId, scope)).map(ListedRead.TournamentStandings(_))
            case Listed.MyTournaments =>
                attempt(tournaments.mine(callerExternalId, scope)).map(ListedRead.MyTournaments(_))
            case asked: Listed.MyEndedTournaments =>
                attempt(tournaments.endedOwned(callerExternalId = callerExternalId, frame = asked.frame, games = scope))
                    .map(ListedRead.MyEndedTournaments(asked, _))
            case Listed.TournamentChoices =>
                attempt(rounds.choicesFor(callerExternalId, scope)).map(ListedRead.TournamentChoices(_))
            case asked: Listed.Tournaments =>
                attempt(tournaments.listForGame(asked.gameId, callerExternalId)).map(ListedRead.Tournaments(asked, _))
            case asked: Listed.OneTournament =>
                attempt(
                  tournaments.detail(
                    gameId = asked.gameId,
                    tournamentId = asked.tournamentId,
                    callerExternalId = callerExternalId
                  )
                ).map(ListedRead.OneTournament(asked, _))
            case asked: Listed.TournamentModels =>
                attempt(tournamentModels.list(asked.gameId, callerExternalId))
                    .map(ListedRead.TournamentModels(asked, _))
            case Listed.AllTournamentModels =>
                attempt(tournamentModels.listAll(callerExternalId)).map(ListedRead.AllTournamentModels(_))
            case Listed.BarredGames =>
                attempt(engineAccess.barred(callerExternalId, scope)).map(ListedRead.BarredGames(_))
            case asked: Listed.EngineAccess =>
                attempt(
                  engineAccess.access(
                    gameId = asked.gameId,
                    codesThrough = asked.codesThrough,
                    callerExternalId = callerExternalId
                  )
                ).map(ListedRead.EngineAccess(asked, _))
            case Listed.Games =>
                attempt(games.list(callerExternalId = callerExternalId, games = scope, activeOnly = true))
                    .map(ListedRead.Games(_))
            case Listed.NotificationSettings =>
                attempt(notifications.mine(callerExternalId, scope)).map(ListedRead.NotificationSettings(_))
        }
    }
}
