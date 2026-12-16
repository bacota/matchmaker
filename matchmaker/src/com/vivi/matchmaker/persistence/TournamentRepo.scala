package com.vivi.matchmaker.persistence

import cats.effect.IO
import cats.syntax.all._
import skunk._
import skunk.data.Arr
import skunk.implicits._
import skunk.codec.all._
import natchez.Trace.Implicits.noop
import java.time.{Duration, Instant}
import com.vivi.matchmaker.model._

/** Reads and writes `tournament`: a tournament's settings, the model it was made from, and where it is.
  *
  * Its design is its `stage` rows ([[StageRepo]]) and its progress is rows of their own; the round being played, when
  * it began and when it must be over, is read from `round` through `current_round`, and written there by whoever starts
  * a round. Every change to a tournament reads it first under [[readForUpdate]]'s lock.
  *
  * Opens no transaction of its own; that is the calling service's job.
  */
class TournamentRepo(session: Session[IO]) {
    private val gameId = SkunkIdCodecs.gameId
    private val tournamentId = SkunkIdCodecs.tournamentId
    private val modelId = SkunkIdCodecs.tournamentModelId
    private val playerId = SkunkIdCodecs.playerId
    private val instant = SkunkCodecs.instant
    private val settings = SkunkCodecs.jsonb

    private val status: Codec[TournamentStatus] = text.imap(TournamentStatus.fromCode)(_.code)

    // round_duration is bound and read as a number of seconds, as MatchRepo does time_limit.
    private def seconds(d: Option[Duration]): Option[Double] = d.map(_.getSeconds.toDouble)
    private def duration(s: Option[Double]): Option[Duration] = s.map(v => Duration.ofSeconds(v.toLong))

    // What is written of a tournament, in the order of `insert` and `updateRow`.
    private type Written = (
        String,
        String,
        PlayerId,
        TournamentStatus,
        TournamentModelId,
        Option[Int],
        Boolean,
        Boolean,
        Boolean,
        Option[Int],
        Option[Int],
        Boolean,
        Int,
        Option[Double],
        Option[Double],
        Boolean,
        Option[Instant],
        Option[Instant],
        Option[Instant],
        String,
        Boolean,
        Option[Instant],
        Boolean,
        Option[Int],
        Boolean,
        Option[Int]
    )

    private val written: Codec[Written] =
        text *: text *: playerId *: status *: modelId *: int4.opt *: bool *: bool *: bool *: int4.opt *: int4.opt *:
            bool *: int4 *: float8.opt *: float8.opt *: bool *: instant.opt *: instant.opt *: instant.opt *: settings *:
            bool *: instant.opt *: bool *: int4.opt *: bool *: int4.opt

    // What is read: the written columns, then the round being played's start and deadline, and whether it is stopped,
    // which only [[stop]] writes.
    private type Row = (Written, Option[Instant], Option[Instant], Boolean)
    private val row: Codec[Row] = written *: instant.opt *: instant.opt *: bool

    private def columnsOf(t: String): Fragment[Void] =
        sql"""#$t.name, #$t.description, #$t.owner, #$t.status, #$t.tournament_model_id, #$t.default_pool_size,
              #$t.is_friendly, #$t.is_invitational, #$t.has_late_entries, #$t.min_rating, #$t.max_rating,
              #$t.is_public, #$t.entries_per_player, EXTRACT(EPOCH FROM #$t.round_duration)::float8,
              EXTRACT(EPOCH FROM #$t.turn_duration)::float8,
              #$t.has_concurrent_rounds, #$t.started_at, #$t.ended_at, #$t.checked_at, #$t.settings, #$t.is_live, #$t.start,
              #$t.has_role_choice, #$t.max_entrants, #$t.is_auto_started, #$t.players_per_match,
              (SELECT r.start_date FROM round r
                WHERE r.game_id = #$t.game_id AND r.tournament_id = #$t.tournament_id AND r.round = #$t.current_round),
              (SELECT r.deadline FROM round r
                WHERE r.game_id = #$t.game_id AND r.tournament_id = #$t.tournament_id AND r.round = #$t.current_round),
              #$t.is_stopped"""

    private val columns = columnsOf("tournament")

