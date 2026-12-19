package com.vivi.matchmaker.notify

import cats.effect.IO
import cats.syntax.all._
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.persistence._

/** Everything matchmaker decides about notifications: who is told what, and when nobody is.
  *
  * A class of its own, and one method per thing that happens, because none of this is any of the services' business.
  * What a service knows is that somebody has entered a tournament or moved; which of nine kinds of news that is to
  * which of the players in it, whether any of them has asked not to hear about it, and what the mail then says are all
  * questions with one right answer wherever the event came from. Those answers used to be spread across four services,
  * where the same thirty lines appeared twice and the largest of them sat inline in `GameEngineService`.
  *
  * So a service calls one method, after its transaction has committed, and passes the thing that happened. Every method
  * here reads whatever else it needs for itself, which is why the call sites are one line: a notification is a report,
  * and a report can afford its own queries.
  *
  * A method per event rather than one method taking a `NotificationType`, because the kind is not the caller's to
  * choose. One event is often several kinds of news at once — the acceptance that fills a roster, the move that hands
  * over the turn — and which kind a particular player gets depends on what they have asked for (see
  * [[com.vivi.matchmaker.model.NotificationPolicy.choose]]). A `NotificationType` parameter would put that decision
  * back in the services, which is the entanglement this class exists to undo.
  *
  * Four terms hold for every method here, and are enforced once in [[dispatch]]:
  *
  *   - *Nothing without a sender and a link.* An environment given neither cannot say anything useful — a mail with no
  *     `From` is not one SES will accept, and one with no link is worse than no mail — so it says nothing, and does not
  *     even do the reads. This is also what keeps the local server and every test that has no opinion about mail
  *     silent, with no special case in either.
  *   - *Never fails the caller.* A notification reports something that has already happened. The match exists, the
  *     acceptance is recorded, the turn is taken; failing the request that did it because a queue would not take a mail
  *     would undo nothing and help nobody.
  *   - *Nothing to an address that has stopped working.* An address SES has told us is dead, or whose owner reported us
  *     as spam, is dropped from the recipients of every event — see `email_suppression` and the bounce consumer that
  *     writes it. Dropped here rather than earlier because this is where every mail passes, and rather than in the
  *     mailer because the mailer has no database and is deliberately outside the VPC. The mail is not queued at all, so
  *     there is nothing to retry and no reputation spent on a send SES would discard.
  *   - *Never silently, either.* A failure is printed with what it was about, because a queue that cannot be reached
  *     and an event nobody was owed a mail for look identical from everywhere else: nothing retries, and nothing
  *     records that a notification was owed. That is a real cost of this design, written down rather than hidden —
  *     making it durable means writing the mail beside the event in its own transaction and draining that table, which
  *     is a bigger change than this one and worth making the day a lost notification matters more than the action does.
  */
class Notifications(notifier: Notifier, mail: MailSettings) {

    // -------------------------------------------------------------------------
    // Things that happen to a challenge or tournament's entries
    // -------------------------------------------------------------------------

    /** Somebody has entered a challenge or tournament. Told to its owner, unless they are the one who entered.
      *
      * @param actor
      *   the player who entered. Passed rather than read because the caller has just had it in hand.
      * @param wasInvited
      *   whether this entry answers an invitation. It changes what the *owner* can be told — their invitation was taken
      *   up, which is more than that somebody entered. One mail either way, with
      *   [[com.vivi.matchmaker.model.NotificationPolicy.choose]] picking the best kind the owner has not refused.
      * @param message
      *   what the player wrote as they entered, already cleaned, quoted in the mail under their name
      * @param characterName
      *   the character they entered with, in a game played with characters, which that name includes
      */
    def entered(
        repos: Repos,
        tournament: Tournament,
        actor: Player,
        wasInvited: Boolean = false,
        message: Option[String] = None,
        characterName: Option[String] = None
    ): IO[Unit] =
        entriesChanged(
          repos = repos,
          tournament = tournament,
          actor = actor,
          joined = true,
          except = None,
          wasInvited = wasInvited,
          message = message.map(text =>
              SaidMessage(
                author = MailText.author(nickname = actor.nickname, characterName = characterName),
                text = text
              )
          )
        )

