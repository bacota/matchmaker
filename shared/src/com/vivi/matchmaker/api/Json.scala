package com.vivi.matchmaker.api

import upickle.default.{ReadWriter, readwriter, macroRW}
import java.time.{Duration, Instant}
import com.vivi.matchmaker.model._

/** Wire format for the API.
  *
  * Three things here cannot be derived and so are written by hand: the opaque id types, which have no structure for a
  * macro to see; `java.time` values, which are given explicit textual and numeric encodings rather than whatever a
  * default might pick; and `Game`, whose `parameters` field is an existential (`Seq[GameParameter[_]]`).
  */
object Json {

    // Ids are transparent on the wire — a PlayerId is just its number — mirroring how
    // SkunkIdCodecs maps them to their database columns.
    given ReadWriter[PlayerId] = readwriter[Long].bimap(_.value, PlayerId.apply)
    given ReadWriter[GameId] = readwriter[Int].bimap(_.value, GameId.apply)
    given ReadWriter[MatchId] = readwriter[Long].bimap(_.value, MatchId.apply)
    given ReadWriter[CharacterId] = readwriter[Long].bimap(_.value, CharacterId.apply)
    given ReadWriter[GameRoleId] = readwriter[Int].bimap(_.value, GameRoleId.apply)
    given ReadWriter[GameParameterId] = readwriter[Int].bimap(_.value, GameParameterId.apply)
    given ReadWriter[ParticipantId] = readwriter[Long].bimap(_.value, ParticipantId.apply)
    given ReadWriter[TournamentId] = readwriter[Long].bimap(_.value, TournamentId.apply)
    given ReadWriter[TournamentModelId] = readwriter[String].bimap(_.value, TournamentModelId.apply)
    given ReadWriter[EntrantId] = readwriter[Long].bimap(_.value, EntrantId.apply)
    given ReadWriter[EngineAccessCodeId] = readwriter[Long].bimap(_.value, EngineAccessCodeId.apply)

    given ReadWriter[GameType] = readwriter[String].bimap(
      _.code.toString,
      s => {
          if (s.length == 1) GameType.fromCode(s.head)
          else throw new IllegalArgumentException(s"expected 1-char gameType code, got '$s'")
      }
    )

    /** By its stored code, so the wire form is the column's form: 'FORFEIT'. */
    given ReadWriter[TimeoutAction] = readwriter[String].bimap(_.code, TimeoutAction.fromCode)

    /** By code, as the columns hold them: 'required' / 'recommended' / 'optional', and 'seq' / 'sim'. */
    given ReadWriter[RoleType] = readwriter[String].bimap(_.code, RoleType.fromCode)
    given ReadWriter[MoveType] = readwriter[String].bimap(_.code, MoveType.fromCode)

    /** And 'high' / 'low', as `game.bid_wins` holds it. */
    given ReadWriter[BidWins] = readwriter[String].bimap(_.code, BidWins.fromCode)
    given ReadWriter[RoleBids] = macroRW

    /** Likewise: 'PER_TURN' or 'TOTAL'. */
    given ReadWriter[TimeLimitKind] = readwriter[String].bimap(_.code, TimeLimitKind.fromCode)

    /** Where a match is in its life, by its one-letter code: 'S', 'C', 'D', 'P' or 'F'. */
    given ReadWriter[MatchStatus] = readwriter[String].bimap(_.code, MatchStatus.fromCode)

    /** And 'SECONDS' / 'MINUTES' / 'HOURS' / 'DAYS'. */
    given ReadWriter[TimeLimitUnit] = readwriter[String].bimap(_.code, TimeLimitUnit.fromCode)

    given ReadWriter[Instant] = readwriter[String].bimap(_.toString, Instant.parse)

    // Seconds, matching how the persistence layer stores time_limit.
    given ReadWriter[Duration] = readwriter[Long].bimap(_.getSeconds, Duration.ofSeconds)

