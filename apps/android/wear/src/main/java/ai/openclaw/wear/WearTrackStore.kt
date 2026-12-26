package ai.openclaw.wear

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Locale

/** One recorded position; [altitude] is meters above the WGS84 ellipsoid or sea level, as the watch reports it. */
internal data class WearTrackPoint(
  val timeMillis: Long,
  val latitude: Double,
  val longitude: Double,
  val altitude: Double?,
  val accuracyMeters: Float,
) {
  /** `timeMillis,latitude,longitude,altitude,accuracyMeters`; an unknown altitude is empty. */
  fun encode(): String = String.format(Locale.ROOT, "%d,%.7f,%.7f,%s,%.1f", timeMillis, latitude, longitude, altitude?.let { String.format(Locale.ROOT, "%.1f", it) }.orEmpty(), accuracyMeters)
}

internal data class WearTrack(
  val id: String,
  val name: String,
  /** Time zone where the track was started, so its file name carries the local date when travelling. */
  val zone: String,
  val points: Int,
  val lastPointAtMillis: Long?,
) {
  val startedAtMillis: Long get() = id.toLong()
}

/**
 * GPS tracks on the watch: one append-only text file each, so a crash or reboot loses at most the last batch. The
 * recording one is `<start millis>.open`; finishing renames it to `.track`, and it stays until the Gateway side deletes it.
 */
internal class WearTrackStore(
  private val directory: File,
) {
  /** The recording track, kept up to date here so a GPS batch does not reread the whole file. */
  private var open: WearTrack? = null

  @Serializable
  private data class Header(
    val name: String,
    val zone: String,
  )

  @Synchronized
  fun start(
    name: String,
    zone: String,
    nowMillis: Long,
  ): WearTrack {
    check(active() == null) { "a track is already recording" }
    check(directory.isDirectory || directory.mkdirs()) { "cannot create the track folder" }
    File(directory, "$nowMillis$OPEN").writeText(Json.encodeToString(Header.serializer(), Header(name, zone)) + "\n")
    return checkNotNull(active())
  }

  @Synchronized
  fun append(points: List<WearTrackPoint>) {
    val file = files(OPEN).firstOrNull() ?: return
    val track = active() ?: return
    if (points.isEmpty()) return
    file.appendText(points.joinToString("") { it.encode() + "\n" })
    open = track.copy(points = track.points + points.size, lastPointAtMillis = points.last().timeMillis)
  }

  /** The recording track after a restart; a line cut off by the crash is closed so the next point starts its own. */
  @Synchronized
  fun resume(): WearTrack? {
    val file = files(OPEN).firstOrNull() ?: return null
    if (!file.readText().endsWith("\n")) file.appendText("\n")
    return active()
  }

  @Synchronized
  fun finish() {
    open = null
    files(OPEN).forEach { check(it.renameTo(File(directory, it.nameWithoutExtension + FINISHED))) { "cannot finish the track" } }
  }

  @Synchronized
  fun active(): WearTrack? = open ?: files(OPEN).firstOrNull()?.let(::load)?.also { open = it }

  @Synchronized
  fun finishedCount(): Int = files(FINISHED).size

  @Synchronized
  fun finished(): List<WearTrack> = files(FINISHED).map(::load)

  /** Encoded points of a finished track; null when there is no such track. */
  @Synchronized
  fun read(
    id: String,
    offset: Int,
    limit: Int,
  ): List<String>? = finishedFile(id)?.let { pointLines(it).drop(offset).take(limit) }

  @Synchronized
  fun delete(id: String): Boolean = finishedFile(id)?.delete() ?: false

  private fun files(extension: String): List<File> =
    directory
      .listFiles()
      .orEmpty()
      .filter { it.name.endsWith(extension) && it.nameWithoutExtension.toLongOrNull() != null }
      .sortedBy { it.name }

  // Matching against the listing keeps an id from the network from ever naming a path.
  private fun finishedFile(id: String): File? = files(FINISHED).firstOrNull { it.nameWithoutExtension == id }

  private fun load(file: File): WearTrack {
    val header =
      runCatching { Json.decodeFromString(Header.serializer(), file.useLines { it.first() }) }.getOrDefault(Header("", "UTC"))
    val lines = pointLines(file)
    return WearTrack(file.nameWithoutExtension, header.name, header.zone, lines.size, lines.lastOrNull()?.substringBefore(',')?.toLongOrNull())
  }

  private fun pointLines(file: File): List<String> = file.readLines().drop(1).filter { it.count { char -> char == ',' } == POINT_COMMAS }

  private companion object {
    const val OPEN = ".open"
    const val FINISHED = ".track"
    const val POINT_COMMAS = 4
  }
}
