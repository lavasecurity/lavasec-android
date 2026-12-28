package com.lavasec.app.product.activity

import android.content.Context
import android.util.AtomicFile
import com.lavasec.app.foundation.activity.*
import com.lavasec.app.foundation.dns.ResolverFailureReason
import com.lavasec.app.foundation.health.ProtectionFallback
import com.lavasec.app.foundation.health.ResolverFallbackCoverage
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.time.LocalDate
import org.json.JSONObject

/** Credential-only storage for the activity rows [CredentialNetworkActivityRuntimeStore] owns. */
internal interface NetworkActivityPersistence {
    /** Every stored row in its newest state, including rows past retention. */
    fun load(): List<NetworkActivityEntry>

    /** Adds the current state of one row without rewriting history. */
    fun append(entry: NetworkActivityEntry, nowEpochMillis: Long)

    /** Leaves each of the UTC [days] holding exactly its rows from [entries]. */
    fun rewrite(days: Set<Long>, entries: List<NetworkActivityEntry>)

    fun clear()
}

/** The UTC day a row is stored and swept under: its first occurrence, the field retention reads. */
internal val NetworkActivityEntry.storageDay: Long
    get() = Math.floorDiv(firstOccurrenceEpochMillis, NetworkActivityJournal.DAY_MILLIS)

/** Domain-free retained events. Neither Android backup nor Direct Boot reads them. */
internal class AndroidNetworkActivityPersistence(context: Context) :
    NetworkActivityPersistence by NetworkActivityJournal(credentialDirectory(context)) {
    private companion object {
        fun credentialDirectory(context: Context): File {
            require(!context.isDeviceProtectedStorage)
            return context.noBackupFilesDir
        }
    }
}

/**
 * One append-only file per UTC day, the Android form of the iOS activity journal (iOS #991).
 *
 * Each line is the whole row after an event, keyed by its id, and the last line for an id wins. An
 * event therefore writes one line however much history is kept, and replaying a file twice changes
 * nothing. A damaged line is skipped, so a write cut short by a crash cannot hide its neighbours.
 * Creating a day's file deletes, by name alone, every day that is wholly past retention or starts in
 * the future after a clock correction. The single writer is the store, under its lock.
 */
internal class NetworkActivityJournal(private val directory: File) : NetworkActivityPersistence {
    /** The single file, capped at 300 rows, that earlier versions replaced on every event. */
    private val legacy = AtomicFile(File(directory, "network-activity-v1.json"))

    override fun load(): List<NetworkActivityEntry> {
        // A process killed inside rewrite leaves its copy behind. The sweep reads day files only, so
        // without this the copy would outlive retention.
        stored().filter { it.name.endsWith(SUFFIX + PENDING_SUFFIX) }.forEach(::delete)
        val rows = LinkedHashMap<Long, NetworkActivityEntry>()
        val earlier = loadLegacy()
        earlier.orEmpty().forEach { rows[it.id] = it }
        val bloated = mutableSetOf<Long>()
        for ((day, file) in dayFiles()) {
            var lines = 0
            val ids = HashSet<Long>()
            file.useLines { all ->
                for (line in all) {
                    val entry = runCatching { NetworkActivityJson.decodeRow(JSONObject(line)) }.getOrNull() ?: continue
                    lines++
                    ids += entry.id
                    rows[entry.id] = entry
                }
            }
            if (lines - ids.size >= COMPACTION_LINES) bloated += day
        }
        val loaded = rows.values.toList()
        if (earlier != null) {
            // Every row is in a day file before the old file goes, so a crash in between repeats this.
            rewrite(bloated + earlier.map { it.storageDay }, loaded)
            legacy.delete()
        } else if (bloated.isNotEmpty()) {
            rewrite(bloated, loaded)
        }
        return loaded
    }

