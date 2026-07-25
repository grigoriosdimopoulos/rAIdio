package gr.raidio

import android.content.Context
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs
import kotlin.math.round

/**
 * Local band: asks the open radio-browser.info directory for the most
 * listened stations around the user (country from SIM/network, or whatever
 * region the user typed), and lays them out on the FM dial. Stations that
 * carry their real FM frequency in their name (e.g. "SKAI 100.3") land on
 * that exact spot; the rest get free slots spread across the band.
 */
object LocalStations {

    private const val CACHE = "local_stations.json"
    private const val CACHE_VERSION = 2
    private val HOSTS = listOf(
        "de1.api.radio-browser.info",
        "nl1.api.radio-browser.info",
        "at1.api.radio-browser.info"
    )
    private val FREQ_RX = Regex("""\b(8[7-9]|9[0-9]|10[0-8])[.,]([0-9])\b""")

    fun detectRegion(ctx: Context): String {
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val net = tm?.networkCountryIso?.takeIf { it.length == 2 }
        val sim = tm?.simCountryIso?.takeIf { it.length == 2 }
        val loc = ctx.resources.configuration.locales[0].country.takeIf { it.length == 2 }
        return (net ?: sim ?: loc ?: "US").uppercase()
    }

    fun effectiveRegion(ctx: Context): String {
        val prefs = ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
        return prefs.getString("region_override", "")!!.ifBlank { detectRegion(ctx) }
    }

    fun isOverridden(ctx: Context): Boolean =
        !ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
            .getString("region_override", "")!!.isBlank()

    fun setOverride(ctx: Context, region: String) {
        ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
            .edit().putString("region_override", region.trim()).apply()
    }

    // ---- cache -----------------------------------------------------------

    fun cached(ctx: Context): Pair<String, List<Station>>? {
        val f = File(ctx.filesDir, CACHE)
        if (!f.exists()) return null
        return try {
            val o = JSONObject(f.readText())
            if (o.optInt("v") != CACHE_VERSION) return null
            val region = o.getString("region")
            val arr = o.getJSONArray("stations")
            val out = ArrayList<Station>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.getJSONObject(i)
                val tags = ArrayList<String>()
                val ta = s.getJSONArray("tags")
                for (j in 0 until ta.length()) tags.add(ta.getString(j))
                out.add(Station(s.getString("id"), s.getString("name"), s.getString("url"), tags, s.getDouble("freq")))
            }
            if (out.isEmpty()) null else region to out
        } catch (_: Exception) { null }
    }

    fun saveCache(ctx: Context, region: String, stations: List<Station>) {
        try {
            val arr = JSONArray()
            for (s in stations) {
                val o = JSONObject()
                o.put("id", s.id); o.put("name", s.name); o.put("url", s.url)
                o.put("freq", s.freq); o.put("tags", JSONArray(s.tags))
                arr.put(o)
            }
            val root = JSONObject()
            root.put("v", CACHE_VERSION)
            root.put("region", region)
            root.put("ts", System.currentTimeMillis())
            root.put("stations", arr)
            File(ctx.filesDir, CACHE).writeText(root.toString())
        } catch (_: Exception) { }
    }

    // ---- fetch (blocking, call off the main thread) ----------------------

    fun fetch(region: String): List<Station> {
        val raw = ArrayList<JSONObject>()
        var lastErr: Exception? = null
        for (host in HOSTS) {
            try {
                raw.clear()
                if (region.length == 2) {
                    raw.addAll(query(host, "countrycode=${enc(region)}&order=clickcount&reverse=true&limit=300&hidebroken=true"))
                } else {
                    // a city / area name: try it as a state first, then in station names
                    raw.addAll(query(host, "state=${enc(region)}&order=clickcount&reverse=true&limit=150&hidebroken=true"))
                    raw.addAll(query(host, "name=${enc(region)}&order=clickcount&reverse=true&limit=100&hidebroken=true"))
                }
                if (raw.isNotEmpty()) break
            } catch (e: Exception) {
                lastErr = e
            }
        }
        if (raw.isEmpty() && lastErr != null) throw lastErr
        return layout(pick(raw))
    }

    private fun query(host: String, params: String): List<JSONObject> {
        val url = URL("https://$host/json/stations/search?$params")
        val conn = url.openConnection() as HttpURLConnection
        conn.connectTimeout = 7000
        conn.readTimeout = 7000
        conn.setRequestProperty("User-Agent", "rAIdio/1.0 (Android)")
        try {
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val arr = JSONArray(text)
            val out = ArrayList<JSONObject>(arr.length())
            for (i in 0 until arr.length()) out.add(arr.getJSONObject(i))
            return out
        } finally {
            conn.disconnect()
        }
    }

    private fun pick(raw: List<JSONObject>): List<JSONObject> {
        val seen = HashSet<String>()
        val out = ArrayList<JSONObject>()
        for (s in raw) {
            val name = s.optString("name").trim()
            val url = s.optString("url_resolved").ifBlank { s.optString("url") }
            val codec = s.optString("codec").uppercase()
            if (name.isBlank() || url.isBlank()) continue
            if (codec.contains("H.264") || codec.contains("H265")) continue // video feeds
            val key = name.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
            if (key.isBlank() || !seen.add(key)) continue
            out.add(s)
            if (out.size >= 60) break
        }
        return out
    }

    private fun layout(picked: List<JSONObject>): List<Station> {
        val taken = ArrayList<Double>()
        fun near(f: Double) = taken.any { abs(it - f) < 0.15 }

        class Tmp(val o: JSONObject, val name: String, var freq: Double?)

        val tmp = picked.map { o ->
            val name = o.optString("name").trim()
            val m = FREQ_RX.find(name)
            var f: Double? = null
            if (m != null) {
                val cand = "${m.groupValues[1]}.${m.groupValues[2]}".toDouble()
                if (cand in 87.5..108.4 && !near(cand)) {
                    f = cand
                    taken.add(cand)
                }
            }
            Tmp(o, name, f)
        }

        // stations with no frequency of their own: spread over the free dial
        val pending = tmp.filter { it.freq == null }
        val step = 20.4 / (pending.size + 1)
        pending.forEachIndexed { i, t ->
            var f = round((87.7 + step * (i + 1)) * 10) / 10.0
            while (near(f) && f < 108.3) f = round((f + 0.2) * 10) / 10.0
            t.freq = f
            taken.add(f)
        }

        return tmp.map { t ->
            val o = t.o
            val tags = o.optString("tags").split(",")
                .map { it.trim().lowercase() }.filter { it.isNotBlank() }.take(4)
            Station(
                id = "rb-" + o.optString("stationuuid").ifBlank { t.name.lowercase() },
                name = t.name,
                url = o.optString("url_resolved").ifBlank { o.optString("url") },
                tags = tags,
                freq = t.freq!!
            )
        }.sortedBy { it.freq }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
}
