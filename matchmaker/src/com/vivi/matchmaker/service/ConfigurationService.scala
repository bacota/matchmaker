package com.vivi.matchmaker.service

import cats.effect.IO
import com.vivi.matchmaker.ErrorText
import com.vivi.matchmaker.model.{GameId, Player}
import com.vivi.matchmaker.persistence.{Repos, TextCodec}

/** Each player's own configuration of a game, kept for the game's engine.
  *
  * An engine may let a player save how they like to play its game — what that is, and what it looks like, is the
  * engine's own business. Matchmaker keeps one per player and game, as the engine sent it, and never reads it. Both
  * calls are the engine's, authorized on behalf of the game: the game is the one `callerExternalId` names, as for the
  * engine's character calls ([[CharacterService]]), and the player is the one the engine has signed in and names by
  * their external id. No player reads or writes a configuration here.
  */
class ConfigurationService[T](sessionPool: SessionPool)(using TextCodec[T]) {

    /** Stores `configuration` as `playerExternalId`'s configuration of the caller's game, replacing any they had. Any
      * text but one with a NUL character, which Postgres cannot store.
      */
    def store(playerExternalId: String, configuration: String, callerExternalId: String): IO[Unit] =
        sessionPool.use { session =>
            val repos = Repos(session)
            session.transaction.use { _ =>
                for {
                    // Postgres text cannot hold one: refused here rather than failing at the insert.
                    _ <- IO.raiseWhen(configuration.contains('\u0000'))(
                      ValidationError(ErrorText.configuration.hasNul)
                    )
                    // FOR SHARE, as for a character the engine makes: the game and the player the row is
                    // written for are held until it is, without making two stores queue behind each other.
                    gameId <- callersGame(repos.games[T].lockForShareByExternalId(callerExternalId))
                    player <- requirePlayer(repos.players.readByExternalIdForShare(playerExternalId))
                    // An upsert, so there is no read here to decide it: see ConfigurationRepo.upsert.
                    _ <- repos.configurations.store(
                      player = player.playerId,
                      game = gameId,
                      configuration = configuration
                    )
                } yield ()
            }
        }

    /** `playerExternalId`'s configuration of the caller's game, or `None` if they have not stored one. */
    def read(playerExternalId: String, callerExternalId: String): IO[Option[String]] =
        sessionPool.use { session =>
            val repos = Repos(session)
            for {
                gameId <- callersGame(repos.games[T].readIdsByExternalId(callerExternalId))
                player <- requirePlayer(repos.players.readByExternalId(playerExternalId))
                configuration <- repos.configurations.read(player.playerId, gameId)
            } yield configuration
        }

    private def callersGame(found: IO[List[GameId]]): IO[GameId] =
        found.flatMap {
            case List(id) => IO.pure(id)
            case Nil      => IO.raiseError(UnauthorizedError(ErrorText.configuration.onlyItsGame))
            case _        => IO.raiseError(ConflictError(ErrorText.engine.sharedIdentity))
        }

    private def requirePlayer(found: IO[Option[Player]]): IO[Player] =
        found.flatMap {
            case Some(p) => IO.pure(p)
            case None    => IO.raiseError(NotFoundError(ErrorText.player.notFound))
        }
}