    /** Preferences are plain objects of nine named fields, so a client reads them by name rather than by position — the
      * one thing about this wire format that must not depend on `NotificationType.values` order, since the database
      * binding already does.
      *
      * The tri-state is upickle's `Option`, which writes the value itself and omits the field entirely when there is
      * none — so an absent field is "Use Default", exactly the absence the nullable column holds, and a client that
      * omits a field is saying what it means rather than saying nothing.
      */
    given ReadWriter[NotificationPreferences] = macroRW
    given ReadWriter[SeatNotifications] = macroRW
    given ReadWriter[GameNotificationPreferences] = macroRW

    /** The reason mail to a player is being held back, if any: the `code` of a `SuppressionReason`, as the database
      * stores it and the UI matches on.
      */
    given ReadWriter[SuppressionReason] = readwriter[String].bimap(_.code, SuppressionReason.fromCode)
    given ReadWriter[EmailSuppression.Notice] = macroRW
    given ReadWriter[NotificationSettings] = macroRW

    given ReadWriter[Player] = macroRW

    /* The shapes a stranger is answered with. Their own codecs rather than `Player`'s, because the
     * point of the model classes is that the fields a stranger does not see are not on them. */
    given ReadWriter[PublicPlayer] = macroRW
    given ReadWriter[PlayerSearchResult] = macroRW
    given ReadWriter[GameAdmin] = macroRW
    given ReadWriter[EngineListedPlayer] = macroRW
    given ReadWriter[EngineAccessCode] = macroRW
    given ReadWriter[NewEngineAccessCode] = macroRW
    given ReadWriter[EngineAccessCodePage] = macroRW
    given ReadWriter[EngineAccess] = macroRW
    given ReadWriter[RedeemedAccess] = macroRW
    given ReadWriter[MatchRecord] = macroRW
    given ReadWriter[EloRating] = macroRW
    given ReadWriter[Leaderboard] = macroRW
    given ReadWriter[Rankings] = macroRW
    given ReadWriter[RoleRecord] = macroRW
    given ReadWriter[GameRecord] = macroRW
    given ReadWriter[GameMatch] = macroRW
    given ReadWriter[GameRole] = macroRW
    given ReadWriter[GameParameterValue[String]] = macroRW
    given ReadWriter[GameParameter[String]] = macroRW
    given ReadWriter[Character[String]] = macroRW

    given ReadWriter[CharacterName] = macroRW
    given ReadWriter[CharacterProfile] = macroRW

    given ReadWriter[PlayerClock] = macroRW
    given ReadWriter[MatchParameter] = macroRW

    /** By its code: 'WON', 'LOST' or 'DREW'. */
    given ReadWriter[MatchOutcome] = readwriter[String].bimap(_.code, MatchOutcome.fromCode)
    /* Flat: the player's own fields, as `opponents` carried them when it was a list of players, and the character
     * beside them where there is one. A client that reads an opponent as a `PublicPlayer` -- a page loaded before the
     * character was added -- goes on reading it, since an unknown key is skipped. A seat nobody played has no player's
     * fields at all. */
    given ReadWriter[Opponent] = readwriter[ujson.Value].bimap(
      opponent => {
          val fields = opponent.player.fold(ujson.Obj())(p => ujson.Obj.from(upickle.default.writeJs(p).obj))
          opponent.character.foreach(c => fields("character") = upickle.default.writeJs(c))
          fields
      },
      json =>
          Opponent(
            Option.when(json.obj.contains("playerId"))(upickle.default.read[PublicPlayer](json)),
            json.obj.get("character").map(upickle.default.read[CharacterName](_))
          )
    )
    given ReadWriter[MatchSummary] = macroRW
    given ReadWriter[CompletedFrame] =
        readwriter[String].bimap(_.code, code => CompletedFrame.fromCode(code).getOrElse(CompletedFrame.Day))
    given ReadWriter[CompletedPage] = macroRW
    given ReadWriter[OwedMatch] = macroRW
    given ReadWriter[PendingMatch] = macroRW
    given ReadWriter[RunningMatches] = macroRW
    given ReadWriter[PublicMatches] = macroRW
    given ReadWriter[OwedChecked] = macroRW
    given ReadWriter[Match] = macroRW

