package com.vivi.engine

import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.matchmaker.engine.{
    EngineJson,
    CreateGameRequest => MmCreateGameRequest,
    CreateGameResponse => MmCreateGameResponse,
    ForfeitRequest => MmForfeitRequest,
    GameStatusResponse => MmGameStatusResponse
}
import com.vivi.matchmaker.api.Json
import com.vivi.matchmaker.model.ParticipantId

/** The one place the engines' wire format and matchmaker's are compared directly.
  *
  * `Protocol` restates matchmaker's wire types rather than importing them, so that a rename on one side cannot be
  * hidden by the compiler. That only helps if something checks the two still agree, and this is it: every message is
  * written by one side and read by the other.
  *
  * The messages here are built by hand. What each engine actually sends — a status answer from a real match, results
  * with its own scores — is checked by that engine's own `ProtocolSpec`.
  *
  * A failure here means the wire format has changed. Fixing it means changing `Protocol` to match — and, if a real
  * engine is already deployed, versioning the change rather than making it.
  */
class ProtocolSpec extends FunSuite {

    import Protocol.given
    import EngineJson.given

    private val create = Protocol.CreateGameRequest(
      matchId = "m-1",
      gameName = "boxing",
      isPublic = true,
      parameters = Map("rounds" -> "3"),
      settings = """{"variant":"standard"}""",
      timeLimitSeconds = Some(600L),
      players = List(
        Protocol.EnginePlayer(
          cognitoId = "sub-alice",
          participantId = 11L,
          role = Some("Red"),
          characterId = Some(101L),
          characterState = Some("""{"strength":5}"""),
          nickname = Some("alice"),
          bid = Some(39)
        ),
        // A seat with no character, as in a game that has none, and no nickname, as from a matchmaker that predates them.
        Protocol.EnginePlayer(
          cognitoId = "sub-bob",
          participantId = 22L,
          role = None,
          characterId = None,
          characterState = None
        )
      ),
      moveCallbackUrl = Some("http://matchmaker.test/games/1/matches/m-1/moves"),
      resultsCallbackUrl = Some("http://matchmaker.test/games/1/matches/m-1/results")
    )

    test("matchmaker's create request, characters and all, reads as the engine's") {
        val fromMatchmaker = MmCreateGameRequest(
          matchId = create.matchId,
          gameName = create.gameName,
          isPublic = create.isPublic,
          parameters = create.parameters,
          settings = create.settings,
          timeLimitSeconds = create.timeLimitSeconds,
          players = create.players.map(p =>
              com.vivi.matchmaker.engine
                  .EnginePlayer(
                    cognitoId = p.cognitoId,
                    participantId = p.participantId,
                    role = p.role,
                    characterId = p.characterId,
                    characterState = p.characterState,
                    nickname = p.nickname,
                    bid = p.bid
                  )
          ),
          moveCallbackUrl = create.moveCallbackUrl,
          resultsCallbackUrl = create.resultsCallbackUrl
        )

        assertEquals(read[Protocol.CreateGameRequest](write(fromMatchmaker)), create)
    }

    test("a create request that disallows ties says so to the engine, and one that says nothing allows them") {
        val fromMatchmaker = MmCreateGameRequest(
          matchId = create.matchId,
          gameName = create.gameName,
          isPublic = create.isPublic,
          parameters = create.parameters,
          settings = create.settings,
          timeLimitSeconds = create.timeLimitSeconds,
          players = Nil,
          moveCallbackUrl = None,
          resultsCallbackUrl = None,
          canTie = Some(false)
        )
        val asEngine = read[Protocol.CreateGameRequest](write(fromMatchmaker))
        assert(!Protocol.canTie(asEngine))
        // Absent rather than true: a match that allows ties is sent nothing new.
        assert(!write(fromMatchmaker.copy(canTie = None)).contains("canTie"))
        assert(Protocol.canTie(read[Protocol.CreateGameRequest](write(fromMatchmaker.copy(canTie = None)))))
    }

