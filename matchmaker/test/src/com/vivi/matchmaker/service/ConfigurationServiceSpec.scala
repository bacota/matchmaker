package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import cats.syntax.all._
import cats.effect.unsafe.implicits.global
import org.scalacheck.Prop._
import org.scalacheck.Gen
import com.vivi.matchmaker.{PropertySuite, TestMigration}
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence.{GameRepo, TestSession}

class ConfigurationServiceSpec extends PropertySuite {
    TestMigration.ensure()

    private val configurations = TestServices.services.configurations
    private val registration = TestServices.services.registration

    private def genUniqueString: Gen[String] =
        Gen.choose(24, 40)
            .flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
            .map(s => s"$s-${java.util.UUID.randomUUID()}")

    /** What an engine might keep: any text without a NUL, JSON or not, empty included. */
    private def genConfiguration: Gen[String] =
        Gen.oneOf(Gen.asciiStr.map(_.filterNot(_ == '\u0000')), Gen.alphaNumStr.map(s => s"""{"style":"$s"}"""))

    private def makeGame(gameExternalId: String): IO[Game] =
        TestSession.resource.use { session =>
            new GameRepo[String](session).create(
              Game(
                gameId = GameId.unassigned,
                gameType = GameType.Plain,
                name = "game",
                displayName = "game",
                description = "description",
                url = "url",
                isActive = true,
                roles = Seq.empty,
                parameters = Seq.empty,
                externalId = gameExternalId
              )
            )
        }

    private def register(nickname: String, externalId: String): IO[Unit] =
        registration.register(nickname = nickname, externalId = externalId).void

