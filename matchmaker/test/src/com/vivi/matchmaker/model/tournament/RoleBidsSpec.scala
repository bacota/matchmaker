package com.vivi.matchmaker.model.tournament

import munit.FunSuite
import com.vivi.matchmaker.model.{
    BidWins,
    EntrantId,
    GameRoleId,
    ParticipantId,
    RoleBids,
    RolePreference,
    RoleType,
    TournamentSeat
}

/** Roles handed out by bid (design/role-bids-plan.md): the price rules, and [[RoleBidding.resolve]] on the plan's own
  * examples, each settled by a draw whose every pick is fixed.
  */
class RoleBidsSpec extends FunSuite {

    private val high = RoleBids(wins = BidWins.High, displayName = "Points", minBid = 0)
    private val low = RoleBids(wins = BidWins.Low, displayName = "Moves to win", minBid = 1, maxBid = Some(1000))
    private val lowWithoutMost = low.copy(maxBid = None)

    /** Every pick the first, and every shuffle the order given. */
    private object First extends Draw {
        override def pick[A](among: List[A]): A = among.head
        override def shuffle[A](as: List[A]): List[A] = as
    }

    /** Every pick the last, and every shuffle reversed. */
    private object Last extends Draw {
        override def pick[A](among: List[A]): A = among.last
        override def shuffle[A](as: List[A]): List[A] = as.reverse
    }

    private def roles(types: RoleType*): List[TournamentRole] =
        types.toList.zipWithIndex.map((t, i) => TournamentRole(id = i + 1, roleType = t, preferenceLevel = None))

    private val two = roles(RoleType.Required, RoleType.Required)
    private val three = roles(RoleType.Required, RoleType.Required, RoleType.Required)

    /** Seat `n`, ranking `ranked` roles best first, each with its bid. */
    private def seat(n: Int, ranked: (Int, Option[Int])*): TournamentSeat =
        TournamentSeat(
          participantId = ParticipantId(n.toLong),
          entrantId = EntrantId(n.toLong),
          gameRoleId = None,
          chooseOrder = Some(0),
          preferences = ranked.toList.map((role, bid) => RolePreference(gameRoleId = GameRoleId(role), bid = bid))
        )

    /** Each seat's role and price, by seat number. */
    private def held(seats: List[TournamentSeat]): Map[Int, (Option[Int], Option[Int])] =
        seats.map(s => s.participantId.value.toInt -> (s.gameRoleId.map(_.value), s.bid)).toMap

    private def resolved(
        bids: RoleBids,
        allowed: List[TournamentRole],
        draw: Draw,
        seats: TournamentSeat*
    ): Map[Int, (Option[Int], Option[Int])] =
        held(RoleBidding.resolve(seats = seats.toList, allowed = allowed, bids = bids, draw = draw))

    // ---- the price ----

    test("the price is one better than the best rival bid: 5 against 2 pays 3, and 30 moves against 40 pays 39") {
        assertEquals(high.price(winner = Some(5), rivals = List(Some(2))), 3)
        assertEquals(low.price(winner = Some(30), rivals = List(Some(40))), 39)
    }

    test("a tie pays the tied bid, and one better never goes beyond the winner's own bid") {
        assertEquals(high.price(winner = Some(5), rivals = List(Some(5))), 5)
        assertEquals(high.price(winner = Some(5), rivals = List(Some(4))), 5)
        assertEquals(low.price(winner = Some(30), rivals = List(Some(30))), 30)
        assertEquals(low.price(winner = Some(30), rivals = List(Some(31))), 30)
    }

    test("against several rivals the price is one better than the best of them") {
        assertEquals(high.price(winner = Some(10), rivals = List(Some(4), Some(7), None)), 8)
        assertEquals(low.price(winner = Some(10), rivals = List(Some(40), Some(25), None)), 24)
    }

    test("rivals who made no bid make the winner pay the weakest bid allowed") {
        assertEquals(high.copy(minBid = 2).price(winner = Some(9), rivals = List(None)), 2)
        assertEquals(low.price(winner = Some(30), rivals = List(None, None)), 1000)
        assertEquals(lowWithoutMost.price(winner = Some(30), rivals = List(None)), 0)
    }