    test("the engine's create response reads as matchmaker's") {
        val response =
            Protocol.CreateGameResponse(
              statusUrl = "http://engine/status",
              playUrl = "http://engine/play",
              publicUrl = Some("http://engine/board"),
              cancelUrl = Some("http://engine/cancel"),
              forfeitUrl = Some("http://engine/forfeit")
            )
        val asMatchmaker = read[MmCreateGameResponse](write(response))

        assertEquals(asMatchmaker.statusUrl, response.statusUrl)
        assertEquals(asMatchmaker.playUrl, response.playUrl)
        assertEquals(asMatchmaker.publicUrl, response.publicUrl)
        assertEquals(asMatchmaker.cancelUrl, response.cancelUrl)
        assertEquals(asMatchmaker.forfeitUrl, response.forfeitUrl)
        // An engine that predates the forfeit url gives none, and matchmaker reads that as nothing to tell.
        assertEquals(read[MmCreateGameResponse](write(response.copy(forfeitUrl = None))).forfeitUrl, None)
    }

    test("matchmaker's forfeit reads as the engine's") {
        val asEngine = read[Protocol.ForfeitRequest](write(MmForfeitRequest(lost = List(11L, 12L))))
        assertEquals(asEngine.lost, List(11L, 12L))
    }

    test("a move callback naming nobody as next reads as matchmaker's MoveNotification") {
        val at = java.time.Instant.parse("2026-01-01T00:00:00Z")
        val notification =
            Protocol.MoveNotification(participantId = 11L, next = Nil, takenAt = at, startedAt = at.minusSeconds(90))
        val asMatchmaker =
            read[Json.MoveNotification](write(notification))(using Json.given_ReadWriter_MoveNotification)

        assertEquals(asMatchmaker.participantId, ParticipantId(11L))
        // The match's own start, which is the only way matchmaker can charge a simultaneous turn:
        // inferring it from the move before would bill this player for the other one's thinking.
        assertEquals(asMatchmaker.startedAt, notification.startedAt)
        // An empty `next` is how the seat still to throw stays pending: matchmaker clears the mover
        // and leaves every participant it was told nothing about alone.
        assertEquals(asMatchmaker.next, Nil)
        assertEquals(asMatchmaker.takenAt, notification.takenAt)
    }

    test("a move callback's message reads as matchmaker's, and one without a message as saying nothing") {
        val at = java.time.Instant.parse("2026-01-01T00:00:00Z")
        val said = Protocol.MoveNotification(
          participantId = 11L,
          takenAt = at,
          startedAt = at.minusSeconds(60),
          message = Some("good game")
        )
        val read1 = read[Json.MoveNotification](write(said))(using Json.given_ReadWriter_MoveNotification)
        assertEquals(read1.message, Some("good game"))

        val silent = said.copy(message = None)
        // Absent from the wire, as from every engine that predates it.
        assert(!write(silent).contains("message"), write(silent))
        val read2 = read[Json.MoveNotification](write(silent))(using Json.given_ReadWriter_MoveNotification)
        assertEquals(read2.message, None)
    }

    // What lets an engine that sends a message call a matchmaker that predates it: the field it does not know is
    // ignored rather than refusing the move.
    test("matchmaker reads a move callback with a field it does not know") {
        val body =
            """{"participantId":11,"takenAt":"2026-01-01T00:00:00Z","startedAt":"2026-01-01T00:00:00Z","later":"x"}"""
        val asMatchmaker = read[Json.MoveNotification](body)(using Json.given_ReadWriter_MoveNotification)
        assertEquals(asMatchmaker.participantId, ParticipantId(11L))
    }

    test("the engines cap a move's message where matchmaker caps it") {
        assertEquals(MoveMessage.maxLength, com.vivi.matchmaker.model.EntryMessage.maxLength)
    }

    test("an engine cleans a move's message as matchmaker cleans one, and cuts it to the most allowed") {
        Seq(None, Some("   "), Some("  hi\r\nthere\n\n\n\nfriend \u0007"), Some("x" * 600)).foreach { raw =>
            assertEquals(
              MoveMessage.clean(raw),
              com.vivi.matchmaker.model.EntryMessage.clean(raw).map(com.vivi.matchmaker.model.EntryMessage.cut),
              raw.toString
            )
        }
    }

    test("a move callback naming the next seat reads as matchmaker's MoveNotification") {
        val at = java.time.Instant.parse("2026-01-01T00:00:00Z")
        val notification = Protocol.MoveNotification(
          participantId = 11L,
          next = List(22L),
          takenAt = at,
          startedAt = at.minusSeconds(60)
        )
        val asMatchmaker =
            read[Json.MoveNotification](write(notification))(using Json.given_ReadWriter_MoveNotification)

        assertEquals(asMatchmaker.participantId, ParticipantId(11L))
        assertEquals(asMatchmaker.next, List(ParticipantId(22L)))
        assertEquals(asMatchmaker.takenAt, notification.takenAt)
        // What the move cost the player who made it, which matchmaker would otherwise have to infer.
        assertEquals(asMatchmaker.startedAt, notification.startedAt)
    }

