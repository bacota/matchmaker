package com.vivi.matchmaker.ui

import munit.FunSuite

/** Reading a claim out of an ID token.
  *
  * Worth testing because the encoding is the part that is easy to get wrong and quiet when it is: a JWT payload is
  * base64url with the padding dropped, and a decoder that assumes standard base64 fails only on the tokens whose
  * payload length happens to need it — which is most of them, but not the short one someone tries by hand.
  */
class AuthClaimsSpec extends FunSuite {

    /** A token as Cognito issues one: three dot-separated parts, of which only the payload is read. The signature is
      * not checked here and is not checked in `Auth` either — the gateway is what decides whether a token is good.
      */
    private def token(payload: String): String = {
        val encoded = java.util.Base64.getUrlEncoder.withoutPadding.encodeToString(payload.getBytes("UTF-8"))
        s"header.$encoded.signature"
    }

    test("the email claim is read back out of a token") {
        val jwt = token("""{"sub":"s-1","email":"alice@example.com","email_verified":true,"exp":1893456000}""")
        assertEquals(Auth.claimOf(jwt, "email"), Some("alice@example.com"))
    }

    // A payload whose length is not a multiple of three encodes to base64 needing padding, which
    // base64url drops. Decoding has to cope, so one of these is deliberately of that shape.
    test("a payload that would need base64 padding still decodes") {
        val jwt = token("""{"email":"bo@x.io"}""")
        assertEquals(Auth.claimOf(jwt, "email"), Some("bo@x.io"))
    }

    test("a claim the token does not carry is absent, not empty") {
        val jwt = token("""{"sub":"s-1","exp":1893456000}""")
        assertEquals(Auth.claimOf(jwt, "email"), None)
    }

    // Rendering `["a","b"]` into "You sign in as ..." is worse than rendering nothing at all.
    test("a claim that is not a string is not stringified") {
        val jwt = token("""{"email":["a@x.io","b@x.io"],"email_verified":true}""")
        assertEquals(Auth.claimOf(jwt, "email"), None)
        assertEquals(Auth.claimOf(jwt, "email_verified"), None)
    }

    test("a token that is not a token yields nothing rather than throwing") {
        assertEquals(Auth.claimOf("not-a-jwt", "email"), None)
        assertEquals(Auth.claimOf("", "email"), None)
        assertEquals(Auth.claimOf("header.@@@.signature", "email"), None)
    }

    // Whether an account exists only through Google: a user Cognito made at a Google sign-in is named for the
    // provider and the Google user id, and its `identities` names the same pair.
    private val googleIdentity =
        """[{"userId":"1234567890","providerName":"Google","providerType":"Google","issuer":null,"primary":"true","dateCreated":"1700000000000"}]"""

    test("a native account is not external-only") {
        val jwt = token("""{"sub":"s-1","cognito:username":"0f8e-uuid","email":"a@x.io"}""")
        assert(!Auth.isExternalOnly(jwt))
    }

    test("a Google-only account is external-only, whatever the case of the username's prefix") {
        List("google_1234567890", "Google_1234567890").foreach { username =>
            val jwt = token(s"""{"sub":"s-2","cognito:username":"$username","identities":$googleIdentity}""")
            assert(Auth.isExternalOnly(jwt), username)
        }
    }

    test("identities given as a string holding the array are read the same") {
        val quoted = ujson.write(ujson.Str(googleIdentity))
        val jwt = token(s"""{"sub":"s-2","cognito:username":"google_1234567890","identities":$quoted}""")
        assert(Auth.isExternalOnly(jwt))
    }

    test("an account linked to Google keeps its own username and is not external-only") {
        val jwt = token(s"""{"sub":"s-3","cognito:username":"0f8e-uuid","identities":$googleIdentity}""")
        assert(!Auth.isExternalOnly(jwt))
    }

    test("a missing or malformed identities claim is not external-only") {
        List(
          """{"cognito:username":"google_1234567890"}""",
          """{"cognito:username":"google_1234567890","identities":"not json"}""",
          """{"cognito:username":"google_1234567890","identities":{"userId":"1234567890"}}""",
          """{"cognito:username":"google_1234567890","identities":[{"providerName":"Google","userId":1234567890}]}""",
          """{"cognito:username":"google_1234567890","identities":[7]}"""
        ).foreach(payload => assert(!Auth.isExternalOnly(token(payload)), payload))
        assert(!Auth.isExternalOnly("not-a-jwt"))
    }

    // What the account panel offers follows from this: with no ID token yet, as in a tab resumed from the kept
    // session before its first refresh, it cannot tell, and offers neither form.
    test("a session's account is unknown with no ID token, and otherwise native or Google-only as the token says") {
        val native = token("""{"sub":"s-1","cognito:username":"0f8e-uuid"}""")
        val google = token(s"""{"sub":"s-2","cognito:username":"google_1234567890","identities":$googleIdentity}""")
        assertEquals(Auth.accountOf(None), AccountKind.Unknown)
        assertEquals(Auth.accountOf(Some(native)), AccountKind.Native)
        assertEquals(Auth.accountOf(Some(google)), AccountKind.ExternalOnly)
    }

    // The authorize query every hosted round trip sends: PKCE, state, and the scope that lets the account panel work.
    test("the hosted query asks for the admin scope and adds what it is given, after the rest") {
        val query = Auth.hostedQuery(
          clientId = "client",
          redirectUri = "https://ui.example/",
          challenge = "chal",
          state = "st",
          extra = List("identity_provider" -> "Google")
        )
        assertEquals(query.toMap.get("scope"), Some("openid email profile aws.cognito.signin.user.admin"))
        assertEquals(query.toMap.get("code_challenge"), Some("chal"))
        assertEquals(query.toMap.get("code_challenge_method"), Some("S256"))
        assertEquals(query.toMap.get("state"), Some("st"))
        assertEquals(query.last, "identity_provider" -> "Google")
        val plain = Auth.hostedQuery(
          clientId = "client",
          redirectUri = "https://ui.example/",
          challenge = "chal",
          state = "st",
          extra = Nil
        )
        assert(!plain.toMap.contains("identity_provider"))
    }

    test("a cancel at Google is told apart from a failure") {
        assert(Auth.isCancelled("access_denied"))
        assert(!Auth.isCancelled("invalid_request"))
    }

    test("origin_jti, which names the sign-in for the sign-out broadcast, is read from a token") {
        assertEquals(Auth.claimOf(token("""{"sub":"s-1","origin_jti":"o-1"}"""), "origin_jti"), Some("o-1"))
        assertEquals(Auth.claimOf(token("""{"sub":"s-1"}"""), "origin_jti"), None)
    }
}
