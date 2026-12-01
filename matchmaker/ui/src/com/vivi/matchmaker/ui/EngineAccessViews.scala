package com.vivi.matchmaker.ui

import scala.concurrent.ExecutionContext.Implicits.global
import com.raquo.laminar.api.L.{*, given}
import org.scalajs.dom
import com.vivi.matchmaker.model._
import com.vivi.matchmaker.api.Json

/** Engines only listed players may play: the form a player redeems an access code with, and the section a game's admins
  * say who may play it from.
  */
object EngineAccessViews {

    import Views.{busyButton, field, freshTipId, tipField, withTip}

    /* Whether the address has been read for a linked code yet: it is read once, by the first redeem form. */
    private var isLinkRead = false

    /** A code handed out as a link carries it as `?access=`, so the form opens already filled in. Read once, by the
      * first redeem form, and then taken out of the address, so that the code is not left in the address bar and the
      * browser's history. Kept in [[Store.linkedAccessCode]], which a redeem of it and the end of the session clear, so
      * that it fills in no form after it has been used or for the next player.
      */
    private def readCodeFromLink(): Unit =
        if (!isLinkRead) {
            isLinkRead = true
            val url = new dom.URL(dom.window.location.href)
            Option(url.searchParams.get("access")).filter(_.nonEmpty).foreach { code =>
                url.searchParams.delete("access")
                dom.window.history.replaceState(dom.window.history.state, "", url.href)
                Store.linkedAccessCode.set(code)
            }
        }

    /** An access code box and its button.
      *
      * `replacedBy` is for a form that letting the player in takes away, as the competition screen's is: its
      * confirmation is said through [[Views.announce]], which outlives it, rather than in its own live region, and
      * `replacedBy` runs once the barred games have been read again, to move focus to what took its place.
      */
    def redeemForm(replacedBy: Option[() => Unit] = None): HtmlElement = {
        readCodeFromLink()
        val linked = Store.linkedAccessCode.now()
        val code = Var(linked)
        val said = Var("")
        val tip = freshTipId("access-code-tip")
        div(
          cls := "row access-redeem",
          // The linked code, once redeemed in another box or dropped with the session, is taken out of this one too,
          // unless it has been typed over.
          Store.linkedAccessCode.signal.changes --> { now =>
              if (linked.nonEmpty && now.isEmpty && code.now() == linked) code.set("")
          },
          tipField(id = tip, caption = Labels.access.code, text = Tips.access.code)(
            input(
              tpe := "text",
              autoComplete := "off",
              spellCheck := false,
              controlled(value <-- code.signal, onInput.mapToValue --> code)
            )
          ),
          busyButton(label = Buttons.access.redeem)(busy =>
              if (!busy.now()) {
                  val sent = code.now()
                  // The barred games come back with it, so what the code opened is shown as it is said.
                  Store.runSignedIn(
                    Store.act(action = ApiClient.redeemAccessCode(sent, _), kind = ActionKind.RedeemAccessCode),
                    busy
                  ) { answer =>
                      val opened = answer.getOrElse(RedeemedAccess(Nil))
                      // Cleared only if it still holds what was sent, not what was typed meanwhile.
                      if (code.now() == sent) code.set("")
                      if (Store.linkedAccessCode.now() == sent) Store.linkedAccessCode.set("")
                      val confirmation =
                          if (opened.games.isEmpty) "You have been let in."
                          else s"You can now play ${opened.games.mkString(", ")}."
                      replacedBy match {
                          case None => said.set(confirmation)
                          case Some(moveFocus) =>
                              Views.announce(confirmation)
                              moveFocus()
                      }
                  }
              }
          ),
          div(aria.live := "polite", cls := "detail", child.text <-- said.signal)
        )
    }

