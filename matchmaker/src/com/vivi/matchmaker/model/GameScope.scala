package com.vivi.matchmaker.model

/** Which games a cross-game list may show. See design/game-sites-plan.md and design/blue-and-gray-site-plan.md. */
enum GameScope {
    case All
    case Only(games: Set[GameId])

    /** Every game but these: the main domain, when some games live on a home site of their own. Made through
      * [[GameScope.allBut]], which gives `All` rather than an empty exclusion.
      */
    case AllBut(games: Set[GameId])

    /** Narrowed further to one game, where a screen asks about one: the game screen's own list. */
    def narrowedTo(game: Option[GameId]): GameScope = (this, game) match {
        case (_, None)                => this
        case (All, Some(g))           => Only(Set(g))
        case (Only(games), Some(g))   => Only(games.intersect(Set(g)))
        case (AllBut(games), Some(g)) => Only(Set(g) -- games)
    }

    def isShowing(game: GameId): Boolean = this match {
        case All           => true
        case Only(games)   => games.contains(game)
        case AllBut(games) => !games.contains(game)
    }
}

object GameScope {
    def only(game: GameId): GameScope = Only(Set(game))

    /** Every game but these; every game when there are none to leave out. */
    def allBut(games: Set[GameId]): GameScope = if (games.isEmpty) All else AllBut(games)
}
