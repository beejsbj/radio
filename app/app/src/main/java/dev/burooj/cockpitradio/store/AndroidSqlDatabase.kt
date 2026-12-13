package dev.burooj.cockpitradio.store

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteCursorDriver
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteQuery

/** [SqlDatabase] on Android's own SQLite, in the app's private storage. */
class AndroidSqlDatabase(private val db: SQLiteDatabase) : SqlDatabase {

    override fun execute(sql: String, vararg args: Any?) {
        if (args.isEmpty()) db.execSQL(sql) else db.execSQL(sql, arrayOf(*args))
    }

    override fun query(sql: String, vararg args: Any?): List<Row> {
        // rawQuery would bind every argument as text; bind each with its own type instead.
        val factory = SQLiteDatabase.CursorFactory { database, driver: SQLiteCursorDriver, editTable, query: SQLiteQuery ->
            args.forEachIndexed { i, value ->
                when (value) {
                    null -> query.bindNull(i + 1)
                    is Long -> query.bindLong(i + 1, value)
                    is Int -> query.bindLong(i + 1, value.toLong())
                    is String -> query.bindString(i + 1, value)
                    else -> error("unsupported SQL argument ${value::class}")
                }
            }
            SQLiteCursor(driver, editTable, query)
        }
        return db.rawQueryWithFactory(factory, sql, null, "").use { cursor ->
            val names = cursor.columnNames
            buildList {
                while (cursor.moveToNext()) {
                    add(names.indices.associate { i -> names[i] to cursor.valueAt(i) })
                }
            }
        }
    }

    override fun <T> transaction(body: () -> T): T {
        db.beginTransaction()
        try {
            val result = body()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    override fun close() = db.close()

    private fun Cursor.valueAt(i: Int): Any? = when (getType(i)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_INTEGER -> getLong(i)
        else -> getString(i)
    }

    companion object {
        fun open(context: Context, name: String = "radio.db"): AndroidSqlDatabase {
            val db = context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null)
            db.enableWriteAheadLogging()
            return AndroidSqlDatabase(db)
        }
    }
}
