package com.lavasec.app.foundation.parity

import com.lavasec.app.foundation.backup.BackupJsonCodec
import com.lavasec.app.foundation.backup.BackupJsonValue
import java.io.File

/**
 * Reads the contracts that are vendored from lavasec-infra and pinned in `contracts.lock`. iOS reads
 * the same files. A test never skips a missing file, because then it would prove nothing. The public
 * source has the contracts and not the lock, so the search looks for a contract.
 */
internal object SharedContracts {
    private val root: File by lazy {
        generateSequence(File(checkNotNull(System.getProperty("user.dir"))).absoluteFile) { it.parentFile }
            .firstOrNull { File(it, "contracts/recovery/vocabulary.json").isFile }
            ?: error("contracts/recovery was not found above the working directory")
    }

    fun read(path: String): JsonFields = parse(File(root, "contracts/$path"))

    fun readAll(directory: String): List<JsonFields> =
        checkNotNull(File(root, "contracts/$directory").listFiles { file -> file.extension == "json" }) {
            "contracts/$directory is missing"
        }.sorted().map(::parse)

    /** These files are pinned, so the size limit that guards against a hostile backup does not apply. */
    private fun parse(file: File): JsonFields {
        val text = file.readText()
        return JsonFields(file.name, (BackupJsonCodec.parse(text, maxChars = text.length) as BackupJsonValue.JsonObject).members)
    }
}

/**
 * One JSON object. [close] fails when a field was never read, so a fact that the contract gains
 * cannot be ignored without a failing test.
 */
internal class JsonFields(private val path: String, private val members: Map<String, BackupJsonValue>) {
    private val read = mutableSetOf<String>()

    val names: Set<String> get() = members.keys

    private inline fun <reified T : BackupJsonValue> value(name: String): T? {
        read += name
        return when (val value = members[name]) {
            null, BackupJsonValue.JsonNull -> null
            is T -> value
            else -> error("$path.$name has an unexpected type")
        }
    }

    fun has(name: String): Boolean = name in members
    fun string(name: String): String? = value<BackupJsonValue.JsonString>(name)?.value
    fun boolean(name: String): Boolean? = value<BackupJsonValue.JsonBoolean>(name)?.value
    fun number(name: String): Double? = value<BackupJsonValue.JsonNumber>(name)?.raw?.toDouble()
    fun int(name: String): Int? = value<BackupJsonValue.JsonNumber>(name)?.raw?.toInt()
    fun fields(name: String): JsonFields? = value<BackupJsonValue.JsonObject>(name)?.let { JsonFields("$path.$name", it.members) }

    fun numbers(name: String): List<Double>? = value<BackupJsonValue.JsonArray>(name)?.values?.map {
        (it as BackupJsonValue.JsonNumber).raw.toDouble()
    }

    fun list(name: String): List<JsonFields> = value<BackupJsonValue.JsonArray>(name)?.values.orEmpty().mapIndexed { index, item ->
        JsonFields("$path.$name[$index]", (item as BackupJsonValue.JsonObject).members)
    }

    fun close() {
        val unread = members.keys - read
        check(unread.isEmpty()) { "$path has fields that this test does not read: $unread" }
    }
}
