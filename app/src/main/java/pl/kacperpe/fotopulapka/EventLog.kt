package pl.kacperpe.fotopulapka

import android.content.Context

/** Lista nagranych klipów (najnowsze na początku), trzymana w SharedPreferences. */
object EventLog {
    private const val PREFS = "events"
    private const val KEY = "list"
    private const val MAX = 300

    data class Entry(val uri: String, val time: Long, val seconds: Int)

    @Synchronized
    fun add(ctx: Context, uri: String, time: Long, seconds: Int) {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val old = p.getString(KEY, "") ?: ""
        val line = "$uri\t$time\t$seconds"
        val all = (listOf(line) + old.split("\n").filter { it.isNotBlank() }).take(MAX)
        p.edit().putString(KEY, all.joinToString("\n")).apply()
    }

    @Synchronized
    fun all(ctx: Context): List<Entry> {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = p.getString(KEY, "") ?: ""
        return raw.split("\n").mapNotNull { l ->
            val parts = l.split("\t")
            if (parts.size < 3) null
            else Entry(parts[0], parts[1].toLongOrNull() ?: 0L, parts[2].toIntOrNull() ?: 0)
        }
    }
}
