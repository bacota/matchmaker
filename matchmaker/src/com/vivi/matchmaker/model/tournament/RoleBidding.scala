package com.vivi.matchmaker.model.tournament

import com.vivi.matchmaker.model.{GameRoleId, RoleBids, RoleType, TournamentSeat}

/** The one source of chance in handing out roles that are bid for: a tie between claims, and the roles left over. The
  * service draws from a secure random source; a test passes one whose every draw is fixed.
  */
trait Draw {

    /** One of `among`, which is never empty. */
    def pick[A](among: List[A]): A

    /** `as` in a drawn order. */
    def shuffle[A](as: List[A]): List[A]
}

/** Hands out a match's roles from its seats' rankings and bids (design/role-bids-plan.md, "Resolving the preferences").
  */
object RoleBidding {

    /* A seat still without a role, and its ranking reduced to the match's roles: rank 1 first. */
    private case class Bidder(seat: TournamentSeat, ranking: List[(GameRoleId, Option[Int])]) {
        def rankOf(role: GameRoleId): Option[Int] = ranking.indexWhere(_._1 == role) match {
            case -1 => None
            case i  => Some(i + 1)
        }
        def bidOn(role: GameRoleId): Option[Int] = ranking.find(_._1 == role).flatMap(_._2)
    }

    /* A seat's standing claim: its highest-ranked free role, with the bid it made on it. */
    private case class Claim(bidder: Bidder, role: GameRoleId, bid: Option[Int])

    /** Every seat's role and the price it holds it at, from the seats' rankings and bids.
      *
      * `allowed` are the roles the match hands out, required first. The seats that have not forfeited are each given
      * one: best bid first, then at random for the rest.
      *
      *   1. While some seat without a role ranked a role still free, each such seat's standing claim is its
      *      highest-ranked free role, with its bid on it -- which, since a seat's bids follow its ranking, is also its
      *      best bid still standing. The best claim by [[RoleBids.compare]] is granted, a tie going to `draw.pick`;
      *      rank plays no part. The winner pays [[RoleBids.price]] against its rivals: the other seats still without a
      *      role that ranked the role better than last (rank `allowed.size`), each with the bid it made on it. 2. The
      *      seats still without a role, taken in `draw.shuffle` order, get the free roles left at 0: required ones
      *      first, then recommended, then optional, each in `draw.shuffle` order, so that a forfeit never leaves a
      *      required role empty while an optional one is filled.
      *
      * Every seat comes back with no preferences: they are sealed, and not kept once the roles are settled. A forfeited
      * seat never holds a role.
      */
    def resolve(
        seats: List[TournamentSeat],
        allowed: List[TournamentRole],
        bids: RoleBids,
        draw: Draw
    ): List[TournamentSeat] = {
        val roleIds = allowed.map(r => GameRoleId(r.id))
        val last = allowed.size
        val bidders = seats
            .filter(s => s.gameRoleId.isEmpty && !s.isForfeit)
            .map(s =>
                Bidder(
                  seat = s,
                  ranking = s.preferences.filter(p => roleIds.contains(p.gameRoleId)).map(p => (p.gameRoleId, p.bid))
                )
            )

        // Best bid first: one grant a pass, until no seat without a role ranked a role still free.
        def grant(
            waiting: List[Bidder],
            free: List[GameRoleId],
            granted: Map[TournamentSeat, (GameRoleId, Int)]
        ): (List[Bidder], List[GameRoleId], Map[TournamentSeat, (GameRoleId, Int)]) = {
            val claims = waiting.flatMap(b =>
                b.ranking.collectFirst {
                    case (role, bid) if free.contains(role) => Claim(bidder = b, role = role, bid = bid)
                }
            )
            if (claims.isEmpty) (waiting, free, granted)
            else {
                val best = claims.map(_.bid).reduce((a, b) => if (bids.compare(a, b) >= 0) a else b)
                val tied = claims.filter(c => bids.compare(c.bid, best) == 0)
                val won = if (tied.sizeIs == 1) tied.head else draw.pick(tied)
                val others = waiting.filterNot(_ eq won.bidder)
                val rivals = others.filter(_.rankOf(won.role).exists(_ < last)).map(_.bidOn(won.role))
                val price = bids.price(winner = won.bid, rivals = rivals)
                grant(
                  waiting = others,
                  free = free.filterNot(_ == won.role),
                  granted = granted + (won.bidder.seat -> (won.role, price))
                )
            }
        }

        val (left, free, granted) = grant(waiting = bidders, free = roleIds, granted = Map.empty)

        // Random for the rest: required roles first, then recommended, then optional.
        val byType = allowed.filter(r => free.contains(GameRoleId(r.id)))
        val freeInOrder = List(RoleType.Required, RoleType.Recommended, RoleType.Optional).flatMap(t =>
            draw.shuffle(byType.filter(_.roleType == t).map(r => GameRoleId(r.id)))
        )
        val drawn = draw.shuffle(left).map(_.seat).zip(freeInOrder).map((s, role) => s -> (role, 0)).toMap
        val all = granted ++ drawn

        seats.map(s =>
            all.get(s) match {
                case Some((role, price)) => s.copy(gameRoleId = Some(role), bid = Some(price), preferences = Nil)
                case None                => s.copy(preferences = Nil)
            }
        )
    }
}