    override fun append(entry: NetworkActivityEntry, nowEpochMillis: Long) {
        val file = dayFile(entry.storageDay)
        val exists = file.exists()
        if (!exists) sweep(nowEpochMillis)
        val line = NetworkActivityJson.encodeRow(entry).toString().toByteArray(Charsets.UTF_8)
        RandomAccessFile(file, "rw").use { output ->
            val end = output.length()
            if (end + line.size + 2 > DAY_BYTE_LIMIT) throw IOException("Network Activity storage is full for this day")
            // A line cut short by a crash must not swallow this one: start on a line of its own.
            val torn = end > 0 && output.run { seek(end - 1); read() } != NEWLINE
            output.seek(end)
            try {
                output.write((if (torn) byteArrayOf(NEWLINE.toByte()) else ByteArray(0)) + line + NEWLINE.toByte())
            } catch (failure: IOException) {
                runCatching { output.setLength(end) }
                throw failure
            }
        }
    }

    override fun rewrite(days: Set<Long>, entries: List<NetworkActivityEntry>) {
        if (days.isEmpty()) return
        val byDay = entries.filter { it.storageDay in days }.groupBy { it.storageDay }
        for (day in days) {
            val rows = byDay[day].orEmpty().sortedBy { it.id }
            val file = dayFile(day)
            if (rows.isEmpty()) {
                delete(file)
                continue
            }
            val pending = File(directory, file.name + PENDING_SUFFIX)
            try {
                FileOutputStream(pending).use { stream ->
                    stream.bufferedWriter().run {
                        rows.forEach { append(NetworkActivityJson.encodeRow(it).toString()).append('\n') }
                        flush()
                    }
                    stream.fd.sync()
                }
                if (!pending.renameTo(file)) throw IOException("Network Activity storage could not be replaced")
            } finally {
                pending.delete()
            }
        }
    }

    override fun clear() {
        legacy.delete()
        stored().forEach(::delete)
        if (legacy.baseFile.exists()) throw IOException("Network Activity storage could not be erased")
    }

    private fun loadLegacy(): List<NetworkActivityEntry>? {
        val base = legacy.baseFile
        if (!base.exists() && !File(base.path + ".bak").exists()) return null
        return NetworkActivityJson.decode(legacy.readFully())
    }

    private fun sweep(nowEpochMillis: Long) {
        val cutoff = nowEpochMillis - NetworkActivityContract.RETENTION_MILLIS
        val future = nowEpochMillis + NetworkActivityContract.FUTURE_TIMESTAMP_TOLERANCE_MILLIS
        for ((day, file) in dayFiles()) {
            if ((day + 1) * DAY_MILLIS <= cutoff || day * DAY_MILLIS > future) delete(file)
        }
    }

    private fun dayFile(day: Long) = File(directory, PREFIX + LocalDate.ofEpochDay(day) + SUFFIX)

    private fun stored(): List<File> = directory.listFiles().orEmpty().filter { it.name.startsWith(PREFIX) }

    private fun dayFiles(): List<Pair<Long, File>> = stored().mapNotNull { file ->
        if (!file.name.endsWith(SUFFIX)) return@mapNotNull null
        runCatching { LocalDate.parse(file.name.removePrefix(PREFIX).removeSuffix(SUFFIX)).toEpochDay() }
            .getOrNull()?.to(file)
    }.sortedBy { it.first }

    private fun delete(file: File) {
        if (!file.delete() && file.exists()) throw IOException("Network Activity storage could not be erased")
    }

    internal companion object {
        const val DAY_MILLIS = 86_400_000L

        /** A runaway day stops recording instead of growing storage. Same bound as iOS. */
        const val DAY_BYTE_LIMIT = 8L * 1024L * 1024L

        /** A day is rewritten on load once this many of its lines only repeat a row. Same as iOS. */
        const val COMPACTION_LINES = 500
        private const val PREFIX = "network-activity-v2."
        private const val SUFFIX = ".jsonl"
        private const val PENDING_SUFFIX = ".pending"
        private const val NEWLINE = '\n'.code
    }
}

