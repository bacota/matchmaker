package com.vivi.matchmaker.ui

import com.vivi.matchmaker.ErrorText
import scala.concurrent.ExecutionContext.Implicits.global
import com.raquo.laminar.api.L.{*, given}
import com.vivi.matchmaker.model._

/** The form that creates or edits a game: its roles, its parameters and its limits. */
object GameForm {

    import Views.{busyButton, field, heldBusy, tipField, withTip}

    /** "An admin user should be able to create a new game."
      *
      * The form asks for everything a game is: its own fields, the roles a player can be seated in, and the parameters
      * the game engine is configured with. Roles are not optional extras — every seat of a match names one, so a game
      * with none is a game nothing can be played in, and the server refuses it.
      */
    /* One row of the role or parameter editor, held as Vars rather than plain values so that
     * typing in a row does not rebuild the list and take the cursor with it: the rendered children
     * change only when a row is added or removed. */
    /* A role draft carries the id of the role it edits, because that is what tells an edit from an
     * addition on the way back — and an existing role can never be removed, only renamed or made
     * optional. Parameters carry no id: they are replaced wholesale, and deleting one is allowed. */
    private case class RoleDraft(
        gameRoleId: GameRoleId,
        name: Var[String],
        displayName: Var[String],
        roleType: Var[RoleType],
        // As typed: blank is no preference.
        preferenceLevel: Var[String]
    )
    /* A parameter's values are a list of rows of their own, held as Vars for the same reason as the parameters: typing
     * in one does not rebuild the list. The default is the row itself rather than its text, so editing the default's
     * value keeps it the default, and removing its row leaves the parameter with none. */
    private case class ParameterDraft(
        name: Var[String],
        displayName: Var[String],
        values: Var[List[ValueDraft]],
        default: Var[Option[ValueDraft]]
    )
    private case class ValueDraft(value: Var[String], displayName: Var[String], comment: Var[String])

    private def emptyValue: ValueDraft = ValueDraft(value = Var(""), displayName = Var(""), comment = Var(""))

    private def emptyRole: RoleDraft =
        RoleDraft(
          gameRoleId = GameRoleId.unassigned,
          name = Var(""),
          displayName = Var(""),
          roleType = Var(RoleType.Required),
          preferenceLevel = Var("")
        )
    // A new parameter starts with one empty value, since a parameter with none is not offered.
    private def emptyParameter: ParameterDraft =
        ParameterDraft(name = Var(""), displayName = Var(""), values = Var(List(emptyValue)), default = Var(None))

    private def draftOf(role: GameRole): RoleDraft =
        RoleDraft(
          gameRoleId = role.gameRoleId,
          name = Var(role.name),
          displayName = Var(role.displayName),
          roleType = Var(role.roleType),
          preferenceLevel = Var(role.preferenceLevel.fold("")(_.toString))
        )

    private def draftOf(parameter: GameParameter[String]): ParameterDraft = {
        val values = parameter.values.toList.map(draftOf)
        ParameterDraft(
          name = Var(parameter.name),
          displayName = Var(parameter.displayName),
          values = Var(values),
          default = Var(parameter.defaultValue.flatMap(d => values.find(_.value.now() == d)))
        )
    }

    /* A display name that is the value itself is shown blank, as it would have been typed: left blank, a value is shown
     * as it is. */
    private def draftOf(value: GameParameterValue[String]): ValueDraft =
        ValueDraft(
          value = Var(value.value),
          displayName = Var(if (value.displayName == value.value) "" else value.displayName),
          comment = Var(value.comment.getOrElse(""))
        )

    /** One of a parameter's values as typed into its row: the value, what players are shown for it and the note after
      * it.
      *
      * Not a tuple of strings, which could be swapped without the compiler noticing.
      */
    private[ui] case class TypedValue(value: String, displayName: String, comment: Option[String])

    /** A parameter's value rows as its values, or what is wrong with them. A row left wholly blank is one the admin
      * added and did not fill in, and is dropped; a row with a display name or a note and no value is answered, since
      * dropping it would lose what was typed. Each part is trimmed; a blank display name is the value, and a blank note
      * is none.
      */
    private[ui] def valuesOf(parameter: String, rows: Seq[TypedValue]): Either[String, Seq[TypedValue]] = {
        val trimmed = rows.map(r =>
            TypedValue(
              value = r.value.trim,
              displayName = r.displayName.trim,
              comment = r.comment.map(_.trim).filter(_.nonEmpty)
            )
        )
        val kept = trimmed.filterNot(r => r.value.isEmpty && r.displayName.isEmpty && r.comment.isEmpty)
        if (kept.exists(_.value.isEmpty)) Left(ErrorText.gameForm.valueMissing(parameter = parameter))
        else Right(kept.map(r => if (r.displayName.isEmpty) r.copy(displayName = r.value) else r))
    }

