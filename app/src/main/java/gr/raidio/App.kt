package gr.raidio

import android.app.Application
import android.content.Context

object Core {
    lateinit var taste: TasteEngine
    lateinit var history: HistoryStore
    @Volatile private var ready = false

    fun init(ctx: Context) {
        if (ready) return
        synchronized(this) {
            if (ready) return
            taste = TasteEngine(ctx.applicationContext)
            history = HistoryStore(ctx.applicationContext)
            ready = true
        }
    }
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Core.init(this)
    }
}
