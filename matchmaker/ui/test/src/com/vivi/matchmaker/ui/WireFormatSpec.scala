package com.vivi.matchmaker.ui

import java.time.{Duration, Instant}
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.matchmaker.api.{Json, TournamentJson}
import com.vivi.matchmaker.api.Json.given
import com.vivi.matchmaker.api.TournamentJson.given
import com.vivi.matchmaker.api.ListsJson.given
import com.vivi.matchmaker.api.{Acted, ListedAnswer, Read}
import com.vivi.matchmaker.model._

/** The shared wire format, compiled for Scala.js.
  *
  * The point is not that upickle works. It is that these codecs and the `java.time` values they depend on behave the
  * same in the browser as on the server — `Instant.parse` in particular is `scala-java-time`'s implementation here and
  * the JDK's there, and the API's own `ApiGatewaySpec` cannot notice a difference between them.
  */
class WireFormatSpec extends FunSuite {

    // The match is what the game-engine flow hands back to the browser, and the urls on it are the
    // only reason the UI can send a player to the game at all — an absent publicUrl must stay
    // absent rather than becoming an empty string.
    test("a match round-trips with the game engine's urls") {
        val played = Match(
          gameId = GameId(7),
          matchId = MatchId(1),
          tournamentId = TournamentId(3),
          description = "a friendly game",
          completedAt = Some(Instant.parse("2030-01-01T10:42:00Z")),
          isCancelled = false,
          start = Some(Instant.parse("2030-01-01T10:00:00Z")),
          timeLimit = Some(Duration.ofMinutes(30)),
          settings = "{}",
          isPublic = true,
          statusUrl = Some("https://engine.example.com/status/1"),
          playUrl = Some("https://engine.example.com/play/1"),
          publicUrl = None
        )

        assertEquals(read[Match](write(played)), played)
    }

    // Every match is a tournament's, whose owner's it is; the match carries no owner of its own.
    test("a match round-trips, carrying its tournament and no creator") {
        val created = Match(
          gameId = GameId(7),
          matchId = MatchId(1),
          tournamentId = TournamentId(3),
          description = "round 1",
          completedAt = None,
          start = Some(Instant.parse("2030-01-01T10:00:00Z")),
          timeLimit = None,
          settings = "{}"
        )

        val json = ujson.read(write(created))
        assertEquals(json("tournamentId").num.toLong, 3L)
        assert(!json.obj.contains("creator"))
        assertEquals(read[Match](write(created)), created)
    }

    test("a game round-trips, including the existential parameters field") {
        // `parameters` is `Seq[GameParameter[_]]`, which no macro can derive; `Json` pins it to
        // String. This is the codec most likely to break, so it is the one exercised in full.
        val game = Game(
          gameId = GameId(7),
          gameType = GameType.Character,
          name = "Chess",
          displayName = "Chess",
          description = "the usual",
          url = "https://example.com/chess",
          isActive = true,
          roles = Seq(
            GameRole(
              gameRoleId = GameRoleId(1),
              gameId = GameId(7),
              name = "white",
              roleType = RoleType.Required,
              displayName = "white"
            )
          ),
          parameters = Seq(
            GameParameter(
              gameId = GameId(7),
              gameParameterId = GameParameterId(2),
              name = "clock",
              defaultValue = Some("5+3"),
              values = Seq(
                GameParameterValue(
                  gameId = GameId(7),
                  gameParameterId = GameParameterId(2),
                  value = "10+0",
                  displayName = "Rapid",
                  comment = Some("ten minutes each")
                ),
                GameParameterValue(
                  gameId = GameId(7),
                  gameParameterId = GameParameterId(2),
                  value = "5+3",
                  displayName = "Blitz"
                )
              ),
              displayName = "Clock"
            )
          ),
          externalId = "secret"
        )

        val decoded = read[Game](write(game))

        assertEquals(decoded.gameId, game.gameId)
        assertEquals(decoded.roles, game.roles)
        assertEquals(decoded.parameters.size, 1)
        assertEquals(decoded.parameters.head.asInstanceOf[GameParameter[String]].defaultValue, Some("5+3"))
        assertEquals(
          decoded.parameters.head.values.map(v => (v.value.toString, v.displayName, v.comment)),
          Seq(("10+0", "Rapid", Some("ten minutes each")), ("5+3", "Blitz", None))
        )
        // The competition form offers a value under its display name, with its comment after it, and still sends the
        // engine the value.
        val choice = GameSettingsFields.parameterChoices(decoded).head
        assertEquals(choice.values.toSet, Set("10+0", "5+3"))
        assertEquals(choice.labelOf("10+0"), "Rapid")
        assertEquals(choice.optionText("10+0"), "Rapid — ten minutes each")
        assertEquals(choice.optionText("5+3"), "Blitz")
        assertEquals(GameSettingsFields.shownValue(Some(decoded), "clock", "10+0"), "Rapid")
        assertEquals(GameSettingsFields.shownValue(Some(decoded), "clock", "gone"), "gone")
    }

