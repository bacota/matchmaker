package com.vivi.engine

import upickle.default.{read, write}
import Protocol.given

/** The calls an engine makes *back* to matchmaker: steps 2 and 3 of `interaction-design.txt`, and, for a game whose
  * seats are characters, telling matchmaker about a character a player has made here and keeping what the game knows
  * about one as the character's state.
  *
  * An interface because the tests must be able to see what the engine would have sent without a matchmaker to send it
  * to — [[RecordingMatchmaker]] is what every test drives.
  */
trait Matchmaker {
    def recordMove(url: String, notification: Protocol.MoveNotification): Unit
    def recordResults(url: String, results: Protocol.MatchResults): Unit

    /** `PUT {matchmakerUrl}/characters/{characterId}/state`. Unlike the two above this one is not best-effort, and an
      * engine that calls it should let it throw: state that matchmaker never heard about has to be made again at the
      * character's next match, and the player making it is there to be told.
      */
    def saveCharacterState(matchmakerUrl: String, characterId: Long, state: String): Unit

    /** `POST {matchmakerUrl}/characters`: a character a player has made in this engine, answered with the id matchmaker
      * gives it. Not best-effort either — a character matchmaker never heard of cannot be challenged with, so the
      * player making it has to be told it did not take.
      */
    def registerCharacter(matchmakerUrl: String, request: Protocol.RegisterCharacterRequest): Long

    /** `GET {matchmakerUrl}/characters?owner=`: the player's characters in this engine's game, which the engine shows
      * them since it keeps none itself.
      */
    def listCharacters(matchmakerUrl: String, ownerExternalId: String): List[Protocol.OwnedCharacter]

    /** `PUT {matchmakerUrl}/characters/{characterId}`: a player changing one of their characters' name and description
      * here. A character that is not theirs is refused by matchmaker, which owns that fact, as a 404
      * [[MatchmakerRefusal]].
      */
    def editCharacter(matchmakerUrl: String, characterId: Long, request: Protocol.EditCharacterRequest): Unit

    /** `PUT {matchmakerUrl}/characters/{characterId}/owner`: a player giving one of their characters to another. A
      * nickname nobody has is a 400 [[MatchmakerRefusal]], whose reason says so.
      */
    def transferCharacter(matchmakerUrl: String, characterId: Long, request: Protocol.TransferCharacterRequest): Unit

    /** `PUT {matchmakerUrl}/configurations`: keeps `configuration` as the player's configuration of this engine's game,
      * replacing any they had. Not best-effort: a player who saved a configuration has to be told it did not take. A
      * player matchmaker has never heard of is a 404 [[MatchmakerRefusal]], and a configuration with a NUL character a
      * 400 one.
      */
    def storeConfiguration(matchmakerUrl: String, playerExternalId: String, configuration: String): Unit

    /** `GET {matchmakerUrl}/configurations?player=`: the player's configuration of this engine's game, or `None` if
      * they have not stored one.
      */
    def readConfiguration(matchmakerUrl: String, playerExternalId: String): Option[String]

    /** `POST {matchmakerUrl}/matches/{matchId}/archive`: where to upload a finished match's archive, or that matchmaker
      * already has it. Refused (409) for a match matchmaker does not yet know is over; 503 when it keeps no archives.
      */
    def requestArchiveUpload(
        matchmakerUrl: String,
        matchId: String,
        request: Protocol.ArchiveUploadRequest
    ): Protocol.ArchiveUploadAnswer

    /** `POST {matchmakerUrl}/matches/{matchId}/archive/confirm`: the upload is done. Answered once matchmaker has seen
      * the archive arrive; from then on the live copy may go.
      */
    def confirmArchive(matchmakerUrl: String, matchId: String): Protocol.ArchiveConfirmation

    /** `POST {matchmakerUrl}/matches/{matchId}/archive/read`: where to read a match's archive from. */
    def readArchive(matchmakerUrl: String, matchId: String): ArchiveLocation

