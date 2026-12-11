package com.vivi.matchmaker.model

/** A list an action's caller asks to have read back with the action's answer, after its commit: the `include` of an
  * action route (design/one-request-per-action-plan.md). Each is answered as its own route answers it, for the same
  * caller and game scope.
  *
  * In the model rather than beside its codecs in `shared/`, because the server's `ListedService` reads it and the
  * services do not compile `shared/`. Its codecs are `ListsJson`'s.
  */
enum Listed {

    /** `/me/home`'s answer: the completed window `query` names, none without one; the competitions the caller owns that
      * ended within `endedFrame`; the active games only `isWithGames`.
      */
    case Home(query: Option[CompletedQuery], endedFrame: CompletedFrame, isWithGames: Boolean)

    /** `/games/{g}/screen`'s answer, its completed list the first window of `frame`. `None` is the game the request
      * saved, allowed only on `POST /games`, which is how a new game's screen comes back with its making: the answer
      * names the game it read, so that the caller, who could not name it, knows whose screen it is.
      */
    case GameScreen(gameId: Option[GameId], frame: CompletedFrame)

    /** `/games/{g}/tournaments/{t}/screen`'s answer. `None` is the competition the request made, allowed only on `POST
      * /games/{g}/tournaments`.
      */
    case TournamentScreen(gameId: GameId, tournamentId: Option[TournamentId])

    /** `/me/matches/due`. */
    case Due

    /** `/me/matches`: the running matches, with those that may have ended. */
    case Running

    /** `/me/matches/completed`: the window of the caller's history `query` names, with its result rows. */
    case History(query: CompletedQuery)

    /** `/me/tournament-standings`: where the caller stands in each competition they are in. */
    case TournamentStandings

    /** `/me/tournaments`. */
    case MyTournaments

    /** `/me/tournaments/ended?frame=`. */
    case MyEndedTournaments(frame: CompletedFrame)

    /** `/me/tournament-choices`. */
    case TournamentChoices

    /** `/games/{g}/tournaments`. */
    case Tournaments(gameId: GameId)

    /** `/games/{g}/tournaments/{t}`. */
    case OneTournament(gameId: GameId, tournamentId: TournamentId)

    /** `/games/{g}/tournament-models`. */
    case TournamentModels(gameId: GameId)

    /** `/tournament-models`. */
    case AllTournamentModels

    /** `/me/engine-access`. */
    case BarredGames

    /** `/games/{g}/access?codesThrough=`. */
    case EngineAccess(gameId: GameId, codesThrough: Option[EngineAccessCodeId])

    /** `/games?activeOnly=true`: the active games, for the menu and every picker drawn from it. */
    case Games

    /** `/me/notifications`. */
    case NotificationSettings
}
