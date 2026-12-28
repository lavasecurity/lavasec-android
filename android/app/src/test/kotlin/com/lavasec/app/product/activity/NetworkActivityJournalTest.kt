package com.lavasec.app.product.activity

import com.lavasec.app.foundation.activity.NetworkActivityCapturedState
import com.lavasec.app.foundation.activity.NetworkActivityConnectivityState
import com.lavasec.app.foundation.activity.NetworkActivityContract
import com.lavasec.app.foundation.activity.NetworkActivityEntry
import com.lavasec.app.foundation.activity.NetworkActivityEvent
import com.lavasec.app.foundation.activity.NetworkActivityNetworkKind
import com.lavasec.app.foundation.activity.NetworkActivityProtectionState
import com.lavasec.app.foundation.activity.NetworkActivityResolverIdentity
import com.lavasec.app.foundation.health.ProtectionFallback
import com.lavasec.app.foundation.health.ResolverFallbackCoverage
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class NetworkActivityJournalTest {
    @get:Rule val folder = TemporaryFolder()
    private val directory: File get() = folder.root
    private val journal get() = NetworkActivityJournal(directory)
    private val day = NetworkActivityJournal.DAY_MILLIS
    private val start = 20_000L * day

    @Test
    fun `an event adds one line and never rewrites history`() {
        var now = start
        val store = store { now }
        repeat(400) { index ->
            now = start + index * 180_000L
            store.record(change(index), state(), now)
        }
        val file = files().single()
        val before = file.readBytes()

        now += 1_000L
        store.record(change(399), state(), now)

        val after = file.readBytes()
        assertArrayEquals(before, after.copyOf(before.size))
        assertEquals(401, file.readLines().size)
        assertEquals(400, journal.load().size)
        assertEquals(2, journal.load().maxBy { it.id }.occurrenceCount)
    }

    @Test
    fun `a busy week survives a restart whole and pages from disk`() {
        var now = start
        val first = store { now }
        repeat(2_800) { index ->
            now = start + index * (7L * day / 2_800L)
            first.record(change(index), state(), now)
        }
        first.close()

        val second = store { now }
        val page = second.loadPage(NetworkActivityPageRequest()).value
        assertEquals(2_800, second.sizeForTest())
        assertEquals(2_800L, page.rows.first().id)
        assertEquals(second.sizeForTest(), NetworkActivityJson.decode(second.exportSnapshot().bytes()).size)
        assertEquals(2_801L, second.run { record(NetworkActivityEvent.ProtectionConnected, state(), now); journal.load().maxOf { it.id } })
    }

    @Test
    fun `a new day deletes only days wholly past retention or dated in the future`() {
        val now = start + NetworkActivityContract.RETENTION_MILLIS + day / 2
        journal.append(row(1, start - day), start - day)
        journal.append(row(2, start), start)
        journal.append(row(3, now + 3 * day), start)

        journal.append(row(4, now), now)

        assertEquals(listOf(2L, 4L), journal.load().map { it.id })
    }

    @Test
    fun `a read drops expired rows from a day that is only partly expired`() {
        var now = start + 1_000L
        val store = store { now }
        store.record(change(0), state(), now)
        now = start + day / 2
        store.record(change(1), state(), now)

        now = start + NetworkActivityContract.RETENTION_MILLIS + 2_000L
        store.loadPage(NetworkActivityPageRequest())

        assertEquals(listOf(2L), journal.load().map { it.id })
        assertEquals(1, files().single().readLines().size)
    }

    @Test
    fun `a line cut short by a crash hides neither neighbour`() {
        journal.append(row(1, start), start)
        files().single().appendText("{\"id\":2,\"fir")

        journal.append(row(3, start + 1), start + 1)

        assertEquals(listOf(1L, 3L), journal.load().map { it.id })
    }

    @Test
    fun `a copy left by an interrupted rewrite is erased on load and never read`() {
        journal.append(row(1, start), start)
        val stored = files().single()
        val abandoned = File(directory, stored.name + ".pending")
        abandoned.writeText(stored.readText().replace("\"id\":1", "\"id\":9"))
        val expired = File(directory, "network-activity-v2.2020-01-01.jsonl.pending")
        expired.writeText(stored.readText())

        assertEquals(listOf(1L), journal.load().map { it.id })

        assertFalse(abandoned.exists())
        assertFalse(expired.exists())
        assertTrue(stored.exists())
    }

    @Test
    fun `a day of repeats is compacted when it loads`() {
        val lines = NetworkActivityJournal.COMPACTION_LINES + 1
        repeat(lines) { journal.append(row(1, start).copy(latestOccurrenceEpochMillis = start + it, occurrenceCount = it + 1), start) }
        assertEquals(lines, files().single().readLines().size)

        assertEquals(lines, journal.load().single().occurrenceCount)

        assertEquals(1, files().single().readLines().size)
        assertEquals(lines, journal.load().single().occurrenceCount)
    }

    @Test
    fun `the earlier single file moves into day files once`() {
        val legacy = File(directory, "network-activity-v1.json")
        val rows = listOf(row(7, start), row(8, start + day))
        legacy.outputStream().use { NetworkActivityJson.write(rows, it) }

        assertEquals(rows, journal.load())

        assertFalse(legacy.exists())
        assertEquals(2, files().size)
        assertEquals(rows, journal.load())
    }

    @Test
    fun `a full day refuses the event and keeps what it has`() {
        journal.append(row(1, start), start)
        val file = files().single()
        java.io.RandomAccessFile(file, "rw").use { it.setLength(NetworkActivityJournal.DAY_BYTE_LIMIT) }

        assertTrue(runCatching { journal.append(row(2, start), start) }.isFailure)
        assertEquals(NetworkActivityJournal.DAY_BYTE_LIMIT, file.length())
    }

    @Test
    fun `clear erases every day and an unfinished rewrite`() {
        journal.append(row(1, start), start)
        journal.append(row(2, start + day), start + day)
        File(directory, "network-activity-v2.2024-10-04.jsonl.pending").writeText("half")

        store { start }.clear()

        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    private fun store(now: () -> Long) = CredentialNetworkActivityRuntimeStore(now, journal)

    private fun files() = directory.listFiles().orEmpty().toList()

    private fun NetworkActivityExport.bytes() = ByteArrayOutputStream().also(::writeTo).toByteArray()

    private fun change(index: Int) = NetworkActivityEvent.NetworkChanged(
        NetworkActivityNetworkKind.WIFI,
        NetworkActivityNetworkKind.CELLULAR,
        index % 2 == 0,
    )

    private fun row(id: Long, at: Long) =
        NetworkActivityEntry(id, at, event = NetworkActivityEvent.ProtectionConnected, capturedState = state())

    private fun state() = NetworkActivityCapturedState(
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
