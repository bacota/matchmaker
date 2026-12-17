package com.vivi.engine

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets.UTF_8
import com.sun.net.httpserver.HttpServer
import munit.FunSuite
import com.vivi.matchmaker.{ErrorText => MatchmakerText}
import upickle.default.read
import Protocol.given

/** The one call an engine makes to matchmaker whose answer it reads: registering a character it has built. Served on a
  * loopback port, so the request really goes over HTTP.
  */
class HttpMatchmakerSpec extends FunSuite {

    private val request = Protocol.RegisterCharacterRequest(
      name = "Iron Mike",
      description = "a slugger",
      ownerExternalId = "sub-1",
      state = """{"strength":9}"""
    )

    /** What the server saw: method, path, the API key header and the body. */
    private case class Seen(method: String, path: String, apiKey: Option[String], body: String)

    private def withMatchmaker(status: Int, answer: String)(f: (HttpMatchmaker, String, () => Option[Seen]) => Unit) = {
        @volatile var seen: Option[Seen] = None
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext(
          "/",
          exchange => {
              val body = String(exchange.getRequestBody.readAllBytes(), UTF_8)
              seen = Some(
                Seen(
                  method = exchange.getRequestMethod,
                  path = exchange.getRequestURI.getPath,
                  apiKey = Option(exchange.getRequestHeaders.getFirst("x-api-key")),
                  body = body
                )
              )
              val bytes = answer.getBytes(UTF_8)
              exchange.sendResponseHeaders(status, bytes.length.toLong)
              exchange.getResponseBody.write(bytes)
              exchange.close()
          }
        )
        server.start()
        try
            f(
              HttpMatchmaker(
                http = SignedHttp(credentials = None, region = "us-east-1"),
                apiKey = Some("the-key"),
                externalId = None
              ),
              s"http://127.0.0.1:${server.getAddress.getPort}/",
              () => seen
            )
        finally server.stop(0)
    }

    test("a registered character is posted to /characters with the key, and answered with matchmaker's id") {
        val character =
            """{"characterId":42,"gameId":3,"name":"Iron Mike","description":"a slugger","state":"{}","playerId":7}"""
        withMatchmaker(201, character) { (matchmaker, url, seen) =>
            assertEquals(matchmaker.registerCharacter(url, request), 42L)
            val s = seen().get
            assertEquals((s.method, s.path, s.apiKey), ("POST", "/characters", Some("the-key")))
            assertEquals(read[Protocol.RegisterCharacterRequest](s.body), request)
        }
    }

    test("matchmaker turning the character down is a refusal carrying its reason") {
        withMatchmaker(404, """{"error":"no player with externalId 'sub-1'"}""") { (matchmaker, url, _) =>
            val refusal = intercept[MatchmakerRefusal](matchmaker.registerCharacter(url, request))
            assertEquals(refusal, MatchmakerRefusal(404, "no player with externalId 'sub-1'"))
        }
    }

    test("matchmaker failing is not a refusal: nothing was decided about the character") {
        withMatchmaker(500, ujson.Obj("error" -> MatchmakerText.request.internal).render()) { (matchmaker, url, _) =>
            intercept[AwsError](matchmaker.registerCharacter(url, request))
        }
    }

    test("a player's characters are asked for by owner, encoded, and read from matchmaker's characters") {
        val listed =
            """[{"characterId":5,"gameId":3,"name":"Iron Mike","description":"d","state":"{}","playerId":7}]"""
        withMatchmaker(200, listed) { (matchmaker, url, seen) =>
            assertEquals(
              matchmaker.listCharacters(url, "sub 1+x"),
              List(Protocol.OwnedCharacter(characterId = 5L, name = "Iron Mike", description = "d", state = "{}"))
            )
            val s = seen().get
            assertEquals((s.method, s.path, s.apiKey), ("GET", "/characters", Some("the-key")))
        }
    }

