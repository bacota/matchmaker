package com.vivi.matchmaker.util

/** One game site: the matchmaker UI on a domain of its own, showing only some games. `origin` is its scheme and host,
  * with no path and no trailing slash; `games` are the names (`Game.name`) of the games it shows. See
  * design/game-sites-plan.md.
  *
  * A home site (`isHome`) is where its games live: they are left out of the main domain's lists, and mail about one of
  * their tournaments that has no site of its own goes to it. A game has at most one home site. See
  * design/blue-and-gray-site-plan.md.
  */
case class Site(origin: String, heading: String, games: List[String], isHome: Boolean = false) {

    /** Whether the site shows exactly one game, which its UI opens on. */
    def isSingleGame: Boolean = games.size == 1
}

/** The game sites this deployment serves, by origin, as the `UI_SITES` environment variable lists them. */
case class Sites(byOrigin: Map[String, Site]) {

    /** Whether no site is configured. */
    def isEmpty: Boolean = byOrigin.isEmpty

    /** The site a request came from, by its `Origin` header. None: the whole instance. */
    def forOrigin(origin: Option[String]): Option[Site] = origin.flatMap(at)

    /** The site at a stored origin, if it is still configured. */
    def at(origin: String): Option[Site] = byOrigin.get(Sites.normalized(origin))

    /** The home site that lists this game (`Game.name`), if any. */
    def homeOf(gameName: String): Option[Site] =
        byOrigin.values.find(site => site.isHome && site.games.contains(gameName))

    /** Every game (`Game.name`) some home site lists: the games the main domain leaves out of its lists. */
    lazy val homeGameNames: Set[String] = byOrigin.values.filter(_.isHome).flatMap(_.games).toSet
}

object Sites {
    val none: Sites = Sites(Map.empty)

    private def normalized(origin: String): String = origin.trim.stripSuffix("/")

    /** `UI_SITES`: a JSON object keyed by origin, each value `{ "heading": …, "games": [ … ], "isHome": … }`, `isHome`
      * false when absent. Throws on malformed JSON, and when two home sites list the same game: terraform writes it
      * with `jsonencode` and validates the homes, so a failure here is a real bug, not something to work around.
      */
    def parse(json: String): Sites = {
        val sites = Sites(
          ujson
              .read(json)
              .obj
              .map { case (key, value) =>
                  val origin = normalized(key)
                  origin -> Site(
                    origin = origin,
                    heading = value("heading").str,
                    games = value("games").arr.map(_.str).toList,
                    isHome = value.obj.get("isHome").exists(_.bool)
                  )
              }
              .toMap
        )
        sites.byOrigin.values.filter(_.isHome).toList.flatMap(_.games).groupBy(identity).collectFirst {
            case (game, homes) if homes.size > 1 =>
                throw new IllegalArgumentException(s"UI_SITES gives the game $game more than one home site")
        }
        sites
    }

    /** From the `UI_SITES` environment variable: none when it is unset or blank. */
    def fromEnvironment(env: String => Option[String] = key => Option(System.getenv(key))): Sites =
        env("UI_SITES").map(_.trim).filter(_.nonEmpty).fold(none)(parse)

    /** This process's sites, read once. */
    lazy val current: Sites = fromEnvironment()
}
