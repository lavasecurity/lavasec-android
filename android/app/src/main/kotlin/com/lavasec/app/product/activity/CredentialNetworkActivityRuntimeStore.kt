package com.lavasec.app.product.activity

import com.lavasec.app.foundation.activity.NetworkActivityCapturedState
import com.lavasec.app.foundation.activity.NetworkActivityContract
import com.lavasec.app.foundation.activity.NetworkActivityEntry
import com.lavasec.app.foundation.activity.NetworkActivityEvent
import com.lavasec.app.product.PageToken
import com.lavasec.app.product.Revisioned
import com.lavasec.app.product.StableKey
import com.lavasec.app.product.StablePage
import com.lavasec.app.product.StableReadCut
import java.util.LinkedHashMap

/** Bounded credential-graph read surface backed by credential-only retained events in production. */
internal class CredentialNetworkActivityRuntimeStore(
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val persistence: NetworkActivityPersistence? = null,
    retainExisting: Boolean = true,
) : CredentialNetworkActivityStore, AutoCloseable {
    private val lock = Any()
    private var closed = false
    private var loaded = persistence == null
    private var loadFailed = false
    /** Days whose stored file still holds rows that [entries] has dropped. */
    private val staleDays = sortedSetOf<Long>()
    private var currentRevision = 0L
    private var nextRowId = 1L
    private var nextContinuationEpoch = 1L
    private var entries = emptyList<NetworkActivityEntry>()
    private val frozen = object : LinkedHashMap<Long, FrozenSnapshot>(
        MAX_FROZEN_READS + 1,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Long, FrozenSnapshot>,
        ): Boolean = size > MAX_FROZEN_READS
    }

    init {
        if (!retainExisting) {
            try {
                persistence?.clear()
                loaded = true
            } catch (_: Exception) {
                loadFailed = true
            }
        }
    }

    /**
     * Reads saved rows on first use, not with the graph: a week of history must not delay
     * protection from starting.
     */
    private fun ensureLoaded() {
        if (loaded || loadFailed) return
        try {
            val saved = persistence?.load().orEmpty()
            entries = NetworkActivityContract.normalize(saved, checkedNow())
            noteRemoved(saved, entries)
            nextRowId = Math.addExact(saved.maxOfOrNull { it.id } ?: 0L, 1L)
            loaded = true
        } catch (_: Exception) {
            // Broken Activity storage must not prevent protection from starting. Reads stay
            // explicitly unavailable until a successful clear or a later graph reconstruction.
            entries = emptyList()
            loadFailed = true
        }
    }

    override fun revision(): Long = synchronized(lock) {
        checkReadable()
        currentRevision
    }

    fun record(
        event: NetworkActivityEvent,
        capturedState: NetworkActivityCapturedState,
        occurredAtMillis: Long,
    ): Long = synchronized(lock) {
        checkReadable()
        require(occurredAtMillis >= 0L)
        val id = nextRowId
        nextRowId = Math.addExact(nextRowId, 1L)
        val now = checkedNow()
        val recording = NetworkActivityContract.recording(
            entries = entries,
            incoming = NetworkActivityEntry(
                id = id,
                latestOccurrenceEpochMillis = occurredAtMillis,
                event = event,
                capturedState = capturedState,
            ),
            nowEpochMillis = now,
        )
        // Only the changed row is written. Dropped rows leave storage on the next read, or with
        // their whole day when a new day's file is created.
        recording.changed?.let { persistence?.append(it, now) }
        val next = recording.entries
        if (next != entries) {
            noteRemoved(entries, next)
            entries = next
            currentRevision = Math.addExact(currentRevision, 1L)
        }
        currentRevision
    }

    override fun loadPage(
        request: NetworkActivityPageRequest,
    ): Revisioned<StablePage<NetworkActivityRow>> = synchronized(lock) {
        checkReadable()
        val snapshot = request.token?.let(::reopenFrozenSnapshot) ?: freezeCurrentSnapshot()
        val before = request.token?.beforeExclusive
        val fetched = snapshot.entries.asSequence()
            .filter { before == null || it.isStrictlyBefore(before) }
            .take(request.fetchLimit)
            .map(::NetworkActivityRow)
            .toList()
        val visible = fetched.take(request.pageSize)
        val next = if (fetched.size > request.pageSize) {
            val last = visible.last()
            PageToken(
                cut = snapshot.cut,
                beforeExclusive = StableKey(last.timestampMillis, last.id),
            )
        } else {
            null
        }
        if (next != null) frozen[snapshot.cut.continuationEpoch] = snapshot
        Revisioned(
            revision = snapshot.revision,
            value = StablePage(visible, next, snapshot.cut),
        )
    }

    /** Called under the shared export/privacy fence; every row still inside retention. */
    fun exportSnapshot(): NetworkActivityExport = synchronized(lock) {
        checkReadable()
        val rows = freezeCurrentSnapshot().entries
        NetworkActivityExport { output -> NetworkActivityJson.write(rows, output) }
    }

    /** Explicit privacy clear. Even an already-empty clear advances the observable revision. */
    override fun clear(): Long = synchronized(lock) {
        check(!closed)
        persistence?.clear()
        loaded = true
        loadFailed = false
        staleDays.clear()
        entries = emptyList()
        frozen.clear()
        currentRevision = Math.addExact(currentRevision, 1L)
        currentRevision
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            entries = emptyList()
            frozen.clear()
        }
    }

    internal fun sizeForTest(): Int = synchronized(lock) { entries.size }

    private fun freezeCurrentSnapshot(): FrozenSnapshot {
        val now = checkedNow()
        val normalized = NetworkActivityContract.normalize(entries, now)
        if (normalized != entries) {
            noteRemoved(entries, normalized)
            entries = normalized
            currentRevision = Math.addExact(currentRevision, 1L)
        }
        if (staleDays.isNotEmpty()) {
            persistence?.rewrite(staleDays, entries)
            staleDays.clear()
        }
        val epoch = nextContinuationEpoch
        nextContinuationEpoch = Math.addExact(nextContinuationEpoch, 1L)
        return FrozenSnapshot(
            entries = entries,
            revision = currentRevision,
            cut = StableReadCut(
                maxRowId = entries.maxOfOrNull(NetworkActivityEntry::id) ?: 0L,
                capturedAtMillis = now,
                continuationEpoch = epoch,
            ),
        )
    }

    private fun reopenFrozenSnapshot(token: PageToken): FrozenSnapshot {
        val before = requireNotNull(token.beforeExclusive) {
            "a continuation requires an exact row position"
        }
        val snapshot = frozen[token.cut.continuationEpoch]
            ?: throw IllegalArgumentException("Network Activity continuation is no longer live")
        require(snapshot.cut == token.cut) { "Network Activity continuation cut mismatch" }
        require(before.id <= token.cut.maxRowId)
        return snapshot
    }

    private fun NetworkActivityEntry.isStrictlyBefore(key: StableKey): Boolean =
        latestOccurrenceEpochMillis < key.timestampMillis ||
            (latestOccurrenceEpochMillis == key.timestampMillis && id < key.id)

    private fun noteRemoved(before: List<NetworkActivityEntry>, after: List<NetworkActivityEntry>) {
        if (persistence == null) return
        val kept = after.mapTo(HashSet()) { it.id }
        before.forEach { if (it.id !in kept) staleDays += it.storageDay }
    }

    private fun checkReadable() {
        check(!closed)
        ensureLoaded()
        if (loadFailed) throw java.io.IOException("Retained Network Activity is unavailable")
    }

    private fun checkedNow(): Long = nowMillis().also { require(it >= 0L) }

    private data class FrozenSnapshot(
        /** Shared with the live list, which is replaced and never changed in place. */
        val entries: List<NetworkActivityEntry>,
        val revision: Long,
        val cut: StableReadCut,
    )

    companion object {
        private const val MAX_FROZEN_READS = 8
    }
}
