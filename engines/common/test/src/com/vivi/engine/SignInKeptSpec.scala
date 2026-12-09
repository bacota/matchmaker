package com.vivi.engine

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import munit.FunSuite

/** "Keep me signed in" on a play page — `kept` in [[SignIn.authScript]], and the form's box in [[SignIn.signInScript]]
  * (design/keep-signed-in-plan.md). Matchmaker's own copy of the rules is `KeptSessionSpec` in the UI's tests.
  *
  * The page's own script, run in Node as [[SignInHandOffSpec]] runs it, with `sessionStorage`, `localStorage` and the
  * window's `storage` event stood in for. What is checked is what a mistake would quietly do: a tab that does not
  * resume, a handed session kept on a browser it was never asked to be kept on, a sign-out that leaves a session behind
  * or does not reach the other tabs, a tab signed out by somebody else's sign-out, or a refused `localStorage` that
  * breaks signing in.
  */
class SignInKeptSpec extends FunSuite {

    private val signIn = new SignIn("hilo")
    private val prefix = "hilo"
    private val TokenKey = s"$prefix.idToken"
    private val RefreshKey = s"$prefix.refreshToken"
    private val KeptKey = s"$prefix.keptRefreshToken"
    private val SignedOutKey = s"$prefix.signedOut"

    private val login = LoginConfig(
      hostedLoginUrl = "https://auth.example.com",
      clientId = "client",
      redirectUri = "https://engine.example.com/auth/callback",
      region = "us-west-2"
    )

    /** An unsigned ID token with these claims, good until 2100. */
    private def idToken(claims: String): String = {
        val encoded =
            java.util.Base64.getUrlEncoder.withoutPadding
                .encodeToString(s"""{"exp":4102444800,$claims}""".getBytes(UTF_8))
        s"h.$encoded.s"
    }

    /** What the page left: both storages, every `localStorage` write (a broadcast is set and removed at once), whether
      * it reloaded, the form's drawn markup, and its calls to Cognito.
      */
    private case class After(
        tab: Map[String, String],
        browser: Map[String, String],
        browserWrites: Seq[(String, String)],
        isReloaded: Boolean,
        form: String,
        calls: Seq[Call]
    )

    /** One call the page made to the Cognito user pools API: the operation, and what it sent. */
    private case class Call(operation: String, body: ujson.Value)

