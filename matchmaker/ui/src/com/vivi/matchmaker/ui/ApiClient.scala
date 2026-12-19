package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.scalajs.js
import scala.util.Try
import org.scalajs.dom
import org.scalajs.dom.{HttpMethod, RequestInit}
import upickle.default.{ReadWriter, read, write}
import com.vivi.matchmaker.api.Json
import com.vivi.matchmaker.api.Json.given
import com.vivi.matchmaker.api.TournamentJson
import com.vivi.matchmaker.api.TournamentJson.given
import com.vivi.matchmaker.api.{Acted, ListedAnswer}
import com.vivi.matchmaker.api.ListsJson.given
import com.vivi.matchmaker.model._

/** A failed request, carrying the status so callers can distinguish the cases that mean something: 403 on `/me` means
  * "signed in but not registered", 401 means the token is no good.
  *
  * `lists` are those a refused action read back for its `include` (`Store.act`), apart from the status and message so
  * that a match on those two goes on meaning what it did.
  */
case class ApiError(status: Int, message: String)(val lists: Seq[ListedAnswer] = Nil)
    extends RuntimeException(s"$status: $message")

/** The HTTP API, as the browser sees it.
  *
  * Every method sends the Cognito ID token as a bearer token; API Gateway's JWT authorizer verifies it and the function
  * reads the caller's identity from the token's claims. Nothing here sends a player id to say who is calling, because
  * nothing here could be trusted to.
  *
  * Request and response bodies use `Json` from the shared sources — literally the same codecs the server encodes with,
  * so the two cannot drift.
  */
object ApiClient {

    def me(): Future[Player] = get[Player]("/me")

    /** A one-time code for opening game `request.gameId`'s engine page signed in: see `Auth.handOff`. */
    def handOff(request: Json.HandOffRequest): Future[Json.HandOff] =
        send[Json.HandOff](method = HttpMethod.POST, path = "/handoffs", body = Some(write(request)))

    /** Creates the caller's player. Their address is not sent: the server takes it from the verified claim of the ID
      * token this request carries, so a new player can be written to from the moment they exist.
      */
    def register(nickname: String, include: Seq[Listed]): Future[Acted[Player]] =
        acting[Player](
          method = HttpMethod.POST,
          path = "/register",
          body = Some(write(Json.RegisterRequest(nickname))),
          include = include
        )

    /** Renames the caller. The server takes the player from the token, so there is no id to send and no way to rename
      * anyone else.
      */
    def updateNickname(nickname: String): Future[Player] =
        send[Player](method = HttpMethod.PUT, path = "/me", body = Some(write(Json.NicknameRequest(nickname))))

    /** Asks matchmaker to record the address the token says the player signs in with, so that its copy — what it sends
      * notifications to — matches Cognito's.
      *
      * Nothing is sent but the token: the server reads the address from the token's verified `email` claim, so the
      * request has to carry a token issued after any change, which is why its callers send it at sign-in and after a
      * reissue. See `Store.syncEmail`. Its answer carries the notification settings when `include` names them: a
      * suppression is held against the address replaced.
      */
    def updateEmail(include: Seq[Listed]): Future[Acted[Player]] =
        acting[Player](method = HttpMethod.PUT, path = "/me/email", body = None, include = include)

    def dueMatches(): Future[Seq[MatchSummary]] = get[Seq[MatchSummary]]("/me/matches/due")

    def activeMatches(): Future[RunningMatches] = get[RunningMatches]("/me/matches")

    /** One window of the caller's finished matches — see `CompletedQuery` — with the result rows of its matches,
      * measured from the same `asOf`.
      */
    def completedMatches(query: CompletedQuery): Future[Json.MyCompletedPage] =
        get[Json.MyCompletedPage]("/me/matches/completed" + completedQueryString(query))

    /** Players whose nickname begins with `prefix`, case insensitively, and whether there were more than the answer
      * shows.
      *
      * The prefix goes in the query string encoded, because a nickname may contain anything somebody can type -- a `&`
      * or a `#` unencoded would truncate the search or be read as part of the url.
      */
    def searchPlayers(prefix: String): Future[PlayerSearchResult] =
        get[PlayerSearchResult](s"/players?prefix=${js.URIUtils.encodeURIComponent(prefix)}")

