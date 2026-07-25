package gr.raidio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.extractor.metadata.icy.IcyInfo
import java.util.Locale
import java.util.Random
import kotlin.math.abs

/**
 * Holds the player and the greedy scan state machine.
 *
 * Scan = try stations in order of expected taste score (best guess first),
 * listen just long enough to catch the "now playing" metadata, score it,
 * and STOP at the first station that clears the threshold — not the global
 * best. If nothing clears it, settle for the best thing heard on the pass.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RadioService : Service(), Player.Listener {

    inner class LocalBinder : Binder() {
        val service: RadioService get() = this@RadioService
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var player: ExoPlayer

    lateinit var stations: List<Station>
        private set

    var listener: (() -> Unit)? = null

    var current: Station? = null; private set
    var track: TrackInfo? = null; private set
    var scanning = false; private set
    var playing = false; private set
    var status = "quiet. press scan, or drag the dial."; private set
    var lastScore = -1.0; private set

    private var order: List<Station> = emptyList()
    private var scanIdx = 0
    private var best: Station? = null
    private var bestScore = -1.0
    private var bestTrack: TrackInfo? = null
    private var settling = false

    override fun onCreate() {
        super.onCreate()
        Core.init(this)
        stations = StationRepo.load(this)
        player = ExoPlayer.Builder(this).build()
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        player.addListener(this)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        player.release()
        super.onDestroy()
    }

    // ---- public controls -------------------------------------------------

    fun startScan(excludeId: String? = null) {
        val rnd = Random()
        order = stations
            .filter { it.id != excludeId }
            .sortedByDescending { Core.taste.score(it, null) + rnd.nextGaussian() * 0.01 }
        scanIdx = 0
        best = null; bestScore = -1.0; bestTrack = null
        settling = false
        scanning = true
        probe()
    }

    fun stopScanAndStay() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacksAndMessages(null)
        status = current?.let { "held at ${fmtFreq(it.freq)} — ${it.name}" } ?: "stopped"
        push()
    }

    fun tune(st: Station) {
        scanning = false
        settling = false
        handler.removeCallbacksAndMessages(null)
        status = "tuned by hand — ${st.name}"
        tuneInternal(st)
    }

    fun tuneNearest(freq: Double) {
        stations.minByOrNull { abs(it.freq - freq) }?.let { tune(it) }
    }

    fun step(dir: Int) {
        val cur = current
        val idx = if (cur == null) {
            if (dir > 0) 0 else stations.size - 1
        } else {
            (stations.indexOfFirst { it.id == cur.id } + dir + stations.size) % stations.size
        }
        tune(stations[idx])
    }

    fun stopPlayback() {
        scanning = false
        settling = false
        handler.removeCallbacksAndMessages(null)
        player.stop()
        playing = false
        status = "quiet. press scan, or drag the dial."
        stopForeground(STOP_FOREGROUND_REMOVE)
        push()
    }

    fun like() {
        val st = current ?: return
        val t = track
        Core.taste.learn(Core.taste.featuresOf(st.id, st.tags, t?.artist, t?.title), true)
        if (t != null) Core.history.setVerdict(st, t, 1)
        lastScore = Core.taste.score(st, t)
        status = "noted: more of this."
        push()
    }

    /** Wrong choice: learn from it and immediately move on. */
    fun dislike() {
        val st = current ?: return
        val t = track
        Core.taste.learn(Core.taste.featuresOf(st.id, st.tags, t?.artist, t?.title), false)
        if (t != null) Core.history.setVerdict(st, t, -1)
        status = "noted: not that. moving on…"
        push()
        startScan(excludeId = st.id)
    }

    // ---- scan machinery --------------------------------------------------

    private val probeTimeout = Runnable {
        if (scanning) evaluate(null)
    }

    private fun probe() {
        if (scanIdx >= order.size) {
            // pass finished with no station over the line — settle for best
            val b = best
            scanning = false
            if (b != null) {
                settling = true
                status = "no clean match — settling for best heard (${pct(bestScore)})"
                tuneInternal(b)
            } else {
                status = "nothing came through. check the aerial (network)?"
                push()
            }
            return
        }
        val st = order[scanIdx]
        status = "scanning… ${fmtFreq(st.freq)}  ${st.name}"
        tuneInternal(st)
        handler.removeCallbacks(probeTimeout)
        handler.postDelayed(probeTimeout, Core.taste.probeSeconds * 1000L)
    }

    private fun evaluate(t: TrackInfo?) {
        val st = current ?: return
        val score = Core.taste.score(st, t)
        lastScore = score
        val cold = !Core.taste.hasLearnedAnything()
        if (score >= Core.taste.threshold || (cold && t != null)) {
            scanning = false
            handler.removeCallbacks(probeTimeout)
            status = if (cold)
                "first catch — teach me with ♥ / ✕"
            else
                "locked: match ${pct(score)} ≥ ${pct(Core.taste.threshold)}"
            t?.let { Core.history.addHeard(st, it) }
            push()
            updateNotification()
        } else {
            if (score > bestScore) { bestScore = score; best = st; bestTrack = t }
            scanIdx++
            probe()
        }
    }

    // ---- tuning / player -------------------------------------------------

    private fun tuneInternal(st: Station) {
        current = st
        track = null
        lastScore = -1.0
        player.setMediaItem(MediaItem.fromUri(st.url))
        player.prepare()
        player.playWhenReady = true
        playing = true
        goForeground()
        push()
        updateNotification()
    }

    private fun onNewTrackRaw(raw: String) {
        val st = current ?: return
        val t = TrackInfo.parse(raw) ?: return
        if (t.raw == track?.raw) return
        if (t.raw.equals(st.name, ignoreCase = true)) return // some streams echo the station name
        track = t
        if (scanning) {
            handler.removeCallbacks(probeTimeout)
            evaluate(t)
        } else {
            Core.history.addHeard(st, t)
            lastScore = Core.taste.score(st, t)
            if (settling) {
                settling = false
                status = "settled here — best of the pass"
            }
            push()
            updateNotification()
        }
    }

    override fun onMetadata(metadata: Metadata) {
        for (i in 0 until metadata.length()) {
            val e = metadata.get(i)
            if (e is IcyInfo) e.title?.let { onNewTrackRaw(it) }
        }
    }

    override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) {
        val t = mediaMetadata.title?.toString()
        if (!t.isNullOrBlank()) onNewTrackRaw(t)
    }

    override fun onPlayerError(error: PlaybackException) {
        if (scanning) {
            status = "static at ${current?.let { fmtFreq(it.freq) } ?: "?"} — skipping"
            push()
            scanIdx++
            probe()
        } else {
            status = "lost the signal. scan again?"
            playing = false
            push()
        }
    }

    // ---- notification ----------------------------------------------------

    private fun goForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun updateNotification() {
        if (!playing) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL, "playback", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat_antenna)
            .setContentTitle(current?.let { "${fmtFreq(it.freq)}  ${it.name}" } ?: "rAIdio")
            .setContentText(track?.raw ?: "…")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun push() {
        listener?.invoke()
    }

    companion object {
        private const val CHANNEL = "raidio.playback"
        private const val NOTIF_ID = 41

        fun fmtFreq(f: Double): String = String.format(Locale.US, "%.1f", f)
        fun pct(v: Double): String = "${(v * 100).toInt()}%"
    }
}
