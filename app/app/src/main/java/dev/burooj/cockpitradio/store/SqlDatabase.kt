package dev.burooj.cockpitradio.store

/** One result row, by column name. Values are `Long`, `String` or null. */
typealias Row = Map<String, Any?>

/**
 * The little SQLite surface the conversation store needs, blocking and single-connection.
 *
 * Why not Room: the store is two tables, and Room (3.x) needs KSP, whose version AGP pins, and a
 * device or Robolectric to test against. This seam keeps the real SQL under test on the JVM
 * (sqlite-jdbc in the tests) and Android's own SQLite in the app ([AndroidSqlDatabase]), with no
 * annotation processor on bjslab's 2 GiB build slot. Callers serialise access.
 *
 * Arguments are `String`, `Long`, `Int` or null, bound with their own type (so `position < ?`
 * compares numbers, not text).
 */
interface SqlDatabase : AutoCloseable {
    fun execute(sql: String, vararg args: Any?)
    fun query(sql: String, vararg args: Any?): List<Row>

    /** Runs [body] atomically: all of its writes land, or none do. */
    fun <T> transaction(body: () -> T): T
}
