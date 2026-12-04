package ai.openclaw.wear

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Debug builds: a copy of the connection log in the app's files dir, because logcat rotates within minutes and an outage
 * away from home can only be read once the watch is back on adb. Two files of [MAX_BYTES] each (current + `.1`).
 * Read with `adb shell run-as ai.openclaw.app.debug cat files/diag/conn.log.1 files/diag/conn.log`.
 */
internal class WearDiagFile(
  context: Context,
) {
  private val file = File(context.filesDir, "diag/conn.log")
  private val writer = Executors.newSingleThreadExecutor { Thread(it, "wear-diag-file").apply { isDaemon = true } }
  private val timestamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

  fun append(message: String) {
    val at = System.currentTimeMillis()
    writer.execute {
      runCatching {
        val line = "${timestamp.format(Date(at))} $message\n" // formatted on the writer thread: SimpleDateFormat is not thread-safe
        file.parentFile?.mkdirs()
        if (file.length() > MAX_BYTES) file.renameTo(File(file.path + ".1"))
        file.appendText(line)
      }
    }
  }

  private companion object {
    const val MAX_BYTES = 2L * 1024 * 1024
  }
}