    /** Somebody's entry has been withdrawn. Told to its owner, unless they are the one who withdrew it.
      *
      * @param entrant
      *   the player whose entry it was.
      * @param removedBy
      *   whoever did it, which is usually the entrant and may be the owner — an owner may withdraw another player's
      *   entry, and should no more be told about that than about their own.
      */
    def withdrawn(repos: Repos, tournament: Tournament, entrant: Player, removedBy: Player): IO[Unit] =
        entriesChanged(
          repos = repos,
          tournament = tournament,
          actor = entrant,
          joined = false,
          except = Some(removedBy.playerId)
        )

    // -------------------------------------------------------------------------
    // Things that happen to an invitation
    // -------------------------------------------------------------------------

    /** Somebody has been invited to a challenge or tournament. Told to them, and to nobody else.
      *
      * Nobody else, unlike every other event here: an invitation is between the owner who made it and the player it was
      * made to. The entrants are not waiting on it, and telling them would be reporting a decision that is not theirs
      * and may never come to anything.
      *
      * @param message
      *   what the owner wrote with the invitation, already cleaned, quoted in the mail under their name
      */
    def invitationMade(
        repos: Repos,
        tournament: Tournament,
        invited: Player,
        message: Option[String] = None
    ): IO[Unit] =
        aboutInvitation(
          repos = repos,
          tournament = tournament,
          kind = NotificationType.InvitationReceived,
          message = message
        )(owner => (invited, owner.nickname))

    /** An invitation has been turned down. Told to the owner.
      *
      * The one event in matchmaker that reports something *not* happening, and it earns its mail because nothing else
      * would say so: turning one down deletes the invitation and leaves everything else as it was, so an owner waiting
      * on somebody would otherwise find out by going to look.
      */
    def invitationRejected(repos: Repos, tournament: Tournament, rejector: Player): IO[Unit] =
        aboutInvitation(repos = repos, tournament = tournament, kind = NotificationType.InvitationRejected)(owner =>
            (owner, rejector.nickname)
        )

    /* The invitation mails, which differ only in who is written to and whose name the sentence
     * carries. `addressee` answers both from the owner: the invitee for an invitation made, the owner
     * for an answer to one.
     *
     * One kind rather than a list, unlike a change to the entries: there is no second, plainer thing
     * any of these could say, so a recipient who has turned the kind off hears nothing -- which is what
     * turning it off means.
     *
     * `message` is the owner's, the only one any of these quotes: an invitation made is what they wrote it with. */
    private def aboutInvitation(
        repos: Repos,
        tournament: Tournament,
        kind: NotificationType,
        message: Option[String] = None
    )(
        addressee: Player => (Player, String)
    ): IO[Unit] =
        dispatch(repos, s"invitation to tournament ${tournament.tournamentId} of game ${tournament.gameId}") {
            (from, mailSites) =>
                repos.notifications
                    .gameNotice(gameId = tournament.gameId, tournamentId = tournament.tournamentId)
                    .flatMap {
                        // A game that is no longer there is not a thing to write about, and this path reports rather
                        // than decides -- it sends nothing instead of failing what has already happened.
                        case None => IO.pure(Seq.empty[MailMessage])
                        case Some(notice) =>
                            for {
                                owner <- repos.players.read(tournament.owner)
                                site = siteFor(mailSites, notice)
                                room <- roomIn(repos, tournament)
                                mail <- owner.traverse { offeredBy =>
                                    val (recipient, subject) = addressee(offeredBy)
                                    repos.notifications.levelsForPlayer(recipient.playerId, tournament.gameId).map {
                                        levels =>
                                            val news = newsOf(
                                              notice = notice,
                                              tournament = tournament,
                                              actor = subject,
                                              joined = true,
                                              offeredBy,
                                              room
                                            ).copy(message =
                                                message.map(text =>
                                                    SaidMessage(
                                                      author = MailText.author(
                                                        nickname = offeredBy.nickname,
                                                        characterName = None
                                                      ),
                                                      text = text
                                                    )
                                                )
                                            )
                                            Option
                                                .when(NotificationPolicy.isWanted(kind, levels.apply))(())
                                                .flatMap(_ =>
                                                    ChallengeMail.compose(
                                                      sender = from,
                                                      site = site,
                                                      recipient = recipient,
                                                      kind = kind,
                                                      news = news
                                                    )
                                                )
                                    }
                                }
                            } yield mail.flatten.toSeq
                    }
        }

