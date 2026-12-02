package com.vivi.matchmaker.persistence

import skunk._
import skunk.codec.all._
import skunk.implicits._
import skunk.data.{Arr, Type}
import java.time.{Instant, OffsetDateTime, ZoneOffset}
import com.vivi.matchmaker.model.{
    BidWins,
    GameId,
    GameScope,
    GameType,
    MatchStatus,
    MoveType,
    NotificationPreferences,
    RoleBids,
    RoleType,
    SeatNotifications,
    TimeLimitKind,
    TimeLimitUnit,
    TimeoutAction
}
import com.vivi.matchmaker.util.JsonValues

object SkunkCodecs {

    /** `column` is in `scope`: `(TRUE OR …) AND NOT (column = ANY('{}'))` for every game, `(FALSE OR column = ANY(ids))
      * AND NOT …` for some, `(TRUE OR …) AND NOT (column = ANY(excluded))` for all but some. `x = ANY('{}')` is false,
      * so an empty exclusion costs nothing. Interpolate it into a query as `AND ${inGameScope("p.game_id")}`. `column`
      * is SQL text, never user input — always a literal at the call site. See design/game-sites-plan.md and
      * design/blue-and-gray-site-plan.md.
      */
    def inGameScope(column: String): Fragment[GameScope] =
        sql"((${bool} OR #$column = ANY(${_int4})) AND NOT (#$column = ANY(${_int4})))".contramap[GameScope] {
            case GameScope.All           => (true, Arr.empty[Int], Arr.empty[Int])
            case GameScope.Only(games)   => (false, ids(games), Arr.empty[Int])
            case GameScope.AllBut(games) => (true, Arr.empty[Int], ids(games))
        }

    private def ids(games: Set[GameId]): Arr[Int] = Arr.fromFoldable(games.toList.map(_.value))

    val instant: Codec[Instant] =
        timestamptz.imap(_.toInstant)(i => OffsetDateTime.ofInstant(i, ZoneOffset.UTC))

    /** A `timestamptz[]`, for unnesting beside other arrays: skunk has none of its own. Each element is written and
      * read as [[instant]] writes and reads a single value.
      */
    val instantArray: Codec[Arr[Instant]] =
        Codec.array[Instant](
          i => instant.encode(i).head.fold("")(_.value),
          s => instant.decode(0, List(Some(s))).left.map(_.message),
          Type._timestamptz
        )

    /** A `boolean[]`, for unnesting beside other arrays: skunk has none of its own. */
    val boolArray: Codec[Arr[Boolean]] =
        Codec.array[Boolean](
          b => if (b) "t" else "f",
          {
              case "t" => Right(true)
              case "f" => Right(false)
              case s   => Left(s"not a boolean: $s")
          },
          Type._bool
        )

    /** The `game_type` discriminator column (`CHAR(1)`, `'C'`/`'P'`), on `game` and on every table split by it
      * (`entrant`, `participant`, and their `character_*` siblings).
      */
    val gameType: Codec[GameType] = bpchar(1).imap(s => GameType.fromCode(s.head))(_.code.toString)

    /** `game.timeout_action`: what happens when a player's turn runs out. Text under a check constraint rather than a
      * one-character discriminator, because the set of actions is expected to grow and 'FORFEIT' reads as itself in a
      * query.
      */
    /* Text under check constraints, as `timeoutAction` is. */
    val roleType: Codec[RoleType] = text.imap(RoleType.fromCode)(_.code)
    val moveType: Codec[MoveType] = text.imap(MoveType.fromCode)(_.code)
    val timeoutAction: Codec[TimeoutAction] = text.imap(TimeoutAction.fromCode)(_.code)

    /** `game`'s four bid columns, `bid_wins, bid_display_name, min_bid, max_bid`, as one value: all NULL for a game
      * whose roles are not bid for, which the table's `game_bid_terms_check` holds them to.
      */
    val roleBids: Codec[Option[RoleBids]] =
        (text.opt *: text.opt *: int4.opt *: int4.opt).imap {
            case (Some(wins), displayName, minBid, maxBid) =>
                Some(
                  RoleBids(
                    wins = BidWins.fromCode(wins),
                    displayName = displayName.getOrElse(""),
                    minBid = minBid.getOrElse(0),
                    maxBid = maxBid
                  )
                )
            case _ => None
        } {
            case Some(b) => (Some(b.wins.code), Some(b.displayName), Some(b.minBid), b.maxBid)
            case None    => (None, None, None, None)
        }

