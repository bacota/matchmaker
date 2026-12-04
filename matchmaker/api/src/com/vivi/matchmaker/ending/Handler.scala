package com.vivi.matchmaker.ending

import java.io.{InputStream, OutputStream}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant}
import scala.util.control.NonFatal
import cats.effect.unsafe.implicits.global
import com.amazonaws.services.lambda.runtime.{Context, RequestStreamHandler}
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest
import com.vivi.matchmaker.model.{GameId, MatchId, TournamentId}
import com.vivi.matchmaker.notify.SqsNotifier
import com.vivi.matchmaker.service.{Services, Settlement}

/** Settles the ends of matches: sees them archived, tells engines of cancels, and puts leaderboards in order — see
  * `EndingService`. And puts a leaderboard in order when its game's ratings have moved with no match ending.
  *
  * Handler string: `com.vivi.matchmaker.ending.Handler::handleRequest`, with an SQS event source mapping in front of it
  * draining the queue `MatchEndings` puts each ending on. A further function built from the API's jar, inside the VPC
  * beside it, because it reads and writes the database and calls the engines exactly as the API does — and with the
  * same services, so that the two cannot disagree about what a match owes.
  *
  * A message whose match still owes something is reported as a batch item failure, and the queue delivers it again once
  * its visibility timeout has passed: that is the retry, and after the queue's last one it goes to the dead-letter
  * queue, where it can be read and replayed. A message that cannot be read is failed the same way, so that it lands
  * there too rather than vanishing.
  *
  * The tries back off: before a failed message is given back, its visibility is set to [[Handler.backoff]] of how many
  * times it has been received -- a minute, then two, four, and so on up to the queue's own hour and a half. A match
  * whose engine was merely cold is tried again a minute later, and one whose engine is down is still given about
  * fourteen hours, across the queue's tries, for it to come back. The queue's timeout stays the longest wait, and what
  * a message gets if setting its own fails.
  */
class Handler extends RequestStreamHandler {

    override def handleRequest(input: InputStream, output: OutputStream, context: Context): Unit = {
        val event = String(input.readAllBytes(), StandardCharsets.UTF_8)
        val log = (message: String) => Option(context).fold(System.err.println(message))(_.getLogger.log(message))
        // Stop starting on messages with time to spare: one engine call can take twenty-five seconds. What is not
        // reached is failed, and so delivered again.
        val deadline =
            Option(context).map(c => Instant.now().plusMillis(c.getRemainingTimeInMillis.toLong).minus(Handler.margin))

        val records = Handler.records(event)
        val failures = records.flatMap {
            case Handler.Record.Unreadable(messageId, why, _) =>
                log(s"could not read $messageId ($why); failing it to the dead-letter queue")
                Some(messageId)

            case Handler.Record.Understood(messageId, _, _) if deadline.exists(d => !Instant.now().isBefore(d)) =>
                log(s"no time left for $messageId; it will be delivered again")
                Some(messageId)

            case Handler.Record.Understood(messageId, message, _) =>
                val (what, settling) = message match {
                    case due: TournamentMatchDue =>
                        (
                          s"match ${due.matchId} of tournament ${due.tournamentId}",
                          Handler.services.rounds
                              .createMatch(
                                gameId = GameId(due.gameId),
                                tournamentId = TournamentId(due.tournamentId),
                                matchId = MatchId(due.matchId)
                              )
                        )
                    case check: TournamentRoundCheck =>
                        (
                          s"the check of tournament ${check.tournamentId}'s round",
                          Handler.services.rounds.runCheck(GameId(check.gameId), TournamentId(check.tournamentId))
                        )
                    case due: TournamentRoundDue =>
                        (
                          s"the next round of tournament ${due.tournamentId}",
                          Handler.services.rounds.autoStart(GameId(due.gameId), TournamentId(due.tournamentId))
                        )
                    case ended: MatchEnded =>
                        (
                          s"match ${ended.matchId} of game ${ended.gameId}",
                          Handler.services.ending.settle(GameId(ended.gameId), MatchId(ended.matchId))
                        )
                    case changed: RatingsChanged =>
                        (
                          s"the leaderboard of game ${changed.gameId}",
                          Handler.services.ending.rank(GameId(changed.gameId))
                        )
                }
                try {
                    settling.unsafeRunSync() match {
                        case Settlement.Settled =>
                            log(s"settled $what")
                            None
                        case Settlement.Owed(why) =>
                            log(s"$what is still owed something ($why); it will be delivered again")
                            Some(messageId)
                    }
                } catch {
                    case NonFatal(error) =>
                        log(s"settling $what failed: $error")
                        Some(messageId)
                }
        }

        records.filter(r => failures.contains(r.id)).foreach(r => Handler.retryLater(r, log))

        output.write(Handler.response(failures).getBytes(StandardCharsets.UTF_8))
        output.flush()
    }
}

object Handler {

    /** The API's services, built the API's way: the same database, engine client and archive store. */
    lazy val services: Services[String] = com.vivi.matchmaker.api.Handler.services

