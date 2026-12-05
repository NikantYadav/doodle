package dev.frizz.tablet

import android.app.Application
import dev.frizz.tablet.data.SettingsStore

class FrizzApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SettingsStore.get(this)
    }
}