    // What the admin's "Add a game" form actually posts: no id yet, and both existential-typed
    // collections empty. An empty `parameters` is the case a codec pinned to GameParameter[String]
    // could plausibly get wrong without the round-trip above noticing.
    test("a game being created encodes with an unassigned id and no roles or parameters") {
        val game = Game(
          gameId = GameId.unassigned,
          gameType = GameType.Plain,
          name = "Go",
          displayName = "Go",
          description = "19x19",
          url = "https://example.com/go",
          isActive = true,
          roles = Seq.empty,
          parameters = Seq.empty,
          externalId = "generated-secret"
        )

        val json = ujson.read(write(game))
        assertEquals(json("gameId").num.toInt, 0)
        assertEquals(json("roles").arr.length, 0)
        assertEquals(json("parameters").arr.length, 0)

        val decoded = read[Game](write(game))
        assertEquals(decoded.gameId, GameId.unassigned)
        assertEquals(decoded.parameters, Seq.empty)
    }

    test("a tournament model carries its form overrides as an object of words, and of nulls for what is left out") {
        val model = TournamentModel(
          tournamentModelId = TournamentModelId("heats"),
          version = 3,
          name = "Heats",
          description = "",
          category = None,
          poolSize = None,
          hasLateEntries = false,
          design = com.vivi.matchmaker.model.tournament.TournamentDesign(Nil),
          formOverrides = Map("labels.competition.poolSize" -> Some("Heat size"), "labels.competition.live" -> None)
        )

        assert(
          write(model).contains(
            """"formOverrides":{"labels.competition.poolSize":"Heat size","labels.competition.live":null}"""
          ),
          write(model)
        )
        assertEquals(read[TournamentModel](write(model)), model)
    }

    test("ids are transparent on the wire, not wrapped in an object") {
        // A UI that sent {"value": 7} where the server expects 7 would fail only at runtime, so the
        // encoding is asserted rather than just the round trip.
        assertEquals(write(GameId(7)), "7")
        assertEquals(write(MatchId(12)), "12")
        assertEquals(read[PlayerId]("42"), PlayerId(42))
    }

    test("an instant survives the trip through scala-java-time") {
        val summary = MatchSummary(
          gameId = GameId(1),
          matchId = MatchId(1),
          gameName = "Chess",
          description = "d",
          completedAt = Some(Instant.parse("2026-08-09T09:30:00Z")),
          isCancelled = false,
          isOwner = true,
          start = Instant.parse("2026-08-07T12:00:00Z"),
          due = Some(Instant.parse("2026-08-08T12:00:00Z")),
          isPending = true,
          participantId = ParticipantId(3),
          characterId = Some(CharacterId(4))
        )

        val decoded = read[MatchSummary](write(summary))

        assertEquals(decoded.start, summary.start)
        assertEquals(decoded.due, summary.due)
        assertEquals(decoded.completedAt, summary.completedAt)
    }
}

class FormatSpec extends FunSuite {

    test("an instant is shown to the minute and marked as UTC") {
        assertEquals(Format.instant(Instant.parse("2026-08-07T12:34:56Z")), "2026-08-07 12:34:56 UTC")
    }

    test("sub-second precision is dropped rather than shown") {
        assertEquals(Format.instant(Instant.parse("2026-08-07T12:34:56.789Z")), "2026-08-07 12:34:56 UTC")
    }
    test("a seat's Elo is its rating as the match began, with the match's change when it was rated") {
        assertEquals(Format.elo(1500, None), "Elo 1500")
        assertEquals(Format.elo(1500, Some(16)), "Elo 1500 (+16)")
        assertEquals(Format.elo(1500, Some(-16)), "Elo 1500 (\u221216)")
        assertEquals(Format.elo(1500, Some(0)), "Elo 1500 (\u00b10)")
    }

