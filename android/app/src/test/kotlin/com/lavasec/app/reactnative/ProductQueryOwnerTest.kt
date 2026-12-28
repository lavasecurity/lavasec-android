package com.lavasec.app.reactnative

import com.lavasec.app.foundation.activity.NetworkActivityCapturedState
import com.lavasec.app.foundation.activity.NetworkActivityConnectivityState
import com.lavasec.app.foundation.activity.NetworkActivityEvent
import com.lavasec.app.foundation.activity.NetworkActivityNetworkKind
import com.lavasec.app.foundation.activity.NetworkActivityProtectionState
import com.lavasec.app.foundation.activity.NetworkActivityResolverIdentity
import com.lavasec.app.foundation.health.ProtectionFallback
import com.lavasec.app.foundation.health.ResolverFallbackCoverage
import com.lavasec.app.presentation.activity.ActivityContentState
import com.lavasec.app.presentation.activity.NetworkActivityRowUi
import com.lavasec.app.presentation.activity.NetworkActivitySentinelKeyUi
import com.lavasec.app.presentation.activity.NetworkActivitySnapshot
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Local-day semantics for the canonical `activity.query`/`domains.query` range. The range crosses
 * the wire as Unix seconds; the owner must rebuild the exact local calendar days in the app zone,
 * refuse a range outside the selectable window, and never substitute a device-timezone day.
 */
class ProductQueryOwnerTest {
    private val zone = ZoneId.of("America/New_York")

    private fun secondsFor(date: LocalDate, endOfDay: Boolean = false): Long {
        val instant = if (endOfDay) {
            date.plusDays(1).atStartOfDay(zone).toInstant().minusSeconds(1)
        } else {
            date.atStartOfDay(zone).toInstant()
        }
        return instant.epochSecond
    }

    @Test fun `canonical seconds rebuild the exact local days in the owner zone`() {
        val today = LocalDate.now(zone)
        val start = today.minusDays(13)
        val lens = activityDateLens(zone, secondsFor(start), secondsFor(today, endOfDay = true))
        assertEquals(start.atStartOfDay(zone).toInstant().toEpochMilli(), lens!!.startDayMillis)
        assertEquals(today.atStartOfDay(zone).toInstant().toEpochMilli(), lens.endDayMillis)
        assertEquals("America/New_York", lens.zoneId)
        assertEquals(today, lens.today)
    }

    @Test fun `reversed bounds normalize to the same days`() {
        val today = LocalDate.now(zone)
        val earlier = today.minusDays(3)
        val forward = activityDateLens(zone, secondsFor(earlier), secondsFor(today, endOfDay = true))!!
        val reversed = activityDateLens(zone, secondsFor(today, endOfDay = true), secondsFor(earlier))!!
        assertEquals(forward.startDayMillis, reversed.startDayMillis)
        assertEquals(forward.endDayMillis, reversed.endDayMillis)
    }

    @Test fun `a range outside the selectable window is refused, not clamped`() {
        val today = LocalDate.now(zone)
        val ancient = today.minusMonths(25)
        assertNull(activityDateLens(zone, secondsFor(ancient), secondsFor(today)))
        assertNull(activityDateLens(zone, null, null))
    }

    @Test fun `the shared activity list reads past the owner's first page up to its limit`() = runTest {
        val log = PagedLog(total = 100)
        val rows = newestNetworkRows(log.page(30), limit = 75, loadMore = log::loadMore, next = log::next)
        assertEquals((100L downTo 26L).toList(), rows.map { it.id })
        assertEquals(2, log.loads)
    }

    @Test fun `the shared activity list ends with the log`() = runTest {
        val log = PagedLog(total = 45)
        val rows = newestNetworkRows(log.page(30), limit = 1_000, loadMore = log::loadMore, next = log::next)
        assertEquals(45, rows.size)
        assertEquals(1, log.loads)
    }

    @Test fun `a refused page leaves the rows already read`() = runTest {
        val rows = newestNetworkRows(PagedLog(total = 100).page(30), limit = 1_000, loadMore = { false }, next = { null })
        assertEquals(30, rows.size)
    }

    @Test fun `a log that keeps restarting cannot hold the read`() = runTest {
        val log = PagedLog(total = 100)
        var loads = 0
        newestNetworkRows(log.page(30), limit = 90, loadMore = { loads++; true }, next = { log.page(30) })
        assertEquals(6, loads)
    }

    @Test fun `a log that is turned off while its pages load ends the read without rows`() = runTest {
        val log = PagedLog(total = 100)
        var loads = 0
        val rows = newestNetworkRows(log.page(30), limit = 1_000, loadMore = { loads++; true },
            next = { shown -> ActivityContentState.Disabled.pageAfter(shown) })
        assertEquals(0, rows.size)
        assertEquals(1, loads)
        assertNull(ActivityContentState.Loading(log.page(30)).pageAfter(log.page(30)))
        assertEquals(log.page(60), ActivityContentState.Ready(log.page(60)).pageAfter(log.page(30)))
    }

    private class PagedLog(private val total: Int) {
        private var shown = 30
        var loads = 0

        fun page(count: Int) = NetworkActivitySnapshot(
            rows = (total downTo maxOf(1, total - count + 1)).map { id ->
                NetworkActivityRowUi(id.toLong(), id.toLong(), NetworkActivityEvent.ProtectionConnected, STATE, 1)
            },
            nextPageKey = if (count >= total) null else {
                NetworkActivitySentinelKeyUi(total.toLong(), 0L, 0L, 0L, finalRowId = (total - count + 1).toLong())
            },
        )

        suspend fun loadMore(): Boolean { loads++; shown += 30; return true }

        suspend fun next(@Suppress("UNUSED_PARAMETER") current: NetworkActivitySnapshot) = page(shown)
    }

    private companion object {
        val STATE = NetworkActivityCapturedState(
            protection = NetworkActivityProtectionState.PROTECTED,
            connectivity = NetworkActivityConnectivityState.HEALTHY,
            networkKind = NetworkActivityNetworkKind.WIFI,
            networkPathSatisfied = true,
            resolver = NetworkActivityResolverIdentity.NONE,
            resolverTransport = null,
            fallbackCoverage = ResolverFallbackCoverage.NONE,
            activeFallback = ProtectionFallback.NONE,
        )
    }
}
