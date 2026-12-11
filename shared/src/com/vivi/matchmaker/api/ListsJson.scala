package com.vivi.matchmaker.api

import upickle.default.{ReadWriter, Reader, Writer, macroRW, read, readwriter, writeJs}
import com.vivi.matchmaker.model._
import Json.given
import TournamentJson.given

/** One list read back with an action's answer, or how reading it failed: `Got` its own route's answer, or `Failed` with
  * the status and message that route would have answered with. The action is committed either way.
  */
enum Read[+A] {
    case Got(value: A)
    case Failed(status: Int, message: String) extends Read[Nothing]
}

/** A list read back with an action, beside what was asked for it: one case per [[Listed]] case, carrying that list's
  * own route's answer.
  */
enum ListedAnswer {
    case Home(asked: Listed.Home, read: Read[TournamentJson.HomeScreen])
    case GameScreen(asked: Listed.GameScreen, read: Read[TournamentJson.GameScreen])
    case TournamentScreen(asked: Listed.TournamentScreen, read: Read[TournamentJson.TournamentScreen])
    case Due(read: Read[Seq[MatchSummary]])
    case Running(read: Read[RunningMatches])
    case History(asked: Listed.History, read: Read[Json.MyCompletedPage])
    case TournamentStandings(read: Read[Seq[TournamentStanding]])
    case MyTournaments(read: Read[Seq[TournamentSummary]])
    case MyEndedTournaments(asked: Listed.MyEndedTournaments, read: Read[Seq[TournamentSummary]])
    case TournamentChoices(read: Read[Seq[TournamentChoice]])
    case Tournaments(asked: Listed.Tournaments, read: Read[Seq[TournamentSummary]])
    case OneTournament(asked: Listed.OneTournament, read: Read[TournamentDetail])
    case TournamentModels(asked: Listed.TournamentModels, read: Read[Seq[TournamentModel]])
    case AllTournamentModels(read: Read[Seq[TournamentModel]])
    case BarredGames(read: Read[Seq[GameId]])
    case EngineAccess(asked: Listed.EngineAccess, read: Read[com.vivi.matchmaker.model.EngineAccess])
    case Games(read: Read[Seq[Game]])
    case NotificationSettings(read: Read[com.vivi.matchmaker.model.NotificationSettings])

    /** The list this answers. */
    def listed: Listed = this match {
        case Home(asked, _)               => asked
        case GameScreen(asked, _)         => asked
        case TournamentScreen(asked, _)   => asked
        case Due(_)                       => Listed.Due
        case Running(_)                   => Listed.Running
        case History(asked, _)            => asked
        case TournamentStandings(_)       => Listed.TournamentStandings
        case MyTournaments(_)             => Listed.MyTournaments
        case MyEndedTournaments(asked, _) => asked
        case TournamentChoices(_)         => Listed.TournamentChoices
        case Tournaments(asked, _)        => asked
        case OneTournament(asked, _)      => asked
        case TournamentModels(asked, _)   => asked
        case AllTournamentModels(_)       => Listed.AllTournamentModels
        case BarredGames(_)               => Listed.BarredGames
        case EngineAccess(asked, _)       => asked
        case Games(_)                     => Listed.Games
        case NotificationSettings(_)      => Listed.NotificationSettings
    }

    /** The failure, when this list could not be read. */
    def failure: Option[Read.Failed] = this match {
        case Home(_, f: Read.Failed)               => Some(f)
        case GameScreen(_, f: Read.Failed)         => Some(f)
        case TournamentScreen(_, f: Read.Failed)   => Some(f)
        case Due(f: Read.Failed)                   => Some(f)
        case Running(f: Read.Failed)               => Some(f)
        case History(_, f: Read.Failed)            => Some(f)
        case TournamentStandings(f: Read.Failed)   => Some(f)
        case MyTournaments(f: Read.Failed)         => Some(f)
        case MyEndedTournaments(_, f: Read.Failed) => Some(f)
        case TournamentChoices(f: Read.Failed)     => Some(f)
        case Tournaments(_, f: Read.Failed)        => Some(f)
        case OneTournament(_, f: Read.Failed)      => Some(f)
        case TournamentModels(_, f: Read.Failed)   => Some(f)
        case AllTournamentModels(f: Read.Failed)   => Some(f)
        case BarredGames(f: Read.Failed)           => Some(f)
        case EngineAccess(_, f: Read.Failed)       => Some(f)
        case Games(f: Read.Failed)                 => Some(f)
        case NotificationSettings(f: Read.Failed)  => Some(f)
        case _                                     => None
    }
}

/** An action's answer when its request named lists in `include`: what the route answers without it, absent for a route
  * that answers 204 without it, and each list asked for, read after the action committed.
  */
case class Acted[A](result: Option[A] = None, lists: Seq[ListedAnswer])