    /** Another player's page in one request: their public running matches, the first page of their public matches
      * running and finished, and their records.
      */
    def playerScreen(playerId: PlayerId): Future[Json.PlayerScreen] =
        get[Json.PlayerScreen](s"/players/${playerId.value}/screen")

    /** A character's page in one request: the character, and the first page of its public matches, running and
      * finished.
      */
    def characterScreen(character: CharacterName): Future[Json.CharacterScreen] =
        get[Json.CharacterScreen](characterPath(character) + "/screen")

    /** A page of another player's public matches, running and finished, the one that last moved first. */
    def playerPublicMatches(playerId: PlayerId, page: Int): Future[PublicMatches] =
        get[PublicMatches](s"/players/${playerId.value}/public-matches?page=$page")

    /** A page of a character's public matches, running and finished, the one that last moved first. */
    def characterPublicMatches(character: CharacterName, page: Int): Future[PublicMatches] =
        get[PublicMatches](characterPath(character) + s"/public-matches?page=$page")

    /** The game screen's one request: everything its sections show as it is opened, its completed list the first window
      * of `frame`. Each section's refresh, paging and retry still ask its own route.
      */
    def gameScreen(gameId: GameId, frame: CompletedFrame): Future[TournamentJson.GameScreen] =
        get[TournamentJson.GameScreen](
          s"/games/${gameId.value}/screen" + completedQueryString(CompletedQuery(frame = frame))
        )

    /** The main page's lists in one request: every one but the caller and their running matches. `query` is the
      * completed window, its `gameId` narrowing it to the game whose screen is shown, or none to leave it out;
      * `endedFrame` how far back the ended competitions go; without `withGames`, the games are left out.
      */
    def home(
        query: Option[CompletedQuery],
        endedFrame: CompletedFrame,
        withGames: Boolean
    ): Future[TournamentJson.HomeScreen] =
        get[TournamentJson.HomeScreen](
          "/me/home" + query.fold("?completed=none")(completedQueryString) + s"&endedFrame=${endedFrame.code}" +
              (if (withGames) "" else "&games=none")
        )

    private def characterPath(character: CharacterName): String =
        s"/games/${character.gameId.value}/characters/${character.characterId.value}"

    /* The window as the server reads it, each part only when it says something. `asOf` encoded: an
     * instant carries a `:` and may carry a `+`. */
    private def completedQueryString(query: CompletedQuery): String = {
        val parts = Seq(
          Some(s"frame=${query.frame.code}"),
          Some(s"page=${query.page}"),
          query.asOf.map(at => s"asOf=${js.URIUtils.encodeURIComponent(at.toString)}"),
          query.gameId.map(id => s"gameId=${id.value}")
        ).flatten
        parts.mkString("?", "&", "")
    }

    /** What the caller wants to be told about: their answers in general, and the games they have answered differently
      * for. Takes no player id for the same reason `myTournaments` does not.
      */
    def notifications(): Future[NotificationSettings] = get[NotificationSettings]("/me/notifications")

    /** Asks for the caller's own address to be tried again, after mail to it bounced.
      *
      * No arguments: the address is whichever one the server holds for them, which is the one their mail is being sent
      * to. Refused by the server for a complaint — a spam report is not undone by a button — so a caller that offers
      * the button when [[com.vivi.matchmaker.model.EmailSuppression.Notice.canRetry]] is false gets a 400 rather than a
      * surprise.
      */
    def retryNotifications(include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](method = HttpMethod.POST, path = "/me/notifications/retry", body = None, include = include)

    /** Saves the caller's defaults. `applyToGames` copies them into every game they have answered separately;
      * `applyToMatches` carries the result into the matches they are still playing. Both are the offers the form makes
      * beside the save button, and both default to off — saving a level changes that level and nothing else. Its answer
      * carries the settings when `include` names them, every game's merged as the server merges them.
      */
    def updateNotifications(
        preferences: NotificationPreferences,
        applyToGames: Boolean,
        applyToMatches: Boolean,
        include: Seq[Listed]
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.PUT,
          path = "/me/notifications",
          include = include,
          body = Some(
            write(
              Json.PreferencesRequest(
                preferences = preferences,
                isAppliedToGames = applyToGames,
                isAppliedToMatches = applyToMatches
              )
            )
          )
        )