    /** `formKey` tells this form's tips apart from another form's on the same page, since every tip is found by id. */
    private def roleEditor(formKey: String, roles: Var[List[RoleDraft]]): HtmlElement =
        div(
          withTip(
            id = s"$formKey-roles-tip",
            subject = "Sides",
            text = Tips.game.roles
          )(h4(Headings.gameForm.roles)),
          children <-- roles.signal.map(_.zipWithIndex.map { (draft, i) =>
              val nameTip = s"$formKey-role-$i-name-tip"
              val displayTip = s"$formKey-role-$i-display-tip"
              val typeTip = s"$formKey-role-$i-type-tip"
              val preferenceTip = s"$formKey-role-$i-preference-tip"
              div(
                cls := "row",
                // A caption on each field, with what it means in a tip beside it rather than under it:
                // the explanation is the same on every row, and repeated in full it would bury the rows.
                // Two columns where there is room: the name over its display, the type over its preference.
                div(
                  cls := "field-columns",
                  withTip(
                    id = nameTip,
                    subject = "Side name",
                    text = Tips.game.roleName
                  )(
                    label(
                      cls := "field",
                      Labels.game.roleName,
                      input(
                        aria.describedBy := nameTip,
                        controlled(value <-- draft.name.signal, onInput.mapToValue --> draft.name)
                      )
                    )
                  ),
                  withTip(
                    id = displayTip,
                    subject = "Side display name",
                    text = Tips.game.roleDisplayName
                  )(
                    label(
                      cls := "field",
                      Labels.game.roleDisplayName,
                      input(
                        aria.describedBy := displayTip,
                        controlled(value <-- draft.displayName.signal, onInput.mapToValue --> draft.displayName)
                      )
                    )
                  ),
                  withTip(
                    id = typeTip,
                    subject = "Side type",
                    text = Tips.game.roleType
                  )(
                    label(
                      cls := "field",
                      Labels.game.roleType,
                      select(
                        aria.describedBy := typeTip,
                        onChange.mapToValue --> (code => draft.roleType.set(RoleType.fromCode(code))),
                        value <-- draft.roleType.signal.map(_.code),
                        RoleType.values.toSeq.map(rt => option(value := rt.code, rt.label))
                      )
                    )
                  ),
                  withTip(
                    id = preferenceTip,
                    subject = "Side preference level",
                    text = Tips.game.rolePreference
                  )(
                    label(
                      cls := "field",
                      Labels.game.rolePreference,
                      input(
                        tpe := "number",
                        inputMode := "numeric",
                        aria.describedBy := preferenceTip,
                        controlled(
                          value <-- draft.preferenceLevel.signal,
                          onInput.mapToValue --> draft.preferenceLevel
                        )
                      )
                    )
                  )
                ),
                // A role that exists cannot be removed: acceptances and played matches name it. The
                // server refuses it too — this is why the button is not there to press.
                if (draft.gameRoleId == GameRoleId.unassigned)
                    // Named for what it removes: a column of identical "Remove" links tells a screen
                    // reader nothing about which row it is on.
                    button(
                      cls := "link",
                      aria.label <-- draft.name.signal.map(n =>
                          if (n.trim.isEmpty) Buttons.game.removeUnnamedRole else Buttons.game.removeRoleNamed(role = n)
                      ),
                      Buttons.game.removeRole,
                      onClick --> (_ => roles.update(_.filterNot(_ eq draft)))
                    )
                else emptyNode
              )
          }),
          button(cls := "link", Buttons.game.addRole, onClick --> (_ => roles.update(_ :+ emptyRole)))
        )

    private def parameterEditor(formKey: String, parameters: Var[List[ParameterDraft]]): HtmlElement =
        div(
          withTip(
            id = s"$formKey-parameters-tip",
            subject = "Parameters",
            text = Tips.game.parameters
          )(h4(Headings.gameForm.parameters)),
          children <-- parameters.signal.map(_.zipWithIndex.map { (draft, i) =>
              // A caption on each box, as on a role's: a placeholder is gone at the first keystroke, and with it
              // any way of telling which of four alike boxes is which.
              div(
                // The name beside its display where there is room; the values and Remove take the whole width.
                cls := "row field-pairs",
                tipField(
                  id = s"$formKey-parameter-$i-name-tip",
                  caption = Labels.game.parameterName,
                  text = Tips.game.parameterName
                )(input(controlled(value <-- draft.name.signal, onInput.mapToValue --> draft.name))),
                tipField(
                  id = s"$formKey-parameter-$i-display-tip",
                  caption = Labels.game.parameterDisplayName,
                  text = Tips.game.parameterDisplayName
                )(input(controlled(value <-- draft.displayName.signal, onInput.mapToValue --> draft.displayName))), {
                    val editor = valueEditor(formKey = formKey, index = i, parameter = draft)
                    // Add Value beside Remove, under the values.
                    List(
                      editor.values,
                      div(
                        cls := "parameter-actions",
                        editor.add,
                        button(
                          cls := "link",
                          aria.label <-- draft.name.signal.map(n =>
                              if (n.trim.isEmpty) Buttons.game.removeUnnamedParameter
                              else Buttons.game.removeParameterNamed(parameter = n)
                          ),
                          Buttons.game.removeParameter,
                          onClick --> (_ => parameters.update(_.filterNot(_ eq draft)))
                        )
                      )
                    )
                }
              )
          }),
          button(cls := "link", Buttons.game.addParameter, onClick --> (_ => parameters.update(_ :+ emptyParameter)))
        )

    /* A parameter's value rows, and the Add Value button that adds one, which the parameter's row places beside its
     * Remove rather than under the values. */
    private case class ValueEditor(values: HtmlElement, add: HtmlElement)

