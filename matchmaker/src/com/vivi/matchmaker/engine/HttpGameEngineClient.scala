package com.vivi.matchmaker.engine

import cats.effect.IO
import com.vivi.matchmaker.auth.ApiKeys
import upickle.default.{read, write}
import java.net.{URI, URLEncoder}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets
import java.time.{Duration, Instant}
import EngineJson.given

/** The real client: JSON over HTTPS, authenticated with the engine's API key.
  *
  * `java.net.http` rather than a library, because this module is deployed as a Lambda whose cold start is proportional
  * to the size of its jar, and the JDK's own client costs nothing to add.
  *
  * Each call is given the key to present: the stored key of the game it is about, which the caller reads with the game.
  * A call with no key is made without one, which is what makes a local stub engine work with no setup at all; a
  * *deployed* engine would answer 401, so the missing key is reported here instead, where what is actually missing can
  * be said.
  *
  * Creating a game is given longer than the other calls: it is the call most likely to land on an engine that has been
  * idle, and a cold engine has been seen to take nine seconds to make a game, which with the connection's own setup ran
  * past ten. An answer lost that way costs a retry, though the engine made the game. Twenty-five seconds stays under
  * API Gateway's 29-second limit on the API function, which creates a challenge's game while its caller waits.
  */
class HttpGameEngineClient(
    timeout: Duration = Duration.ofSeconds(10),
    createTimeout: Duration = Duration.ofSeconds(25),
    httpClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
) extends GameEngineClient {

    def createGame(gameUrl: String, apiKey: Option[String], request: CreateGameRequest): IO[CreateGameResponse] =
        send(method = "POST", url = gameUrl, key = apiKey, body = Some(write(request)), within = createTimeout)
            .map(parse[CreateGameResponse](gameUrl, _))

    def status(statusUrl: String, apiKey: Option[String], since: Option[Instant] = None): IO[GameStatusResponse] = {
        val url = withSince(statusUrl, since)
        send(method = "GET", url = url, key = apiKey, body = None).map(parse[GameStatusResponse](url, _))
    }

    override def cancel(cancelUrl: String, apiKey: Option[String]): IO[Unit] =
        send(method = "POST", url = cancelUrl, key = apiKey, body = Some("{}")).void

    override def forfeit(forfeitUrl: String, apiKey: Option[String], request: ForfeitRequest): IO[Unit] =
        send(method = "POST", url = forfeitUrl, key = apiKey, body = Some(write(request))).void

    /* `since` goes on the query string rather than in a body, because this is a GET and the engine
     * is free to ignore it: one that does not report turns answers the same either way. Appended
     * with the right separator, since the status url is the engine's own and may already carry a
     * query of its own. */
    private def withSince(statusUrl: String, since: Option[Instant]): String =
        since.fold(statusUrl) { at =>
            val separator = if (statusUrl.contains("?")) "&" else "?"
            val encoded = URLEncoder.encode(at.toString, StandardCharsets.UTF_8)
            s"$statusUrl${separator}since=$encoded"
        }

    private def parse[A: upickle.default.Reader](url: String, body: String): A =
        try read[A](body)
        catch {
            case e: Exception =>
                throw GameEngineError(s"unreadable response from game engine at $url: ${e.getMessage}", e)
        }

    private def send(
        method: String,
        url: String,
        key: Option[String],
        body: Option[String],
        within: Duration = timeout
    ): IO[String] =
        IO(URI.create(url)).flatMap { uri =>
            val host = Option(uri.getHost).getOrElse("")

            val headers =
                body.map(_ => "content-type" -> "application/json").toMap ++ key.map(ApiKeys.Header -> _)

            val builder = HttpRequest.newBuilder(uri).timeout(within)
            headers.foreach((name, value) => builder.header(name, value))

            val request = body match {
                case Some(payload) => builder.method(method, HttpRequest.BodyPublishers.ofString(payload)).build()
                case None          => builder.method(method, HttpRequest.BodyPublishers.noBody()).build()
            }

            // A deployed engine refuses a keyless call with a 401 that names no cause, and sending one
            // is never going to work. The check is on the host rather than on the key in general
            // because a keyless call to a local stub engine is legitimate — that is the whole reason
            // the key is optional.
            val mustBeKeyed = host.endsWith(".amazonaws.com")

            IO.raiseWhen(mustBeKeyed && key.isEmpty)(
              GameEngineError(
                s"$method $url has no API key: its game has none stored. Set it on the game's admin form; " +
                    "a deployed game engine answers an unauthenticated request with 401."
              )
            ) *>
                IO.blocking(httpClient.send(request, HttpResponse.BodyHandlers.ofString()))
                    .handleErrorWith(e => IO.raiseError(GameEngineError(s"$method $url failed: ${e.getMessage}", e)))
                    .flatMap { response =>
                        if (response.statusCode >= 200 && response.statusCode < 300) IO.pure(response.body)
                        else
                            // Whether a key was sent is the first thing anyone asks of a 401 or 403, and the
                            // answer is not otherwise recoverable from the response. The key itself is of
                            // course not logged.
                            IO.raiseError(
                              GameEngineError(
                                s"$method $url returned ${response.statusCode}: ${response.body} " +
                                    s"(request was ${
                                            if (key.isEmpty) "unauthenticated" else s"sent with the API key for $host"
                                        })"
                              )
                            )
                    }
        }
}
