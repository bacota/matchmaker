package com.vivi.matchmaker.service

import cats.effect.IO
import com.vivi.matchmaker.model._

/** Another player's page as it is opened: their public matches still running, which its rows count game by game; the
  * first page of their public matches, running and finished; and their record in each game, overall and by role.
  */
case class PlayerScreenSections(
    running: List[MatchSummary],
    publicMatches: PublicMatches,
    records: List[GameRecord]
)

/** A character's page as it is opened: the character as anybody may see it, its public matches still running, and a
  * window of those it has finished.
  */
case class CharacterScreenSections(profile: CharacterProfile, running: List[MatchSummary], completed: CompletedPage)

/** The two pages about somebody else, a player's and a character's, each in one call: what each used to ask for in two
  * or three requests.
  *
  * Shaped as [[GameScreenService]] is: composed from the services each list's own route calls, so the rule for which
  * matches are shown -- only those marked public -- stays theirs; read-only, one call after another, all or nothing.
  */
class PublicScreenService[T](
    matches: MatchService,
    characters: CharacterService[T],
    ratings: EloRatingService[T]
) {

    /** `playerId`'s page for the caller, in the games `games` allows, its public list from its first page. Their
      * records are of every rated match, public or not, as the leaderboards' are.
      */
    def player(callerExternalId: String, playerId: PlayerId, games: GameScope): IO[PlayerScreenSections] =
        for {
            running <- matches.publicActive(callerExternalId = callerExternalId, playerId = playerId, games = games)
            publicMatches <- matches.playerPublic(
              callerExternalId = callerExternalId,
              playerId = playerId,
              games = games,
              page = 0
            )
            records <- ratings.records(playerId = playerId, callerExternalId = callerExternalId, games = games)
        } yield PlayerScreenSections(running = running, publicMatches = publicMatches, records = records)

    /** A character's page for the caller, its finished list the window `query` names. The profile is asked first, so an
      * unknown character fails as `/games/{g}/characters/{c}` does.
      */
    def character(
        callerExternalId: String,
        gameId: GameId,
        characterId: CharacterId,
        query: CompletedQuery
    ): IO[CharacterScreenSections] =
        for {
            profile <- characters.profile(
              gameId = gameId,
              characterId = characterId,
              callerExternalId = callerExternalId
            )
            running <- matches.characterActive(
              callerExternalId = callerExternalId,
              gameId = gameId,
              characterId = characterId
            )
            completed <- matches.characterCompleted(
              callerExternalId = callerExternalId,
              gameId = gameId,
              characterId = characterId,
              query = query
            )
        } yield CharacterScreenSections(profile = profile, running = running, completed = completed)
}