    /** How long before the function's own timeout it stops starting on messages. */
    val margin: Duration = Duration.ofSeconds(30)

    /** The shortest wait before a failed message is tried again: its first retry. */
    val firstRetry: Duration = Duration.ofMinutes(1)

    /** The longest: the queue's own visibility timeout (`terraform/modules/api/ending.tf`), which a message gets anyway
      * if its own cannot be set.
      */
    val lastRetry: Duration = Duration.ofMinutes(90)

    /** How long a message received `receiveCount` times waits before its next try: [[firstRetry]] after its first
      * delivery, doubling with each one after, never more than [[lastRetry]].
      */
    def backoff(receiveCount: Int): Duration = {
        val doublings = math.min(math.max(receiveCount, 1) - 1, 30)
        val wait = firstRetry.multipliedBy(1L << doublings)
        if (wait.compareTo(lastRetry) > 0) lastRetry else wait
    }

    /** What SQS said about a message's delivery: the handle that names this receipt of it, and how many times it has
      * been received, this time included.
      */
    case class Delivery(receiptHandle: String, receiveCount: Int)

    /** One queue message, read or not. */
    enum Record {
        case Understood(id: String, message: QueueMessage, delivery: Delivery)
        case Unreadable(id: String, why: String, delivery: Delivery)

        def id: String
        def delivery: Delivery
    }

    /* Built on first use, for the reason SqsNotifier gives: SnapStart. None with no queue url, as when run by hand. */
    private lazy val visibility: Option[(String, () => SqsClient)] =
        sys.env.get("MATCH_ENDED_QUEUE_URL").map(_.trim).filter(_.nonEmpty).map { url =>
            val region = sys.env.get("AWS_REGION").orElse(sys.env.get("AWS_DEFAULT_REGION")).getOrElse("us-east-1")
            url -> SqsNotifier.lazily(() => SqsNotifier.client(region))
        }

    /* Sets a failed message's next try at its backoff. A failure here leaves it the queue's own timeout, so it is only
     * logged. */
    private def retryLater(record: Record, log: String => Unit): Unit =
        visibility.foreach { (queueUrl, client) =>
            val wait = backoff(record.delivery.receiveCount)
            try
                client().changeMessageVisibility(
                  ChangeMessageVisibilityRequest
                      .builder()
                      .queueUrl(queueUrl)
                      .receiptHandle(record.delivery.receiptHandle)
                      .visibilityTimeout(wait.getSeconds.toInt)
                      .build()
                )
            catch {
                case NonFatal(e) =>
                    log(s"could not set ${record.id}'s next try at $wait ($e); it waits the queue's own timeout")
            }
        }

    /** The messages in an SQS event. One with no id is skipped: a batch item failure names a message by its id, so
      * there is nothing to say about one that has none, and SQS always sends one.
      */
    def records(event: String): Seq[Record] =
        ujson.read(event).objOpt.flatMap(_.get("Records")).flatMap(_.arrOpt).toSeq.flatten.flatMap { record =>
            for {
                obj <- record.objOpt
                messageId <- obj.get("messageId").flatMap(_.strOpt)
            } yield {
                // SQS always sends both; a count it somehow left out is taken as a first delivery.
                val delivery = Delivery(
                  receiptHandle = obj.get("receiptHandle").flatMap(_.strOpt).getOrElse(""),
                  receiveCount = obj
                      .get("attributes")
                      .flatMap(_.objOpt)
                      .flatMap(_.get("ApproximateReceiveCount"))
                      .flatMap(_.strOpt)
                      .flatMap(_.toIntOption)
                      .getOrElse(1)
                )
                obj.get("body").flatMap(_.strOpt) match {
                    case None => Record.Unreadable(id = messageId, why = "no body", delivery = delivery)
                    case Some(body) =>
                        MatchEnded.parseAny(body) match {
                            case Left(why)   => Record.Unreadable(id = messageId, why = why, delivery = delivery)
                            case Right(read) => Record.Understood(id = messageId, message = read, delivery = delivery)
                        }
                }
            }
        }

    /** The partial-batch response for an event source mapping with `ReportBatchItemFailures`. */
    def response(failures: Seq[String]): String =
        upickle.default.write(
          ujson.Obj("batchItemFailures" -> ujson.Arr.from(failures.map(id => ujson.Obj("itemIdentifier" -> id))))
        )

    /** Settles one match by hand, against whatever the environment points at — for a message from the dead-letter
      * queue, or an ending that was never queued: `mill matchmaker.api.runMain com.vivi.matchmaker.ending.Handler
      * <gameId> <matchId>`. Locally that is the local database, with `DB_*` as the API reads them.
      */
    def main(args: Array[String]): Unit = {
        args match {
            case Array(gameId, matchId) if gameId.toIntOption.isDefined && matchId.toLongOption.isDefined =>
                println(services.ending.settle(GameId(gameId.toInt), MatchId(matchId.toLong)).unsafeRunSync())
                sys.exit(0)
            case _ =>
                System.err.println("usage: Handler <gameId> <matchId>")
                sys.exit(2)
        }
    }
}