    /** Saves the caller's answers for one game. `applyToMatches` carries them into the matches of that game they are
      * still playing, which is the only cascade this level has: there is no level between one game and another. Its
      * answer carries the settings when `include` names them, this game's row as the server stored it.
      */
    def updateGameNotifications(
        gameId: GameId,
        preferences: NotificationPreferences,
        applyToMatches: Boolean,
        include: Seq[Listed]
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.PUT,
          path = s"/me/notifications/games/${gameId.value}",
          include = include,
          body = Some(write(Json.PreferencesRequest(preferences = preferences, isAppliedToMatches = applyToMatches)))
        )

    /** The caller's answers for one match. Every kind answered, because a seat's own columns are what decides and they
      * cannot be unsaid — so the form this seeds offers no "Use Default". 404 where the caller has no seat in it, which
      * is also the answer to asking about somebody else's match.
      */
    def matchNotifications(gameId: GameId, matchId: MatchId): Future[SeatNotifications] =
        get[SeatNotifications](s"/games/${gameId.value}/matches/${matchId.value}/notifications")

    def updateMatchNotifications(
        gameId: GameId,
        matchId: MatchId,
        preferences: SeatNotifications
    ): Future[Unit] =
        sendUnit(
          method = HttpMethod.PUT,
          path = s"/games/${gameId.value}/matches/${matchId.value}/notifications",
          body = Some(write(preferences))
        )

    def characters(gameId: GameId): Future[Seq[Character[String]]] =
        get[Seq[Character[String]]](s"/games/${gameId.value}/characters")

    /** Another player's characters in one game, by name only — what the invite form offers a choice from. */
    def characterNames(gameId: GameId, playerId: PlayerId): Future[Seq[CharacterName]] =
        get[Seq[CharacterName]](s"/games/${gameId.value}/players/${playerId.value}/characters")

    /** A game's admins, each with who made them one: what tells the game's screen whether to offer what only a game's
      * admin may, such as choosing its competition formats.
      */
    def gameAdmins(gameId: GameId): Future[Seq[GameAdmin]] =
        get[Seq[GameAdmin]](s"/games/${gameId.value}/admins")

    /** Who may play a game's engine, for its admins: whether it is restricted, who is listed, and its codes -- the
      * first page of the live ones, or every one down to `codesThrough`.
      */
    def engineAccess(gameId: GameId, codesThrough: Option[EngineAccessCodeId]): Future[EngineAccess] =
        get[EngineAccess](
          s"/games/${gameId.value}/access${codesThrough.fold("")(c => s"?codesThrough=${c.value}")}"
        )

    /** The page of a game's engine's live codes after the code `before`. */
    def engineAccessCodes(gameId: GameId, before: EngineAccessCodeId): Future[EngineAccessCodePage] =
        get[EngineAccessCodePage](s"/games/${gameId.value}/access/codes?before=${before.value}")

    /** Restricts a game's engine to its listed players, or opens it to everybody. */
    def setRestricted(gameId: GameId, isRestricted: Boolean, include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.PUT,
          path = s"/games/${gameId.value}/access",
          body = Some(write(Json.RestrictRequest(isRestricted))),
          include = include
        )

    /** Lets the player of this nickname play a game's engine. */
    def grantEngineAccess(gameId: GameId, nickname: String, include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.POST,
          path = s"/games/${gameId.value}/access/players",
          body = Some(write(Json.EngineGrantRequest(nickname))),
          include = include
        )

    /** Takes a player off a game's engine's list. */
    def revokeEngineAccess(gameId: GameId, playerId: PlayerId, include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.DELETE,
          path = s"/games/${gameId.value}/access/players/${playerId.value}",
          body = None,
          include = include
        )

