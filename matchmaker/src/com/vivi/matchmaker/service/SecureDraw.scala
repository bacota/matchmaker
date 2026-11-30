package com.vivi.matchmaker.service

import java.security.SecureRandom
import scala.util.Random
import com.vivi.matchmaker.model.tournament.Draw

/** The draw that settles a tie between bids for a role, and hands out the roles nobody claimed, from a secure random
  * source: a player who could predict it could win a tie. Here rather than beside [[Draw]], which the UI compiles too
  * and which has no `SecureRandom` there.
  */
object SecureDraw extends Draw {
    private val random = new Random(new SecureRandom())

    override def pick[A](among: List[A]): A = synchronized(among(random.nextInt(among.size)))

    override def shuffle[A](as: List[A]): List[A] = synchronized(random.shuffle(as))
}