    /** `POST {matchmakerUrl}/matches/{matchId}/archive/expired`: a url [[readArchive]] gave found nothing. Matchmaker
      * checks for itself before believing it, and refuses it for a permanent archive, whose absence is a fault.
      */
    def reportArchiveExpired(matchmakerUrl: String, matchId: String): Unit

    /** `POST {matchmakerUrl}/handoffs/redeem`: the tokens a one-time sign-in code was made with, or `None` when
      * matchmaker does not redeem it for this engine — spent, expired, another game's, or made up, which matchmaker
      * answers alike with a 404. Redeeming spends the code whatever the answer.
      */
    def redeemHandOff(matchmakerUrl: String, code: String): Option[Protocol.HandedOff]
}

/** Where a match's archive is, as matchmaker answers. */
enum ArchiveLocation {

    /** Readable at `url`, for a few minutes. */
    case At(download: Protocol.ArchiveDownload)

    /** A friendly match's archive, kept for 30 days and since expired: there is nothing left to show. */
    case Expired

    /** Matchmaker has no archive of this match — it is not finished, not archived yet, or not this engine's. */
    case NotArchived
}

/** Posts the callbacks over HTTP, to the urls matchmaker itself supplied when it created the game.
  *
  * Authentication differs by deployment, and both are supported because both are real:
  *
  *   - Deployed, matchmaker's callback routes take the API key this engine and matchmaker share. Matchmaker holds one
  *     key per engine, so the key is also what says *which* engine is calling: it is filed under the game's
  *     `external_id`, and that is the identity the callback is attributed to.
  *   - Locally, matchmaker runs with `AUTH_MODE=header` and takes the caller from `X-External-Id`, so the engine sends
  *     the game's external id there instead.
  *
  * Both may be set: a keyed request that also carries the header is what a local engine pointed at a deployed
  * matchmaker would send, and matchmaker ignores whichever its mode does not use.
  */
class HttpMatchmaker(http: SignedHttp, apiKey: Option[String], externalId: Option[String]) extends Matchmaker {

    private def headers =
        Map("content-type" -> "application/json") ++
            apiKey.map("x-api-key" -> _) ++
            externalId.map("x-external-id" -> _)

    def recordMove(url: String, notification: Protocol.MoveNotification): Unit =
        http.post(url = url, body = write(notification), service = "execute-api", headers = headers)

    def recordResults(url: String, results: Protocol.MatchResults): Unit =
        http.post(url = url, body = write(results), service = "execute-api", headers = headers)

    def saveCharacterState(matchmakerUrl: String, characterId: Long, state: String): Unit =
        http.send(
          method = "PUT",
          url = s"${matchmakerUrl.stripSuffix("/")}/characters/$characterId/state",
          body = Some(write(Protocol.UpdateStateRequest(state))),
          service = "execute-api",
          headers = headers
        )

    def registerCharacter(matchmakerUrl: String, request: Protocol.RegisterCharacterRequest): Long =
        read[Protocol.RegisteredCharacter](
          call(method = "POST", url = s"${matchmakerUrl.stripSuffix("/")}/characters", body = Some(write(request)))
        ).characterId

    def listCharacters(matchmakerUrl: String, ownerExternalId: String): List[Protocol.OwnedCharacter] = {
        val owner = java.net.URLEncoder.encode(ownerExternalId, java.nio.charset.StandardCharsets.UTF_8)
        read[List[Protocol.OwnedCharacter]](
          call(method = "GET", url = s"${matchmakerUrl.stripSuffix("/")}/characters?owner=$owner", body = None)
        )
    }

    def editCharacter(matchmakerUrl: String, characterId: Long, request: Protocol.EditCharacterRequest): Unit =
        call(
          method = "PUT",
          url = s"${matchmakerUrl.stripSuffix("/")}/characters/$characterId",
          body = Some(write(request))
        )

    def transferCharacter(matchmakerUrl: String, characterId: Long, request: Protocol.TransferCharacterRequest): Unit =
        call(
          method = "PUT",
          url = s"${matchmakerUrl.stripSuffix("/")}/characters/$characterId/owner",
          body = Some(write(request))
        )

