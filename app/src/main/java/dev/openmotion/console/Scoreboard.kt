package dev.openmotion.console

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lasting high scores, kept on the device (no accounts, no cloud). Top [KEEP] per game, newest
 * first among equal scores. Reads come from an in-memory copy; writes go to SharedPreferences.
 * Thread-safe.
 */
class Scoreboard(context: Context) {
    /** [name] is who played, as picked in the lobby. */
    data class Entry(val score: Int, val epochMillis: Long, val player: Int, val detail: String, val name: String)

    private val prefs = context.getSharedPreferences("scoreboard", Context.MODE_PRIVATE)
    private val cache = HashMap<String, List<Entry>>()
    private val plays = HashMap<String, Int>()

    @Synchronized
    fun top(gameId: String): List<Entry> = cache.getOrPut(gameId) { load(gameId) }

    fun best(gameId: String): Int = top(gameId).firstOrNull()?.score ?: 0

    @Synchronized
    fun plays(gameId: String): Int = plays.getOrPut(gameId) { prefs.getInt("plays_$gameId", 0) }

    /** Records one finished round. Returns each submitted entry's rank (0 = new best), or -1 if it didn't place. */
    @Synchronized
    fun submit(gameId: String, results: List<Entry>): List<Int> {
        val list = top(gameId).toMutableList()
        list.addAll(results)
        list.sortWith(compareByDescending<Entry> { it.score }.thenByDescending { it.epochMillis })
        val kept = list.take(KEEP)
        cache[gameId] = kept
        val count = plays(gameId) + 1
        plays[gameId] = count
        prefs.edit()
            .putString("top_$gameId", encode(kept))
            .putInt("plays_$gameId", count)
            .apply()
        return results.map { r -> kept.indexOfFirst { it === r } }
    }

    @Synchronized
    fun clear() {
        cache.clear()
        plays.clear()
        prefs.edit().clear().apply()
    }

    private fun load(gameId: String): List<Entry> {
        val raw = prefs.getString("top_$gameId", null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val player = o.optInt("p", 0)
                // Scores from before named players only know the slot.
                Entry(o.getInt("s"), o.getLong("t"), player, o.optString("d", ""), o.optString("n", "P${player + 1}"))
            }
        }.onFailure { AppLog.w("Scoreboard for $gameId unreadable; starting fresh", it) }.getOrDefault(emptyList())
    }

    private fun encode(list: List<Entry>): String {
        val arr = JSONArray()
        for (e in list) arr.put(JSONObject().put("s", e.score).put("t", e.epochMillis).put("p", e.player).put("d", e.detail).put("n", e.name))
        return arr.toString()
    }

    companion object {
        const val KEEP = 10
    }
}