    /** Loads the page's scripts, sign-in form included, with `tab` and `browser` already stored, then runs `then`
      * (JavaScript, awaited). `isBrowserRefused` makes every touch of `localStorage` throw. `fire(key, value)` in
      * `then` delivers a `storage` event from another tab; `handOff` (a JavaScript expression) puts `#handoff=` in the
      * address and is what the engine answers with.
      */
    private def load(
        tab: Map[String, String] = Map.empty,
        browser: Map[String, String] = Map.empty,
        isBrowserRefused: Boolean = false,
        isSignOutPressed: Boolean = false,
        handOff: Option[String] = None,
        `then`: String = ""
    ): After = {
        def mapOf(values: Map[String, String]) = ujson.write(ujson.Obj.from(values.view.mapValues(ujson.Str(_))))
        val program =
            s"""const tabStore = new Map(Object.entries(${mapOf(tab)}));
const browserStore = new Map(Object.entries(${mapOf(browser)}));
const browserWrites = [];
globalThis.sessionStorage = {
  getItem: k => tabStore.has(k) ? tabStore.get(k) : null,
  setItem: (k, v) => tabStore.set(k, String(v)),
  removeItem: k => tabStore.delete(k)
};
const refused = () => { throw new Error("storage refused"); };
globalThis.localStorage = $isBrowserRefused ? { getItem: refused, setItem: refused, removeItem: refused } : {
  getItem: k => browserStore.has(k) ? browserStore.get(k) : null,
  setItem: (k, v) => { browserStore.set(k, String(v)); browserWrites.push([k, String(v)]); },
  removeItem: k => browserStore.delete(k)
};
const windowListeners = {};
globalThis.addEventListener = (type, f) => { windowListeners[type] = f; };
const fire = (key, newValue) => windowListeners.storage({ key, newValue });
let reloaded = false;
const handOff = ${handOff.getOrElse("null")};
const calls = [];
globalThis.fetch = (url, init) => {
  const target = init && init.headers && init.headers["x-amz-target"];
  if (target) calls.push({ target: target.substring(target.lastIndexOf(".") + 1), body: JSON.parse(init.body) });
  return handOff === null ? Promise.reject(new TypeError("no answer"))
    : Promise.resolve({ ok: true, json: () => Promise.resolve(handOff) });
};
globalThis.confirm = () => true;
globalThis.location = { hash: handOff === null ? "" : "#handoff=c0de", pathname: "/matches/m-1/play", search: "",
  href: "", reload: () => { reloaded = true; } };
globalThis.history = { state: null, replaceState: () => {} };
const listeners = {};
const control = () => ({ addEventListener: () => {}, focus: () => {}, value: "", checked: false });
const elements = {
  "signed-in-as": { hidden: true },
  "signed-in-who": { textContent: "" },
  "sign-out": { addEventListener: (type, f) => { listeners[type] = f; } },
  "signin": { innerHTML: "", dataset: {}, contains: () => false, querySelector: () => control() }
};
globalThis.document = { activeElement: null, readyState: "loading", getElementById: id => elements[id] || control() };
${HtmlText.escapeScript}
${signIn.authScript(Some(login))}
${signIn.signInScript}
function signedIn() {}
const signingOut = $isSignOutPressed ? listeners.click() : null;
(async () => {
  while (handingOff) await handingOff;
  if (signingOut) await signingOut;
  ${`then`}
  console.log(JSON.stringify({ tab: Object.fromEntries(tabStore), browser: Object.fromEntries(browserStore),
    browserWrites, reloaded, form: elements.signin.innerHTML, calls }));
})();
"""
        val file = Files.createTempFile("signin-kept", ".js")
        try {
            Files.writeString(file, program, UTF_8)
            val process =
                try new ProcessBuilder("node", file.toString).redirectErrorStream(true).start()
                catch {
                    case e: java.io.IOException =>
                        fail(s"these tests run the page's script in Node, which is not on the PATH: ${e.getMessage}")
                }
            val output = new String(process.getInputStream.readAllBytes(), UTF_8)
            assertEquals(process.waitFor(), 0, output)
            val json = ujson.read(output)
            After(
              tab = json("tab").obj.view.mapValues(_.str).toMap,
              browser = json("browser").obj.view.mapValues(_.str).toMap,
              browserWrites = json("browserWrites").arr.toSeq.map(w => (w(0).str, w(1).str)),
              isReloaded = json("reloaded").bool,
              form = json("form").str,
              calls = json("calls").arr.toSeq.map(c => Call(operation = c("target").str, body = c("body")))
            )
        } finally Files.deleteIfExists(file)
    }

    test("a tab with no session starts from the kept one") {
        val after = load(browser = Map(KeptKey -> "kept"))
        assertEquals(after.tab.get(RefreshKey), Some("kept"))
    }

    test("a tab with a session of its own keeps it") {
        val after = load(tab = Map(RefreshKey -> "mine"), browser = Map(KeptKey -> "kept"))
        assertEquals(after.tab.get(RefreshKey), Some("mine"))
    }

