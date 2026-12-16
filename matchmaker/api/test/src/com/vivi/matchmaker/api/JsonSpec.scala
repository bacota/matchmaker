package com.vivi.matchmaker.api

import java.time.{Duration, Instant}
import munit.FunSuite
import upickle.default.{read, write}
import com.vivi.matchmaker.model._
import Json.given
import TournamentJson.given
import ListsJson.given

class JsonSpec extends FunSuite {

    test("ids are transparent numbers on the wire") {
        assertEquals(write(GameId(7)), "7")
        assertEquals(write(MatchId(12)), "12")
        assertEquals(read[CharacterId]("42"), CharacterId(42))
    }

    test("a Game round-trips, including its existential parameters") {
        val game = Game(
          gameId = GameId(1),
          gameType = GameType.Character,
          name = "name",
          displayName = "name",
          description = "description",
          url = "url",
          isActive = true,
          roles = Seq(
            GameRole(
              gameRoleId = GameRoleId(2),
              gameId = GameId(1),
              name = "role",
              roleType = RoleType.Required,
              displayName = "role"
            )
          ),
          parameters = Seq(
            GameParameter[String](
              gameId = GameId(1),
              gameParameterId = GameParameterId(3),
              name = "parameter",
              defaultValue = Some("default"),
              values = Seq(
                GameParameterValue(
                  gameId = GameId(1),
                  gameParameterId = GameParameterId(3),
                  value = "default",
                  displayName = "default"
                )
              ),
              displayName = "Parameter"
            )
          ),
          externalId = "secret"
        )

        val decoded = read[Game](write(game))
        assertEquals(decoded.gameId, game.gameId)
        assertEquals(decoded.roles, game.roles)
        assertEquals(decoded.parameters.size, 1)
        assertEquals(decoded.parameters.head.asInstanceOf[GameParameter[String]].defaultValue, Some("default"))
        assertEquals(decoded.parameters.head.displayName, "Parameter")
    }

    // A game without roles carries its range of players; a game with roles carries none, and writes none.
    test("a game without roles carries its range of players, and a game with roles has none") {
        val game = Game(
          gameId = GameId(1),
          gameType = GameType.Plain,
          name = "n",
          displayName = "n",
          description = "d",
          url = "u",
          isActive = true,
          roles = Seq.empty,
          parameters = Seq.empty,
          externalId = "boxing"
        )
        val open = game.copy(minPlayers = Some(3), maxPlayers = Some(8), moveType = MoveType.Simultaneous)
        val decoded = read[Game](write(open))
        assertEquals((decoded.minPlayers, decoded.maxPlayers), (Some(3), Some(8)))
        assert(decoded.isRoleless)
        val unlimited = read[Game](write(open.copy(maxPlayers = None)))
        assertEquals((unlimited.minPlayers, unlimited.maxPlayers), (Some(3), None))
        assert(!read[Game](write(game)).isRoleless)
        assert(!ujson.read(write(game)).obj.contains("minPlayers"))
    }

    test("a game carries its role bids, and a game without them writes none and reads back without") {
        val game = Game(
          gameId = GameId(1),
          gameType = GameType.Plain,
          name = "n",
          displayName = "n",
          description = "d",
          url = "u",
          isActive = true,
          roles = Seq.empty,
          parameters = Seq.empty,
          externalId = "stratego"
        )
        val bids = RoleBids(wins = BidWins.Low, displayName = "Moves to win", minBid = 1, maxBid = Some(1000))
        val decoded = read[Game](write(game.copy(roleBids = Some(bids))))
        assertEquals(decoded.roleBids, Some(bids))
        assertEquals(ujson.read(write(game.copy(roleBids = Some(bids))))("roleBids")("wins").str, "low")
        val high = RoleBids(wins = BidWins.High, displayName = "Bid", minBid = 0)
        assertEquals(read[Game](write(game.copy(roleBids = Some(high)))).roleBids, Some(high))
        assert(!ujson.read(write(game)).obj.contains("roleBids"))
        assertEquals(read[Game](write(game)).roleBids, None)
    }

    test("a seat's view carries its price once it holds its role, and whether it has stated its preferences") {
        val held = TournamentSeatView(
          entrantId = EntrantId(1),
          role = Some(GameRoleId(2)),
          isChoosing = false,
          chooseBy = None,
          bid = Some(39)
        )
        assertEquals(read[TournamentSeatView](write(held)), held)
        val waiting = held.copy(role = None, bid = None, hasStatedPreferences = true)
        assertEquals(read[TournamentSeatView](write(waiting)), waiting)
        assert(!ujson.read(write(waiting)).obj.contains("preferences"))
    }

    test("a preferences request carries rankings with bids, rankings without, and none") {
        val withBids = TournamentJson.PreferencesRequest(
          List(RolePreference(gameRoleId = GameRoleId(1), bid = Some(5)), RolePreference(gameRoleId = GameRoleId(2)))
        )
        assertEquals(read[TournamentJson.PreferencesRequest](write(withBids)), withBids)
        assertEquals(
          read[TournamentJson.PreferencesRequest]("""{"preferences":[{"gameRoleId":1,"bid":5},{"gameRoleId":2}]}"""),
          withBids
        )
        val rankedOnly = TournamentJson.PreferencesRequest(List(RolePreference(gameRoleId = GameRoleId(2))))
        assertEquals(read[TournamentJson.PreferencesRequest](write(rankedOnly)), rankedOnly)
        assertEquals(
          read[TournamentJson.PreferencesRequest]("""{"preferences":[]}"""),
          TournamentJson.PreferencesRequest(Nil)
        )
    }

