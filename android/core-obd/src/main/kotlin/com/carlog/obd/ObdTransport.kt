package com.carlog.obd

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

open class ObdTransportException(message: String, cause: Throwable? = null) : Exception(message, cause)

class ReplayExhaustedException : ObdTransportException("End of JSONL replay stream reached")

interface ObdTransport {
    val isOpen: Boolean
    suspend fun open()
    suspend fun close()
    suspend fun sendCommand(cmd: String, timeoutMs: Long = 3000L): String
    fun nowSeconds(): Double = System.currentTimeMillis() / 1000.0
}

@Serializable
data class RawJsonlEntry(
    val t: Double,
    val cmd: String,
    val resp: String,
    val error: String? = null,
)

class RawLoggingObdTransport(
    private val inner: ObdTransport,
    private val onEntry: (String) -> Unit,
) : ObdTransport {
    private val json = Json { encodeDefaults = false }

    override val isOpen: Boolean get() = inner.isOpen

    override suspend fun open() = inner.open()

    override suspend fun close() = inner.close()

    override fun nowSeconds(): Double = inner.nowSeconds()

    override suspend fun sendCommand(cmd: String, timeoutMs: Long): String {
        val t = inner.nowSeconds()
        return try {
            val resp = inner.sendCommand(cmd, timeoutMs)
            onEntry(json.encodeToString(RawJsonlEntry(t = t, cmd = cmd.trim(), resp = resp)))
            resp
        } catch (e: ObdTransportException) {
            onEntry(json.encodeToString(RawJsonlEntry(t = t, cmd = cmd.trim(), resp = "", error = e.message)))
            throw e
        }
    }
}

class JsonlReplayTransport(rawLines: List<String>) : ObdTransport {
    private val records: List<RawJsonlEntry>
    private var cursor = 0
    private var opened = false
    private var currentT = 0.0
    val skippedMalformedLines: Int

    init {
        var skipped = 0
        val parsed = ArrayList<RawJsonlEntry>(rawLines.size)
        for (line in rawLines) {
            if (line.isBlank()) continue
            val entry = parseLineOrNull(line)
            if (entry != null) {
                parsed.add(entry)
            } else {
                skipped++
            }
        }
        records = parsed
        skippedMalformedLines = skipped
        if (records.isNotEmpty()) {
            currentT = records.first().t
        }
    }

    override val isOpen: Boolean get() = opened

    val allRecords: List<RawJsonlEntry> get() = records

    companion object {
        private val lenientJson = Json { ignoreUnknownKeys = true }

        fun parseLineOrNull(line: String): RawJsonlEntry? {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return null
            return try {
                val obj = lenientJson.parseToJsonElement(trimmed) as? JsonObject ?: return null
                RawJsonlEntry(
                    t = obj["t"]?.jsonPrimitive?.doubleOrNull ?: 0.0,
                    cmd = obj["cmd"]?.jsonPrimitive?.content ?: "",
                    resp = obj["resp"]?.jsonPrimitive?.content ?: "",
                    error = obj["error"]?.jsonPrimitive?.content,
                )
            } catch (_: Exception) {
                null
            }
        }
    }

    override suspend fun open() {
        cursor = 0
        if (records.isNotEmpty()) currentT = records.first().t
        opened = true
    }

    override suspend fun close() {
        opened = false
    }

    override fun nowSeconds(): Double = currentT

    override suspend fun sendCommand(cmd: String, timeoutMs: Long): String {
        if (!opened) throw ObdTransportException("JsonlReplayTransport is not open")
        if (cursor >= records.size) throw ReplayExhaustedException()

        val normCmd = cmd.trim().uppercase().replace(" ", "")
        var rec = records[cursor]
        if (rec.cmd.trim().uppercase().replace(" ", "") != normCmd) {
            val maxLook = minOf(records.size, cursor + 8)
            for (look in (cursor + 1) until maxLook) {
                if (records[look].cmd.trim().uppercase().replace(" ", "") == normCmd) {
                    cursor = look
                    rec = records[cursor]
                    break
                }
            }
        }
        cursor++
        currentT = rec.t
        if (!rec.error.isNullOrEmpty()) {
            throw ObdTransportException(rec.error)
        }
        return cleanElmText(rec.resp, echoedCmd = cmd)
    }
}

fun cleanElmText(raw: String, echoedCmd: String? = null): String {
    val withoutNulls = raw.replace("\u0000", "").replace("\r\n", "\n").replace("\r", "\n")
    val beforePrompt = withoutNulls.substringBefore(">")
    val lines = beforePrompt.split("\n").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
    if (echoedCmd != null && lines.isNotEmpty()) {
        val normCmd = echoedCmd.trim().uppercase().replace(" ", "")
        val firstNorm = lines.first().uppercase().replace(" ", "")
        if (firstNorm == normCmd) {
            lines.removeAt(0)
        }
    }
    return lines.joinToString("\n")
}
