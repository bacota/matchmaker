package com.vivi.matchmaker.ui

import munit.FunSuite
import com.vivi.matchmaker.model._

/** An action's `include` as `Store.includeFor` builds it ([[Includes]]): what the action may change, kept to what the
  * store holds, with the screens a click goes to in place of the lists they carry.
  */
class IncludesSpec extends FunSuite {

    private val game = GameId(1)
    private val cup = TournamentId(2)

    private def holding(kinds: ListKind*): ListKind => Boolean = kinds.toSet.contains

    test("a kind the store does not hold is left out") {
        val included = Includes.of(
          kinds = ActionEffects.mayChange(ActionKind.Enter),
          gameId = Some(game),
          tournamentId = Some(cup),
          holdings = Includes.Holdings(isHeld = holding(ListKind.MyTournaments, ListKind.TournamentStandings))
        )
        assertEquals(included, Seq(Listed.MyTournaments, Listed.TournamentStandings))
    }

    test("a game's list is the action's game's, and the ended competitions are those of the frame shown") {
        val included = Includes.of(
          kinds = Set(ListKind.GameTournaments, ListKind.MyEndedTournaments, ListKind.EngineAccess),
          gameId = Some(game),
          tournamentId = None,
          holdings = Includes.Holdings(
            isHeld = _ => true,
            endedFrame = CompletedFrame.Month,
            codesThrough = Some(EngineAccessCodeId(9))
          )
        )
        assertEquals(
          included,
          Seq(
            Listed.MyEndedTournaments(CompletedFrame.Month),
            Listed.Tournaments(game),
            Listed.EngineAccess(game, Some(EngineAccessCodeId(9)))
          )
        )
        // No game, no game's list.
        assertEquals(
          Includes.of(
            kinds = Set(ListKind.GameTournaments),
            gameId = None,
            tournamentId = None,
            holdings = Includes.Holdings(isHeld = _ => true)
          ),
          Nil
        )
    }

    test("the competition is included only while its page is shown") {
        def withShown(shown: Option[TournamentId]) =
            Includes.of(
              kinds = Set(ListKind.Tournament),
              gameId = Some(game),
              tournamentId = Some(cup),
              holdings = Includes.Holdings(isHeld = _ => true, shownTournament = shown)
            )
        assertEquals(withShown(Some(cup)), Seq(Listed.OneTournament(game, cup)))
        assertEquals(withShown(Some(TournamentId(3))), Nil)
        assertEquals(withShown(None), Nil)
    }

    test("the history is the window shown, and none when no history of the caller's is shown") {
        val window = CompletedQuery(frame = CompletedFrame.Week, page = 1)
        def withHistory(history: Option[CompletedQuery]) =
            Includes.of(
              kinds = Set(ListKind.History),
              gameId = Some(game),
              tournamentId = None,
              holdings = Includes.Holdings(isHeld = _ => true, history = history)
            )
        assertEquals(withHistory(Some(window)), Seq(Listed.History(window)))
        assertEquals(withHistory(None), Nil)
    }

    test("a screen in extra drops the lists it carries") {
        val included = Seq(
          Listed.OneTournament(game, cup),
          Listed.MyTournaments,
          Listed.Tournaments(game),
          Listed.TournamentModels(game)
        )
        val page = Listed.TournamentScreen(game, Some(cup))
        assertEquals(
          Includes.withExtra(included, Seq(page)),
          Seq(Listed.MyTournaments, Listed.Tournaments(game), page)
        )
        val screen = Listed.GameScreen(Some(game), CompletedFrame.Day)
        assertEquals(
          Includes.withExtra(included, Seq(screen)),
          Seq(Listed.OneTournament(game, cup), Listed.MyTournaments, screen)
        )
        // Another game's screen carries none of this one's.
        val elsewhere = Listed.GameScreen(Some(GameId(5)), CompletedFrame.Day)
        assertEquals(Includes.withExtra(included, Seq(elsewhere)), included :+ elsewhere)
    }

    test("the main page carries the caller's lists, its history only when it was asked with one") {
        val window = CompletedQuery()
        val home: Listed.Home = Listed.Home(query = Some(window), endedFrame = CompletedFrame.Day, isWithGames = true)
        val included = Seq(
          Listed.Due,
          Listed.Running,
          Listed.History(window),
          Listed.MyEndedTournaments(CompletedFrame.Day),
          Listed.Games,
          Listed.BarredGames
        )
        assertEquals(Includes.withExtra(included, Seq(home)), Seq(Listed.BarredGames, home))
        val bare = home.copy(query = None, isWithGames = false)
        assertEquals(
          Includes.withExtra(included, Seq(bare)),
          Seq(Listed.History(window), Listed.Games, Listed.BarredGames, bare)
        )
    }
}