    test("a move callback naming the mover among the next reads as matchmaker's MoveNotification") {
        val at = java.time.Instant.parse("2026-01-01T00:00:00Z")
        val notification = Protocol.MoveNotification(
          participantId = 11L,
          next = List(11L, 22L),
          takenAt = at,
          startedAt = at.minusSeconds(90)
        )
        val asMatchmaker =
            read[Json.MoveNotification](write(notification))(using Json.given_ReadWriter_MoveNotification)

        assertEquals(asMatchmaker.participantId, ParticipantId(11L))
        // The mover among them: matchmaker clears the mover first and then makes `next` pending, so
        // naming it is how its clock restarts for the next round.
        assertEquals(asMatchmaker.next, List(ParticipantId(11L), ParticipantId(22L)))
        assertEquals(asMatchmaker.startedAt, notification.startedAt)
    }

    test("a numbered move callback reads as matchmaker's MoveNotification, state and all") {
        val at = java.time.Instant.parse("2026-01-01T00:00:00Z")
        val notification =
            Protocol.MoveNotification(
              participantId = 11L,
              next = Nil,
              takenAt = at,
              startedAt = at.minusSeconds(90),
              state = Some(Protocol.MoveState(3L, List(Protocol.PendingSeat(22L, at))))
            )
        val asMatchmaker =
            read[Json.MoveNotification](write(notification))(using Json.given_ReadWriter_MoveNotification)

        assertEquals(asMatchmaker.state.map(_.sequence), Some(3L))
        assertEquals(
          asMatchmaker.state.map(_.pending.map(p => (p.participantId, p.since))),
          Some(List((ParticipantId(22L), at)))
        )
    }

    test("a status answer's move number reads as matchmaker's") {
        val status = Protocol.GameStatusResponse(isCompleted = false, participants = Nil, sequence = Some(4L))
        assertEquals(read[MmGameStatusResponse](write(status)).sequence, Some(4L))
    }

    test("a status answer's results read as matchmaker's") {
        val status = Protocol.GameStatusResponse(
          isCompleted = true,
          participants = Nil,
          results = Some(
            Protocol.MatchResults(
              results = List(
                Protocol.ResultEntry(
                  participantId = 7L,
                  rank = 1,
                  scores = Map("outcome" -> ujson.Str("win")),
                  isWinner = true
                )
              ),
              summary = Some("<strong>a</strong> won")
            )
          )
        )
        val answered = read[MmGameStatusResponse](write(status)).results
        assertEquals(answered.map(_.results.map(r => (r.participantId, r.rank, r.isWinner))), Some(List((7L, 1, true))))
        assertEquals(answered.flatMap(_.summary), Some("<strong>a</strong> won"))
    }

    test("results carrying the match's turns read as matchmaker's MatchResults, turns and all") {
        val at = java.time.Instant.parse("2026-01-01T00:00:00Z")
        val results = Protocol.MatchResults(
          results = Nil,
          turns = Some(
            List(
              Protocol.EngineTurn(participantId = 11L, takenAt = at.plusSeconds(10), startedAt = Some(at)),
              Protocol.EngineTurn(participantId = 22L, takenAt = at.plusSeconds(20), startedAt = None)
            )
          )
        )
        val asMatchmaker = read[Json.MatchResults](write(results))(using Json.given_ReadWriter_MatchResults)
        assertEquals(
          asMatchmaker.turns.map(_.map(t => (t.participantId, t.takenAt, t.startedAt))),
          Some(List((ParticipantId(11L), at.plusSeconds(10), Some(at)), (ParticipantId(22L), at.plusSeconds(20), None)))
        )
    }

    test("results carrying a summary read as matchmaker's MatchResults, summary and all") {
        val results = Protocol.MatchResults(results = Nil, summary = Some("<strong>alice</strong> won"))
        val asMatchmaker = read[Json.MatchResults](write(results))(using Json.given_ReadWriter_MatchResults)
        assertEquals(asMatchmaker.summary, Some("<strong>alice</strong> won"))
    }

