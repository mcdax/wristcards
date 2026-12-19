package de.mcdax.wristcards

import android.content.Context
import android.net.ConnectivityManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

fun backgroundAllowed(settings: AppSettings, account: Account, visible: Boolean, reviewing: Boolean) =
    settings.backgroundSync && account != Account.SignedOut && !visible && !reviewing

fun canUseNetwork(cellular: Boolean?, allowCellular: Boolean) = allowCellular || cellular == false

/** Anki's default start of the day (hour, local time) when the collection has not told us its own yet. */
const val DEFAULT_ROLLOVER_HOUR = 4

/** The rollover run starts this long after the new Anki day, so the core already counts the new day. */
const val ROLLOVER_MARGIN_MS = 5 * 60 * 1000L

/**
 * Start of the next Anki day in epoch milliseconds. [knownNextDayAt] is what the core reported last time
 * (0 = unknown); it wins while it lies ahead and is plausible. Otherwise the next [rolloverHour] in [zone].
 */
fun nextRolloverAt(now: Long, knownNextDayAt: Long, rolloverHour: Int, zone: ZoneId): Long {
    if (knownNextDayAt > now && knownNextDayAt - now <= 25 * 60 * 60 * 1000L) return knownNextDayAt
    val local = Instant.ofEpochMilli(now).atZone(zone)
    val hour = rolloverHour.coerceIn(0, 23)
    var next = local.toLocalDate().atTime(hour, 0).atZone(zone)
    if (!next.isAfter(local)) next = local.toLocalDate().plusDays(1).atTime(hour, 0).atZone(zone)
    return next.toInstant().toEpochMilli()
}

/** Delay of the one-time run shortly after the next Anki day starts. */
fun rolloverDelay(now: Long, knownNextDayAt: Long, rolloverHour: Int, zone: ZoneId): Long =
    nextRolloverAt(now, knownNextDayAt, rolloverHour, zone) - now + ROLLOVER_MARGIN_MS

/**
 * Syncs in the background so the watch face shows numbers that include studying on the phone or PC:
 * every 6 hours on any network, and once shortly after Anki's day rollover (which also refreshes the watch face).
 * Uses the normal sync of [SyncController]; never a full sync, never media, never while the app is open.
 */
object BackgroundSync {
    private const val PERIODIC = "background-sync"
    private const val ROLLOVER = "rollover-refresh"
    internal const val KEY_ROLLOVER = "rollover"

    /** Call at app start and whenever the setting changes. */
    fun schedule(context: Context) {
        val wm = WorkManager.getInstance(context)
        if (SettingsStore.get(context).current.backgroundSync) {
            val request = PeriodicWorkRequestBuilder<BackgroundSyncWorker>(6, TimeUnit.HOURS, 1, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()
            wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
        } else {
            wm.cancelUniqueWork(PERIODIC)
        }
        // Also without background sync: the watch face gets the new day's numbers right after the rollover.
        scheduleRollover(context, ExistingWorkPolicy.KEEP)
    }

    /** [policy]: KEEP from the app (a planned run stays), APPEND_OR_REPLACE from the running rollover run itself. */
    internal fun scheduleRollover(context: Context, policy: ExistingWorkPolicy) {
        val day = DueCache(context)
        val delay = rolloverDelay(System.currentTimeMillis(), day.nextDayAt, day.rolloverHour, ZoneId.systemDefault())
        val request = OneTimeWorkRequestBuilder<BackgroundSyncWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_ROLLOVER to true))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(ROLLOVER, policy, request)
    }
}

class BackgroundSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val rollover = inputData.getBoolean(BackgroundSync.KEY_ROLLOVER, false)
        if (SyncController.canSyncInBackground(context) &&
            // The rollover run has no network constraint: without any network, only refresh the watch face.
            context.getSystemService(ConnectivityManager::class.java).activeNetwork != null
        ) {
            // Opening the collection loads the native library: not on the worker's default thread.
            val syncer = withContext(Dispatchers.IO) { SyncController.get(context) }
            val result = syncer.syncInBackground()
            android.util.Log.i("Wristcards", "background sync: ${result ?: "skipped, sync already running"}")
        }
        // The collection is open anyway: count now, which also stores when its next day starts (next rollover run).
        if (AnkiRepository.isLoaded) runCatching { dueCounts(context) }
        // Numbers of the new day or after the sync; computed by the complication, not here.
        refreshDueComplication(context)
        if (rollover) BackgroundSync.scheduleRollover(context, ExistingWorkPolicy.APPEND_OR_REPLACE)
        // Never retry: the next periodic run comes anyway, retries would only drain the battery.
        return Result.success()
    }
}
