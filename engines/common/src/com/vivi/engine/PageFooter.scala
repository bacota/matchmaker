package com.vivi.engine

/** The link to matchmaker's privacy policy at the foot of every page an engine serves, as matchmaker's own UI has.
  *
  * The policy is a page of matchmaker's UI (`matchmaker/ui/privacy.html`), on another site than the engine's, so the
  * link is absolute: `PRIVACY_POLICY_URL`, which terraform sets from the UI's url. Without it, as locally, there is no
  * link.
  *
  * Added to a finished page rather than written into each game's: [[EngineRoutes]] puts it before `</body>` of every
  * page it serves, so a new game, or a new page of one, has it without saying so. It brings its own styles, scoped to
  * its own class, because each game's page has its own and none of them knows of this.
  */
object PageFooter {

    /** `page` with the footer before its closing `</body>`, or `page` as it is when there is no policy to link to or no
      * `</body>` to put it before.
      */
    def added(page: String, privacyPolicyUrl: Option[String]): String =
        privacyPolicyUrl match {
            case Some(url) =>
                val at = page.lastIndexOf("</body>")
                if (at < 0) page else page.substring(0, at) + html(url) + page.substring(at)
            case None => page
        }

    /* The play pages that centre their board in a full-height grid on the body would otherwise give the footer half
     * the height, pushing the board up: `1fr auto` keeps the board centred in nearly all of it and the footer at the
     * bottom. A body that is not a grid ignores it. */
    private def html(url: String): String =
        s"""<footer class="privacy-footer"><a href="${HtmlText.escape(url)}">${HtmlText.escape(
              Buttons.page.privacy
            )}</a></footer>
<style>
  body:has(> .privacy-footer) { grid-template-rows: 1fr auto; }
  .privacy-footer { text-align: center; font-size: 0.875rem; padding: 1.5rem 1rem 1rem; }
  .privacy-footer a { color: inherit; opacity: 0.8; }
  .privacy-footer a:focus-visible { outline: 2px solid currentColor; outline-offset: 2px; border-radius: 3px; opacity: 1; }
  @media (pointer: coarse) { .privacy-footer a { display: inline-flex; align-items: center; min-height: 44px; } }
</style>
"""
}
