package de.mcdax.wristcards

import android.app.PendingIntent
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

/**
 * If the app is running anyway, the core computes fresh. Otherwise the last stored numbers apply,
 * as long as they are from the same Anki day and at most [CACHE_MAX_AGE_MS] old: for three numbers, don't load
 * the native library and open the collection every time.
 */
suspend fun dueCounts(context: Context): DueCounts {
    val cache = DueCache(context)
    val now = System.currentTimeMillis()
    if (!AnkiRepository.isLoaded) cache.counts(now)?.let { return it }
    val hidden = SettingsStore.get(context).current.hiddenDecks
    val repo = withContext(Dispatchers.IO) { AnkiRepository.get(context) }
    // The day first: if it rolls over while counting, the stored end of day has passed and the next request recounts.
    val day = repo.ankiDay()
    val counts = visibleDueCounts(repo.decks(), hidden).copy(studied = repo.studiedToday())
    cache.store(now, counts, day)
    return counts
}

/** Stored numbers may be shown only within the Anki day they were counted in and for at most this long. */
const val CACHE_MAX_AGE_MS = 2 * 60 * 60 * 1000L

/**
 * Whether numbers counted at [cachedAt] still apply at [now]: same Anki day (before [nextDayAt]; 0 = unknown, as in
 * caches from older versions) and at most [CACHE_MAX_AGE_MS] old. A clock set back makes them stale too.
 */
fun dueCacheFresh(now: Long, cachedAt: Long, nextDayAt: Long): Boolean =
    now in cachedAt until nextDayAt && now - cachedAt < CACHE_MAX_AGE_MS

/** Start of the next Anki day (epoch ms) and the collection's rollover hour. */
data class AnkiDay(val nextDayAt: Long, val rolloverHour: Int)

/** Last numbers for the watch face and the collection's day boundary, so neither needs the collection opened. */
class DueCache(context: Context) {
    private val prefs = context.getSharedPreferences("due_cache", Context.MODE_PRIVATE)

    val nextDayAt: Long get() = prefs.getLong("nextDayAt", 0)
    val rolloverHour: Int get() = prefs.getInt("rolloverHour", DEFAULT_ROLLOVER_HOUR)

    fun counts(now: Long): DueCounts? =
        if (!dueCacheFresh(now, prefs.getLong("at", 0), nextDayAt)) null
        else DueCounts(prefs.getInt("new", 0), prefs.getInt("learn", 0), prefs.getInt("review", 0), prefs.getInt("studied", 0))

    fun store(now: Long, counts: DueCounts, day: AnkiDay) {
        prefs.edit().putLong("at", now)
            .putLong("nextDayAt", day.nextDayAt).putInt("rolloverHour", day.rolloverHour)
            .putInt("new", counts.new).putInt("learn", counts.learn).putInt("review", counts.review)
            .putInt("studied", counts.studied).apply()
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
