package com.mohit.dimplex.hub

import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable

/** One stage a command went through and when it got there (epoch ms). */
@Serializable
data class CommandStageDto(val stage: String = CommandTracker.RECEIVED, val ts: Long = 0)

/**
 * A hub command as served by GET /api/commands and GET /api/commands/<id>.
 *
 * [stage] is the current stage, [stages] the full history. A hub that forwards a command to the
 * heater's owner mirrors the owner's stages with an "owner: " prefix, so both phones' progress is
 * visible in one place. [reading] is the read-back after a successful command, [error] the reason
 * for a failure.
 */
@Serializable
data class CommandDto(
    val commandId: String = "",
    val heater: String = "",
    /** Human text for the command, e.g. "Set 21 °C" or "Mode: Off". */
    val action: String = "",
    val createdTs: Long = 0,
    val stage: String = CommandTracker.RECEIVED,
    val stages: List<CommandStageDto> = emptyList(),
    val reading: ReadingDto? = null,
    val error: String? = null,
    /** Name of the hub that actually owns the heater, when the command was forwarded. */
    val ownerHub: String? = null,
    val done: Boolean = false,
    val failed: Boolean = false,
)

/**
 * In-memory progress of the last commands this hub ran (or forwarded). The HTTP API answers
 * POST /api/heater/... immediately with 202 and the command id, then the client polls GET
 * /api/commands/<id> while the real Bluetooth work happens on a background coroutine.
 *
 * Only the last [MAX_COMMANDS] entries and nothing older than [KEEP_MS] are kept: this is progress
 * reporting, not a durable record (the event log has that). Every transition is written to
 * [HubLog] under category COMMAND with the heater label, which is what GET /api/logs?heater=<label>
 * shows.
 */
object CommandTracker {
    const val RECEIVED = "received"
    const val QUEUED = "queued"
    const val CONNECTING = "connecting"
    const val WRITING = "writing"
    const val VERIFYING = "verifying"
    const val DONE = "done"
    const val FAILED = "failed"

    /** Prefix a forwarding hub puts in front of the stages it mirrors from the owner hub. */
    const val OWNER_PREFIX = "owner: "

    private const val MAX_COMMANDS = 100
    private const val KEEP_MS = 10 * 60_000L

    private class Entry(
        val id: String,
        val heater: String,
        val action: String,
        val createdTs: Long,
        val ownerHub: String?,
    ) {
        var stage: String = CommandTracker.RECEIVED
        val stages = mutableListOf<CommandStageDto>()
        var reading: ReadingDto? = null
        var error: String? = null
        var finished = false

        fun snapshot() = CommandDto(
            commandId = id,
            heater = heater,
            action = action,
            createdTs = createdTs,
            stage = stage,
            stages = stages.toList(),
            reading = reading,
            error = error,
            ownerHub = ownerHub,
            done = stage == CommandTracker.DONE,
            failed = stage == CommandTracker.FAILED,
        )
    }

    /** Insertion order = creation order; guarded by [lock]. */
    private val entries = LinkedHashMap<String, Entry>()
    private val lock = Any()
    private var counter = 0L

    /** Register a new command and start its stage history. Returns the id clients poll for. */
    fun create(heater: String, action: String, ownerHub: String? = null): String {
        val now = System.currentTimeMillis()
        val id = synchronized(lock) {
            prune(now)
            counter++
            val fresh = now.toString(36) + "-" + counter.toString(36)
            val e = Entry(fresh, heater, action, now, ownerHub)
            e.stages += CommandStageDto(RECEIVED, now)
            entries[fresh] = e
            fresh
        }
        HubLog.info(HubLog.COMMAND, "$heater: $action · $RECEIVED", heater)
        Trace.event("cmd.stage", "cmd" to id, "heater" to heater, "stage" to RECEIVED, "action" to action)
        return id
    }

    /** Record a stage transition; ignored for unknown or already finished commands. */
    fun stage(id: String, stage: String) {
        val entry = synchronized(lock) {
            val e = entries[id] ?: return
            if (e.finished) return
            e.stage = stage
            e.stages += CommandStageDto(stage, System.currentTimeMillis())
            e
        }
        HubLog.info(HubLog.COMMAND, "${entry.heater}: ${entry.action} · $stage", entry.heater)
        Trace.event("cmd.stage", "cmd" to id, "heater" to entry.heater, "stage" to stage)
    }

    /** Terminally done; [reading] is the read-back the client adopts. */
    fun done(id: String, reading: ReadingDto? = null) = finish(id, DONE, null, reading)

    /** Terminally failed; the message is shown to the user as-is. */
    fun fail(id: String, error: String) = finish(id, FAILED, error, null)

    private fun finish(id: String, stage: String, error: String?, reading: ReadingDto?) {
        val entry = synchronized(lock) {
            val e = entries[id] ?: return
            val now = System.currentTimeMillis()
            e.stage = stage
            e.error = error
            if (reading != null) e.reading = reading
            e.finished = true
            e.stages += CommandStageDto(stage, now)
            e
        }
        if (stage == FAILED) {
            HubLog.error(HubLog.COMMAND, "${entry.heater}: ${entry.action} · failed: ${error ?: "?"}", entry.heater)
        } else {
            HubLog.info(HubLog.COMMAND, "${entry.heater}: ${entry.action} · done", entry.heater)
        }
        Trace.event("cmd.stage", "cmd" to id, "heater" to entry.heater, "stage" to stage, "err" to error)
    }

    fun get(id: String): CommandDto? = synchronized(lock) { entries[id]?.snapshot() }

    /** Newest first, optionally only the commands of one heater. */
    fun recent(heater: String? = null, limit: Int = 50): List<CommandDto> = synchronized(lock) {
        entries.values.toList().asReversed().asSequence()
            .filter { heater.isNullOrBlank() || it.heater.equals(heater, true) }
            .take(limit.coerceIn(1, MAX_COMMANDS))
            .map { it.snapshot() }
            .toList()
    }

    /** Wait for a command to finish (?wait=1 on the POST); null when the id is unknown. */
    suspend fun await(id: String, timeoutMs: Long): CommandDto? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val c = get(id) ?: return null
            if (c.done || c.failed) return c
            delay(100)
        }
        return get(id)
    }

    /** Drop entries older than [KEEP_MS], then the oldest ones beyond [MAX_COMMANDS]. */
    private fun prune(now: Long) {
        val it = entries.entries.iterator()
        while (it.hasNext()) {
            if (now - it.next().value.createdTs > KEEP_MS) it.remove()
        }
        while (entries.size >= MAX_COMMANDS) {
            val oldest = entries.keys.firstOrNull() ?: break
            entries.remove(oldest)
        }
    }
}
