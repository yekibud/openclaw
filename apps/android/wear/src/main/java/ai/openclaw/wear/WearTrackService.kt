package ai.openclaw.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps GPS allowed while a track records with the screen off. Started from the visible app, it needs no background
 * location permission. No network is held while recording; once stopped, it connects the app for a few minutes so the
 * track can be collected. A track that is not collected then stays on the watch until the app is next open.
 */
class WearTrackService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val app get() = application as WearApplication
  private var following = false
  private var holdingVisible = false
  private var wakeLock: PowerManager.WakeLock? = null

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    if (intent?.action == ACTION_STOP) {
      follow()
      app.trackRecorder.let { recorder -> scope.launch { recorder.stop() } }
      return START_STICKY
    }
    val failure =
      runCatching {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(recording = true), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
      }.exceptionOrNull()
    app.trackRecorder.onServiceStarted(failure)
    follow()
    return START_STICKY
  }

  private fun follow() {
    if (following) return
    following = true
    scope.launch {
      app.trackRecorder.state.first { it.recording == null }
      if (app.trackRecorder.state.value.waiting > 0) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(recording = false))
        holdConnection()
        withTimeoutOrNull(COLLECT_MS) { app.trackRecorder.state.first { it.recording != null || it.waiting == 0 } }
        releaseConnection()
      }
      following = false
      // A new track may have started while the last one was being collected.
      if (app.trackRecorder.state.value.recording == null) stopSelf() else follow()
    }
  }

  private fun holdConnection() {
    if (holdingVisible) return
    holdingVisible = true
    wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "openclaw:track").apply { acquire(COLLECT_MS) }
    app.onActivityStarted()
  }

  private fun releaseConnection() {
    if (!holdingVisible) return
    holdingVisible = false
    wakeLock?.let { if (it.isHeld) it.release() }
    wakeLock = null
    app.onActivityStopped()
  }

  override fun onDestroy() {
    releaseConnection()
    scope.cancel()
    super.onDestroy()
  }

  private fun notification(recording: Boolean): Notification {
    val manager = getSystemService(NotificationManager::class.java)
    if (manager.getNotificationChannel(CHANNEL_ID) == null) {
      manager.createNotificationChannel(NotificationChannel(CHANNEL_ID, getString(R.string.watch_track_channel), NotificationManager.IMPORTANCE_LOW))
    }
    val immutable = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), immutable)
    val builder =
      NotificationCompat
        .Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(if (recording) R.string.watch_track_recording else R.string.watch_track_saving))
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(open)
    if (recording) {
      val stop = PendingIntent.getService(this, 1, Intent(this, WearTrackService::class.java).setAction(ACTION_STOP), immutable)
      builder.addAction(R.drawable.ic_notification, getString(R.string.watch_track_stop), stop)
    }
    return builder.build()
  }

  companion object {
    private const val CHANNEL_ID = "openclaw_track"
    private const val NOTIFICATION_ID = 7302
    private const val ACTION_STOP = "ai.openclaw.wear.STOP_TRACK"
    private const val COLLECT_MS = 3 * 60_000L

    /** Must be called while the app is in the foreground; throws when the system refuses the service. */
    internal fun start(context: Context) {
      ContextCompat.startForegroundService(context, Intent(context, WearTrackService::class.java))
    }

    internal fun stop(context: Context) {
      context.stopService(Intent(context, WearTrackService::class.java))
    }
  }
}
