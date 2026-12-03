package com.vivi.matchmaker.persistence

import cats.effect.IO
import cats.syntax.all._
import skunk._
import skunk.data.Arr
import skunk.implicits._
import skunk.codec.all._
import natchez.Trace.Implicits.noop
import com.vivi.matchmaker.model._

/** Game, its roles, its parameters, and its parameter values are always read, written, and updated together, so this
  * repo persists the whole aggregate in one call.
  */
class GameRepo[T](session: Session[IO])(using codec: TextCodec[T]) {
    private val gameId = SkunkIdCodecs.gameId
    private val gameRoleId = SkunkIdCodecs.gameRoleId
    private val gameParameterId = SkunkIdCodecs.gameParameterId
    private val gameType = SkunkCodecs.gameType
    private val timeoutAction = SkunkCodecs.timeoutAction
    private val roleType = SkunkCodecs.roleType
    private val moveType = SkunkCodecs.moveType
    private val roleBids = SkunkCodecs.roleBids
    private val value: Codec[T] = SkunkCodecs.plainText[T]

    private val insertGameRow: Query[
      (
          GameType,
          String,
          String,
          String,
          String,
          Option[String],
          Boolean,
          String,
          TimeoutAction,
          Option[Int],
          Option[Int],
          MoveType,
          Option[Int],
          Boolean,
          Boolean,
          Option[RoleBids]
      ),
      GameId
    ] =
        sql"""INSERT INTO game (game_type, name, display_name, description, url, character_url, is_active, external_id,
                                timeout_action, min_players, max_players, move_type, max_turns, is_trusted,
                                can_anyone_make_rated, bid_wins, bid_display_name, min_bid, max_bid)
          VALUES ($gameType, $text, $text, $text, $text, ${text.opt}, $bool, $text, $timeoutAction, ${int4.opt},
                  ${int4.opt}, $moveType, ${int4.opt}, $bool, $bool, $roleBids)
          RETURNING game_id""".query(gameId)

    private val updateGameRow: Command[
      (
          GameType,
          String,
          String,
          String,
          String,
          Option[String],
          Boolean,
          String,
          TimeoutAction,
          Option[Int],
          Option[Int],
          MoveType,
          Option[Int],
          Boolean,
          Boolean,
          Option[RoleBids],
          GameId
      )
    ] =
        sql"""UPDATE game SET game_type = $gameType, name = $text, display_name = $text, description = $text, url = $text,
          character_url = ${text.opt}, is_active = $bool,
          external_id = $text, timeout_action = $timeoutAction, min_players = ${int4.opt}, max_players = ${int4.opt},
          move_type = $moveType, max_turns = ${int4.opt}, is_trusted = $bool,
          can_anyone_make_rated = $bool, (bid_wins, bid_display_name, min_bid, max_bid) = ($roleBids)
          WHERE game_id = $gameId""".command

    private val selectGameRow: Query[
      GameId,
      (
          GameType,
          String,
          String,
          String,
          String,
          Option[String],
          Boolean,
          String,
          TimeoutAction,
          Boolean,
          Option[Int],
          Option[Int],
          MoveType,
          Option[Int],
          Boolean,
          Boolean,
          Option[RoleBids]
      )
    ] =
        // Whether a key is stored, never the key: no read of a game carries it.
        sql"""SELECT game_type, name, display_name, description, url, character_url, is_active, external_id, timeout_action,
                 EXISTS (SELECT 1 FROM game_api_key k WHERE k.game_id = game.game_id), min_players, max_players,
                 move_type, max_turns, is_trusted, can_anyone_make_rated, bid_wins, bid_display_name, min_bid, max_bid
          FROM game
          WHERE game_id = $gameId"""
            .query(
              gameType *: text *: text *: text *: text *: text.opt *: bool *: text *: timeoutAction *: bool *:
                  int4.opt *: int4.opt *: moveType *: int4.opt *: bool *: bool *: roleBids
            )

    /* Confirms a game exists and holds it that way for the rest of the transaction.
     *
     * FOR SHARE rather than FOR UPDATE: the caller is about to insert a row that references this
     * game, not modify the game. FOR SHARE blocks a concurrent delete or update of it, while still
     * letting other transactions take the same lock — so two players creating characters in the
     * same game do not queue behind each other. */
    private val lockGameRow: Query[GameId, GameId] =
        sql"SELECT game_id FROM game WHERE game_id = $gameId FOR SHARE".query(gameId)

