package ai.openclaw.wear

import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.node.parseJsonParamsObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The `location.track.*` node commands. The Gateway must allow them in `gateway.nodes.commands.allow`. */
internal class WearTrackCommands(
  private val recorder: WearTrackRecorder,
  private val isForeground: () -> Boolean,
) {
  suspend fun handle(
    command: String,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params = parseJsonParamsObject(paramsJson)
    return try {
      when (command) {
        START -> {
          if (!isForeground()) throw WearTrackException("LOCATION_BACKGROUND_UNAVAILABLE", "open the app on the watch to start a track")
          val track = recorder.start(params.text("name").take(MAX_NAME_CHARS))
          ok { putTrack("recording", track) }
        }

        STOP -> {
          val track = recorder.stop()
          ok { if (track != null) putTrack("stopped", track) }
        }

        STATUS -> {
          val state = recorder.status()
          ok {
            state.recording?.let { putTrack("recording", it) }
            putJsonArray("finished") { recorder.finished().forEach { add(trackJson(it)) } }
          }
        }

        READ -> {
          val offset = params.text("offset").toIntOrNull()?.coerceAtLeast(0) ?: 0
          val limit = params.text("limit").toIntOrNull()?.coerceIn(1, MAX_POINTS) ?: MAX_POINTS
          val points = recorder.read(params.text("id"), offset, limit) ?: return unknownTrack()
          ok { putJsonArray("points") { points.forEach { add(JsonPrimitive(it)) } } }
        }

        DELETE -> {
          if (recorder.delete(params.text("id"))) ok { put("deleted", true) } else unknownTrack()
        }

        else -> {
          GatewaySession.InvokeResult.error("INVALID_REQUEST", "unsupported watch command: $command")
        }
      }
    } catch (error: WearTrackException) {
      GatewaySession.InvokeResult.error(error.code, error.message.orEmpty())
    }
  }

  private fun unknownTrack() = GatewaySession.InvokeResult.error("INVALID_REQUEST", "no finished track with that id")

  private fun ok(build: JsonObjectBuilder.() -> Unit) = GatewaySession.InvokeResult.ok(buildJsonObject(build).toString())

  private fun JsonObject?.text(key: String): String = (this?.get(key) as? JsonPrimitive)?.content.orEmpty().trim()

  private fun JsonObjectBuilder.putTrack(
    key: String,
    track: WearTrack,
  ) = putJsonObject(key) { putFields(track) }

  private fun trackJson(track: WearTrack) = buildJsonObject { putFields(track) }

  private fun JsonObjectBuilder.putFields(track: WearTrack) {
    put("id", track.id)
    put("name", track.name)
    put("zone", track.zone)
    put("startedAtMs", track.startedAtMillis)
    put("points", track.points)
    track.lastPointAtMillis?.let { put("lastPointAtMs", it) }
  }

  internal companion object {
    const val START = "location.track.start"
    const val STOP = "location.track.stop"
    const val STATUS = "location.track.status"
    const val READ = "location.track.read"
    const val DELETE = "location.track.delete"
    val ALL = listOf(START, STOP, STATUS, READ, DELETE)
    const val MAX_POINTS = 500
    private const val MAX_NAME_CHARS = 60
  }
}
