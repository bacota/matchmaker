package com.vivi.matchmaker.persistence

import java.sql.DriverManager
import munit.FunSuite
import com.vivi.matchmaker.TestMigration

/** V35's backfill: a match created before engines answered with a forfeit url has one derived from its cancel url.
  *
  * The test database is migrated empty, so the migration's own run backfilled nothing. Its UPDATE is run again here, as
  * written in the migration, against a temporary table of the same name: a temporary table comes first on Postgres's
  * search path, so the statement finds it in place of `match`, and the rows need none of a match's other columns. The
  * transaction is rolled back, which drops it.
  */
class ForfeitUrlBackfillSpec extends FunSuite {
    TestMigration.ensure()

    /** The migration's backfill, as written: its statement that starts with UPDATE, comments left out. */
    private val backfill: String = {
        val stream = getClass.getResourceAsStream("/db/migration/V35__match_forfeit_url.sql")
        val text =
            try String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
            finally stream.close()
        text.linesIterator
            .filterNot(_.trim.startsWith("--"))
            .mkString("\n")
            .split(';')
            .map(_.trim)
            .find(_.startsWith("UPDATE"))
            .getOrElse(fail("V35 has no UPDATE"))
    }

    private def backfilled(cancelUrls: List[Option[String]]): List[Option[String]] = {
        val connection = DriverManager.getConnection(
          s"jdbc:postgresql://localhost:5432/${TestMigration.database}",
          "matchmaker",
          "matchmaker"
        )
        try {
            connection.setAutoCommit(false)
            val statement = connection.createStatement()
            statement.execute("CREATE TEMP TABLE match (n int, cancel_url text, forfeit_url text) ON COMMIT DROP")
            val insert = connection.prepareStatement("INSERT INTO match (n, cancel_url) VALUES (?, ?)")
            cancelUrls.zipWithIndex.foreach { (url, n) =>
                insert.setInt(1, n)
                insert.setString(2, url.orNull)
                insert.executeUpdate()
            }
            statement.executeUpdate(backfill)
            val rows = statement.executeQuery("SELECT forfeit_url FROM match ORDER BY n")
            val found = Iterator.continually(rows).takeWhile(_.next()).map(r => Option(r.getString(1))).toList
            connection.rollback()
            found
        } finally connection.close()
    }

    test("the backfill derives a forfeit url from every cancel url, and leaves a match without one alone") {
        assertEquals(
          backfilled(
            List(
              Some("https://tictactoe.example/matches/m-1/cancel"),
              Some("https://bluegray.example/api/matchmaker/reg/games/7/cancel"),
              None,
              // Not an engine's cancel route: nothing can be derived from it.
              Some("https://odd.example/matches/m-2/drop")
            )
          ),
          List(
            Some("https://tictactoe.example/matches/m-1/forfeit"),
            Some("https://bluegray.example/api/matchmaker/reg/games/7/forfeit"),
            None,
            None
          )
        )
    }
}