    /* How a mail about entries names what they are entries in: a challenge, which says no more about
     * itself than that, or a tournament by its name. */
    private def newsOf(
        notice: GameNotice,
        tournament: Tournament,
        actor: String,
        joined: Boolean,
        owner: Player,
        room: Option[Int],
        isReady: Boolean = false
    ): ChallengeNews = {
        val challenge =
            tournament.tournamentModelId == com.vivi.matchmaker.model.tournament.standard.SingleMatch.modelId
        ChallengeNews(
          gameName = notice.name,
          what = if (challenge) "challenge" else "tournament",
          title = if (challenge) "" else tournament.name,
          actor = actor,
          isJoined = joined,
          challenger = owner.nickname,
          room = room,
          isReady = isReady
        )
    }

    /* How many more entries a tournament takes before it is full, if it takes a limited number. */
    private def roomIn(repos: Repos, tournament: Tournament): IO[Option[Int]] =
        tournament.settings.maxEntrants.traverse { most =>
            repos.entrants
                .list(tournament.gameId, tournament.tournamentId)
                .map(entries => math.max(0, most - entries.count(!_.isWithdrawn)))
        }

    // -------------------------------------------------------------------------
    // Things that happen to a match
    // -------------------------------------------------------------------------

    /** A match has begun. Told to everyone in it.
      *
      * The mail introduces the match — who else is in it, whether this player moves first and by when — so it is the
      * one event whose news differs per recipient in more than its deadline. Nobody pressed anything to start it: a
      * match begins when its round has settled its roles, so everyone in it is owed this mail.
      *
      * A challenge's match quotes what each of the other seats' players wrote as they entered, under their names: the
      * entry that filled it usually started it. A tournament's does not, since an entry's message would otherwise be
      * repeated in every match it plays.
      */
    def matchStarted(repos: Repos, started: Match): IO[Unit] =
        aboutMatch(repos = repos, played = started, about = s"start of match ${started.matchId.value}") {
            (from, site, notice, seats, participants) =>
                val byId = participants.map(participant => participant.participantId -> participant).toMap
                val isChallenge =
                    notice.tournamentModelId.contains(com.vivi.matchmaker.model.tournament.standard.SingleMatch.modelId)

                seats.flatMap { seat =>
                    val participant = byId.get(seat.participantId)
                    NotificationPolicy
                        .choose(Seq(NotificationType.MatchStarted), seat.preferences.apply)
                        .flatMap { kind =>
                            MatchMail.compose(
                              sender = from,
                              site = site,
                              recipient = seat.player,
                              kind = kind,
                              news = MatchNews(
                                gameName = notice.name,
                                description = started.description,
                                due = participant.filter(_.isPending).flatMap(_.due),
                                // In seat order, which is the order the game was dealt in.
                                others = seats
                                    .filter(_.player.playerId != seat.player.playerId)
                                    .map(_.player.nickname),
                                // Whose turn it is first is the engine's to say, and the launch has already
                                // asked and written the answer down. Read back rather than worked out
                                // again, which is how the mail comes to disagree with the screen.
                                isYourTurn = participant.exists(_.isPending),
                                playUrl = started.playUrl,
                                said =
                                    if (!isChallenge) Seq.empty
                                    else
                                        seats
                                            .filter(_.participantId != seat.participantId)
                                            .flatMap(other => other.entryMessage.map(saidBy(other, _)))
                              )
                            )
                        }
                }
        }