    test("matchmaker's create request for a live match reads as the engine's, clock and all") {
        val fromMatchmaker = MmCreateGameRequest(
          matchId = "m-2",
          gameName = "tic-tac-toe",
          isPublic = false,
          parameters = Map.empty,
          settings = "{}",
          timeLimitSeconds = Some(30L),
          players = Nil,
          moveCallbackUrl = None,
          resultsCallbackUrl = None,
          live = Some(com.vivi.matchmaker.engine.LiveTerms(300L, "TOTAL"))
        )
        assertEquals(
          read[Protocol.CreateGameRequest](write(fromMatchmaker)).live,
          Some(Protocol.LiveTerms(300L, "TOTAL"))
        )
    }

    test("results ending a live match by forfeit read as matchmaker's, forfeit and all") {
        val results = Protocol.MatchResults(
          results = List(
            Protocol.ResultEntry(
              participantId = 11L,
              rank = 2,
              scores = Map("outcome" -> ujson.Str("loss")),
              isWinner = false,
              isForfeit = true
            ),
            Protocol.ResultEntry(
              participantId = 22L,
              rank = 1,
              scores = Map("outcome" -> ujson.Str("win")),
              isWinner = true,
              isForfeit = true
            )
          )
        )
        val asMatchmaker = read[Json.MatchResults](write(results))(using Json.given_ReadWriter_MatchResults)
        assertEquals(
          asMatchmaker.results.map(r => (r.participantId, r.isWinner, r.isForfeit)),
          List(
            (ParticipantId(11L), false, true),
            (ParticipantId(22L), true, true)
          )
        )
    }

    test("a character's state as an engine saves it reads as matchmaker's character-state request") {
        val request = Protocol.UpdateStateRequest("""{"strength":4,"speed":6}""")
        val asMatchmaker =
            read[Json.UpdateStateRequest](write(request))(using Json.given_ReadWriter_UpdateStateRequest)

        // Carried as a string and not read: matchmaker hands back exactly this in a later create request.
        assertEquals(asMatchmaker.state, request.state)
    }

    test("a character an engine registers reads as matchmaker's registration request, and its answer back") {
        val request = Protocol.RegisterCharacterRequest(
          name = "Iron Mike",
          description = "a slugger",
          ownerExternalId = "sub-1",
          state = """{"strength":9}"""
        )
        val asMatchmaker =
            read[Json.RegisterCharacterRequest](write(request))(using Json.given_ReadWriter_RegisterCharacterRequest)
        assertEquals(
          (asMatchmaker.name, asMatchmaker.description, asMatchmaker.ownerExternalId, asMatchmaker.state),
          (request.name, request.description, request.ownerExternalId, request.state)
        )

        // Matchmaker answers with the whole character; the engine reads the id from it and nothing else.
        val answer =
            """{"characterId":42,"gameId":3,"name":"Iron Mike","description":"a slugger","state":"{}","playerId":7}"""
        assertEquals(read[Protocol.RegisteredCharacter](answer).characterId, 42L)
    }

    test("an engine's edits read as matchmaker's, and matchmaker's characters read as the engine's") {
        val edit = Protocol.EditCharacterRequest(name = "Kid Dynamite", description = "fast", ownerExternalId = "sub-1")
        val editRead = read[Json.EditCharacterRequest](write(edit))(using Json.given_ReadWriter_EditCharacterRequest)
        assertEquals((editRead.name, editRead.description, editRead.ownerExternalId), ("Kid Dynamite", "fast", "sub-1"))

        val transfer = Protocol.TransferCharacterRequest("bob", "sub-1")
        val transferRead =
            read[Json.TransferCharacterRequest](write(transfer))(using Json.given_ReadWriter_TransferCharacterRequest)
        assertEquals((transferRead.toNickname, transferRead.ownerExternalId), ("bob", "sub-1"))

        // What GET /characters answers with is matchmaker's own Character JSON, written by its codecs.
        val character = com.vivi.matchmaker.model.Character[String](
          characterId = com.vivi.matchmaker.model.CharacterId(5L),
          gameId = com.vivi.matchmaker.model.GameId(3),
          name = "Iron Mike",
          description = "a slugger",
          state = """{"strength":9}""",
          playerId = Some(com.vivi.matchmaker.model.PlayerId(7L))
        )
        val written = "[" + write(character)(using Json.given_ReadWriter_Character) + "]"
        assertEquals(
          read[List[Protocol.OwnedCharacter]](written),
          List(
            Protocol.OwnedCharacter(
              characterId = 5L,
              name = "Iron Mike",
              description = "a slugger",
              state = """{"strength":9}"""
            )
          )
        )
    }

