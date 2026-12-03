package com.vivi.matchmaker.model

/** One of the values a game parameter may take.
  *
  * `value` is what the engine is sent; `displayName` is what a player is shown for it, in the competition form's
  * dropdown and in a match's settings — "Small" for a board size of `3x3`. Usually the two are the same, and a blank
  * `displayName` is saved as the value. Blank by default, so a game posted without it — an engine's `game.json`, say —
  * is read and shows each value as it is; a stored value always has one.
  *
  * `comment` is a note shown after the display name in that dropdown — "Small — for beginners". Most values have none,
  * and a blank one is none.
  */
case class GameParameterValue[T](
    gameId: GameId,
    gameParameterId: GameParameterId,
    value: T,
    displayName: String = "",
    comment: Option[String] = None
)

/** A setting a challenge or tournament picks for the game's engine — how many rounds a bout is, say.
  *
  * `name` is what the engine is sent: the key in a tournament's `settings`, and so in what the engine receives as a
  * match is created. `displayName` is what a player is shown for it — "Rounds" for `rounds`, "Board size" for
  * `board_size`. Often the two are the same, but both are always there.
  */
case class GameParameter[T](
    gameId: GameId,
    gameParameterId: GameParameterId,
    name: String,
    defaultValue: Option[T],
    values: Seq[GameParameterValue[T]],
    displayName: String
)

/** Whether a match needs a role filled.
  *
  * `Recommended` is a role a match can go without, as an optional one can, but which counts toward the size of a
  * tournament pool: a game's "R" is its required and recommended roles together. Outside tournaments the two are the
  * same, so everything that asks whether a start must wait for a role asks [[GameRole.isOptional]].
  */
enum RoleType(val code: String, val label: String) {
    case Required extends RoleType("required", "Required")
    case Recommended extends RoleType("recommended", "Recommended")
    case Optional extends RoleType("optional", "Optional")
}

object RoleType {
    def fromCode(code: String): RoleType =
        values.find(_.code == code).getOrElse(throw new IllegalArgumentException(s"unknown game_role.type '$code'"))
}

/** How a game's players take their turns: one after another, or all at once. A tournament spends a round's time
  * differently for each — a chess clock per seat for `Sequential`, a limit per turn for `Simultaneous`.
  */
enum MoveType(val code: String, val label: String) {
    case Sequential extends MoveType("seq", "Sequential")
    case Simultaneous extends MoveType("sim", "Simultaneous")
}

object MoveType {
    def fromCode(code: String): MoveType =
        values.find(_.code == code).getOrElse(throw new IllegalArgumentException(s"unknown game.move_type '$code'"))
}

/** Which bid wins a contested role, in a game whose players bid for their roles: the highest, or the lowest — the
  * fewest moves a player will agree to win within, say. Stored as the `code` in `game.bid_wins`.
  */
enum BidWins(val code: String, val label: String) {
    case High extends BidWins("high", "Highest bid")
    case Low extends BidWins("low", "Lowest bid")
}

object BidWins {
    def fromCode(code: String): BidWins =
        values.find(_.code == code).getOrElse(throw new IllegalArgumentException(s"unknown game.bid_wins '$code'"))
}

/** How a game's players bid for its roles as a match begins (design/role-bids-plan.md): which bid wins, what players
  * are shown a bid as (`displayName`, "Moves to win"), and the range a bid may take, `maxBid` `None` for no most.
  *
  * A bid is the most a player will pay for a role, or in a low-bid game the least they will accept. "No bid" is the
  * worst bid when claims are compared, but a role won without one costs nothing: 0, which is why a low-bid game's bids
  * start at 1.
  */
