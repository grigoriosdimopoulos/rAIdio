package gr.raidio

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.TextView

class MainActivity : Activity() {

    private var svc: RadioService? = null

    private lateinit var dial: DialView
    private lateinit var freqText: TextView
    private lateinit var stationText: TextView
    private lateinit var tagsText: TextView
    private lateinit var trackTitle: TextView
    private lateinit var trackArtist: TextView
    private lateinit var trackSource: TextView
    private lateinit var identifyBtn: TextView
    private lateinit var statusText: TextView
    private lateinit var matchText: TextView
    private lateinit var scanBtn: Button
    private lateinit var bandBtn: TextView

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            svc = (binder as RadioService.LocalBinder).service
            svc?.listener = { runOnUiThread { refresh() } }
            dial.stations = svc?.stations ?: emptyList()
            refresh()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            svc = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Core.init(this)
        setContentView(R.layout.activity_main)

        dial = findViewById(R.id.dial)
        freqText = findViewById(R.id.freq)
        stationText = findViewById(R.id.station)
        tagsText = findViewById(R.id.tags)
        trackTitle = findViewById(R.id.track_title)
        trackArtist = findViewById(R.id.track_artist)
        trackSource = findViewById(R.id.track_source)
        identifyBtn = findViewById(R.id.btn_identify)
        identifyBtn.setOnClickListener { svc?.recognizeNow(true) }
        statusText = findViewById(R.id.status)
        matchText = findViewById(R.id.match)
        scanBtn = findViewById(R.id.btn_scan)
        bandBtn = findViewById(R.id.btn_band)
        bandBtn.setOnClickListener { svc?.toggleBand() }

        trackTitle.isSelected = true // start the marquee

        scanBtn.setOnClickListener {
            val s = svc ?: return@setOnClickListener
            if (s.scanning) s.stopScanAndStay() else s.startScan()
        }
        findViewById<Button>(R.id.btn_prev).setOnClickListener { svc?.step(-1) }
        findViewById<Button>(R.id.btn_next).setOnClickListener { svc?.step(1) }
        findViewById<Button>(R.id.btn_like).setOnClickListener { svc?.like() }
        findViewById<Button>(R.id.btn_dislike).setOnClickListener { svc?.dislike() }
        findViewById<Button>(R.id.btn_stop).setOnClickListener { svc?.stopPlayback() }
        findViewById<TextView>(R.id.btn_settings).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        dial.onTuned = { freq -> svc?.tuneNearest(freq) }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }

    override fun onStart() {
        super.onStart()
        val i = Intent(this, RadioService::class.java)
        startService(i)
        bindService(i, conn, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        svc?.listener = null
        try { unbindService(conn) } catch (_: Exception) { }
        svc = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val s = svc ?: return
        dial.stations = s.stations
        val st = s.current
        freqText.text = if (st != null) RadioService.fmtFreq(st.freq) else "——.—"
        stationText.text = st?.name ?: getString(R.string.no_station)
        tagsText.text = st?.tags?.joinToString("  ·  ") ?: ""
        val t = s.track
        trackTitle.text = t?.title ?: if (s.playing) getString(R.string.listening) else "—"
        trackArtist.text = t?.artist ?: ""
        trackSource.text = when {
            t == null -> ""
            t.fromAudio -> getString(R.string.source_audio) +
                if (t.genres.isNotEmpty()) "  ·  " + t.genres.joinToString(" · ") else ""
            else -> getString(R.string.source_text)
        }
        identifyBtn.text = if (s.recognizing) getString(R.string.identifying) else getString(R.string.identify)
        identifyBtn.isEnabled = s.playing && !s.recognizing
        identifyBtn.alpha = if (identifyBtn.isEnabled) 1f else 0.4f
        statusText.text = s.status
        matchText.text = if (s.lastScore >= 0)
            getString(R.string.match_fmt, RadioService.pct(s.lastScore))
        else getString(R.string.match_none)
        scanBtn.text = if (s.scanning) getString(R.string.scanning) else getString(R.string.scan)
        bandBtn.text = if (s.band == RadioService.Band.LOCAL)
            getString(R.string.band_local, LocalStations.effectiveRegion(this))
        else getString(R.string.band_world)
        if (st != null) dial.setFrequency(st.freq, animate = true)
    }
}
