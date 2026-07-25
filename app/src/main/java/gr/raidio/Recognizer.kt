package gr.raidio

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Listens to the actual sound instead of trusting the station's text.
 *
 * Grabs a few seconds of the live stream, sends it to AudD's fingerprinting
 * service and gets back artist / title / genres. This is what makes the
 * tuner work on stations that broadcast no "now playing" metadata at all —
 * which is most of them.
 *
 * The clip leaves the phone: that is unavoidable for fingerprinting, since
 * matching needs a reference database of millions of songs. It can be
 * switched off in settings, and nothing else is ever sent.
 */
object Recognizer {

    class Result(
        val artist: String?,
        val title: String,
        val album: String?,
        val genres: List<String>
    )

    private const val ENDPOINT = "https://api.audd.io/"
    private const val CLIP_BYTES = 120_000   // ~7 s of 128 kbps audio
    private const val DEMO_TOKEN = "test"

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE).getBoolean("audio_id", true)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
            .edit().putBoolean("audio_id", on).apply()
    }

    fun token(ctx: Context): String =
        ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
            .getString("audd_token", "")!!.trim().ifBlank { DEMO_TOKEN }

    fun hasOwnToken(ctx: Context): Boolean =
        ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
            .getString("audd_token", "")!!.isNotBlank()

    fun setToken(ctx: Context, t: String) {
        ctx.getSharedPreferences("raidio", Context.MODE_PRIVATE)
            .edit().putString("audd_token", t.trim()).apply()
    }

    /** What came back: a song, an honest "no match", or a service problem. */
    class Outcome(val result: Result?, val serviceRefused: Boolean)

    /** Blocking: grab a clip of the live sound and try to name it. */
    fun identify(ctx: Context, streamUrl: String): Outcome {
        val clip = grabClip(streamUrl)
        if (clip == null || clip.size < 20_000) return Outcome(null, false)
        return post(clip, token(ctx))
    }

    // ---- capturing the sound ---------------------------------------------

    private fun grabClip(streamUrl: String): ByteArray? {
        return try {
            if (streamUrl.substringBefore('?').endsWith(".m3u8", true)) {
                grabHls(streamUrl)
            } else {
                open(streamUrl)?.use { readAtMost(it, CLIP_BYTES) }
            }
        } catch (_: Exception) { null }
    }

    /** HLS: read the playlist, then pull the last couple of media segments. */
    private fun grabHls(playlistUrl: String): ByteArray? {
        val text = open(playlistUrl)?.use { String(readAtMost(it, 200_000)) } ?: return null
        val base = URL(playlistUrl)
        var lines = text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toList()
        if (lines.isEmpty()) return null

        // a master playlist points at more playlists — follow the first variant once
        if (lines.any { it.substringBefore('?').endsWith(".m3u8", true) }) {
            val variant = URL(base, lines.first { it.substringBefore('?').endsWith(".m3u8", true) }).toString()
            val inner = open(variant)?.use { String(readAtMost(it, 200_000)) } ?: return null
            val innerBase = URL(variant)
            lines = inner.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { URL(innerBase, it).toString() }
                .toList()
        } else {
            lines = lines.map { URL(base, it).toString() }
        }
        if (lines.isEmpty()) return null

        val out = ByteArrayOutputStream()
        for (seg in lines.takeLast(3)) {
            open(seg)?.use { out.write(readAtMost(it, CLIP_BYTES)) }
            if (out.size() >= CLIP_BYTES) break
        }
        return if (out.size() > 0) out.toByteArray() else null
    }

    /**
     * Opens a stream, following redirects by hand — HttpURLConnection refuses
     * to cross http↔https on its own, and plenty of stations (radiojar, live24)
     * bounce you exactly like that.
     */
    private fun open(url: String): java.io.InputStream? {
        var current = url
        for (hop in 0 until 5) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 8000
                readTimeout = 12000
                setRequestProperty("User-Agent", "rAIdio/1.0 (Android)")
                setRequestProperty("Icy-MetaData", "0")
            }
            val code = try { conn.responseCode } catch (e: Exception) { conn.disconnect(); return null }
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return null
                current = URL(URL(current), loc).toString()
                continue
            }
            if (code !in 200..299) { conn.disconnect(); return null }
            return conn.inputStream
        }
        return null
    }

    private fun readAtMost(input: java.io.InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream(limit)
        val buf = ByteArray(8192)
        val deadline = System.currentTimeMillis() + 15_000
        while (out.size() < limit && System.currentTimeMillis() < deadline) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    // ---- asking AudD ------------------------------------------------------

    private fun post(clip: ByteArray, token: String): Outcome {
        val boundary = "----raidio" + System.nanoTime()
        val conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 10_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("User-Agent", "rAIdio/1.0 (Android)")
        }
        try {
            DataOutputStream(conn.outputStream).use { out ->
                field(out, boundary, "api_token", token)
                field(out, boundary, "return", "apple_music")
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"clip.mp3\"\r\n")
                out.writeBytes("Content-Type: application/octet-stream\r\n\r\n")
                out.write(clip)
                out.writeBytes("\r\n--$boundary--\r\n")
            }
            if (conn.responseCode !in 200..299) return Outcome(null, true)
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parse(body)
        } catch (_: Exception) {
            return Outcome(null, true)
        } finally {
            conn.disconnect()
        }
    }

    private fun field(out: DataOutputStream, boundary: String, name: String, value: String) {
        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
        out.write(value.toByteArray(Charsets.UTF_8))
        out.writeBytes("\r\n")
    }

    private fun parse(body: String): Outcome {
        val root = JSONObject(body)
        // an "error" status means the service turned us away (bad key, quota);
        // "success" with a null result simply means it didn't know the song
        if (root.optString("status") != "success") return Outcome(null, true)
        val r = root.optJSONObject("result") ?: return Outcome(null, false)
        val title = r.optString("title").trim()
        if (title.isBlank()) return Outcome(null, false)
        val genres = ArrayList<String>()
        r.optJSONObject("apple_music")?.optJSONArray("genreNames")?.let { g ->
            for (i in 0 until g.length()) {
                val name = g.optString(i).trim().lowercase()
                // "Music" is Apple's catch-all bucket — it says nothing about taste
                if (name.isNotBlank() && name != "music") genres.add(name)
            }
        }
        return Outcome(
            Result(
                artist = r.optString("artist").trim().ifBlank { null },
                title = title,
                album = r.optString("album").trim().ifBlank { null },
                genres = genres
            ),
            false
        )
    }
}