    /** Who may play the game's engine, for an admin of it: closed until asked for, as its lists are fetched then. */
    def adminSection(game: Game): HtmlElement = {
        val gameId = game.gameId
        val isOpen = Var(false)
        val said = Var("")
        val tip = freshTipId("access-tip")
        val panelId = freshTipId("access-panel")
        val held: Signal[Option[EngineAccess]] = Store.engineAccessByGame.signal.map(_.get(gameId)).distinct
        val letIn = letInForm(gameId, said)
        val makeCode = makeCodeForm(gameId, said)
        lazy val players: HtmlElement = div(child <-- held.map {
            case None => p(cls := "empty", "Loading…")
            case Some(a) =>
                playerList(gameId, a.players, said, refocusing(list = players, fallback = letIn))
        })
        // The live codes and the button for older ones, in one box, so that Revoke's refocusing counts that button too.
        lazy val codes: HtmlElement = div(child <-- held.map(_.map(_.liveCodes)).distinct.map {
            case None => emptyNode
            case Some(page) =>
                div(
                  liveCodeList(gameId, page.codes, said, refocusing(list = codes, fallback = makeCode)),
                  if (page.hasMore) moreCodesButton(gameId, list = codes, shown = page.codes.size) else emptyNode
                )
        })
        val ended = div(child <-- held.map(_.map(_.endedCodes)).distinct.map {
            case None | Some(Nil) => emptyNode
            case Some(codes)      => div(h4(Headings.access.endedCodes), endedCodeList(codes))
        })
        div(
          cls := "engine-access",
          withTip(id = tip, subject = Headings.access.section, text = Tips.access.section)(h3(Headings.access.section)),
          button(
            tpe := "button",
            aria.expanded <-- isOpen.signal,
            aria.controls := panelId,
            aria.describedBy := tip,
            Buttons.access.show,
            onClick --> { _ =>
                val opening = !isOpen.now()
                isOpen.set(opening)
                // Said once the lists have come, since they arrive after the panel opens with "Loading…" in it -- but
                // only if nothing has been said since it opened: an action taken meanwhile ("Copy it now") is news
                // the summary must not replace. Cleared at the opening so that this can tell.
                if (opening) {
                    said.set("")
                    Store.refreshEngineAccess(gameId).foreach { _ =>
                        if (isOpen.now() && said.now().isEmpty)
                            Store.engineAccessByGame.now().get(gameId).foreach(a => said.set(summary(a)))
                    }
                }
            }
          ),
          div(aria.live := "polite", cls := "detail", child.text <-- said.signal),
          div(
            idAttr := panelId,
            hidden <-- isOpen.signal.map(!_),
            aria.busy <-- held.map(_.isEmpty),
            restrictedBox(gameId, held, said),
            h4(Headings.access.players),
            players,
            letIn,
            h4(Headings.access.codes),
            codes,
            makeCode,
            ended
          )
        )
    }

    /* What the lists hold, said as they arrive. */
    private def summary(a: EngineAccess): String = {
        def count(n: Int, one: String, many: String) = if (n == 1) s"1 $one" else s"$n $many"
        val live = count(a.liveCodes.codes.size, "code", "codes")
        val codes = if (a.liveCodes.hasMore) s"more than $live" else live
        s"${count(a.players.size, "player", "players")} let in, $codes that can be used."
    }

    /* For a button in `list` that its action's answer takes away, as Remove and Revoke are: called at the click, where
     * the focus is, and what it gives back called once the answer has redrawn the list -- then, if the focus fell with
     * the button, it goes to the button now in that place (the next row's), else the last, else the first field of
     * `fallback`. */
    private def refocusing(list: => HtmlElement, fallback: HtmlElement): () => () => Unit = () => {
        def buttons = list.ref.querySelectorAll("button").toList.map(_.asInstanceOf[dom.html.Element])
        val place = buttons.indexWhere(_ == dom.document.activeElement)
        () =>
            if (place >= 0 && Views.hasFocusFallen) {
                val now = buttons
                now.lift(place)
                    .orElse(now.lastOption)
                    .orElse(Option(fallback.ref.querySelector("input")).map(_.asInstanceOf[dom.html.Element]))
                    .foreach(_.focus())
            }
    }

    private def restrictedBox(gameId: GameId, held: Signal[Option[EngineAccess]], said: Var[String]): HtmlElement = {
        val busy = Var(false)
        val tip = freshTipId("access-restricted-tip")
        withTip(id = tip, subject = Labels.access.restricted, text = Tips.access.restricted)(
          label(
            cls := "check",
            input(
              tpe := "checkbox",
              aria.describedBy := tip,
              aria.disabled <-- busy.signal,
              controlled(
                checked <-- held.map(_.exists(_.isRestricted)),
                onClick.mapToChecked --> { on =>
                    if (!busy.now())
                        Store.runSignedIn(
                          Store.act(
                            action = ApiClient.setRestricted(gameId, on, _),
                            kind = ActionKind.RestrictEngine,
                            gameId = Some(gameId)
                          ),
                          busy
                        ) { _ =>
                            said.set(
                              if (on) "Only players let in may enter now." else "Every player may enter now."
                            )
                        }
                }
              )
            ),
            Labels.access.restricted
          )
        )
    }

