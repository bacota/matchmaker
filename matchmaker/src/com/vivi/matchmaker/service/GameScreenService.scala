package com.vivi.matchmaker.service

import com.vivi.matchmaker.ErrorText
import cats.effect.IO
import cats.syntax.all.*
import com.vivi.matchmaker.model._

/** Everything a game's screen shows when it is opened, for [[GameScreenService.screen]].
  *
  * `due`, `running`, `myTournaments` and `tournamentChoices` are the caller's lists as the main page reads them, every
  * game's in the scope rather than this one's: the store holds one copy of each, which the screen shows a slice of, and
  * a list cut to one game would take the other games' rows off the main page. Read here so that arriving at a game
  * shows the matches and competitions as they are now -- a challenge accepted since the last full load, above all.
  *
  * `history` is the caller's completed list in the game, a window with its matches' result rows. `allTournamentModels`
  * is there only for a caller who administers the game, the one reader of the formats panel it feeds. `standing` is the
  * caller's own overall rating, `None` when they have none in the game, and `leaderboard` the overall board's first
  * page. `publicMatches` is the first page of the game's public matches, running and finished, anybody's.
  */
case class GameScreenSections[T](
    due: List[MatchSummary],
    running: RunningMatches,
    myTournaments: List[TournamentSummary],
    tournamentChoices: List[TournamentChoice],
    history: CompletedWithResults,
    tournaments: List[TournamentSummary],
    tournamentModels: List[TournamentModel],
    allTournamentModels: Option[List[TournamentModel]],
    characters: List[Character[T]],
    admins: List[GameAdmin],
    barredGames: List[GameId],
    leaderboard: Leaderboard,
    standing: Option[EloRating],
    publicMatches: PublicMatches
)

/** The game screen's sections in one call: what the screen used to ask for in ten requests, each a gateway and Lambda
  * invocation of its own.
  *
  * Composed from the services each section's own route calls, so that what a section is allowed to see is decided in
  * one place, theirs. Read-only, so no transaction: the sections may see slightly different moments, as the separate
  * requests did. One after another, as they are a few milliseconds each -- but for the main page's four lists, which
  * are read at once: they are what arriving at a game added to the screen, every game's rather than this one's, and
  * read in turn they lengthened every load by four reads. Each is a session of its own, and the pool grows past the
  * sessions it keeps as a request needs more. All or nothing: a section that fails fails the call.
  */
class GameScreenService[T](
    players: PlayerService,
    matches: MatchService,
    tournaments: TournamentService[T],
    rounds: TournamentRounds[T],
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
            // The main page's four lists, at once: see the class's note.
            mainLists <- (
              matches.due(callerExternalId, games),
              matches.running(callerExternalId, games),
              tournaments.mine(callerExternalId, games),
              rounds.choicesFor(callerExternalId, games)
            ).parTupled
            (due, running, mine, choices) = mainLists
            history <- matches.completedWithResults(callerExternalId = callerExternalId, games = games, query = inGame)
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
            watchable <- matches.gamePublicFor(caller = caller, gameId = gameId, page = 0)
        } yield GameScreenSections(
          due = due,
          running = running,
          myTournaments = mine,
          tournamentChoices = choices,
          history = history,
          tournaments = open,
          tournamentModels = offered,
          allTournamentModels = all,
          characters = owned,
          admins = admins,
          barredGames = barred,
          leaderboard = board,
          standing = standing,
          publicMatches = watchable
        )
    }
}
