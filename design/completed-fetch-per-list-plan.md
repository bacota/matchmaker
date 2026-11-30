# Each completed list is a fetch of its own

Do `design/completed-view-results-plan.md` first. This plan assumes `CompletedAnswer` and `resultsByMatch` are gone.

## Why

Every completed list (Home's, a game's, a player's page's, a character's) is stamped and gated under the one
`Fetch.Completed`. So `Store.loading`, `Store.failed` and the stamps say nothing about the list a section is showing,
and the store keeps its own per-list bookkeeping beside them:

- `completedLoading` and `completedFailed`: the list being fetched now and the list whose last fetch failed.
- `completedAsks` and `CompletedAsk(number, signIn, list)`: a second counter of asks and a second sign-in check, so
  that only the latest ask settles those two.
- `beginCompleted` and `settleCompleted`, which write all of the above, and the `isAnswered` flag in `showCompleted`
  that tells `settleCompleted` whether `reload` committed or failed.
- `loadGameScreen`'s `onFailed` hand-off, which calls `settleCompleted(answer = None)` when the screen request fails.

`Fetch.Completed(list: CompletedList)` gives each list its own stamp, gate and outcome, as `Fetch.Tournaments(gameId)`
and the other keyed fetches have. Most of the bookkeeping above then goes.

## What stays, and why

- **The "only the list asked for most recently is shown" rule.** Today one shared stamp enforces it. Per list, a late
  answer for Home, asked before the player opened a game, is still the newest answer *for Home*, and would replace the
  game's window on screen. So the commit checks `completedAsked.now().contains(list)` as well as the stamp.
  `completedAsked` stays.
- **A busy flag per list.** `Store.loading(what)` means "nothing has answered this session", not "a request is out",
  so it cannot drive the spinner and the `aria-disabled` on Previous, Next and Try again. `completedLoading` stays, as
  `Var[Set[CompletedList]]`.
- **`completedView`**: one window on screen, as now.

## Store

- **`Fetch.Completed`** becomes `case Completed(list: CompletedList)`. Every use names its list.
- **`completedFailed` goes.** `MatchSections.completedWindow` derives `failed` from
  `Store.failed(Store.Fetch.Completed(list))` combined with `busy`: a failure counts only while no new request is out.
  Today asking again clears the failure at once, which shows "Loading…" during a retry rather than the error text,
  and `failed && !busy` keeps that.
- **`completedLoading: Var[Set[CompletedList]]`.** `showCompleted` adds the list as it asks. It removes the list when
  the `Future` that `reload` returns settles. That `Future` already waits until no newer reload of the same fetch is
  out (`answered`), so an older ask settling cannot clear a newer one's busy flag. Guard the removal with
  `isStillSignedInAs(signIn)` taken at the ask. `sessionExpired` sets it to `Set.empty`.
- **`showCompleted`**: `reload(fetch, Fetch.Completed(list)) { answer => if (completedAsked.now().contains(list))
  completedView.set(Some(CompletedView(...))) }`, then `.map(_ => <clear busy>)`. The `isAnswered` flag goes.
- **`beginCompleted`** keeps only: set `completedAsked`, add to `completedLoading`, and empty `completedView` when it
  holds another list.
- **Delete `completedAsks`, `CompletedAsk` and `settleCompleted`.**
- **`loadGameScreen`**: its completed `Section` is `Fetch.Completed(CompletedList.Mine(Some(gameId)))`, and its commit
  checks `completedAsked` the same way. `reloadEachAs` already marks the fetch failed and raises the banner, so
  `onFailed` has nothing left to do for this list. Remove the parameter from `reloadEachAs` if no other caller needs
  it. Clear the list's busy flag when the screen request settles, through `answered(Seq(key))`, so that a history
  refresh asked while the screen request is out keeps its spinner until it is answered.
- **`MatchSections.completedWindow`**: `busy` reads `Store.completedLoading.signal.map(_.contains(list)).distinct`, as
  now but on a set. Its comment about "not `Fetch.Completed`'s, which is the last request's for whichever list asked"
  becomes untrue. Replace it with a one-line note that `loading` means "never answered", which is why busy is kept apart.
- **`MatchTables.resultTable`**: if `design/completed-view-results-plan.md` was not done, its
  `loading(Fetch.Completed)` needs a list. That plan removes the read, which is why it goes first.
- **Comments**: `completedLoading`'s doc loses the "because `Fetch.Completed`'s own outcome is the last request's for
  *any* list". `reloadCompleted` is unchanged.

## Behaviour that changes

- **Coalescing** is per list. Previous, Next and a change of frame on one list still coalesce, as they share a key. A
  quick Home → game → Home now starts at most one request per list instead of queueing all three behind one gate.
  That is intended, and is how the other keyed lists behave.
- **The banner** for a failed completed list names that list's fetch, so a later success of another list no longer
  clears it (`Banner.Background` is per set of fetches). Check that a failed game history followed by a successful
  Home still lets the banner go once Home is shown, by the same rule as other keyed lists.

## Tests

- `./test.sh matchmaker.ui.test` compiles and passes. `StampsSpec` and `CoalescerSpec` use their own keys and are
  unaffected.
- **In a browser**, with the request counter from `design/completed-with-results-plan.md`:
  - Home, a game, history refresh, Previous, Next, change of frame: 1 request each, as before.
  - Open a game and go Home again before the game's screen answers (throttle the API in DevTools or delay it with
    Playwright's `route`). Home's window is shown, not the game's.
  - The reverse: Home's request delayed, open a game. The game's window is shown.
  - Make `/me/matches/completed` fail (route it to a 500). The status line says the list could not be loaded and Try
    again shows. Press it with the route restored: "Loading…" and a spinner while it is out, then the window, with the
    focus on the status line.
  - Press Next twice quickly: the second press is refused while busy, and the window shown is the first press's.
  - Sign out while a completed request is held back, sign in as another player, release it: nothing of the first
    player's appears, and the new player's list is not stuck busy.

A passing run has no lines starting `at ` and no `ERROR handling` outside a failure.

## Commit

Commit once on the checked-out branch after the tests pass. The message says that each completed list is now a fetch
of its own, so the store's failure flag, ask counter and `settleCompleted` bookkeeping are gone, and that the window
shown is still the one asked for last.

## Considered and left out

- **Deriving busy from the stamps** instead of `completedLoading`. `newestReload` is a plain `Map` of `Future`s that
  nothing renders. Making it a signal for one list's sake would add more than it removes.
- **One `completedView` per list** (`Map[CompletedList, CompletedView]`, like `tournamentsByGame`). It would make
  the `completedAsked` check unnecessary, but it would keep every list visited in memory, and a list revisited would
  first show its stale window, which `beginCompleted` deliberately avoids today.
