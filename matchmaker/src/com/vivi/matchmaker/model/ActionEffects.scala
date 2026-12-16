package com.vivi.matchmaker.model

/** What a person does that changes something on the server: one case per route that goes through `Router.acting`, the
  * engines' callbacks excepted (design/action-effects-table-plan.md). Each route passes its own, and no two routes
  * share one.
  *
  * In the model rather than in `shared/`, as [[Listed]] is: the server's spec of the table, `ActionEffectsSpec`, runs
  * the services, which do not compile `shared/`, and the UI compiles the model too.
  */
enum ActionKind {
    case Register
    case RetryNotifications
    case SaveNotifications
    case SaveGameNotifications
    case RecordEmail
    case CheckOwedMatches
    case SaveGame
    case RestrictEngine
    case LetIntoEngine
    case RevokeEngineAccess
    case MakeAccessCode
    case RevokeAccessCode
    case RedeemAccessCode
    case RefreshMatch
    case CancelMatch
    case CreateCompetition
    case EditCompetition
    case StartCompetition
    case StartRound
    case CheckRound
    case StopRepeating
    case StopCompetition
    case Invite
    case Uninvite
    case InviteCharacter
    case UninviteCharacter
    case Decline
    case Enter
    case Withdraw
    case StateEntryPreferences
    case ChooseRole
    case StatePreferences
    case DecideMatch
    case OfferFormat
    case WithdrawFormat
    case SyncFormats
}

/** A kind of list an action can change for its caller, without the parameters a list is read with (which window, which
  * game): the UI fills those in from what it shows (`Store.includeFor`). Each has a [[Listed]] that reads it.
  */
enum ListKind {
    case Due
    case Running
    case History
    case MyTournaments
    case MyEndedTournaments
    case TournamentChoices
    case TournamentStandings

    /** A game's competitions, `/games/{g}/tournaments`. */
    case GameTournaments

    /** The competition acted on, `/games/{g}/tournaments/{t}`. */
    case Tournament
    case TournamentModels
    case AllTournamentModels
    case BarredGames
    case EngineAccess
    case Games
    case NotificationSettings
}

/** What each action may change for the one who takes it, as the action's answer is sent: the one place that knowledge
  * is written. The UI builds an action's `include` from it, keeping the lists it holds; `ActionEffectsSpec` runs every
  * action and fails on a list that changed but is not declared here, or one declared here that none of the action's
  * cases change.
  *
  * "May": an effect that depends on how the action turns out is declared. Only the caller's own lists: another player's
  * screen is not waiting on this answer. Not the work an action leaves to the queue -- a round's matches, created after
  * the round's request has answered -- which no `include` could carry.
  */
object ActionEffects {
    import ListKind._

    // What a match's ending changes for its player as it is answered: it leaves the running and due lists for the
    // history, and its competition shows it over. The ending is recorded in its competition before the answer
    // (`TournamentRounds.recordEndingNow`), so the last match of one -- a challenge's only match -- ends it there and
    // then, out of the caller's running competitions and into their ended ones, with its final places in their
    // standings. Its next round, and the choices that come with it, are the queue's, after the answer.
    private val matchEnding: Set[ListKind] =
        Set(Due, Running, History, Tournament, MyTournaments, MyEndedTournaments, TournamentStandings)

    def mayChange(action: ActionKind): Set[ListKind] = action match {
        // A new player's every list, read for the first time.
        case ActionKind.Register =>
            Set(Due, Running, History, MyTournaments, MyEndedTournaments, TournamentChoices, TournamentStandings, Games)
        case ActionKind.RetryNotifications => Set(NotificationSettings)
        // Saved for every game, the caller's own answers are merged into each game's they have answered separately,
        // by a rule the settings read back rather than the screen restating it.
        case ActionKind.SaveNotifications => Set(NotificationSettings)
        // One game's row, read back with the rest, so that the save and a defaults save overlapping it are ordered by
        // when each was asked for rather than patched into the store by hand.
        case ActionKind.SaveGameNotifications => Set(NotificationSettings)
        // A suppression is held against an address, so a new one leaves the old one's behind.
        case ActionKind.RecordEmail => Set(NotificationSettings)
        // The engines may say a running match has ended, or send a finished one's results.
        case ActionKind.CheckOwedMatches => matchEnding
        case ActionKind.SaveGame         => Set(Games)
        case ActionKind.RestrictEngine | ActionKind.LetIntoEngine | ActionKind.RevokeEngineAccess |
            ActionKind.MakeAccessCode | ActionKind.RevokeAccessCode =>
            Set(EngineAccess)
        case ActionKind.RedeemAccessCode => Set(BarredGames)
        // A refresh may find the match over, and a cancel always ends it.
        case ActionKind.RefreshMatch | ActionKind.CancelMatch => matchEnding
        // The game's competitions list one its owner has not entered; the owner's standings, one they have.
        case ActionKind.CreateCompetition | ActionKind.EditCompetition =>
            Set(Tournament, MyTournaments, GameTournaments, TournamentStandings)
        // Started, it is no longer taking entries; its first round is begun by its owner or by the queue.
        case ActionKind.StartCompetition => Set(Tournament, MyTournaments, GameTournaments, TournamentStandings)
        case ActionKind.StartRound       => Set(Tournament, MyTournaments, TournamentChoices)
        // Queues a check of the round being played, whose outcomes come later; what changes now is when the round was
        // last checked, which the competition shows.
        case ActionKind.CheckRound => Set(Tournament, MyTournaments)
        // Seen on the competition's page alone: an invitation is the invitee's to see, and a stage stops repeating
        // after the run being played.
        case ActionKind.StopRepeating | ActionKind.Invite | ActionKind.Uninvite | ActionKind.InviteCharacter |
            ActionKind.UninviteCharacter | ActionKind.StateEntryPreferences =>
            Set(Tournament)
        // Its matches not yet begun are deleted -- a challenge's among the caller's running list's pending ones -- and it
        // leaves the caller's standings; it ends after the round, on the queue.
        case ActionKind.StopCompetition =>
            Set(Running, Tournament, MyTournaments, TournamentChoices, TournamentStandings)
        // The game's competitions say which the caller is invited to or has entered.
        case ActionKind.Decline => Set(Tournament, MyTournaments, GameTournaments)
        // And how many have entered; the caller's standings list the competitions they are in. The match of a
        // challenge an entry fills is seated by its round, which is the queue's, after the answer: no `include` carries
        // its pending row in the running list.
        case ActionKind.Enter | ActionKind.Withdraw =>
            Set(Tournament, MyTournaments, GameTournaments, TournamentStandings)
        // The caller's competitions say who their rounds wait on to choose (`TournamentSummary.waitingToChoose`), the
        // caller among them until they have; and so does a challenge's pending match in the running list
        // (`PendingMatch.waitingOn`), which leaves it to be made once the last side is settled.
        case ActionKind.ChooseRole | ActionKind.StatePreferences =>
            Set(Running, Tournament, MyTournaments, TournamentChoices)
        // A decided match moves its seats' standings, one under way is called off as a cancel ends it, and deciding the
        // last match ends its competition there and then.
        case ActionKind.DecideMatch =>
            Set(Due, Running, History, Tournament, MyTournaments, MyEndedTournaments, TournamentStandings)
        case ActionKind.OfferFormat | ActionKind.WithdrawFormat => Set(TournamentModels)
        case ActionKind.SyncFormats                             => Set(AllTournamentModels, TournamentModels)
    }
}