    /** Structural twin of `Game` with the existential in `parameters` pinned to `String`.
      *
      * `TextCodec[String]` is the only instance in the codebase and every service is instantiated as `[String]`, so
      * this loses nothing in practice — it just gives the macro a concrete type to work with.
      */
    private case class GameDto(
        gameId: GameId,
        gameType: GameType,
        name: String,
        displayName: String,
        description: String,
        url: String,
        isActive: Boolean,
        roles: Seq[GameRole],
        parameters: Seq[GameParameter[String]],
        externalId: String,
        // Defaulted so that a client written before turn timeouts existed still parses, and one
        // that omits it still creates a game — with the action every existing game already has.
        timeoutAction: TimeoutAction = TimeoutAction.Forfeit,
        // Where a player makes a character, for a character game whose engine has a page for it.
        characterUrl: Option[String] = None,
        // Whether a key is stored, for the admin form; never the key. Ignored on a save.
        hasApiKey: Boolean = false,
        // For a game without roles, the range of players a match may seat; both absent for a game
        // whose roles are its seats.
        minPlayers: Option[Int] = None,
        maxPlayers: Option[Int] = None,
        // How players take turns, and how many a simultaneous game lasts. Defaulted as above.
        moveType: MoveType = MoveType.Sequential,
        maxTurns: Option[Int] = None,
        // Whether the engine is handed a player's refresh token. Defaulted to the safe answer.
        isTrusted: Boolean = false,
        // Whether any player may make a competition whose matches are not friendly. Defaulted to admins only.
        canAnyoneMakeRated: Boolean = false,
        // How players bid for the roles, absent for a game whose roles are not bid for.
        roleBids: Option[RoleBids] = None
    )

    private given ReadWriter[GameDto] = macroRW

    given ReadWriter[Game] = readwriter[GameDto].bimap(
      game =>
          GameDto(
            gameId = game.gameId,
            gameType = game.gameType,
            name = game.name,
            displayName = game.displayName,
            description = game.description,
            url = game.url,
            isActive = game.isActive,
            roles = game.roles,
            parameters = game.parameters.map(_.asInstanceOf[GameParameter[String]]),
            externalId = game.externalId,
            timeoutAction = game.timeoutAction,
            characterUrl = game.characterUrl,
            hasApiKey = game.hasApiKey,
            minPlayers = game.minPlayers,
            maxPlayers = game.maxPlayers,
            moveType = game.moveType,
            maxTurns = game.maxTurns,
            isTrusted = game.isTrusted,
            canAnyoneMakeRated = game.canAnyoneMakeRated,
            roleBids = game.roleBids
          ),
      dto =>
          Game(
            gameId = dto.gameId,
            gameType = dto.gameType,
            name = dto.name,
            displayName = dto.displayName,
            description = dto.description,
            url = dto.url,
            isActive = dto.isActive,
            roles = dto.roles,
            parameters = dto.parameters,
            externalId = dto.externalId,
            timeoutAction = dto.timeoutAction,
            characterUrl = dto.characterUrl,
            hasApiKey = dto.hasApiKey,
            minPlayers = dto.minPlayers,
            maxPlayers = dto.maxPlayers,
            moveType = dto.moveType,
            maxTurns = dto.maxTurns,
            isTrusted = dto.isTrusted,
            canAnyoneMakeRated = dto.canAnyoneMakeRated,
            roleBids = dto.roleBids
          )
    )

    // Request bodies. Each carries only what the caller supplies; the caller's own identity always
    // comes from the X-External-Id header, never from the body.

