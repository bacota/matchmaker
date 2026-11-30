package com.vivi.matchmaker.service

import cats.effect.IO
import com.vivi.matchmaker.model._

/** Everything a competition's page shows as it is opened, for [[TournamentScreenService.screen]].
  *
  * `tournamentModels` are the formats its game offers and `admins` the game's admins, for its Edit form: only an admin
  * may make it rated. `barredGames` are the games the caller may not play, and `characters` the caller's own in its
  * game, for the Enter row: empty in a plain game.
  */
case class TournamentScreenSections[T](
    detail: TournamentDetail,
    tournamentModels: List[TournamentModel],
    admins: List[GameAdmin],
    barredGames: List[GameId],
    characters: List[Character[T]]
)

/** A competition's page in one call, in place of the four requests it used to make on arrival -- and of the fifth its
  * Enter row made each time a character game's page was drawn again.
  *
  * Shaped as [[GameScreenService]] is: composed from the services each section's own route calls, read-only and so
  * without a transaction, one call after another, all or nothing.
  */
class TournamentScreenService[T](
    tournaments: TournamentService[T],
    tournamentModels: TournamentModelService[T],
    gameAdmins: GameAdminService[T],
    engineAccess: EngineAccessService[T],
    characters: CharacterService[T]
) {

    /** The competition's page for the caller, with the barred games of those `games` allows.
      *
      * The detail is asked first, so a competition that is not in the game, or one the caller may not see, fails as
      * `/games/{g}/tournaments/{t}` does.
      */
    def screen(
        gameId: GameId,
        tournamentId: TournamentId,
        callerExternalId: String,
        games: GameScope
    ): IO[TournamentScreenSections[T]] =
        for {
            detail <- tournaments.detail(
              gameId = gameId,
              tournamentId = tournamentId,
              callerExternalId = callerExternalId
            )
            offered <- tournamentModels.list(gameId, callerExternalId)
            admins <- gameAdmins.list(gameId, callerExternalId)
            barred <- engineAccess.barred(callerExternalId, games)
            owned <- characters.listForGame(gameId, callerExternalId)
        } yield TournamentScreenSections(
          detail = detail,
          tournamentModels = offered,
          admins = admins,
          barredGames = barred,
          characters = owned
        )
}