    /* The games an engine's identity names, read plainly, and held as `lockGameRow` holds one. */
    private val selectGamesByExternalId: Query[String, GameId] =
        sql"SELECT game_id FROM game WHERE external_id = $text ORDER BY game_id".query(gameId)

    private val selectDisplayNamesByExternalId: Query[String, String] =
        sql"SELECT display_name FROM game WHERE external_id = $text ORDER BY game_id".query(text)

    private val lockGamesByExternalId: Query[String, GameId] =
        sql"SELECT game_id FROM game WHERE external_id = $text ORDER BY game_id FOR SHARE".query(gameId)

    /* An advisory lock on an engine identity, since no row lock can hold a game that is not there yet. The identity is
     * hashed into the second key, so two identities may now and then share a lock, which only makes one wait. The
     * function returns void, which skunk cannot decode; as text it is the empty string. */
    private val lockIdentityQuery: Query[String, String] =
        sql"SELECT pg_advisory_xact_lock(${int4}, hashtext($text))::text"
            .query(text)
            .contramap(id => (GameRepo.IdentityLockSpace, id))

    /* And the exclusive form, for the caller that is about to rewrite the game itself. A game is
     * its row plus its roles, parameters and values, and an edit reads all of that to decide what
     * to write -- so two admins saving the same game at once must queue here rather than both
     * diffing against the state before either of them wrote. */
    private val lockGameRowForUpdate: Query[GameId, GameId] =
        sql"SELECT game_id FROM game WHERE game_id = $gameId FOR UPDATE".query(gameId)

    private val insertRoleStmt: Query[(GameId, String, RoleType, String, Option[Int]), GameRoleId] =
        sql"""INSERT INTO game_role (game_id, name, type, display_name, preference_level)
          VALUES ($gameId, $text, $roleType, $text, ${int4.opt})
          RETURNING game_role_id""".query(gameRoleId)

    private val selectRoles: Query[GameId, (GameRoleId, String, RoleType, String, Option[Int])] =
        sql"""SELECT game_role_id, name, type, display_name, preference_level FROM game_role
          WHERE game_id = $gameId AND NOT is_retired
          ORDER BY game_role_id"""
            .query(gameRoleId *: text *: roleType *: text *: int4.opt)

    private val updateRoleStmt: Command[(String, RoleType, String, Option[Int], GameId, GameRoleId)] =
        sql"""UPDATE game_role SET name = $text, type = $roleType, display_name = $text, preference_level = ${int4.opt}
          WHERE game_id = $gameId AND game_role_id = $gameRoleId""".command

    private val retireRolesStmt: Command[GameId] =
        sql"""UPDATE game_role SET is_retired = true, update_date = now()
          WHERE game_id = $gameId AND NOT is_retired""".command

    private val insertParameterStmt: Query[(GameId, String, String), GameParameterId] =
        sql"""INSERT INTO game_parameter (game_id, name, display_name) VALUES ($gameId, $text, $text)
          RETURNING game_parameter_id""".query(gameParameterId)

    private val setDefaultValueStmt: Command[(T, GameId, GameParameterId)] =
        sql"UPDATE game_parameter SET default_value = $value WHERE game_id = $gameId AND game_parameter_id = $gameParameterId".command

    private val clearDefaultValues: Command[GameId] =
        sql"UPDATE game_parameter SET default_value = NULL WHERE game_id = $gameId".command

    private val insertParameterValueStmt: Command[(GameId, GameParameterId, T, String, Option[String])] =
        sql"""INSERT INTO game_parameter_value (game_id, game_parameter_id, value, display_name, comment)
          VALUES ($gameId, $gameParameterId, $value, $text, ${text.opt})""".command

    private val deleteParameterValues: Command[GameId] =
        sql"DELETE FROM game_parameter_value WHERE game_id = $gameId".command

    private val deleteParameters: Command[GameId] =
        sql"DELETE FROM game_parameter WHERE game_id = $gameId".command

    private val selectParameters: Query[GameId, (GameParameterId, String, Option[T], String)] =
        sql"""SELECT game_parameter_id, name, default_value, display_name
          FROM game_parameter WHERE game_id = $gameId"""
            .query(gameParameterId *: text *: value.opt *: text)