    /** Makes an access code for a game's engine: the answer carries the code itself, which is never shown again. */
    def createAccessCode(
        gameId: GameId,
        request: Json.AccessCodeRequest,
        include: Seq[Listed]
    ): Future[Acted[NewEngineAccessCode]] =
        acting[NewEngineAccessCode](
          method = HttpMethod.POST,
          path = s"/games/${gameId.value}/access/codes",
          body = Some(write(request)),
          include = include
        )

    /** Revokes one of a game's engine's access codes. */
    def revokeAccessCode(gameId: GameId, codeId: EngineAccessCodeId, include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.DELETE,
          path = s"/games/${gameId.value}/access/codes/${codeId.value}",
          body = None,
          include = include
        )

    /** Redeems an access code: answered with the names of the games it opened. */
    def redeemAccessCode(code: String, include: Seq[Listed]): Future[Acted[RedeemedAccess]] =
        acting[RedeemedAccess](
          method = HttpMethod.POST,
          path = "/access/redeem",
          body = Some(write(Json.RedeemRequest(code))),
          include = include
        )

    /** The games the caller may not play until they are let in. */
    def barredGames(): Future[Seq[GameId]] = get[Seq[GameId]]("/me/engine-access")

    /** A game's matches, running ones first, for its admins to manage them from; refused for anybody else. */
    def gameMatches(gameId: GameId, player: Option[PlayerId] = None): Future[Seq[GameMatch]] =
        get[Seq[GameMatch]](s"/games/${gameId.value}/matches${player.fold("")(p => s"?playerId=${p.value}")}")

    /** Says whether a match is friendly — a game's admin's to say. */
    def setFriendly(gameId: GameId, matchId: MatchId, friendly: Boolean): Future[Match] =
        send[Match](
          method = HttpMethod.PUT,
          path = s"/games/${gameId.value}/matches/${matchId.value}/friendly",
          body = Some(write(Json.FriendlyRequest(friendly)))
        )

    /* `role=` for one role's ratings, after whatever else the query asks; nothing for the overall ones. */
    private def roleQuery(role: Option[GameRoleId], first: Boolean): String =
        role.fold("")(r => s"${if (first) "?" else "&"}role=${r.value}")

    /** A page of a game's leaderboard, or of one role's, from page 0, best first, with the caller's own standing on it:
      * anybody may see it.
      */
    def rankings(gameId: GameId, page: Int, role: Option[GameRoleId] = None): Future[Rankings] =
        get[Rankings](s"/games/${gameId.value}/ratings?page=$page${roleQuery(role, first = false)}")

    /** A page of a game's public matches, running and finished, from page 0, the one that last moved first: anybody may
      * see them.
      */
    def gamePublicMatches(gameId: GameId, page: Int): Future[PublicMatches] =
        get[PublicMatches](s"/games/${gameId.value}/public-matches?page=$page")

    /** A game's rated players, overall or in a role, whose nickname begins with `prefix`, with their places: at most
      * the player search's limit, and `hasMore` when there were others.
      */
    def findInRankings(gameId: GameId, prefix: String, role: Option[GameRoleId] = None): Future[Leaderboard] =
        get[Leaderboard](
          s"/games/${gameId.value}/ratings?prefix=${js.URIUtils.encodeURIComponent(prefix)}${roleQuery(role, first = false)}"
        )

    /** Sets a player's Elo rating in a game outright — a game's admin's to do. */
    def setRating(gameId: GameId, playerId: PlayerId, rating: Int): Future[EloRating] =
        send[EloRating](
          method = HttpMethod.PUT,
          path = s"/games/${gameId.value}/ratings/${playerId.value}",
          body = Some(write(Json.RatingRequest(rating)))
        )

    def games(activeOnly: Boolean): Future[Seq[Game]] =
        get[Seq[Game]](if (activeOnly) "/games?activeOnly=true" else "/games")

