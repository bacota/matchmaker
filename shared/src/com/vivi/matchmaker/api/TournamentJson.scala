package com.vivi.matchmaker.api

import upickle.default.{ReadWriter, readwriter, macroRW}
import com.vivi.matchmaker.model._
import Json.given

/** The tournament half of the wire format, beside [[Json]] rather than in it: one object holding every codec grows past
  * what the Scala.js compiler's stack will take while it expands them.
  *
  * The design and the state are the model's own codecs, which the server's services share, re-exported by name rather
  * than imported so that nothing here is ambiguous. Import `TournamentJson.given` beside `Json.given`.
  */
object TournamentJson {
    given ReadWriter[com.vivi.matchmaker.model.tournament.TournamentDesign] =
        com.vivi.matchmaker.model.tournament.TournamentCodecs.designRW
    given ReadWriter[com.vivi.matchmaker.model.tournament.TournamentState] =
        com.vivi.matchmaker.model.tournament.TournamentCodecs.stateRW
    given ReadWriter[TournamentStatus] = readwriter[String].bimap(_.code, TournamentStatus.fromCode)
    given ReadWriter[TournamentMatchStatus] = readwriter[String].bimap(_.code, TournamentMatchStatus.fromCode)
    given ReadWriter[TournamentSettings] = macroRW
    given ReadWriter[Tournament] = macroRW
    given ReadWriter[TournamentEntry] = macroRW
    given ReadWriter[TournamentInvitation] = macroRW
    given ReadWriter[TournamentRequest] = macroRW
    given ReadWriter[TournamentModel] = macroRW
    given ReadWriter[TournamentModelSync] = macroRW
    given ReadWriter[Entrant] = macroRW
    given ReadWriter[PlayerName] = macroRW
    given ReadWriter[InvitedCharacter] = macroRW
    given ReadWriter[TournamentSummary] = macroRW
    given ReadWriter[TournamentSeatView] = macroRW
    given ReadWriter[RolePreference] = macroRW
    given ReadWriter[SeatPreferences] = macroRW
    given ReadWriter[EntryPreferences] = macroRW
    given ReadWriter[CreateFailure] = macroRW
    given ReadWriter[TournamentMatchView] = macroRW
    given ReadWriter[TournamentDetail] = macroRW
    given ReadWriter[TournamentStanding] = macroRW

    /** A challenge as it is offered, and as its screens list it. */

    /** Entering a tournament: with which character, in a character game, and with the entry's preferences for the
      * roles, in a game whose roles are bid for, when they are stated as it enters. `None` states none, leaving them to
      * be stated later; `Some(Nil)` states no preference. `message` is what the player wrote as they entered, quoted in
      * the mail that tells the owner (design/entry-and-turn-messages-plan.md); absent, or blank, says nothing.
      */
    case class EnterRequest(
        characterId: Option[CharacterId] = None,
        preferences: Option[List[RolePreference]] = None,
        message: Option[String] = None
    )
    given ReadWriter[EnterRequest] = macroRW

    given ReadWriter[TournamentChoice] = macroRW
    given ReadWriter[EntrantRank] = macroRW

    /** A seat's choice of role. */
    case class ChooseRoleRequest(gameRoleId: GameRoleId)
    given ReadWriter[ChooseRoleRequest] = macroRW

    /** A seat's ranking of its match's roles, or an entry's standing ranking of the game's, best first, with the bid
      * made on each it bids on, in a game whose roles are bid for. Empty is no preference. It replaces whatever the
      * seat or the entry sent before.
      */
    case class PreferencesRequest(preferences: List[RolePreference])
    given ReadWriter[PreferencesRequest] = macroRW

    /** The owner's ranks for a match decided by hand, one per seat. */
    case class DecideRequest(ranks: List[EntrantRank])
    given ReadWriter[DecideRequest] = macroRW

    /** The round a start began, or none if it finished the tournament. */
    case class RoundStarted(round: Option[Int])
    given ReadWriter[RoundStarted] = macroRW

    /** Inviting a player to a tournament of a plain game, with what the owner wrote to them, quoted in the mail that
      * tells them.
      */
    case class TournamentInvite(playerId: PlayerId, message: Option[String] = None)
    given ReadWriter[TournamentInvite] = macroRW

    /** Inviting a character to a tournament of a character game, with what the owner wrote to the character's owner,
      * quoted in the mail that tells them.
      */
    case class TournamentCharacterInvite(characterId: CharacterId, message: Option[String] = None)
    given ReadWriter[TournamentCharacterInvite] = macroRW

    /** A game's screen as it is opened, in one answer: `GET /games/{gameId}/screen`. Here rather than in [[Json]]
      * because it holds competitions and their formats, whose codecs are these.
      *
      * `completed` is the caller's completed list in the game, its window with the result rows of its matches, as
      * `/me/matches/completed` answers it. `allTournamentModels` is absent but for a caller who administers the game,
      * and `standing` -- the caller's overall rating -- when they have none in it. `leaderboard` is the overall board's
      * first page; a role's is asked for when the role is chosen. `publicMatches` is the first page of the game's
      * public matches, running and finished, anybody's, for watching.
      *
      * `due`, `running`, `myTournaments` and `tournamentChoices` are the caller's lists as [[HomeScreen]] has them,
      * every game's rather than this one's: the screen shows this game's slice of the one copy the UI holds.
      */
    case class GameScreen(
        due: Seq[MatchSummary],
        running: RunningMatches,
        myTournaments: Seq[TournamentSummary],
        tournamentChoices: Seq[TournamentChoice],
        completed: Json.MyCompletedPage,
        tournaments: Seq[TournamentSummary],
        tournamentModels: Seq[TournamentModel],
        allTournamentModels: Option[Seq[TournamentModel]] = None,
        characters: Seq[Character[String]],
        admins: Seq[GameAdmin],
        barredGames: Seq[GameId],
        leaderboard: Leaderboard,
        standing: Option[EloRating] = None,
        publicMatches: PublicMatches = PublicMatches.empty
    )
    given ReadWriter[GameScreen] = macroRW

    /** The main page's lists in one answer: `GET /me/home`. Every list but the caller (`/me`), which stays a request of
      * its own.
      *
      * `running` is the caller's running matches as `/me/matches` answers them, with those that may have ended.
      * `completed` is the caller's completed window with its result rows, as `/me/matches/completed` answers it: every
      * game's, or one game's when the request names it; none when the request left it out (`completed=none`).
      * `myEndedTournaments` are those the caller owns that ended within the frame asked for, and `games` the active
      * games.
      */
    case class HomeScreen(
        due: Seq[MatchSummary],
        running: RunningMatches,
        completed: Option[Json.MyCompletedPage] = None,
        myTournaments: Seq[TournamentSummary],
        myEndedTournaments: Seq[TournamentSummary],
        tournamentChoices: Seq[TournamentChoice],
        tournamentStandings: Seq[TournamentStanding],
        games: Option[Seq[Game]] = None
    )
    given ReadWriter[HomeScreen] = macroRW

    /** A competition's page as it is opened, in one answer: `GET /games/{gameId}/tournaments/{tournamentId}/screen`.
      *
      * `tournamentModels` are the formats the game offers and `admins` its admins, for the Edit form; `barredGames` the
      * games the caller may not play, and `characters` theirs in the game, for the Enter row -- empty in a plain game.
      */
    case class TournamentScreen(
        detail: TournamentDetail,
        tournamentModels: Seq[TournamentModel],
        admins: Seq[GameAdmin],
        barredGames: Seq[GameId],
        characters: Seq[Character[String]]
    )
    given ReadWriter[TournamentScreen] = macroRW

}
