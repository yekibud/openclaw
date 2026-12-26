package ai.openclaw.wear

import ai.openclaw.app.hasPermission
import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import java.util.concurrent.Executors

internal data class WearTrackState(
  val recording: WearTrack? = null,
  /** Finished tracks the Gateway side has not collected yet. */
  val waiting: Int = 0,
)

internal class WearTrackException(
  val code: String,
  message: String,
) : Exception(message)

/**
 * Records a GPS track on the watch itself, with no network: the Gateway only starts it, stops it and collects the file.
 * [WearTrackService] keeps the process allowed to use GPS while the screen is off. After the first fix they are asked for
 * in batches, so the CPU can sleep between them. Batching is not trusted: the API 36 emulator accepts it and then delivers
 * nothing, so when batches stay away the recorder returns to single fixes.
 */
internal class WearTrackRecorder(
  private val context: Context,
  private val store: WearTrackStore,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  private val commands = Mutex()
  private val writer = Executors.newSingleThreadExecutor { Thread(it, "wear-track").apply { isDaemon = true } }
  private val locationManager = context.getSystemService(LocationManager::class.java)
  private val mutableState = MutableStateFlow(WearTrackState(store.active(), store.finishedCount()))
  val state = mutableState.asStateFlow()

  @Volatile private var serviceReady: CompletableDeferred<Throwable?>? = null

  @Volatile private var flushed: CompletableDeferred<Unit>? = null

  @Volatile private var listening = false
  private var batched = false
  private var batchArrived = false
  private var batchingWorks = true
  private val alarms = context.getSystemService(AlarmManager::class.java)
  private val batchesStayedAway = AlarmManager.OnAlarmListener(::leaveBatching)

  private val listener =
    object : LocationListener {
      override fun onLocationChanged(location: Location) = onLocationChanged(listOf(location))

      override fun onLocationChanged(locations: List<Location>) {
        runCatching { store.append(locations.filter(Location::hasAccuracy).map(Location::toTrackPoint)) }
          .onFailure { Log.w(TAG, "could not save ${locations.size} points", it) }
        refresh()
        onDelivered()
      }

      override fun onFlushComplete(requestCode: Int) {
        flushed?.complete(Unit)
      }

      override fun onProviderEnabled(provider: String) = Unit

      override fun onProviderDisabled(provider: String) = Unit
    }

  /** Starts a track, or returns the one already recording: a repeated request must not split it. */
  suspend fun start(name: String): WearTrack =
    commands.withLock {
      store.active()?.let { if (listening) return@withLock it }
      requireGps()
      finishAbandoned()
      val track = store.active() ?: store.start(name, ZoneId.systemDefault().id, clock())
      val ready = CompletableDeferred<Throwable?>().also { serviceReady = it }
      val failure =
        runCatching { WearTrackService.start(context) }.exceptionOrNull()
          ?: withTimeoutOrNull(SERVICE_START_MS) { ready.await() }
          ?: if (listening) null else IllegalStateException("the recording service did not start")
      serviceReady = null
      if (failure != null) {
        Log.w(TAG, "track did not start", failure)
        WearTrackService.stop(context)
        store.finish()
        if (track.points == 0) store.delete(track.id)
        refresh()
        throw WearTrackException("LOCATION_BACKGROUND_UNAVAILABLE", "open the app on the watch to start a track")
      }
      refresh()
      track
    }

  suspend fun stop(): WearTrack? =
    commands.withLock {
      val track = store.active() ?: return@withLock null
      if (listening) {
        // A batch still held by the GPS chip is the end of the walk.
        val done = CompletableDeferred<Unit>().also { flushed = it }
        runCatching { locationManager.requestFlush(LocationManager.GPS_PROVIDER, listener, 0) }.onSuccess {
          withTimeoutOrNull(FLUSH_MS) { done.await() }
        }
        flushed = null
      }
      stopListening()
      store.finish()
      refresh()
      store.finished().firstOrNull { it.id == track.id }
    }

  /** Called by the service once it may use location; [failure] when the system refused it. */
  fun onServiceStarted(failure: Throwable?) {
    val result = failure ?: runCatching(::listen).exceptionOrNull()
    val starting = serviceReady
    starting?.complete(result)
    if (result != null && starting == null) {
      // A restart after the system killed the app: keep what was recorded instead of pretending to go on.
      Log.w(TAG, "track could not resume", result)
      store.finish()
    }
    refresh()
  }

  /**
   * The app is on screen: go on with a track that lost its service (a crash or reboot), and close one that ran out or
   * cannot go on, so "recording" is never shown for a track that is not.
   */
  suspend fun recover() {
    val track = store.active() ?: return
    if (clock() - track.startedAtMillis > MAX_TRACK_MS) {
      stop()
    } else if (!listening) {
      commands.withLock { finishAbandoned() }
      if (store.active() == null) return
      runCatching { start("") }.onFailure {
        Log.w(TAG, "track could not resume", it)
        stop()
      }
    }
  }

  suspend fun status(): WearTrackState {
    recover()
    return state.value
  }

  fun finished(): List<WearTrack> = store.finished()

  fun read(
    id: String,
    offset: Int,
    limit: Int,
  ): List<String>? = store.read(id, offset, limit)

  fun delete(id: String): Boolean = store.delete(id).also { refresh() }

  private fun requireGps() {
    if (!context.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)) {
      throw WearTrackException("LOCATION_PERMISSION_REQUIRED", "a track needs the precise Location permission")
    }
    if (!locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
      throw WearTrackException("LOCATION_UNAVAILABLE", "GPS is turned off")
    }
  }

  private fun finishAbandoned() {
    val track = store.active() ?: return
    if (!listening && clock() - (track.lastPointAtMillis ?: track.startedAtMillis) > RESUME_WITHIN_MS) {
      store.finish()
      refresh()
    }
  }

  @Synchronized
  private fun listen() {
    if (listening) return
    checkNotNull(store.resume()) { "no track to record" }
    batchArrived = false
    batchingWorks = true
    request(inBatches = false)
    listening = true
  }

  @SuppressLint("MissingPermission") // requireGps() checked it; a revoked permission throws and is reported by the caller
  private fun request(inBatches: Boolean) {
    val track = checkNotNull(store.active()) { "no track to record" }
    val remaining = track.startedAtMillis + MAX_TRACK_MS - clock()
    check(remaining > 0) { "the track reached its maximum length" }
    val request =
      LocationRequest
        .Builder(POINT_INTERVAL_MS)
        .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
        .setMinUpdateDistanceMeters(MIN_DISTANCE_METERS)
        .setMaxUpdateDelayMillis(if (inBatches) BATCH_MS else 0)
        // The system stops GPS then even if nobody asks again, so a forgotten track cannot drain the battery for days.
        .setDurationMillis(remaining)
        .build()
    locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, request, writer, listener)
    batched = inBatches
  }

  @Synchronized
  private fun onDelivered() {
    if (!listening) return
    if (batched) {
      batchArrived = true
    } else if (batchingWorks) {
      runCatching { request(inBatches = true) }.onFailure { Log.w(TAG, "batching refused", it) }
    }
    if (batched) {
      alarms.setWindow(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + BATCH_OVERDUE_MS, BATCH_MS, TAG, batchesStayedAway, null)
    }
  }

  /** Also happens while the wearer rests or has no signal; the next fix then returns to batches if they ever worked. */
  @Synchronized
  private fun leaveBatching() {
    if (!listening || !batched) return
    batchingWorks = batchArrived
    Log.i(TAG, "no batch for a while (batches seen: $batchArrived); asking for single fixes")
    runCatching { request(inBatches = false) }.onFailure { Log.w(TAG, "GPS request refused", it) }
  }

  @Synchronized
  private fun stopListening() {
    alarms.cancel(batchesStayedAway)
    locationManager.removeUpdates(listener)
    listening = false
    batched = false
  }

  @Synchronized
  private fun refresh() {
    mutableState.value = WearTrackState(store.active(), store.finishedCount())
  }

  internal companion object {
    const val MAX_TRACK_MS = 12 * 60 * 60_000L
    const val RESUME_WITHIN_MS = 30 * 60_000L
    private const val TAG = "WearTrack"
    private const val POINT_INTERVAL_MS = 5_000L
    private const val BATCH_MS = 60_000L
    private const val BATCH_OVERDUE_MS = 150_000L
    private const val MIN_DISTANCE_METERS = 3f
    private const val SERVICE_START_MS = 5_000L
    private const val FLUSH_MS = 3_000L
  }
}

private fun Location.toTrackPoint() = WearTrackPoint(time, latitude, longitude, if (hasAltitude()) altitude else null, accuracy)
