package gr.raidio

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : Activity() {

    private var filter = 0 // 0 all, 1 liked, -1 disliked
    private lateinit var adapter: HistoryAdapter
    private lateinit var tabAll: TextView
    private lateinit var tabLiked: TextView
    private lateinit var tabDisliked: TextView
    private lateinit var regionBtn: Button
    private lateinit var audioIdBtn: Button
    private lateinit var tokenBtn: Button

    private var svc: RadioService? = null
    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            svc = (binder as RadioService.LocalBinder).service
        }
        override fun onServiceDisconnected(name: ComponentName?) { svc = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Core.init(this)
        setContentView(R.layout.activity_settings)

        findViewById<TextView>(R.id.btn_back).setOnClickListener { finish() }

        // pickiness
        val thLabel = findViewById<TextView>(R.id.threshold_label)
        val thBar = findViewById<SeekBar>(R.id.threshold_bar)
        thBar.max = 60 // 30..90 %
        thBar.progress = ((Core.taste.threshold * 100).toInt() - 30).coerceIn(0, 60)
        fun thText() {
            thLabel.text = getString(R.string.pickiness_fmt, (Core.taste.threshold * 100).toInt())
        }
        thText()
        thBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                Core.taste.threshold = (p + 30) / 100.0
                thText()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // patience
        val prLabel = findViewById<TextView>(R.id.probe_label)
        val prBar = findViewById<SeekBar>(R.id.probe_bar)
        prBar.max = 12 // 3..15 s
        prBar.progress = (Core.taste.probeSeconds - 3).coerceIn(0, 12)
        fun prText() {
            prLabel.text = getString(R.string.patience_fmt, Core.taste.probeSeconds)
        }
        prText()
        prBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                Core.taste.probeSeconds = p + 3
                prText()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // recognising songs by ear
        audioIdBtn = findViewById(R.id.btn_audio_id)
        tokenBtn = findViewById(R.id.btn_token)
        updateEarLabels()
        audioIdBtn.setOnClickListener {
            Recognizer.setEnabled(this, !Recognizer.isEnabled(this))
            updateEarLabels()
        }
        tokenBtn.setOnClickListener {
            val edit = EditText(this)
            edit.inputType = InputType.TYPE_CLASS_TEXT
            edit.hint = getString(R.string.token_hint)
            edit.setText(
                getSharedPreferences("raidio", MODE_PRIVATE).getString("audd_token", "")
            )
            val wrap = FrameLayout(this)
            val pad = (16 * resources.displayMetrics.density).toInt()
            wrap.setPadding(pad, 0, pad, 0)
            wrap.addView(edit)
            AlertDialog.Builder(this)
                .setTitle(R.string.token_title)
                .setView(wrap)
                .setPositiveButton(R.string.region_save) { _, _ ->
                    Recognizer.setToken(this, edit.text.toString())
                    updateEarLabels()
                }
                .setNegativeButton(R.string.region_cancel, null)
                .show()
        }

        // local band region
        regionBtn = findViewById(R.id.btn_region)
        updateRegionLabel()
        regionBtn.setOnClickListener {
            val edit = EditText(this)
            edit.inputType = InputType.TYPE_CLASS_TEXT
            edit.hint = getString(R.string.region_hint)
            edit.setText(if (LocalStations.isOverridden(this)) LocalStations.effectiveRegion(this) else "")
            val wrap = FrameLayout(this)
            val pad = (16 * resources.displayMetrics.density).toInt()
            wrap.setPadding(pad, 0, pad, 0)
            wrap.addView(edit)
            AlertDialog.Builder(this)
                .setTitle(R.string.region_title)
                .setView(wrap)
                .setPositiveButton(R.string.region_save) { _, _ ->
                    var r = edit.text.toString().trim()
                    if (r.length == 2) r = r.uppercase()
                    LocalStations.setOverride(this, r)
                    updateRegionLabel()
                    svc?.refreshLocal()
                }
                .setNegativeButton(R.string.region_cancel, null)
                .show()
        }
        findViewById<Button>(R.id.btn_refresh_local).setOnClickListener {
            svc?.refreshLocal()
        }

        findViewById<Button>(R.id.btn_forget).setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage(R.string.forget_confirm)
                .setPositiveButton(R.string.forget_yes) { _, _ ->
                    Core.taste.reset()
                }
                .setNegativeButton(R.string.forget_no, null)
                .show()
        }

        tabAll = findViewById(R.id.tab_all)
        tabLiked = findViewById(R.id.tab_liked)
        tabDisliked = findViewById(R.id.tab_disliked)
        tabAll.setOnClickListener { setFilter(0) }
        tabLiked.setOnClickListener { setFilter(1) }
        tabDisliked.setOnClickListener { setFilter(-1) }

        adapter = HistoryAdapter()
        val list = findViewById<ListView>(R.id.history)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val e = adapter.rows[pos]
            AlertDialog.Builder(this)
                .setTitle(e.title)
                .setItems(
                    arrayOf(
                        getString(R.string.mark_like),
                        getString(R.string.mark_dislike),
                        getString(R.string.mark_clear)
                    )
                ) { _, which ->
                    val st = StationRepo.byId(this, e.stationId)
                    val feats = Core.taste.featuresOf(
                        e.stationId, st?.tags ?: emptyList(), e.artist, e.title, e.genres
                    )
                    when (which) {
                        0 -> { Core.history.setVerdictAt(e.ts, 1); Core.taste.learn(feats, true) }
                        1 -> { Core.history.setVerdictAt(e.ts, -1); Core.taste.learn(feats, false) }
                        2 -> Core.history.setVerdictAt(e.ts, 0)
                    }
                    reload()
                }
                .show()
        }
        setFilter(0)
    }

    override fun onStart() {
        super.onStart()
        val i = Intent(this, RadioService::class.java)
        bindService(i, conn, BIND_AUTO_CREATE)
    }

    override fun onStop() {
        try { unbindService(conn) } catch (_: Exception) { }
        svc = null
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun updateEarLabels() {
        val on = Recognizer.isEnabled(this)
        audioIdBtn.text = getString(if (on) R.string.audio_id_on else R.string.audio_id_off)
        tokenBtn.text = getString(
            if (Recognizer.hasOwnToken(this)) R.string.token_mine else R.string.token_demo
        )
        tokenBtn.isEnabled = on
        tokenBtn.alpha = if (on) 1f else 0.4f
    }

    private fun updateRegionLabel() {
        val region = LocalStations.effectiveRegion(this)
        regionBtn.text = getString(
            if (LocalStations.isOverridden(this)) R.string.region_manual else R.string.region_auto,
            region
        )
    }

    private fun setFilter(f: Int) {
        filter = f
        fun style(v: TextView, on: Boolean) {
            v.setBackgroundResource(if (on) R.drawable.tab_on else R.drawable.tab_off)
            v.setTextColor(resources.getColor(if (on) R.color.paper else R.color.ink))
        }
        style(tabAll, f == 0)
        style(tabLiked, f == 1)
        style(tabDisliked, f == -1)
        reload()
    }

    private fun reload() {
        adapter.rows = Core.history.all().filter { filter == 0 || it.verdict == filter }
        adapter.notifyDataSetChanged()
        findViewById<TextView>(R.id.history_empty).visibility =
            if (adapter.rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private inner class HistoryAdapter : BaseAdapter() {
        var rows: List<HistoryStore.Entry> = emptyList()
        private val df = SimpleDateFormat("HH:mm · d MMM", Locale.getDefault())

        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = rows[position].ts

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.row_history, parent, false)
            val e = rows[position]
            v.findViewById<TextView>(R.id.row_title).text =
                if (e.artist != null) "${e.artist} — ${e.title}" else e.title
            val ear = if (e.fromAudio) "♪ " else ""
            val genres = if (e.genres.isNotEmpty()) "   " + e.genres.joinToString(" · ") else ""
            v.findViewById<TextView>(R.id.row_sub).text =
                "$ear${RadioService.fmtFreq(e.freq)}  ${e.stationName}   ${df.format(Date(e.ts))}$genres"
            val mark = v.findViewById<TextView>(R.id.row_mark)
            when (e.verdict) {
                1 -> { mark.text = "♥"; mark.setTextColor(resources.getColor(R.color.accent)) }
                -1 -> { mark.text = "✕"; mark.setTextColor(resources.getColor(R.color.ink_soft)) }
                else -> { mark.text = "·"; mark.setTextColor(resources.getColor(R.color.ink_soft)) }
            }
            return v
        }
    }
}
