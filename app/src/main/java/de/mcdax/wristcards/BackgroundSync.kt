package de.mcdax.wristcards

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.net.ConnectivityManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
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

fun rolloverChanged(now: Long, previous: AnkiDay, current: AnkiDay, zone: ZoneId): Boolean =
    nextRolloverAt(now, previous.nextDayAt, previous.rolloverHour, zone) !=
        nextRolloverAt(now, current.nextDayAt, current.rolloverHour, zone)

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
    fun schedule(context: Context, rebase: Boolean = false): Operation {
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
        return scheduleRollover(context, if (rebase) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP)
    }

    /** KEEP on startup, REPLACE on clock or collection changes, append only from the rollover worker. */
    internal fun scheduleRollover(context: Context, policy: ExistingWorkPolicy): Operation {
        val day = DueCache(context)
        val delay = rolloverDelay(System.currentTimeMillis(), day.nextDayAt, day.rolloverHour, ZoneId.systemDefault())
        val request = OneTimeWorkRequestBuilder<BackgroundSyncWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_ROLLOVER to true))
            .build()
        return WorkManager.getInstance(context).enqueueUniqueWork(ROLLOVER, policy, request)
    }

    /** IO only. After process death the same worker can run again with a successor already persisted. */
    internal fun scheduleSuccessor(context: Context, id: java.util.UUID) {
        val chain = WorkManager.getInstance(context).getWorkInfosForUniqueWork(ROLLOVER).get()
        if (chain.any { it.id == id && it.state == WorkInfo.State.RUNNING } &&
            chain.none { it.state == WorkInfo.State.BLOCKED }
        ) {
            scheduleRollover(context, ExistingWorkPolicy.APPEND_OR_REPLACE).result.get()
        }
    }
}

class SyncScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val rebase = intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED
        if (rebase) DueCache(context).invalidateTime(context)
        val operation = BackgroundSync.schedule(context, rebase)
        val pending = goAsync()
        operation.result.addListener({ pending.finish() }, context.mainExecutor)
        refreshDueComplication(context)
    }
}

class BackgroundSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val context = applicationContext
        val rollover = inputData.getBoolean(BackgroundSync.KEY_ROLLOVER, false)
        try {
            // Even a failed collection open or refresh must not break tomorrow's chain.
            if (rollover) BackgroundSync.scheduleSuccessor(context, id)
            // The rollover run has no network constraint: offline it only refreshes the watch face.
            if (SyncController.canSyncInBackground(context) &&
                context.getSystemService(ConnectivityManager::class.java).activeNetwork != null
            ) {
                val result = SyncController.get(context).syncInBackground()
                if (result != null) dueCounts(context)
                Log.i("Wristcards", "background sync: ${result ?: "skipped"}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Wristcards", "Background update failed", e)
        }
        runCatching { refreshDueComplication(context) }
            .onFailure { Log.w("Wristcards", "Complication refresh failed", it) }
        // Never retry: the next periodic run comes anyway, retries would only drain the battery.
        Result.success()
    }
}