    /** Somebody has moved. Told to whoever it is now the turn of, and to everyone else in the match except the mover.
      *
      * Two kinds, and everyone gets at most one: whoever is up next is told that, because it is the one notification in
      * the whole set that asks the player to do something, and everyone else is told only that a move happened. A
      * player who has turned "it is my turn" off but left "someone takes a turn" on still gets the plainer mail.
      *
      * Whose turn it is now is read from the rows rather than taken from the engine's `next` list, because the rows are
      * what the rest of matchmaker answers with — and a game in which the mover moves again is then not a special case.
      *
      * `message` is what the mover wrote with the move, already cleaned, quoted under their name. Left out when the
      * mover's seat cannot be found, as a message is never quoted without saying who wrote it.
      */
    def turnTaken(repos: Repos, played: Match, moved: ParticipantId, message: Option[String] = None): IO[Unit] =
        aboutMatch(repos = repos, played = played, about = s"move in match ${played.matchId.value}") {
            (from, site, notice, seats, participants) =>
                val moverSeat = seats.find(_.participantId == moved)
                val mover = moverSeat.map(_.player.nickname)
                val said = moverSeat.zip(message).map((seat, text) => saidBy(seat, text)).toSeq
                val pending = participants.filter(_.isPending).map(_.participantId).toSet
                val nextUp = seats.filter(seat => pending.contains(seat.participantId)).map(_.player.nickname)

                seats.filter(_.participantId != moved).flatMap { seat =>
                    val yours = pending.contains(seat.participantId)
                    val kinds =
                        if (yours) Seq(NotificationType.YourTurn, NotificationType.TurnTaken)
                        else Seq(NotificationType.TurnTaken)

                    NotificationPolicy
                        .choose(kinds, seat.preferences.apply)
                        .flatMap { kind =>
                            MatchMail.compose(
                              sender = from,
                              site = site,
                              recipient = seat.player,
                              kind = kind,
                              news = MatchNews(
                                gameName = notice.name,
                                description = played.description,
                                mover = mover,
                                nextUp = nextUp,
                                // The recipient's own deadline, which is why the news is built per seat:
                                // one move leaves one player with a clock running and everybody else
                                // without.
                                due =
                                    if (yours) participants.find(_.participantId == seat.participantId).flatMap(_.due)
                                    else None,
                                playUrl = played.playUrl,
                                said = said
                              )
                            )
                        }
                }
        }

    /** A match is over, however it ended. Told to everyone in it.
      *
      * Everyone, because in two of the three cases nobody in it did this: the engine finished the game, or a clock ran
      * out. The exception is a cancellation, where `except` names the owner who called it off and is looking at the
      * answer to their own click.
      *
      * No play link, unlike every other mail about a match. The board may well still be there — a cancel does not tell
      * the engine anything — but a "Play" line on a match that is over invites a turn nobody can take.
      */
    def matchEnded(
        repos: Repos,
        played: Match,
        ending: MatchEnding,
        except: Option[PlayerId] = None
    ): IO[Unit] =
        aboutMatchWith(
          repos = repos,
          played = played,
          about = s"end of match ${played.matchId.value}",
          // A cancellation forfeits everyone and has no winner to tell; the other two are told from the results,
          // which every path that ends a match by play or on a clock records before it gets here -- except a
          // Refresh that learns of an ending before the results callback, whose mail says only that it is over.
          also =
              if (ending == MatchEnding.Cancelled)
                  IO.pure(ResultRepo.MatchEndingRows(summary = None, outcomes = Nil))
              else repos.results.endingForMatch(played.gameId, played.matchId)
        ) { (from, site, notice, seats, _, told) =>
            val summary = told.summary
            val outcomes = told.outcomes.map(row =>
                SeatOutcome(
                  participantId = row.participantId,
                  name = row.name.getOrElse(MailTemplates.render("mail.match.ended.unnamed")),
                  isWinner = row.isWinner,
                  score = row.score
                )
            )
            seats.filterNot(seat => except.contains(seat.player.playerId)).flatMap { seat =>
                NotificationPolicy
                    .choose(Seq(NotificationType.MatchEnded), seat.preferences.apply)
                    .flatMap { kind =>
                        MatchMail.compose(
                          sender = from,
                          site = site,
                          recipient = seat.player,
                          kind = kind,
                          news = MatchNews(
                            gameName = notice.name,
                            description = played.description,
                            ending = Some(ending),
                            outcomes = outcomes,
                            seat = Some(seat.participantId),
                            summary = summary.map(SummaryHtml.plainText).filter(_.nonEmpty)
                          )
                        )
                    }
            }
        }

    // -------------------------------------------------------------------------
    // Things that happen to a tournament
    // -------------------------------------------------------------------------

