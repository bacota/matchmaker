package com.vivi.matchmaker.model.tournament
package standard

/** A tournament model as the code defines it: what a site admin's sync writes to `tournament_model`, for any game to
  * offer. Each is an object in a file of its own in this package, which spells out its whole design and shares nothing
  * with another's, so that changing one cannot change another without its version.
  *
  * `id` names it for good -- a tournament made from it refers to it by that -- so it is never reused for a different
  * format. `version` is bumped whenever anything else in its file changes, which is what tells the sync to rewrite the
  * stored model; tournaments already made from it keep the stages they copied. A model the code stops defining is
  * removed by the sync, or only deactivated while a tournament made from it has entrants.
  *
  * The designs are built for a game of two players. Where a format's pool size follows the game, a stage leaves it
  * unset, to be the tournament's default pool size -- the game's R unless whoever creates it says otherwise -- and a
  * game whose R does not suit a format's fixed sizes is one whose admins leave it unoffered. `hasRoleChoice` is what a
  * tournament made from it starts with: every match's seats choose their roles. `classification` is what the game
  * screen's Create button for it is named after -- Create Challenge, Create Tournament -- and a model without one is
  * offered under none. `isAutoStarted` is whether the form starts ticked to begin a competition made from it when its
  * seats are filled. `hasPoolOfEveryone` makes a tournament made from it with no pool size one pool of everyone
  * entered, however many that is when it starts, rather than pools of the game's R. `isOneMatch` makes a tournament
  * made from it take as many entries as one match seats -- the game's R, or for a game without roles the players per
  * match -- whatever its owner asks for.
  *
  * `formOverrides` rewords the competition form while it is the format chosen: a key is a key of the UI's
  * `labels.properties` or `tips.properties` prefixed with the file's name -- `labels.competition.poolSize` for the pool
  * size's caption, `tips.competition.poolSize` for its tip -- and its value the words used instead, or `None` to leave
  * it out: a caption's `None` leaves out the whole field, whose setting is then what a tournament starts with, and a
  * tip's leaves out the tip. The name, the format and the time unit are never left out. A `{name}` the file's text has
  * may be used in an override too. Like anything else here, changing one bumps `version`.
  */
abstract class StandardModel(
    val id: String,
    val version: Int,
    val name: String,
    val description: String,
    val classification: Option[String] = None,
    val poolSize: Option[Int] = None,
    val hasLateEntries: Boolean = false,
    val hasRoleChoice: Boolean = false,
    val formOverrides: Map[String, Option[String]] = Map.empty,
    val hasPoolOfEveryone: Boolean = false,
    val isOneMatch: Boolean = false,
    val isAutoStarted: Boolean = false
) {
    def design: TournamentDesign

    /** The model as it is stored. */
    def model: com.vivi.matchmaker.model.TournamentModel =
        com.vivi.matchmaker.model.TournamentModel(
          tournamentModelId = com.vivi.matchmaker.model.TournamentModelId(id),
          version = version,
          name = name,
          description = description,
          classification = classification,
          poolSize = poolSize,
          hasLateEntries = hasLateEntries,
          design = design,
          hasRoleChoice = hasRoleChoice,
          isRoot = true,
          formOverrides = formOverrides,
          hasPoolOfEveryone = hasPoolOfEveryone,
          isOneMatch = isOneMatch,
          isAutoStarted = isAutoStarted
        )
}

/** The classifications the code gives any meaning beyond a button's name. */
object Classification {

    /** Single Match's: a competition of it is a challenge, its creator entered as it is made. */
    val challenge: String = "Challenge"
}

object StandardModels {

    /** Every model the code defines: what the sync makes the stored models. A new model's object is added here. */
    val all: List[StandardModel] = List(
      RoundRobin,
      SingleMatch,
      Ladder,
      SingleElimination,
      SingleEliminationConsolation,
      DoubleElimination,
      ModifiedDoubleElimination,
      BrazilianRepechage,
      Heats,
      WorldCup,
      Ncaa
      // NBA/NHL
      // Mlb
      // PremierLeague
    )

    def find(id: String): Option[StandardModel] = all.find(_.id == id)
}
