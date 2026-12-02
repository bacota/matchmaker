package com.vivi.matchmaker.api

import scala.util.Try

/** Which game a route is about, for a game site's gate: the `{gameId}` of `/games/{gameId}/...` and of
  * `/me/notifications/games/{gameId}`, and the game an edit through `POST /games` saves. None for a route about no one
  * game, which the site's GameScope narrows instead. See design/blue-and-gray-site-plan.md, step 3.
  */
object SiteGate {

    /** The game segment of a route about one game, as it stands in the path: the route itself refuses one that is not a
      * number.
      */
    def gameOf(segments: List[String]): Option[String] = segments match {
        case "games" :: gameId :: _                            => Some(gameId)
        case "me" :: "notifications" :: "games" :: gameId :: _ => Some(gameId)
        case _                                                 => None
    }

    /** The game `POST /games` saves, when it is an edit of one: the body's `gameId`. `POST /games` both adds a game and
      * edits one, and a game's admins edit it on its site. None for any other route, and for an addition.
      */
    def savedGameOf(method: String, segments: List[String], body: String): Option[Int] =
        Option.when(isSave(method, segments))(bodyGameId(body)).flatten.filter(_ != 0)

    /** Whether a site may make this request at all: not `POST /games` adding a game, which adds it to the whole
      * instance. An edit of a game, which names its id, is open, and gated like any route about that game.
      */
    def isOpenToSites(method: String, segments: List[String], body: String): Boolean =
        !isSave(method, segments) || savedGameOf(method, segments, body).isDefined

    private def isSave(method: String, segments: List[String]): Boolean =
        method.equalsIgnoreCase("POST") && segments == List("games")

    /* A body that does not parse, or names no id, is taken as an addition: refused here, and the route would refuse
     * the malformed body anyway. */
    private def bodyGameId(body: String): Option[Int] =
        Try(ujson.read(body).obj.get("gameId").map(_.num.toInt)).toOption.flatten
}
