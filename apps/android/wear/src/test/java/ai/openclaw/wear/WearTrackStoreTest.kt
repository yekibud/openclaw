package ai.openclaw.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WearTrackStoreTest {
  @get:Rule val folder = TemporaryFolder()

  private fun store() = WearTrackStore(folder.root)

  private fun point(time: Long) = WearTrackPoint(time, 43.4641237, -5.0555174, 62.04, 3.8f)

  @Test
  fun finishedTrackIsReadInPartsAndStaysUntilDeleted() {
    val store = store()
    store.start("cliff walk", "Europe/Madrid", 1_000)
    store.append(listOf(point(2_000), point(3_000)))
    store.append(listOf(point(4_000).copy(altitude = null)))
    assertNull("a recording track cannot be collected", store.read("1000", 0, 10))
    store.finish()

    assertNull(store.active())
    assertEquals(listOf(WearTrack("1000", "cliff walk", "Europe/Madrid", 3, 4_000)), store.finished())
    assertEquals(listOf("2000,43.4641237,-5.0555174,62.0,3.8", "3000,43.4641237,-5.0555174,62.0,3.8"), store.read("1000", 0, 2))
    assertEquals(listOf("4000,43.4641237,-5.0555174,,3.8"), store.read("1000", 2, 2))
    assertTrue(store.delete("1000"))
    assertEquals(0, store.finishedCount())
  }

  @Test
  fun trackCutOffByACrashGoesOnWithoutTheBrokenLine() {
    store().apply {
      start("", "UTC", 1_000)
      append(listOf(point(2_000)))
    }
    File(folder.root, "1000.open").appendText("3000,43.46")

    val restarted = store()
    assertEquals(1, restarted.resume()?.points)
    restarted.append(listOf(point(4_000)))
    restarted.finish()
    assertEquals(listOf("2000", "4000"), restarted.read("1000", 0, 10)?.map { it.substringBefore(',') })
  }

  @Test
  fun idsFromTheNetworkCannotNameOtherFiles() {
    val store = store()
    val outside = folder.newFile("secret.track")
    assertNull(store.read("../secret", 0, 10))
    assertFalse(store.delete("secret"))
    assertTrue(outside.exists())
  }
}