    private val selectParameterValues: Query[(GameId, GameParameterId), (T, String, Option[String])] =
        sql"""SELECT value, display_name, comment FROM game_parameter_value
          WHERE game_id = $gameId AND game_parameter_id = $gameParameterId"""
            .query(value *: text *: text.opt)

    def create(game: Game): IO[Game] =
        for {
            gameId <- session.unique(insertGameRow)(
              (
                game.gameType,
                game.name,
                game.displayName,
                game.description,
                game.url,
                game.characterUrl,
                game.isActive,
                game.externalId,
                game.timeoutAction,
                game.minPlayers,
                game.maxPlayers,
                game.moveType,
                game.maxTurns,
                game.isTrusted,
                game.canAnyoneMakeRated,
                game.roleBids
              )
            )
            roles <- game.roles.toList.traverse(insertRole(gameId, _))
            parameters <- game.parameters.toList.traverse(p =>
                insertParameter(gameId, p.asInstanceOf[GameParameter[T]])
            )
        } yield game.copy(gameId = gameId, roles = roles, parameters = parameters)

    /** Whether the game exists, locking it against modification until the transaction ends. A full `read` would fetch
      * roles and parameters that a caller checking existence never looks at.
      */
    def lockForShare(id: GameId): IO[Option[GameId]] = session.option(lockGameRow)(id)

    /** The ids of every game whose `external_id` is this, each locked as [[lockForShare]] locks one.
      *
      * For a call made on behalf of a game rather than a player, where the caller's identity is the game's
      * `external_id` and the game is not otherwise named — an engine reporting a character it made. A list, because
      * nothing in the schema makes the column unique; one game is what a caller should find.
      */
    def lockForShareByExternalId(externalId: String): IO[List[GameId]] =
        session.execute(lockGamesByExternalId)(externalId)

    /** Holds the engine identity `externalId` until the transaction ends, so that a look for a game with it and the
      * insert of one cannot be split by another transaction's insert: what every new game takes, in
      * [[com.vivi.matchmaker.service.GameService]], before it is written.
      */
    def lockIdentity(externalId: String): IO[Unit] = session.unique(lockIdentityQuery)(externalId).void

    /** As [[lockForShareByExternalId]], for a read that writes nothing and so needs no lock. */
    def readIdsByExternalId(externalId: String): IO[List[GameId]] =
        session.execute(selectGamesByExternalId)(externalId)

    /** The display names of the games an engine's identity names, read plainly: for what a player is told. */
    def readDisplayNamesByExternalId(externalId: String): IO[List[String]] =
        session.execute(selectDisplayNamesByExternalId)(externalId)

    /** As [[lockForShare]], but exclusively: for a caller that is about to modify the game, and whose decision about
      * what to write comes from reading it. Nothing else may read it for modification until the transaction ends.
      */
    def lockForUpdate(id: GameId): IO[Option[GameId]] = session.option(lockGameRowForUpdate)(id)

    def read(id: GameId): IO[Option[Game]] =
        session.option(selectGameRow)(id).flatMap {
            case None => IO.pure(None)
            case Some(
                  (
                    gameType,
                    name,
                    displayName,
                    description,
                    url,
                    characterUrl,
                    active,
                    externalId,
                    timeoutAction,
                    hasKey,
                    minPlayers,
                    maxPlayers,
                    moveType,
                    maxTurns,
                    trusted,
                    anyoneRates,
                    bids
                  )
                ) =>
                for {
                    roles <- readRoles(id)
                    parameters <- readParameters(id)
                } yield Some(
                  Game(
                    gameId = id,
                    gameType = gameType,
                    name = name,
                    displayName = displayName,
                    description = description,
                    url = url,
                    isActive = active,
                    roles = roles,
                    parameters = parameters,
                    externalId = externalId,
                    timeoutAction = timeoutAction,
                    characterUrl = characterUrl,
                    hasApiKey = hasKey,
                    minPlayers = minPlayers,
                    maxPlayers = maxPlayers,
                    moveType = moveType,
                    maxTurns = maxTurns,
                    isTrusted = trusted,
                    canAnyoneMakeRated = anyoneRates,
                    roleBids = bids
                  )
                )
        }

