package com.vivi.matchmaker.model.tournament
package standard

/** Single Match: a round robin of exactly as many players as one match seats, so it is one match of everyone who
  * enters. The number of players is the game's -- or, for a game without roles, the players per match -- so the form
  * leaves out the number of participants and the pool size, with late entries and simultaneous matches, which one match
  * has no use for. Its match time limit may be left blank for none (`isOneMatch`): there are no rounds to keep to time.
  */
object SingleMatch
    extends StandardModel(
      id = "SM",
      version = 2,
      name = "Single Match",
      description = "",
      classification = Some(Classification.challenge),
      isAutoStarted = true,
      hasLateEntries = false,
      isOneMatch = true,
      formOverrides = Map(
        "labels.competition.poolSize" -> None,
        "labels.competition.maxEntrants" -> None,
        "labels.competition.lateEntries" -> None,
        "labels.competition.concurrentRounds" -> None,
        "tips.competition.autoStart" -> Some("Start as soon as everybody signs up."),
        "tips.competition.timeLimit" -> Some("Leave blank for no time limit.")
      )
    ) {

    /** The model's id. A challenge is a competition of this format, and only of this one: what the challenge screens
      * find their tournaments by, and what a refusal, a match's description and the mail call a challenge.
      */
    val modelId: com.vivi.matchmaker.model.TournamentModelId = com.vivi.matchmaker.model.TournamentModelId(id)

    val design: TournamentDesign = TournamentDesign(
      List(
        StageDesign(
          repeat = Repetition.Fixed(1),
          hasBrackets = false,
          demote = None,
          promote = None,
          canTie = Some(true),
          seedPolicy = SeedPolicy.Constant
        )
      )
    )
}