    private def writtenOf(t: Tournament): Written =
        (
          t.name,
          t.description,
          t.owner,
          t.status,
          t.tournamentModelId,
          t.defaultPoolSize,
          t.settings.isFriendly,
          t.settings.isInvitational,
          t.settings.hasLateEntries,
          t.settings.minRating,
          t.settings.maxRating,
          t.settings.isPublic,
          t.settings.entriesPerPlayer,
          seconds(t.settings.roundDuration),
          seconds(t.settings.turnDuration),
          t.settings.hasConcurrentRounds,
          t.startedAt,
          t.endedAt,
          t.checkedAt,
          t.settings.gameSettings,
          t.settings.isLive,
          t.settings.start,
          t.settings.hasRoleChoice,
          t.settings.maxEntrants,
          t.settings.isAutoStarted,
          t.settings.playersPerMatch
        )

    private def tournamentOf(game: GameId, id: TournamentId, r: Row): Tournament = {
        val (w, roundStartedAt, roundDeadline, stopped) = r
        val (
          name,
          description,
          owner,
          st,
          model,
          defaultPoolSize,
          friendly,
          invitational,
          late,
          minRating,
          maxRating,
          isPublic,
          entries,
          roundSeconds,
          turnSeconds,
          concurrentRounds,
          startedAt,
          endedAt,
          checkedAt,
          gameSettings,
          live,
          start,
          chooseRoles,
          maxEntrants,
          autoStart,
          playersPerMatch
        ) = w
        Tournament(
          gameId = game,
          tournamentId = id,
          name = name,
          description = description,
          owner = owner,
          tournamentModelId = model,
          defaultPoolSize = defaultPoolSize,
          settings = TournamentSettings(
            isFriendly = friendly,
            isInvitational = invitational,
            hasLateEntries = late,
            minRating = minRating,
            maxRating = maxRating,
            entriesPerPlayer = entries,
            roundDuration = duration(roundSeconds),
            turnDuration = duration(turnSeconds),
            hasConcurrentRounds = concurrentRounds,
            isPublic = isPublic,
            gameSettings = gameSettings,
            isLive = live,
            start = start,
            hasRoleChoice = chooseRoles,
            maxEntrants = maxEntrants,
            isAutoStarted = autoStart,
            playersPerMatch = playersPerMatch
          ),
          status = st,
          startedAt = startedAt,
          endedAt = endedAt,
          roundStartedAt = roundStartedAt,
          roundDeadline = roundDeadline,
          checkedAt = checkedAt,
          isStopped = stopped
        )
    }

    // first_stage_id is written as a placeholder, and set by StageRepo.copy before the transaction commits: the two
    // reference each other, and the key between them is deferred.
    private val insert: Query[GameId *: Option[String] *: Written, TournamentId] =
        sql"""INSERT INTO tournament (game_id, site_origin, name, description, owner, status, tournament_model_id, default_pool_size,
                                      is_friendly, is_invitational, has_late_entries, min_rating, max_rating,
                                      is_public, entries_per_player, round_duration, turn_duration,
                                      has_concurrent_rounds, started_at, ended_at, checked_at, settings, is_live,
                                      start, has_role_choice,
                                      max_entrants, is_auto_started, players_per_match, first_stage_id)
          VALUES ($gameId, ${text.opt}, $text, $text, $playerId, $status, $modelId, ${int4.opt}, $bool, $bool, $bool, ${int4.opt},
                  ${int4.opt}, $bool, $int4, ${float8.opt} * INTERVAL '1 second',
                  ${float8.opt} * INTERVAL '1 second', $bool, ${instant.opt},
                  ${instant.opt}, ${instant.opt}, $settings, $bool, ${instant.opt}, $bool, ${int4.opt}, $bool, ${int4.opt}, 0)
          RETURNING tournament_id""".query(tournamentId)

    /** Writes a new tournament. Its stages are written next, by [[StageRepo.copy]], in the same transaction.
      *
      * `siteOrigin` is the game site it was made on, when it was made on one: see [[siteOrigin]].
      */
    def create(t: Tournament, siteOrigin: Option[String]): IO[Tournament] =
        session.unique(insert)(t.gameId *: siteOrigin *: writtenOf(t)).map(id => t.copy(tournamentId = id))

    private val selectSiteOrigin: Query[(GameId, TournamentId), Option[String]] =
        sql"SELECT site_origin FROM tournament WHERE game_id = $gameId AND tournament_id = $tournamentId"
            .query(text.opt)

    /** The origin of the game site a tournament was made on, or `None` for one made on the main domain, made before
      * sites were recorded, or not there. Read only to choose the site its mail sends people to; it is not part of
      * [[Tournament]]. See design/game-sites-plan.md.
      */
    def siteOrigin(gameId: GameId, tournamentId: TournamentId): IO[Option[String]] =
        session.option(selectSiteOrigin)((gameId, tournamentId)).map(_.flatten)