    def update(game: Game): IO[Unit] =
        for {
            _ <- session.execute(updateGameRow)(
              (
                game.gameType,
                game.name,
                game.displayName,
                game.description,
                game.url,
                game.characterUrl,
                game.isActive,
                game.externalId,
                game.timeoutAction,
                game.minPlayers,
                game.maxPlayers,
                game.moveType,
                game.maxTurns,
                game.isTrusted,
                game.canAnyoneMakeRated,
                game.roleBids,
                game.gameId
              )
            )
            _ <- upsertRoles(game.gameId, game.roles)
            // A game saved without roles seats nobody in one, so whatever roles it had are retired: kept for the
            // matches that named them, and no longer read as the game's. `GameService` decides whether that may happen.
            _ <- IO.whenA(game.roles.isEmpty)(session.execute(retireRolesStmt)(game.gameId).void)
            _ <- replaceParameters(game.gameId, game.parameters)
        } yield ()

    private def insertRole(gameId: GameId, role: GameRole): IO[GameRole] =
        session
            .unique(insertRoleStmt)((gameId, role.name, role.roleType, role.displayName, role.preferenceLevel))
            .map(id => role.copy(gameRoleId = id, gameId = gameId))

    private def readRoles(gameId: GameId): IO[Seq[GameRole]] =
        session
            .execute(selectRoles)(gameId)
            .map(_.map { case (id, name, roleType, displayName, preferenceLevel) =>
                GameRole(
                  gameRoleId = id,
                  gameId = gameId,
                  name = name,
                  roleType = roleType,
                  displayName = displayName,
                  preferenceLevel = preferenceLevel
                )
            })

    /** Writes a game's roles without ever deleting one.
      *
      * A role that carries a real id already exists and is updated in place; one carrying [[GameRoleId.unassigned]] is
      * new and is inserted. Nothing is removed, and that is the point: `participant` and a tournament's invitations
      * point at `game_role`, so a deleted role is either a foreign-key violation or, worse, a match whose players have
      * no seats. Refusing the deletion is `GameService`'s job — this simply has no way to do one.
      */
    private def upsertRoles(gameId: GameId, roles: Seq[GameRole]): IO[Unit] =
        roles.toList.traverse_ { role =>
            if (role.gameRoleId == GameRoleId.unassigned) insertRole(gameId, role).void
            else
                session
                    .execute(updateRoleStmt)(
                      (role.name, role.roleType, role.displayName, role.preferenceLevel, gameId, role.gameRoleId)
                    )
                    .void
        }

    // game_parameter.default_value has a composite FK to game_parameter_value(game_id,
    // game_parameter_id, value), so the parameter row must be inserted before its values
    // exist, and default_value can only be set once a matching value row is present.
    private def insertParameter(gameId: GameId, parameter: GameParameter[T]): IO[GameParameter[T]] =
        for {
            parameterId <- session.unique(insertParameterStmt)((gameId, parameter.name, parameter.displayName))
            values <- parameter.values.toList.traverse(v =>
                insertParameterValue(gameId = gameId, parameterId = parameterId, value = v)
            )
            _ <- parameter.defaultValue match {
                case Some(v) => session.execute(setDefaultValueStmt)((v, gameId, parameterId)).void
                case None    => IO.unit
            }
        } yield parameter.copy(gameId = gameId, gameParameterId = parameterId, values = values)

    private def insertParameterValue(
        gameId: GameId,
        parameterId: GameParameterId,
        value: GameParameterValue[T]
    ): IO[GameParameterValue[T]] =
        session
            .execute(insertParameterValueStmt)((gameId, parameterId, value.value, value.displayName, value.comment))
            .as(value.copy(gameId = gameId, gameParameterId = parameterId))

    private def readParameters(gameId: GameId): IO[Seq[GameParameter[T]]] =
        session
            .execute(selectParameters)(gameId)
            .flatMap(_.traverse { case (parameterId, name, defaultValue, displayName) =>
                readParameterValues(gameId, parameterId)
                    .map(values =>
                        GameParameter(
                          gameId = gameId,
                          gameParameterId = parameterId,
                          name = name,
                          defaultValue = defaultValue,
                          values = values,
                          displayName = displayName
                        )
                    )
            })

    private def readParameterValues(gameId: GameId, parameterId: GameParameterId): IO[Seq[GameParameterValue[T]]] =
        session
            .execute(selectParameterValues)((gameId, parameterId))
            .map(
              _.map((v, displayName, comment) =>
                  GameParameterValue(
                    gameId = gameId,
                    gameParameterId = parameterId,
                    value = v,
                    displayName = displayName,
                    comment = comment
                  )
              )
            )