    def storeConfiguration(matchmakerUrl: String, playerExternalId: String, configuration: String): Unit =
        call(
          method = "PUT",
          url = s"${matchmakerUrl.stripSuffix("/")}/configurations",
          body = Some(
            write(
              Protocol.StoreConfigurationRequest(playerExternalId = playerExternalId, configuration = configuration)
            )
          )
        )

    def readConfiguration(matchmakerUrl: String, playerExternalId: String): Option[String] = {
        val player = java.net.URLEncoder.encode(playerExternalId, java.nio.charset.StandardCharsets.UTF_8)
        read[Protocol.StoredConfiguration](
          call(method = "GET", url = s"${matchmakerUrl.stripSuffix("/")}/configurations?player=$player", body = None)
        ).configuration
    }

    private def archiveUrl(matchmakerUrl: String, matchId: String, action: String = ""): String = {
        val id = java.net.URLEncoder.encode(matchId, java.nio.charset.StandardCharsets.UTF_8)
        s"${matchmakerUrl.stripSuffix("/")}/matches/$id/archive$action"
    }

    def requestArchiveUpload(
        matchmakerUrl: String,
        matchId: String,
        request: Protocol.ArchiveUploadRequest
    ): Protocol.ArchiveUploadAnswer =
        read[Protocol.ArchiveUploadAnswer](
          call(
            method = "POST",
            url = archiveUrl(matchmakerUrl = matchmakerUrl, matchId = matchId),
            body = Some(write(request))
          )
        )

    def confirmArchive(matchmakerUrl: String, matchId: String): Protocol.ArchiveConfirmation =
        read[Protocol.ArchiveConfirmation](
          call(
            method = "POST",
            url = archiveUrl(matchmakerUrl = matchmakerUrl, matchId = matchId, action = "/confirm"),
            body = Some("{}")
          )
        )

    def readArchive(matchmakerUrl: String, matchId: String): ArchiveLocation = {
        val url = archiveUrl(matchmakerUrl = matchmakerUrl, matchId = matchId, action = "/read")
        http.exchange(method = "POST", url = url, body = Some("{}"), service = "execute-api", headers = headers) match {
            case (status, answer) if status >= 200 && status < 300 =>
                ArchiveLocation.At(read[Protocol.ArchiveDownload](answer))
            case (410, _) => ArchiveLocation.Expired
            case (404, _) => ArchiveLocation.NotArchived
            case (status, answer) if status >= 400 && status < 500 =>
                throw MatchmakerRefusal(status, MatchmakerRefusal.reason(answer))
            case (status, answer) => throw AwsError(s"POST $url returned $status: $answer")
        }
    }

    def reportArchiveExpired(matchmakerUrl: String, matchId: String): Unit =
        call(
          method = "POST",
          url = archiveUrl(matchmakerUrl = matchmakerUrl, matchId = matchId, action = "/expired"),
          body = Some("{}")
        )

    def redeemHandOff(matchmakerUrl: String, code: String): Option[Protocol.HandedOff] = {
        val url = s"${matchmakerUrl.stripSuffix("/")}/handoffs/redeem"
        http.exchange(
          method = "POST",
          url = url,
          body = Some(write(Protocol.HandOffRedeem(code))),
          service = "execute-api",
          headers = headers
        ) match {
            case (status, answer) if status >= 200 && status < 300 => Some(read[Protocol.HandedOff](answer))
            case (404, _)                                          => None
            case (status, answer) if status >= 400 && status < 500 =>
                throw MatchmakerRefusal(status, MatchmakerRefusal.reason(answer))
            // Not the answer: it could carry nothing but matchmaker's error, and never the code.
            case (status, _) => throw AwsError(s"POST $url returned $status")
        }
    }

    /* A call whose answer the engine reads. Matchmaker's own refusal is raised with its reason, so
     * that the engine can tell the player what it was; anything else is matchmaker failing, and the
     * AwsError says so. */
    private def call(method: String, url: String, body: Option[String]): String =
        http.exchange(method = method, url = url, body = body, service = "execute-api", headers = headers) match {
            case (status, answer) if status >= 200 && status < 300 => answer
            case (status, answer) if status >= 400 && status < 500 =>
                throw MatchmakerRefusal(status, MatchmakerRefusal.reason(answer))
            case (status, answer) => throw AwsError(s"$method $url returned $status: $answer")
        }
}