    // The key rides in the save request beside the game's fields and is read apart from them, and a
    // game written out never has one to write: there is no field for it.
    test("a game save carries its API key beside the game, and a game never writes one") {
        val game = Game(
          gameId = GameId(1),
          gameType = GameType.Plain,
          name = "n",
          displayName = "n",
          description = "d",
          url = "u",
          isActive = true,
          roles = Seq.empty,
          parameters = Seq.empty,
          externalId = "boxing"
        )
        val body = ujson.write(ujson.Obj.from(ujson.read(write(game)).obj.toSeq :+ ("apiKey" -> ujson.Str("s3cret"))))

        assertEquals(read[Game](body).externalId, "boxing")
        assertEquals(read[Json.GameApiKeyField](body).apiKey, Some("s3cret"))
        assertEquals(read[Json.GameApiKeyField](write(game)).apiKey, None)
        assert(!write(game.copy(hasApiKey = true)).contains("s3cret"))
        assert(!write(game).contains("apiKey"))
    }

    /* Preferences and answers are plain objects, and must stay plain.
     *
     * upickle tags a case class that has *any* supertype with a `$type` discriminator -- sealed or
     * not. Giving `SeatNotifications` a parent shared with the chain's other answers, which is the
     * obvious way to let one policy ask either of them, silently rewrote the shape of this route's
     * body. Round-tripping cannot see it: write-then-read agrees with itself. Only JSON
     * written by hand, as a client writes it, shows it up -- which is what this asserts.
     */
    test("a seat's answers are an untagged object") {
        val seat = write(SeatNotifications.all(true))

        assert(!seat.contains("$type"), seat)

        // And so JSON with no tag reads back, which is what a client sends.
        assertEquals(
          read[SeatNotifications](
            """{"isNotifiedOfMatchStarted":true,"isNotifiedOfTurnTaken":false,"isNotifiedOfYourTurn":true,"isNotifiedOfMatchEnded":false}"""
          ),
          SeatNotifications(
            isNotifiedOfMatchStarted = true,
            isNotifiedOfTurnTaken = false,
            isNotifiedOfYourTurn = true,
            isNotifiedOfMatchEnded = false
          )
        )
        // Four fields, not eleven: the kinds about a challenge are not a seat's to answer, and a
        // body naming them is not a seat's settings.
        assertEquals(
          ujson.read(seat).obj.keySet,
          Set("isNotifiedOfMatchStarted", "isNotifiedOfTurnTaken", "isNotifiedOfYourTurn", "isNotifiedOfMatchEnded")
        )
    }

    test("a MatchSummary round-trips") {
        val summary = MatchSummary(
          gameId = GameId(1),
          matchId = MatchId(1),
          gameName = "game",
          description = "description",
          completedAt = Some(Instant.ofEpochSecond(3000)),
          isCancelled = false,
          isOwner = true,
          start = Instant.ofEpochSecond(1000),
          due = Some(Instant.ofEpochSecond(2000)),
          isPending = true,
          participantId = ParticipantId(5),
          characterId = Some(CharacterId(6))
        )
        assertEquals(read[MatchSummary](write(summary)), summary)
    }

    test("an opponent is written as the player it was before characters, with the character beside it") {
        val plain = Opponent(Some(PublicPlayer(PlayerId(2), "bob")))
        val inCharacter =
            Opponent(
              Some(PublicPlayer(PlayerId(2), "bob")),
              Some(CharacterName(characterId = CharacterId(7), gameId = GameId(1), name = "Joe"))
            )
        assertEquals(ujson.read(write(plain)), ujson.Obj("playerId" -> 2, "nickname" -> "bob"))
        // Still a player to a client that reads one, and the same opponent back to one that knows the character.
        assertEquals(read[PublicPlayer](write(inCharacter)), plain.player.get)
        assertEquals(read[Opponent](write(inCharacter)), inCharacter)
        assertEquals(read[Opponent](write(plain)), plain)
    }

    test("a seat nobody played is written as its character alone") {
        val nobody = Opponent(None, Some(CharacterName(characterId = CharacterId(7), gameId = GameId(1), name = "Joe")))
        assertEquals(ujson.read(write(nobody)).obj.keySet, Set("character"))
        assertEquals(read[Opponent](write(nobody)), nobody)
    }

    test("a Player and a Character round-trip") {
        val player = Player(playerId = PlayerId(1), nickname = "nickname", isAdmin = true, externalId = "sub-1")
        assertEquals(read[Player](write(player)), player)

        val character = Character[String](
          characterId = CharacterId(1),
          gameId = GameId(2),
          name = "name",
          description = "description",
          state = "state",
          playerId = Some(PlayerId(3))
        )
        assertEquals(read[Character[String]](write(character)), character)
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
            state = None,
            myPreferences = List(
              SeatPreferences(
                matchId = MatchId(9),
                preferences = List(RolePreference(gameRoleId = GameRoleId(1), bid = Some(30)))
              )
            )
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

    // ---- what players write (design/entry-and-turn-messages-plan.md) ----

    test("an entry reads its message, and one from a page that predates it as saying nothing") {
        assertEquals(read[TournamentJson.EnterRequest]("""{"message":"good luck"}""").message, Some("good luck"))
        assertEquals(read[TournamentJson.EnterRequest]("""{}""").message, None)
    }

    test("a move callback reads its message, and one from an engine that predates it as saying nothing") {
        val bare = """{"participantId":3,"takenAt":"2026-01-01T00:00:00Z","startedAt":"2026-01-01T00:00:00Z""""
        assertEquals(read[Json.MoveNotification](bare + ""","message":"gg"}""").message, Some("gg"))
        assertEquals(read[Json.MoveNotification](bare + "}").message, None)
    }
}