    /** Every match of a round is over, and the tournament waits on its owner to start the next. Told to the owner, and
      * to nobody else: nobody else can start it.
      *
      * The caller decides that it waits on them — a tournament that starts its own rounds does not — so this only
      * decides whether the owner wants to hear it.
      */
    def tournamentRoundDone(repos: Repos, tournament: Tournament, round: Int): IO[Unit] =
        dispatch(
          repos,
          s"round $round of tournament ${tournament.tournamentId.value} of game ${tournament.gameId.value}"
        ) { (from, mailSites) =>
            repos.notifications.gameNotice(gameId = tournament.gameId, tournamentId = tournament.tournamentId).flatMap {
                case None => IO.pure(Seq.empty[MailMessage])
                case Some(notice) =>
                    for {
                        owner <- repos.players.read(tournament.owner)
                        site = siteFor(mailSites, notice)
                        levels <- repos.notifications.levelsForPlayer(tournament.owner, tournament.gameId)
                    } yield owner.toSeq.flatMap { recipient =>
                        Option
                            .when(NotificationPolicy.isWanted(NotificationType.TournamentRoundDone, levels.apply))(())
                            .flatMap(_ =>
                                TournamentMail.compose(
                                  sender = from,
                                  site = site,
                                  recipient = recipient,
                                  kind = NotificationType.TournamentRoundDone,
                                  news = TournamentNews(
                                    gameName = notice.name,
                                    tournamentName = tournament.name,
                                    round = round
                                  )
                                )
                            )
                    }
            }
        }

    /** A match of the tournament its engine would not create. Told to the owner and every admin -- the site's and the
      * game's -- since fixing it may be any of theirs, and not a preference anybody can turn off: it is a fault, not
      * news, and is said once, the first time a try fails.
      *
      * The owner is sent to the tournament's site, as everyone else in it would be; an admin who is not the owner to
      * the main site, where the admin screens are.
      */
    def matchNotCreated(repos: Repos, tournament: Tournament, game: Game): IO[Unit] =
        dispatch(
          repos,
          s"a match not created in tournament ${tournament.tournamentId.value} of game ${tournament.gameId.value}"
        ) { (from, mailSites) =>
            for {
                site <- siteOf(repos = repos, mailSites = mailSites, tournament = tournament, handle = game.name)
                owner <- repos.players.read(tournament.owner)
                admins <- repos.players.listAdmins
                gameAdmins <- repos.gameAdmins
                    .listForGame(game.gameId)
                    .flatMap(_.getOrElse(Nil).traverse(a => repos.players.read(a.player.playerId)))
            } yield {
                val values = Seq("game" -> game.displayName, "tournament" -> tournament.name)
                (owner.toList ++ admins ++ gameAdmins.flatten).distinctBy(_.playerId).flatMap { recipient =>
                    val sentTo = if (recipient.playerId == tournament.owner) site else mailSites.main
                    val bodyValues = values ++ MailText.siteValues(sentTo)
                    recipient.email.map(address =>
                        MailMessage(
                          sender = from,
                          recipient = address,
                          subject = MailTemplates.render("mail.tournament.matchNotCreated.subject", values*),
                          body = MailText.letter(
                            recipient = recipient,
                            body = MailTemplates.render("mail.tournament.matchNotCreated.body", bodyValues*),
                            site = sentTo
                          )
                        )
                    )
                }
            }
        }

    // -------------------------------------------------------------------------
    // The two shapes those five events come in
    // -------------------------------------------------------------------------