    test("a result row's Elo round-trips, and its change is absent for a match that was not rated") {
        val rated = Json.ParticipantResultView(
          gameId = GameId(1),
          matchId = MatchId(1),
          participantId = ParticipantId(2),
          nickname = "alice",
          roleName = Some("First"),
          rank = Some(1),
          scores = Map.empty,
          isWinner = true,
          eloStart = 1500,
          eloDelta = Some(16)
        )
        assertEquals(read[Json.ParticipantResultView](write(rated)), rated)
        val friendly = rated.copy(eloDelta = None)
        assertEquals(read[Json.ParticipantResultView](write(friendly)), friendly)
    }

    test("numeric parameter values are offered low to high, not in text order") {
        assertEquals(Format.parameterValues(Seq("10", "25", "3", "12", "9")), Seq("3", "9", "10", "12", "25"))
    }

    test("decimals and negatives are numbers too") {
        assertEquals(Format.parameterValues(Seq("1.5", "-2", "10", "0.25")), Seq("-2", "0.25", "1.5", "10"))
    }

    test("parameter values that are not all numbers are offered in text order") {
        assertEquals(Format.parameterValues(Seq("5x5", "3x3", "4x4")), Seq("3x3", "4x4", "5x5"))
        assertEquals(Format.parameterValues(Seq("10", "fast", "3")), Seq("10", "3", "fast"))
    }

    test("the caller's completed page round-trips, with no results and with some") {
        val empty = Json.MyCompletedPage(
          page = CompletedPage(
            matches = Seq.empty,
            frame = CompletedFrame.Day,
            page = 1,
            asOf = Instant.parse("2030-01-08T00:00:00Z"),
            from = Instant.parse("2030-01-06T00:00:00Z"),
            until = Instant.parse("2030-01-07T00:00:00Z"),
            hasOlder = true
          ),
          results = Seq.empty
        )
        assertEquals(read[Json.MyCompletedPage](write(empty)), empty)
        val withResults = empty.copy(results =
            Seq(
              Json.ParticipantResultView(
                gameId = GameId(1),
                matchId = MatchId(3),
                participantId = ParticipantId(4),
                nickname = "ann",
                roleName = Some("First"),
                rank = Some(1),
                scores = Map("points" -> ujson.Num(3)),
                isWinner = true,
                eloDelta = Some(16)
              )
            )
        )
        assertEquals(read[Json.MyCompletedPage](write(withResults)), withResults)
        val owed = withResults.copy(owedResults = Seq(OwedMatch(gameId = GameId(1), matchId = MatchId(3))))
        assertEquals(read[Json.MyCompletedPage](write(owed)), owed)
        // Left out when there are none, so an older reader's shape is unchanged.
        assert(!ujson.read(write(withResults)).obj.contains("owedResults"))
    }

    test("a game screen round-trips, and leaves out the formats and the standing it does not have") {
        val ann = PublicPlayer(PlayerId(2), "ann")
        val rating = EloRating(player = ann, rating = 1516, matches = 1, rank = Some(1), record = MatchRecord(wins = 1))
        val full = TournamentJson.GameScreen(
          due = Seq.empty,
          running = RunningMatches(
            matches = Nil,
            mayHaveEnded = List(OwedMatch(gameId = GameId(1), matchId = MatchId(6)))
          ),
          myTournaments = Seq.empty,
          tournamentChoices = Seq.empty,
          completed = Json.MyCompletedPage(
            page = CompletedPage(
              matches = Seq.empty,
              frame = CompletedFrame.Week,
              page = 0,
              asOf = Instant.parse("2030-01-08T00:00:00Z"),
              from = Instant.parse("2030-01-01T00:00:00Z"),
              until = Instant.parse("2030-01-08T00:00:00Z"),
              hasOlder = false
            ),
            results = Seq(
              Json.ParticipantResultView(
                gameId = GameId(1),
                matchId = MatchId(3),
                participantId = ParticipantId(4),
                nickname = "ann",
                roleName = None,
                rank = Some(1),
                scores = Map("points" -> ujson.Num(3)),
                isWinner = true
              )
            )
          ),
          tournaments = Seq.empty,
          tournamentModels = Seq.empty,
          allTournamentModels = Some(Seq.empty),
          characters = Seq.empty,
          admins = Seq(GameAdmin(player = ann, grantedBy = PublicPlayer(PlayerId(1), "root"))),
          barredGames = Seq(GameId(5)),
          leaderboard = Leaderboard(ratings = List(rating), hasMore = false),
          standing = Some(rating),
          publicMatches = PublicMatches(matches = Nil, hasMore = true)
        )
        assertEquals(read[TournamentJson.GameScreen](write(full)), full)

        val plain = full.copy(allTournamentModels = None, standing = None)
        val written = ujson.read(write(plain)).obj
        assert(!written.contains("allTournamentModels"))
        assert(!written.contains("standing"))
        assertEquals(read[TournamentJson.GameScreen](write(plain)), plain)
    }