    private val select: Query[(GameId, TournamentId), Row] =
        sql"SELECT $columns FROM tournament WHERE game_id = $gameId AND tournament_id = $tournamentId".query(row)

    private val selectForUpdate: Query[(GameId, TournamentId), Row] =
        sql"SELECT $columns FROM tournament WHERE game_id = $gameId AND tournament_id = $tournamentId FOR UPDATE"
            .query(row)

    def read(game: GameId, id: TournamentId): IO[Option[Tournament]] =
        session.option(select)((game, id)).map(_.map(tournamentOf(game, id, _)))

    // Of each tournament named, unnested as (game, tournament) pairs so that each is a lookup on its key.
    private val selectFor: Query[(Arr[Int], Arr[Long]), GameId *: TournamentId *: Row] =
        sql"""SELECT t.game_id, t.tournament_id, ${columnsOf("t")}
          FROM unnest(${_int4}, ${_int8}) AS k (game_id, tournament_id)
          JOIN tournament t ON t.game_id = k.game_id AND t.tournament_id = k.tournament_id"""
            .query(gameId *: tournamentId *: row)

    /** As [[read]], for each of several tournaments in one query, by key: those not there are left out. */
    def readFor(tournaments: List[TournamentKey]): IO[Map[TournamentKey, Tournament]] =
        if (tournaments.isEmpty) IO.pure(Map.empty)
        else
            session
                .execute(selectFor)(TournamentKey.arrays(tournaments))
                .map(_.map { case game *: id *: r =>
                    TournamentKey(game, id) -> tournamentOf(game = game, id = id, r = r)
                }.toMap)

    /** As [[read]], locking the tournament for the rest of the transaction: what every change to it reads first. */
    def readForUpdate(game: GameId, id: TournamentId): IO[Option[Tournament]] =
        session.option(selectForUpdate)((game, id)).map(_.map(tournamentOf(game, id, _)))

    private val updateRow: Command[Tuple.Concat[Written, (GameId, TournamentId)]] =
        sql"""UPDATE tournament SET name = $text, description = $text, owner = $playerId, status = $status,
                 tournament_model_id = $modelId, default_pool_size = ${int4.opt}, is_friendly = $bool,
                 is_invitational = $bool, has_late_entries = $bool, min_rating = ${int4.opt}, max_rating = ${int4.opt},
                 is_public = $bool, entries_per_player = $int4, round_duration = ${float8.opt} * INTERVAL '1 second',
                 turn_duration = ${float8.opt} * INTERVAL '1 second', has_concurrent_rounds = $bool,
                 started_at = ${instant.opt},
                 ended_at = ${instant.opt}, checked_at = ${instant.opt}, settings = $settings, is_live = $bool,
                 start = ${instant.opt}, has_role_choice = $bool, max_entrants = ${int4.opt}, is_auto_started = $bool,
                 players_per_match = ${int4.opt}
          WHERE game_id = $gameId AND tournament_id = $tournamentId""".command

    /** Rewrites the tournament's own columns. Not the round being played, which is the round's to say. */
    def update(t: Tournament): IO[Unit] =
        session.execute(updateRow)(writtenOf(t) ++ (t.gameId, t.tournamentId)).void

    private val updateStopped: Command[(GameId, TournamentId)] =
        sql"""UPDATE tournament SET is_stopped = true
          WHERE game_id = $gameId AND tournament_id = $tournamentId""".command

    /** Marks a running tournament stopped: no further round of it is begun. Apart from [[update]], which leaves it
      * alone, so that nothing written back from a tournament read before the stop can undo it.
      */
    def stop(game: GameId, id: TournamentId): IO[Unit] =
        session.execute(updateStopped)((game, id)).void

    private val selectStarted: Query[(GameId, TournamentId), Boolean] =
        sql"SELECT started_at IS NOT NULL FROM tournament WHERE game_id = $gameId AND tournament_id = $tournamentId"
            .query(bool)

    /** The tournament's progress as the rules hold it, read from its rows ([[TournamentStateRepo]]), or `None` before
      * it has started.
      */
    def readState(game: GameId, id: TournamentId): IO[Option[com.vivi.matchmaker.model.tournament.TournamentState]] =
        session.option(selectStarted)((game, id)).flatMap {
            case Some(true) => new TournamentStateRepo(session).load(game, id).map(_.map(_.state))
            case _          => IO.pure(None)
        }