    /** A parameter's values, a row each: the value, the name players are shown it under, a note, whether it is the
      * default, and a bin to remove it. Add Value adds a row.
      *
      * Rows are drawn again only when one is added or removed, and either one moves the focus: an added row gives it to
      * its value box, a removed one to Add Value, rather than letting it fall to the page.
      */
    private def valueEditor(formKey: String, index: Int, parameter: ParameterDraft): ValueEditor = {
        val key = s"$formKey-parameter-$index"
        // The row whose value box takes the focus once it is drawn: the one Add Value has just added.
        var toFocus: Option[ValueDraft] = None
        val add = button(
          tpe := "button",
          cls := "link",
          aria.label <-- parameter.name.signal.map(n =>
              if (n.trim.isEmpty) Buttons.game.addValueToUnnamed else Buttons.game.addValueNamed(parameter = n.trim)
          ),
          Buttons.game.addValue,
          onClick --> { _ =>
              val added = emptyValue
              toFocus = Some(added)
              parameter.values.update(_ :+ added)
          }
        )
        def part(row: ValueDraft, caption: String, typed: Var[String], isFirst: Boolean): HtmlElement =
            label(
              cls := "value-part",
              // Hidden where the rows line up under the header, which shows the same words once for every row.
              span(cls := "value-caption", caption),
              input(
                controlled(value <-- typed.signal, onInput.mapToValue --> typed),
                onMountCallback { ctx =>
                    if (isFirst && toFocus.exists(_ eq row)) {
                        toFocus = None
                        ctx.thisNode.ref.focus()
                    }
                }
              )
            )
        val values = div(
          cls := "parameter-values",
          role := "group",
          // No caption on the screen: the rows' own captions say what they hold.
          aria.label := Labels.game.parameterValues,
          // A header over the boxes, where there is room for them to line up as a table. Hidden from a screen reader,
          // which hears each box's own caption.
          div(
            cls := "value-header",
            aria.hidden := true,
            span(Labels.game.value),
            span(Labels.game.valueDisplayName),
            span(Labels.game.valueNote)
          ),
          children <-- parameter.values.signal.map(_.zipWithIndex.map { (row, position) =>
              div(
                cls := "value-row",
                // Every row repeats the same captions, so each is a group named for its value: a screen reader tabbing
                // to "Default" hears which value it would make the default.
                role := "group",
                aria.label <-- row.value.signal.map(typed =>
                    if (typed.trim.isEmpty) Labels.game.valueRowNumbered(number = (position + 1).toString)
                    else Labels.game.valueRowNamed(value = typed.trim)
                ),
                part(row = row, caption = Labels.game.value, typed = row.value, isFirst = true),
                part(row = row, caption = Labels.game.valueDisplayName, typed = row.displayName, isFirst = false),
                part(row = row, caption = Labels.game.valueNote, typed = row.comment, isFirst = false),
                label(
                  cls := "value-default",
                  input(
                    tpe := "radio",
                    nameAttr := s"$key-default",
                    checked <-- parameter.default.signal.map(_.exists(_ eq row)),
                    onChange.mapToChecked --> (isChecked => if (isChecked) parameter.default.set(Some(row)))
                  ),
                  Labels.game.parameterDefault
                ),
                button(
                  tpe := "button",
                  cls := "link remove-value",
                  aria.label <-- row.value.signal.map(typed =>
                      if (typed.trim.isEmpty) Buttons.game.removeUnnamedValue
                      else Buttons.game.removeValueNamed(value = typed.trim)
                  ),
                  binIcon(),
                  onClick --> { _ =>
                      parameter.values.update(_.filterNot(_ eq row))
                      if (parameter.default.now().exists(_ eq row)) parameter.default.set(None)
                      add.ref.focus()
                  }
                )
              )
          })
        )
        ValueEditor(values = values, add = add)
    }

    /* A waste bin, drawn rather than an emoji so that it looks the same everywhere. Hidden from screen readers: the
     * button it is on is named for what it removes. */
    private def binIcon(): HtmlElement =
        span(
          cls := "bin-icon",
          aria.hidden := true,
          svg.svg(
            svg.viewBox := "0 0 24 24",
            svg.width := "20",
            svg.height := "20",
            svg.fill := "none",
            svg.stroke := "currentColor",
            svg.strokeWidth := "2",
            svg.strokeLineCap := "round",
            svg.strokeLineJoin := "round",
            svg.path(svg.d := "M3 6h18M8 6V4h8v2M6 6l1 14h10l1-14M10 10v6M14 10v6")
          )
        )

    /** The drafted roles as the model, or the first thing wrong with them.
      *
      * The same rules the server checks, checked here so that a typo is answered by the form rather than by a round
      * trip — the server is still the one that decides, since nothing stops a request being made without this form.
      */
    private def rolesOf(drafts: List[RoleDraft]): Either[String, Seq[GameRole]] = {
        val all = drafts.map { d =>
            val name = d.name.now().trim
            // Left blank, a role is shown by its name -- the server does the same.
            val displayName = Option(d.displayName.now().trim).filter(_.nonEmpty).getOrElse(name)
            val preference = d.preferenceLevel.now().trim
            (d.gameRoleId, name, d.roleType.now(), displayName, preference)
        }
        // A blank new row is one the admin added and did not fill in, and is dropped. A blank
        // existing row is a role whose name has been cleared -- dropping that would ask the server to
        // delete a role, which it refuses, so it is answered here as what it is.
        val (blank, named) = all.partition(_._2.isEmpty)
        if (blank.exists(_._1 != GameRoleId.unassigned))
            Left(ErrorText.gameForm.unnamedRole)
        else if (named.map(_._2).distinct.sizeIs != named.size) Left(ErrorText.gameForm.sameRoleName)
        else if (named.map(_._4).distinct.sizeIs != named.size) Left(ErrorText.gameForm.sameRoleDisplayName)
        else if (named.exists((_, _, _, _, p) => p.nonEmpty && p.toIntOption.isEmpty))
            Left(ErrorText.gameForm.badPreference)
        else
            Right(
              named.map((id, name, roleType, displayName, preference) =>
                  GameRole(
                    gameRoleId = id,
                    gameId = GameId.unassigned,
                    name = name,
                    roleType = roleType,
                    displayName = displayName,
                    preferenceLevel = preference.toIntOption
                  )
              )
            )
    }