    test("a main page round-trips, and so does an empty one") {
        val game = Game(
          gameId = GameId(1),
          gameType = GameType.Plain,
          name = "name",
          displayName = "name",
          description = "description",
          url = "url",
          isActive = true,
          roles = Seq.empty,
          parameters = Seq.empty,
          externalId = "secret"
        )
        val summary = MatchSummary(
          gameId = GameId(1),
          matchId = MatchId(1),
          gameName = "game",
          description = "description",
          completedAt = None,
          isCancelled = false,
          isOwner = true,
          start = Instant.ofEpochSecond(1000),
          due = Some(Instant.ofEpochSecond(2000)),
          isPending = true,
          participantId = ParticipantId(5),
          characterId = None
        )
        val empty = TournamentJson.HomeScreen(
          due = Seq.empty,
          running = RunningMatches.empty,
          completed = None,
          myTournaments = Seq.empty,
          myEndedTournaments = Seq.empty,
          tournamentChoices = Seq.empty,
          tournamentStandings = Seq.empty,
          games = None
        )
        assertEquals(read[TournamentJson.HomeScreen](write(empty)), empty)

        val window = Json.MyCompletedPage(
          page = CompletedPage(
            matches = Seq.empty,
            frame = CompletedFrame.Day,
            page = 0,
            asOf = Instant.parse("2030-01-08T00:00:00Z"),
            from = Instant.parse("2030-01-07T00:00:00Z"),
            until = Instant.parse("2030-01-08T00:00:00Z"),
            hasOlder = false
          ),
          results = Seq.empty
        )

        val full = empty.copy(
          due = Seq(summary),
          running = RunningMatches(
            matches = List(summary),
            mayHaveEnded = List(OwedMatch(gameId = summary.gameId, matchId = summary.matchId))
          ),
          completed = Some(window),
          tournamentChoices = Seq(
            TournamentChoice(
              gameId = GameId(1),
              tournamentId = TournamentId(2),
              tournamentName = "cup",
              gameName = "game",
              matchId = MatchId(1),
              chooseBy = Some(Instant.ofEpochSecond(4000))
            )
          ),
          tournamentStandings = Seq(
            TournamentStanding(
              gameId = GameId(1),
              tournamentId = TournamentId(2),
              tournamentName = "cup",
              gameName = "game",
              status = TournamentStatus.Running,
              entrantId = EntrantId(3),
              characterName = None,
              seed = Some(1),
              stratum = None,
              isEliminated = false,
              entrants = 4,
              finalRank = None
            )
          ),
          games = Some(Seq(game))
        )
        val decoded = read[TournamentJson.HomeScreen](write(full))
        // A game is compared by what it says rather than whole: its engine identity is not sent.
        assertEquals(decoded.copy(games = None), full.copy(games = None))
        assertEquals(decoded.games.map(_.map(g => (g.gameId, g.name))), Some(Seq(game.gameId -> game.name)))
    }

    test("a competition's page round-trips") {
        val screen = TournamentJson.TournamentScreen(
          detail = TournamentDetail(
            summary = TournamentSummary(
              tournament = Tournament(
                gameId = GameId(1),
                tournamentId = TournamentId(2),
                name = "cup",
                description = "",
                owner = PlayerId(3),
                tournamentModelId = TournamentModelId("SM"),
                defaultPoolSize = Some(2),
                settings = TournamentSettings()
              ),
              gameName = "game",
              ownerNickname = "ann",
              entrants = 0,
              isOwner = true,
              isEntered = false,
              isInvited = false
            ),
            gameType = GameType.Character,
            design = com.vivi.matchmaker.model.tournament.TournamentDesign(Nil),
            entries = Nil,
            invited = List(PlayerName(playerId = PlayerId(4), nickname = "bob")),
            state = None
          ),
          tournamentModels = Seq.empty,
          admins =
              Seq(GameAdmin(player = PublicPlayer(PlayerId(3), "ann"), grantedBy = PublicPlayer(PlayerId(1), "root"))),
          barredGames = Seq(GameId(5)),
          characters = Seq.empty
        )
        assertEquals(read[TournamentJson.TournamentScreen](write(screen)), screen)
    }

