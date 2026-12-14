# Plan: Messages with a join and with a turn

A player can write a short message when they do one of two things, and the message goes out with the mail that
the action already sends:

- **Joining a challenge.** The Join dialog has a message box. The message goes out in the mail that tells the owner
  about the entry. Because the entry usually fills the challenge and starts its match, it also goes out in the
  match-started mail to the other seats.
- **Completing a turn.** The engine collects the message on its play page and sends it to matchmaker in the move
  callback it already makes. Matchmaker puts it in the turn mails (`TurnTaken` and `YourTurn`).

A message only ever rides along with a notification. It never causes a mail on its own, and it never reaches
someone who has turned off the kind of notification it rides on. Each message is optional. Every engine and
browser already deployed keeps working unchanged (see [Compatibility](#compatibility)).

Written against `b1bcbb5b`. Design only: nothing here is built yet.


## Decisions

| Question | Decision | Why |
|---|---|---|
| Is a message required? | No. A blank or whitespace-only message is treated as no message. | Joining and moving must not get harder. |
| How long can it be? | 500 characters, after trimming. Stated once on each side (`EntryMessage.maxLength`, `MoveMessage.maxLength`), and `ProtocolSpec` checks that the engine and matchmaker values agree. | Long enough for a sentence or two, short enough that it cannot take over the mail. |
| What does a join with an overlong message get? | A 400, and no entry is made. | The player is still in the dialog and can shorten it. |
| What does a move callback with an overlong message get? | The message is cut to the limit, and the move is recorded as usual. | Refusing the callback would lose a move that already stands. The engine caps its own input, so a cut message is an engine bug, and it is logged. |
| Where in the mail does it go? | In the body, as a quoted block after the news. Never in the subject. | The mail is plain text (`Ses.scala` sends `Body.Text`), so no markup can get in. Keeping it out of the subject keeps player text out of a header. |
| Which entries can carry one? | Any entry on the server. The UI offers the box only when joining a challenge, as asked. | Offering it for tournaments later is a UI-only change. |
| Is the join message stored? | Yes, on the entrant row. | The match-started mail is sent from the asynchronous round, after the entry's request has finished. Only the database can carry the message that far. |
| Is the turn message stored? | No. It goes from the callback into the mail and is not kept. | The mail is sent in the same request, so nothing needs storing. Keeping it would mean deciding who may read it later and how replay shows it. That is a separate feature (see [Not in this change](#not-in-this-change)). |
| Does a live match carry turn messages? | No. | An engine sends no move callbacks for a live match, and matchmaker sends no turn mail for one. The common component hides the box when `state.clock` is present. |


## Matchmaker

### Data

`V38__entrant_entry_message.sql` adds one nullable column:

```sql
ALTER TABLE entrant ADD COLUMN entry_message TEXT;
```

- It is nullable and has no default, so the change is instant on Postgres and rows written before it read as `NULL`.
- There is no `CHECK` on the length. The limit is enforced by the service and stated in one place, so raising it
  later needs no migration.
- `Entrant` (model) gains `entryMessage: Option[String]`. `EntrantRepo`'s queries name their columns, and the ones
  that write an entrant are given the new column.
- A re-entry ("coming back to one they withdrew from") replaces the message, or clears it if the new entry has none.

### The cleaning rule, `EntryMessage`

`model/EntryMessage.scala` is used for both the join message and the turn message:

- `maxLength = 500`
- `clean(raw: Option[String]): Option[String]` does the following:
  - Normalizes line endings to `\n`.
  - Removes control characters other than `\n` and `\t`.
  - Collapses runs of more than one blank line.
  - Trims the result.
  - Turns an empty result into `None`.
- `isTooLong(cleaned: String): Boolean` counts code points, not UTF-16 units, so an emoji counts as one character.

### Joining: `POST /games/{id}/tournaments/{tid}/entries`

- `TournamentJson.EnterRequest` gains `message: Option[String] = None`.
- `Router` passes `message = r.message` to `services.tournaments.enter`. The route, its `ActionKind.Enter`, terraform
  and `RouterSpec`'s `routed` list stay as they are.
- `TournamentService.enter` gains `message: Option[String] = None`:
  1. It cleans the message. If the cleaned text is too long, it raises
     `ValidationError(ErrorText.tournament.entryMessageTooLong(max))` before taking the tournament's lock. This is a
     new key in `matchmaker/errors.properties`: "Your message is too long: keep it to ${max} characters."
  2. It passes the cleaned message to `enterIn`, which writes it with the entrant. That is in the same transaction,
     before the start that the entry may trigger.
  3. After the commit, it passes the message to `notifications.entered(..., message = cleaned)`. The mail is
     composed from what was just written, so the caller hands the message over directly and nothing is read back.

### Moves: `POST /games/{id}/matches/{mid}/moves` (the engine's callback)

- `Json.MoveNotification` gains `message: Option[String] = None`. The Scaladoc says it is player-written text, which
  matchmaker cleans, caps and sends on in turn mails without storing it.
- `Router` passes `message = r.message` to `services.engine.recordMove`.
- `GameEngineService.recordMove` gains `message: Option[String] = None`:
  - It cleans the message. If the cleaned text is too long, it cuts it at the limit (on a code point) and logs one
    line naming the match. The log line does not include the text. It never refuses the callback because of the
    message.
  - It passes the message to `notifications.turnTaken(..., message = cleaned)`. Only a callback for the current
    move sends mail (`current` is true), so a callback that arrives after a later move sends nothing and its
    message is dropped. The later move's mail has already gone out.
- `refresh`, `recoverTurns` and the results callback's `turns` carry no message. A turn recovered after its callback
  was lost sends no turn mail today, so there is nothing for a message to ride on. That fits the "best-effort, like
  the mail" rule.

### Notifications

- `Notifications.entered` gains `message: Option[String] = None` and passes it to `entriesChanged`.
  `ChallengeNews` gains `message: Option[String]`, and `ChallengeMail` adds the quoted block to the
  `accepted`, `ready` and invitation-accepted bodies. The `withdrawn` mail passes `None`.
- `Notifications.turnTaken` gains `message: Option[String] = None`. `MatchNews` gains
  `message: Option[String]` and `MatchMail` adds the quoted block to the `turn` and `yourTurn` bodies.
- `Notifications.matchStarted` gives each recipient the entry messages of the **other** seats, never their own,
  and only when the match's tournament is a challenge (`SingleMatch.modelId`). A round of an ordinary tournament
  would otherwise repeat one entry's message in every match that entrant plays.
  - `NotificationRepo.preferencesForMatch` already reads the match's seats. It joins `entrant` through
    `participant.entrant_id`, so `Seat` gains `entryMessage: Option[String]` at no cost of an extra query. The
    tournament's model id comes with `gameNotice`, which already reads the tournament.
  - `MatchNews.others` becomes `Seq[OtherSeat(nickname, message)]`, or a parallel `messages` field if that keeps
    the template simpler. The mail lists each message under the name of the player who wrote it.
- The owner of a two-seat challenge that starts on its own sees the joiner's message twice: once in the entry mail
  and once in the match-started mail. Each mail stands on its own, so this is intended.

### Mail text (`matchmaker/resources/mail/messages.properties`)

One shared block, used by every mail above:

```properties
# A message the player wrote, quoted after the news. ${lines} is the message with each line already prefixed by
# "> ". Never put in a subject.
mail.message.quoted=\n${author} wrote:\n${lines}
```

The quoting is done in `MailText.quoted(author, message)`, so a multi-line message stays inside the quote. If a
recipient's mail has no message, the block is left out entirely, so mail without a message reads exactly as it does
today.

**Every quoted message names who wrote it.** In a game played with characters, the name is the character's name with
the player's nickname, `Iron Mike (alice)`. That is the form the UI already uses for a character entry
(`Tournaments.scala:786`). In any other game, it is the nickname alone. A new key holds the form, so its wording
stays out of the code:

```properties
# Who wrote a quoted message, in a game played with characters: the character, then the player who plays it.
mail.message.author.character=${character} (${nickname})
```

`MailText.author(nickname, characterName: Option[String])` builds the name. Every mail below uses it:

| Mail | `${author}` | Where the names come from |
|---|---|---|
| Entry (`accepted`, `ready`, invitation accepted) | The player who entered, with the character they entered | The `Entrant` that `enterIn` returns. It already carries `nickname` and `characterName` (`EntrantRepo`), so `entered` is passed `author` along with `message`. |
| Turn (`turn`, `yourTurn`) | The mover, with the character their seat is played by | The mover's `Seat` |
| Match started | Each other seat whose entry has a message, one block per seat in seat order | That `Seat` |

`Seat` (in `NotificationRepo`) gains `characterName: Option[String]`. `preferencesForMatch` reads it with a `LEFT
JOIN` through `character_participant` to `character`, in the same query that already joins `entrant` for
`entry_message`. So the name costs no extra round trip, and a game without characters gets `None` from the join.

Only the attribution changes. The news lines ("alice has entered your challenge", "alice has moved") keep the
nickname, as they read today. Changing them to the character form too would be a separate decision.

Example of a match-started mail with two messages:

```text
Your Tic-Tac-Toe match has begun, against alice and bob.

alice wrote:
> Good luck!

bob wrote:
> First time playing, go easy.
```

A message is never quoted without a name. If the turn mail cannot name the mover (`mover` is `None`, where the
mail today says "Someone has moved"), the message is left out rather than credited to "Someone". A character seat
whose character name cannot be read falls back to the nickname alone. That fallback is never an id, and never an
empty pair of brackets.

`MailText` tests check the following:

- Every block has a name.
- No block is quoted when the nickname is missing.
- A character seat reads `Iron Mike (alice)`.
- A seat without a character reads `alice`.


## Engines

### Common (`engines.common`)

- **Wire.** `Protocol.MoveNotification` gains `message: Option[String] = None`, written as absent when `None`
  (upickle's default). `ProtocolSpec` adds the following cases:
  - A callback with a message reads as matchmaker's `Json.MoveNotification` with the same message.
  - A callback without one reads with `message = None`.
  - `MoveMessage.maxLength == EntryMessage.maxLength`. The test module may depend on matchmaker.
- **`MoveMessage`** (new, `engines/common/src/com/vivi/engine/MoveMessage.scala`) has the same `maxLength` and
  `clean`, restated because `common` must not depend on `matchmaker`. It also provides a page component on the
  model of `TurnTimer`:
  - `markup`: a `<textarea id="move-message" maxlength="500">` and its `<label>` ("Message with your move
    (optional)"). The label sits beside the box where the width allows and above it on a narrow screen. It also
    holds a character count tied to the box by `aria-describedby`, announced politely only when 50 characters are
    left. The words come from `engines/common/headings.properties`, so a game can override them.
  - `css`: a 16px font, so iOS does not zoom in, a visible focus style, and the counter in `--muted`.
  - `script`: `moveMessage()` returns the trimmed value, or `undefined` when blank. `clearMoveMessage()` is called
    after a move is accepted, so the next move starts with an empty box. A refused move keeps the text.
    `showMoveMessage(state, me)` hides the box on the public board (`me` absent), in a live match (`state.clock`
    present) and once the match is over.
- **`GameEngine.applyMove`** gains `message: Option[String] = None`. It is not part of the match state: it never
  goes into `decide` and is never stored, so the store's re-runs under contention cannot touch it. `MoveApplied`
  gains `message: Option[String]`. `notify` cleans it, cuts it to the limit and puts it in the `MoveNotification`.
- **`RecordingMatchmaker`** records it as it stands, so specs can see what was sent.

### Each engine opts in

An engine that does nothing keeps working, and its callbacks carry no message. An engine opts in with four small
changes:

1. Its `Protocol.MoveRequest` (or whatever its move body is) gains `message: Option[String] = None`.
2. Its `Routes.move` passes `message = move.message` to its `Engine.move`, which passes it to `applyMove`.
3. Its play page includes `MoveMessage.markup`, `MoveMessage.css` and `MoveMessage.script`, puts
   `message: moveMessage()` in the move body, calls `clearMoveMessage()` on success, and calls `showMoveMessage`
   from `render()`.
4. Its `README.md` `## Security` section says that the game collects player-written text with a move, sends it to
   matchmaker for the turn mails, and neither displays nor stores it itself.

**In this change:** common, plus **tictactoe** as the worked example, because it has turns, one move per request and
the simplest page. The other engines are left for their own decisions:

- rps: a throw is hidden until both players have thrown. A message would arrive with "has moved" mail, which reveals
  nothing, so it is safe.
- boxing, stratego and wavinghands: check where the box fits each page.


## UI (`matchmaker/ui`, `Tournaments.scala`)

The bidding-challenge join dialog from `b1bcbb5b` becomes the dialog for **every** challenge join:

- `isJoinedWithPreferences` becomes `isJoinedInDialog(t) = t.tournamentModelId == challengeModelId`. Join (on the
  game's list) and Enter (on the challenge's page) both open the dialog for any challenge. That includes an
  invited player entering, since that goes through the same `enter`.
- The dialog holds, in this order:
  - The heading, `Headings.tournaments.joinChallenge(competition)`.
  - A message box labelled "Message to ${owner} (optional)", with the label beside the box when the width allows,
    `maxlength=500` and a counter, as on the engines' pages.
  - The preferences form, only in a game whose sides are bid for.
  - One **Join** button.

  Without bids, the form is just the message box and Join.
- `ApiClient.enter` gains `message: Option[String]`, sent as `EnterRequest.message`.
- The dialog is drawn once, when it opens, as it is today, so typed text survives redraws underneath it. Closing it
  joins nothing and returns focus to the button that opened it.
- A 400 for an overlong message is shown in the dialog, through the error area it already has, and the text stays.
- The owner's own entry made while creating a challenge has no message box. The owner gets no mail about their own
  entry, so nothing would carry the message.

New wording goes in `matchmaker/ui/headings.properties` (the label and counter) and `matchmaker/errors.properties`
(the overlong message).


## Compatibility

No route is added and none changes shape. Every new field is optional, with a default that means "as before".

| Combination | What happens |
|---|---|
| An engine already deployed calls the new matchmaker | Its callback has no `message`, so `None`, and the mail reads as it does today. |
| A new engine calls a matchmaker not yet deployed | upickle 4's readers ignore unknown keys, so the message is dropped and the move is recorded as usual. Deploy matchmaker first all the same. |
| A browser with an old engine page open, after the engine is deployed | Its move body has no `message`, so the move works and no message is sent. |
| A browser with the old matchmaker UI open, after matchmaker is deployed | Its `EnterRequest` has no `message`, so the entry works and the mail has no message. |
| The new UI or engine page against an old server during a rollout | The extra key is ignored. |
| Old Lambda code against the migrated database | The new column is nullable and never selected by old code. |
| The mailer | `MailMessage` does not change, so the mailer needs no redeploy. |

**Deploy order:**

1. Matchmaker, including the migration.
2. Each engine that opts in, whenever it is ready. `common` can ship in any engine's next deploy before that engine
   opts in, since without page changes it sends nothing new.


## Abuse and privacy

- Anyone can join an open challenge, so a message is a stranger's text in the owner's inbox, sent from our address.
  The 500-character cap and plain text limit what it can do.
- Each entry, and each withdrawal and re-entry, already sends one mail, so the message adds no new mail. It adds text
  to mail that would be sent anyway.
- Links are left as written. If spam shows up, stripping or refusing URLs in `EntryMessage.clean` is the place to
  do it.
- Message text is never logged by matchmaker or the engines, only that a message was cut.
- Matchmaker's UI shows no stored entry message in this change (see below), so the only reader is the mail recipient.


## Tests

**Matchmaker** (`./test.sh matchmaker.test`):

- `TournamentServiceSpec`:
  - An entry with a message stores it, cleaned.
  - A blank message stores `NULL`.
  - An overlong message is refused, and no entry is made.
  - A re-entry replaces the message, and a re-entry without one clears it.
- Entry mail spec (with `servicesInline`):
  - The owner's `accepted` and `ready` mails quote the message, with each line prefixed.
  - An invitation-accepted mail quotes it.
  - A mail without a message is word for word what it is today.
  - The subject never contains the message.
- Match-started mail of a challenge:
  - Each recipient sees the other seats' messages and not their own.
  - A tournament match's start mail carries none.
  - A seat whose entrant has no message is listed without one.
- In a game played with characters, the entry, turn and match-started mails credit each message as
  `Character (nickname)`.
- `GameEngineServiceSpec` (or the turn mail spec):
  - A callback with a message puts it in both the `TurnTaken` and `YourTurn` mails.
  - A callback without one mails as today.
  - A late callback (`sequence` not past `move_sequence`) sends nothing.
  - An overlong message is cut and the callback still answers 204 with the turn recorded. This case logs on
    purpose, so it is `Quiet`.
- `JsonSpec` / `RouterSpec`:
  - `EnterRequest` and `MoveNotification` read both with and without `message`.
  - A body with an unknown extra key still reads. This is the proof that old matchmakers tolerate new engines.
- `EntryMessage` unit cases:
  - Line endings and control characters.
  - Collapsing blank lines.
  - An emoji counts as one character.
  - Exactly 500 characters is allowed, and 501 is not.

**Engines** (`./test.sh engines.common.test engines.tictactoe.test`):

- `ProtocolSpec`: the cases listed under [Common](#common-enginescommon).
- `GameEngine` spec (common):
  - `applyMove` with a message sends it in the callback (`RecordingMatchmaker.moves`).
  - Without one, the callback has no message.
  - An overlong message is cut.
  - A live match sends no callback, so no message.
- `MoveMessage.clean`: the same cases as `EntryMessage`.
- tictactoe `RoutesSpec`:
  - A move body with `message` passes it through.
  - A body without it works as before.
  - The page's HTML includes the component.

**UI:** the e2e join flow, if one covers challenges, joins once with a message and once without. The
accessibility and mobile check of the dialog and the engine's box is left to the reviewer, as usual.


## Documentation

- `interaction-design.txt` step 2: the move callback may carry `message`, and what matchmaker does with it.
- `engines/tictactoe/README.md` `## Security`: the new player-written text.
- `engines/common`: the Scaladoc of `MoveMessage` tells another engine how to opt in. Point to it from `GameEngine`'s
  class comment.
- Each `messages.properties` and `errors.properties` key gets its header comment, per the file's rules.


## Not in this change

- **Showing the join message in matchmaker's UI**, for example on the challenge's entries list for its owner. The
  column makes this a read-only addition later, and it needs its own decision about who may read it.
- **Keeping turn messages**, for match history or replay. That would be a `turn.message` column, a field on
  `EngineTurn` so recovered turns keep theirs, and visibility rules. `design/game-replay.md` governs any replay part.
- **A message from the owner when issuing a challenge.** The invitation mail could carry one the same way.
- **The other engines' adoption**, as above.
- **In-game chat**, which is a different feature: `design/in-game-messages-plan.md`, parked.
