package com.vivi.matchmaker.model

import java.time.{Duration, Instant}
import com.vivi.matchmaker.model.tournament.TournamentDesign

/** Where a tournament is in its life. */
enum TournamentStatus(val code: String, val label: String) {

    /** Taking entries, from the moment it is made. */
    case Open extends TournamentStatus("open", "Open for entries")

    /** Started: its rounds are being played. */
    case Running extends TournamentStatus("running", "Under way")

    case Finished extends TournamentStatus("finished", "Finished")

    /** Called off by its owner, when a tournament could be. None is any longer: one not yet started is deleted, and one
      * under way is stopped (`Tournament.isStopped`). Kept for the tournaments cancelled before that.
      */
    case Cancelled extends TournamentStatus("cancelled", "Cancelled")
}

object TournamentStatus {
    def fromCode(code: String): TournamentStatus =
        values.find(_.code == code).getOrElse(throw new IllegalArgumentException(s"unknown tournament status '$code'"))
}

/** A tournament's settings (`tournament-design.md`, "Other Tournament Properties"), with its defaults.
  *
  * `isFriendly` false makes its matches rated, which only an admin of its game may ask for: friendly unless said.
  * `roundDuration` is how long a round lasts, which in a game of turns is also every match's time limit; `turnDuration`
  * is how long each turn lasts in a game whose players move at once (`Clock.forMatch`). `hasConcurrentRounds` lets
  * every round-robin pool play all of its matches in one round. `isPublic` is whether anybody may see it listed, and
  * its matches watched.
  *
  * `gameSettings` is the owner's choice of each game parameter, as JSON, copied to every match and so to the engine;
  * `isLive` makes every match live, its turns and clock the engine's to run. `start` is when it is meant to be played,
  * shown and nothing more. `hasRoleChoice` has every match's seats choose their roles, whatever the game's preference
  * levels. `maxEntrants` is the most entries it takes. `isAutoStarted` has it begin each round as the last ends, its
  * first as it starts, and start by itself once it has `maxEntrants` -- or before, by its owner, who alone starts one
  * without a most. `playersPerMatch` is for a game without roles: how many players each match seats, `None` for every
  * member of a pool in one match. Always `None` for a game with roles, whose roles decide.
  */
case class TournamentSettings(
    isFriendly: Boolean = true,
    isInvitational: Boolean = true,
    hasLateEntries: Boolean = false,
    minRating: Option[Int] = None,
    maxRating: Option[Int] = None,
    entriesPerPlayer: Int = 1,
    roundDuration: Option[Duration] = None,
    turnDuration: Option[Duration] = None,
    hasConcurrentRounds: Boolean = false,
    isPublic: Boolean = true,
    gameSettings: String = "{}",
    isLive: Boolean = false,
    start: Option[Instant] = None,
    hasRoleChoice: Boolean = false,
    maxEntrants: Option[Int] = None,
    isAutoStarted: Boolean = false,
    playersPerMatch: Option[Int] = None
)

/** A design every game may offer, which a tournament is made from by copying its stages: one of the standard formats
  * the code defines ([[com.vivi.matchmaker.model.tournament.standard.StandardModels]]), as a site admin's sync last
  * wrote it, at `version`. `isRoot` is whether a tournament can be made from it; a model that is not is never listed or
  * offered, being the inner design of another's nesting stage. `category` names the game screen's Create button it is
  * offered under, if any. `poolSize` is the default pool size to suggest, `None` for the game's R -- or, with
  * `hasPoolOfEveryone`, for one pool of everyone entered when the tournament starts. `hasRoleChoice` is what a
  * tournament made from it starts with: every match's seats choose their roles. A model that is not `isActive` is one
  * the code no longer defines, kept for the tournaments made from it. `formOverrides` is the model's own wording of the
  * competition form's captions and tips, by `labels.<key>` or `tips.<key>`, `None` for one the form leaves out
  * ([[com.vivi.matchmaker.model.tournament.standard.StandardModel]] says more). `isOneMatch` makes a tournament made
  * from it take as many entries as one match seats, and no more. `isAutoStarted` is whether the form starts ticked to
  * begin a competition made from it when its seats are filled.
  */