/** The codecs of the lists an action reads back (design/one-request-per-action-plan.md), beside [[TournamentJson]]
  * rather than in it, whose codecs these use: one object holding every codec grows past what the Scala.js compiler's
  * stack will take. Import `ListsJson.given` beside `Json.given` and `TournamentJson.given`.
  *
  * A `Listed` is an object named by its `list`, its arguments beside it: `{"list":"oneTournament","gameId":1,
  * "tournamentId":2}`. A `ListedAnswer` is `{"list":{...the Listed...},"value":...}` for a list read, and
  * `{"list":{...},"failed":{"status":404,"message":"..."}}` for one that failed.
  */
object ListsJson {
    given ReadWriter[CompletedQuery] = macroRW

    private def name(listed: Listed): String = listed match {
        case _: Listed.Home               => "home"
        case _: Listed.GameScreen         => "gameScreen"
        case _: Listed.TournamentScreen   => "tournamentScreen"
        case Listed.Due                   => "due"
        case Listed.Running               => "running"
        case _: Listed.History            => "history"
        case Listed.TournamentStandings   => "tournamentStandings"
        case Listed.MyTournaments         => "myTournaments"
        case _: Listed.MyEndedTournaments => "myEndedTournaments"
        case Listed.TournamentChoices     => "tournamentChoices"
        case _: Listed.Tournaments        => "tournaments"
        case _: Listed.OneTournament      => "oneTournament"
        case _: Listed.TournamentModels   => "tournamentModels"
        case Listed.AllTournamentModels   => "allTournamentModels"
        case Listed.BarredGames           => "barredGames"
        case _: Listed.EngineAccess       => "engineAccess"
        case Listed.Games                 => "games"
        case Listed.NotificationSettings  => "notificationSettings"
    }

    private def listedJs(listed: Listed): ujson.Value = {
        val fields: Seq[(String, ujson.Value)] = listed match {
            case Listed.Home(query, endedFrame, isWithGames) =>
                query.map(q => "query" -> writeJs(q)).toSeq ++ Seq(
                  "endedFrame" -> writeJs(endedFrame),
                  "isWithGames" -> ujson.Bool(isWithGames)
                )
            case Listed.GameScreen(gameId, frame) =>
                gameId.map(g => "gameId" -> writeJs(g)).toSeq :+ ("frame" -> writeJs(frame))
            case Listed.TournamentScreen(gameId, tournamentId) =>
                Seq("gameId" -> writeJs(gameId)) ++ tournamentId.map(t => "tournamentId" -> writeJs(t))
            case Listed.History(query)            => Seq("query" -> writeJs(query))
            case Listed.MyEndedTournaments(frame) => Seq("frame" -> writeJs(frame))
            case Listed.Tournaments(gameId)       => Seq("gameId" -> writeJs(gameId))
            case Listed.OneTournament(gameId, tournamentId) =>
                Seq("gameId" -> writeJs(gameId), "tournamentId" -> writeJs(tournamentId))
            case Listed.TournamentModels(gameId) => Seq("gameId" -> writeJs(gameId))
            case Listed.EngineAccess(gameId, codesThrough) =>
                Seq("gameId" -> writeJs(gameId)) ++ codesThrough.map(c => "codesThrough" -> writeJs(c))
            case _ => Nil
        }
        ujson.Obj.from(("list" -> ujson.Str(name(listed))) +: fields)
    }

    private def listedOf(js: ujson.Value): Listed = {
        val obj = js.obj
        def field[A: Reader](key: String): A = read[A](obj(key))
        def optional[A: Reader](key: String): Option[A] = obj.get(key).filterNot(_.isNull).map(read[A](_))
        // Strictly, unlike the shared codec, which reads a code it does not know as a day: a list asked for is read as
        // asked or refused, as its own route refuses a frame that is not one.
        def frame(key: String): CompletedFrame =
            CompletedFrame.fromCode(obj(key).str).getOrElse(throw upickle.core.Abort(s"no frame ${obj(key).str}"))
        obj("list").str match {
            case "home" =>
                Listed.Home(
                  query = optional[CompletedQuery]("query"),
                  endedFrame = frame("endedFrame"),
                  isWithGames = field[Boolean]("isWithGames")
                )
            case "gameScreen" => Listed.GameScreen(gameId = optional[GameId]("gameId"), frame = frame("frame"))
            case "tournamentScreen" =>
                Listed.TournamentScreen(
                  gameId = field[GameId]("gameId"),
                  tournamentId = optional[TournamentId]("tournamentId")
                )
            case "due"                 => Listed.Due
            case "running"             => Listed.Running
            case "history"             => Listed.History(field[CompletedQuery]("query"))
            case "tournamentStandings" => Listed.TournamentStandings
            case "myTournaments"       => Listed.MyTournaments
            case "myEndedTournaments"  => Listed.MyEndedTournaments(frame("frame"))
            case "tournamentChoices"   => Listed.TournamentChoices
            case "tournaments"         => Listed.Tournaments(field[GameId]("gameId"))
            case "oneTournament" =>
                Listed.OneTournament(
                  gameId = field[GameId]("gameId"),
                  tournamentId = field[TournamentId]("tournamentId")
                )
            case "tournamentModels"    => Listed.TournamentModels(field[GameId]("gameId"))
            case "allTournamentModels" => Listed.AllTournamentModels
            case "barredGames"         => Listed.BarredGames
            case "engineAccess" =>
                Listed.EngineAccess(
                  gameId = field[GameId]("gameId"),
                  codesThrough = optional[EngineAccessCodeId]("codesThrough")
                )
            case "games"                => Listed.Games
            case "notificationSettings" => Listed.NotificationSettings
            case other                  => throw upickle.core.Abort(s"no list called $other")
        }
    }