    /** Writes the rules' next state, as what changed from the one its rows hold now ([[TournamentStateRepo.write]]). */
    def writeState(
        game: GameId,
        id: TournamentId,
        state: com.vivi.matchmaker.model.tournament.TournamentState
    ): IO[Unit] =
        new TournamentStateRepo(session).write(game = game, tournament = id, after = state).void

    private val selectForGame: Query[GameId, TournamentId *: Row] =
        sql"""SELECT tournament_id, $columns FROM tournament WHERE game_id = $gameId
          ORDER BY create_date DESC, tournament_id DESC""".query(tournamentId *: row)

    private val selectHasUnfinished: Query[GameId, Boolean] =
        sql"""SELECT EXISTS (SELECT 1 FROM tournament WHERE game_id = $gameId AND status IN ('open', 'running'))"""
            .query(bool)

    /** Whether a game has a tournament still open for entries or under way. */
    def hasUnfinished(game: GameId): IO[Boolean] = session.unique(selectHasUnfinished)(game)

    /** Every tournament of a game, newest first. */
    def listForGame(game: GameId): IO[List[Tournament]] =
        session.execute(selectForGame)(game).map(_.map { case id *: r => tournamentOf(game = game, id = id, r = r) })

    // A player's tournaments that are not over, by key: owned, entered (with any entry, withdrawn or not), or invited
    // to -- themselves, or a character they own now. A union of four lookups, each served by an index on the player,
    // where an OR of them across `tournament` would read every tournament there is. Each drops what is over before
    // the union, the owned ones by the partial index `tournament_owner_not_over`, which their predicate matches.
    private val playersLiveTournaments: Fragment[(PlayerId, PlayerId, PlayerId, PlayerId)] =
        sql"""SELECT game_id, tournament_id FROM tournament
                WHERE owner = $playerId AND status IN ('open', 'running')
          UNION SELECT e.game_id, e.tournament_id FROM entrant_player e
                JOIN tournament t ON t.game_id = e.game_id AND t.tournament_id = e.tournament_id
                WHERE e.player_id = $playerId AND t.status IN ('open', 'running')
          UNION SELECT i.game_id, i.tournament_id FROM player_invitation i
                JOIN tournament t ON t.game_id = i.game_id AND t.tournament_id = i.tournament_id
                WHERE i.player_id = $playerId AND t.status IN ('open', 'running')
          UNION SELECT ci.game_id, ci.tournament_id FROM character_invitation ci
                JOIN "character" c ON c.game_id = ci.game_id AND c.character_id = ci.character_id
                JOIN tournament t ON t.game_id = ci.game_id AND t.tournament_id = ci.tournament_id
                WHERE c.player_id = $playerId AND t.status IN ('open', 'running')"""

    // A challenge that is over is a match played, which the completed matches list: a player's tournament lists
    // leave it out, so that they grow with the tournaments being played and not with every challenge ever played.
    private val challenge = com.vivi.matchmaker.model.tournament.standard.SingleMatch.id
    private val isListed: Fragment[Void] =
        sql"(t.tournament_model_id <> '#$challenge' OR t.status IN ('open', 'running'))"
    // Not yet started: what a game's screen lists, as the partial index `tournament_not_started` is written.
    private val isNotStarted: Fragment[Void] = sql"t.status = 'open'"

    // What a list shows beside each tournament `t`, joined to its game `g`, its owner `o` and its format `f`, for a
    // viewer: its game's name, its owner's nickname, how many entries are still in it, whether the viewer has an entry
    // or an invitation, whether it is under way with every match of its round over -- waiting, unless its rounds start
    // themselves, on its owner -- the name and category of its format, the round being played, and who that round
    // waits on to choose a role or state their preferences
    // for roles bid for: the seats `TournamentMatchRepo.choosingFor` finds for their player, by nickname.
    private val summaryColumns =
        sql"""g.display_name, o.nickname,
              (SELECT count(*) FROM entrant e
                WHERE e.game_id = t.game_id AND e.tournament_id = t.tournament_id AND e.withdrawn_at IS NULL),
              EXISTS (SELECT 1 FROM entrant_player e
                       WHERE e.game_id = t.game_id AND e.tournament_id = t.tournament_id AND e.player_id = $playerId),
              EXISTS (SELECT 1 FROM player me WHERE me.player_id = $playerId AND (
                       EXISTS (SELECT 1 FROM player_invitation i
                                WHERE i.game_id = t.game_id AND i.tournament_id = t.tournament_id AND i.player_id = me.player_id)
                       OR EXISTS (SELECT 1 FROM character_invitation ci
                                  JOIN "character" c ON c.game_id = ci.game_id AND c.character_id = ci.character_id
                                  WHERE ci.game_id = t.game_id AND ci.tournament_id = t.tournament_id
                                    AND c.player_id = me.player_id))),
              t.status = 'running' AND t.current_round IS NOT NULL AND NOT EXISTS (SELECT 1 FROM match m
                       WHERE m.game_id = t.game_id AND m.tournament_id = t.tournament_id
                         AND m.round = t.current_round AND m.status <> 'F'),
              f.name, f.category,
              t.current_round,
              COALESCE((SELECT array_agg(DISTINCT pl.nickname ORDER BY pl.nickname) FROM match m
                         JOIN participant s ON s.game_id = m.game_id AND s.match_id = m.match_id
                         JOIN player pl ON pl.player_id = s.player_id
                         WHERE m.game_id = t.game_id AND m.tournament_id = t.tournament_id
                           AND m.round = t.current_round AND m.status = 'C'
                           AND s.game_role_id IS NULL AND NOT s.is_forfeit AND s.chosen_at IS NULL
                           AND s.choose_order = (SELECT min(o.choose_order) FROM participant o
                                                  WHERE o.game_id = s.game_id AND o.match_id = s.match_id
                                                    AND o.game_role_id IS NULL AND NOT o.is_forfeit)),
                       '{}')"""