case class TournamentModel(
    tournamentModelId: TournamentModelId,
    version: Int,
    name: String,
    description: String,
    category: Option[String],
    poolSize: Option[Int],
    hasLateEntries: Boolean,
    design: TournamentDesign,
    isActive: Boolean = true,
    hasRoleChoice: Boolean = false,
    isRoot: Boolean = false,
    formOverrides: Map[String, Option[String]] = Map.empty,
    hasPoolOfEveryone: Boolean = false,
    isOneMatch: Boolean = false,
    isAutoStarted: Boolean = false
)

/** What a site admin's sync of the models with the code did: the models it `added`, those it `updated` to a newer
  * version (or brought back), those it `deactivated` because the code no longer defines them and a tournament made from
  * them has entrants, and those it `deleted`, with the tournaments nobody had entered, because nothing needed them.
  */
case class TournamentModelSync(
    added: List[TournamentModelId],
    updated: List[TournamentModelId],
    deactivated: List[TournamentModelId],
    deleted: List[TournamentModelId]
)

/** A tournament, without its design or its state: those are rows of their own.
  *
  * `owner` may edit it and run its rounds. `tournamentModelId` is the model it was made from, whose stages were copied
  * into it. `defaultPoolSize` is the size of a pool of any stage that sets none; `None` until it starts for one made
  * from a model that `hasPoolOfEveryone` with no size asked for, when it becomes how many have entered.
  * `roundStartedAt` and `roundDeadline` are the round being played. `isStopped` is its owner having stopped it while
  * under way: no further round is begun, and it finishes once the round being played is over.
  */
case class Tournament(
    gameId: GameId,
    tournamentId: TournamentId,
    name: String,
    description: String,
    owner: PlayerId,
    tournamentModelId: TournamentModelId,
    defaultPoolSize: Option[Int],
    settings: TournamentSettings,
    status: TournamentStatus = TournamentStatus.Open,
    startedAt: Option[Instant] = None,
    endedAt: Option[Instant] = None,
    roundStartedAt: Option[Instant] = None,
    roundDeadline: Option[Instant] = None,
    checkedAt: Option[Instant] = None,
    isStopped: Boolean = false
)

object Tournament {

    /** The fewest entries, none withdrawn, that a tournament of `game` may start with: enough for one match, and never
      * fewer than two. The start refuses fewer, and the Start buttons are shown only from this many.
      */
    def leastToStart(game: Game): Int = math.max(2, game.requiredSeats)

    /* The day in a default name: `TournamentService.defaultName`'s "d MMM yyyy". */
    private val defaultNameDay = """\d{1,2} [A-Z][a-z]{2} \d{4}""".r

    /** Whether `name` is the one a competition made by `creator` without a name was given --
      * `TournamentService.defaultName`, their nickname and a day -- so that it can be shown by something better.
      */
    def isDefaultName(name: String, creator: String): Boolean = {
        val prefix = s"$creator, "
        name.startsWith(prefix) && defaultNameDay.matches(name.drop(prefix.length))
    }
}

/** An entry in a tournament: a player's in a plain game, a character's in a character game, the rating it entered at,
  * and whether it has withdrawn. `playerId` is who plays it now -- the player, or the character's current owner, and
  * `None` for a character nobody owns -- and `nickname` theirs. `characterName` is for showing a character entry by.
  */
case class Entrant(
    gameId: GameId,
    tournamentId: TournamentId,
    entrantId: EntrantId,
    playerId: Option[PlayerId],
    characterId: Option[CharacterId],
    ratingAtEntry: Int,
    enteredAt: Instant,
    withdrawnAt: Option[Instant] = None,
    nickname: String = "",
    characterName: Option[String] = None
) {
    def isWithdrawn: Boolean = withdrawnAt.isDefined
}

/** Where a tournament match is: its seats choosing roles, due to be created, created, or over -- `match.status` `C`,
  * `D`, `P` and `F`.
  */
enum TournamentMatchStatus(val code: String) {
    case Choosing extends TournamentMatchStatus("choosing")
    case Due extends TournamentMatchStatus("due")
    case Started extends TournamentMatchStatus("started")
    case Done extends TournamentMatchStatus("done")
}

object TournamentMatchStatus {
    def fromCode(code: String): TournamentMatchStatus =
        values
            .find(_.code == code)
            .getOrElse(throw new IllegalArgumentException(s"unknown tournament match status '$code'"))
}