    /** The part of a game save that is not the game: its engine's API key, sent alongside the game's own fields in the
      * same object and never returned by anything. Absent or blank leaves the stored key as it is.
      */
    /* Who may play a restricted engine (`/games/{id}/access`, `/access/redeem`). */
    case class RestrictRequest(isRestricted: Boolean)
    given ReadWriter[RestrictRequest] = macroRW
    case class EngineGrantRequest(nickname: String)
    given ReadWriter[EngineGrantRequest] = macroRW
    case class AccessCodeRequest(label: String, maxUses: Option[Int] = None, expiresAt: Option[Instant] = None)
    given ReadWriter[AccessCodeRequest] = macroRW
    case class RedeemRequest(code: String)
    given ReadWriter[RedeemRequest] = macroRW

    case class GameApiKeyField(apiKey: Option[String] = None)
    given ReadWriter[GameApiKeyField] = macroRW

    /** A new player's nickname. Their address is not part of it: the server takes that from the caller's verified token
      * — see `Authenticator.verifiedEmailOf` — so a body cannot name one.
      */
    case class RegisterRequest(nickname: String)

    /** A change of nickname, from the account menu. Separate from `RegisterRequest` despite the identical shape: they
      * are two different requests, and one growing a field is not a reason for the other to gain it.
      */
    case class NicknameRequest(nickname: String)

    /** Whether a match is friendly, as a game's admin says it is: `PUT /games/{gameId}/matches/{matchId}/friendly`. The
      * value rather than a toggle, so that sending it twice means the same as sending it once.
      */
    case class FriendlyRequest(isFriendly: Boolean)

    /** A player's Elo rating in a game, as a game's admin sets it: `PUT /games/{gameId}/ratings/{playerId}`. The rating
      * itself rather than an adjustment, so that sending it twice means the same as sending it once.
      */
    case class RatingRequest(rating: Int)

    case class UpdateStateRequest(state: String)

    /** A character its game engine has made, as the engine tells matchmaker about it: `POST /characters`, in the game
      * the engine's identity names. Characters are made in the engine, not here, so this is the engine's call, not a
      * player's. `ownerExternalId` is the Cognito `sub` of the player who made it, and `state` is what the engine keeps
      * on it — a boxer's characteristics, say — which matchmaker stores without reading and hands back when it seats
      * the character.
      */
    case class RegisterCharacterRequest(name: String, description: String, ownerExternalId: String, state: String)

    /** A character's name and description, changed in its game engine: `PUT /characters/{characterId}`, the engine's
      * call. The engine says which signed-in player asked, as `ownerExternalId`; matchmaker changes it only if that
      * player owns it.
      */
    case class EditCharacterRequest(name: String, description: String, ownerExternalId: String)

    /** A character handed by its owner to another player, in its game engine: `PUT /characters/{characterId}/owner`.
      * `toNickname` is who it goes to; `ownerExternalId` is who asked, and must own it.
      */
    case class TransferCharacterRequest(toNickname: String, ownerExternalId: String)

    /** A player's configuration of a game, stored by its engine: `PUT /configurations`, in the game the engine's
      * identity names, and the engine's call, not a player's. `playerExternalId` is the Cognito `sub` of the signed-in
      * player it is for, and `configuration` is whatever the engine keeps for them, which matchmaker stores without
      * reading and replaces the one they had.
      */
    case class StoreConfigurationRequest(playerExternalId: String, configuration: String)

    /** A player's configuration of a game, as `GET /configurations?player=` answers its engine: absent when they have
      * not stored one.
      */
    case class StoredConfiguration(configuration: Option[String] = None)