    test("an edit is put to the character, a transfer to its owner, and a character not the owner's is refused") {
        withMatchmaker(200, "{}") { (matchmaker, url, seen) =>
            val edit =
                Protocol.EditCharacterRequest(name = "Kid Dynamite", description = "fast", ownerExternalId = "sub-1")
            matchmaker.editCharacter(matchmakerUrl = url, characterId = 5L, request = edit)
            val s = seen().get
            assertEquals((s.method, s.path), ("PUT", "/characters/5"))
            assertEquals(read[Protocol.EditCharacterRequest](s.body), edit)
        }
        withMatchmaker(200, "{}") { (matchmaker, url, seen) =>
            val transfer = Protocol.TransferCharacterRequest("bob", "sub-1")
            matchmaker.transferCharacter(matchmakerUrl = url, characterId = 5L, request = transfer)
            val s = seen().get
            assertEquals((s.method, s.path), ("PUT", "/characters/5/owner"))
            assertEquals(read[Protocol.TransferCharacterRequest](s.body), transfer)
        }
        withMatchmaker(404, """{"error":"no character with id 5"}""") { (matchmaker, url, _) =>
            val refusal = intercept[MatchmakerRefusal](
              matchmaker.editCharacter(
                matchmakerUrl = url,
                characterId = 5L,
                request = Protocol.EditCharacterRequest(name = "x", description = "", ownerExternalId = "sub-2")
              )
            )
            assertEquals(refusal.status, 404)
        }
    }

    test("a configuration is put to /configurations with the key, and a refusal carries matchmaker's reason") {
        withMatchmaker(204, "") { (matchmaker, url, seen) =>
            matchmaker.storeConfiguration(matchmakerUrl = url, playerExternalId = "sub-1", configuration = "{\"a\":1}")
            val s = seen().get
            assertEquals((s.method, s.path, s.apiKey), ("PUT", "/configurations", Some("the-key")))
            assertEquals(
              read[Protocol.StoreConfigurationRequest](s.body),
              Protocol.StoreConfigurationRequest(playerExternalId = "sub-1", configuration = "{\"a\":1}")
            )
        }
        withMatchmaker(404, ujson.Obj("error" -> MatchmakerText.player.notFound).render()) { (matchmaker, url, _) =>
            val refusal = intercept[MatchmakerRefusal](
              matchmaker.storeConfiguration(matchmakerUrl = url, playerExternalId = "sub-2", configuration = "")
            )
            assertEquals(refusal, MatchmakerRefusal(404, MatchmakerText.player.notFound))
        }
    }

    test("a configuration is read by player, encoded, and none stored is None") {
        withMatchmaker(200, """{"configuration":"{\"a\":1}"}""") { (matchmaker, url, seen) =>
            assertEquals(matchmaker.readConfiguration(url, "sub 1+x"), Some("{\"a\":1}"))
            val s = seen().get
            assertEquals((s.method, s.path, s.apiKey), ("GET", "/configurations", Some("the-key")))
        }
        withMatchmaker(200, "{}") { (matchmaker, url, _) =>
            assertEquals(matchmaker.readConfiguration(url, "sub-1"), None)
        }
    }

    test("a sign-in code is redeemed at /handoffs/redeem with the key, and answered with the tokens") {
        withMatchmaker(200, """{"idToken":"id-1","refreshToken":"r-1"}""") { (matchmaker, url, seen) =>
            assertEquals(matchmaker.redeemHandOff(url, "c0de"), Some(Protocol.HandedOff("id-1", Some("r-1"))))
            assertEquals(
              seen().map(s => (s.method, s.path, s.apiKey)),
              Some(("POST", "/handoffs/redeem", Some("the-key")))
            )
            assertEquals(seen().map(s => ujson.read(s.body)), Some(ujson.Obj("code" -> "c0de")))
        }
    }

    test("a code matchmaker does not redeem is None, not a refusal") {
        withMatchmaker(404, ujson.Obj("error" -> MatchmakerText.handOff.unknown).render()) { (matchmaker, url, _) =>
            assertEquals(matchmaker.redeemHandOff(url, "spent"), None)
        }
    }

    test("matchmaker failing to redeem a code says nothing of the code") {
        withMatchmaker(500, """{"error":"boom"}""") { (matchmaker, url, _) =>
            val error = intercept[AwsError](matchmaker.redeemHandOff(url, "secret-code"))
            assert(!error.getMessage.contains("secret-code"), error.getMessage)
        }
    }
}