    given ReadWriter[Listed] = readwriter[ujson.Value].bimap(listedJs, listedOf)

    /* Untagged: a case of an enum is otherwise written with upickle's `$type`, which is no part of this format. */
    given ReadWriter[Read.Failed] = readwriter[ujson.Value].bimap(
      failed => ujson.Obj("status" -> ujson.Num(failed.status), "message" -> ujson.Str(failed.message)),
      json => Read.Failed(status = json("status").num.toInt, message = json("message").str)
    )

    private def readFields[A: Writer](r: Read[A]): Seq[(String, ujson.Value)] = r match {
        case Read.Got(value)     => Seq("value" -> writeJs(value))
        case failed: Read.Failed => Seq("failed" -> writeJs(failed))
    }

    private def readOf[A: Reader](obj: collection.Map[String, ujson.Value]): Read[A] =
        obj.get("failed") match {
            case Some(failed) => read[Read.Failed](failed)
            case None         => Read.Got(read[A](obj("value")))
        }

    given [A: ReadWriter]: ReadWriter[Read[A]] =
        readwriter[ujson.Value].bimap(r => ujson.Obj.from(readFields(r)), js => readOf[A](js.obj))

    private def answerJs(answer: ListedAnswer): ujson.Value = {
        val fields = answer match {
            case ListedAnswer.Home(_, r)               => readFields(r)
            case ListedAnswer.GameScreen(_, r)         => readFields(r)
            case ListedAnswer.TournamentScreen(_, r)   => readFields(r)
            case ListedAnswer.Due(r)                   => readFields(r)
            case ListedAnswer.Running(r)               => readFields(r)
            case ListedAnswer.History(_, r)            => readFields(r)
            case ListedAnswer.TournamentStandings(r)   => readFields(r)
            case ListedAnswer.MyTournaments(r)         => readFields(r)
            case ListedAnswer.MyEndedTournaments(_, r) => readFields(r)
            case ListedAnswer.TournamentChoices(r)     => readFields(r)
            case ListedAnswer.Tournaments(_, r)        => readFields(r)
            case ListedAnswer.OneTournament(_, r)      => readFields(r)
            case ListedAnswer.TournamentModels(_, r)   => readFields(r)
            case ListedAnswer.AllTournamentModels(r)   => readFields(r)
            case ListedAnswer.BarredGames(r)           => readFields(r)
            case ListedAnswer.EngineAccess(_, r)       => readFields(r)
            case ListedAnswer.Games(r)                 => readFields(r)
            case ListedAnswer.NotificationSettings(r)  => readFields(r)
        }
        ujson.Obj.from(("list" -> listedJs(answer.listed)) +: fields)
    }

    private def answerOf(js: ujson.Value): ListedAnswer = {
        val obj = js.obj
        listedOf(obj("list")) match {
            case asked: Listed.Home               => ListedAnswer.Home(asked, readOf(obj))
            case asked: Listed.GameScreen         => ListedAnswer.GameScreen(asked, readOf(obj))
            case asked: Listed.TournamentScreen   => ListedAnswer.TournamentScreen(asked, readOf(obj))
            case Listed.Due                       => ListedAnswer.Due(readOf(obj))
            case Listed.Running                   => ListedAnswer.Running(readOf(obj))
            case asked: Listed.History            => ListedAnswer.History(asked, readOf(obj))
            case Listed.TournamentStandings       => ListedAnswer.TournamentStandings(readOf(obj))
            case Listed.MyTournaments             => ListedAnswer.MyTournaments(readOf(obj))
            case asked: Listed.MyEndedTournaments => ListedAnswer.MyEndedTournaments(asked, readOf(obj))
            case Listed.TournamentChoices         => ListedAnswer.TournamentChoices(readOf(obj))
            case asked: Listed.Tournaments        => ListedAnswer.Tournaments(asked, readOf(obj))
            case asked: Listed.OneTournament      => ListedAnswer.OneTournament(asked, readOf(obj))
            case asked: Listed.TournamentModels   => ListedAnswer.TournamentModels(asked, readOf(obj))
            case Listed.AllTournamentModels       => ListedAnswer.AllTournamentModels(readOf(obj))
            case Listed.BarredGames               => ListedAnswer.BarredGames(readOf(obj))
            case asked: Listed.EngineAccess       => ListedAnswer.EngineAccess(asked, readOf(obj))
            case Listed.Games                     => ListedAnswer.Games(readOf(obj))
            case Listed.NotificationSettings      => ListedAnswer.NotificationSettings(readOf(obj))
        }
    }

    given ReadWriter[ListedAnswer] = readwriter[ujson.Value].bimap(answerJs, answerOf)

    given [A: ReadWriter]: ReadWriter[Acted[A]] = macroRW
}