/** Rows frozen under the privacy fence, written out only once the archive is open. */
fun interface NetworkActivityExport {
    fun writeTo(output: OutputStream)
}

/** Exhaustive tagged encoding: no class names, Java deserialization or arbitrary detail strings. */
internal object NetworkActivityJson {
    /** Streams, because a full week of rows is several megabytes. */
    fun write(entries: List<NetworkActivityEntry>, output: OutputStream) {
        val writer = output.bufferedWriter()
        writer.append("{\"version\":1,\"rows\":[")
        entries.forEachIndexed { index, entry ->
            if (index > 0) writer.append(',')
            writer.append(encodeRow(entry).toString())
        }
        writer.append("]}")
        writer.flush()
    }

    fun decode(bytes: ByteArray): List<NetworkActivityEntry> {
        val root = JSONObject(bytes.toString(Charsets.UTF_8))
        require(root.getInt("version") == 1)
        val rows = root.getJSONArray("rows")
        require(rows.length() <= NetworkActivityContract.MAX_ROWS)
        return (0 until rows.length()).map { decodeRow(rows.getJSONObject(it)) }
            .also { entries -> require(entries.map { it.id }.distinct().size == entries.size) }
    }

    fun encodeRow(entry: NetworkActivityEntry): JSONObject {
        val state = entry.capturedState
        return JSONObject().put("id", entry.id).put("first", entry.firstOccurrenceEpochMillis)
            .put("last", entry.latestOccurrenceEpochMillis).put("count", entry.occurrenceCount)
            .put("event", event(entry.event)).put("state", JSONObject()
                .put("protection", state.protection.name).put("connectivity", state.connectivity.name)
                .put("network", state.networkKind.name).put("satisfied", state.networkPathSatisfied)
                .put("resolver", state.resolver.name).put("transport", state.resolverTransport?.name)
                .put("coverage", state.fallbackCoverage.name).put("fallback", state.activeFallback.name))
    }

    fun decodeRow(row: JSONObject): NetworkActivityEntry {
        val state = row.getJSONObject("state")
        val id = row.getLong("id")
        val first = row.getLong("first")
        require(id in 1 until Long.MAX_VALUE && first >= 0)
        return NetworkActivityEntry(id, row.getLong("last"), first, decodeEvent(row.getJSONObject("event")),
            NetworkActivityCapturedState(state.enum("protection"), state.enum("connectivity"), state.enum("network"),
                state.getBoolean("satisfied"), state.enum("resolver"), state.optionalEnum("transport"),
                state.enum("coverage"), state.enum("fallback")), row.getInt("count"))
    }

    private fun event(event: NetworkActivityEvent): JSONObject {
        val json = JSONObject()
        when (event) {
            is NetworkActivityEvent.NetworkChanged -> json.put("type", "network").put("from", event.from?.name)
                .put("to", event.to.name).put("satisfied", event.pathSatisfied)
            NetworkActivityEvent.ProtectionConnected -> json.put("type", "connected")
            is NetworkActivityEvent.UserAction -> json.put("type", "action").put("action", event.action.name)
            is NetworkActivityEvent.DnsSmokeProbeSucceeded -> json.put("type", "probe-ok").put("resolver", event.resolver.name)
                .put("transport", event.transport.name).put("http", event.dohHttpVersion?.name)
            is NetworkActivityEvent.DnsSmokeProbeFailed -> {
                json.put("type", "probe-failed")
                when (val reason = event.reason) {
                    NetworkActivityProbeFailure.RejectedResponse -> json.put("reason", "rejected")
                    is NetworkActivityProbeFailure.ResolverFailure -> json.put("reason", "resolver").put("failure", reason.reason.name)
                }
            }
            is NetworkActivityEvent.FallbackActivated -> {
                json.put("type", "fallback").put("fallback", event.fallback.name)
                when (val cause = event.cause) {
                    NetworkActivityFallbackActivationCause.ProducerUnspecified -> json.put("cause", "unspecified")
                    NetworkActivityFallbackActivationCause.QueryFallback -> json.put("cause", "query")
                    NetworkActivityFallbackActivationCause.FallbackCheck -> json.put("cause", "check")
                    is NetworkActivityFallbackActivationCause.PrimaryFailure -> json.put("cause", "primary").put("failure", cause.reason.name)
                }
            }
            NetworkActivityEvent.DeviceDnsFallbackRecovered -> json.put("type", "device-recovered")
            is NetworkActivityEvent.ReconnectNeeded -> {
                json.put("type", "reconnect")
                when (val reason = event.reason) {
                    NetworkActivityReconnectReason.RejectedResponse -> json.put("reason", "rejected")
                    NetworkActivityReconnectReason.DeviceDnsRecapture -> json.put("reason", "recapture")
                    NetworkActivityReconnectReason.RuntimeUnavailable -> json.put("reason", "runtime")
                    is NetworkActivityReconnectReason.ResolverFailure -> json.put("reason", "resolver").put("failure", reason.reason.name)
                }
            }
            is NetworkActivityEvent.ConnectivityRecovered -> json.put("type", "recovered").put("reason", event.reason.name)
            is NetworkActivityEvent.NetworkSettingsReapplyFailed -> json.put("type", "settings-failed").put("reason", event.reason.name)
        }
        return json
    }