case class RoleBids(wins: BidWins, displayName: String, minBid: Int, maxBid: Option[Int] = None) {

    /** Whether a player may bid `bid`. */
    def isAllowed(bid: Int): Boolean = bid >= minBid && maxBid.forall(bid <= _)

    /** Orders two claims, positive when `a` is the better: any bid beats none, two bids by [[wins]], and two `None`s
      * are equal.
      */
    def compare(a: Option[Int], b: Option[Int]): Int = (a, b) match {
        case (None, None)       => 0
        case (Some(_), None)    => 1
        case (None, Some(_))    => -1
        case (Some(x), Some(y)) => if (wins == BidWins.High) Integer.compare(x, y) else Integer.compare(y, x)
    }

    /** What the winner of a role pays: 0 with no rivals or no bid of its own; otherwise one point better than the best
      * rival's bid, never beyond its own; and the weakest bid allowed when no rival bid at all -- `minBid` when high
      * wins, and `maxBid`, or 0 without one, when low wins.
      */
    def price(winner: Option[Int], rivals: List[Option[Int]]): Int = winner match {
        case None                      => 0
        case Some(_) if rivals.isEmpty => 0
        case Some(own) =>
            rivals.flatten match {
                case Nil =>
                    if (wins == BidWins.High) minBid else maxBid.getOrElse(0)
                case bids =>
                    if (wins == BidWins.High) math.min(bids.max + 1, own) else math.max(bids.min - 1, own)
            }
    }
}

/** A seat in a match. `name` is what the engine is told the seat is — the role it is sent with each player at a start.
  * `displayName` is what a player is shown for it, wherever matchmaker itself names the seat. Often the two are the
  * same, but both are always there.
  *
  * `preferenceLevel` ranks the roles a tournament hands out by seed: the highest level goes to the highest seed. `None`
  * for a role with no preference, which is every role until an admin gives it one.
  */
case class GameRole(
    gameRoleId: GameRoleId,
    gameId: GameId,
    name: String,
    roleType: RoleType,
    displayName: String,
    preferenceLevel: Option[Int] = None
) {

    /** Whether a match may start with this role empty: true of a recommended role as well as an optional one. */
    def isOptional: Boolean = roleType != RoleType.Required
}

/** Whether a game's entries and seats require an attached character. Mirrors the `game_type` discriminator column
  * (`'C'`/`'P'`) that `game` and every table split into a `character_*` sibling (`entrant`, `participant`) carry.
  */
enum GameType(val code: Char) {
    case Character extends GameType('C')
    case Plain extends GameType('P')
}
object GameType {
    def fromCode(c: Char): GameType =
        values.find(_.code == c).getOrElse(throw new IllegalArgumentException(s"unknown game_type code '$c'"))
}

/** What matchmaker does when a player's turn runs out.
  *
  * A property of the game, set by the admin who registers it: the tournament decides how long a turn may take, and the
  * game decides what happens when one takes longer. Stored as the `code` in `game.timeout_action`.
  *
  * `Forfeit` is the only action so far, and the only one the enforcement in `GameEngineService` knows how to carry out
  * — the match ends and whoever was still playing wins. The enum exists ahead of the second value because the column,
  * the API and the admin's dropdown all have to name the choice, and a boolean would have to be replaced the moment
  * there was one.
  */
enum TimeoutAction(val code: String, val label: String) {

    /** The player who ran out loses; everyone else wins by forfeit. */
    case Forfeit extends TimeoutAction("FORFEIT", "Forfeit the match")
}

object TimeoutAction {
    def fromCode(code: String): TimeoutAction =
        values
            .find(_.code == code)
            .getOrElse(throw new IllegalArgumentException(s"unknown timeout_action '$code'"))
}

