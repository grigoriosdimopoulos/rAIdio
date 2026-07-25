package gr.raidio

import android.content.Context
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * A tiny online learner. Every station/track is broken into features
 * (station id, genre tags, artist, title words); each feature carries a
 * learned weight. like/dislike nudges the weights, score() squashes their
 * sum through a sigmoid so it reads as a 0..1 "match".
 */
class TasteEngine(ctx: Context) {

    private val file = File(ctx.filesDir, "taste.json")
    private val prefs = ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
    private val weights = HashMap<String, Double>()

    var threshold: Double
        get() = prefs.getFloat("threshold", 0.50f).toDouble()
        set(v) { prefs.edit().putFloat("threshold", v.toFloat()).apply() }

    var probeSeconds: Int
        get() = prefs.getInt("probe_seconds", 7)
        set(v) { prefs.edit().putInt("probe_seconds", v).apply() }

    init { load() }

    fun hasLearnedAnything(): Boolean = weights.isNotEmpty()

    fun featuresOf(
        stationId: String,
        tags: List<String>,
        artist: String?,
        title: String?,
        genres: List<String> = emptyList()
    ): List<String> {
        val f = ArrayList<String>()
        f.add("station:$stationId")
        for (t in tags) f.add("tag:" + norm(t))
        // genres come from the song itself, so they carry more signal than the
        // station's blurb — count them twice
        for (g in genres) {
            f.add("genre:" + norm(g))
            f.add("genre:" + norm(g))
        }
        if (!artist.isNullOrBlank()) f.add("artist:" + norm(artist))
        if (!title.isNullOrBlank()) {
            for (w in tokens(title)) f.add("word:$w")
        }
        return f
    }

    fun featuresOf(st: Station, t: TrackInfo?): List<String> =
        featuresOf(st.id, st.tags, t?.artist, t?.title, t?.genres ?: emptyList())

    fun score(st: Station, t: TrackInfo?): Double = scoreFeatures(featuresOf(st, t))

    fun scoreFeatures(feats: List<String>): Double {
        if (feats.isEmpty()) return 0.5
        var s = 0.0
        for (f in feats) s += weights[f] ?: 0.0
        return 1.0 / (1.0 + exp(-s / sqrt(feats.size.toDouble())))
    }

    @Synchronized
    fun learn(feats: List<String>, liked: Boolean) {
        val lr = if (liked) 0.6 else -0.6
        for (f in feats) {
            val w = ((weights[f] ?: 0.0) + lr).coerceIn(-4.0, 4.0)
            weights[f] = w
        }
        save()
    }

    @Synchronized
    fun reset() {
        weights.clear()
        save()
    }

    private fun norm(s: String): String = s.trim().lowercase()

    private fun tokens(s: String): List<String> =
        s.lowercase().split(Regex("[^\\p{L}\\p{N}]+"))
            .filter { it.length >= 3 && it !in STOP }

    private fun load() {
        if (!file.exists()) return
        try {
            val o = JSONObject(file.readText())
            for (k in o.keys()) weights[k] = o.getDouble(k)
        } catch (_: Exception) { /* corrupt file: start fresh */ }
    }

    private fun save() {
        try {
            val o = JSONObject()
            for ((k, v) in weights) o.put(k, v)
            file.writeText(o.toString())
        } catch (_: Exception) { }
    }

    companion object {
        private val STOP = setOf("the", "and", "feat", "with", "for", "you", "remix", "mix", "edit", "version", "radio")
    }
}
