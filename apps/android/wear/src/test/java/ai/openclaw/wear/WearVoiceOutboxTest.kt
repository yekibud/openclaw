package ai.openclaw.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WearVoiceOutboxTest {
  @get:Rule val folder = TemporaryFolder()

  private val file by lazy { folder.root.resolve("outbox.json") }

  private fun message(
    key: String,
    submittedAt: Long? = null,
  ) = WearQueuedMessage(key, "home", "agent:main:main", null, "add $key", queuedAtMillis = 0, submittedAtMillis = submittedAt)

  @Test
  fun messagesSurviveARestartInOrder() {
    WearVoiceOutbox(file).apply {
      add(message("milk"))
      add(message("eggs"))
    }
    val restarted = WearVoiceOutbox(file)
    assertEquals(listOf("milk", "eggs"), restarted.entries.value.map { it.key })
    restarted.remove("milk")
    assertEquals("eggs", WearVoiceOutbox(file).next("home", 1)?.key)
    assertNull(restarted.next("other", 1))
  }

  @Test
  fun anUnreadableFileDoesNotStopNewMessages() {
    file.writeText("[{")
    WearVoiceOutbox(file).add(message("milk"))
    assertEquals(1, WearVoiceOutbox(file).entries.value.size)
  }

  @Test
  fun oldOrPossiblyDeliveredMessagesWaitForTheUser() {
    val outbox = WearVoiceOutbox(file)
    outbox.add(message("maybe-sent", submittedAt = 0))
    outbox.add(message("never-sent"))
    assertEquals("maybe-sent", outbox.next("home", 4 * MINUTE)?.key)
    assertEquals("never-sent", outbox.next("home", 5 * MINUTE)?.key)
    assertEquals(1, outbox.holdOverdue(5 * MINUTE))
    assertEquals("announced once", 0, outbox.holdOverdue(6 * MINUTE))
    assertNull(outbox.next("home", 61 * MINUTE))
    assertEquals(1, outbox.holdOverdue(61 * MINUTE))
    assertTrue(outbox.entries.value.all { it.held })
  }

  private companion object {
    const val MINUTE = 60_000L
  }
}