    test("an engine's stored configuration reads as matchmaker's, and matchmaker's answer as the engine's") {
        val request = Protocol.StoreConfigurationRequest(playerExternalId = "sub-1", configuration = """{"a":1}""")
        val asMatchmaker = read[Json.StoreConfigurationRequest](write(request))(using
          Json.given_ReadWriter_StoreConfigurationRequest
        )
        assertEquals(
          (asMatchmaker.playerExternalId, asMatchmaker.configuration),
          (request.playerExternalId, request.configuration)
        )

        Seq(Some("""{"a":1}"""), None).foreach { configuration =>
            val written =
                write(Json.StoredConfiguration(configuration))(using Json.given_ReadWriter_StoredConfiguration)
            assertEquals(read[Protocol.StoredConfiguration](written).configuration, configuration)
        }
    }

    test("an engine's archive upload request reads as matchmaker's, and matchmaker's answers read as the engine's") {
        val request =
            Protocol.ArchiveUploadRequest(
              size = 120L,
              sha256 = "47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU=",
              formatVersion = Some("stored-match-1")
            )
        val requestRead =
            read[Json.ArchiveUploadRequest](write(request))(using Json.given_ReadWriter_ArchiveUploadRequest)
        assertEquals(
          (requestRead.size, requestRead.sha256, requestRead.formatVersion),
          (request.size, request.sha256, request.formatVersion)
        )

        val at = java.time.Instant.parse("2026-10-03T12:00:00Z")
        val upload = Json.ArchiveUploadAnswer(upload =
            Some(
              Json.ArchiveUpload(
                url = "https://s3/b/k",
                method = "PUT",
                headers = Map("x-amz-checksum-sha256" -> request.sha256),
                expiresAt = at
              )
            )
        )
        assertEquals(
          read[Protocol.ArchiveUploadAnswer](write(upload)(using Json.given_ReadWriter_ArchiveUploadAnswer)),
          Protocol.ArchiveUploadAnswer(upload =
              Some(
                Protocol.ArchiveUpload(
                  url = "https://s3/b/k",
                  method = "PUT",
                  headers = Map("x-amz-checksum-sha256" -> request.sha256),
                  expiresAt = at
                )
              )
          )
        )
        val already = Json.ArchiveUploadAnswer(archivedAt = Some(at))
        assertEquals(
          read[Protocol.ArchiveUploadAnswer](write(already)(using Json.given_ReadWriter_ArchiveUploadAnswer)),
          Protocol.ArchiveUploadAnswer(archivedAt = Some(at))
        )
        val expiring = Json.ArchiveUploadAnswer(archivedAt = Some(at), expiresAt = Some(at.plusSeconds(60)))
        assertEquals(
          read[Protocol.ArchiveUploadAnswer](write(expiring)(using Json.given_ReadWriter_ArchiveUploadAnswer)),
          Protocol.ArchiveUploadAnswer(archivedAt = Some(at), expiresAt = Some(at.plusSeconds(60)))
        )
    }

    test("matchmaker's archive confirmation and download read as the engine's") {
        val at = java.time.Instant.parse("2026-10-03T12:00:00Z")
        assertEquals(
          read[Protocol.ArchiveConfirmation](
            write(Json.ArchiveConfirmation(at))(using Json.given_ReadWriter_ArchiveConfirmation)
          ),
          Protocol.ArchiveConfirmation(at)
        )
        assertEquals(
          read[Protocol.ArchiveConfirmation](
            write(Json.ArchiveConfirmation(at, Some(at.plusSeconds(60))))(using
              Json.given_ReadWriter_ArchiveConfirmation
            )
          ),
          Protocol.ArchiveConfirmation(at, Some(at.plusSeconds(60)))
        )
        assertEquals(
          read[Protocol.ArchiveDownload](
            write(Json.ArchiveDownload("https://s3/b/k", at))(using Json.given_ReadWriter_ArchiveDownload)
          ),
          Protocol.ArchiveDownload("https://s3/b/k", at)
        )
    }

    test("a sign-in code's redeem request and its answer read the same on both sides") {
        assertEquals(
          read[Json.HandOffRedeem](write(Protocol.HandOffRedeem("c0de")))(using Json.given_ReadWriter_HandOffRedeem),
          Json.HandOffRedeem("c0de")
        )
        for (refresh <- List(Some("r-1"), None))
            assertEquals(
              read[Protocol.HandedOff](write(Json.HandedOff("id-1", refresh))(using Json.given_ReadWriter_HandedOff)),
              Protocol.HandedOff("id-1", refresh)
            )
    }
}
