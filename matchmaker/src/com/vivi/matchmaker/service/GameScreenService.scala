package com.vivi.matchmaker.service

import com.vivi.matchmaker.ErrorText
import cats.effect.IO
import com.vivi.matchmaker.model._

/** Everything a game's screen shows when it is opened, for [[GameScreenService.screen]].
  *
  * `results` are the result rows of the matches in `completed`, measured from its `asOf`. `allTournamentModels` is
  * there only for a caller who administers the game, the one reader of the formats panel it feeds. `standing` is the
  * caller's own overall rating, `None` when they have none in the game, and `leaderboard` the overall board's first
  * page.
  */
case class GameScreenSections[T](
    completed: CompletedPage,
    results: List[ParticipantResult],
    tournaments: List[TournamentSummary],
    tournamentModels: List[TournamentModel],
    allTournamentModels: Option[List[TournamentModel]],
    characters: List[Character[T]],
    admins: List[GameAdmin],
    barredGames: List[GameId],
    leaderboard: Leaderboard,
    standing: Option[EloRating]
)

/** The game screen's sections in one call: what the screen used to ask for in ten requests, each a gateway and Lambda
  * invocation of its own.
  *
  * Composed from the services each section's own route calls, so that what a section is allowed to see is decided in
  * one place, theirs. Read-only, so no transaction: the sections may see slightly different moments, as the separate
  * requests did. One after another rather than in parallel, since each borrows a session of its own from a pool of
  * four, and they are a few milliseconds each. All or nothing: a section that fails fails the call.
  */
class GameScreenService[T](
    players: PlayerService,
    matches: MatchService,
    tournaments: TournamentService[T],
    tournamentModels: TournamentModelService[T],
    characters: CharacterService[T],
    gameAdmins: GameAdminService[T],
    engineAccess: EngineAccessService[T],
    ratings: EloRatingService[T]
) {

    /** The game's screen for the caller, its completed list the window `query` names in the games `games` allows.
      * `query`'s own game is ignored: the list is always this game's.
      *
      * An unknown game is the `NotFoundError` its admins' list raises, which is the first section asked.
      */
    def screen(
        gameId: GameId,
        callerExternalId: String,
        games: GameScope,
        query: CompletedQuery
    ): IO[GameScreenSections[T]] = {
        val inGame = query.copy(gameId = Some(gameId))
        for {
            caller <- players.me(callerExternalId)
            admins <- gameAdmins.list(gameId, callerExternalId)
            completed <- matches.completed(callerExternalId = callerExternalId, games = games, query = inGame)
            // From the moment the list was measured from, which on a first ask only its answer says.
            results <- matches.results(
              callerExternalId = callerExternalId,
              games = games,
              query = inGame.copy(asOf = Some(completed.asOf))
            )
            open <- tournaments.listForGame(gameId, callerExternalId)
            offered <- tournamentModels.list(gameId, callerExternalId)
            // The rule `GameAdmins.require` applies: an overall admin, or one of the game's own -- the rows just read.
            isAdministering = caller.isAdmin || admins.exists(_.player.playerId == caller.playerId)
            all <- if (isAdministering) tournamentModels.listAll(callerExternalId).map(Some(_)) else IO.pure(None)
            owned <- characters.listForGame(gameId, callerExternalId)
            barred <- engineAccess.barred(callerExternalId, games)
            board <- ratings.leaderboard(gameId = gameId, page = 0, callerExternalId = callerExternalId)
            standing <- ratings
                .standing(gameId = gameId, playerId = caller.playerId, callerExternalId = callerExternalId)
                .map(Option(_))
                // No rating yet is something the screen says, not a failure; every other error still is one.
                .recover { case NotFoundError(message) if message == ErrorText.rating.none => None }
        } yield GameScreenSections(
          completed = completed,
          results = results,
          tournaments = open,
          tournamentModels = offered,
          allTournamentModels = all,
          characters = owned,
          admins = admins,
          barredGames = barred,
          leaderboard = board,
          standing = standing
        )
    }
}
