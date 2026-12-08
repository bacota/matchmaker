package com.vivi.matchmaker.model

import java.time.{Duration, Instant}

/** One row of a player's match list: the match, the game it belongs to, and the player's own participation in it. This
  * is a read model assembled by joining participant, match, and game — it exists because the lists the UI shows need
  * all three, and fetching them separately per match would be a query per row.
  *
  * @param due
  *   when the player's turn is due, if it is their turn at all
  * @param pending
  *   whether it is this player's turn. Set from what the engine reports about each participant, and the flag `due`
  *   selects on — not, despite an older reading of the name, whether the match has started yet
  * @param completedAt
  *   when the match was played to an end, if it was — the database's clock, stamped once. `isCompleted` is derived from
  *   it, as on `Match`, so a list can both ask whether a match is finished and say when
  * @param cancelled
  *   whether its tournament's owner called the match off; a cancelled match is over but has no result, and is listed
  *   with the finished ones rather than the active ones
  * @param isOwner
  *   whether this player owns the match — owns the tournament it is played in, and so is the only player who may cancel
  *   it. A property of the pair, not of the match, which is why it belongs on a read model that is already scoped to
  *   one player
  * @param characterId
  *   the character playing this participant's seat, if the game requires one
  */
case class MatchSummary(
    gameId: GameId,
    matchId: MatchId,
    // The game's display name: this is for showing.
    gameName: String,
    description: String,
    completedAt: Option[Instant],
    isCancelled: Boolean,
    isOwner: Boolean,
    start: Instant,
    due: Option[Instant],
    isPending: Boolean,
    participantId: ParticipantId,
    characterId: Option[CharacterId],
    // The clock this match is being played under, set from its tournament's round duration when
    // it was created in the engine. `due` says when this player's current turn runs out; these say
    // what rule produced it, which is not recoverable from the deadline alone.
    timeLimit: Option[Duration] = None,
    timeLimitKind: TimeLimitKind = TimeLimitKind.PerTurn,
    timeLimitUnit: TimeLimitUnit = TimeLimitUnit.Minutes,
    // Whether the match is played live: its turns and their clock are the game engine's, so for
    // one of these `isPending`, `due`, `whoseTurn` and `turnDue` are always empty — matchmaker is
    // not told whose turn it is — and the list says so rather than leave them looking stalled.
    isLive: Boolean = false,
    // Everyone whose turn it is, by nickname — usually one, but a game where several players
    // move at once has several, and an empty list means the match is waiting on nobody (it is
    // over, or matchmaker has not yet heard who moves first).
    //
    // `isPending` says whether the caller is among them, which is what the caller's own lists are
    // selected on; this says who the others are, which is what a match still being played is
    // waiting for.
    whoseTurn: Seq[String] = Nil,
    // When the turn now being taken runs out — the earliest deadline among the players named in
    // `whoseTurn`, which for a one-at-a-time game is simply that player's. Distinct from `due`,
    // which is the caller's own and is empty while it is somebody else's move.
    turnDue: Option[Instant] = None,
    // What is left on each player's clock, for a match played under a total (chess clock) limit
    // and empty for every other kind — a per-turn limit gives everyone the whole limit again on
    // every move, so there is no balance to run down and nothing to show.
    clocks: Seq[PlayerClock] = Nil,
    // Where anyone may watch, as the engine issued it when the match was created — and `None` both
    // for a match that was not offered as public and for an engine that serves no such page. A
    // spectator's url, not a player's: `playUrl` is the one that needs a seat, and it is
    // deliberately not on a summary at all, since a player's own row asks for the match when it
    // needs one.
    publicUrl: Option[String] = None,
    // Whether the engine has answered with this match's play url yet, on the caller's own running and due lists: a
    // match is listed from its start, written before its engine is asked to create the game, and until the engine
    // answers there is nothing for Play to open. False on every other list, which offers no Play.
    hasPlayUrl: Boolean = false,
    // Whether the match is friendly. Every match is, unless a game's admin says otherwise.
    isFriendly: Boolean = true,
    // When the match's archive was confirmed, as on `Match`.
    archivedAt: Option[Instant] = None,
    // Whether a friendly match's archive has expired: no Review or Watch link, and `publicUrl`
    // is cleared.
    isArchiveExpired: Boolean = false,
    // The value of each of the game's parameters this match is played under, in the order the
    // game defines them; empty for a game that has none.
    parameters: Seq[MatchParameter] = Nil,
    // How a finished match came out, as its game engine said it with the results: a line of
    // HTML, cleaned by `SummaryHtml`, shown in place of the result table. `None` for an engine that
    // sends none, for a match completed before engines could, and for one still being played.
    resultSummary: Option[String] = None,
    // Everyone else in the match, in seat order: who it was played against, each a way to their page.
    // "Else" is relative to the seat the list is about -- the player's on a player's page, the
    // character's on a character's -- and in a character game each comes with the character they played.
    opponents: Seq[Opponent] = Nil,
    // How the match came out for that same player, once there is a result to say so; `None` for a
    // match still being played, one called off, and one the engine reported no result for.
    outcome: Option[MatchOutcome] = None,
    // What the match did to that same player's Elo rating; `None` where `outcome` is, and for a friendly match, which
    // moves nobody.
    eloDelta: Option[Int] = None,
    // The character in the seat the list is about, by name, in a character game; `None` in a plain one.
    character: Option[CharacterName] = None,
    // When the match last moved -- its start, its latest turn, or its completion -- on the public lists, which are
    // ordered by it; `None` on every other list.
    lastTurn: Option[Instant] = None
) {

    /** Whether the match was played to an end. */
    def isCompleted: Boolean = completedAt.isDefined
}

/** One of the other seats in a match: the player in it -- in a character game, the one who owned the character when the
  * match was played, which is not necessarily who owns it now -- and the character they played, where there was one.
  * `player` is `None` for a character seat nobody played, its character having had no owner.
  */
case class Opponent(player: Option[PublicPlayer], character: Option[CharacterName] = None)

/** How a finished match came out for one player in it: what it added to their win-loss-draw record ([[MatchRecord]]),
  * so that a match marked won here is one counted as a win in the rankings.
  */
enum MatchOutcome(val code: String) {

    /** First on their own. */
    case Won extends MatchOutcome("WON")

    /** Anywhere below first. */
    case Lost extends MatchOutcome("LOST")

    /** First, but sharing it. */
    case Drew extends MatchOutcome("DREW")
}

object MatchOutcome {
    def fromCode(code: String): MatchOutcome =
        values.find(_.code == code).getOrElse(throw new IllegalArgumentException(s"unknown match outcome '$code'"))

    /** The outcome for a seat that finished at `rank`, among every seat's rank that has a result — the seat's own
      * included. Nothing for a seat with no result of its own: there is no outcome to read.
      */
    def of(rank: Option[Int], ranks: Seq[Int]): Option[MatchOutcome] =
        rank.map { mine =>
            val record = MatchRecord.of(rank = mine, ranks = ranks, forfeit = false)
            if (record.wins > 0) Won else if (record.draws > 0) Drew else Lost
        }
}