    /** `time_limit_kind` on `match`: whether the limit is per turn or the player's budget for the whole match. Text
      * under a check constraint, as `timeoutAction` is.
      */
    val timeLimitKind: Codec[TimeLimitKind] = text.imap(TimeLimitKind.fromCode)(_.code)

    /** `time_limit_unit`: the unit a limit was offered in, and so the unit it is read back in. */
    val timeLimitUnit: Codec[TimeLimitUnit] = text.imap(TimeLimitUnit.fromCode)(_.code)

    /** `match.status`: where a match is in its life, by its one-letter code. */
    val matchStatus: Codec[MatchStatus] = text.imap(MatchStatus.fromCode)(_.code)

    /** The nine `notify_*` columns of `player` and `player_game`, as one value.
      *
      * Bound positionally, in `NotificationType.values` order: the nine fields of
      * [[com.vivi.matchmaker.model.NotificationPreferences]] are in that order, and so is every column list that uses
      * this codec. A kind added to the enum in the wrong place would compile and silently store answers under the wrong
      * heading, which is why the enum's order is documented as part of it.
      *
      * One codec rather than nine `bool.opt` at each site so that the statements read as being about preferences rather
      * than about nine booleans, and so that adding a kind is one change here instead of one per query.
      */
    val notificationPreferences: Codec[NotificationPreferences] =
        (bool.opt *: bool.opt *: bool.opt *: bool.opt *: bool.opt *: bool.opt *: bool.opt *: bool.opt *: bool.opt)
            .to[NotificationPreferences]

    /** The four `notify_*` columns of `participant`, as one value.
      *
      * Four rather than nine, and so its own codec rather than [[notificationPreferences]]: a seat can only be asked
      * about a match it is in, and the kinds about entries and rounds have no column here to answer from. Bound
      * positionally in `NotificationType.onSeat` order, which is `values` order narrowed — the same rule as the other
      * codec, so a kind added to the enum in the wrong place is wrong in one way rather than two.
      */
    val seatNotifications: Codec[SeatNotifications] =
        (bool *: bool *: bool *: bool).to[SeatNotifications]

    /** skunk-core ships no jsonb codec, so this declares one directly: bound and read as the raw JSON text, tagged with
      * the "jsonb" wire type so skunk's strict column-alignment check (added in 1.0) accepts it against an actual jsonb
      * column.
      */
    val jsonb: Codec[String] = Codec.simple[String](identity, s => Right(s), Type("jsonb"))

    /** A jsonb object read as a plain Scala map (`result.scores`).
      *
      * The translation itself is `JsonValues`, which the game engine's results callback shares: the model may not
      * depend on a JSON library — it is compiled for Scala.js as well — so the map holds `Any` and every crossing of
      * that line goes through the same conversion.
      */
    val jsonObject: Codec[Map[String, Any]] =
        jsonb.imap(JsonValues.objectToScala)(JsonValues.objectFromScala)

    private def jsonStringEncode(s: String): String = {
        val escaped = s.flatMap {
            case '"'  => "\\\""
            case '\\' => "\\\\"
            case '\n' => "\\n"
            case '\r' => "\\r"
            case '\t' => "\\t"
            case c    => c.toString
        }
        s""""$escaped""""
    }

    private def jsonStringDecode(s: String): String =
        s.stripPrefix("\"")
            .stripSuffix("\"")
            .replace("\\\"", "\"")
            .replace("\\n", "\n")
            .replace("\\r", "\r")
            .replace("\\t", "\t")
            .replace("\\\\", "\\")

    /** A value stored as a JSON string scalar (e.g. `"foo"`), encoded/decoded via a TextCodec giving its plain-text
      * representation.
      */
    def jsonAsText[T](using codec: TextCodec[T]): Codec[T] =
        jsonb.imap(s => codec.decode(jsonStringDecode(s)))(v => jsonStringEncode(codec.encode(v)))

    /** A value stored as plain TEXT (not JSON), encoded/decoded via a TextCodec. */
    def plainText[T](using codec: TextCodec[T]): Codec[T] =
        text.imap(codec.decode)(codec.encode)
}
