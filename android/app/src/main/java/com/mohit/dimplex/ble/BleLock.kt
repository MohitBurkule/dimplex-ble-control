package com.mohit.dimplex.ble

import com.mohit.dimplex.trace.Trace
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger

// Process-wide BLE mutual exclusion. Heaters accept one connection at a time, so every path that
// touches a heater — the UI, Tasker, TrackerService's polling loop and the hub HTTP server — must
// serialise. They all go through [HeaterController], which takes this mutex for the whole
// connect/work/disconnect sequence, so one shared lock is enough and polling and hub commands can
// never overlap.
//
// Not re-entrant: never call a [HeaterController] operation while already holding it.
object BleLock {
    val mutex = Mutex()

    // Observability only (harness dump): who holds the lock, how many are queued and since when.
    @Volatile
    private var holder: String? = null

    @Volatile
    private var heldSince: Long = 0L

    private val waiters = AtomicInteger(0)

    val currentHolder: String? get() = holder
    val waitersCount: Int get() = waiters.get()

    // Take the lock under [name], tracing the wait and the hold. Behaviour is identical to
    // mutex.withLock; the extra work is a few volatile writes.
    suspend fun <T> withLock(name: String, block: suspend () -> T): T {
        waiters.incrementAndGet()
        Trace.event("ble.lock", "op" to "wait", "name" to name, "holder" to holder, "waiters" to waiters.get())
        try {
            mutex.lock()
        } finally {
            waiters.decrementAndGet()
        }
        holder = name
        heldSince = System.nanoTime()
        Trace.event("ble.lock", "op" to "acquire", "name" to name, "waiters" to waiters.get())
        try {
            return block()
        } finally {
            val ns = System.nanoTime() - heldSince
            holder = null
            heldSince = 0L
            Trace.event("ble.lock", "op" to "release", "name" to name, "ms" to Math.round(ns / 1_000.0) / 1_000.0)
            mutex.unlock()
        }
    }

    // Current lock state for the harness dump.
    fun snapshot(): Map<String, Any?> = mapOf(
        "holder" to holder,
        "waiters" to waiters.get(),
        "heldMs" to if (heldSince == 0L) null else (System.nanoTime() - heldSince) / 1_000_000L,
    )

    // Kept for callers that only need the raw mutex.
    suspend fun <T> withLock(block: suspend () -> T): T = mutex.withLock { block() }
}
