package ai.openclaw.wear

import android.app.Application
import android.content.pm.ApplicationInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class WearApplication : Application() {
  internal val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  internal val proxyClient: WearProxyClient by lazy {
    WearProxyClient.create(context = this, captureRoute = { directRuntime.capturePhoneProxy() })
  }

  internal val directRuntime: WearDirectRuntime by lazy { WearDirectRuntime(this, processScope) }

  internal val trackRecorder: WearTrackRecorder by lazy { WearTrackRecorder(this, WearTrackStore(File(filesDir, "tracks"))) }

  internal val spokenLog: WearSpokenLog by lazy { WearSpokenLog(File(filesDir, WearSpokenLog.FILE_NAME)) }

  /** Debug builds only: one writer for the on-watch diagnostics file, shared by the connection, voice chat and speaker logs. */
  internal val diagFile: WearDiagFile? by lazy {
    if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) WearDiagFile(this) else null
  }

  internal val gatewayRepository: WearGatewayRepository by lazy {
    WearGatewayRepository(proxyClient)
  }

  private val visibleActivities = AtomicInteger()

  private val mainHandler = Handler(Looper.getMainLooper())
  private val hideRunnable = Runnable { hideIfUnused() }

  @Volatile private var deliveringOutbox = false

  private fun hideIfUnused() {
    if (visibleActivities.get() == 0 && !deliveringOutbox) directRuntime.setVisible(false)
  }

  /** Connects without the UI to send queued spoken messages; true when some still wait for a connection. */
  internal suspend fun deliverOutbox(): Boolean {
    deliveringOutbox = true
    try {
      directRuntime.setVisible(true)
      return directRuntime.awaitOutboxDelivery(OUTBOX_DELIVERY_MS)
    } finally {
      deliveringOutbox = false
      if (!mainHandler.hasCallbacks(hideRunnable)) hideIfUnused()
    }
  }

  internal fun onActivityStarted() {
    visibleActivities.incrementAndGet()
    mainHandler.removeCallbacks(hideRunnable)
    directRuntime.setVisible(true)
    processScope.launch { trackRecorder.recover() }
  }

  internal fun onActivityStopped() {
    val remaining = visibleActivities.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
    // System screens (RemoteInput keyboard, permission prompts) stop the activity for seconds; keep the
    // Gateway session alive across that hop so the send they return with is not parked as "not connected".
    // A screen that went dark is not such a hop: holding both sockets open for two minutes after each of ~90 daily
    // screen-offs kept the radio busy for hours (battery stats 2026-11-17), so retire sooner unless Talk is running.
    if (remaining == 0) {
      val screenOff = getSystemService(PowerManager::class.java)?.isInteractive == false
      val grace = if (screenOff && !directRuntime.state.value.talk.active) SCREEN_OFF_HIDE_GRACE_MS else HIDE_GRACE_MS
      mainHandler.postDelayed(hideRunnable, grace)
    }
  }

  internal fun isActivityVisible(): Boolean = visibleActivities.get() > 0

  private companion object {
    const val HIDE_GRACE_MS = 120_000L
    const val OUTBOX_DELIVERY_MS = 60_000L
    const val SCREEN_OFF_HIDE_GRACE_MS = 15_000L
  }
}