    test("a player's page and a character's page round-trip") {
        val summary = MatchSummary(
          gameId = GameId(1),
          matchId = MatchId(1),
          gameName = "game",
          description = "description",
          completedAt = None,
          isCancelled = false,
          isOwner = false,
          start = Instant.ofEpochSecond(1000),
          due = None,
          isPending = false,
          participantId = ParticipantId(5),
          characterId = Some(CharacterId(6))
        )
        val player = Json.PlayerScreen(
          running = Seq(summary),
          publicMatches = PublicMatches(
            matches = List(summary.copy(lastTurn = Some(Instant.ofEpochSecond(2000)))),
            hasMore = true
          ),
          records = Seq(
            GameRecord(
              gameId = GameId(1),
              overall = MatchRecord(wins = 3, losses = 2, draws = 1, forfeitWins = 1),
              roles = List(RoleRecord(roleId = GameRoleId(4), record = MatchRecord(wins = 3, forfeitWins = 1)))
            )
          )
        )
        assertEquals(read[Json.PlayerScreen](write(player)), player)
        val character = Json.CharacterScreen(
          profile = CharacterProfile(
            character = CharacterName(characterId = CharacterId(6), gameId = GameId(1), name = "Iron"),
            gameName = "game",
            description = "",
            owner = Some(PublicPlayer(PlayerId(2), "ann"))
          ),
          publicMatches = PublicMatches(matches = Nil, hasMore = false)
        )
        assertEquals(read[Json.CharacterScreen](write(character)), character)
    }

