package com.vivi.matchmaker.service

import scala.concurrent.duration._
import cats.effect.IO
import cats.effect.unsafe.implicits.global
import java.time.Instant
import org.scalacheck.Gen
import org.scalacheck.Prop._
import com.vivi.matchmaker.{PropertySuite, TestMigration}
import com.vivi.matchmaker.engine._
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.notify.{ConcurrentNotifier, MailTemplates, MailText, RecordingNotifier}
import com.vivi.matchmaker.persistence.{GameRepo, ParticipantRepo, SuppressionRepo, TestSession}

/** Who is written to while a match is being played, and when it stops.
  *
  * What those mails say is `MatchMailSpec`, with no database. This is the deciding half: a real start, a real move
  * callback, a real result, and the rule that one event is one email per person.
  */
class MatchNotificationSpec extends PropertySuite {
    TestMigration.ensure()

    private val caseTimeout = 60.seconds

    /* An engine that answers whatever the test needs it to. `status` is asked once by `start` and
     * again by `refresh`, and what it says decides whose turn it is -- which is the difference
     * between a match that is being played and one that has quietly finished. */
    private class StubEngine(
        answer: () => GameStatusResponse = () => GameStatusResponse(isCompleted = false, participants = Nil)
    ) extends GameEngineClient {
        def createGame(gameUrl: String, apiKey: Option[String], request: CreateGameRequest): IO[CreateGameResponse] =
            IO.pure(
              CreateGameResponse(
                statusUrl = "https://engine/status/1",
                playUrl = "https://engine/play/1",
                publicUrl = None
              )
            )

        def status(statusUrl: String, apiKey: Option[String], since: Option[Instant] = None): IO[GameStatusResponse] =
            IO(answer())
    }

    private def genUniqueString: Gen[String] =
        Gen.choose(24, 40)
            .flatMap(n => Gen.listOfN(n, Gen.alphaNumChar).map(_.mkString))
            .map(s => s"$s-${java.util.UUID.randomUUID()}")

