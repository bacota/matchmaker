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
  * screen is not waiting on this answer. Not the work an action leaves to the queue -- a round of several matches,
  * created after the round's request has answered -- which no `include` could carry. A round's first, begun as a
  * competition starts itself, and a single match made due, are made in the action (`TournamentRounds.createDue`), so
  * they are declared.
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
        case ActionKind.CreateCompetition => Set(Tournament, MyTournaments, GameTournaments, TournamentStandings)
        // And an edit that turns automatic rounds on while it runs begins the round waiting, which creates its match
        // when it is the round's only one, or seats the caller choosing.
        case ActionKind.EditCompetition =>
            Set(Tournament, MyTournaments, GameTournaments, TournamentStandings, Due, Running, TournamentChoices)
        // Started, it is no longer taking entries. One with automatic rounds begins its first in the same call: a
        // round of one match is created there, or seats the caller choosing.
        case ActionKind.StartCompetition =>
            Set(Tournament, MyTournaments, GameTournaments, TournamentStandings, Due, Running, TournamentChoices)
        // A round of one match whose roles are settled is created in the call; a round of several is the queue's.
        case ActionKind.StartRound => Set(Tournament, MyTournaments, TournamentChoices, Due, Running)
        // Queues a check of the round being played, whose outcomes come later; what changes now is when the round was
        // last checked, which the competition shows.
        case ActionKind.CheckRound => Set(Tournament, MyTournaments)
        // Seen on the competition's page alone: an invitation is the invitee's to see, and a stage stops repeating
        // after the run being played.
        case ActionKind.StopRepeating | ActionKind.Invite | ActionKind.Uninvite | ActionKind.InviteCharacter |
            ActionKind.UninviteCharacter | ActionKind.StateEntryPreferences =>
            Set(Tournament)
        // Its matches not yet begun are deleted, and it leaves the caller's standings; it ends after the round, on the
        // queue.
        case ActionKind.StopCompetition => Set(Tournament, MyTournaments, TournamentChoices, TournamentStandings)
        // The game's competitions say which the caller is invited to or has entered.
        case ActionKind.Decline => Set(Tournament, MyTournaments, GameTournaments)
        // And how many have entered; the caller's standings list the competitions they are in.
        case ActionKind.Withdraw => Set(Tournament, MyTournaments, GameTournaments, TournamentStandings)
        // And an entry that fills a competition that starts itself -- an accepted challenge -- begins its round, which
        // creates its match or seats the caller choosing.
        case ActionKind.Enter =>
            Set(Tournament, MyTournaments, GameTournaments, TournamentStandings, Due, Running, TournamentChoices)
        // The caller's competitions say who their rounds wait on to choose (`TournamentSummary.waitingToChoose`), the
        // caller among them until they have. The last choice, or the last answer that settles the bids, creates the
        // match in the call.
        case ActionKind.ChooseRole | ActionKind.StatePreferences =>
            Set(Tournament, MyTournaments, TournamentChoices, Due, Running)
        // A decided match moves its seats' standings, one under way is called off as a cancel ends it, and deciding the
        // last match ends its competition there and then.
        case ActionKind.DecideMatch =>
            Set(Due, Running, History, Tournament, MyTournaments, MyEndedTournaments, TournamentStandings)
        case ActionKind.OfferFormat | ActionKind.WithdrawFormat => Set(TournamentModels)
        case ActionKind.SyncFormats                             => Set(AllTournamentModels, TournamentModels)
    }
}
