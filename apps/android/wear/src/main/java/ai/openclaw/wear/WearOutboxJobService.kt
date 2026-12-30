package ai.openclaw.wear

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Delivers unsent spoken messages once there is a network, although the app is closed: Android cuts its network then. */
class WearOutboxJobService : JobService() {
  private var delivery: Job? = null

  override fun onStartJob(params: JobParameters): Boolean {
    val app = application as WearApplication
    delivery =
      app.processScope.launch(Dispatchers.Main) {
        val unsent = app.deliverOutbox()
        jobFinished(params, unsent)
      }
    return true
  }

  override fun onStopJob(params: JobParameters): Boolean {
    delivery?.cancel()
    return true
  }

  internal companion object {
    private const val JOB_ID = 7302
    private const val RETRY_MS = 30_000L

    fun schedule(context: Context) {
      val scheduler = context.getSystemService(JobScheduler::class.java)
      if (scheduler.getPendingJob(JOB_ID) != null) return // scheduling again would stop a delivery under way
      scheduler.schedule(
        JobInfo
          .Builder(JOB_ID, ComponentName(context, WearOutboxJobService::class.java))
          .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
          .setBackoffCriteria(RETRY_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
          .build(),
      )
    }
  }
}