    test("a handed session is stored, and never kept, whatever the browser keeps") {
        val handed = idToken(""""sub":"s-2"""")
        val after = load(
          browser = Map(KeptKey -> "kept"),
          handOff = Some(s"""{ idToken: "$handed", refreshToken: "handed-rt" }""")
        )
        assertEquals(after.tab.get(TokenKey), Some(handed))
        assertEquals(after.tab.get(RefreshKey), Some("handed-rt"))
        assertEquals(after.browser.get(KeptKey), Some("kept"))
        assert(!after.browserWrites.exists(_._2 == "handed-rt"), after.browserWrites.toString)
    }

    test("a tab opened by a hand-off does not start from the kept session, so a failed one leaves it signed out") {
        val after = load(browser = Map(KeptKey -> "someone-elses"), handOff = Some("{}"))
        assertEquals(after.tab, Map.empty[String, String])
        assertEquals(after.browser.get(KeptKey), Some("someone-elses"))
        assert(after.form.contains("""class="problem""""), after.form)
    }

    test("a ticked sign-in on the form keeps its token, and the box is unticked after") {
        val after = load(`then` = s"""signInKeep = true; succeed({ idToken: "${idToken(
              """"sub":"s""""
            )}", refreshToken: "rt" });""")
        assertEquals(after.browser.get(KeptKey), Some("rt"))
        assert(!after.form.contains("checked"), after.form)
    }

    test("an unticked sign-in forgets what was kept, another account's included") {
        val after = load(
          browser = Map(KeptKey -> "someone-else"),
          `then` = s"""succeed({ idToken: "${idToken(""""sub":"s"""")}", refreshToken: "rt" });"""
        )
        assertEquals(after.browser.get(KeptKey), None)
    }

    private val hour = 60 * 60 * 1000L

    /** The record of sign-outs a page keeps, naming each `origin` as signed out `ago` milliseconds before now. */
    private def record(signOuts: (String, Long)*): String = {
        val now = System.currentTimeMillis()
        ujson.write(
          ujson.Arr.from(signOuts.map((origin, ago) => ujson.Obj("origin" -> origin, "at" -> (now - ago).toDouble)))
        )
    }

    /** `text` as a JavaScript string literal. */
    private def js(text: String): String = ujson.write(ujson.Str(text))

    private def origins(record: Option[String]): Seq[String] =
        record.toSeq.flatMap(r => ujson.read(r).arr.toSeq.map(_("origin").str))

    /** Cognito answering every call with a refresh's tokens, `issued` as the new ID token. */
    private def refreshAnswering(issued: String): String =
        s"""globalThis.fetch = () => Promise.resolve({ ok: true,
              text: async () => JSON.stringify({ AuthenticationResult: { IdToken: "$issued" } }) });"""

    test("Sign out forgets the kept session and records the sign-in that ended, which tells the other tabs") {
        val after = load(
          tab = Map(TokenKey -> idToken(""""sub":"s","origin_jti":"o-1""""), RefreshKey -> "rt"),
          browser = Map(KeptKey -> "rt", SignedOutKey -> record("o-0" -> hour, "o-old" -> 25 * hour)),
          isSignOutPressed = true
        )
        assertEquals(after.browser.get(KeptKey), None)
        // A day's sign-outs, this one last; the older one is dropped.
        assertEquals(origins(after.browser.get(SignedOutKey)), Seq("o-0", "o-1"))
        assertEquals(after.tab.get(TokenKey), None)
        assert(after.isReloaded)
    }

    test("the record of sign-outs holds the last 20") {
        val after = load(
          tab = Map(TokenKey -> idToken(""""sub":"s","origin_jti":"o-new""""), RefreshKey -> "rt"),
          browser = Map(SignedOutKey -> record((1 to 25).map(n => s"o-$n" -> (25 - n) * 1000L)*)),
          isSignOutPressed = true
        )
        val held = origins(after.browser.get(SignedOutKey))
        assertEquals(held.size, 20)
        assertEquals(held.last, "o-new")
        assertEquals(held.head, "o-7")
    }

    test("a refresh that brings tokens of a sign-in signed out in another tab ends the session instead") {
        val after = load(
          browser = Map(KeptKey -> "kept", SignedOutKey -> record("o-1" -> 1000L)),
          `then` = refreshAnswering(idToken(""""sub":"s","origin_jti":"o-1"""")) + "await freshIdToken();"
        )
        assertEquals(after.tab, Map.empty[String, String])
        assert(after.form.contains(ErrorText.signIn.ended), after.form)
    }

    test("a refresh that brings tokens of another sign-in stores them") {
        val issued = idToken(""""sub":"s","origin_jti":"o-2"""")
        val after = load(
          browser = Map(KeptKey -> "kept", SignedOutKey -> record("o-1" -> 1000L)),
          `then` = refreshAnswering(issued) + "await freshIdToken();"
        )
        assertEquals(after.tab.get(TokenKey), Some(issued))
        assert(!after.form.contains(ErrorText.signIn.ended), after.form)
    }

    test("a tab holding a token of a sign-in signed out in another tab ends its session at its next request") {
        val after = load(
          tab = Map(TokenKey -> idToken(""""sub":"s","origin_jti":"o-1""""), RefreshKey -> "rt"),
          browser = Map(SignedOutKey -> record("o-1" -> 1000L)),
          `then` = """if (await freshIdToken() !== null) throw new Error("a token was handed out");"""
        )
        assertEquals(after.tab, Map.empty[String, String])
        // Said above the form: otherwise a tab handed a sign-in already signed out shows it with no reason.
        assert(after.form.contains(ErrorText.signIn.ended), after.form)
    }

    test("a sign-out older than a day no longer ends a session") {
        val token = idToken(""""sub":"s","origin_jti":"o-1"""")
        val after = load(
          tab = Map(TokenKey -> token, RefreshKey -> "rt"),
          browser = Map(SignedOutKey -> record("o-1" -> 25 * hour)),
          `then` = "await freshIdToken();"
        )
        assertEquals(after.tab.get(TokenKey), Some(token))
    }

    test("Sign out revokes the refresh token at Cognito, and reloads even when Cognito does not answer") {
        val after = load(
          tab = Map(TokenKey -> idToken(""""sub":"s","origin_jti":"o-1""""), RefreshKey -> "rt"),
          isSignOutPressed = true
        )
        assertEquals(
          after.calls,
          Seq(Call(operation = "RevokeToken", body = ujson.Obj("Token" -> "rt", "ClientId" -> "client")))
        )
        assert(after.isReloaded)
    }

    test("Sign out of a tab resumed from the kept token, with no ID token yet, revokes that token") {
        val after = load(browser = Map(KeptKey -> "kept"), isSignOutPressed = true)
        assertEquals(after.calls.map(c => (c.operation, c.body("Token").str)), Seq("RevokeToken" -> "kept"))
        assertEquals(after.browser.get(KeptKey), None)
        assert(after.isReloaded)
    }

    test("a sign-out of this tab's own sign-in elsewhere clears it and reloads") {
        val after = load(
          tab = Map(TokenKey -> idToken(""""sub":"s","origin_jti":"o-1""""), RefreshKey -> "rt"),
          `then` = s"""fire("$SignedOutKey", ${js(record("o-0" -> 1000L, "o-1" -> 0L))});"""
        )
        assertEquals(after.tab.get(TokenKey), None)
        assertEquals(after.tab.get(RefreshKey), None)
        assert(after.isReloaded)
    }

    test("another sign-in's sign-out, a removal, another key or an unreadable record does nothing") {
        val after = load(
          tab = Map(TokenKey -> idToken(""""sub":"s","origin_jti":"o-1""""), RefreshKey -> "rt"),
          `then` = s"""fire("$SignedOutKey", ${js(record("o-2" -> 0L))}); fire("$SignedOutKey", null);
            fire("$KeptKey", ${js(record("o-1" -> 0L))}); fire("$SignedOutKey", "o-1");"""
        )
        assertEquals(after.tab.get(RefreshKey), Some("rt"))
        assert(!after.isReloaded)
    }

    test("a refused localStorage leaves signing in working") {
        val token = idToken(""""sub":"s"""")
        val after = load(
          isBrowserRefused = true,
          `then` = s"""signInKeep = true; succeed({ idToken: "$token", refreshToken: "rt" });"""
        )
        assertEquals(after.tab.get(TokenKey), Some(token))
        assertEquals(after.tab.get(RefreshKey), Some("rt"))
    }

    test("a refused localStorage leaves Sign out working") {
        val after = load(
          tab = Map(TokenKey -> idToken(""""sub":"s","origin_jti":"o-1""""), RefreshKey -> "rt"),
          isBrowserRefused = true,
          isSignOutPressed = true
        )
        assertEquals(after.tab.get(TokenKey), None)
        assert(after.isReloaded)
    }
}
