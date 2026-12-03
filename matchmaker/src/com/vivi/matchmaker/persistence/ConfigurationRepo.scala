package com.vivi.matchmaker.persistence

import cats.effect.IO
import skunk._
import skunk.implicits._
import skunk.codec.all._
import natchez.Trace.Implicits.noop
import com.vivi.matchmaker.model.{GameId, PlayerId}

/** Each player's configuration of a game, one per player and game, kept as its engine sent it. Who may read and write
  * one is [[com.vivi.matchmaker.service.ConfigurationService]]'s business.
  */
class ConfigurationRepo(session: Session[IO]) {
    private val playerId = SkunkIdCodecs.playerId
    private val gameId = SkunkIdCodecs.gameId

    /* One statement, so that two stores at once for the same player and game cannot both find no row
     * and both insert: the second waits on the first's row and overwrites it. */
    private val upsert: Command[(PlayerId, GameId, String)] =
        sql"""INSERT INTO player_game_configuration (player_id, game_id, configuration)
          VALUES ($playerId, $gameId, $text)
          ON CONFLICT (player_id, game_id)
          DO UPDATE SET configuration = EXCLUDED.configuration, update_date = now()""".command

    private val select: Query[(PlayerId, GameId), String] =
        sql"""SELECT configuration FROM player_game_configuration
          WHERE player_id = $playerId AND game_id = $gameId""".query(text)

    /** Stores the player's configuration of the game, replacing any it had. */
    def store(player: PlayerId, game: GameId, configuration: String): IO[Unit] =
        session.execute(upsert)((player, game, configuration)).void

    /** The player's configuration of the game, or `None` if none has been stored. */
    def read(player: PlayerId, game: GameId): IO[Option[String]] = session.option(select)((player, game))
}
