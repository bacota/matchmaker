package com.vivi.matchmaker.ending

import java.time.Duration
import munit.FunSuite
import com.vivi.matchmaker.model.{GameId, MatchId}

/** Getting from an SQS batch to the matches whose ends are to be settled, and back to the messages to deliver again.
  *
  * Settling itself is `EndingServiceSpec`'s and needs a database; this needs nothing. What it covers is that the body
  * `SqsMatchEndings` writes is the body this reads, that a message nobody can read is failed — so that it reaches the
  * dead-letter queue — rather than acknowledged and lost, and how long a failed one waits for its next try.
  */
class EndingHandlerSpec extends FunSuite {

    private val firstDelivery = Handler.Delivery(receiptHandle = "AQEB...", receiveCount = 1)

    private def sqsEvent(bodies: (String, String)*): String =
        ujson.write(
          ujson.Obj(
            "Records" -> ujson.Arr.from(
              bodies.map { (messageId, body) =>
                  ujson.Obj(
                    "messageId" -> messageId,
                    "receiptHandle" -> "AQEB...",
                    "body" -> body,
                    "attributes" -> ujson.Obj("ApproximateReceiveCount" -> "1"),
                    "eventSource" -> "aws:sqs",
                    "eventSourceARN" -> "arn:aws:sqs:us-east-1:123456789012:matchmaker-dev-match-ended"
                  )
              }
            )
          )
        )

    test("the body a match's ending is queued with is read back as that match") {
        val body = upickle.default.write(MatchEnded.of(GameId(7), MatchId(31)))
        assertEquals(
          Handler.records(sqsEvent("m-1" -> body)),
          Seq(Handler.Record.Understood(id = "m-1", message = MatchEnded(7, 31), delivery = firstDelivery))
        )
    }

    test("a game's ratings changing is read back as that, and a match's ending is not mistaken for it") {
        val records = Handler.records(
          sqsEvent(
            "m-1" -> upickle.default.write(RatingsChanged(7)),
            "m-2" -> upickle.default.write(MatchEnded.of(GameId(7), MatchId(31)))
          )
        )
        assertEquals(
          records,
          Seq(
            Handler.Record.Understood(id = "m-1", message = RatingsChanged(7), delivery = firstDelivery),
            Handler.Record.Understood(id = "m-2", message = MatchEnded(7, 31), delivery = firstDelivery)
          )
        )
    }

    test("a tournament's match due, round due and round check are read back as themselves, and nothing else") {
        val records = Handler.records(
          sqsEvent(
            "m-1" -> upickle.default.write(TournamentMatchDue(gameId = 7, tournamentId = 3, matchId = 32)),
            "m-2" -> upickle.default.write(TournamentRoundDue(7, 3)),
            "m-3" -> upickle.default.write(RatingsChanged(7)),
            "m-4" -> upickle.default.write(MatchEnded.of(GameId(7), MatchId(31))),
            "m-5" -> upickle.default.write(
              TournamentRoundCheck(gameId = 7, tournamentId = 3, checkedAt = 1760000000000L)
            )
          )
        )
        assertEquals(
          records,
          Seq(
            Handler.Record.Understood(
              id = "m-1",
              message = TournamentMatchDue(gameId = 7, tournamentId = 3, matchId = 32),
              delivery = firstDelivery
            ),
            Handler.Record.Understood(id = "m-2", message = TournamentRoundDue(7, 3), delivery = firstDelivery),
            Handler.Record.Understood(id = "m-3", message = RatingsChanged(7), delivery = firstDelivery),
            Handler.Record.Understood(id = "m-4", message = MatchEnded(7, 31), delivery = firstDelivery),
            Handler.Record
                .Understood(
                  id = "m-5",
                  message = TournamentRoundCheck(gameId = 7, tournamentId = 3, checkedAt = 1760000000000L),
                  delivery = firstDelivery
                )
          )
        )
    }

    test("a body that is not a match's ending is unreadable, and one without an id is skipped") {
        val records = Handler.records(sqsEvent("m-1" -> "not json", "m-2" -> """{"gameId":"seven"}"""))
        assertEquals(records.map(_.getClass.getSimpleName), Seq("Unreadable", "Unreadable"))
        assertEquals(Handler.records("""{"Records":[{"body":"{}"}]}"""), Nil)
    }

    test("the messages to deliver again are named in the partial-batch response") {
        assertEquals(
          ujson.read(Handler.response(Seq("m-2"))),
          ujson.Obj("batchItemFailures" -> ujson.Arr(ujson.Obj("itemIdentifier" -> "m-2")))
        )
        assertEquals(ujson.read(Handler.response(Nil)), ujson.Obj("batchItemFailures" -> ujson.Arr()))
    }

    test("a message's receipt handle and receive count are read, and a missing count is a first delivery") {
        val event = ujson.write(
          ujson.Obj(
            "Records" -> ujson.Arr(
              ujson.Obj(
                "messageId" -> "m-1",
                "receiptHandle" -> "handle-1",
                "body" -> "not json",
                "attributes" -> ujson.Obj("ApproximateReceiveCount" -> "4")
              ),
              ujson.Obj("messageId" -> "m-2", "receiptHandle" -> "handle-2", "body" -> "not json")
            )
          )
        )
        assertEquals(
          Handler.records(event).map(_.delivery),
          Seq(
            Handler.Delivery(receiptHandle = "handle-1", receiveCount = 4),
            Handler.Delivery(receiptHandle = "handle-2", receiveCount = 1)
          )
        )
    }

    test("a failed message waits a minute, then twice as long each time, never more than the queue's ninety minutes") {
        assertEquals((1 to 9).map(n => Handler.backoff(n).toMinutes), Seq(1L, 2L, 4L, 8L, 16L, 32L, 64L, 90L, 90L))
        assertEquals(Handler.backoff(0), Duration.ofMinutes(1))
        assertEquals(Handler.backoff(1000), Duration.ofMinutes(90))
    }
}