    /** The game engine's callbacks, from `interaction-design.txt`.
      *
      * Both are authorized as the game rather than as a player: X-External-Id carries the game's shared secret, the
      * same way the character-state route does.
      *
      * A participant is named by its id, which the engine was given when the game was created and quotes back — it
      * never learns matchmaker's player ids.
      */
    /** `takenAt` is when this move was made, which is when the clock starts for whoever is named in `next`. `startedAt`
      * is when the mover's *own* clock started for it, so the two together are what the move cost the player who made
      * it.
      *
      * Both are required, and `startedAt` in particular is the engine's to state rather than matchmaker's to infer. In
      * a game of alternating turns it is simply the move before, and matchmaker used to work it out that way — but in a
      * game where several players move at once nobody was waiting for the move before, and charging the second mover
      * from the first one's move bills them for someone else's thinking. Only the engine knows which kind of game this
      * is, so only the engine can say.
      *
      * FUTURE: an engine that does not track time at all cannot report a move under this shape. If one ever needs to,
      * make the pair optional *together* — a nested `timing` object — rather than two independent optional fields: a
      * move with a time but no start, or the reverse, is not a thing an engine should be able to say. Matchmaker's own
      * inference was removed with this change and is in the history if it is ever wanted back.
      *
      * `message` is what the mover wrote with the move, from an engine that collects one: player-written text, which
      * matchmaker cleans, cuts to `EntryMessage.maxLength` and quotes in the turn mails, and does not keep. Absent from
      * every engine that predates it, which is read as saying nothing (design/entry-and-turn-messages-plan.md).
      */
    case class MoveNotification(
        participantId: ParticipantId,
        next: List[ParticipantId] = Nil,
        takenAt: Instant,
        startedAt: Instant,
        state: Option[MoveState] = None,
        message: Option[String] = None
    )

    /** Where the match stands after the move, from an engine that numbers its moves; `next` is ignored when this is
      * present.
      *
      * `sequence` is the engine's number for this move — higher for every move it commits later — and `pending` is
      * every seat that is to move now, with when its clock started; a seat left out is not pending. One object rather
      * than two optional fields, as the note above asks of fields that only mean something together: a number is how a
      * late callback is recognised, and the whole pending list is what makes a late one safe to ignore. A change
      * ("clear the mover, make `next` pending") cannot be skipped without losing the half of it nothing later repeats.
      */
    case class MoveState(sequence: Long, pending: List[PendingSeat])

    case class PendingSeat(participantId: ParticipantId, since: Instant)

    /** A player saving one level of their notification settings, and how far down they want it to reach.
      *
      * A wrapper rather than the bare preferences, because "and use these everywhere" is part of what the player said
      * when they pressed Save: sending it as a query parameter would put half of one answer in the url and half in the
      * body. Both flags default to false, so a client that knows nothing about the cascades saves the one level it
      * named and changes nothing else.
      *
      * @param applyToGames
      *   copy the questions this save changed into every game the player has said something about. Only meaningful for
      *   their defaults — there is no level between one game and another — so `PUT /me/notifications/games/{id}` takes
      *   the same body but refuses this flag rather than discarding it.
      * @param applyToMatches
      *   re-stamp the seats in the matches they are still playing, for the questions this save changed, from the chain
      *   as it then stands.
      */
    case class PreferencesRequest(
        preferences: NotificationPreferences,
        isAppliedToGames: Boolean = false,
        isAppliedToMatches: Boolean = false
    )

    /** One participant's outcome. `scores` is an open map because what a game scores on is the game's business: it is
      * stored as-is in `result.scores`.
      *
      * `isForfeit` is a live match the engine ended because a turn ran out, and is recorded as matchmaker's own
      * forfeits are. Defaulted, so an engine that predates live matches is read as it always was.
      */
    case class ResultEntry(
        participantId: ParticipantId,
        rank: Int,
        scores: Map[String, ujson.Value],
        isWinner: Boolean,
        isForfeit: Boolean = false
    )

