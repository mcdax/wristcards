package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class BackgroundSyncTest {
    private val berlin = ZoneId.of("Europe/Berlin")
    private fun at(text: String) = LocalDateTime.parse(text).atZone(berlin).toInstant().toEpochMilli()
    private val hour = 60 * 60 * 1000L

    @Test fun `the next rollover is the one the core reported while it lies ahead`() {
        assertEquals(at("2026-12-20T05:00"), nextRolloverAt(at("2026-12-19T13:00"), at("2026-12-20T05:00"), 4, berlin))
    }

    @Test fun `without a known day end the rollover hour of today is used if still ahead`() {
        assertEquals(at("2026-12-19T04:00"), nextRolloverAt(at("2026-12-19T01:30"), 0, 4, berlin))
    }

    @Test fun `after today's rollover the next one is tomorrow`() {
        assertEquals(at("2026-12-20T04:00"), nextRolloverAt(at("2026-12-19T04:00"), 0, 4, berlin))
        assertEquals(at("2026-12-20T04:00"), nextRolloverAt(at("2026-12-19T13:00"), 0, 4, berlin))
    }

    @Test fun `a day end that has passed falls back to the rollover hour`() {
        // The stored end of yesterday's Anki day; the collection was not opened since.
        assertEquals(at("2026-12-20T04:00"), nextRolloverAt(at("2026-12-19T13:00"), at("2026-12-19T04:00"), 4, berlin))
    }

    @Test fun `an implausibly distant day end is ignored`() {
        assertEquals(at("2026-12-20T04:00"), nextRolloverAt(at("2026-12-19T13:00"), at("2026-12-25T04:00"), 4, berlin))
    }

    @Test fun `the rollover hour follows daylight saving time`() {
        // Night of the switch to summer time (2027-03-28): 4:00 local is only 23 hours after the previous 4:00.
        assertEquals(at("2027-03-28T04:00"), nextRolloverAt(at("2027-03-27T04:00"), 0, 4, berlin))
        assertEquals(23 * hour, at("2027-03-28T04:00") - at("2027-03-27T04:00"))
    }

    @Test fun `the rollover run starts a few minutes after the new day`() {
        val now = at("2026-12-19T23:00")
        assertEquals(5 * hour + ROLLOVER_MARGIN_MS, rolloverDelay(now, 0, 4, berlin))
    }

    @Test fun `stored numbers apply within the same Anki day`() {
        val counted = at("2026-12-19T13:00")
        assertTrue(dueCacheFresh(at("2026-12-19T14:00"), counted, at("2026-12-20T04:00")))
    }

    @Test fun `stored numbers are stale after the Anki day rollover even if recent`() {
        // Counted shortly before 4:00, asked shortly after: the old numbers must not be shown.
        val counted = at("2026-12-20T03:50")
        assertFalse(dueCacheFresh(at("2026-12-20T04:01"), counted, at("2026-12-20T04:00")))
    }

    @Test fun `stored numbers still apply after midnight before the rollover`() {
        // The calendar day changed, the Anki day did not.
        val counted = at("2026-12-19T23:30")
        assertTrue(dueCacheFresh(at("2026-12-20T00:30"), counted, at("2026-12-20T04:00")))
    }

    @Test fun `stored numbers expire after two hours`() {
        val counted = at("2026-12-19T10:00")
        assertFalse(dueCacheFresh(counted + CACHE_MAX_AGE_MS, counted, at("2026-12-20T04:00")))
    }

    @Test fun `numbers without a known day end are stale`() {
        // Caches written by older versions have no day end.
        val counted = at("2026-12-19T10:00")
        assertFalse(dueCacheFresh(counted + 60_000, counted, 0))
    }

    @Test fun `numbers from the future are stale`() {
        // The clock was set back.
        assertFalse(dueCacheFresh(at("2026-12-19T10:00"), at("2026-12-19T11:00"), at("2026-12-20T04:00")))
    }

    @Test fun `background sync is on by default`() {
        assertTrue(AppSettings().backgroundSync)
    }

    @Test fun `a newly countable card expires even a recent cache at the exact second`() {
        val counted = at("2026-12-19T13:00")
        val end = at("2026-12-20T04:00")
        val due = counted + 600_000
        assertTrue(dueCacheFresh(due - 1, counted, end, due))
        assertFalse(dueCacheFresh(due, counted, end, due))
        assertTrue(dueCacheFresh(due, counted, end, 0))
        assertFalse(dueCacheFresh(end, end - 1, end, end + hour))
    }

    @Test fun `refresh at next due but coalesce short steps and leave tomorrow to rollover`() {
        val now = at("2026-12-19T13:00")
        val end = now + hour
        assertEquals(600_000L, dueRefreshDelay(now, now + 600_000, end))
        assertEquals(300_000L, dueRefreshDelay(now, now + 60_000, end))
        assertEquals(null, dueRefreshDelay(now, 0, end))
        assertEquals(null, dueRefreshDelay(now, end, end))
        assertEquals(null, dueRefreshDelay(end - 30_000, end - 1, end))
    }

    @Test fun `learn ahead is included and preview uses an inclusive cutoff`() {
        // deckTree counts queue 1 at due < cutoff, queue 4 at due <= cutoff.
        assertEquals(1_801_000L, countChangesAt(3000, 0, 1200))
        assertEquals(1_800_000L, countChangesAt(0, 3000, 1200))
        assertEquals(1_800_000L, countChangesAt(3100, 3000, 1200))
        assertEquals(0L, countChangesAt(0, 0, 1200))
    }

    @Test fun `the manual only hint requires all three triggers to be off`() {
        val noForeground = AppSettings(syncOnOpen = false, syncOnDeckExit = false)
        assertFalse(noForeground.manualSyncOnly)
        assertTrue(noForeground.copy(backgroundSync = false).manualSyncOnly)
        assertFalse(AppSettings(backgroundSync = false).manualSyncOnly)
    }

    @Test fun `do not sync over a suspended card or after the app becomes visible`() {
        assertTrue(backgroundAllowed(AppSettings(), Account.BuiltIn, false, false))
        assertFalse(backgroundAllowed(AppSettings(), Account.SignedOut, false, false))
        assertFalse(backgroundAllowed(AppSettings(backgroundSync = false), Account.BuiltIn, false, false))
        assertFalse(backgroundAllowed(AppSettings(), Account.BuiltIn, true, false))
        assertFalse(backgroundAllowed(AppSettings(), Account.BuiltIn, false, true))
    }

    @Test fun `unknown networks cannot bypass the cellular setting`() {
        assertFalse(canUseNetwork(null, false))
        assertFalse(canUseNetwork(true, false))
        assertTrue(canUseNetwork(false, false))
        assertTrue(canUseNetwork(true, true))
    }

    @Test fun `replace a future fallback when the core reports a different boundary`() {
        val now = at("2026-12-19T13:00")
        val end = at("2026-12-20T04:00")
        assertTrue(rolloverChanged(now, AnkiDay(0, 4), AnkiDay(end + hour, 5), berlin))
        assertTrue(rolloverChanged(now, AnkiDay(end, 4), AnkiDay(end - hour, 4), berlin))
        assertFalse(rolloverChanged(now, AnkiDay(0, 4), AnkiDay(end, 4), berlin))
        // Do not cancel today's still pending refresh when counts are read in the five-minute margin.
        assertFalse(rolloverChanged(end + 1, AnkiDay(end, 4), AnkiDay(end + 24 * hour, 4), berlin))
    }
}
