package dev.pulsevpn.android

import android.app.Application
import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.data.SubscriptionFetcher
import dev.pulsevpn.android.engine.VpnEngineController

class PulseApp : Application() {
    lateinit var db: PulseDb
        private set
    lateinit var fetcher: SubscriptionFetcher
        private set
    lateinit var controller: VpnEngineController
        private set

    override fun onCreate() {
        super.onCreate()
        db = PulseDb(this)
        fetcher = SubscriptionFetcher(db)
        controller = VpnEngineController(this, db, fetcher)
        fetcher.proxyPortProvider = {
            if (controller.isConnected()) db.loadSettings().mixedPort else null
        }
        controller.warmUpOnStart()
    }
}