    test("no rival, or no bid of the winner's own, costs nothing") {
        assertEquals(high.price(winner = Some(9), rivals = Nil), 0)
        assertEquals(low.price(winner = Some(9), rivals = Nil), 0)
        assertEquals(high.price(winner = None, rivals = List(None)), 0)
        assertEquals(low.price(winner = None, rivals = Nil), 0)
    }

    test("any bid beats none, and two bids compare by which wins") {
        assert(high.compare(Some(0), None) > 0)
        assert(low.compare(Some(1000), None) > 0)
        assertEquals(high.compare(None, None), 0)
        assert(high.compare(Some(5), Some(2)) > 0)
        assert(low.compare(Some(30), Some(40)) > 0)
        assert(high.isAllowed(0) && !low.isAllowed(0) && low.isAllowed(1000) && !low.isAllowed(1001))
    }

    // ---- two roles, both ways ----

    test("different first choices: each gets theirs at 0") {
        for (bids <- List(high, low))
            assertEquals(
              resolved(bids, two, First, seat(1, 1 -> Some(5)), seat(2, 2 -> Some(9))),
              Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)))
            )
    }

    test(
      "the same first choice, both bid: the best bid wins at one better than the other, and the other gets the last role at 0"
    ) {
        assertEquals(
          resolved(high, two, First, seat(1, 1 -> Some(2)), seat(2, 1 -> Some(5))),
          Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(3)))
        )
        assertEquals(
          resolved(low, two, First, seat(1, 1 -> Some(40)), seat(2, 1 -> Some(30))),
          Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(39)))
        )
        // Ranking the second role as well changes nothing: last expresses nothing.
        assertEquals(
          resolved(high, two, First, seat(1, 1 -> Some(2), 2 -> None), seat(2, 1 -> Some(5), 2 -> None)),
          Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(3)))
        )
    }

    test("the same first choice at equal bids is drawn, and the winner pays the bid") {
        for (bids <- List(high, low)) {
            assertEquals(
              resolved(bids, two, First, seat(1, 1 -> Some(7)), seat(2, 1 -> Some(7))),
              Map(1 -> (Some(1), Some(7)), 2 -> (Some(2), Some(0)))
            )
            assertEquals(
              resolved(bids, two, Last, seat(1, 1 -> Some(7)), seat(2, 1 -> Some(7))),
              Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(7)))
            )
        }
    }

    test("the same first choice with only one bid: the bidder wins at the weakest bid allowed") {
        assertEquals(
          resolved(high, two, First, seat(1, 1 -> None), seat(2, 1 -> Some(5))),
          Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(0)))
        )
        assertEquals(
          resolved(low, two, First, seat(1, 1 -> None), seat(2, 1 -> Some(30))),
          Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(1000)))
        )
        assertEquals(
          resolved(lowWithoutMost, two, First, seat(1, 1 -> None), seat(2, 1 -> Some(30))),
          Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(0)))
        )
    }

    test("the same first choice, neither bid: drawn at 0") {
        for (bids <- List(high, low)) {
            assertEquals(
              resolved(bids, two, First, seat(1, 1 -> None), seat(2, 1 -> None)),
              Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)))
            )
            assertEquals(
              resolved(bids, two, Last, seat(1, 1 -> None), seat(2, 1 -> None)),
              Map(1 -> (Some(2), Some(0)), 2 -> (Some(1), Some(0)))
            )
        }
    }

    test(
      "one with no preference: the other's first choice is uncontested at 0, and the one without gets the role left"
    ) {
        for (bids <- List(high, low))
            assertEquals(
              resolved(bids, two, First, seat(1), seat(2, 2 -> Some(9))),
              Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)))
            )
    }

    test("neither with a preference: both roles drawn at 0") {
        for (bids <- List(high, low)) {
            assertEquals(
              resolved(bids, two, First, seat(1), seat(2)),
              Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)))
            )
            // The seats shuffled to (2, 1) and the roles to (2, 1).
            assertEquals(
              resolved(bids, two, Last, seat(1), seat(2)),
              Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)))
            )
        }
    }

    // ---- three roles ----

    test("a later choice's bigger bid beats a first choice's smaller one") {
        // Red 1, Blue 2, Green 3.
        assertEquals(
          resolved(
            high,
            three,
            First,
            seat(1, 1 -> Some(2)),
            seat(2, 2 -> Some(10), 1 -> Some(5)),
            seat(3, 2 -> Some(20))
          ),
          Map(1 -> (Some(3), Some(0)), 2 -> (Some(1), Some(3)), 3 -> (Some(2), Some(11)))
        )
    }

    test("a rival who ranked the role last, or who already holds a role, is no rival") {
        // Seat 2 ranks role 1 third, which is last of three.
        assertEquals(
          resolved(
            high,
            three,
            First,
            seat(1, 1 -> Some(10)),
            seat(2, 2 -> Some(9), 3 -> Some(5), 1 -> Some(4)),
            seat(3)
          ),
          Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)), 3 -> (Some(3), Some(0)))
        )
        // Seat 2 wins role 2 first, and so is no rival for role 1.
        assertEquals(
          resolved(high, three, First, seat(1, 1 -> Some(10)), seat(2, 2 -> Some(20), 1 -> Some(5)), seat(3)),
          Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)), 3 -> (Some(3), Some(0)))
        )
    }

    test(
      "several rivals: the winner pays one better than the best, and those whose ranked roles were taken are drawn"
    ) {
        assertEquals(
          resolved(high, three, First, seat(1, 1 -> Some(10)), seat(2, 1 -> Some(4)), seat(3, 1 -> Some(7))),
          Map(1 -> (Some(1), Some(8)), 2 -> (Some(2), Some(0)), 3 -> (Some(3), Some(0)))
        )
        // A tie between claims with no bid on different roles, broken by the draw; rank plays no part.
        assertEquals(
          resolved(high, three, Last, seat(1, 1 -> None), seat(2, 2 -> None), seat(3)),
          Map(1 -> (Some(1), Some(0)), 2 -> (Some(2), Some(0)), 3 -> (Some(3), Some(0)))
        )
    }

    test("the random step fills required roles before optional ones when a seat has forfeited") {
        val allowed = roles(RoleType.Required, RoleType.Required, RoleType.Optional)
        val forfeit = seat(3).copy(isForfeit = true, chooseOrder = None)
        for (draw <- List(First, Last)) {
            val out = resolved(high, allowed, draw, seat(1), seat(2), forfeit)
            assertEquals(out(1)._1.toSet ++ out(2)._1.toSet, Set(1, 2))
            assertEquals(out(3), (None, None))
        }
    }

    test("every seat ends with no preferences") {
        val out = RoleBidding.resolve(
          seats = List(seat(1, 1 -> Some(3)), seat(2, 1 -> Some(2), 2 -> None)),
          allowed = two,
          bids = high,
          draw = First
        )
        assert(out.forall(_.preferences.isEmpty))
    }

    test("every seat holds a role, none held twice, and no price beyond its bid, for every ranking of three roles") {
        val roleIds = List(1, 2, 3)
        // Every ordered subset of the roles, with a bid of 2 or none on each, following the ranking: no bid above a bid.
        val rankings: List[List[(Int, Option[Int])]] =
            (0 to 3).toList.flatMap(k =>
                roleIds.combinations(k).toList.flatMap(_.permutations).flatMap { order =>
                    (0 to k).toList.map(withBids => order.zipWithIndex.map((r, i) => r -> Option.when(i < withBids)(2)))
                }
            )
        for {
            bids <- List(high, low)
            a <- rankings
            b <- rankings
            c <- rankings
        } {
            val seats = List(seat(1, a*), seat(2, b*), seat(3, c*))
            val out = RoleBidding.resolve(seats = seats, allowed = three, bids = bids, draw = First)
            val taken = out.flatMap(_.gameRoleId.map(_.value))
            assertEquals(taken.sorted, roleIds, s"$a / $b / $c")
            out.zip(seats).foreach { (after, before) =>
                val offered = before.preferences.find(p => after.gameRoleId.contains(p.gameRoleId)).flatMap(_.bid)
                val price = after.bid.getOrElse(-1)
                assert(price >= 0, s"$a / $b / $c")
                // A role won without a bid, or drawn, costs nothing; one won with a bid costs nothing or no more than it.
                offered match {
                    case None => assertEquals(price, 0, s"$a / $b / $c")
                    case Some(bid) =>
                        assert(
                          price == 0 || bids.compare(Some(bid), Some(price)) >= 0,
                          s"$a / $b / $c: $price over $bid"
                        )
                }
            }
        }
    }
}
