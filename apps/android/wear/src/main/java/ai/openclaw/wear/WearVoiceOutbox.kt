package ai.openclaw.wear

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
internal data class WearQueuedMessage(
  val key: String,
  val gatewayId: String,
  /** Null when spoken before the first connection told the watch its session; the main session is used then. */
  val sessionKey: String?,
  val agentId: String?,
  val message: String,
  val queuedAtMillis: Long,
  /** First time it may have reached the Gateway without an acknowledgement. */
  val submittedAtMillis: Long? = null,
  /** Sent only when the user says so: too old, rejected, or possibly delivered already. */
  val held: Boolean = false,
) {
  fun mustHold(nowMillis: Long): Boolean = held || nowMillis - queuedAtMillis > MAX_UNATTENDED_AGE_MS || (submittedAtMillis != null && nowMillis - submittedAtMillis > SAFE_RESEND_MS)
}

private const val MAX_UNATTENDED_AGE_MS = 60 * 60_000L

// The Gateway forgets an idempotency key after 5 minutes (DEDUPE_TTL_MS); a later resend could run twice.
private const val SAFE_RESEND_MS = 4 * 60_000L

/** Spoken messages the Gateway has not acknowledged yet, oldest first, in a file so that a restart does not lose them. */
internal class WearVoiceOutbox(
  private val file: File,
) {
  private val mutableEntries = MutableStateFlow(load())
  val entries = mutableEntries.asStateFlow()

  operator fun contains(key: String): Boolean = entries.value.any { it.key == key }

  fun next(
    gatewayId: String,
    nowMillis: Long,
  ): WearQueuedMessage? = entries.value.firstOrNull { it.gatewayId == gatewayId && !it.mustHold(nowMillis) }

  fun add(entry: WearQueuedMessage) = update { it + entry }

  fun addFirst(entry: WearQueuedMessage) = update { listOf(entry) + it }

  fun remove(key: String) = update { entries -> entries.filterNot { it.key == key } }

  fun removeGateway(gatewayId: String) = update { entries -> entries.filterNot { it.gatewayId == gatewayId } }

  fun edit(
    key: String,
    change: (WearQueuedMessage) -> WearQueuedMessage,
  ) = update { entries -> entries.map { if (it.key == key) change(it) else it } }

  /** Marks everything that now needs the user; returns how many were newly marked. */
  @Synchronized
  fun holdOverdue(nowMillis: Long): Int {
    val overdue = entries.value.count { !it.held && it.mustHold(nowMillis) }
    if (overdue > 0) update { entries -> entries.map { it.copy(held = it.mustHold(nowMillis)) } }
    return overdue
  }

  @Synchronized
  private fun update(change: (List<WearQueuedMessage>) -> List<WearQueuedMessage>) {
    val next = change(mutableEntries.value)
    if (next == mutableEntries.value) return
    mutableEntries.value = next
    try {
      file.parentFile?.mkdirs()
      val partial = File(file.path + ".tmp")
      partial.writeText(Json.encodeToString(SERIALIZER, next))
      check(partial.renameTo(file)) { "rename failed" }
    } catch (error: Exception) {
      Log.w(TAG, "could not save unsent messages: ${error.message}") // still sent from memory
    }
  }

  private fun load(): List<WearQueuedMessage> {
    if (!file.exists()) return emptyList()
    return runCatching { Json.decodeFromString(SERIALIZER, file.readText()) }
      .onFailure { Log.w(TAG, "could not read unsent messages: ${it.message}") }
      .getOrDefault(emptyList())
  }

  companion object {
    private const val TAG = "WearVoiceOutbox"
    private val SERIALIZER = ListSerializer(WearQueuedMessage.serializer())
    const val FILE_NAME = "voice-outbox.json"
  }
}