    /* An entry and a withdrawal have the same audience and the same shape, and differ in one boolean
     * and one sentence -- so they are one method with two entry points rather than the same thirty lines
     * twice.
     *
     * Told to the owner and nobody else: they are the one who manages it, and the other entrants are not
     * written to about each other's entries. One mail, which says it is full when this entry filled it
     * and the owner is the one to start it.
     *
     * An entry that answers an invitation is two reasons to write to the owner, so the kinds go to
     * `choose` as a list: "your invitation was accepted" over the plainer "somebody entered". */
    private def entriesChanged(
        repos: Repos,
        tournament: Tournament,
        actor: Player,
        joined: Boolean,
        except: Option[PlayerId],
        wasInvited: Boolean = false,
        message: Option[SaidMessage] = None
    ): IO[Unit] =
        dispatch(repos, s"tournament ${tournament.tournamentId} of game ${tournament.gameId}") { (from, mailSites) =>
            repos.notifications.gameNotice(gameId = tournament.gameId, tournamentId = tournament.tournamentId).flatMap {
                // A game that is not there is not a thing to write about, and this is the reporting path: it
                // sends nothing rather than failing the entry that got here.
                case None => IO.pure(Seq.empty[MailMessage])
                case Some(_) if tournament.owner == actor.playerId || except.contains(tournament.owner) =>
                    IO.pure(Seq.empty[MailMessage])
                case Some(notice) =>
                    for {
                        room <- roomIn(repos, tournament)
                        site = siteFor(mailSites, notice)
                        levels <- repos.notifications.levelsForPlayer(tournament.owner, tournament.gameId)
                        owner <- repos.players.read(tournament.owner)
                    } yield owner.toSeq.flatMap { offeredBy =>
                        val news = newsOf(
                          notice = notice,
                          tournament = tournament,
                          actor = actor.nickname,
                          joined = joined,
                          owner = offeredBy,
                          room = room,
                          // Full now, and waiting on its owner: one that starts itself is starting, not waiting.
                          isReady = joined && room.contains(0) && !tournament.settings.isAutoStarted
                        ).copy(message = message)
                        val kinds =
                            if (wasInvited)
                                Seq(NotificationType.InvitationAccepted, NotificationType.CompetitionEntered)
                            else Seq(NotificationType.CompetitionEntered)
                        NotificationPolicy
                            .choose(kinds, levels.apply)
                            .flatMap(kind =>
                                ChallengeMail.compose(
                                  sender = from,
                                  site = site,
                                  recipient = offeredBy,
                                  kind = kind,
                                  news = news
                                )
                            )
                            .toSeq
                    }
            }
        }

    /* The reads every event about a match needs, done once: what the game is called and what it asks
     * for, who is in the match with what they want to hear about it, and the seats as they now stand.
     *
     * The seats carry their players, so there is no second list to keep in step with this one -- what
     * `matchStarted` used to do by zipping two queries that happened to be ordered the same way.
     *
     * A match whose game has gone is a broken row rather than a thing to write about, and this is the
     * reporting path -- so it sends nothing rather than failing the action that got here.
     *
     * Everyone in the match is sent to one site, its tournament's: see `siteFor`. */
    private def aboutMatch(repos: Repos, played: Match, about: String)(
        compose: (String, MailSite, GameNotice, List[Seat], List[Participant]) => Seq[MailMessage]
    ): IO[Unit] =
        aboutMatchWith(repos = repos, played = played, about = about, also = IO.unit) {
            (from, site, notice, seats, participants, _) => compose(from, site, notice, seats, participants)
        }

    /* As `aboutMatch`, with one more read the event needs -- done only when there is mail to send. */
    private def aboutMatchWith[A](repos: Repos, played: Match, about: String, also: IO[A])(
        compose: (String, MailSite, GameNotice, List[Seat], List[Participant], A) => Seq[MailMessage]
    ): IO[Unit] =
        dispatch(repos, about) { (from, mailSites) =>
            repos.notifications.gameNotice(gameId = played.gameId, tournamentId = played.tournamentId).flatMap {
                case None => IO.pure(Seq.empty[MailMessage])
                case Some(notice) =>
                    for {
                        seats <- repos.notifications.preferencesForMatch(played.gameId, played.matchId)
                        site = siteFor(mailSites, notice)
                        participants <- repos.participants
                            .listForMatch(played.gameId, played.matchId)
                            .map(_.map((participant, _, _) => participant))
                        extra <- also
                    } yield compose(from, site, notice, seats, participants, extra)
            }
        }

    /* A message quoted under the name of the seat whose player wrote it. */
    private def saidBy(seat: Seat, text: String): SaidMessage =
        SaidMessage(
          author = MailText.author(nickname = seat.player.nickname, characterName = seat.characterName),
          text = text
        )

    /* The one site everybody told about an event in this tournament is sent to: see `MailSites.choose`.
     * The tournament's origin comes with the game's notice, in the query that reads it, so choosing
     * costs no read of its own. */
    private def siteFor(mailSites: MailSites, notice: GameNotice): MailSite =
        mailSites.choose(notice.siteOrigin, notice.handle)

