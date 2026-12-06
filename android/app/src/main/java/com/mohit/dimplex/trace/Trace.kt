package com.mohit.dimplex.trace

import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// Span identity carried through the coroutine context, so a span started inside another one becomes
// its child without every call site passing ids around.
class SpanCtx(val id: Long) : AbstractCoroutineContextElement(SpanCtx) {
    companion object Key : CoroutineContext.Key<SpanCtx>
}

// Structured tracing for the test harness: one JSON line per event on logcat tag DIMTRACE.
// Every call is a no-op unless enabled, which only happens in a debug build with the trace flag on,
// so production builds pay one volatile read per call site.
object Trace {
    const val TAG = "DIMTRACE"

    @Volatile
    private var on = false

    @Volatile
    private var nodeName = "node"

    private val spanIds = AtomicLong(0)

    // name -> last rendered value, so a state line is only written when the value really changed.
    private val states = ConcurrentHashMap<String, String>()

    @Volatile
    private var handlerInstalled = false

    val enabled: Boolean get() = on

    fun configure(enabled: Boolean, node: String) {
        nodeName = node
        on = enabled
        if (enabled) installUncaughtHandler() else states.clear()
    }

    fun newId(): Long = spanIds.incrementAndGet()

    // Begin/end span around [block]; the end line carries "ms" and, on failure, "err". The block's
    // coroutine context gets a SpanCtx so nested spans and state lines chain correctly.
    suspend fun <T> span(name: String, vararg kv: Pair<String, Any?>, block: suspend () -> T): T {
        if (!on) return block()
        val parent = currentCoroutineContext()[SpanCtx]
        val id = newId()
        val startNs = System.nanoTime()
        emit("b", name, id, parent?.id, kv)
        val result = try {
            withContext(SpanCtx(id)) { block() }
        } catch (e: Throwable) {
            emit(
                "e", name, id, parent?.id,
                arrayOf("ms" to millis(startNs), "err" to describe(e)),
            )
            throw e
        }
        emit("e", name, id, parent?.id, arrayOf("ms" to millis(startNs)))
        return result
    }

    fun event(name: String, vararg kv: Pair<String, Any?>) {
        if (!on) return
        emit("ev", name, 0, null, kv)
    }

    // State snapshot of a variable or a StateFlow: written only when the rendered value changes.
    fun state(name: String, value: Any?) {
        if (!on) return
        val text = value?.toString() ?: "null"
        val previous = states.put(name, text)
        if (previous == text) return
        emit("st", name, 0, null, arrayOf("v" to text))
    }

    fun millis(startNs: Long): Double = Math.round((System.nanoTime() - startNs) / 1_000.0) / 1_000.0

    fun describe(e: Throwable): String = (e.message ?: e.javaClass.simpleName).take(300)

    fun hex(b: ByteArray?): String {
        if (b == null) return ""
        val sb = StringBuilder(b.size * 2)
        for (x in b) {
            val v = x.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"

    // Capacity of a byte array as a compact value, so traces never carry a megabyte of hex.
    fun hexBrief(b: ByteArray?): String {
        if (b == null) return ""
        if (b.size <= 32) return hex(b)
        return hex(b.copyOf(16)) + "..(" + b.size + "B).." + hex(b.copyOfRange(b.size - 8, b.size))
    }

    fun installUncaughtHandler() {
        if (handlerInstalled) return
        handlerInstalled = true
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                emit(
                    "ev", "uncaught", 0, null,
                    arrayOf(
                        "th" to t.name,
                        "err" to describe(e),
                        "stack" to e.stackTraceToString().lineSequence().take(12).joinToString("\n"),
                    ),
                )
            }
            if (previous != null) previous.uncaughtException(t, e)
        }
    }

    private fun emit(kind: String, name: String, id: Long, parent: Long?, kv: Array<out Pair<String, Any?>>) {
        val sb = StringBuilder(192)
        sb.append("{\"t\":").append(System.currentTimeMillis())
        sb.append(",\"n\":").append(System.nanoTime())
        sb.append(",\"node\":\"").append(esc(nodeName)).append('"')
        sb.append(",\"th\":\"").append(esc(Thread.currentThread().name)).append('"')
        sb.append(",\"k\":\"").append(kind).append('"')
        sb.append(",\"name\":\"").append(esc(name)).append('"')
        sb.append(",\"id\":").append(id)
        sb.append(",\"p\":").append(parent ?: "null")
        sb.append(",\"kv\":{")
        var first = true
        for ((k, v) in kv) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(esc(k)).append("\":")
            appendValue(sb, v)
        }
        sb.append("}}")
        Log.i(TAG, sb.toString())
    }

    private fun appendValue(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is Boolean -> sb.append(if (v) "true" else "false")
            is Number -> if (v is Double && (v.isNaN() || v.isInfinite())) sb.append("null") else sb.append(v)
            else -> sb.append('"').append(esc(v.toString().take(500))).append('"')
        }
    }

    private fun esc(s: String): String {
        var needs = false
        for (c in s) {
            if (c == '"' || c == '\\' || c < ' ') { needs = true; break }
        }
        if (!needs) return s
        val sb = StringBuilder(s.length + 8)
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u").append(String.format("%04x", c.code))
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }
}
