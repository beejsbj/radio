package dev.burooj.cockpitradio.store

import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/** [SqlDatabase] on sqlite-jdbc, so the store's real SQL runs in JVM unit tests. [file] null is in-memory. */
class JdbcSqlDatabase(file: File?) : SqlDatabase {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:${file?.absolutePath ?: ":memory:"}")

    override fun execute(sql: String, vararg args: Any?) {
        conn.prepareStatement(sql).use { st ->
            bind(st, args)
            st.executeUpdate()
        }
    }

    override fun query(sql: String, vararg args: Any?): List<Row> =
        conn.prepareStatement(sql).use { st ->
            bind(st, args)
            st.executeQuery().use { rs ->
                val meta = rs.metaData
                buildList {
                    while (rs.next()) {
                        add((1..meta.columnCount).associate { i ->
                            // Android's SQLite hands back every integer as a Long; match it.
                            meta.getColumnLabel(i) to (rs.getObject(i).let { if (it is Int) it.toLong() else it })
                        })
                    }
                }
            }
        }

    override fun <T> transaction(body: () -> T): T {
        conn.autoCommit = false
        try {
            val result = body()
            conn.commit()
            return result
        } catch (e: Throwable) {
            conn.rollback()
            throw e
        } finally {
            conn.autoCommit = true
        }
    }

    override fun close() = conn.close()

    private fun bind(st: java.sql.PreparedStatement, args: Array<out Any?>) {
        args.forEachIndexed { i, value ->
            when (value) {
                null -> st.setNull(i + 1, java.sql.Types.NULL)
                is Long -> st.setLong(i + 1, value)
                is Int -> st.setLong(i + 1, value.toLong())
                is String -> st.setString(i + 1, value)
                else -> error("unsupported SQL argument ${value::class}")
            }
        }
    }
}