    /** `turns` is every turn the match had, from an engine that sends them: what lets matchmaker complete the match and
      * record its turns in one transaction. A move callback is best-effort, and a turn whose callback was lost is
      * otherwise found only by asking the engine afterwards — which can fail in turn, and is never asked again once the
      * match is over. Absent from an engine that does not send them; matchmaker then asks.
      *
      * `summary` is the engine's one line of HTML saying how the match came out, which the finished match is shown with
      * in place of its result table. Cleaned before it is stored — see `SummaryHtml` — and absent from an engine that
      * sends none.
      */
    case class MatchResults(
        results: List[ResultEntry],
        turns: Option[List[ResultTurn]] = None,
        summary: Option[String] = None
    )

    /** One turn, as a status answer reports it: who, when it was taken, and when that player's clock started for it. */
    case class ResultTurn(participantId: ParticipantId, takenAt: Instant, startedAt: Option[Instant] = None)

    /** One line of a finished match's result table, on the way back out to the UI.
      *
      * A view rather than the model type, because `ParticipantResult.scores` holds `Any` — the model is compiled for
      * Scala.js and may not name a JSON library, so the conversion happens at this boundary, as it does for the results
      * coming in.
      */
    case class ParticipantResultView(
        gameId: GameId,
        matchId: MatchId,
        participantId: ParticipantId,
        nickname: String,
        // None for a seat of a game without roles.
        roleName: Option[String],
        rank: Option[Int],
        scores: Map[String, ujson.Value],
        isWinner: Boolean,
        // Whether the match ended on a clock rather than on the board. With `isWinner` this is the
        // difference between "won by forfeit" and "forfeited"; defaulted for the same reason the
        // game's action is.
        isForfeit: Boolean = false,
        // How long this player spent over their turns across the whole match. Seconds on the wire,
        // like every other Duration here; zero for a match played before turns were recorded.
        timeTaken: Duration = Duration.ZERO,
        // The player's Elo rating as the match began, friendly or not, and what the match did to it,
        // which only one that is not friendly does. Defaulted, like the fields above it, for a
        // client that has not heard of it.
        eloStart: Int = EloRating.initial,
        eloDelta: Option[Int] = None
    )

    /** A window of the caller's own completed list with the result rows of its matches, both measured from the page's
      * `asOf`: `/me/matches/completed`'s answer. A type of its own rather than a field on `CompletedPage`, which the
      * public and character lists share and which have no result rows to send.
      *
      * `owedResults` are the matches in the window that have no results yet, whose engines `POST /me/matches/check` may
      * ask for them.
      */
    case class MyCompletedPage(
        page: CompletedPage,
        results: Seq[ParticipantResultView],
        owedResults: Seq[OwedMatch] = Seq.empty
    )

    /** `POST /me/matches/check`'s body: the running matches that may have ended, and the finished ones owed their
      * results, as the caller's lists reported them. Each at most four.
      */
    case class OwedRequest(running: Seq[OwedMatch] = Seq.empty, completed: Seq[OwedMatch] = Seq.empty)

    // ---- archiving a completed match: the engine's four calls (archiving-matches-plan.md) ----

    /** The engine asking for a url to upload a completed match's archive to: `size` bytes whose SHA-256 is `sha256`
      * (base64). Both are signed into the url, so the store refuses anything else. `formatVersion` is the engine's own
      * name for the format of what it is uploading, kept with the archive so that a later engine can still read it.
      */
    case class ArchiveUploadRequest(size: Long, sha256: String, formatVersion: Option[String] = None)

    /** Where to upload: send the archive to `url` with `method`, carrying every one of `headers` exactly. */
    case class ArchiveUpload(url: String, method: String, headers: Map[String, String], expiresAt: Instant)

    /** The answer to an [[ArchiveUploadRequest]]: either `upload`, or — for a match already archived — `archivedAt`, in
      * which case the engine's live copy is redundant and it may drop it. `expiresAt` comes with `archivedAt`, for an
      * archive in the friendly bucket: when that bucket deletes it.
      */
    case class ArchiveUploadAnswer(
        upload: Option[ArchiveUpload] = None,
        archivedAt: Option[Instant] = None,
        expiresAt: Option[Instant] = None
    )

