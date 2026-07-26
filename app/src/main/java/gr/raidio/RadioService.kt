package gr.raidio

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.SharedPreferences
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
 *
 * Two bands share the dial: WORLD (curated streams shipped in assets) and
 * LOCAL (stations around the user, fetched from radio-browser.info).
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class RadioService : Service(), Player.Listener {

    enum class Band { WORLD, LOCAL }

    inner class LocalBinder : Binder() {
        val service: RadioService get() = this@RadioService
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var player: ExoPlayer
    private lateinit var prefs: SharedPreferences

    private var worldStations: List<Station> = emptyList()
    var localStations: List<Station> = emptyList()
        private set
    var fetchingLocal = false
        private set

    var band: Band = Band.WORLD
        private set

    val stations: List<Station>
        get() = if (band == Band.LOCAL) localStations else worldStations

    var listener: (() -> Unit)? = null

    var current: Station? = null; private set
    var track: TrackInfo? = null; private set
    var scanning = false; private set
    var playing = false; private set
    var status = ""; private set
    var lastScore = -1.0; private set

    private var order: List<Station> = emptyList()
    private var scanIdx = 0
    private var best: Station? = null
    private var bestScore = -1.0
    private var settling = false

    /** bumped on every tune, so a late recognition can tell it's stale */
    private var tuneGen = 0
    private val recogPool = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val recogCooldown = HashMap<String, Long>()
    var recognizing = false; private set

    /**
     * What each station was last heard playing, and until when that is still
     * believable. A song runs three or four minutes, so re-tuning inside that
     * window costs nothing instead of spending another fingerprint.
     */
    private val recogMemory = HashMap<String, Pair<Long, TrackInfo>>()

    /** Fingerprints left in this scan pass — keeps one sweep from burning a whole quota. */
    private var recogBudget = 0

    /**
     * True when the tuner picked this station itself, so it is free to walk
     * away once the song turns. Tuning by hand or holding a station means the
     * choice was yours, and it stays put.
     */
    private var autoHunt = false
    private var lastWanderAt = 0L
    /** stations that announce their songs in text — no need to fingerprint those on a timer */
    private val icyStations = HashSet<String>()

    /** While parked, look again now and then in case the song changed. */
    private val recheckSong: Runnable = object : Runnable {
        override fun run() {
            val st = current
            if (!playing || scanning || st == null) return
            if (!icyStations.contains(st.id) && Recognizer.isEnabled(this@RadioService)) {
                recogMemory.remove(st.id)
                recognizeNow(true)
            }
            handler.postDelayed(this, RECHECK_MS)
        }
    }

    private fun parkHere(chosenByTuner: Boolean) {
        autoHunt = chosenByTuner
        handler.removeCallbacks(recheckSong)
        handler.postDelayed(recheckSong, RECHECK_MS)
    }

    override fun onCreate() {
        super.onCreate()
        Core.init(this)
        prefs = getSharedPreferences("raidio", MODE_PRIVATE)
        worldStations = StationRepo.load(this)
        band = try { Band.valueOf(prefs.getString("band", "WORLD")!!) } catch (_: Exception) { Band.WORLD }
        LocalStations.cached(this)?.let { (region, list) ->
            if (region == LocalStations.effectiveRegion(this)) localStations = list
        }
        status = getString(R.string.status_idle)
        player = ExoPlayer.Builder(this).build()
        player.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            true
        )
        player.addListener(this)
        if (band == Band.LOCAL && localStations.isEmpty()) refreshLocal()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        recogPool.shutdownNow()
        player.release()
        super.onDestroy()
    }

    // ---- listening to the sound ------------------------------------------

    /**
     * Identify what is playing by fingerprinting the audio itself. Stations
     * that publish ICY text get identified for free, so this only fires when
     * that text hasn't shown up — after a short grace period.
     */
    private val recognizeSoon = Runnable { recognizeNow(false) }

    private fun scheduleRecognition(graceMs: Long) {
        handler.removeCallbacks(recognizeSoon)
        if (!Recognizer.isEnabled(this)) return
        handler.postDelayed(recognizeSoon, graceMs)
    }

    private fun remembered(st: Station): TrackInfo? {
        val (until, t) = recogMemory[st.id] ?: return null
        return if (System.currentTimeMillis() < until) t else null
    }

    /**
     * Mid-scan, don't spend a fingerprint on a station the learned weights
     * already rule out, and never spend more than a handful in one sweep.
     * Off-scan the user asked for it, so always oblige.
     */
    private fun worthFingerprinting(st: Station): Boolean {
        if (!Recognizer.isEnabled(this)) return false
        if (!scanning) return true
        if (recogBudget <= 0) return false
        if (Core.taste.hasLearnedAnything() &&
            Core.taste.score(st, null) < Core.taste.threshold * 0.7
        ) return false
        return true
    }

    /** @param force ignore the per-station cooldown (used by the manual button) */
    fun recognizeNow(force: Boolean) {
        val st = current ?: return
        if (!Recognizer.isEnabled(this)) return
        if (recognizing) return

        // free answer: this station was identified a moment ago
        if (!force) {
            remembered(st)?.let { onTrackIdentified(it); return }
            if (!worthFingerprinting(st)) {
                if (scanning) evaluate(track)
                return
            }
        }
        val now = System.currentTimeMillis()
        if (!force && (recogCooldown[st.id] ?: 0L) > now) return
        recogCooldown[st.id] = now + 30_000
        if (scanning) recogBudget--

        val gen = tuneGen
        recognizing = true
        if (!scanning) {
            status = getString(R.string.status_listening_hard, st.name)
            push()
        }
        recogPool.execute {
            val out = try {
                Recognizer.identify(this, st.url)
            } catch (_: Exception) {
                Recognizer.Outcome(null, true)
            }
            handler.post {
                recognizing = false
                if (gen != tuneGen) return@post          // we've moved on since
                val song = out.result
                if (song != null) {
                    val t = TrackInfo.fromRecognition(song)
                    recogMemory[st.id] = (System.currentTimeMillis() + 180_000) to t
                    onTrackIdentified(t)
                    return@post
                }
                // back off harder when the service itself turned us away
                recogCooldown[st.id] = System.currentTimeMillis() +
                    if (out.serviceRefused) 120_000 else 20_000
                if (scanning) {
                    // talk, ads or silence — judge the station on what we have
                    evaluate(track)
                } else {
                    status = getString(
                        if (out.serviceRefused) R.string.status_ear_refused else R.string.status_no_id
                    )
                    push()
                }
            }
        }
    }

    // ---- bands -----------------------------------------------------------

    fun toggleBand() {
        scanning = false
        settling = false
        handler.removeCallbacksAndMessages(null)
        band = if (band == Band.WORLD) Band.LOCAL else Band.WORLD
        prefs.edit().putString("band", band.name).apply()
        if (band == Band.LOCAL && localStations.isEmpty()) {
            refreshLocal()
        } else {
            status = getString(
                if (band == Band.LOCAL) R.string.status_band_local else R.string.status_band_world
            )
            push()
        }
    }

    /** Re-ask the directory for local stations (also after a region change). */
    fun refreshLocal() {
        if (fetchingLocal) return
        fetchingLocal = true
        val region = LocalStations.effectiveRegion(this)
        status = getString(R.string.local_searching, region)
        push()
        Thread {
            try {
                val list = LocalStations.fetch(region)
                LocalStations.saveCache(this, region, list)
                handler.post {
                    fetchingLocal = false
                    localStations = list
                    status = if (list.isEmpty())
                        getString(R.string.local_none, region)
                    else
                        getString(R.string.local_found, list.size, region)
                    push()
                }
            } catch (_: Exception) {
                handler.post {
                    fetchingLocal = false
                    status = getString(R.string.local_fail)
                    push()
                }
            }
        }.start()
    }

    // ---- public controls -------------------------------------------------

    fun startScan(excludeId: String? = null) {
        if (stations.isEmpty()) {
            status = if (fetchingLocal)
                getString(R.string.local_searching, LocalStations.effectiveRegion(this))
            else
                getString(R.string.local_none, LocalStations.effectiveRegion(this))
            push()
            return
        }
        val rnd = Random()
        order = stations
            .filter { it.id != excludeId }
            // score against what we last heard there, when we know it
            .sortedByDescending { Core.taste.score(it, remembered(it)) + rnd.nextGaussian() * 0.03 }
        scanIdx = 0
        best = null; bestScore = -1.0
        settling = false
        scanning = true
        recogBudget = 12
        handler.removeCallbacks(recheckSong)
        probe()
    }

    fun stopScanAndStay() {
        if (!scanning) return
        scanning = false
        handler.removeCallbacksAndMessages(null)
        parkHere(chosenByTuner = false)
        status = current?.let { getString(R.string.status_held, fmtFreq(it.freq), it.name) }
            ?: getString(R.string.status_idle)
        push()
    }

    fun tune(st: Station) {
        scanning = false
        settling = false
        handler.removeCallbacksAndMessages(null)
        status = getString(R.string.status_tuned, st.name)
        tuneInternal(st)
        parkHere(chosenByTuner = false)
        scheduleRecognition(3000)
    }

    fun tuneNearest(freq: Double) {
        stations.minByOrNull { abs(it.freq - freq) }?.let { tune(it) }
    }

    fun step(dir: Int) {
        if (stations.isEmpty()) return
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
        tuneGen++
        handler.removeCallbacksAndMessages(null)
        player.stop()
        playing = false
        status = getString(R.string.status_idle)
        stopForeground(STOP_FOREGROUND_REMOVE)
        push()
    }

    fun like() {
        val st = current ?: return
        val t = track
        Core.taste.learn(Core.taste.featuresOf(st, t), true)
        if (t != null) Core.history.setVerdict(st, t, 1)
        lastScore = Core.taste.score(st, t)
        status = getString(R.string.status_noted_like)
        push()
    }

    /** Wrong choice: learn from it and immediately move on. */
    fun dislike() {
        val st = current ?: return
        val t = track
        Core.taste.learn(Core.taste.featuresOf(st, t), false)
        if (t != null) Core.history.setVerdict(st, t, -1)
        status = getString(R.string.status_noted_dislike)
        push()
        startScan(excludeId = st.id)
    }

    // ---- scan machinery --------------------------------------------------

    private var probeExtensions = 0

    private val probeTimeout: Runnable = object : Runnable {
        override fun run() {
            if (!scanning) return
            // don't judge a station while its fingerprint is still in the post
            if (recognizing && probeExtensions < 8) {
                probeExtensions++
                handler.postDelayed(this, 1500)
                return
            }
            evaluate(track)
        }
    }

    private fun probe() {
        if (scanIdx >= order.size) {
            // pass finished with no station over the line — settle for best
            val b = best
            scanning = false
            if (b != null) {
                settling = true
                status = getString(R.string.status_settling, pct(bestScore))
                tuneInternal(b)
                parkHere(chosenByTuner = true)
            } else {
                status = getString(R.string.status_nothing)
                push()
            }
            return
        }
        val st = order[scanIdx]
        status = getString(R.string.status_scanning, fmtFreq(st.freq), st.name)
        tuneInternal(st)
        probeExtensions = 0
        handler.removeCallbacks(probeTimeout)

        // heard this one a moment ago — judge it straight away, for free
        val known = remembered(st)
        if (known != null) {
            track = known
            handler.post { if (scanning) evaluate(known) }
            return
        }
        handler.postDelayed(probeTimeout, Core.taste.probeSeconds * 1000L)
        scheduleRecognition(2000)
    }

    private fun evaluate(t: TrackInfo?) {
        val st = current ?: return
        val score = Core.taste.score(st, t)
        lastScore = score
        val cold = !Core.taste.hasLearnedAnything()
        if (score >= Core.taste.threshold || (cold && t != null)) {
            scanning = false
            handler.removeCallbacks(probeTimeout)
            parkHere(chosenByTuner = true)
            status = if (cold)
                getString(R.string.status_first_catch)
            else
                getString(R.string.status_locked, pct(score), pct(Core.taste.threshold))
            t?.let { Core.history.addHeard(st, it) }
            push()
            updateNotification()
        } else {
            if (score > bestScore) { bestScore = score; best = st }
            scanIdx++
            probe()
        }
    }

    // ---- tuning / player -------------------------------------------------

    private fun tuneInternal(st: Station) {
        current = st
        track = null
        lastScore = -1.0
        tuneGen++
        handler.removeCallbacks(recognizeSoon)
        player.setMediaItem(MediaItem.fromUri(st.url))
        player.prepare()
        player.playWhenReady = true
        playing = true
        goForeground()
        push()
        updateNotification()
    }

    /** Text the station published about itself. Cheap, but often junk. */
    private fun onNewTrackRaw(raw: String) {
        val st = current ?: return
        val t = TrackInfo.parse(raw) ?: return
        if (t.raw == track?.raw) return
        if (t.raw.equals(st.name, ignoreCase = true)) return // some streams echo the station name

        // "Artist - Title" is a real song credit; a bare line is usually the
        // station plugging itself, so let the ear settle it instead.
        if (t.artist == null && Recognizer.isEnabled(this)) {
            if (track == null) track = t
            push()
            return
        }
        handler.removeCallbacks(recognizeSoon)
        icyStations.add(st.id)   // this one credits its songs; no need to listen on a timer
        onTrackIdentified(t)
    }

    /** A song we're confident about, from the text or from the sound. */
    private fun onTrackIdentified(t: TrackInfo) {
        val st = current ?: return
        track = t
        Core.history.addHeard(st, t)
        if (scanning) {
            handler.removeCallbacks(probeTimeout)
            evaluate(t)
        } else {
            lastScore = Core.taste.score(st, t)
            if (settling) settling = false

            // the song turned and this one isn't for you — go and find another
            if (shouldWanderOff(lastScore)) {
                lastWanderAt = System.currentTimeMillis()
                status = getString(R.string.status_moving_on, pct(lastScore))
                push()
                startScan(excludeId = st.id)
                return
            }
            status = if (t.fromAudio)
                getString(R.string.status_heard_it, pct(lastScore))
            else
                getString(R.string.status_from_text)
            push()
            updateNotification()
        }
    }

    /**
     * Leaving is only right once it has been taught enough to have an opinion,
     * when the miss is clear rather than a hair under the line, and not so
     * often that the dial never settles.
     */
    private fun shouldWanderOff(score: Double): Boolean {
        if (!autoHunt || scanning) return false
        if (!Core.taste.confidentEnoughToWander()) return false
        if (score >= Core.taste.threshold - 0.03) return false
        return System.currentTimeMillis() - lastWanderAt > WANDER_GAP_MS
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
            status = getString(R.string.status_static, current?.let { fmtFreq(it.freq) } ?: "?")
            push()
            scanIdx++
            probe()
        } else {
            status = getString(R.string.status_lost)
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
        private const val RECHECK_MS = 150_000L
        /** don't bounce between stations faster than this */
        private const val WANDER_GAP_MS = 60_000L

        fun fmtFreq(f: Double): String = String.format(Locale.US, "%.1f", f)
        fun pct(v: Double): String = "${(v * 100).toInt()}%"
    }
}