    /** A game's maximum turns as typed: blank for none, otherwise a whole number above 0. */
    /** A game without roles' range of players, as typed: the fewest, a whole number above 0, and the most, blank for no
      * limit or no fewer than the fewest.
      */
    private def playersOf(least: String, most: String): Either[String, (Int, Option[Int])] =
        for {
            fewest <- least.trim.toIntOption
                .filter(_ > 0)
                .toRight(ErrorText.gameForm.badFewest)
            limit <- most.trim match {
                case "" => Right(None)
                case trimmed =>
                    trimmed.toIntOption
                        .filter(_ >= fewest)
                        .map(Some(_))
                        .toRight(ErrorText.gameForm.badMost)
            }
        } yield (fewest, limit)

    /** The "Role bids" section: none, or which bid wins, and then the caption a bid is shown as and its range. */
    private def roleBidsEditor(
        formKey: String,
        bidWins: Var[Option[BidWins]],
        bidCaption: Var[String],
        minBid: Var[String],
        maxBid: Var[String]
    ): HtmlElement =
        div(
          h4(Headings.gameForm.roleBids),
          // Two columns where there is room: which bid wins over the caption, the lowest bid over the highest. The
          // caption and the range are asked only once bids are on.
          div(
            cls := "field-columns",
            tipField(id = s"$formKey-bid-wins-tip", caption = Labels.game.bidWins, text = Tips.game.bidWins)(
              select(
                onChange.mapToValue --> { code =>
                    val wins = BidWins.values.find(_.code == code)
                    // A lowest bid still at the other choice's start moves to this one's.
                    wins.foreach(w =>
                        if (
                          minBid.now().trim.isEmpty || BidWins.values
                              .exists(o => o != w && minBid.now().trim == leastBidFor(o))
                        )
                            minBid.set(leastBidFor(w))
                    )
                    bidWins.set(wins)
                },
                value <-- bidWins.signal.map(_.fold("")(_.code)),
                option(value := "", "None"),
                option(value := BidWins.High.code, "Highest bid wins"),
                option(value := BidWins.Low.code, "Lowest bid wins")
              )
            ),
            child.maybe <-- bidWins.signal
                .map(_.isDefined)
                .distinct
                .map(isOn =>
                    Option.when(isOn)(
                      tipField(
                        id = s"$formKey-bid-caption-tip",
                        caption = Labels.game.bidDisplayName,
                        text = Tips.game.bidDisplayName
                      )(
                        input(tpe := "text", controlled(value <-- bidCaption.signal, onInput.mapToValue --> bidCaption))
                      )
                    )
                ),
            child.maybe <-- bidWins.signal
                .map(_.isDefined)
                .distinct
                .map(isOn =>
                    Option.when(isOn)(
                      tipField(id = s"$formKey-min-bid-tip", caption = Labels.game.minBid, text = Tips.game.minBid)(
                        input(
                          tpe := "number",
                          inputMode := "numeric",
                          minAttr <-- bidWins.signal.map(w => leastBidFor(w.getOrElse(BidWins.High))),
                          controlled(value <-- minBid.signal, onInput.mapToValue --> minBid)
                        )
                      )
                    )
                ),
            child.maybe <-- bidWins.signal
                .map(_.isDefined)
                .distinct
                .map(isOn =>
                    Option.when(isOn)(
                      tipField(id = s"$formKey-max-bid-tip", caption = Labels.game.maxBid, text = Tips.game.maxBid)(
                        input(
                          tpe := "number",
                          inputMode := "numeric",
                          minAttr <-- minBid.signal,
                          controlled(value <-- maxBid.signal, onInput.mapToValue --> maxBid)
                        )
                      )
                    )
                )
          )
        )

    /** The role bids as typed: none unless a winning bid is chosen, and then a caption, a lowest bid of 1 or more when
      * the lowest bid wins and 0 or more otherwise, and a highest no smaller, or none.
      */
    private def roleBidsOf(
        wins: Option[BidWins],
        caption: String,
        least: String,
        most: String
    ): Either[String, Option[RoleBids]] =
        wins match {
            case None => Right(None)
            case Some(w) =>
                for {
                    shown <- Option(caption.trim).filter(_.nonEmpty).toRight(ErrorText.gameForm.bidUnnamed)
                    min <- least.trim.toIntOption
                        .filter(_ >= (if (w == BidWins.Low) 1 else 0))
                        .toRight(ErrorText.gameForm.badMinBid)
                    max <- most.trim match {
                        case "" => Right(None)
                        case trimmed =>
                            trimmed.toIntOption.filter(_ >= min).map(Some(_)).toRight(ErrorText.gameForm.badMaxBid)
                    }
                } yield Some(RoleBids(wins = w, displayName = shown, minBid = min, maxBid = max))
        }

    /** The lowest bid a new choice of winning bid starts at: 1 where the lowest wins, since 0 is the cost of a role
      * nobody else wanted, and 0 where the highest does.
      */
    private def leastBidFor(wins: BidWins): String = if (wins == BidWins.Low) "1" else "0"

    private def maxTurnsOf(raw: String): Either[String, Option[Int]] =
        raw.trim match {
            case "" => Right(None)
            case trimmed =>
                trimmed.toIntOption
                    .filter(_ > 0)
                    .map(Some(_))
                    .toRight(ErrorText.gameForm.badMaxTurns)
        }