/** Matchmaker answering a call with a 4xx: it heard the request and turned it down. `reason` is the `error` it gave. */
case class MatchmakerRefusal(status: Int, reason: String)
    extends RuntimeException(s"matchmaker refused the call ($status): $reason")

object MatchmakerRefusal {

    /** The `error` of matchmaker's `{"error": "..."}`, or the body as it came if it is not that. */
    def reason(body: String): String =
        try ujson.read(body).obj.get("error").map(_.str).getOrElse(body)
        catch { case scala.util.control.NonFatal(_) => body }
}

/** Keeps the callbacks instead of sending them.
  *
  * Used by the tests, and by the local server when it is started with no matchmaker to call, so that the engine can be
  * played through on its own — the board still works, and the callbacks it would have made are printed.
  */
class RecordingMatchmaker(log: String => Unit = _ => ()) extends Matchmaker {

    private val movesBuffer = scala.collection.mutable.ListBuffer[(String, Protocol.MoveNotification)]()
    private val resultsBuffer = scala.collection.mutable.ListBuffer[(String, Protocol.MatchResults)]()
    private val statesBuffer = scala.collection.mutable.ListBuffer[(Long, String)]()
    private val registrationsBuffer = scala.collection.mutable.ListBuffer[(Long, Protocol.RegisterCharacterRequest)]()

    /** The id the next registered character is given. Counted up, as matchmaker's identity column would. */
    private var nextCharacterId = 1L

    /** While set, [[registerCharacter]] fails as an unreachable matchmaker would, and records nothing. */
    @volatile var isFailingRegistrations: Boolean = false

    /** While set, [[saveCharacterState]] fails as an unreachable matchmaker would, and records nothing. */
    @volatile var isFailingStateSaves: Boolean = false

    /** While set, [[recordMove]] and [[recordResults]] fail as an unreachable matchmaker would, after recording the
      * attempt — so a test can see that a call was made and that its failure went no further.
      */
    @volatile var isFailingCallbacks: Boolean = false

    def recordMove(url: String, notification: Protocol.MoveNotification): Unit = synchronized {
        movesBuffer += (url -> notification)
        log(s"POST $url ${write(notification)}")
        if (isFailingCallbacks) throw AwsError(s"POST $url failed: unreachable")
    }

    def recordResults(url: String, results: Protocol.MatchResults): Unit = synchronized {
        resultsBuffer += (url -> results)
        log(s"POST $url ${write(results)}")
        if (isFailingCallbacks) throw AwsError(s"POST $url failed: unreachable")
    }

    def saveCharacterState(matchmakerUrl: String, characterId: Long, state: String): Unit = synchronized {
        if (isFailingStateSaves) throw AwsError(s"PUT $matchmakerUrl/characters/$characterId/state failed: unreachable")
        statesBuffer += (characterId -> state)
        log(s"PUT $matchmakerUrl/characters/$characterId/state $state")
    }

    /* What `registerCharacter` was given, as it stands now: edits and transfers apply to it, and the listing reads
     * it, as matchmaker would. */
    private val heldBuffer = scala.collection.mutable.LinkedHashMap[Long, Protocol.RegisterCharacterRequest]()

    def registerCharacter(matchmakerUrl: String, request: Protocol.RegisterCharacterRequest): Long =
        synchronized {
            if (isFailingRegistrations) throw AwsError(s"POST $matchmakerUrl/characters failed: unreachable")
            val id = nextCharacterId
            nextCharacterId += 1
            registrationsBuffer += (id -> request)
            heldBuffer(id) = request
            log(s"POST $matchmakerUrl/characters ${write(request)} -> character $id")
            id
        }