    /** The archive arrived and is recorded: the engine may drop its live copy. `expiresAt` is when the friendly bucket
      * deletes it, for a friendly match; none for an archive kept for good.
      */
    case class ArchiveConfirmation(archivedAt: Instant, expiresAt: Option[Instant] = None)

    /** Where to read an archive from. For the engine only: it holds what the engine hides from players. */
    case class ArchiveDownload(url: String, expiresAt: Instant)

    given ReadWriter[ArchiveUploadRequest] = macroRW
    given ReadWriter[ArchiveUpload] = macroRW
    given ReadWriter[ArchiveUploadAnswer] = macroRW
    given ReadWriter[ArchiveConfirmation] = macroRW
    given ReadWriter[ArchiveDownload] = macroRW

    // ---- handing a sign-in to an engine's page (design/sign-in-handoff.md) ----

    /** The UI asking for a one-time code for the signed-in player's tokens, to open game `gameId`'s engine page with.
      * `refreshToken` is kept only for a trusted game.
      */
    case class HandOffRequest(gameId: GameId, idToken: String, refreshToken: Option[String] = None)

    /** The code, for the url's fragment (`#handoff=CODE`), and when it can no longer be redeemed. */
    case class HandOff(code: String, expiresAt: Instant)

    /** The engine redeeming a code its page was opened with. */
    case class HandOffRedeem(code: String)

    /** The tokens a code was made with. */
    case class HandedOff(idToken: String, refreshToken: Option[String] = None)

    given ReadWriter[HandOffRequest] = macroRW
    given ReadWriter[HandOff] = macroRW
    given ReadWriter[HandOffRedeem] = macroRW
    given ReadWriter[HandedOff] = macroRW

    given ReadWriter[RegisterRequest] = macroRW
    given ReadWriter[NicknameRequest] = macroRW
    given ReadWriter[FriendlyRequest] = macroRW
    given ReadWriter[RatingRequest] = macroRW
    given ReadWriter[UpdateStateRequest] = macroRW
    given ReadWriter[RegisterCharacterRequest] = macroRW
    given ReadWriter[StoreConfigurationRequest] = macroRW
    given ReadWriter[StoredConfiguration] = macroRW
    given ReadWriter[EditCharacterRequest] = macroRW
    given ReadWriter[TransferCharacterRequest] = macroRW
    given ReadWriter[PreferencesRequest] = macroRW
    given ReadWriter[PendingSeat] = macroRW
    given ReadWriter[MoveState] = macroRW
    given ReadWriter[MoveNotification] = macroRW
    given ReadWriter[ResultEntry] = macroRW
    given ReadWriter[ResultTurn] = macroRW
    given ReadWriter[MatchResults] = macroRW
    given ReadWriter[ParticipantResultView] = macroRW
    given ReadWriter[MyCompletedPage] = macroRW
    given ReadWriter[OwedRequest] = macroRW

    /** Another player's page as it is opened, in one answer: `GET /players/{playerId}/screen`. Their public matches
      * still running, which its rows count game by game; the first page of their public matches, running and finished,
      * as `/players/{playerId}/public-matches` answers it; and their record in each game they have played a rated match
      * of, overall and by role.
      */
    case class PlayerScreen(running: Seq[MatchSummary], publicMatches: PublicMatches, records: Seq[GameRecord])
    given ReadWriter[PlayerScreen] = macroRW

    /** A character's page as it is opened, in one answer: `GET /games/{gameId}/characters/{characterId}/screen`. The
      * character as anybody may see it, and the first page of its public matches, running and finished, as
      * `/games/{gameId}/characters/{characterId}/public-matches` answers it.
      */
    case class CharacterScreen(profile: CharacterProfile, publicMatches: PublicMatches)
    given ReadWriter[CharacterScreen] = macroRW
}
