package dev.pulsevpn.android

import android.app.Application
import dev.pulsevpn.android.data.PulseDb
import dev.pulsevpn.android.data.SubscriptionFetcher
import dev.pulsevpn.android.engine.VpnEngineController
import dev.pulsevpn.android.util.DeviceIdentity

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
        fetcher.proxyProvider = {
            controller.currentLocalProxy()
        }
        fetcher.deviceHeadersProvider = {
            DeviceIdentity.resolveDeviceHeaders(this, db, db.loadSettings(), BuildConfig.VERSION_NAME)
        }
        controller.warmUpOnStart()
    }
}