    def listCharacters(matchmakerUrl: String, ownerExternalId: String): List[Protocol.OwnedCharacter] =
        synchronized {
            log(s"GET $matchmakerUrl/characters?owner=$ownerExternalId")
            heldBuffer.toList
                .collect {
                    case (id, c) if c.ownerExternalId == ownerExternalId =>
                        Protocol.OwnedCharacter(
                          characterId = id,
                          name = c.name,
                          description = c.description,
                          state = c.state
                        )
                }
                .sortBy(_.name)
        }

    /** Who each nickname is, for [[transferCharacter]] — matchmaker knows its players, and this has to be told. */
    @volatile var players: Map[String, String] = Map.empty

    def editCharacter(matchmakerUrl: String, characterId: Long, request: Protocol.EditCharacterRequest): Unit =
        synchronized {
            log(s"PUT $matchmakerUrl/characters/$characterId ${write(request)}")
            val c = owned(characterId, request.ownerExternalId)
            heldBuffer(characterId) = c.copy(name = request.name, description = request.description)
        }

    def transferCharacter(matchmakerUrl: String, characterId: Long, request: Protocol.TransferCharacterRequest): Unit =
        synchronized {
            log(s"PUT $matchmakerUrl/characters/$characterId/owner ${write(request)}")
            val c = owned(characterId, request.ownerExternalId)
            val to = players.getOrElse(
              request.toNickname,
              throw MatchmakerRefusal(400, s"no player is called '${request.toNickname}'")
            )
            heldBuffer(characterId) = c.copy(ownerExternalId = to)
        }

    private val configurationsBuffer = scala.collection.mutable.Map[String, String]()

    def storeConfiguration(matchmakerUrl: String, playerExternalId: String, configuration: String): Unit =
        synchronized {
            log(s"PUT $matchmakerUrl/configurations $playerExternalId $configuration")
            configurationsBuffer(playerExternalId) = configuration
        }

    def readConfiguration(matchmakerUrl: String, playerExternalId: String): Option[String] =
        synchronized {
            log(s"GET $matchmakerUrl/configurations?player=$playerExternalId")
            configurationsBuffer.get(playerExternalId)
        }

    /* As matchmaker answers: a character that is not the owner's is one that does not exist. */
    private def owned(characterId: Long, ownerExternalId: String): Protocol.RegisterCharacterRequest =
        heldBuffer
            .get(characterId)
            .filter(_.ownerExternalId == ownerExternalId)
            .getOrElse(throw MatchmakerRefusal(404, s"no character with id $characterId"))

    /** Archives, kept as matchmaker would keep track of them: what was asked for, and what is confirmed. The bytes
      * themselves are in [[archiveStore]], which stands in for S3 — an engine moves them, not matchmaker.
      */
    val archiveStore: InMemoryArchiveTransfer = InMemoryArchiveTransfer()

    private val archiveRequests = scala.collection.mutable.Map[String, Protocol.ArchiveUploadRequest]()
    private val archivedAt = scala.collection.mutable.Map[String, java.time.Instant]()

    /** Matches whose archive the friendly bucket has expired, as a test says. */
    @volatile var expiredArchives: Set[String] = Set.empty

    /** Matches a test says are friendly: their archives are answered as expiring 30 days after they were archived, as
      * matchmaker's friendly bucket expires them. Every other match's is kept for good.
      */
    @volatile var friendlyMatches: Set[String] = Set.empty

    private def expiryOf(matchId: String, at: java.time.Instant): Option[java.time.Instant] =
        Option.when(friendlyMatches(matchId))(at.plus(java.time.Duration.ofDays(30)))

    /** While set, archiving is refused as a matchmaker with no buckets refuses it: 503. */
    @volatile var isArchivingUnavailable: Boolean = false

    /** While set, an upload request is refused as one for a match matchmaker does not know is over: 409. */
    @volatile var isRefusingArchiving: Boolean = false