    /** Creates a game, or updates one when `gameId` is already assigned. The same route does both, which is why this is
      * `POST /games` rather than a `PUT` on an id that does not exist yet. The server refuses this to anyone who is not
      * an admin, so the button is admin-only too — but the check that matters is the server's.
      *
      * `apiKey` is the game engine's key, sent in the same object as the game's fields — the server reads it apart from
      * the game, stores it, and never sends it back. `None` leaves the stored key as it is.
      */
    def createGame(game: Game, apiKey: Option[String], include: Seq[Listed]): Future[Acted[Game]] = {
        val body = upickle.default.writeJs(game).obj
        apiKey.foreach(key => body("apiKey") = ujson.Str(key))
        acting[Game](
          method = HttpMethod.POST,
          path = "/games",
          body = Some(ujson.write(ujson.Obj(body))),
          include = include
        )
    }

    def matchDetail(gameId: GameId, matchId: MatchId): Future[Match] =
        get[Match](s"/games/${gameId.value}/matches/${matchId.value}")

    /** Asks the server to re-check the match with the game engine, for when a callback has gone missing and
      * matchmaker's idea of whose turn it is has fallen behind.
      */
    def refreshMatch(gameId: GameId, matchId: MatchId, include: Seq[Listed]): Future[Acted[Match]] =
        acting[Match](
          method = HttpMethod.POST,
          path = s"/games/${gameId.value}/matches/${matchId.value}/refresh",
          body = None,
          include = include
        )

    /** Asks the engines about the matches the caller's lists reported: running ones that may have ended, and finished
      * ones owed their results. The answer carries the lists `include` names, read after the engines have answered
      * (`Store.checkOwed`).
      */
    def checkMatches(
        running: Seq[OwedMatch],
        completed: Seq[OwedMatch],
        include: Seq[Listed]
    ): Future[Acted[OwedChecked]] =
        acting[OwedChecked](
          method = HttpMethod.POST,
          path = "/me/matches/check",
          body = Some(write(Json.OwedRequest(running = running, completed = completed))),
          include = include
        )

    /** Calls a match off. Only its tournament's owner may, which the server checks — the button that leads here is
      * shown only to them, but that is a courtesy, not the rule.
      */
    def cancelMatch(gameId: GameId, matchId: MatchId, include: Seq[Listed]): Future[Acted[Match]] =
        acting[Match](
          method = HttpMethod.POST,
          path = s"/games/${gameId.value}/matches/${matchId.value}/cancel",
          body = None,
          include = include
        )

    // ---- tournaments ------------------------------------------------------------------------

    /** The tournaments the caller owns, has entered or is invited to. */
    def myTournaments(): Future[Seq[TournamentSummary]] = get[Seq[TournamentSummary]]("/me/tournaments")

    /** The tournaments the caller owns that ended within the last `frame`. */
    def myEndedTournaments(frame: CompletedFrame): Future[Seq[TournamentSummary]] =
        get[Seq[TournamentSummary]](s"/me/tournaments/ended?frame=${frame.code}")

    /** The seats waiting on the caller to choose a role. */
    def tournamentChoices(): Future[Seq[TournamentChoice]] = get[Seq[TournamentChoice]]("/me/tournament-choices")

    /** Where the caller stands in every tournament they have entered. */
    def tournamentStandings(): Future[Seq[TournamentStanding]] =
        get[Seq[TournamentStanding]]("/me/tournament-standings")

    def tournaments(gameId: GameId): Future[Seq[TournamentSummary]] =
        get[Seq[TournamentSummary]](s"/games/${gameId.value}/tournaments")

    def tournament(gameId: GameId, tournamentId: TournamentId): Future[TournamentDetail] =
        get[TournamentDetail](tournamentPath(gameId, tournamentId))

    /** A competition's page in one request: its detail, the game's formats and admins for its Edit form, and the games
      * the caller is barred from and their characters in the game for its Enter row.
      */
    def tournamentScreen(gameId: GameId, tournamentId: TournamentId): Future[TournamentJson.TournamentScreen] =
        get[TournamentJson.TournamentScreen](tournamentPath(gameId, tournamentId) + "/screen")

    def createTournament(gameId: GameId, request: TournamentRequest, include: Seq[Listed]): Future[Acted[Tournament]] =
        acting[Tournament](
          method = HttpMethod.POST,
          path = s"/games/${gameId.value}/tournaments",
          body = Some(write(request)),
          include = include
        )