    /** One row of the listing join: a game, optionally one of its roles, and optionally one of its parameters together
      * with one of that parameter's values.
      *
      * The role and parameter columns are nullable because the joins are outer — a game with no roles still has to
      * appear — and the ids are decoded as raw ints because a twiddle ending in an opaque id does not reduce to a tuple
      * (an opaque type cannot be shown to be disjoint from Tuple outside the scope that defines it).
      */
    private case class GameListRow(
        gameId: GameId,
        gameType: GameType,
        name: String,
        displayName: String,
        description: String,
        url: String,
        characterUrl: Option[String],
        isActive: Boolean,
        externalId: String,
        timeoutAction: TimeoutAction,
        hasApiKey: Boolean,
        minPlayers: Option[Int],
        maxPlayers: Option[Int],
        moveType: MoveType,
        maxTurns: Option[Int],
        isTrusted: Boolean,
        canAnyoneMakeRated: Boolean,
        roleBids: Option[RoleBids],
        roleId: Option[Int],
        roleName: Option[String],
        roleType: Option[RoleType],
        roleDisplayName: Option[String],
        rolePreferenceLevel: Option[Int],
        parameterId: Option[Int],
        parameterName: Option[String],
        parameterDefault: Option[T],
        parameterDisplayName: Option[String],
        parameterValue: Option[T],
        parameterValueDisplayName: Option[String],
        parameterValueComment: Option[String]
    )

    // Roles and parameter values are independent one-to-many branches off game, so joining both in
    // one statement yields their cross product: a game with 2 roles and 3 parameter values comes
    // back as 6 rows. That is what `list` de-duplicates below. It is the right trade while these
    // collections stay small — which the schema encourages, since both describe a game's rules
    // rather than its activity — but it is the reason to revisit this if they ever grow.
    private val selectGameAggregate =
        sql"""SELECT g.game_id, g.game_type, g.name, g.display_name, g.description, g.url, g.character_url, g.is_active, g.external_id,
                 g.timeout_action, EXISTS (SELECT 1 FROM game_api_key k WHERE k.game_id = g.game_id), g.min_players,
                 g.max_players,
                 g.move_type, g.max_turns, g.is_trusted, g.can_anyone_make_rated, g.bid_wins, g.bid_display_name, g.min_bid, g.max_bid,
                 r.game_role_id, r.name, r.type, r.display_name, r.preference_level,
                 p.game_parameter_id, p.name, p.default_value, p.display_name,
                 v.value, v.display_name, v.comment
          FROM game g
          LEFT JOIN game_role r ON r.game_id = g.game_id AND NOT r.is_retired
          LEFT JOIN game_parameter p ON p.game_id = g.game_id
          LEFT JOIN game_parameter_value v
                 ON v.game_id = p.game_id AND v.game_parameter_id = p.game_parameter_id
          WHERE (NOT $bool OR g.is_active) AND ${SkunkCodecs.inGameScope("g.game_id")}
          ORDER BY g.game_id"""
            .query(
              gameId *: gameType *: text *: text *: text *: text *: text.opt *: bool *: text *: timeoutAction *: bool *:
                  int4.opt *: int4.opt *: moveType *: int4.opt *: bool *: bool *: roleBids *: int4.opt *: text.opt *: roleType.opt *: text.opt *: int4.opt *:
                  int4.opt *: text.opt *: value.opt *: text.opt *: value.opt *: text.opt *: text.opt
            )

    private val selectIdsNamed: Query[Arr[String], GameId] =
        sql"SELECT game_id FROM game WHERE name = ANY(${_text})".query(gameId)

    /** The ids of the games with these names (`Game.name`), active or not; a name that matches no game is skipped. For
      * a game site, which lists its games by name. See design/game-sites-plan.md.
      */
    def idsNamed(names: List[String]): IO[List[GameId]] =
        session.execute(selectIdsNamed)(Arr.fromFoldable(names))

