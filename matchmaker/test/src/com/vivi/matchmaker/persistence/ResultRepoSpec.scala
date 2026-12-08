package com.vivi.matchmaker.persistence

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.vivi.matchmaker.PropertySuite
import org.scalacheck.Prop._
import com.vivi.matchmaker.model.{EloRating, MatchId}

class ResultRepoSpec extends PropertySuite {
    property("create then read returns the result just created") {
        forAll(Generators.genMatchId, Generators.genPlayer) { (mid, player) =>
            TestSession.resource
                .use { session =>
                    val gameRepo = new GameRepo[String](session)
                    val matchRepo = new MatchRepo(session)
                    val playerRepo = new PlayerRepo(session)
                    val characterRepo = new CharacterRepo[String](session)
                    val participantRepo = new ParticipantRepo(session)
                    val resultRepo = new ResultRepo(session)

                    for {
                        createdGame <- gameRepo.create(Generators.genGameWithRole.sample.get)
                        owner <- Generators.ownerIn(session, createdGame)
                        matchId = mid
                        _ <- TestMatches.writeMatch(
                          session = session,
                          m = Generators.matchFrom(createdGame.gameId, matchId),
                          owner = owner
                        )
                        createdPlayer <- playerRepo.create(player)
                        createdCharacter <- characterRepo.create(
                          Generators.genCharacter(createdGame.gameId, None).sample.get
                        )
                        createdParticipant <- TestMatches.writeSeat(
                          session = session,
                          p = Generators
                              .genParticipant(
                                gameId = createdGame.gameId,
                                matchId = matchId,
                                playerId = createdPlayer.playerId,
                                characterId = createdCharacter.characterId,
                                gameRoleId = createdGame.roles.head.gameRoleId
                              )
                              .sample
                              .get,
                          eloStart = EloRating.initial
                        )
                        result <- IO.pure(
                          Generators.genResult(createdGame.gameId, createdParticipant.participantId).sample.get
                        )
                        created <- resultRepo.create(result)
                        found <- resultRepo.read(created.gameId, created.participantId)
                    } yield found == Some(created)
                }
                .unsafeRunSync()
        }
    }

    property("a match's ending reads its summary before any result, then each result with its player's name") {
        forAll(Generators.genMatchId, Generators.genPlayer) { (mid, player) =>
            TestSession.resource
                .use { session =>
                    val gameRepo = new GameRepo[String](session)
                    val matchRepo = new MatchRepo(session)
                    val playerRepo = new PlayerRepo(session)
                    val characterRepo = new CharacterRepo[String](session)
                    val resultRepo = new ResultRepo(session)

                    for {
                        createdGame <- gameRepo.create(Generators.genGameWithRole.sample.get)
                        owner <- Generators.ownerIn(session, createdGame)
                        _ <- TestMatches.writeMatch(
                          session = session,
                          m = Generators.matchFrom(createdGame.gameId, mid),
                          owner = owner
                        )
                        _ <- matchRepo.setResultSummary(createdGame.gameId, mid, "<b>over</b>")
                        createdPlayer <- playerRepo.create(player)
                        createdCharacter <- characterRepo.create(
                          Generators.genCharacter(createdGame.gameId, None).sample.get
                        )
                        seat <- TestMatches.writeSeat(
                          session = session,
                          p = Generators
                              .genParticipant(
                                gameId = createdGame.gameId,
                                matchId = mid,
                                playerId = createdPlayer.playerId,
                                characterId = createdCharacter.characterId,
                                gameRoleId = createdGame.roles.head.gameRoleId
                              )
                              .sample
                              .get,
                          eloStart = EloRating.initial
                        )
                        before <- resultRepo.endingForMatch(createdGame.gameId, mid)
                        created <- resultRepo.create(
                          Generators.genResult(createdGame.gameId, seat.participantId).sample.get
                        )
                        after <- resultRepo.endingForMatch(createdGame.gameId, mid)
                    } yield {
                        val outcome = after.outcomes.map(o => (o.participantId, o.name, o.isWinner))
                        (before == ResultRepo.MatchEndingRows(
                          summary = Some("<b>over</b>"),
                          outcomes = Nil
                        )) :| "before" &&
                        (after.summary == Some("<b>over</b>")) :| "summary after" &&
                        (outcome == List(
                          (seat.participantId, Some(createdPlayer.nickname), created.isWinner)
                        )) :| "outcomes"
                    }
                }
                .unsafeRunSync()
        }
    }
}
