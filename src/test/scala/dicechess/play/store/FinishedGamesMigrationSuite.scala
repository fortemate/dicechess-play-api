package dicechess.play.store

import cats.effect.IO
import com.dimafeng.testcontainers.PostgreSQLContainer
import com.dimafeng.testcontainers.munit.TestContainerForAll
import munit.CatsEffectSuite
import org.flywaydb.core.Flyway
import org.flywaydb.core.api.MigrationVersion
import org.testcontainers.utility.DockerImageName

import java.sql.Connection
import java.util.UUID
import scala.io.Source
import scala.util.Using

/** V16 against a database that already holds finished games (#343): the backfill takes each row's turn count from its
  * archive, and applying the migration a second time changes nothing.
  */
class FinishedGamesMigrationSuite extends CatsEffectSuite with TestContainerForAll:

  override val containerDef: PostgreSQLContainer.Def =
    PostgreSQLContainer.Def(DockerImageName.parse("postgres:18-alpine"))

  private val Migration = "db/migration/V16__finished_games_listing.sql"

  private def connected[A](pg: PostgreSQLContainer, schema: String)(use: Connection => A): A =
    val connection = java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password)
    try
      Using.resource(connection.createStatement())(_.execute(s"SET search_path TO $schema"))
      use(connection)
    finally connection.close()

  private def migrate(pg: PostgreSQLContainer, schema: String, target: Option[String]): Unit =
    val config = Flyway
      .configure()
      .dataSource(pg.jdbcUrl, pg.username, pg.password)
      .schemas(schema)
      .defaultSchema(schema)
      .createSchemas(true)
    target.fold(config)(version => config.target(MigrationVersion.fromVersion(version))).load().migrate()
    ()

  private def insertResult(connection: Connection, id: UUID): Unit =
    Using.resource(
      connection.prepareStatement(
        """INSERT INTO game_results
             (game_id, white_external_id, black_external_id, result, termination, rated, time_control, server_seed)
           VALUES (?, 'bot:team:house:alpha', 'bot:team:house:beta', 1, 'resign', false, 'Fischer(300,3)', 'fixture')"""
      )
    ) { statement =>
      statement.setObject(1, id)
      statement.executeUpdate()
    }

  private def insertArchive(connection: Connection, id: UUID, payload: String): Unit =
    Using.resource(connection.prepareStatement("INSERT INTO game_archive (game_id, payload) VALUES (?, ?::jsonb)")) {
      statement =>
        statement.setObject(1, id)
        statement.setString(2, payload)
        statement.executeUpdate()
    }

  private def turns(connection: Connection): Map[UUID, Option[Int]] =
    Using.resource(connection.createStatement()) { statement =>
      val rows   = statement.executeQuery("SELECT game_id, turns FROM game_results")
      val result = Map.newBuilder[UUID, Option[Int]]
      while rows.next() do
        val id    = rows.getObject(1, classOf[UUID])
        val count = rows.getInt(2)
        result += id -> Option.unless(rows.wasNull())(count)
      result.result()
    }

  private def indexDefinition(connection: Connection, schema: String): Option[String] =
    Using.resource(
      connection.prepareStatement(
        "SELECT indexdef FROM pg_indexes WHERE schemaname = ? AND indexname = 'game_results_finished_listing_idx'"
      )
    ) { statement =>
      statement.setString(1, schema)
      val rows = statement.executeQuery()
      Option.when(rows.next())(rows.getString(1))
    }

  private def turnsPayload(count: Int): String =
    List.fill(count)("""{"dice":[1,2,3],"moves":["e2e4"]}""").mkString("""{"turns":[""", ",", "]}")

  test("V16 backfills turns from the archive, leaves the unanswerable rows NULL, and a second run changes nothing"):
    withContainers { pg =>
      IO.blocking {
        val schema                              = s"finished_migration_${UUID.randomUUID().toString.replace("-", "")}"
        val List(long, short, empty, bare, odd) = List.fill(5)(UUID.randomUUID()): @unchecked
        migrate(pg, schema, Some("15"))
        connected(pg, schema) { connection =>
          List(long, short, empty, bare, odd).foreach(insertResult(connection, _))
          insertArchive(connection, long, turnsPayload(57))
          insertArchive(connection, short, turnsPayload(1))
          insertArchive(connection, empty, turnsPayload(0))
          // `bare` has no archive at all, and `odd` has one whose `turns` is not a list.
          insertArchive(connection, odd, """{"turns":"lost"}""")
        }
        migrate(pg, schema, None)

        val expected = Map(long -> Some(57), short -> Some(1), empty -> Some(0), bare -> None, odd -> None)
        connected(pg, schema) { connection =>
          assertEquals(turns(connection), expected)
          val index = indexDefinition(connection, schema).getOrElse(fail("V16 must create the window index"))
          assert(index.contains("(finished_at DESC, game_id DESC)"), index)
          assert(index.contains("termination <> 'aborted'"), index)
          assert(index.contains("result IS NOT NULL"), index)

          // A row the application has written since: its count is the terminal save's, whatever the archive says.
          val written = UUID.randomUUID()
          insertResult(connection, written)
          insertArchive(connection, written, turnsPayload(4))
          Using.resource(connection.prepareStatement("UPDATE game_results SET turns = 99 WHERE game_id = ?")) {
            statement =>
              statement.setObject(1, written)
              statement.executeUpdate()
          }
          // The archive of a row the first run could not answer turns up later: only a NULL is ever filled.
          insertArchive(connection, bare, turnsPayload(8))

          val sql = Using.resource(Source.fromResource(Migration, getClass.getClassLoader)(using scala.io.Codec.UTF8))(
            _.mkString
          )
          Using.resource(connection.createStatement())(_.execute(sql))
          val afterSecondRun = expected ++ Map(written -> Some(99), bare -> Some(8))
          assertEquals(turns(connection), afterSecondRun)
          Using.resource(connection.createStatement())(_.execute(sql))
          assertEquals(turns(connection), afterSecondRun, "a run with nothing left to answer changes nothing")
        }
      }
    }