    private def parametersOf(drafts: List[ParameterDraft]): Either[String, Seq[GameParameter[String]]] = {
        // A parameter without a name is a row the admin added and did not fill in, and is dropped with its values.
        val typed = drafts
            .filter(_.name.now().trim.nonEmpty)
            .map { d =>
                val name = d.name.now().trim
                val rows = d.values
                    .now()
                    .map(v =>
                        TypedValue(
                          value = v.value.now(),
                          displayName = v.displayName.now(),
                          comment = Some(v.comment.now())
                        )
                    )
                valuesOf(parameter = name, rows = rows).map(values =>
                    GameParameter[String](
                      gameId = GameId.unassigned,
                      gameParameterId = GameParameterId(0),
                      name = name,
                      // The row chosen, so always one of the values unless its value was left blank, which is none.
                      defaultValue = d.default.now().map(_.value.now().trim).filter(_.nonEmpty),
                      values = values.map(v =>
                          GameParameterValue(
                            gameId = GameId.unassigned,
                            gameParameterId = GameParameterId(0),
                            value = v.value,
                            displayName = v.displayName,
                            comment = v.comment
                          )
                      ),
                      // Left blank, a parameter is shown by its name -- the server does the same.
                      displayName = Option(d.displayName.now().trim).filter(_.nonEmpty).getOrElse(name)
                    )
                )
            }
        typed
            .collectFirst { case Left(error) => error }
            .toLeft(typed.collect { case Right(p) => p })
            .flatMap(consistent)
    }

    /** The rules between parameters and between one parameter's values, which no single row can break alone. */
    private def consistent(named: List[GameParameter[String]]): Either[String, Seq[GameParameter[String]]] = {
        val repeatedValue = named.find(p => p.values.map(_.value).distinct.sizeIs != p.values.size)
        val sameValueDisplayName = named.find(p => p.values.map(_.displayName).distinct.sizeIs != p.values.size)
        if (named.map(_.name).distinct.sizeIs != named.size) Left(ErrorText.gameForm.sameParameterName)
        else if (named.map(_.displayName).distinct.sizeIs != named.size)
            Left(ErrorText.gameForm.sameParameterDisplayName)
        else if (repeatedValue.isDefined) Left(ErrorText.gameForm.repeatedValue(parameter = repeatedValue.get.name))
        else if (sameValueDisplayName.isDefined)
            Left(ErrorText.gameForm.sameValueDisplayName(parameter = sameValueDisplayName.get.name))
        else Right(named)
    }

    /** The admin's game form, for creating one (`existing` is None) or editing one.
      *
      * The two are the same form because a game is the same thing either way, and every field is editable in both:
      * name, description, url, whether characters are required, the roles and the parameters. There is no player count
      * to set — a game's roles are its seats, so adding one in [[roleEditor]] is how a game gets bigger. What edit
      * cannot do is delete a role.
      *
      * `externalId` is asked for as the engine's identity: the name a callback carrying this game's API key is taken to
      * come from, and what game-authorized requests are matched against. The API key itself is asked for too — the
      * secret the engine was deployed with — and is write-only: required to create a game, left as it is by an edit
      * that leaves the field blank, and never shown, since nothing sends it back. `isActive` is asked only of an edit,
      * as "Disable Game": a new game is created active, and an edit may disable it, which takes it out of the menu and
      * every game picker. It hides the game rather than closing it — its challenges, invitations and matches are left
      * as they are, since `isActive` decides what is listed, not what may be played.
      */
    /** The game form's save, busy for as long as it is out, whatever is drawn again or closed meanwhile: what the
      * dialogs it is shown in refuse to close on.
      */
    private[ui] def savingBusy(existing: Option[Game]): Var[Boolean] =
        heldBusy(existing.fold("create game")(g => s"save game ${g.gameId.value}"))