case class Game(
    gameId: GameId,
    gameType: GameType,
    // The game's stable handle: what the engine is told at a start, and what the local
    // registration scripts and migrations find it by. Players are shown `displayName`, which an admin may change without detaching
    // the game from any of those.
    name: String,
    displayName: String,
    description: String,
    url: String,
    isActive: Boolean,
    roles: Seq[GameRole],
    parameters: Seq[GameParameter[?]],
    // The engine's identity. A request made on the game's behalf (a move, a result, a character
    // it made) is authorized by the API key it carries being one stored with a game of this
    // identity.
    externalId: String,
    // What happens when a player's turn runs out. Defaulted rather than required, because every
    // game had this behaviour decided for it by the migration that added the column, and
    // Forfeit is what it decided.
    timeoutAction: TimeoutAction = TimeoutAction.Forfeit,
    /* Where a player makes a character for this game, for a character game whose engine offers
     * a page for it. Characters are made in their engine, which then reports each one to matchmaker,
     * so this is where matchmaker's UI sends a player who has none. `None` for a plain game, and for
     * a character game nobody has given one. */
    characterUrl: Option[String] = None,
    /* Whether the game has an engine API key stored — never the key itself, which no read of a
     * game carries. What the admin form shows in its place, so that an admin can tell a game whose
     * engine will refuse every call from one that is ready. Read-only: a save sets the key, not this. */
    hasApiKey: Boolean = false,
    /* For a game without roles, how many players a match may seat: `minPlayers` is set, and
     * `maxPlayers` is the most or `None` for no limit. `None` and `None` for a game whose roles are
     * its seats, which is every game until an admin says otherwise. A game has one or the other,
     * never both: see [[isRoleless]]. */
    minPlayers: Option[Int] = None,
    maxPlayers: Option[Int] = None,
    /* Whether players move in turn or all at once. Sequential for every game until an admin says
     * otherwise. */
    moveType: MoveType = MoveType.Sequential,
    /* How many turns a simultaneous game lasts, for a tournament to divide a round's time among.
     * `None` where the game does not say, in which case a tournament must. */
    maxTurns: Option[Int] = None,
    /* Whether the game's engine is trusted with a player's refresh token, which matchmaker's UI hands
     * to the engine's pages beside the ID token only when this is set. Not set for a new game until an
     * admin says so: an engine that is not trusted gets only the short-lived ID token. */
    isTrusted: Boolean = false,
    /* Whether any player may make a competition of the game whose matches are not friendly. Only its admins may
     * otherwise. Not set for a new game until an admin says so. */
    canAnyoneMakeRated: Boolean = false,
    /* How the game's players bid for its roles as a match begins, `None` for a game whose roles are
     * not bid for. Defaulted, so a `game.json` without it reads as before. */
    roleBids: Option[RoleBids] = None
) {

    /** Whether the game's players bid for their roles. */
    def hasRoleBids: Boolean = roleBids.isDefined

    /** Whether the game is played without roles, by any number of players in its range: a tournament then says how many
      * each match seats, and every seat is the same. Such a game is always simultaneous, so no seat goes first. A rated
      * match of it moves its players' overall ratings only.
      */
    def isRoleless: Boolean = minPlayers.isDefined

    /** Whether a match of the game seats its players without roles, every seat alike: a game without roles, and one
      * whose roles are all optional or retired, which no match needs -- retired roles are not read as the game's, so
      * one whose roles are all retired has none. Unlike [[isRoleless]], the latter may move in turn.
      */
    def isSeatedWithoutRoles: Boolean = isRoleless || roles.forall(_.roleType == RoleType.Optional)

    /** The fewest players a match seated without roles starts with: a game without roles' own least, and otherwise two.
      * `None` for a game whose matches seat roles.
      */
    def fewestPlayers: Option[Int] = minPlayers.orElse(Option.when(isSeatedWithoutRoles)(Game.fewestWithoutRoles))

    /** The game's "R": how many seats a tournament pool is sized by — its required and recommended roles, or the fewest
      * players a match seated without roles can start with, which is what a tournament that says no more starts from.
      */
    def poolSeats: Int = fewestPlayers.getOrElse(roles.count(_.roleType != RoleType.Optional))

    /** How many seats must be filled for a match to start. */
    def requiredSeats: Int = fewestPlayers.getOrElse(roles.count(_.roleType == RoleType.Required))

    /** The most seats a match can have: one per role, or a game without roles' maximum, `None` for no limit. */
    def mostSeats: Option[Int] = if (roles.isEmpty) maxPlayers else Some(roles.size)
}

object Game {

    /** The fewest players a match seated without roles starts with, in a game that does not say. */
    val fewestWithoutRoles: Int = 2
}