/** One role in a seat's ranking of its match's roles, in a game whose roles are bid for, and the bid made on it: `None`
  * for none, a preference that costs nothing.
  */
case class RolePreference(gameRoleId: GameRoleId, bid: Option[Int] = None)

/** A seat of a tournament match, which is a `participant` row from the moment its pool is formed: its entrant, the role
  * it plays (`None` while still to be chosen), its turn to choose, what choosing cost it, and whether it forfeits
  * before play.
  *
  * In a game whose roles are bid for, `bid` is the price it holds its role at, set as its role is, and `preferences`
  * its ranking while the roles are still being bid for, best first: sealed, and gone once they are settled. A bidding
  * seat's `chosenAt` is when it last stated them.
  */
case class TournamentSeat(
    participantId: ParticipantId,
    entrantId: EntrantId,
    gameRoleId: Option[GameRoleId],
    chooseOrder: Option[Int],
    chooseStartedAt: Option[Instant] = None,
    chosenAt: Option[Instant] = None,
    isForfeit: Boolean = false,
    bid: Option[Int] = None,
    preferences: List[RolePreference] = Nil
)

/** A match of a tournament's round: a `match` row of one of its atomic pools, from the round it is played in until it
  * is over. Its status is the match's, from choosing roles to done.
  */
case class TournamentMatch(
    gameId: GameId,
    tournamentId: TournamentId,
    matchId: MatchId,
    poolId: Int,
    round: Int,
    status: TournamentMatchStatus,
    canTie: Boolean,
    seats: List[TournamentSeat],
    createFailure: Option[CreateFailure] = None
)

/** Why a tournament match is still due: its engine would not create its game. `tries` is how many tries in a row have
  * failed, `at` when the last did, and `error` what the engine said. Cleared once the game is made.
  */
case class CreateFailure(at: Instant, tries: Int, error: String) {

    /** Whether the queue has stopped trying, leaving it to the owner's Check round. */
    def isStopped: Boolean = tries >= CreateFailure.maxTries
}

object CreateFailure {

    /** How many tries in a row may fail before the queue stops trying to create a match. */
    val maxTries: Int = 3
}

/** What a tournament is created or edited with: the model it is made from, its default pool size (`None` for the
  * model's suggestion), and its settings. `owner` hands an existing tournament to another player; a new one is its
  * creator's. `entry` enters the creator in a new one as it is made, and `invite` invites a player to it; an edit
  * ignores both.
  */
case class TournamentRequest(
    name: String,
    tournamentModelId: TournamentModelId,
    description: String = "",
    defaultPoolSize: Option[Int] = None,
    settings: TournamentSettings = TournamentSettings(),
    owner: Option[PlayerId] = None,
    entry: Option[TournamentEntry] = None,
    invite: Option[TournamentInvitation] = None
)

/** A creator's entry in the tournament they are making: with which character of theirs, in a character game. */
case class TournamentEntry(characterId: Option[CharacterId] = None)

/** A player invited to the tournament being made, in a plain game, with what its creator wrote to them: quoted in the
  * mail that tells them, as an invitation made on its page is.
  */
case class TournamentInvitation(playerId: PlayerId, message: Option[String] = None)

/** A tournament as a list shows it: the tournament, its game's name, its owner's nickname, how many have entered,
  * whether the viewer owns it, has entered it, or is invited, and whether it is under way with every match of its round
  * over — so that, unless its rounds start themselves, it waits on its owner to start the next. `formatName` is the
  * name of the model it was made from, `category` that model's category -- the game screen's Create button it is
  * offered under, and the Open section it is listed in -- and `round` the round being played, `None` before it starts.
  */
case class TournamentSummary(
    tournament: Tournament,
    gameName: String,
    ownerNickname: String,
    entrants: Int,
    isOwner: Boolean,
    isEntered: Boolean,
    isInvited: Boolean,
    isRoundOver: Boolean = false,
    formatName: String = "",
    category: Option[String] = None,
    round: Option[Int] = None,
    /** The players its round waits on to choose a role, or to state their preferences for roles bid for, by nickname:
      * the matches still choosing cannot begin until they do.
      */
    waitingToChoose: List[String] = Nil
)