    private val summaryRow = text *: text *: int8 *: bool *: bool *: bool *: text *: text.opt *: int4.opt *: _text

    // The row decodes as one element, its summary as ten more: (game, id, row, game name, owner, entries,
    // entered, invited, round over, format, category, round, waiting to choose).
    private type SummaryRow = (
        GameId,
        TournamentId,
        Row,
        String,
        String,
        Long,
        Boolean,
        Boolean,
        Boolean,
        String,
        Option[String],
        Option[Int],
        Arr[String]
    )
    private val summaryCodec: Codec[SummaryRow] = gameId *: tournamentId *: row *: summaryRow

    private def summaryOf(viewer: PlayerId)(s: SummaryRow): TournamentSummary = {
        val (
          game,
          id,
          r,
          gameName,
          owner,
          entrants,
          entered,
          invited,
          roundOver,
          formatName,
          category,
          round,
          choosing
        ) =
            s
        val t = tournamentOf(game = game, id = id, r = r)
        TournamentSummary(
          tournament = t,
          gameName = gameName,
          ownerNickname = owner,
          entrants = entrants.toInt,
          isOwner = t.owner == viewer,
          isEntered = entered,
          isInvited = invited,
          isRoundOver = roundOver,
          formatName = formatName,
          category = category,
          round = round,
          waitingToChoose = choosing.flattenTo(List)
        )
    }

    // A Single Match: a challenge.
    private val singleMatch = com.vivi.matchmaker.model.tournament.standard.SingleMatch.id

    // Whether the viewer could enter one taking entries now, as `TournamentService.enterIn` decides it: not full, with an
    // entry left to them, not a challenge whose sides are bid for with an entry yet to state them, their rating in its range, and -- by invitation, unless it is theirs -- invited. In a
    // character game it is a character of theirs that enters, so one must be free to: not in already, and invited if
    // invitations decide. The viewer is bound once, as `v.id`, and their rating once, as `r.rating`.
    private val canEnter: Fragment[PlayerId] =
        sql"""EXISTS (
              SELECT 1 FROM (SELECT $playerId AS id) v
              CROSS JOIN LATERAL (
                  SELECT coalesce((SELECT er.rating FROM elo_rating er
                                    WHERE er.game_id = t.game_id AND er.player_id = v.id), #${EloRating.initial.toString})
                      AS rating
              ) r
              WHERE (SELECT count(*) FROM entrant_player e
                      JOIN entrant n
                        ON n.game_id = e.game_id AND n.tournament_id = e.tournament_id AND n.entrant_id = e.entrant_id
                      WHERE e.game_id = t.game_id AND e.tournament_id = t.tournament_id AND e.player_id = v.id
                        AND n.withdrawn_at IS NULL) < t.entries_per_player
                AND (t.max_entrants IS NULL
                  OR (SELECT count(*) FROM entrant n
                       WHERE n.game_id = t.game_id AND n.tournament_id = t.tournament_id AND n.withdrawn_at IS NULL)
                     < t.max_entrants)
                -- A challenge whose sides are bid for opens once every entry in it has stated its preferences.
                AND NOT (t.tournament_model_id = '#$singleMatch' AND g.bid_wins IS NOT NULL
                  AND EXISTS (SELECT 1 FROM entrant n
                               WHERE n.game_id = t.game_id AND n.tournament_id = t.tournament_id
                                 AND n.withdrawn_at IS NULL AND n.preferences_stated_at IS NULL))
                AND (t.min_rating IS NULL OR r.rating >= t.min_rating)
                AND (t.max_rating IS NULL OR r.rating <= t.max_rating)
                AND (g.game_type = 'P'
                      AND (NOT t.is_invitational OR t.owner = v.id
                        OR EXISTS (SELECT 1 FROM player_invitation i
                                    WHERE i.game_id = t.game_id AND i.tournament_id = t.tournament_id
                                      AND i.player_id = v.id))
                  OR g.game_type = 'C'
                      AND EXISTS (SELECT 1 FROM "character" c
                                   WHERE c.game_id = t.game_id AND c.player_id = v.id
                                     AND NOT EXISTS (SELECT 1 FROM character_entrant ce
                                                      JOIN entrant n
                                                        ON n.game_id = ce.game_id AND n.tournament_id = ce.tournament_id
                                                       AND n.entrant_id = ce.entrant_id
                                                      WHERE ce.game_id = t.game_id AND ce.tournament_id = t.tournament_id
                                                        AND ce.character_id = c.character_id
                                                        AND n.withdrawn_at IS NULL)
                                     AND (NOT t.is_invitational OR t.owner = v.id
                                       OR EXISTS (SELECT 1 FROM character_invitation ci
                                                   WHERE ci.game_id = t.game_id
                                                     AND ci.tournament_id = t.tournament_id
                                                     AND ci.character_id = c.character_id))))
          )"""