    private def playerList(
        gameId: GameId,
        players: List[EngineListedPlayer],
        said: Var[String],
        refocus: () => () => Unit
    ): HtmlElement =
        if (players.isEmpty) p(cls := "empty", "Nobody has been let in yet.")
        else
            ul(
              cls := "plain",
              players.map { listed =>
                  val how = listed.grantedBy
                      .map(b => s"let in by ${b.nickname}")
                      .orElse(listed.codeLabel.map(l => s"by code “$l”"))
                      .getOrElse("by a code")
                  li(
                    cls := "row",
                    span(listed.player.nickname),
                    span(cls := "detail", s" — $how"),
                    busyButton(label = Buttons.access.revoke)(busy =>
                        if (!busy.now()) {
                            val refocused = refocus()
                            Store.runSignedIn(
                              Store.act(
                                action = ApiClient.revokeEngineAccess(gameId, listed.player.playerId, _),
                                kind = ActionKind.RevokeEngineAccess,
                                gameId = Some(gameId)
                              ),
                              busy
                            ) { _ =>
                                said.set(s"${listed.player.nickname} removed.")
                                refocused()
                            }
                        }
                    ).amend(aria.label := Buttons.access.revokeNamed(nickname = listed.player.nickname))
                  )
              }
            )

    private def letInForm(gameId: GameId, said: Var[String]): HtmlElement = {
        val nickname = Var("")
        val tip = freshTipId("access-nickname-tip")
        div(
          cls := "row",
          tipField(id = tip, caption = Labels.access.nickname, text = Tips.access.nickname)(
            input(
              tpe := "text",
              autoComplete := "off",
              controlled(value <-- nickname.signal, onInput.mapToValue --> nickname)
            )
          ),
          busyButton(label = Buttons.access.letIn)(busy =>
              if (!busy.now()) {
                  val sent = nickname.now()
                  Store.runSignedIn(
                    Store.act(
                      action = ApiClient.grantEngineAccess(gameId, sent, _),
                      kind = ActionKind.LetIntoEngine,
                      gameId = Some(gameId)
                    ),
                    busy
                  ) { _ =>
                      said.set(s"${sent.trim} let in.")
                      if (nickname.now() == sent) nickname.set("")
                  }
              }
          )
        )
    }

    private def liveCodeList(
        gameId: GameId,
        codes: List[EngineAccessCode],
        said: Var[String],
        refocus: () => () => Unit
    ): HtmlElement =
        if (codes.isEmpty) p(cls := "empty", "No codes that can be used.")
        else
            ul(
              cls := "plain",
              codes.map { c =>
                  li(
                    cls := "row",
                    span(c.label),
                    span(cls := "detail", s" — ${usesOf(c)}, ${stateOf(c)}"),
                    busyButton(label = Buttons.access.revokeCode)(busy =>
                        if (!busy.now()) {
                            val refocused = refocus()
                            Store.runSignedIn(
                              Store.act(
                                action = ApiClient.revokeAccessCode(gameId, c.codeId, _),
                                kind = ActionKind.RevokeAccessCode,
                                gameId = Some(gameId)
                              ),
                              busy
                            ) { _ =>
                                said.set(s"Code “${c.label}” revoked.")
                                refocused()
                            }
                        }
                    ).amend(aria.label := Buttons.access.revokeCodeNamed(label = c.label))
                  )
              }
            )

    /* The codes that can no longer be redeemed, newest first: only to be read, as there is nothing left to revoke. */
    private def endedCodeList(codes: List[EngineAccessCode]): HtmlElement =
        ul(
          cls := "plain",
          codes.map(c => li(cls := "row", span(c.label), span(cls := "detail", s" — ${usesOf(c)}, ${stateOf(c)}")))
        )

    private def usesOf(c: EngineAccessCode): String = c.maxUses.fold(s"${c.uses} used")(m => s"${c.uses} of $m used")

    private def stateOf(c: EngineAccessCode): String = {
        val now = java.time.Instant.now()
        if (c.isRevoked) "revoked"
        else if (c.expiresAt.exists(!now.isBefore(_))) "expired"
        else if (c.maxUses.exists(c.uses >= _)) "used up"
        else c.expiresAt.fold("never expires")(e => s"expires ${Format.date(e)}")
    }

