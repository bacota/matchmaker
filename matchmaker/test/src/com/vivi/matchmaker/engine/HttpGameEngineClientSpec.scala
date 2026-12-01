package com.vivi.matchmaker.engine

import cats.effect.unsafe.implicits.global
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.charset.StandardCharsets
import munit.FunSuite
import com.vivi.matchmaker.auth.ApiKeys

/** What the client does about the API key, which is the difference between a call that works and a bare `401` with
  * nothing in it to act on.
  */
class HttpGameEngineClientSpec extends FunSuite {

    private val client = new HttpGameEngineClient(httpClient = HttpClient.newHttpClient())

    private val request = CreateGameRequest(
      matchId = "m1",
      gameName = "game",
      isPublic = false,
      parameters = Map.empty,
      settings = "{}",
      timeLimitSeconds = None,
      players = Nil,
      moveCallbackUrl = None,
      resultsCallbackUrl = None
    )

    test("a call to a deployed engine with no key is refused before it is sent") {
        val outcome = client
            .createGame(
              gameUrl = "https://abc123.execute-api.us-east-1.amazonaws.com/games",
              apiKey = None,
              request = request
            )
            .attempt
            .unsafeRunSync()

        val error = outcome.swap.getOrElse(fail("the unauthenticated call was not refused"))
        // The point of the message: the engine answers a keyless request with a 401 that names no
        // cause, so the cause has to be named here or it is named nowhere.
        assert(clue(error.getMessage).contains("no API key"))
        assert(error.getMessage.contains("admin form"))
        assert(clue(error.getMessage).contains("abc123.execute-api.us-east-1.amazonaws.com"))
    }

    test("a call to an engine that is not on AWS is made without a key, because a local stub needs none") {
        // Nothing is listening on this port; reaching a connection failure is what shows the request
        // was attempted rather than refused for want of a key.
        val outcome = client
            .createGame(gameUrl = "http://localhost:1/games", apiKey = None, request = request)
            .attempt
            .unsafeRunSync()

        val error = outcome.swap.getOrElse(fail("the call unexpectedly succeeded"))
        assert(!error.getMessage.contains("no API key"))
        assert(clue(error.getMessage).contains("failed"))
    }

    test("the key is never in the message of a failure") {
        val outcome = client
            .createGame(gameUrl = "http://localhost:1/games", apiKey = Some("s3cret"), request = request)
            .attempt
            .unsafeRunSync()

        val error = outcome.swap.getOrElse(fail("the call unexpectedly succeeded"))
        assert(!clue(error.getMessage).contains("s3cret"))
    }

    /** What one request to a local engine carried. */
    private case class Received(
        method: String,
        path: String,
        body: String,
        key: Option[String],
        contentType: Option[String]
    )

    /** A local engine answering every request with `status` and `body`, recording what it was sent, for the length of
      * `f`.
      */
    private def withEngine[A](status: Int, body: String)(f: (String, () => List[Received]) => A): A = {
        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        @volatile var received = List.empty[Received]
        server.createContext(
          "/",
          exchange => {
              val sent = String(exchange.getRequestBody.readAllBytes(), StandardCharsets.UTF_8)
              received = received :+ Received(
                method = exchange.getRequestMethod,
                path = exchange.getRequestURI.getPath,
                body = sent,
                key = Option(exchange.getRequestHeaders.getFirst(ApiKeys.Header)),
                contentType = Option(exchange.getRequestHeaders.getFirst("content-type"))
              )
              val bytes = body.getBytes(StandardCharsets.UTF_8)
              exchange.sendResponseHeaders(status, if (bytes.isEmpty) -1 else bytes.length.toLong)
              if (bytes.nonEmpty) exchange.getResponseBody.write(bytes)
              exchange.close()
          }
        )
        server.start()
        try f(s"http://localhost:${server.getAddress.getPort}", () => received)
        finally server.stop(0)
    }

    test("a forfeit is POSTed to the engine's forfeit url, naming the seats that lost, with the game's key") {
        withEngine(status = 204, body = "") { (base, received) =>
            client
                .forfeit(
                  forfeitUrl = s"$base/matches/m1/forfeit",
                  apiKey = Some("s3cret"),
                  request = ForfeitRequest(lost = List(11L, 12L))
                )
                .unsafeRunSync()
            assertEquals(
              received(),
              List(
                Received(
                  method = "POST",
                  path = "/matches/m1/forfeit",
                  body = """{"lost":[11,12]}""",
                  key = Some("s3cret"),
                  contentType = Some("application/json")
                )
              )
            )
        }
    }

    test("an engine that answers a forfeit 200 with a body is heard, as one that answers 204 is") {
        withEngine(status = 200, body = "{}") { (base, _) =>
            client.forfeit(forfeitUrl = s"$base/f", apiKey = None, request = ForfeitRequest(List(1L))).unsafeRunSync()
        }
    }

    test("an engine that refuses a forfeit fails the call") {
        withEngine(status = 404, body = """{"error":"no route"}""") { (base, _) =>
            val outcome =
                client
                    .forfeit(forfeitUrl = s"$base/f", apiKey = None, request = ForfeitRequest(List(1L)))
                    .attempt
                    .unsafeRunSync()
            assert(clue(outcome).isLeft)
        }
    }
}