    property("a stored configuration is read back as it was sent") {
        forAll(genUniqueString, genUniqueString, genUniqueString, genConfiguration) {
            (nickname, playerExternalId, gameExternalId, configuration) =>
                val result = for {
                    _ <- register(nickname, playerExternalId)
                    _ <- makeGame(gameExternalId)
                    _ <- configurations.store(
                      playerExternalId = playerExternalId,
                      configuration = configuration,
                      callerExternalId = gameExternalId
                    )
                    read <- configurations.read(playerExternalId = playerExternalId, callerExternalId = gameExternalId)
                } yield read == Some(configuration)
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a player with nothing stored has no configuration") {
        forAll(genUniqueString, genUniqueString, genUniqueString) { (nickname, playerExternalId, gameExternalId) =>
            val result = for {
                _ <- register(nickname, playerExternalId)
                _ <- makeGame(gameExternalId)
                read <- configurations.read(playerExternalId = playerExternalId, callerExternalId = gameExternalId)
            } yield read.isEmpty
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("storing again replaces the configuration: a player has one per game") {
        forAll(genUniqueString, genUniqueString, genUniqueString, genConfiguration, genConfiguration) {
            (nickname, playerExternalId, gameExternalId, first, second) =>
                val result = for {
                    _ <- register(nickname, playerExternalId)
                    _ <- makeGame(gameExternalId)
                    _ <- configurations.store(
                      playerExternalId = playerExternalId,
                      configuration = first,
                      callerExternalId = gameExternalId
                    )
                    _ <- configurations.store(
                      playerExternalId = playerExternalId,
                      configuration = second,
                      callerExternalId = gameExternalId
                    )
                    read <- configurations.read(playerExternalId = playerExternalId, callerExternalId = gameExternalId)
                } yield read == Some(second)
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("two stores at once both succeed, and one of them is what is kept") {
        forAll(genUniqueString, genUniqueString, genUniqueString, genConfiguration, genConfiguration) {
            (nickname, playerExternalId, gameExternalId, first, second) =>
                def store(configuration: String): IO[Unit] =
                    configurations.store(
                      playerExternalId = playerExternalId,
                      configuration = configuration,
                      callerExternalId = gameExternalId
                    )
                val result = for {
                    _ <- register(nickname, playerExternalId)
                    _ <- makeGame(gameExternalId)
                    _ <- (store(first), store(second)).parTupled
                    read <- configurations.read(playerExternalId = playerExternalId, callerExternalId = gameExternalId)
                } yield read == Some(first) || read == Some(second)
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("each game keeps its own configuration of the same player") {
        forAll(genUniqueString, genUniqueString, genUniqueString, genUniqueString, genConfiguration) {
            (nickname, playerExternalId, gameExternalId, otherExternalId, configuration) =>
                val result = for {
                    _ <- register(nickname, playerExternalId)
                    _ <- makeGame(gameExternalId)
                    _ <- makeGame(otherExternalId)
                    _ <- configurations.store(
                      playerExternalId = playerExternalId,
                      configuration = configuration,
                      callerExternalId = gameExternalId
                    )
                    inOther <- configurations.read(
                      playerExternalId = playerExternalId,
                      callerExternalId = otherExternalId
                    )
                } yield inOther.isEmpty
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a player cannot store or read a configuration: only the game's engine can") {
        forAll(genUniqueString, genUniqueString, genUniqueString) { (nickname, playerExternalId, gameExternalId) =>
            val result = for {
                _ <- register(nickname, playerExternalId)
                _ <- makeGame(gameExternalId)
                stored <- configurations
                    .store(
                      playerExternalId = playerExternalId,
                      configuration = "{}",
                      callerExternalId = playerExternalId
                    )
                    .attempt
                read <- configurations
                    .read(playerExternalId = playerExternalId, callerExternalId = playerExternalId)
                    .attempt
            } yield (stored, read) match {
                case (Left(_: UnauthorizedError), Left(_: UnauthorizedError)) => true
                case _                                                        => false
            }
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a configuration with a NUL character is refused, and the one stored before is kept") {
        forAll(genUniqueString, genUniqueString, genUniqueString, genConfiguration) {
            (nickname, playerExternalId, gameExternalId, configuration) =>
                val result = for {
                    _ <- register(nickname, playerExternalId)
                    _ <- makeGame(gameExternalId)
                    _ <- configurations.store(
                      playerExternalId = playerExternalId,
                      configuration = configuration,
                      callerExternalId = gameExternalId
                    )
                    refused <- configurations
                        .store(
                          playerExternalId = playerExternalId,
                          configuration = "a\u0000b",
                          callerExternalId = gameExternalId
                        )
                        .attempt
                    read <- configurations.read(playerExternalId = playerExternalId, callerExternalId = gameExternalId)
                } yield refused match {
                    case Left(_: ValidationError) => read == Some(configuration)
                    case _                        => false
                }
                result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("a configuration for nobody registered is not found") {
        forAll(genUniqueString, genUniqueString) { (playerExternalId, gameExternalId) =>
            val result = for {
                _ <- makeGame(gameExternalId)
                stored <- configurations
                    .store(playerExternalId = playerExternalId, configuration = "{}", callerExternalId = gameExternalId)
                    .attempt
                read <- configurations
                    .read(playerExternalId = playerExternalId, callerExternalId = gameExternalId)
                    .attempt
            } yield (stored, read) match {
                case (Left(_: NotFoundError), Left(_: NotFoundError)) => true
                case _                                                => false
            }
            result.timeout(10.seconds).unsafeRunSync()
        }
    }

    property("an engine identity two games share cannot say which game's configuration it means") {
        forAll(genUniqueString, genUniqueString, genUniqueString) { (nickname, playerExternalId, gameExternalId) =>
            val result = for {
                _ <- register(nickname, playerExternalId)
                _ <- makeGame(gameExternalId)
                _ <- makeGame(gameExternalId)
                stored <- configurations
                    .store(playerExternalId = playerExternalId, configuration = "{}", callerExternalId = gameExternalId)
                    .attempt
            } yield stored match {
                case Left(_: ConflictError) => true
                case _                      => false
            }
            result.timeout(10.seconds).unsafeRunSync()
        }
    }
}