/** A seat of a match being played in a tournament's round, as its page shows it: the entrant, the role (once chosen),
  * whether it is this seat's turn to choose, and by when.
  *
  * In a game whose roles are bid for, `bid` is the price the seat holds its role at, given only once it holds one, and
  * `hasStatedPreferences` is a seat that has answered and is waiting on the others. Its preferences are sealed, and
  * never part of a view.
  */
case class TournamentSeatView(
    entrantId: EntrantId,
    role: Option[GameRoleId],
    isChoosing: Boolean,
    chooseBy: Option[Instant],
    bid: Option[Int] = None,
    hasStatedPreferences: Boolean = false
)

/** The caller's own current answer for one of their seats, in a match whose roles are still being bid for: so that the
  * page can show them what they sent, and they can change it.
  */
case class SeatPreferences(matchId: MatchId, preferences: List[RolePreference])

/** The caller's own standing preferences for the roles, stated for one of their entries, in a game whose roles are bid
  * for: so that the page can show them what they sent, and they can change it. Each match of the entry starts from
  * them.
  */
case class EntryPreferences(entrantId: EntrantId, preferences: List[RolePreference])

/** A match of the round being played: its pool, the match itself, where it is, and its seats. `createFailure` is why
  * its engine has not made its game, given only to the tournament's owner and admins.
  */
case class TournamentMatchView(
    poolId: Int,
    matchId: MatchId,
    status: TournamentMatchStatus,
    seats: List[TournamentSeatView],
    createFailure: Option[CreateFailure] = None
)

/** Everything a tournament's page shows: the tournament and its design, who has entered and who is invited -- players
  * in a plain game, characters in a character game -- its state once it has started, the matches of the round being
  * played, and what the viewer may do.
  */
case class TournamentDetail(
    summary: TournamentSummary,
    /** Its game's type, which decides whether players or characters enter and are invited: carried here because a
      * client may not have the game to ask -- a direct link, or a game no longer active.
      */
    gameType: GameType,
    design: com.vivi.matchmaker.model.tournament.TournamentDesign,
    entries: List[Entrant],
    invited: List[PlayerName],
    state: Option[com.vivi.matchmaker.model.tournament.TournamentState],
    round: List[TournamentMatchView] = Nil,
    invitedCharacters: List[InvitedCharacter] = Nil,
    /** Whether any of its matches has begun: until one has, stopping it deletes it. */
    hasBegunMatch: Boolean = false,
    /** The caller's own current preferences, for each of their seats in a match still choosing that has answered. None
      * in a detail built for anyone else.
      */
    myPreferences: List[SeatPreferences] = Nil,
    /** The caller's own standing preferences, for each of their entries that has stated them. None in a detail built
      * for anyone else.
      */
    myEntryPreferences: List[EntryPreferences] = Nil
)

/** A character invited to a tournament of a character game, with whoever owns it now: the invitation is the
  * character's, so it is its owner at the time who may answer it. `owner` is `None` for a character nobody owns.
  */
case class InvitedCharacter(character: CharacterName, owner: Option[PlayerName])

/** Where a player stands in a tournament they entered: the entry (by its character, in a character game), its seed and
  * stratum as they stand, whether it is out, how many are still in, and its final place once it is over.
  */
case class TournamentStanding(
    gameId: GameId,
    tournamentId: TournamentId,
    tournamentName: String,
    gameName: String,
    status: TournamentStatus,
    entrantId: EntrantId,
    characterName: Option[String],
    seed: Option[Int],
    stratum: Option[Int],
    isEliminated: Boolean,
    entrants: Int,
    finalRank: Option[Int]
)

/** A player by name, for a list that shows people. */
case class PlayerName(playerId: PlayerId, nickname: String)

/** A seat whose turn it is to choose a role, for the player who is to: where, and by when. `hasRoleBids` is a match
  * whose seats rank and bid for their roles instead.
  */
case class TournamentChoice(
    gameId: GameId,
    tournamentId: TournamentId,
    tournamentName: String,
    gameName: String,
    matchId: MatchId,
    chooseBy: Option[Instant],
    hasRoleBids: Boolean = false
)

/** A rank the owner gives one seat of a match they decide by hand. */
case class EntrantRank(entrantId: EntrantId, rank: Int)