    private fun decodeEvent(json: JSONObject): NetworkActivityEvent = when (json.getString("type")) {
        "network" -> NetworkActivityEvent.NetworkChanged(json.optionalEnum("from"), json.enum("to"), json.getBoolean("satisfied"))
        "connected" -> NetworkActivityEvent.ProtectionConnected
        "action" -> NetworkActivityEvent.UserAction(json.enum("action"))
        "probe-ok" -> NetworkActivityEvent.DnsSmokeProbeSucceeded(json.enum("resolver"), json.enum("transport"), json.optionalEnum("http"))
        "probe-failed" -> NetworkActivityEvent.DnsSmokeProbeFailed(when (json.getString("reason")) {
            "rejected" -> NetworkActivityProbeFailure.RejectedResponse
            "resolver" -> NetworkActivityProbeFailure.ResolverFailure(json.enum("failure"))
            else -> error("Unknown probe failure")
        })
        "fallback" -> NetworkActivityEvent.FallbackActivated(json.enum("fallback"), when (json.getString("cause")) {
            "unspecified" -> NetworkActivityFallbackActivationCause.ProducerUnspecified
            "query" -> NetworkActivityFallbackActivationCause.QueryFallback
            "check" -> NetworkActivityFallbackActivationCause.FallbackCheck
            "primary" -> NetworkActivityFallbackActivationCause.PrimaryFailure(json.enum("failure"))
            else -> error("Unknown fallback cause")
        })
        "device-recovered" -> NetworkActivityEvent.DeviceDnsFallbackRecovered
        "reconnect" -> NetworkActivityEvent.ReconnectNeeded(when (json.getString("reason")) {
            "rejected" -> NetworkActivityReconnectReason.RejectedResponse
            "recapture" -> NetworkActivityReconnectReason.DeviceDnsRecapture
            "runtime" -> NetworkActivityReconnectReason.RuntimeUnavailable
            "resolver" -> NetworkActivityReconnectReason.ResolverFailure(json.enum("failure"))
            else -> error("Unknown reconnect reason")
        })
        "recovered" -> NetworkActivityEvent.ConnectivityRecovered(json.enum("reason"))
        "settings-failed" -> NetworkActivityEvent.NetworkSettingsReapplyFailed(json.enum("reason"))
        else -> error("Unknown Network Activity event")
    }
    private inline fun <reified T : Enum<T>> JSONObject.enum(key: String): T = enumValueOf(getString(key))
    private inline fun <reified T : Enum<T>> JSONObject.optionalEnum(key: String): T? = if (isNull(key)) null else enum(key)
}
