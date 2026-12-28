package de.mcdax.wristcards

import android.app.PendingIntent
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import android.content.ComponentName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService

/** Open cards of the visible decks (hidden decks don't count). */
data class DueCounts(val new: Int, val learn: Int, val review: Int, val studied: Int = 0) {
    val total get() = new + learn + review
}

/**
 * Numbers for the watch face. Parent decks already include their subdecks (with Anki's limits); hidden
 * subdecks of visible parent decks are subtracted. Because of the parent deck's limits this is an approximation,
 * hence never below 0.
 */
fun visibleDueCounts(decks: List<anki.decks.DeckTreeNode>, hidden: Set<Long>): DueCounts {
    var new = 0; var learn = 0; var review = 0
    var top: anki.decks.DeckTreeNode? = null
    var topHidden = false
    var hiddenBelow = Int.MAX_VALUE
    var sub = IntArray(3)
    fun flush() {
        val t = top ?: return
        if (!topHidden) {
            new += (t.newCount - sub[0]).coerceAtLeast(0)
            learn += (t.learnCount - sub[1]).coerceAtLeast(0)
            review += (t.reviewCount - sub[2]).coerceAtLeast(0)
        }
    }
    for (d in decks) {
        if (d.level == 1) {
            flush()
            top = d; topHidden = d.deckId in hidden; sub = IntArray(3); hiddenBelow = Int.MAX_VALUE
            continue
        }
        if (topHidden) continue
        // Under a hidden subdeck, everything is already included in its numbers.
        if (d.level > hiddenBelow) continue
        hiddenBelow = Int.MAX_VALUE
        if (d.deckId in hidden) {
            sub[0] += d.newCount; sub[1] += d.learnCount; sub[2] += d.reviewCount
            hiddenBelow = d.level
        }
    }
    flush()
    return DueCounts(new, learn, review)
}

/** Include every child of a hidden parent, even if the child has no explicit setting. */
fun hiddenDeckIds(decks: List<anki.decks.DeckTreeNode>, hidden: Set<Long>): Set<Long> {
    if (hidden.isEmpty()) return emptySet()
    return buildSet {
        var hiddenBelow = Int.MAX_VALUE
        for (deck in decks) {
            if (deck.level <= hiddenBelow) hiddenBelow = if (deck.deckId in hidden) deck.level else Int.MAX_VALUE
            if (hiddenBelow != Int.MAX_VALUE) add(deck.deckId)
        }
    }
}

/** First second when deckTree includes a new card: learning uses < cutoff, preview <= cutoff. */
fun countChangesAt(learn: Long, preview: Long, ahead: Int): Long {
    val first = minOf(if (learn > 0) learn + 1 else Long.MAX_VALUE, if (preview > 0) preview else Long.MAX_VALUE)
    return if (first == Long.MAX_VALUE) 0 else (first - ahead) * 1000
}

fun dueRefreshDelay(now: Long, nextDue: Long, end: Long): Long? {
    if (nextDue <= 0) return null
    val delay = (nextDue - now).coerceAtLeast(5 * 60_000L)
    return delay.takeIf { now + it < end }
}

/** No sync or network request. Only an active complication asks for new counts and plans another update. */
class DueRefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        refreshDueComplication(applicationContext)
        return Result.success()
    }
}

private const val DUE_REFRESH = "intraday-refresh"

data class DueSnapshot(val at: Long, val counts: DueCounts, val day: AnkiDay, val nextDue: Long)

/** Count fresh with an open collection; otherwise avoid even loading the native library on a cache hit. */
suspend fun dueCounts(context: Context): DueCounts = withContext(Dispatchers.IO) {
    val cache = DueCache(context)
    if (!AnkiRepository.isLoaded) cache.counts(System.currentTimeMillis())?.let { return@withContext it }
    val snapshot = AnkiRepository.get(context).dueSnapshot()
    cache.store(context, snapshot)
    snapshot.counts
}

/** Stored numbers may be shown only within the Anki day they were counted in and for at most this long. */
const val CACHE_MAX_AGE_MS = 2 * 60 * 60 * 1000L

/**
 * Whether numbers counted at [cachedAt] still apply at [now]: same Anki day (before [nextDayAt]; 0 = unknown, as in
 * caches from older versions) and at most [CACHE_MAX_AGE_MS] old. A clock set back makes them stale too.
 */
fun dueCacheFresh(now: Long, cachedAt: Long, nextDayAt: Long, nextDue: Long = 0): Boolean =
    now in cachedAt until nextDayAt && now - cachedAt < CACHE_MAX_AGE_MS && (nextDue == 0L || now < nextDue)

/** Start of the next Anki day (epoch ms) and the collection's rollover hour. */
data class AnkiDay(val nextDayAt: Long, val rolloverHour: Int)

/** Last numbers for the watch face and the collection's day boundary, so neither needs the collection opened. */
class DueCache(context: Context) {
    private val prefs = context.getSharedPreferences("due_cache", Context.MODE_PRIVATE)

