package com.vivi.matchmaker.ui

import com.vivi.matchmaker.model._

/** An action's `include`, built from what the action may change (`ActionEffects`) and what the store holds
  * (design/action-effects-table-plan.md): `Store.includeFor` gathers the holdings and calls [[of]]; `Store.act` adds
  * where the click goes with [[withExtra]].
  *
  * The table decides what changed, and the store what is on screen: a kind is included only while the store holds that
  * list, since a held list is what a screen draws without asking, and one it does not hold is asked for by the next
  * screen that shows it.
  *
  * Apart from `Store` so that it can be tested without one: `Store` reads the browser's storage as it starts.
  */
private[ui] object Includes {

    /** What the store holds, for the one game and competition an action is about.
      *
      * `isHeld` says whether the store holds a kind of list -- for a game's kinds, that game's. `history` is the window
      * of the caller's own history on screen, as `loadHome` asks for it, `None` when none is shown. `shownTournament`
      * is the competition whose page is open. `endedFrame` is the frame the ended competitions are shown for, and
      * `codesThrough` how far down the game's engine's live codes have been paged.
      */
    case class Holdings(
        isHeld: ListKind => Boolean,
        endedFrame: CompletedFrame = CompletedFrame.Day,
        history: Option[CompletedQuery] = None,
        shownTournament: Option[TournamentId] = None,
        codesThrough: Option[EngineAccessCodeId] = None
    )

    /** The lists of the kinds in `kinds` that the store holds, for the action's game and competition, in the table's
      * order.
      */
    def of(
        kinds: Set[ListKind],
        gameId: Option[GameId],
        tournamentId: Option[TournamentId],
        holdings: Holdings
    ): Seq[Listed] = {
        def held(kind: ListKind)(listed: => Listed): Option[Listed] = Option.when(holdings.isHeld(kind))(listed)
        def ofGame(kind: ListKind)(listed: GameId => Listed): Option[Listed] =
            gameId.filter(_ => holdings.isHeld(kind)).map(listed)
        ListKind.values.toList.filter(kinds.contains).flatMap {
            case kind @ ListKind.Due                  => held(kind)(Listed.Due)
            case kind @ ListKind.Running              => held(kind)(Listed.Running)
            case ListKind.History                     => holdings.history.map(Listed.History(_))
            case kind @ ListKind.MyTournaments        => held(kind)(Listed.MyTournaments)
            case kind @ ListKind.MyEndedTournaments   => held(kind)(Listed.MyEndedTournaments(holdings.endedFrame))
            case kind @ ListKind.TournamentChoices    => held(kind)(Listed.TournamentChoices)
            case kind @ ListKind.TournamentStandings  => held(kind)(Listed.TournamentStandings)
            case kind @ ListKind.GameTournaments      => ofGame(kind)(Listed.Tournaments(_))
            case kind @ ListKind.TournamentModels     => ofGame(kind)(Listed.TournamentModels(_))
            case kind @ ListKind.AllTournamentModels  => held(kind)(Listed.AllTournamentModels)
            case kind @ ListKind.BarredGames          => held(kind)(Listed.BarredGames)
            case kind @ ListKind.EngineAccess         => ofGame(kind)(Listed.EngineAccess(_, holdings.codesThrough))
            case kind @ ListKind.Games                => held(kind)(Listed.Games)
            case kind @ ListKind.NotificationSettings => held(kind)(Listed.NotificationSettings)
            // Only while its page is open: elsewhere the competition is a row of a list, read with that list.
            case ListKind.Tournament =>
                for {
                    g <- gameId
                    t <- tournamentId
                    if holdings.shownTournament.contains(t)
                } yield Listed.OneTournament(g, t)
        }
    }

    /** `included` and the screens in `extra`, where the click goes, without a list one of those screens already
      * carries: nothing is asked for twice.
      */
    def withExtra(included: Seq[Listed], extra: Seq[Listed]): Seq[Listed] =
        included.filterNot(listed => extra.exists(carries(_, listed))) ++ extra

    /** Whether `screen`'s answer carries `listed`, as its sections in `Store` commit it. */
    def carries(screen: Listed, listed: Listed): Boolean = (screen, listed) match {
        case (Listed.Home(query, frame, isWithGames), _) =>
            listed match {
                case Listed.Due | Listed.Running | Listed.MyTournaments | Listed.TournamentChoices |
                    Listed.TournamentStandings =>
                    true
                case Listed.MyEndedTournaments(f) => f == frame
                case Listed.History(q)            => query.exists(_.gameId == q.gameId)
                case Listed.Games                 => isWithGames
                case _                            => false
            }
        case (Listed.GameScreen(g, _), _) =>
            listed match {
                // Nothing for the game a save makes, whose lists nothing holds before it is made.
                case Listed.Tournaments(h)      => g.contains(h)
                case Listed.TournamentModels(h) => g.contains(h)
                case Listed.BarredGames         => true
                case Listed.History(q)          => g.exists(q.gameId.contains)
                case _                          => false
            }
        case (Listed.TournamentScreen(g, t), _) =>
            listed match {
                case Listed.OneTournament(h, u) => h == g && t.contains(u)
                case Listed.TournamentModels(h) => h == g
                case Listed.BarredGames         => true
                case _                          => false
            }
        case _ => false
    }
}