    private def makeGame(seed: String, timeoutAction: TimeoutAction = TimeoutAction.Forfeit): IO[Game] =
        TestSession.resource.use { session =>
            new GameRepo[String](session).create(
              Game(
                gameId = GameId.unassigned,
                gameType = GameType.Plain,
                name = "Tic-Tac-Toe",
                displayName = "Tic-Tac-Toe",
                description = "description",
                url = "https://engine.example.com/games",
                isActive = true,
                Seq(
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "attacker",
                    roleType = RoleType.Required,
                    displayName = "attacker"
                  ),
                  GameRole(
                    gameRoleId = GameRoleId(0),
                    gameId = GameId.unassigned,
                    name = "defender",
                    roleType = RoleType.Required,
                    displayName = "defender"
                  )
                ),
                Seq.empty,
                s"game-$seed",
                timeoutAction = timeoutAction
              )
            )
        }

    /** A started two-player match, with the record of what the setting-up sent already cleared.
      *
      * `seats` is in seat order, which is the order the two players were written in: the challenger first, since their
      * acceptance is created with the challenge.
      */
    private case class Fixture(
        services: Services[String],
        notifier: RecordingNotifier,
        game: Game,
        played: Match,
        challenger: Player,
        accepter: Player,
        seats: List[Participant],
        // What the entry and the start sent, before the record was cleared.
        setUp: List[com.vivi.matchmaker.notify.MailMessage] = Nil
    ) {
        def address(player: Player): String = player.email.get
        def seatOf(player: Player): ParticipantId = seats.find(_.playerId == player.playerId).get.participantId
    }

    private def fixture(
        seed: String,
        engine: GameEngineClient = new StubEngine(),
        timeLimit: Option[java.time.Duration] = None,
        // Supplied by the one property that cares how the sends are scheduled rather than what they
        // say; everything else wants the plain recorder.
        notifier: RecordingNotifier = new RecordingNotifier,
        // What the accepter writes as they enter.
        accepterMessage: Option[String] = None
    ): IO[Fixture] = {
        val services = TestServices.servicesInline(
          engine = engine,
          callbackBaseUrl = Some("https://matchmaker.example.com"),
          notifier = notifier,
          mail = TestServices.mailSettings
        )

        for {
            game <- makeGame(seed)
            challenger <- services.registration
                .register(
                  nickname = s"challenger-$seed",
                  externalId = s"challenger-$seed",
                  email = Some(s"challenger-$seed@example.com")
                )
            accepter <- services.registration
                .register(
                  nickname = s"accepter-$seed",
                  externalId = s"accepter-$seed",
                  email = Some(s"accepter-$seed@example.com")
                )
            made <- Challenges.startedMatch(
              services = services,
              game = game,
              seats = List(
                Challenges.Seat(player = challenger, role = game.roles(0).gameRoleId),
                Challenges.Seat(player = accepter, role = game.roles(1).gameRoleId, message = accepterMessage)
              ),
              roundDuration = timeLimit,
              isPublic = true
            )
            played <- TestSession.resource.use(session =>
                new com.vivi.matchmaker.persistence.MatchRepo(session).read(game.gameId, made._2).map(_.get)
            )
            seats <- TestSession.resource.use { session =>
                new ParticipantRepo(session).listForMatch(game.gameId, played.matchId).map(_.map((p, _, _) => p))
            }
            // The entry and the start have both sent mail of their own. Every property below is about
            // what happens next, but for those about the entry's message, which keep what they sent.
            setUp <- IO(notifier.messages)
            _ <- IO(notifier.clear())
        } yield Fixture(
          services = services,
          notifier = notifier,
          game = game,
          played = played,
          challenger = challenger,
          accepter = accepter,
          seats = seats,
          setUp = setUp
        )
    }

    /* What a player wrote, as a mail quotes it under their name. */
    private def quoted(author: String, lines: String): String =
        MailTemplates.render("mail.message.said", "author" -> author, "lines" -> lines)

    /* How a mail begins quoting `author`, whatever the file words it as: the quote up to where its lines go. */
    private def quoteHeading(author: String): String =
        quoted(author = author, lines = "\u0000").takeWhile(_ != '\u0000')

    /* How a mail after the first refers back to the fixture's match. */
    private def which(f: Fixture): String =
        MailTemplates.render(
          "mail.match.which",
          "game" -> "Tic-Tac-Toe",
          "quoted" -> MailText.quoted(f.played.description)
        )

    private def move(
        f: Fixture,
        moved: ParticipantId,
        next: List[ParticipantId],
        message: Option[String] = None
    ): IO[Unit] =
        f.services.engine.recordMove(
          gameId = f.game.gameId,
          matchId = f.played.matchId,
          moved = moved,
          next = next,
          takenAt = Instant.now(),
          startedAt = Instant.now().minusSeconds(30),
          callerExternalId = f.game.externalId,
          message = message
        )

    // -------------------------------------------------------------------------
    // What players write: with an entry, and with a move (design/entry-and-turn-messages-plan.md)
    // -------------------------------------------------------------------------

    property("a move's message is quoted under the mover's name in the mail about it") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                move(
                  f = f,
                  moved = f.seatOf(f.challenger),
                  next = List(f.seatOf(f.accepter)),
                  message = Some("  your move!\r\nno rush  ")
                ).map { _ =>
                    val mail = f.notifier.messages.find(_.recipient == f.address(f.accepter))
                    mail.exists(
                      _.body.contains(quoted(author = s"challenger-$seed", lines = "> your move!\n> no rush"))
                    ) &&
                    mail.exists(!_.subject.contains("your move!"))
                }
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    property("a move without a message quotes nothing") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                move(f = f, moved = f.seatOf(f.challenger), next = List(f.seatOf(f.accepter)), message = Some("   "))
                    .map(_ =>
                        f.notifier.messages.nonEmpty &&
                            f.notifier.messages.forall(!_.body.contains(quoteHeading(s"challenger-$seed")))
                    )
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    // Refusing the callback would lose a move that already stands, so a message the engine failed to cap is cut, and
    // the move recorded and mailed.
    property("an overlong message with a move is cut, and the move still recorded".tag(Quiet)) {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                move(
                  f = f,
                  moved = f.seatOf(f.challenger),
                  next = List(f.seatOf(f.accepter)),
                  message = Some("x" * (EntryMessage.maxLength + 20))
                ).map { _ =>
                    val body = f.notifier.messages.find(_.recipient == f.address(f.accepter)).map(_.body)
                    body.exists(_.contains("> " + "x" * EntryMessage.maxLength + "\n")) &&
                    body.exists(!_.contains("x" * (EntryMessage.maxLength + 1)))
                }
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    property("an entry's message is quoted to the owner, and to the other seat as the challenge's match starts") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed, accepterMessage = Some("good luck\n\n\n\nhave fun")).map { f =>
                val entry = quoted(author = s"accepter-$seed", lines = "> good luck\n>\n> have fun")
                val toOwner = f.setUp.filter(_.recipient == f.address(f.challenger))
                val toAccepter = f.setUp.filter(_.recipient == f.address(f.accepter))
                // The entry's own mail, and the start's.
                toOwner.count(_.body.contains(entry)) == 2 &&
                toOwner.forall(m => !m.subject.contains("good luck")) &&
                // Nobody is quoted their own message.
                toAccepter.nonEmpty && toAccepter.forall(m =>
                    !m.body.contains("good luck") && !m.body.contains(quoteHeading(s"accepter-$seed"))
                )
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    property("a move tells the player whose turn it now is, and not the player who made it") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                move(f = f, moved = f.seatOf(f.challenger), next = List(f.seatOf(f.accepter))).map { _ =>
                    f.notifier.recipients == Set(f.address(f.accepter)) &&
                    f.notifier.messages.size == 1 &&
                    f.notifier.messages.head.subject ==
                        MailTemplates.render("mail.match.yourTurn.subject", "game" -> "Tic-Tac-Toe") &&
                        // Whatever the deadline, the sentence it ends runs this far.
                        f.notifier.messages.head.body.contains(
                          MailTemplates.render(
                            "mail.match.yourTurn.body.moved",
                            "mover" -> s"challenger-$seed",
                            "which" -> which(f),
                            "deadline" -> ""
                          )
                        )
                }
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    /* A move is two reasons to write to whoever is up next -- somebody moved, and it is your turn --
     * and they are owed one mail. The plainer one is what everybody else would get; in a match of
     * two there is nobody else, which is why the count is the assertion. */
    property("the player whose turn it is gets one mail, not two") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                move(f = f, moved = f.seatOf(f.challenger), next = List(f.seatOf(f.accepter))).map { _ =>
                    f.notifier.messages.count(_.recipient == f.address(f.accepter)) == 1
                }
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    // Turning off "it is my turn" is not turning off "somebody moved": the player still hears that
    // the match has moved on, in the plainer mail. This is `NotificationPolicy.choose` end to end.
    //
    // Said after the match had started, so `applyToMatches` is what carries it into the seat -- the
    // seat holds its own answers now, and a change to the player's defaults reaches a match already
    // being played only because they asked for it to. Which makes this the cascade end to end as well.
    property("refusing your-turn still gets the plainer move notification") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                for {
                    _ <- f.services.notifications.updateMine(
                      callerExternalId = f.accepter.externalId,
                      preferences = NotificationPreferences.unset.updated(NotificationType.YourTurn, Some(false)),
                      applyToMatches = true
                    )
                    _ <- move(f = f, moved = f.seatOf(f.challenger), next = List(f.seatOf(f.accepter)))
                } yield {
                    val mine = f.notifier.messages.filter(_.recipient == f.address(f.accepter))
                    mine.size == 1 &&
                    mine.head.subject == MailTemplates.render(
                      "mail.match.turn.subject",
                      "mover" -> s"challenger-$seed",
                      "game" -> "Tic-Tac-Toe"
                    ) &&
                    mine.head.body.contains(MailTemplates.render("mail.match.turn.next", "next" -> s"accepter-$seed"))
                }
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    // The most specific level of the chain, and the one this is the whole point of: a player who has
    // muted this one match hears nothing about it while still hearing about everything else.
    property("a player who has muted one match is not written to about it") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                for {
                    _ <- f.services.notifications.updateForMatch(
                      callerExternalId = f.accepter.externalId,
                      gameId = f.game.gameId,
                      matchId = f.played.matchId,
                      preferences =
                          SeatNotifications.all(true).copy(isNotifiedOfYourTurn = false, isNotifiedOfTurnTaken = false)
                    )
                    _ <- move(f = f, moved = f.seatOf(f.challenger), next = List(f.seatOf(f.accepter)))
                } yield f.notifier.messages.isEmpty
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    /* That the mails for one event are sent at the same time -- and that the event still waits for
     * all of them.
     *
     * Both halves matter and they pull opposite ways. Concurrency is the optimization: a result writes
     * to everyone in the match, and each mail is its own round trip to SQS that has nothing to wait
     * for. Joining is the constraint: the caller is a lambda, and a lambda that has returned may be
     * frozen mid-send, so a detached send is a notification that arrives only by luck.
     *
     * The notifier answers only when two sends are in flight together, which is what proves the
     * first. `arrived` being 2 by the time `recordResults` has returned is what proves the second: a
     * send nobody waited for would still be sitting at the barrier.
     */
    property("the mails for one event are sent at the same time, and waited for") {
        forAll(genUniqueString) { seed =>
            val notifier = new ConcurrentNotifier(expected = 2, timeout = 5.seconds)
            val result = fixture(seed = seed, notifier = notifier).flatMap { f =>
                IO(notifier.arm()) *>
                    f.services.engine
                        .recordResults(
                          gameId = f.game.gameId,
                          matchId = f.played.matchId,
                          results = List(
                            ReportedResult(
                              participantId = f.seatOf(f.challenger),
                              rank = 1,
                              scores = Map.empty,
                              isWinner = true
                            ),
                            ReportedResult(
                              participantId = f.seatOf(f.accepter),
                              rank = 2,
                              scores = Map.empty,
                              isWinner = false
                            )
                          ),
                          callerExternalId = f.game.externalId
                        )
                        .map(_ => notifier.arrived == 2 && notifier.messages.size == 2)
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    // A result is nobody in the match's doing, so everybody in it is told.
    // Each player is told how it came out, who won, the score, and a word on how they did: the winner congratulated, the loser
    // consoled.
    property("a result tells everyone in the match who won") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                f.services.engine
                    .recordResults(
                      gameId = f.game.gameId,
                      matchId = f.played.matchId,
                      results = List(
                        ReportedResult(
                          participantId = f.seatOf(f.challenger),
                          rank = 1,
                          scores = Map("score" -> 3.0),
                          isWinner = true
                        ),
                        ReportedResult(
                          participantId = f.seatOf(f.accepter),
                          rank = 2,
                          scores = Map("score" -> 1.0),
                          isWinner = false
                        )
                      ),
                      callerExternalId = f.game.externalId,
                      summary = Some(s"<strong>${f.challenger.nickname}</strong> took the centre &amp; the game.")
                    )
                    .map { _ =>
                        val told = s"${f.challenger.nickname} took the centre & the game."
                        val score = MailTemplates.render(
                          "mail.match.ended.score",
                          "scores" -> s"${f.challenger.nickname} 3, ${f.accepter.nickname} 1"
                        )
                        def say(key: String) = MailTemplates.render(key)
                        def to(player: Player) = f.notifier.messages.filter(_.recipient == f.address(player))
                        f.notifier.recipients == Set(f.address(f.challenger), f.address(f.accepter)) &&
                        f.notifier.messages.forall(
                          _.subject == MailTemplates.render("mail.match.ended.subject", "game" -> "Tic-Tac-Toe")
                        ) &&
                        f.notifier.messages.forall(_.body.contains(score)) &&
                        f.notifier.messages.forall(_.body.contains(told)) &&
                        to(f.challenger).forall(m =>
                            m.body.contains(say("mail.match.ended.won")) &&
                                m.body.contains(say("mail.match.ended.cheer.won"))
                        ) &&
                        to(f.accepter).forall(m =>
                            m.body.contains(
                              MailTemplates.render("mail.match.ended.winner", "winners" -> f.challenger.nickname)
                            ) && m.body.contains(say("mail.match.ended.cheer.lost"))
                        )
                    }
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    /* Mail is held back from an address SES has told us does not work -- and only from that one.
     *
     * The event is a result rather than a move because a result writes to everybody in the match,
     * which is what makes "the other player still got theirs" an assertion rather than an absence.
     * The suppression is written straight to the table: what puts it there is the bounce consumer,
     * which has its own specs and no business being started up here.
     *
     * `Notifications.dispatch` is the choke point being exercised. The mail is never queued at all,
     * which is the point -- there is nothing in the queue to retry and no sending reputation spent
     * on a mail SES would discard. */
    private def suppress(event: EmailSuppression.Event): IO[Unit] =
        TestSession.resource.use(session => new SuppressionRepo(session).record(event).void)

    /* A distinct event id per call, because a repeated one is deliberately a no-op: the threshold
     * must not be advanced by a redelivery. `SuppressionRepoSpec` is where that rule is asserted;
     * here it only has to be respected. */
    private def event(
        address: String,
        reason: SuppressionReason,
        permanent: Boolean,
        diagnostic: Option[String] = None
    ): EmailSuppression.Event =
        EmailSuppression.Event(
          eventId = java.util.UUID.randomUUID().toString,
          email = address,
          reason = reason,
          isPermanent = permanent,
          diagnostic = diagnostic
        )

    private def endMatch(f: Fixture): IO[Unit] =
        f.services.engine
            .recordResults(
              gameId = f.game.gameId,
              matchId = f.played.matchId,
              results = List(
                ReportedResult(participantId = f.seatOf(f.challenger), rank = 1, scores = Map.empty, isWinner = true),
                ReportedResult(participantId = f.seatOf(f.accepter), rank = 2, scores = Map.empty, isWinner = false)
              ),
              callerExternalId = f.game.externalId
            )
            .void

    property("a bounced address is dropped from the recipients, and nobody else is") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                for {
                    _ <- suppress(
                      event(
                        address = f.address(f.accepter),
                        reason = SuppressionReason.Bounce,
                        permanent = true,
                        Some("smtp; 550 5.1.1 user unknown")
                      )
                    )
                    _ <- endMatch(f)
                } yield f.notifier.recipients == Set(f.address(f.challenger))
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    property("a complaint is dropped too, and needs no threshold") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                for {
                    _ <- suppress(
                      event(
                        address = f.address(f.accepter),
                        reason = SuppressionReason.Complaint,
                        permanent = true,
                        diagnostic = Some("abuse")
                      )
                    )
                    _ <- endMatch(f)
                } yield f.notifier.recipients == Set(f.address(f.challenger))
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    /* A mailbox that was briefly full is not a player who has stopped being reachable. Two delays
     * are recorded and not acted on; the third is the threshold, and `SuppressionRepoSpec` counts
     * to it. What this says is that being counted is not the same as being suppressed, which is the
     * half of that rule the send path is responsible for. */
    property("a single transient failure is counted, not acted on") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                val delayed =
                    () => event(address = f.address(f.accepter), reason = SuppressionReason.Delay, permanent = false)
                for {
                    _ <- suppress(delayed())
                    _ <- suppress(delayed())
                    _ <- endMatch(f)
                } yield f.notifier.recipients == Set(f.address(f.challenger), f.address(f.accepter))
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    // The button on the notifications screen, end to end from the send path's side: a released row
    // stops holding anything back.
    property("a released address is written to again") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                for {
                    _ <- suppress(
                      event(address = f.address(f.accepter), reason = SuppressionReason.Bounce, permanent = true)
                    )
                    _ <- f.services.suppression.retryMine(f.accepter.externalId)
                    _ <- endMatch(f)
                } yield f.notifier.recipients == Set(f.address(f.challenger), f.address(f.accepter))
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    // The callback may be retried, and the write is idempotent. So is the mail: only the call that
    // actually ended the match is news.
    property("a repeated result callback does not write to anybody twice") {
        forAll(genUniqueString) { seed =>
            val results = (f: Fixture) =>
                f.services.engine.recordResults(
                  gameId = f.game.gameId,
                  matchId = f.played.matchId,
                  results = List(
                    ReportedResult(
                      participantId = f.seatOf(f.challenger),
                      rank = 1,
                      scores = Map.empty,
                      isWinner = true
                    )
                  ),
                  callerExternalId = f.game.externalId
                )

            val result = fixture(seed = seed).flatMap { f =>
                for {
                    _ <- results(f)
                    sent = f.notifier.messages.size
                    _ <- results(f)
                } yield sent == 2 && f.notifier.messages.size == sent
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    // Cancelling is somebody in the match's doing, so that somebody is the one person not told.
    property("cancelling tells everyone but the owner who did it") {
        forAll(genUniqueString) { seed =>
            val result = fixture(seed = seed).flatMap { f =>
                f.services.matches
                    .cancel(
                      gameId = f.game.gameId,
                      matchId = f.played.matchId,
                      callerExternalId = f.challenger.externalId
                    )
                    .map { _ =>
                        f.notifier.recipients == Set(f.address(f.accepter)) &&
                        f.notifier.messages.head.body.contains(MailTemplates.render("mail.match.ended.cancelled"))
                    }
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }

    /* The recovery path: the engine finished the match and the results callback never arrived, so
     * nobody knew until somebody pressed Refresh. Without this the players would never be told at
     * all -- and with it, every later Refresh must not tell them again. */
    property("a completion discovered by refresh is news once and only once") {
        forAll(genUniqueString) { seed =>
            @volatile var completed = false
            val engine = new StubEngine(() => GameStatusResponse(isCompleted = completed, participants = Nil))

            val result = fixture(seed = seed, engine = engine).flatMap { f =>
                for {
                    _ <- IO { completed = true }
                    _ <- f.services.engine.refresh(
                      gameId = f.game.gameId,
                      matchId = f.played.matchId,
                      callerExternalId = f.challenger.externalId
                    )
                    afterFirst = f.notifier.messages.size
                    _ <- f.services.engine.refresh(
                      gameId = f.game.gameId,
                      matchId = f.played.matchId,
                      callerExternalId = f.challenger.externalId
                    )
                } yield afterFirst == 2 &&
                    f.notifier.messages.size == afterFirst &&
                    f.notifier.recipients == Set(f.address(f.challenger), f.address(f.accepter))
            }
            result.timeout(caseTimeout).unsafeRunSync()
        }
    }
}
