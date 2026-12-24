package dev.namnv.rexc

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.HiltAndroidApp
import dev.namnv.rexc.alerts.Notifications
import dev.namnv.rexc.data.EngineRepository
import dev.namnv.rexc.data.Tailnet
import javax.inject.Inject
import timber.log.Timber

@HiltAndroidApp
class RexcApplication : Application() {
  @Inject lateinit var engine: EngineRepository

  @Inject lateinit var tailnet: Tailnet

  override fun onCreate() {
    super.onCreate()
    if (BuildConfig.DEBUG) Timber.plant(Timber.DebugTree())
    Notifications.ensureChannels(this)
    // The app's own Tailscale node comes back up with the app when it was on last run.
    tailnet.startIfEnabled()
    ProcessLifecycleOwner.get().lifecycle.addObserver(
      object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) {
          engine.setBackground(false)
          engine.updateBatteryHint()
          Notifications.clearAlerts(this@RexcApplication)
        }

        override fun onStop(owner: LifecycleOwner) {
          // Away: the watched hosts stay connected for as long as the process lives; no ongoing
          // "Watching for alerts" notice is shown for it.
          engine.setBackground(true)
        }
      },
    )
  }
}