    // A game's open competitions that the viewer could enter, every category of them in one statement, read by
    // `tournament_not_started` and holding only the rows it shows, so that no invitationals the viewer has no part in
    // are read and summarised to be thrown away. The viewer's own come first, then everybody else's, newest first
    // within each.
    private val selectEnterableForGame: Query[((PlayerId, PlayerId), GameId, PlayerId, PlayerId), SummaryRow] =
        sql"""SELECT t.game_id, t.tournament_id, ${columnsOf("t")}, $summaryColumns
          FROM tournament t JOIN game g ON g.game_id = t.game_id JOIN player o ON o.player_id = t.owner
          JOIN tournament_model f ON f.tournament_model_id = t.tournament_model_id
          WHERE t.game_id = $gameId AND $isNotStarted AND $canEnter
          ORDER BY t.owner <> $playerId, t.create_date DESC, t.tournament_id DESC""".query(summaryCodec)

    private val selectNotOverForPlayer
        : Query[((PlayerId, PlayerId), (PlayerId, PlayerId, PlayerId, PlayerId), GameScope), SummaryRow] =
        sql"""SELECT t.game_id, t.tournament_id, ${columnsOf("t")}, $summaryColumns
          FROM ($playersLiveTournaments) mine
          JOIN tournament t ON t.game_id = mine.game_id AND t.tournament_id = mine.tournament_id
          JOIN game g ON g.game_id = t.game_id JOIN player o ON o.player_id = t.owner
          JOIN tournament_model f ON f.tournament_model_id = t.tournament_model_id
          WHERE ${SkunkCodecs.inGameScope("t.game_id")}
          ORDER BY t.create_date DESC, t.tournament_id DESC""".query(summaryCodec)

    // When a tournament that is over ended: `ended_at` as it finished, and its last change for one that has none.
    private val endedAt = sql"coalesce(t.ended_at, t.update_date)"

    private val selectEndedOwnedSince: Query[((PlayerId, PlayerId), PlayerId, Instant, GameScope), SummaryRow] =
        sql"""SELECT t.game_id, t.tournament_id, ${columnsOf("t")}, $summaryColumns
          FROM tournament t JOIN game g ON g.game_id = t.game_id JOIN player o ON o.player_id = t.owner
          JOIN tournament_model f ON f.tournament_model_id = t.tournament_model_id
          WHERE t.owner = $playerId AND t.status IN ('finished', 'cancelled') AND $endedAt >= $instant
            AND ${SkunkCodecs.inGameScope("t.game_id")}
          ORDER BY $endedAt DESC, t.tournament_id DESC""".query(summaryCodec)

    private val selectSummary: Query[((PlayerId, PlayerId), GameId, TournamentId), SummaryRow] =
        sql"""SELECT t.game_id, t.tournament_id, ${columnsOf("t")}, $summaryColumns
          FROM tournament t JOIN game g ON g.game_id = t.game_id JOIN player o ON o.player_id = t.owner
          JOIN tournament_model f ON f.tournament_model_id = t.tournament_model_id
          WHERE t.game_id = $gameId AND t.tournament_id = $tournamentId""".query(summaryCodec)

