package com.vivi.engine

import munit.FunSuite

/** Every page an engine serves ends with the link to matchmaker's privacy policy, when there is one to link to. */
class PageFooterSpec extends FunSuite {

    private val page = "<!doctype html>\n<html>\n<body>\n<main>board</main>\n</body>\n</html>\n"
    private val url = "https://matchmaker.example.com/privacy.html"

    test("the link goes just before the closing body tag") {
        val footed = PageFooter.added(page = page, privacyPolicyUrl = Some(url))
        val link = s"""<a href="$url">${Buttons.page.privacy}</a>"""
        assert(footed.contains(link), footed)
        assert(footed.indexOf("</main>") < footed.indexOf(link))
        assert(footed.indexOf(link) < footed.indexOf("</body>"))
        assert(footed.endsWith("</body>\n</html>\n"))
    }

    test("with no policy configured the page is left as it is") {
        assertEquals(PageFooter.added(page = page, privacyPolicyUrl = None), page)
    }

    test("a body without a closing tag is left as it is rather than given a footer outside it") {
        val fragment = "<p>no body here</p>"
        assertEquals(PageFooter.added(page = fragment, privacyPolicyUrl = Some(url)), fragment)
    }

    test("the url is escaped into the attribute") {
        val footed = PageFooter.added(page = page, privacyPolicyUrl = Some("https://x.test/p?a=1&b=\"2\""))
        assert(footed.contains("""href="https://x.test/p?a=1&amp;b=&quot;2&quot;""""), footed)
    }

    test("PRIVACY_POLICY_URL is read trimmed, and blank is none") {
        assertEquals(EngineConfig.privacyPolicyUrl(Map("PRIVACY_POLICY_URL" -> s" $url ").get), Some(url))
        assertEquals(EngineConfig.privacyPolicyUrl(Map("PRIVACY_POLICY_URL" -> " ").get), None)
        assertEquals(EngineConfig.privacyPolicyUrl(Map.empty[String, String].get), None)
    }
}