    val nextDayAt: Long get() = prefs.getLong("nextDayAt", 0)
    val rolloverHour: Int get() = prefs.getInt("rolloverHour", DEFAULT_ROLLOVER_HOUR)

    private val nextDue: Long get() = prefs.getLong("nextDue", 0)

    fun counts(now: Long): DueCounts? =
        if (!dueCacheFresh(now, prefs.getLong("at", 0), nextDayAt, nextDue)) null
        else DueCounts(prefs.getInt("new", 0), prefs.getInt("learn", 0), prefs.getInt("review", 0), prefs.getInt("studied", 0))

    /** Only an active watch face schedules extra work. KEEP avoids pushing a short step back on each request. */
    fun scheduleRefresh(context: Context) {
        val due = nextDue
        val planned = prefs.getLong("plannedDue", 0)
        val delay = dueRefreshDelay(System.currentTimeMillis(), due, nextDayAt)
        val wm = WorkManager.getInstance(context)
        if (delay == null) {
            if (planned != 0L) wm.cancelUniqueWork(DUE_REFRESH)
        } else {
            val work = OneTimeWorkRequestBuilder<DueRefreshWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
            val policy = if (planned == due) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE
            wm.enqueueUniqueWork(DUE_REFRESH, policy, work)
        }
        prefs.edit().putLong("plannedDue", if (delay == null) 0 else due).apply()
    }

    fun invalidateTime(context: Context) {
        prefs.edit().remove("at").remove("nextDayAt").remove("plannedDue").apply()
        WorkManager.getInstance(context).cancelUniqueWork(DUE_REFRESH)
    }

    /** Signed out: the numbers belong to a collection that is gone. */
    fun clear(context: Context) {
        prefs.edit().clear().apply()
        WorkManager.getInstance(context).cancelUniqueWork(DUE_REFRESH)
    }

    /** A foreground sync can change rollover even without an active complication. Drop pre-sync counts. */
    fun synced(context: Context, day: AnkiDay) {
        val previous = AnkiDay(nextDayAt, rolloverHour)
        prefs.edit().remove("at").remove("nextDue")
            .putLong("nextDayAt", day.nextDayAt).putInt("rolloverHour", day.rolloverHour).apply()
        replanIfChanged(context, System.currentTimeMillis(), previous, day)
    }

    fun store(context: Context, snapshot: DueSnapshot) {
        val (now, counts, day, due) = snapshot
        val previous = AnkiDay(nextDayAt, rolloverHour)
        prefs.edit().putLong("at", now).putLong("nextDue", due)
            .putLong("nextDayAt", day.nextDayAt).putInt("rolloverHour", day.rolloverHour)
            .putInt("new", counts.new).putInt("learn", counts.learn).putInt("review", counts.review)
            .putInt("studied", counts.studied).apply()
        replanIfChanged(context, now, previous, day)
    }

    private fun replanIfChanged(context: Context, now: Long, previous: AnkiDay, day: AnkiDay) {
        if (rolloverChanged(now, previous, day, java.time.ZoneId.systemDefault())) {
            BackgroundSync.scheduleRollover(context, ExistingWorkPolicy.REPLACE)
        }
    }
}

/**
 * Watch-face complication: number of open cards; tapping opens the app.
 * Updates after studying (leaving the app), after syncs (see [refreshDueComplication], also from [BackgroundSync]),
 * shortly after Anki's day rollover and otherwise every 30 min.
 */
class DueComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        build(type, DueCounts(5, 1, 12, studied = 18))

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val counts = runCatching { dueCounts(this) }.getOrNull() ?: return null
        DueCache(this).scheduleRefresh(this)
        return build(request.complicationType, counts)
    }

    private fun build(type: ComplicationType, c: DueCounts): ComplicationData? {
        val icon = MonochromaticImage.Builder(Icon.createWithResource(this, R.drawable.ic_cards)).build()
        val tap = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val total = c.total.toString()
        val desc = PlainComplicationText.Builder(resources.getQuantityString(R.plurals.complication_desc, c.total, c.total)).build()
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                PlainComplicationText.Builder(total).build(), desc,
            ).setMonochromaticImage(icon).setTapAction(tap).build()
            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(
                PlainComplicationText.Builder(getString(R.string.complication_long, c.new, c.learn, c.review)).build(), desc,
            ).setTitle(PlainComplicationText.Builder(getString(R.string.app_name)).build())
                .setMonochromaticImage(icon).setTapAction(tap).build()
            // Today's progress: full once nothing is left for today (studied / (studied + still due)).
            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                value = c.studied.toFloat(), min = 0f, max = (c.studied + c.total).coerceAtLeast(1).toFloat(), contentDescription = desc,
            ).setText(PlainComplicationText.Builder(total).build())
                .setMonochromaticImage(icon).setTapAction(tap).build()
            else -> null
        }
    }
}

/** After ratings/syncs: ask the watch face for new numbers. */
fun refreshDueComplication(context: Context) {
    ComplicationDataSourceUpdateRequester.create(
        context, ComponentName(context, DueComplicationService::class.java),
    ).requestUpdateAll()
}
