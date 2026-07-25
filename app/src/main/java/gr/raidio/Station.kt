package gr.raidio

import android.content.Context
import org.json.JSONArray

data class Station(
    val id: String,
    val name: String,
    val url: String,
    val tags: List<String>,
    val freq: Double
)

data class TrackInfo(val artist: String?, val title: String, val raw: String) {
    companion object {
        fun parse(rawIn: String): TrackInfo? {
            val raw = rawIn.trim()
            if (raw.length < 2) return null
            val cut = raw.indexOf(" - ")
            return if (cut > 0 && cut < raw.length - 3) {
                TrackInfo(raw.substring(0, cut).trim(), raw.substring(cut + 3).trim(), raw)
            } else {
                TrackInfo(null, raw, raw)
            }
        }
    }
}

object StationRepo {
    private var cache: List<Station>? = null

    fun load(ctx: Context): List<Station> {
        cache?.let { return it }
        val text = ctx.assets.open("stations.json").bufferedReader().use { it.readText() }
        val arr = JSONArray(text)
        val out = ArrayList<Station>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val tags = ArrayList<String>()
            val ta = o.getJSONArray("tags")
            for (j in 0 until ta.length()) tags.add(ta.getString(j))
            out.add(Station(o.getString("id"), o.getString("name"), o.getString("url"), tags, o.getDouble("freq")))
        }
        val sorted = out.sortedBy { it.freq }
        cache = sorted
        return sorted
    }

    fun byId(ctx: Context, id: String): Station? = load(ctx).firstOrNull { it.id == id }
}