    def updateTournament(
        gameId: GameId,
        tournamentId: TournamentId,
        request: TournamentRequest,
        include: Seq[Listed]
    ): Future[Acted[Tournament]] =
        acting[Tournament](
          method = HttpMethod.PUT,
          path = tournamentPath(gameId, tournamentId),
          body = Some(write(request)),
          include = include
        )

    /** One of the owner's steps through a tournament's life: `open` or `start`. */
    def tournamentStep(
        gameId: GameId,
        tournamentId: TournamentId,
        step: String,
        include: Seq[Listed]
    ): Future[Acted[Tournament]] =
        acting[Tournament](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/$step",
          body = None,
          include = include
        )

    /** Invites a player, in a plain game, with `message` quoted in the mail that tells them. */
    def inviteToTournament(
        gameId: GameId,
        tournamentId: TournamentId,
        playerId: PlayerId,
        include: Seq[Listed],
        message: Option[String] = None
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/invitations",
          body = Some(write(TournamentJson.TournamentInvite(playerId = playerId, message = message))),
          include = include
        )

    def revokeTournamentInvitation(
        gameId: GameId,
        tournamentId: TournamentId,
        playerId: PlayerId,
        include: Seq[Listed]
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.DELETE,
          path = s"${tournamentPath(gameId, tournamentId)}/invitations/${playerId.value}",
          body = None,
          include = include
        )

    /** Turns down every invitation to the competition that is the caller's to answer -- their own, and in a character
      * game each of their characters' -- in one request.
      */
    def declineInvitations(gameId: GameId, tournamentId: TournamentId, include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/invitations/decline",
          body = None,
          include = include
        )

    /** Invites a character, in a character game: whoever owns it when they answer may enter with it. `message` is
      * quoted in the mail to its owner now.
      */
    def inviteCharacterToTournament(
        gameId: GameId,
        tournamentId: TournamentId,
        characterId: CharacterId,
        include: Seq[Listed],
        message: Option[String] = None
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/character-invitations",
          body = Some(
            write(TournamentJson.TournamentCharacterInvite(characterId = characterId, message = message))
          ),
          include = include
        )

    /** Takes a character's invitation back, or -- for the character's owner -- turns it down. */
    def revokeTournamentCharacterInvitation(
        gameId: GameId,
        tournamentId: TournamentId,
        characterId: CharacterId,
        include: Seq[Listed]
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.DELETE,
          path = s"${tournamentPath(gameId, tournamentId)}/character-invitations/${characterId.value}",
          body = None,
          include = include
        )

    def enterTournament(
        gameId: GameId,
        tournamentId: TournamentId,
        characterId: Option[CharacterId],
        include: Seq[Listed],
        preferences: Option[List[RolePreference]] = None,
        message: Option[String] = None
    ): Future[Acted[Entrant]] =
        acting[Entrant](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/entries",
          body = Some(
            write(TournamentJson.EnterRequest(characterId = characterId, preferences = preferences, message = message))
          ),
          include = include
        )

    def withdrawFromTournament(
        gameId: GameId,
        tournamentId: TournamentId,
        entrantId: EntrantId,
        include: Seq[Listed]
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.DELETE,
          path = s"${tournamentPath(gameId, tournamentId)}/entries/${entrantId.value}",
          body = None,
          include = include
        )

    /** Begins the next round, for the tournament's round duration. */
    def startRound(
        gameId: GameId,
        tournamentId: TournamentId,
        include: Seq[Listed]
    ): Future[Acted[TournamentJson.RoundStarted]] =
        acting[TournamentJson.RoundStarted](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/rounds",
          body = None,
          include = include
        )

    def checkRound(gameId: GameId, tournamentId: TournamentId): Future[Unit] =
        sendUnit(method = HttpMethod.POST, path = s"${tournamentPath(gameId, tournamentId)}/check", body = None)

    /** The owner stopping a tournament: one not yet started is deleted -- which the screens call cancelling it -- and
      * one under way schedules no more matches, and finishes with the round being played.
      */
    def stopTournament(gameId: GameId, tournamentId: TournamentId, include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/stop",
          body = None,
          include = include
        )

    def stopTournamentStage(gameId: GameId, tournamentId: TournamentId, include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/stop-repeating",
          body = None,
          include = include
        )

