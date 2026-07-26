package gr.raidio

import android.content.Context
import org.json.JSONObject
import java.io.File
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * A small online learner over two kinds of evidence.
 *
 * A station and its blurb tags describe *everything* it ever plays, so they
 * are only a prior — a hunch before the music starts. The song's own genre,
 * artist and title are the actual evidence. Once we know what is playing,
 * the prior steps aside; otherwise liking two songs on one station would
 * pin the tuner there forever, judging adverts as favourites.
 *
 * Feedback moves the weights along the logistic gradient, so a verdict the
 * model already agrees with barely shifts anything and nothing runs away.
 */
class TasteEngine(ctx: Context) {

    private val file = File(ctx.filesDir, "taste.json")
    private val prefs = ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
    private val weights = HashMap<String, Double>()

    var threshold: Double
        get() = prefs.getFloat("threshold", 0.55f).toDouble()
        set(v) { prefs.edit().putFloat("threshold", v.toFloat()).apply() }

    var probeSeconds: Int
        get() = prefs.getInt("probe_seconds", 7)
        set(v) { prefs.edit().putInt("probe_seconds", v).apply() }

    init { load() }

    fun hasLearnedAnything(): Boolean = weights.isNotEmpty()

    /** How many verdicts it has been given — how much its opinion is worth. */
    var feedbackCount: Int
        get() = prefs.getInt("feedback_count", 0)
        private set(v) { prefs.edit().putInt("feedback_count", v).apply() }

    /** Enough taught that it may walk away from a song on its own. */
    fun confidentEnoughToWander(): Boolean = feedbackCount >= 3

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
        var songSum = 0.0
        var priorSum = 0.0
        var songKnown = false
        for (f in feats) {
            val v = weights[f] ?: 0.0
            if (isPrior(f)) priorSum += v else { songSum += v; songKnown = true }
        }
        // knowing the song makes the station's reputation nearly irrelevant
        val total = songSum + (if (songKnown) PRIOR_WEIGHT_WITH_SONG else 1.0) * priorSum
        return 1.0 / (1.0 + exp(-total / sqrt(feats.size.toDouble())))
    }

    @Synchronized
    fun learn(feats: List<String>, liked: Boolean) {
        if (feats.isEmpty()) return
        val p = scoreFeatures(feats)
        val err = (if (liked) 1.0 else 0.0) - p
        val n = sqrt(feats.size.toDouble())
        for (f in feats) {
            val k = kind(f)
            val moved = (weights[f] ?: 0.0) + LR[k] * err / n
            weights[f] = moved.coerceIn(-CAP[k], CAP[k])
        }
        feedbackCount++
        save()
    }

    @Synchronized
    fun reset() {
        weights.clear()
        feedbackCount = 0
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
            for (k in o.keys()) {
                val cap = CAP[kind(k)]
                // weights saved by older builds used a flat scale; clamping keeps
                // the preferences while making them safe under the new one
                weights[k] = o.getDouble(k).coerceIn(-cap, cap)
            }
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

        private const val STATION = 0
        private const val TAG = 1
        private const val GENRE = 2
        private const val ARTIST = 3
        private const val WORD = 4

        /** how fast each kind of evidence learns */
        private val LR = doubleArrayOf(0.25, 0.20, 1.80, 2.20, 0.30)
        /** how far each kind is ever allowed to go */
        private val CAP = doubleArrayOf(0.60, 0.60, 4.0, 4.0, 0.80)

        /** the station's say once the song itself is known */
        private const val PRIOR_WEIGHT_WITH_SONG = 0.25

        private fun kind(f: String): Int = when {
            f.startsWith("station:") -> STATION
            f.startsWith("tag:") -> TAG
            f.startsWith("genre:") -> GENRE
            f.startsWith("artist:") -> ARTIST
            else -> WORD
        }

        private fun isPrior(f: String): Boolean {
            val k = kind(f)
            return k == STATION || k == TAG
        }
    }
}