    /** A game's open competitions that `viewer` could enter now: their own, then everybody else's. Newest first within
      * each.
      */
    def openForGame(game: GameId, viewer: PlayerId): IO[List[TournamentSummary]] =
        session.execute(selectEnterableForGame)(((viewer, viewer), game, viewer, viewer)).map(_.map(summaryOf(viewer)))

    /** The tournaments `viewer` owns, has entered or is invited to, in the games `games` allows, that are not over,
      * newest first.
      */
    def summariesForPlayer(viewer: PlayerId, games: GameScope): IO[List[TournamentSummary]] =
        session
            .execute(selectNotOverForPlayer)(((viewer, viewer), (viewer, viewer, viewer, viewer), games))
            .map(_.map(summaryOf(viewer)))

    /** The tournaments `viewer` owns that finished or were cancelled since `since`, the most recently ended first. */
    def endedOwnedSince(viewer: PlayerId, since: Instant, games: GameScope): IO[List[TournamentSummary]] =
        session
            .execute(selectEndedOwnedSince)(((viewer, viewer), viewer, since, games))
            .map(_.map(summaryOf(viewer)))

    /** One tournament as `viewer` sees it in a list. */
    def summary(game: GameId, id: TournamentId, viewer: PlayerId): IO[Option[TournamentSummary]] =
        session.option(selectSummary)(((viewer, viewer), game, id)).map(_.map(summaryOf(viewer)))

    // Every entry a player plays now -- theirs, or a character's they own -- with its seed and stratum as its latest
    // SEED row in the tournament's root pool says, and how many are still in.
    // A Single Match is one match, with no seed or place to stand in: a player's standings leave it out.

    private val selectStandings: Query[(PlayerId, GameScope), TournamentStandingRow] =
        sql"""SELECT t.game_id, t.tournament_id, t.name, g.display_name, t.status, e.entrant_id, ch.name,
                 s.seed, s.stratum, s.eliminated IS NOT NULL,
                 (SELECT count(*) FROM entrant o
                   WHERE o.game_id = t.game_id AND o.tournament_id = t.tournament_id AND o.withdrawn_at IS NULL),
                 e.final_rank
          FROM entrant e
          JOIN tournament t ON t.game_id = e.game_id AND t.tournament_id = e.tournament_id
          JOIN game g ON g.game_id = t.game_id
          LEFT JOIN character_entrant ce
                 ON ce.game_id = e.game_id AND ce.tournament_id = e.tournament_id AND ce.entrant_id = e.entrant_id
          LEFT JOIN character ch ON ch.game_id = ce.game_id AND ch.character_id = ce.character_id
          JOIN entrant_player ep
            ON ep.game_id = e.game_id AND ep.tournament_id = e.tournament_id AND ep.entrant_id = e.entrant_id
          LEFT JOIN LATERAL (
              SELECT sd.seed, sd.stratum, sd.eliminated FROM seed sd
              JOIN pool p ON p.game_id = sd.game_id AND p.tournament_id = sd.tournament_id AND p.pool_id = sd.pool_id
              WHERE sd.game_id = e.game_id AND sd.tournament_id = e.tournament_id AND sd.entrant_id = e.entrant_id
                AND p.kind = 'R'
              ORDER BY sd.round DESC LIMIT 1
          ) s ON true
          WHERE ep.player_id = $playerId AND $isListed AND t.tournament_model_id <> '#$singleMatch'
            AND ${SkunkCodecs.inGameScope("t.game_id")}
          ORDER BY t.status = 'running' DESC, t.create_date DESC, e.entrant_id"""
            .query(
              gameId *: tournamentId *: text *: text *: status *: int8 *: text.opt *: int4.opt *: int4.opt *: bool *:
                  int8 *: int4.opt
            )

    private type TournamentStandingRow =
        (
            GameId,
            TournamentId,
            String,
            String,
            TournamentStatus,
            Long,
            Option[String],
            Option[Int],
            Option[Int],
            Boolean,
            Long,
            Option[Int]
        )