    def chooseRole(
        gameId: GameId,
        tournamentId: TournamentId,
        matchId: MatchId,
        role: GameRoleId,
        include: Seq[Listed]
    ): Future[Acted[TournamentMatchView]] =
        acting[TournamentMatchView](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/matches/${matchId.value}/role",
          body = Some(write(TournamentJson.ChooseRoleRequest(role))),
          include = include
        )

    /** A seat's ranking of a match's roles, best first, with its bids: empty for no preference. It replaces whatever
      * the seat sent before, and the answer is what was saved.
      */
    def statePreferences(
        gameId: GameId,
        tournamentId: TournamentId,
        matchId: MatchId,
        preferences: List[RolePreference],
        include: Seq[Listed]
    ): Future[Acted[SeatPreferences]] =
        acting[SeatPreferences](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/matches/${matchId.value}/preferences",
          body = Some(write(TournamentJson.PreferencesRequest(preferences))),
          include = include
        )

    /** An entry's standing ranking of the game's roles, best first, with its bids: empty for no preference. Each match
      * of the entry starts from it. It replaces whatever the entry sent before, and the answer is what was saved.
      */
    def stateEntryPreferences(
        gameId: GameId,
        tournamentId: TournamentId,
        entrantId: EntrantId,
        preferences: List[RolePreference],
        include: Seq[Listed]
    ): Future[Acted[EntryPreferences]] =
        acting[EntryPreferences](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/entries/${entrantId.value}/preferences",
          body = Some(write(TournamentJson.PreferencesRequest(preferences))),
          include = include
        )

    def decideMatch(
        gameId: GameId,
        tournamentId: TournamentId,
        matchId: MatchId,
        ranks: List[EntrantRank],
        include: Seq[Listed]
    ): Future[Acted[Unit]] =
        acting[Unit](
          method = HttpMethod.POST,
          path = s"${tournamentPath(gameId, tournamentId)}/matches/${matchId.value}/result",
          body = Some(write(TournamentJson.DecideRequest(ranks))),
          include = include
        )

    /** The models a game's tournaments are made from. */
    def tournamentModels(gameId: GameId): Future[Seq[TournamentModel]] =
        get[Seq[TournamentModel]](s"/games/${gameId.value}/tournament-models")

    /** Every model a game could offer. */
    def allTournamentModels(): Future[Seq[TournamentModel]] =
        get[Seq[TournamentModel]]("/tournament-models")

    /** Offers a model in a game: the models the game now offers. */
    def offerTournamentModel(gameId: GameId, modelId: TournamentModelId): Future[Seq[TournamentModel]] =
        send[Seq[TournamentModel]](method = HttpMethod.PUT, path = modelPath(gameId, modelId), body = None)

    /** Stops offering a model in a game: the models the game now offers. */
    def withdrawTournamentModel(gameId: GameId, modelId: TournamentModelId): Future[Seq[TournamentModel]] =
        send[Seq[TournamentModel]](method = HttpMethod.DELETE, path = modelPath(gameId, modelId), body = None)

    /** A site admin's sync of the stored models with those the code defines: what it did. */
    def syncTournamentModels(include: Seq[Listed]): Future[Acted[TournamentModelSync]] =
        acting[TournamentModelSync](
          method = HttpMethod.POST,
          path = "/tournament-models/sync",
          body = None,
          include = include
        )

    private def modelPath(gameId: GameId, modelId: TournamentModelId): String =
        s"/games/${gameId.value}/tournament-models/${scalajs.js.URIUtils.encodeURIComponent(modelId.value)}"

    private def tournamentPath(gameId: GameId, tournamentId: TournamentId): String =
        s"/games/${gameId.value}/tournaments/${tournamentId.value}"

    private def get[A: ReadWriter](path: String): Future[A] = send[A](method = HttpMethod.GET, path = path, body = None)

    private def send[A: ReadWriter](method: HttpMethod, path: String, body: Option[String]): Future[A] =
        request(method = method, path = path, body = body).flatMap { case (status, text) =>
            Future.fromTry(decode[A](status = status, text = text, path = path))
        }

