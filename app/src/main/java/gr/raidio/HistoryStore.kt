package gr.raidio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class HistoryStore(ctx: Context) {

    class Entry(
        val ts: Long,
        val stationId: String,
        val stationName: String,
        val freq: Double,
        val artist: String?,
        val title: String,
        var verdict: Int, // 1 liked, -1 disliked, 0 just heard
        val genres: List<String> = emptyList(),
        val fromAudio: Boolean = false
    )

    private val file = File(ctx.filesDir, "history.json")
    private val items = ArrayList<Entry>() // newest first

    init { load() }

    @Synchronized
    fun addHeard(st: Station, t: TrackInfo) {
        val head = items.firstOrNull()
        if (head != null && head.stationId == st.id && head.title == t.title) return
        items.add(0, entry(st, t, 0))
        while (items.size > 400) items.removeAt(items.size - 1)
        save()
    }

    @Synchronized
    fun setVerdict(st: Station, t: TrackInfo, verdict: Int) {
        val e = items.firstOrNull { it.stationId == st.id && it.title == t.title }
        if (e != null) {
            e.verdict = verdict
        } else {
            items.add(0, entry(st, t, verdict))
        }
        save()
    }

    private fun entry(st: Station, t: TrackInfo, verdict: Int) = Entry(
        System.currentTimeMillis(), st.id, st.name, st.freq,
        t.artist, t.title, verdict, t.genres, t.fromAudio
    )

    @Synchronized
    fun setVerdictAt(ts: Long, verdict: Int) {
        items.firstOrNull { it.ts == ts }?.verdict = verdict
        save()
    }

    @Synchronized
    fun all(): List<Entry> = ArrayList(items)

    @Synchronized
    fun clear() {
        items.clear()
        save()
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val genres = ArrayList<String>()
                o.optJSONArray("genres")?.let { g ->
                    for (j in 0 until g.length()) genres.add(g.getString(j))
                }
                items.add(
                    Entry(
                        o.getLong("ts"), o.getString("sid"), o.getString("sname"),
                        o.getDouble("freq"), o.optString("artist").ifBlank { null },
                        o.getString("title"), o.getInt("verdict"),
                        genres, o.optBoolean("audio", false)
                    )
                )
            }
        } catch (_: Exception) { }
    }

    private fun save() {
        try {
            val arr = JSONArray()
            for (e in items) {
                val o = JSONObject()
                o.put("ts", e.ts); o.put("sid", e.stationId); o.put("sname", e.stationName)
                o.put("freq", e.freq); o.put("artist", e.artist ?: ""); o.put("title", e.title)
                o.put("verdict", e.verdict)
                o.put("genres", JSONArray(e.genres))
                o.put("audio", e.fromAudio)
                arr.put(o)
            }
            file.writeText(arr.toString())
        } catch (_: Exception) { }
    }
}