    /** Where a player stands in every tournament they have entered, bar Single Matches and the challenges that are
      * over: those under way first and then the newest.
      */
    def standingsForPlayer(player: PlayerId, games: GameScope): IO[List[TournamentStanding]] =
        session
            .execute(selectStandings)((player, games))
            .map(_.map { case (g, t, name, gameName, st, entrant, character, seed, stratum, out, entrants, rank) =>
                TournamentStanding(
                  gameId = g,
                  tournamentId = t,
                  tournamentName = name,
                  gameName = gameName,
                  status = st,
                  entrantId = EntrantId(entrant),
                  characterName = character,
                  seed = seed,
                  stratum = stratum,
                  isEliminated = out,
                  entrants = entrants.toInt,
                  finalRank = rank
                )
            })

    // ---- the tournaments made from a model, for a sync removing it ----

    private val selectMadeFromForUpdate: Query[TournamentModelId, (GameId, TournamentId)] =
        sql"""SELECT game_id, tournament_id FROM tournament WHERE tournament_model_id = $modelId
          ORDER BY game_id, tournament_id FOR UPDATE"""
            // Decoded as numbers and wrapped: a pair of opaque codecs does not reduce to a pair.
            .query(int4 *: int8)
            .map((g, t) => (GameId(g), TournamentId(t)))

    /** Locks every tournament made from the model, in any game, for the rest of the transaction, and lists them: what
      * removing the model takes first, so that nobody enters one -- entering takes the same lock -- while it is
      * decided.
      */
    def lockMadeFrom(model: TournamentModelId): IO[List[(GameId, TournamentId)]] =
        session.execute(selectMadeFromForUpdate)(model)

    private val selectAnyEntrantMadeFrom: Query[TournamentModelId, Boolean] =
        sql"""SELECT EXISTS (SELECT 1 FROM entrant e JOIN tournament t USING (game_id, tournament_id)
                              WHERE t.tournament_model_id = $modelId)""".query(bool)

    /** Whether any tournament made from the model has an entrant, withdrawn or not. One that has a match has some. */
    def anyEntrantMadeFrom(model: TournamentModelId): IO[Boolean] =
        session.unique(selectAnyEntrantMadeFrom)(model)

    private val selectHasBegunMatch: Query[(GameId, TournamentId), Boolean] =
        sql"""SELECT EXISTS (SELECT 1 FROM match
                              WHERE game_id = $gameId AND tournament_id = $tournamentId AND status IN ('P', 'F'))"""
            .query(bool)

    /** Whether the engine has been asked to create the game of any match of the tournament: one has begun, or is over.
      * One decided by its owner without being played is over too.
      */
    def hasBegunMatch(game: GameId, id: TournamentId): IO[Boolean] = session.unique(selectHasBegunMatch)((game, id))

    private def deleting(table: String): Command[(GameId, TournamentId)] =
        sql"DELETE FROM #$table WHERE game_id = $gameId AND tournament_id = $tournamentId".command

    // A seat's ranking of the roles names the seat but not the tournament, so it is found through its seat.
    private val deletePreferences: Command[(GameId, TournamentId)] =
        sql"""DELETE FROM participant_role_preference r USING participant p
          WHERE p.game_id = $gameId AND p.tournament_id = $tournamentId
            AND r.game_id = p.game_id AND r.participant_id = p.participant_id""".command

    private val clearCurrentRound: Command[(GameId, TournamentId)] =
        sql"""UPDATE tournament SET current_round = NULL
          WHERE game_id = $gameId AND tournament_id = $tournamentId""".command

    // Each table after every one that names it. pool names itself and is emptied in one statement; tournament names
    // round through current_round, cleared first, and stage through the deferred first_stage_id; participant names its
    // player_participant or character_participant through a deferred key.
    private val deletes: List[Command[(GameId, TournamentId)]] =
        List(
          "player_participant",
          "character_participant",
          "participant",
          "match",
          "seed",
          "pool_member",
          "atomic_pool",
          "pool_group",
          "pool",
          "round",
          "entrant_role_preference",
          "character_entrant",
          "player_entrant",
          "entrant",
          "character_invitation",
          "player_invitation",
          "invitation",
          "nesting_stage",
          "atomic_stage",
          "stage",
          "tournament"
        ).map(deleting)

    /** Removes a tournament none of whose matches has begun ([[hasBegunMatch]]), with its matches and their seats and
      * the seats' rankings of the roles, entries and theirs, invitations, stages and pools. Refused by the database, as
      * a foreign key violation, if a match has a turn or a result.
      */
    def delete(game: GameId, id: TournamentId): IO[Unit] =
        session.execute(clearCurrentRound)((game, id)) *> session.execute(deletePreferences)((game, id)) *>
            deletes.traverse_(session.execute(_)((game, id)))
}