    /* As `siteFor`, where there is no notice to hand: the tournament's origin is read only when a
     * site is configured, so a deployment with none makes exactly the queries it made before sites. */
    private def siteOf(repos: Repos, mailSites: MailSites, tournament: Tournament, handle: String): IO[MailSite] =
        if (mailSites.isEmpty) IO.pure(mailSites.main)
        else
            repos.tournaments
                .siteOrigin(gameId = tournament.gameId, tournamentId = tournament.tournamentId)
                .map(mailSites.choose(_, handle))

    /* The four terms in the class comment, in the order they apply: no settings, no reads and no
     * mail; otherwise compose, drop whatever is addressed to somewhere that has stopped working,
     * enqueue the rest, and swallow whatever comes back with a line saying what it was about. */
    private def dispatch(repos: Repos, about: String)(
        compose: (String, MailSites) => IO[Seq[MailMessage]]
    ): IO[Unit] =
        mail.sender
            .zip(mail.mainSite)
            .traverse_ { (sender, mainSite) =>
                /* `parTraverse_`, not `traverse_`: one event is one mail per recipient, and each is an
                 * independent round trip to SQS. Sent one after another, a four-player match start put
                 * four sequential network calls on the request path for no reason -- none of them is
                 * waiting on any other.
                 *
                 * Concurrent, not detached. The `IO` this returns is not complete until every send is,
                 * which is the whole point: the caller is a lambda, and a lambda that has returned is a
                 * lambda that may be frozen mid-send. `parTraverse_` joins; `start` without a join, or
                 * an unawaited `Future`, would be a notification that arrives only if the container
                 * happens to survive long enough. The request waits for these sends either way -- it
                 * now waits once rather than n times.
                 *
                 * The failure of one is still the failure of the batch, as it was when this was
                 * sequential: `parTraverse_` cancels its siblings and `handleError` below reports one
                 * line. A blocking send in flight cannot actually be interrupted, so those complete
                 * regardless; what is lost is the same thing sequential order lost, which is any send
                 * that had not started. Making delivery survive a single bad send is the durable-outbox
                 * change the class comment describes, not this one. */
                compose(sender, new MailSites(main = mainSite, sites = mail.sites))
                    .flatMap(deliverable(repos, about, _))
                    .flatMap(_.parTraverse_(notifier.enqueue))
            }
            .handleError(error => System.err.println(s"could not queue notifications for $about: $error"))

    /* The one choke point every mail passes through, which is why the suppression check is here
     * and not in the eleven places that compose one.
     *
     * Here rather than in the mailer for a reason that is not about tidiness: the mailer has no
     * database, and giving it one would put it in the VPC and undo the argument its own module
     * comment rests on -- no NAT gateway, no interface endpoint, nothing in there to reach. This
     * side already has the session the caller opened.
     *
     * Asked of the database rather than of a value read earlier, because the answer has to include
     * a row written a moment ago: a bounce recorded by the consumer while a match was being played
     * must stop the next mail in that match, not the one after it.
     *
     * One query for the whole event, not one per recipient. `dispatch` went to some trouble to stop
     * doing n sequential round trips to SQS on a path a player is waiting on, and replacing them
     * with n round trips to Postgres would be a poor trade.
     *
     * A held-back mail is logged, for the same reason a failed one is: a notification nobody was
     * owed and a notification we chose not to send look identical from everywhere else. */
    private def deliverable(repos: Repos, about: String, messages: Seq[MailMessage]): IO[Seq[MailMessage]] =
        if (messages.isEmpty) IO.pure(messages)
        else
            repos.suppressions.activeFor(messages.map(_.recipient).toSet).map { suppressed =>
                if (suppressed.isEmpty) messages
                else {
                    val (held, sending) =
                        messages.partition(message => suppressed.contains(message.recipient.trim.toLowerCase))
                    held.foreach(message =>
                        System.err.println(
                          s"held back a notification for $about: mail to ${message.recipient} is suppressed"
                        )
                    )
                    sending
                }
            }
}

object Notifications {

    /** Sends nothing, because it has nowhere to send from and nowhere to send people to.
      *
      * What a service gets when it is constructed without one, which is every spec that has no opinion about mail and
      * the local server that has no queue — the same thing `Notifier.disabled` is for, one layer up.
      */
    val disabled: Notifications = new Notifications(Notifier.disabled, MailSettings.none)
}
