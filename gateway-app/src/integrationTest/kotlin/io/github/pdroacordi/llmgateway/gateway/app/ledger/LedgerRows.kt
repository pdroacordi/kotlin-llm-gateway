package io.github.pdroacordi.llmgateway.gateway.app.ledger

import io.github.pdroacordi.llmgateway.testsupport.PostgresDatabase
import org.awaitility.Awaitility.await
import java.sql.DriverManager
import java.time.Duration

/** One row of `usage_ledger`, column name to value, null included. */
internal typealias Row = Map<String, Any?>

/** The ledger over JDBC, since no route reads it before COST-03. */
internal object LedgerRows {
    fun of(
        database: PostgresDatabase,
        requestId: String,
    ): List<Row> = select(database, "WHERE request_id = '$requestId' ORDER BY call_index")

    fun all(database: PostgresDatabase): List<Row> = select(database, "")

    /** The row is written after the reply, so it is waited for. */
    fun awaitOne(
        database: PostgresDatabase,
        requestId: String,
    ): Row {
        await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(25)).until {
            of(database, requestId).isNotEmpty()
        }
        return of(database, requestId).single()
    }

    private fun select(
        database: PostgresDatabase,
        condition: String,
    ): List<Row> =
        DriverManager.getConnection(database.jdbcUrl, database.username, database.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT * FROM usage_ledger $condition").use { rows ->
                    val columns = (1..rows.metaData.columnCount).map(rows.metaData::getColumnName)
                    buildList {
                        while (rows.next()) add(columns.associateWith(rows::getObject))
                    }
                }
            }
        }
}
