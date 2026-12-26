package ai.openclaw.wear

import android.Manifest
import android.app.ActivityManager
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.location.provider.ProviderProperties
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A track started through the node commands records in its own service with the screen off, and is collected in parts. */
@RunWith(AndroidJUnit4::class)
class WearTrackFlowTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val app = instrumentation.targetContext.applicationContext as WearApplication
  private val device = UiDevice.getInstance(instrumentation)
  private val locationManager = app.getSystemService(LocationManager::class.java)
  private val commands = WearTrackCommands(app.trackRecorder, app::isActivityVisible)

  @Before
  fun fakeGps() {
    listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.POST_NOTIFICATIONS)
      .forEach { instrumentation.uiAutomation.grantRuntimePermission(app.packageName, it) }
    device.executeShellCommand("appops set ${app.packageName} android:mock_location allow")
    locationManager.addTestProvider(LocationManager.GPS_PROVIDER, false, true, false, false, true, true, true, ProviderProperties.POWER_USAGE_HIGH, ProviderProperties.ACCURACY_FINE)
    locationManager.setTestProviderEnabled(LocationManager.GPS_PROVIDER, true)
  }

  @After
  fun realGps() {
    device.wakeUp()
    runBlocking { app.trackRecorder.stop() }
    app.trackRecorder.finished().forEach { app.trackRecorder.delete(it.id) }
    locationManager.removeTestProvider(LocationManager.GPS_PROVIDER)
    device.executeShellCommand("appops set ${app.packageName} android:mock_location default")
  }

  @Test
  fun trackRecordsWithTheScreenOffAndIsCollected() {
    assertFalse("a track cannot start without the app on screen", call(WearTrackCommands.START).first)
    val activity = instrumentation.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    val id = track(call(WearTrackCommands.START, """{"name":"test walk"}"""), "recording").getValue("id").jsonPrimitive.content
    assertTrue("recording service runs", serviceRuns())
    assertEquals("a repeated start keeps the track", id, track(call(WearTrackCommands.START), "recording").getValue("id").jsonPrimitive.content)

    device.sleep()
    repeat(3) { step ->
      SystemClock.sleep(6_000)
      fix(43.4641 + step * 0.001, -5.0555)
    }
    awaitTrue("points recorded with the screen off") {
      app.trackRecorder.state.value.recording
        ?.points == 3
    }

    val stopped = track(call(WearTrackCommands.STOP), "stopped")
    assertEquals("3", stopped.getValue("points").jsonPrimitive.content)
    val points =
      call(WearTrackCommands.READ, """{"id":"$id","offset":1,"limit":500}""")
        .second!!
        .getValue("points")
        .jsonArray
        .map { it.jsonPrimitive.content }
    assertEquals(listOf("43.4651000", "43.4661000"), points.map { it.split(',')[1] })
    assertTrue(call(WearTrackCommands.DELETE, """{"id":"$id"}""").first)
    awaitTrue("service ends once the track is collected") { !serviceRuns() }
    device.wakeUp()
    instrumentation.runOnMainSync { activity.finish() }
  }

  private fun fix(
    latitude: Double,
    longitude: Double,
  ) = locationManager.setTestProviderLocation(
    LocationManager.GPS_PROVIDER,
    Location(LocationManager.GPS_PROVIDER).apply {
      this.latitude = latitude
      this.longitude = longitude
      altitude = 62.0
      accuracy = 4f
      time = System.currentTimeMillis()
      elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    },
  )

  private fun call(
    command: String,
    params: String? = null,
  ): Pair<Boolean, JsonObject?> =
    runBlocking {
      val result = commands.handle(command, params)
      result.ok to result.payloadJson?.let { Json.parseToJsonElement(it).jsonObject }
    }

  private fun track(
    result: Pair<Boolean, JsonObject?>,
    key: String,
  ): JsonObject {
    assertTrue("$key answered: $result", result.first)
    return result.second!!.getValue(key).jsonObject
  }

  @Suppress("DEPRECATION") // still reports the caller's own services
  private fun serviceRuns(): Boolean =
    app
      .getSystemService(ActivityManager::class.java)
      .getRunningServices(50)
      .any { it.service.className == WearTrackService::class.java.name && it.foreground }

  private fun awaitTrue(
    label: String,
    predicate: () -> Boolean,
  ) {
    val deadline = SystemClock.elapsedRealtime() + 15_000
    while (!predicate() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(100)
    assertTrue(label, predicate())
  }
}