    test("every list an action can name, and every answer to one, round-trips; so does an action's answer") {
        val home: Listed.Home = Listed.Home(
          query = Some(
            CompletedQuery(frame = CompletedFrame.Week, page = 1, asOf = Some(Instant.parse("2030-01-08T00:00:00Z")))
          ),
          endedFrame = CompletedFrame.Month,
          isWithGames = false
        )
        val listed = Seq[Listed](
          home,
          home.copy(query = None, isWithGames = true),
          Listed.GameScreen(gameId = Some(GameId(1)), frame = CompletedFrame.Year),
          Listed.TournamentScreen(gameId = GameId(1), tournamentId = Some(TournamentId(2))),
          Listed.TournamentScreen(gameId = GameId(1), tournamentId = None),
          Listed.Due,
          Listed.Running,
          Listed.History(
            CompletedQuery(frame = CompletedFrame.Week, page = 2, asOf = Some(Instant.parse("2030-01-08T00:00:00Z")))
          ),
          Listed.TournamentStandings,
          Listed.MyTournaments,
          Listed.MyEndedTournaments(CompletedFrame.Week),
          Listed.TournamentChoices,
          Listed.Tournaments(GameId(1)),
          Listed.OneTournament(gameId = GameId(1), tournamentId = TournamentId(2)),
          Listed.TournamentModels(GameId(1)),
          Listed.AllTournamentModels,
          Listed.BarredGames,
          Listed.EngineAccess(gameId = GameId(1), codesThrough = Some(EngineAccessCodeId(4))),
          Listed.EngineAccess(gameId = GameId(1), codesThrough = None),
          Listed.Games,
          Listed.NotificationSettings
        )
        assertEquals(read[Seq[Listed]](write[Seq[Listed]](listed)), listed)
        intercept[Exception](read[Listed]("""{"list":"myEndedTournaments","frame":"aeon"}"""))
        intercept[Exception](read[Listed]("""{"list":"nothing"}"""))

        val failed = Read.Failed(status = 404, message = "there is no such competition")
        val summary = TournamentSummary(
          tournament = Tournament(
            gameId = GameId(1),
            tournamentId = TournamentId(2),
            name = "cup",
            description = "",
            owner = PlayerId(3),
            tournamentModelId = TournamentModelId("SM"),
            defaultPoolSize = Some(2),
            settings = TournamentSettings()
          ),
          gameName = "game",
          ownerNickname = "ann",
          entrants = 0,
          isOwner = true,
          isEntered = false,
          isInvited = false
        )
        val answers = Seq[ListedAnswer](
          ListedAnswer.Home(
            home,
            Read.Got(
              TournamentJson.HomeScreen(
                due = Seq.empty,
                running = RunningMatches.empty,
                myTournaments = Seq(summary),
                myEndedTournaments = Seq.empty,
                tournamentChoices = Seq.empty,
                tournamentStandings = Seq.empty
              )
            )
          ),
          ListedAnswer.GameScreen(Listed.GameScreen(gameId = Some(GameId(1)), frame = CompletedFrame.Day), failed),
          ListedAnswer.TournamentScreen(Listed.TournamentScreen(GameId(1), None), failed),
          ListedAnswer.Due(Read.Got(Seq.empty)),
          ListedAnswer.Running(Read.Got(RunningMatches.empty)),
          ListedAnswer.History(Listed.History(CompletedQuery()), failed),
          ListedAnswer.TournamentStandings(Read.Got(Seq.empty)),
          ListedAnswer.MyTournaments(Read.Got(Seq(summary))),
          ListedAnswer.MyEndedTournaments(Listed.MyEndedTournaments(CompletedFrame.Day), Read.Got(Seq.empty)),
          ListedAnswer.TournamentChoices(failed),
          ListedAnswer.Tournaments(Listed.Tournaments(GameId(1)), Read.Got(Seq(summary))),
          ListedAnswer.OneTournament(Listed.OneTournament(GameId(1), TournamentId(2)), failed),
          ListedAnswer.TournamentModels(Listed.TournamentModels(GameId(1)), Read.Got(Seq.empty)),
          ListedAnswer.AllTournamentModels(failed),
          ListedAnswer.BarredGames(Read.Got(Seq(GameId(5)))),
          ListedAnswer.EngineAccess(Listed.EngineAccess(GameId(1), None), failed),
          ListedAnswer.Games(Read.Got(Seq.empty)),
          ListedAnswer.NotificationSettings(failed)
        )
        assertEquals(read[Seq[ListedAnswer]](write[Seq[ListedAnswer]](answers)), answers)
        assertEquals(answers.map(_.listed).distinct.size, answers.size)
        assertEquals(read[Read[Int]](write[Read[Int]](failed)), failed)
        // Untagged on the wire, as a route's own error body is.
        assertEquals(
          ujson.read(write[Read[Int]](failed)),
          ujson.Obj("failed" -> ujson.Obj("status" -> 404, "message" -> "there is no such competition"))
        )

        val withResult = Acted(result = Some(GameId(7)), lists = answers.take(2))
        assertEquals(read[Acted[GameId]](write[Acted[GameId]](withResult)), withResult)
        val without = Acted[Unit](lists = Seq.empty)
        assert(!ujson.read(write[Acted[Unit]](without)).obj.contains("result"))
        assertEquals(read[Acted[Unit]](write[Acted[Unit]](without)), without)
    }

    test("the follow-up's request and answer round-trip") {
        val owed = Seq(OwedMatch(gameId = GameId(1), matchId = MatchId(2)))
        val asked = Json.OwedRequest(running = owed, completed = Seq.empty)
        assertEquals(read[Json.OwedRequest](write(asked)), asked)
        assertEquals(
          read[Json.OwedRequest]("""{"completed":[{"gameId":1,"matchId":2}]}"""),
          Json.OwedRequest(completed = owed)
        )
        val checked = OwedChecked(isEnded = true, isRecovered = false)
        assertEquals(read[OwedChecked](write(checked)), checked)
        val running = RunningMatches(matches = Nil, mayHaveEnded = owed.toList)
        assertEquals(read[RunningMatches](write(running)), running)
        // With a challenge's match not yet begun, and as a server from before those were listed answers.
        val pending = running.copy(pending =
            List(
              PendingMatch(
                gameId = GameId(1),
                matchId = MatchId(3),
                tournamentId = TournamentId(4),
                gameName = "Chess",
                challengeName = "Friday game",
                opponents = List("perch"),
                isChoosingSides = true,
                waitingOn = List("perch")
              )
            )
        )
        assertEquals(read[RunningMatches](write(pending)), pending)
        assertEquals(read[RunningMatches]("{\"matches\":[],\"mayHaveEnded\":[]}"), RunningMatches.empty)
    }
}