    /** The games with their roles and parameters, of those `games` allows, sorted by the name players see, in a single
      * query regardless of how many games there are.
      *
      * The sort is applied here rather than in the query for two reasons. The database would be sorting the join's
      * cross product, where this sorts one entry per game, after the rows have been collapsed. And `ORDER BY name`
      * would use the server's collation, which need not match between a local Postgres and Aurora, whereas this
      * ordering is the same wherever it runs. The query still orders by game_id, which only has to be stable, not
      * meaningful.
      *
      * @param activeOnly
      *   restrict to games flagged active
      * @param games
      *   the games a game site shows, or every game
      */
    def list(activeOnly: Boolean, games: GameScope): IO[List[Game]] =
        session.execute(selectGameAggregate)((activeOnly, games)).map { rows =>
            // By its mirror rather than `GameListRow.apply.tupled`: the row has more than 22 columns, which is past the
            // last arity a function value has `tupled` for.
            val listRows = rows.map(summon[scala.deriving.Mirror.ProductOf[GameListRow]].fromTuple(_))

            listRows
                .groupBy(_.gameId)
                .toList
                .map { case (id, gameRows) =>
                    val head = gameRows.head

                    val roles = gameRows
                        .flatMap { row =>
                            for {
                                roleId <- row.roleId
                                name <- row.roleName
                                roleType <- row.roleType
                                displayName <- row.roleDisplayName
                            } yield GameRole(
                              gameRoleId = GameRoleId(roleId),
                              gameId = id,
                              name = name,
                              roleType = roleType,
                              displayName = displayName,
                              preferenceLevel = row.rolePreferenceLevel
                            )
                        }
                        .distinctBy(_.gameRoleId)
                        .sortBy(_.gameRoleId.value)

                    val parameters = gameRows
                        .flatMap(row =>
                            row.parameterId.zip(row.parameterName).map { case (pid, name) => (pid, name, row) }
                        )
                        .groupBy(_._1)
                        .toList
                        .map { case (parameterId, parameterRows) =>
                            val (_, name, first) = parameterRows.head
                            GameParameter(
                              gameId = id,
                              gameParameterId = GameParameterId(parameterId),
                              name = name,
                              defaultValue = first.parameterDefault,
                              values = parameterRows
                                  .flatMap(row => row._3.parameterValue.map(v => (v, row._3)))
                                  .distinctBy(_._1)
                                  .map((v, valueRow) =>
                                      GameParameterValue(
                                        gameId = id,
                                        gameParameterId = GameParameterId(parameterId),
                                        value = v,
                                        // NOT NULL in the table; only the outer join makes it optional here.
                                        displayName = valueRow.parameterValueDisplayName.getOrElse(codec.encode(v)),
                                        comment = valueRow.parameterValueComment
                                      )
                                  ),
                              // NOT NULL in the table; only the outer join makes it optional here.
                              displayName = first.parameterDisplayName.getOrElse(name)
                            )
                        }
                        .sortBy(_.gameParameterId.value)

                    Game(
                      gameId = id,
                      gameType = head.gameType,
                      name = head.name,
                      displayName = head.displayName,
                      description = head.description,
                      url = head.url,
                      isActive = head.isActive,
                      roles = roles,
                      parameters = parameters,
                      externalId = head.externalId,
                      timeoutAction = head.timeoutAction,
                      characterUrl = head.characterUrl,
                      hasApiKey = head.hasApiKey,
                      minPlayers = head.minPlayers,
                      maxPlayers = head.maxPlayers,
                      moveType = head.moveType,
                      maxTurns = head.maxTurns,
                      isTrusted = head.isTrusted,
                      canAnyoneMakeRated = head.canAnyoneMakeRated,
                      roleBids = head.roleBids
                    )
                }
                // game_id breaks ties, so games sharing a name still come back in a stable order.
                .sortBy(game => (game.displayName, game.gameId.value))
        }

    /** Writes a game's parameters by replacing them wholesale, which — unlike [[upsertRoles]] — may delete. Nothing
      * outside `game_parameter_value` points at a parameter, so a parameter that is gone is simply gone, and an admin
      * removing one is a thing they are allowed to do.
      */
    private def replaceParameters(gameId: GameId, parameters: Seq[GameParameter[?]]): IO[Unit] =
        for {
            _ <- session.execute(clearDefaultValues)(gameId)
            _ <- session.execute(deleteParameterValues)(gameId)
            _ <- session.execute(deleteParameters)(gameId)
            _ <- parameters.toList.traverse(p => insertParameter(gameId, p.asInstanceOf[GameParameter[T]]))
        } yield ()
}

object GameRepo {

    /** The first key of [[GameRepo.lockIdentity]]'s advisory locks: anything, so long as nothing else takes locks under
      * it.
      */
    val IdentityLockSpace: Int = 0x47494454 // "GIDT"
}