    private def sendUnit(method: HttpMethod, path: String, body: Option[String]): Future[Unit] =
        request(method = method, path = path, body = body).map(_ => ())

    private def decode[A: ReadWriter](status: Int, text: String, path: String): Try[A] =
        Try(read[A](text)).recover { case error =>
            // A body that will not parse is not a transport failure; saying which call produced it is
            // the difference between a one-line fix and a hunt.
            throw ApiError(status, s"could not read the response to $path: ${error.getMessage}")()
        }

    /** Performs the request and turns a non-2xx into a failed `Future`.
      *
      * `fetch` only fails its promise when the request never happened; a 500 is a perfectly successful fetch. Without
      * this every caller would have to check `response.ok` itself.
      */
    private def request(method: HttpMethod, path: String, body: Option[String]): Future[(Int, String)] = {
        // Two ways of saying who is calling, and only one of them is evidence. `LocalServer` reads
        // the header; the gateway reads the token and verifies it before the function is reached.
        // Asking for the token before every call is what lets an expired one be refreshed here,
        // rather than becoming a 401 the player has to sign in again to clear.
        // The session is taken before the token is: a 401 ends only the session that sent the request.
        val signIn = Store.currentSignIn
        if (Config.current.isHeaderAuth)
            send(method = method, path = path, body = body, idToken = None, signIn = signIn)
        else
            Auth.freshIdToken()
                .flatMap(token => send(method = method, path = path, body = body, idToken = token, signIn = signIn))
    }

    private def send(
        method: HttpMethod,
        path: String,
        body: Option[String],
        idToken: Option[String],
        signIn: Int
    ): Future[(Int, String)] = {
        val init = new RequestInit {}
        init.method = method

        val headers = js.Dictionary("accept" -> "application/json")

        if (Config.current.isHeaderAuth) headers("x-external-id") = Config.current.localExternalId
        else idToken.foreach(token => headers("authorization") = s"Bearer $token")
        body.foreach { payload =>
            headers("content-type") = "application/json"
            init.body = payload
        }
        init.headers = headers

        Fetching
            .withTimeout(s"${Config.current.apiEndpoint}$path", init)(response =>
                response.text().toFuture.map(text => (response.status, text))
            )
            .flatMap {
                case (status, text) if status >= 200 && status < 300 => Future.successful((status, text))
                case (status, text)                                  =>
                    // The token has expired or been revoked. Dropping it here means the next render shows
                    // the sign-in button instead of repeating a request that cannot succeed.
                    // In header mode there is no session to expire, and clearing one would only wipe the
                    // screen; a 401 there means the server is not in header mode, which the message says.
                    // A 401 to a request from before a sign-out is about that session, not whoever is here now.
                    if (status == 401 && !Config.current.isHeaderAuth && Store.isStillSignedInAs(signIn))
                        Store.sessionExpired()
                    Future.failed(ApiError(status, messageOf(text))(listsOf(text)))
            }
    }

    /** The API answers errors as `{"error": "..."}`. Anything else — a gateway's own 401, say — is shown as it arrived
      * rather than replaced with something vaguer.
      */
    private def messageOf(body: String): String =
        Try(ujson.read(body)("error").str).getOrElse(if (body.isEmpty) ErrorText.request.noBody else body)

    /* The lists a refused action read back, beside its error; none when it named none. */
    private def listsOf(body: String): Seq[ListedAnswer] =
        Try(upickle.default.read[Seq[ListedAnswer]](ujson.read(body)("lists"))).getOrElse(Nil)

    /* An action whose answer carries the lists `include` names (`Store.act`): its path with them as its query. */
    private def acting[A: ReadWriter](method: HttpMethod, path: String, body: Option[String], include: Seq[Listed]) =
        send[Acted[A]](
          method = method,
          path = s"$path?include=${js.URIUtils.encodeURIComponent(write(include))}",
          body = body
        )

    /** Several lists in one request, for a click that changes nothing but reloads them. */
    def lists(include: Seq[Listed]): Future[Acted[Unit]] =
        acting[Unit](method = HttpMethod.GET, path = "/me/lists", body = None, include = include)
}