    /* The next page of live codes. The box it is in is redrawn when the page comes, taking this button, and the focus
     * if it had it: the focus then goes to the first code of the page it brought, the `shown`th Revoke in `list`. */
    private def moreCodesButton(gameId: GameId, list: => HtmlElement, shown: Int): HtmlElement =
        busyButton(label = Buttons.access.moreCodes)(busy =>
            if (!busy.now())
                Store.runSignedIn(Store.loadMoreLiveCodes(gameId), busy) { _ =>
                    if (Views.hasFocusFallen)
                        list.ref
                            .querySelectorAll("li button")
                            .toList
                            .lift(shown)
                            .foreach(_.asInstanceOf[dom.html.Element].focus())
                }
        )

    /* Puts the code on the clipboard and says whether it worked. The clipboard is missing without a secure context,
     * and writing may be refused, so a failure says to copy it by hand, which the code's `user-select: all` makes
     * one tap. */
    private def copy(fresh: String, said: Var[String]): Unit = {
        val byHand = "Could not copy it: select the code and copy it yourself."
        val clipboard = dom.window.navigator.asInstanceOf[scalajs.js.Dynamic].clipboard
        if (scalajs.js.isUndefined(clipboard)) said.set(byHand)
        else
            dom.window.navigator.clipboard
                .writeText(fresh)
                .toFuture
                .onComplete(outcome => said.set(if (outcome.isSuccess) "Code copied." else byHand))
    }

    private def makeCodeForm(gameId: GameId, said: Var[String]): HtmlElement = {
        val labelText = Var("")
        val maxUses = Var("")
        val days = Var("")
        // The code just made: it is stored only as a hash, and nobody can see it again.
        val made = Store.freshAccessCodes.signal.map(_.get(gameId)).distinct
        val codeTag = com.raquo.laminar.api.L.code
        def numberBox(v: Var[String]): HtmlElement =
            input(
              tpe := "number",
              minAttr := "1",
              controlled(value <-- v.signal, onInput.mapToValue --> v)
            )
        val labelTip = freshTipId("access-label-tip")
        val usesTip = freshTipId("access-uses-tip")
        val daysTip = freshTipId("access-days-tip")
        div(
          cls := "access-make-code",
          tipField(id = labelTip, caption = Labels.access.label, text = Tips.access.label)(
            input(
              tpe := "text",
              autoComplete := "off",
              controlled(value <-- labelText.signal, onInput.mapToValue --> labelText)
            )
          ),
          tipField(id = usesTip, caption = Labels.access.maxUses, text = Tips.access.maxUses)(numberBox(maxUses)),
          tipField(id = daysTip, caption = Labels.access.expiresDays, text = Tips.access.expiresDays)(numberBox(days)),
          busyButton(label = Buttons.access.makeCode)(busy =>
              if (!busy.now()) {
                  val (sentLabel, sentUses, sentDays) = (labelText.now(), maxUses.now(), days.now())
                  val request = Json.AccessCodeRequest(
                    label = sentLabel,
                    maxUses = sentUses.trim.toIntOption,
                    expiresAt =
                        sentDays.trim.toIntOption.map(d => java.time.Instant.now().plusSeconds(d.toLong * 86400))
                  )
                  Store.runSignedIn(
                    Store.act(
                      action = ApiClient.createAccessCode(gameId, request, _),
                      kind = ActionKind.MakeAccessCode,
                      gameId = Some(gameId)
                    ),
                    busy
                  ) { made =>
                      made.foreach { answer =>
                          Store.freshAccessCodes.update(_.updated(gameId, answer.code))
                          said.set(
                            s"Code “${answer.access.label}” made. Copy it now: it is shown only until you make another or sign out."
                          )
                          // Each cleared only if it still holds what was sent, not what was typed meanwhile.
                          if (labelText.now() == sentLabel) labelText.set("")
                          if (maxUses.now() == sentUses) maxUses.set("")
                          if (days.now() == sentDays) days.set("")
                      }
                  }
              }
          ),
          // Not a live region: the section's status line already says the code was made and to copy it, and the two
          // would be read out one after the other.
          div(
            child <-- made.map {
                case None => emptyNode
                case Some(fresh) =>
                    p(
                      cls := "row new-code",
                      codeTag(fresh),
                      button(
                        tpe := "button",
                        Buttons.access.copy,
                        onClick --> (_ => copy(fresh, said))
                      )
                    )
            }
          )
        )
    }
}