    /** `opensMade`, asked as a new game's save answers, says whether to go on to that game's screen, which then comes
      * back with the save (`Listed.GameScreen` with no game) rather than in a request of its own.
      */
    private[ui] def gameForm(
        existing: Option[Game],
        heading: Option[(String, String)] = None,
        onSaved: Game => Unit = _ => (),
        opensMade: () => Boolean = () => false
    ): HtmlElement = {
        val name = Var(existing.map(_.name).getOrElse(""))
        val displayName = Var(existing.map(_.displayName).getOrElse(""))
        val description = Var(existing.map(_.description).getOrElse(""))
        val url = Var(existing.map(_.url).getOrElse(""))
        val engineIdentity = Var(existing.map(_.externalId).getOrElse(""))
        val disabled = Var(existing.exists(!_.isActive))
        // Untrusted by default: handing an engine players' refresh tokens is the box an admin ticks.
        val trusted = Var(existing.exists(_.isTrusted))
        // Only the game's admins make rated competitions until one of them ticks this.
        val anyoneRates = Var(existing.exists(_.canAnyoneMakeRated))
        // Played without roles, by any number of players in a range: a tournament says how many each match seats.
        // The range as typed.
        val roleless = Var(existing.exists(_.isRoleless))
        val minPlayers = Var(existing.flatMap(_.minPlayers).fold("2")(_.toString))
        val maxPlayers = Var(existing.flatMap(_.maxPlayers).fold("")(_.toString))
        // How players take turns, and how many a simultaneous game lasts; max turns as typed.
        val moveType: Var[MoveType] = Var(existing.map(_.moveType).getOrElse(MoveType.Sequential))
        val maxTurns = Var(existing.flatMap(_.maxTurns).fold("")(_.toString))
        // Whether players bid for the roles, which bid wins, the caption and the range, as typed.
        val bidWins: Var[Option[BidWins]] = Var(existing.flatMap(_.roleBids).map(_.wins))
        val bidCaption = Var(existing.flatMap(_.roleBids).fold("")(_.displayName))
        val minBid = Var(existing.flatMap(_.roleBids).fold("0")(_.minBid.toString))
        val maxBid = Var(existing.flatMap(_.roleBids).flatMap(_.maxBid).fold("")(_.toString))
        // What this form's tip ids start with: a game's edit form and the new-game form are different forms.
        val formKey = existing.fold("new-game")(game => s"game-${game.gameId.value}")
        // Write-only: starts empty whether or not a key is stored, because the stored one is never sent here.
        val apiKey = Var("")
        // Where a player makes a character: the engine's page, since characters are made there.
        val characterUrl = Var(existing.flatMap(_.characterUrl).getOrElse(""))
        // Plain by default: requiring characters is the additional commitment, so it is the box an
        // admin ticks rather than the one they have to remember to untick.
        val gameType: Var[GameType] = Var(existing.map(_.gameType).getOrElse(GameType.Plain))
        // What happens when a player takes too long over a turn. A dropdown rather than a checkbox
        // because Forfeit is the first of several planned actions, not the only one there will ever
        // be — the control does not have to change when the second arrives, only the enum.
        val timeoutAction: Var[TimeoutAction] =
            Var(existing.map(_.timeoutAction).getOrElse(TimeoutAction.Forfeit))
        // A new game starts with one empty role, since most games have roles -- left blank, it is dropped, and the game
        // seats its players without roles -- and no parameters, because plenty of games have none. An existing one starts with what it has.
        val roles = Var(existing.map(_.roles.map(draftOf).toList).getOrElse(List(emptyRole)))
        val parameters = Var(
          existing.map(_.parameters.map(p => draftOf(p.asInstanceOf[GameParameter[String]])).toList).getOrElse(Nil)
        )

        div(
          cls := "card game-form",
          // A dialog's title, given as (id, text) so the dialog can be labelled by it.
          heading.fold(emptyNode)((id, text) => h3(idAttr := id, text)),
          // Disable Game and Trusted engine at the top.
          // Only an existing game can be disabled: a new one is created active, since a game created
          // hidden would look as though the button had done nothing.
          // In the warning colour: of everything on this form it is the one box that makes a game vanish.
          existing.fold(emptyNode) { _ =>
              val tipId = s"$formKey-disable-tip"
              withTip(
                id = tipId,
                subject = Labels.game.disable,
                text = Tips.game.disable
              )(
                label(
                  cls := "warn",
                  input(
                    tpe := "checkbox",
                    aria.describedBy := tipId,
                    controlled(checked <-- disabled.signal, onClick.mapToChecked --> disabled)
                  ),
                  Labels.game.disable
                )
              )
          }, {
              val tipId = s"$formKey-trusted-tip"
              withTip(
                id = tipId,
                subject = Labels.game.trusted,
                text = Tips.game.trusted
              )(
                label(
                  s"${Labels.game.trusted} ",
                  input(
                    tpe := "checkbox",
                    aria.describedBy := tipId,
                    controlled(checked <-- trusted.signal, onClick.mapToChecked --> trusted)
                  )
                )
              )
          }, {
              val tipId = s"$formKey-anyone-rates-tip"
              withTip(
                id = tipId,
                subject = Labels.game.anyoneMakesRated,
                text = Tips.game.anyoneMakesRated
              )(
                label(
                  s"${Labels.game.anyoneMakesRated} ",
                  input(
                    tpe := "checkbox",
                    aria.describedBy := tipId,
                    controlled(checked <-- anyoneRates.signal, onClick.mapToChecked --> anyoneRates)
                  )
                )
              )
          },
          // Then this, because it decides what else the form asks: a character game has a page to make characters on.
          {
              val tipId = s"$formKey-characters-tip"
              withTip(
                id = tipId,
                subject = Labels.game.requiresCharacters,
                text = Tips.game.requiresCharacters
              )(
                label(
                  s"${Labels.game.requiresCharacters} ",
                  input(
                    tpe := "checkbox",
                    aria.describedBy := tipId,
                    checked <-- gameType.signal.map(_ == GameType.Character),
                    onClick --> (_ =>
                        gameType.update(gt => if (gt == GameType.Character) GameType.Plain else GameType.Character)
                    )
                  )
                )
              )
          },
          // Only a character game has characters to make. Kept in `characterUrl` while hidden, so
          // unticking and reticking the box does not lose what was typed; a plain game saves none.
          child.maybe <-- gameType.signal.map(gt =>
              Option.when(gt == GameType.Character)(
                tipField(
                  id = s"$formKey-character-url-tip",
                  caption = Labels.game.characterUrl,
                  text = Tips.game.characterUrl
                )(
                  input(
                    tpe := "url",
                    controlled(value <-- characterUrl.signal, onInput.mapToValue --> characterUrl)
                  )
                )
              )
          ),
          tipField(
            id = s"$formKey-name-tip",
            caption = Labels.game.name,
            text = Tips.game.name
          )(input(controlled(value <-- name.signal, onInput.mapToValue --> name))),
          tipField(
            id = s"$formKey-display-name-tip",
            caption = Labels.game.displayName,
            text = Tips.game.displayName
          )(input(controlled(value <-- displayName.signal, onInput.mapToValue --> displayName))),
          tipField(
            id = s"$formKey-description-tip",
            caption = Labels.game.description,
            text = Tips.game.description
          )(input(controlled(value <-- description.signal, onInput.mapToValue --> description))),
          tipField(
            id = s"$formKey-url-tip",
            caption = Labels.game.url,
            text = Tips.game.url
          )(input(tpe := "url", controlled(value <-- url.signal, onInput.mapToValue --> url))),
          // The name means nothing on its own, and getting it wrong fails nowhere near this form.
          tipField(
            id = s"$formKey-engine-identity-tip",
            caption = Labels.game.engineIdentity,
            text = Tips.game.engineIdentity
          )(
            input(
              autoComplete := "off",
              spellCheck := false,
              controlled(value <-- engineIdentity.signal, onInput.mapToValue --> engineIdentity)
            )
          ),
          // Whether a key is stored is the one thing about it this form can tell, since the key itself never comes
          // back.
          tipField(
            id = s"$formKey-api-key-tip",
            caption = Labels.game.apiKey,
            text = existing match {
                case Some(game) if game.hasApiKey => Tips.game.apiKeySet
                case Some(_)                      => Tips.game.apiKeyMissing
                case None                         => Tips.game.apiKeyNew
            }
          )(
            // A stored key shows as a key's worth of stars over the empty box -- the length terraform gives the
            // deployed engines' keys. Not the value, so that it is never sent back as the key, and not a placeholder,
            // which a screen reader reads out star by star; the tip already says a key is set.
            span(
              cls := "stored-key",
              // A password field, so it is not shown while it is typed, and new-password so that no browser
              // offers to fill it with something saved for this site. Described by the tip itself, since
              // `tipField` points the span wrapped round it there rather than the box.
              input(
                tpe := "password",
                autoComplete := "new-password",
                spellCheck := false,
                aria.describedBy := s"$formKey-api-key-tip",
                controlled(value <-- apiKey.signal, onInput.mapToValue --> apiKey)
              ),
              Option.when(existing.exists(_.hasApiKey))(
                span(cls := "stars", aria.hidden := true, hidden <-- apiKey.signal.map(_.nonEmpty), "*" * 48)
              )
            )
          ),
          // Not asked while there is nothing to choose: Forfeit is the only action so far, and a dropdown of one
          // is a question with no answer to give. It comes back by itself when a second action is added.
          if (TimeoutAction.values.sizeIs > 1)
              tipField(
                id = s"$formKey-timeout-action-tip",
                caption = Labels.game.timeoutAction,
                text = Tips.game.timeoutAction
              )(
                select(
                  onChange.mapToValue --> (code => timeoutAction.set(TimeoutAction.fromCode(code))),
                  value <-- timeoutAction.signal.map(_.code),
                  TimeoutAction.values.toSeq.map(action => option(value := action.code, action.label))
                )
              )
          else emptyNode,
          // Moves, then the maximum turns, each on a line of its own.
          div(
            {
                val tipId = s"$formKey-move-type-tip"
                withTip(
                  id = tipId,
                  subject = Labels.game.moveType,
                  text = Tips.game.moveType
                )(
                  label(
                    cls := "field",
                    Labels.game.moveType,
                    select(
                      aria.describedBy := tipId,
                      // A game without roles is always simultaneous.
                      // Qualified: `disabled` here is the Var that disables the game.
                      com.raquo.laminar.api.L.disabled <-- roleless.signal,
                      onChange.mapToValue --> (code => moveType.set(MoveType.fromCode(code))),
                      value <-- moveType.signal.map(_.code),
                      MoveType.values.toSeq.map(mt => option(value := mt.code, mt.label))
                    )
                  )
                )
            }, {
                val tipId = s"$formKey-max-turns-tip"
                withTip(
                  id = tipId,
                  subject = Labels.game.maxTurns,
                  text = Tips.game.maxTurns
                )(
                  label(
                    cls := "field",
                    Labels.game.maxTurns,
                    input(
                      tpe := "number",
                      inputMode := "numeric",
                      minAttr := "1",
                      aria.describedBy := tipId,
                      controlled(value <-- maxTurns.signal, onInput.mapToValue --> maxTurns)
                    )
                  )
                )
            }
          ),
          // Before the roles, because it decides whether there are any.
          {
              val tipId = s"$formKey-seats-tip"
              withTip(
                id = tipId,
                subject = Labels.game.seats,
                text = Tips.game.seats
              )(
                label(
                  cls := "field",
                  Labels.game.seats,
                  select(
                    aria.describedBy := tipId,
                    onChange.mapToValue --> { code =>
                        roleless.set(code == "open")
                        // Nobody goes first without roles: everyone moves at once.
                        if (code == "open") moveType.set(MoveType.Simultaneous)
                    },
                    value <-- roleless.signal.map(if (_) "open" else "roles"),
                    option(value := "roles", "Players take sides"),
                    option(value := "open", "Any number of players")
                  )
                )
              )
          },
          // Kept in their Vars while hidden, so switching back and forth does not lose what was typed.
          child <-- roleless.signal.map { open =>
              if (!open) roleEditor(formKey, roles)
              else
                  div(
                    tipField(
                      id = s"$formKey-min-players-tip",
                      caption = Labels.game.minPlayers,
                      text = Tips.game.minPlayers
                    )(
                      input(
                        tpe := "number",
                        inputMode := "numeric",
                        minAttr := "1",
                        controlled(value <-- minPlayers.signal, onInput.mapToValue --> minPlayers)
                      )
                    ),
                    tipField(
                      id = s"$formKey-max-players-tip",
                      caption = Labels.game.maxPlayers,
                      text = Tips.game.maxPlayers
                    )(
                      input(
                        tpe := "number",
                        inputMode := "numeric",
                        minAttr := "1",
                        controlled(value <-- maxPlayers.signal, onInput.mapToValue --> maxPlayers)
                      )
                    )
                  )
          },
          // Only for a game whose players take roles: kept in their Vars while hidden.
          child <-- roleless.signal.map(open =>
              if (open) emptyNode else roleBidsEditor(formKey, bidWins, bidCaption, minBid, maxBid)
          ),
          parameterEditor(formKey, parameters),
          busyButton(
            label = if (existing.isDefined) Buttons.game.save else Buttons.game.create,
            busy = savingBusy(existing),
            // A new game needs its key; an edit may leave the stored one alone. A key that is typed has
            // to be long enough, as the server checks too.
            disabledWhen = name.signal
                .combineWith(engineIdentity.signal, apiKey.signal)
                .map((n, identity, key) =>
                    n.trim.isEmpty || identity.trim.isEmpty || (existing.isEmpty && key.trim.isEmpty) ||
                        (key.trim.nonEmpty && key.trim.length < 24)
                )
          ) { busy =>
              val drafted = for {
                  // A game without roles has none to send, whatever the hidden role editor holds.
                  roleModels <- if (roleless.now()) Right(Nil) else rolesOf(roles.now())
                  range <-
                      if (roleless.now()) playersOf(minPlayers.now(), maxPlayers.now()).map(Some(_)) else Right(None)
                  parameterModels <- parametersOf(parameters.now())
                  turns <- maxTurnsOf(maxTurns.now())
                  bids <-
                      if (roleless.now()) Right(None)
                      else roleBidsOf(bidWins.now(), bidCaption.now(), minBid.now(), maxBid.now())
              } yield (roleModels, range, parameterModels, turns, bids)

              drafted match {
                  case Left(problem) => Store.reportProblem(problem)
                  case Right((roleModels, range, parameterModels, turns, bids)) =>
                      val game = Game(
                        // Unassigned means create and the server assigns the real id — the same sentinel
                        // the challenge form uses; a real id means update that game.
                        gameId = existing.map(_.gameId).getOrElse(GameId.unassigned),
                        gameType = gameType.now(),
                        name = name.now().trim,
                        // Left blank, the game is shown by its name -- the server does the same.
                        displayName = Option(displayName.now().trim).filter(_.nonEmpty).getOrElse(name.now().trim),
                        description = description.now().trim,
                        url = url.now().trim,
                        // A game nobody can see is not what "create a game" means, and `refreshGames` only
                        // asks for active ones — creating it inactive would look like the button did nothing.
                        // An edit says whether it is disabled.
                        isActive = existing.isEmpty || !disabled.now(),
                        roles = roleModels,
                        parameters = parameterModels,
                        // Who the engine is: the name its API key is filed under, which is what a callback
                        // from it is matched against.
                        externalId = engineIdentity.now().trim,
                        timeoutAction = timeoutAction.now(),
                        minPlayers = range.map(_._1),
                        maxPlayers = range.flatMap(_._2),
                        moveType = if (range.isDefined) MoveType.Simultaneous else moveType.now(),
                        maxTurns = turns,
                        isTrusted = trusted.now(),
                        canAnyoneMakeRated = anyoneRates.now(),
                        roleBids = bids,
                        characterUrl = Option
                            .when(gameType.now() == GameType.Character)(characterUrl.now().trim)
                            .filter(_.nonEmpty)
                      )

                      // A save can be answered after a sign-out, and by then the dialog open may be the next
                      // player's: an answer from an earlier session closes nothing, opens nothing, writes
                      // nothing into the store and leaves the banner alone. See `Store.runSignedIn`.
                      // The active games come back with it, for the menu; the save's own answer is written over them.
                      Store.runSignedIn(
                        Store
                            .act(
                              action = ApiClient.createGame(game, Option(apiKey.now().trim).filter(_.nonEmpty), _),
                              kind = ActionKind.SaveGame,
                              extra =
                                  if (existing.isEmpty)
                                      Seq(Listed.GameScreen(gameId = None, frame = Store.completedFrame.now()))
                                  else Nil,
                              // The game is put in the store before its screen is shown, so that the screen finds it
                              // there rather than looking it up; the answer below puts it there again, harmlessly.
                              goTo = _.filter(_ => existing.isEmpty && opensMade()).map { saved =>
                                  Store.gameSaved(saved)
                                  Store.Page.OneGame(saved.gameId)
                              }
                            )
                            .collect { case Some(saved) => saved },
                        busy
                      ) { saved =>
                          // Cleared either way: it has been sent, and an edit saved again should not resend it.
                          apiKey.set("")
                          if (existing.isEmpty) {
                              name.set("")
                              displayName.set("")
                              description.set("")
                              url.set("")
                              engineIdentity.set("")
                              characterUrl.set("")
                              trusted.set(false)
                              anyoneRates.set(false)
                              roleless.set(false)
                              minPlayers.set("2")
                              maxPlayers.set("")
                              moveType.set(MoveType.Sequential)
                              maxTurns.set("")
                              bidWins.set(None)
                              bidCaption.set("")
                              minBid.set("0")
                              maxBid.set("")
                              roles.set(List(emptyRole))
                              parameters.set(Nil)
                          } else {
                              // Re-drafted from what came back, so that roles added by this save carry the ids
                              // the insert gave them — without which saving twice would ask to add them again.
                              roles.set(saved.roles.map(draftOf).toList)
                              parameters.set(
                                saved.parameters.map(p => draftOf(p.asInstanceOf[GameParameter[String]])).toList
                              )
                          }
                          // Both copies of the game list, because a game saved while deactivated is in
                          // neither the active one nor reachable by `ensureGame` — its own screen would
                          // otherwise go on showing what it was before this save, and reopening this
                          // form would submit that. See `Store.gameSaved`. Before `onSaved`, so that a
                          // dialog's next step -- the new game's screen -- finds the game already there.
                          Store.gameSaved(saved)
                          onSaved(saved)
                      }
              }
          }
        )
    }
}
