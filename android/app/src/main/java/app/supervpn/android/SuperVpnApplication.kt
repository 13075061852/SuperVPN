package app.supervpn.android

import android.app.Application
import app.supervpn.android.data.CrashGuard
import app.supervpn.android.data.Runtime
import app.supervpn.android.data.Store

class SuperVpnApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashGuard.install(this)
        Runtime.attach(lazy { Store(this) })
    }
}