    def requestArchiveUpload(
        matchmakerUrl: String,
        matchId: String,
        request: Protocol.ArchiveUploadRequest
    ): Protocol.ArchiveUploadAnswer = synchronized {
        log(s"POST $matchmakerUrl/matches/$matchId/archive ${write(request)}")
        if (isArchivingUnavailable) throw AwsError("archiving is not configured on this matchmaker (503)")
        if (isRefusingArchiving) throw MatchmakerRefusal(409, s"match $matchId is not over")
        archivedAt.get(matchId) match {
            case Some(at) => Protocol.ArchiveUploadAnswer(archivedAt = Some(at), expiresAt = expiryOf(matchId, at))
            case None =>
                archiveRequests(matchId) = request
                Protocol.ArchiveUploadAnswer(upload =
                    Some(
                      Protocol.ArchiveUpload(
                        url = archiveStore.urlOf(matchId),
                        method = "PUT",
                        headers = Map("content-type" -> "application/json", "x-amz-checksum-sha256" -> request.sha256),
                        expiresAt = java.time.Instant.now().plusSeconds(300)
                      )
                    )
                )
        }
    }

    def confirmArchive(matchmakerUrl: String, matchId: String): Protocol.ArchiveConfirmation = synchronized {
        log(s"POST $matchmakerUrl/matches/$matchId/archive/confirm")
        archivedAt.get(matchId) match {
            case Some(at) => Protocol.ArchiveConfirmation(at, expiryOf(matchId, at))
            case None =>
                val asked = archiveRequests.getOrElse(
                  matchId,
                  throw MatchmakerRefusal(409, s"no upload was asked for for match $matchId")
                )
                archiveStore.bytesAt(archiveStore.urlOf(matchId)) match {
                    case Some(bytes) if ArchiveTransfer.sha256(bytes) == asked.sha256 =>
                        val at = java.time.Instant.now()
                        archivedAt(matchId) = at
                        Protocol.ArchiveConfirmation(at, expiryOf(matchId, at))
                    case _ => throw MatchmakerRefusal(409, s"no archive has arrived for match $matchId")
                }
        }
    }

    def readArchive(matchmakerUrl: String, matchId: String): ArchiveLocation = synchronized {
        log(s"POST $matchmakerUrl/matches/$matchId/archive/read")
        if (expiredArchives(matchId)) ArchiveLocation.Expired
        else if (archivedAt.contains(matchId))
            ArchiveLocation.At(
              Protocol.ArchiveDownload(archiveStore.urlOf(matchId), java.time.Instant.now().plusSeconds(300))
            )
        else ArchiveLocation.NotArchived
    }

    /** Matches the engine has reported as missing from the archive. */
    @volatile var reportedExpired: List[String] = Nil

    def reportArchiveExpired(matchmakerUrl: String, matchId: String): Unit = synchronized {
        log(s"POST $matchmakerUrl/matches/$matchId/archive/expired")
        reportedExpired = reportedExpired :+ matchId
        expiredArchives = expiredArchives + matchId
    }

    /** Sign-in codes [[redeemHandOff]] redeems, each once, as a test or a local server puts them here. */
    val handOffs: scala.collection.concurrent.Map[String, Protocol.HandedOff] =
        scala.collection.concurrent.TrieMap.empty

    /** While set, [[redeemHandOff]] fails as an unreachable matchmaker would. */
    @volatile var isFailingHandOffs: Boolean = false

    def redeemHandOff(matchmakerUrl: String, code: String): Option[Protocol.HandedOff] = {
        // Never the code: it is a credential until it is spent.
        log(s"POST $matchmakerUrl/handoffs/redeem")
        if (isFailingHandOffs) throw AwsError(s"POST $matchmakerUrl/handoffs/redeem failed: unreachable")
        handOffs.remove(code)
    }

    /** Whether matchmaker has confirmed this match's archive. */
    def isArchived(matchId: String): Boolean = synchronized(archivedAt.contains(matchId))

    def moves: List[(String, Protocol.MoveNotification)] = synchronized(movesBuffer.toList)
    def results: List[(String, Protocol.MatchResults)] = synchronized(resultsBuffer.toList)

    /** Each character's state as saved, by character id, oldest first. */
    def characterStates: List[(Long, String)] = synchronized(statesBuffer.toList)

    /** Each character registered, with the id it was given, oldest first. */
    def registrations: List[(Long, Protocol.RegisterCharacterRequest)] = synchronized(registrationsBuffer.toList)
}
