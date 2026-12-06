package com.mohit.dimplex.hub

import android.util.Log
import com.mohit.dimplex.trace.Trace
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Blocking HTTP client for hub-to-hub calls. Always called on Dispatchers.IO and never while
 * [com.mohit.dimplex.ble.BleLock] is held: Bluetooth and the network must not wait on each other.
 *
 * Short timeouts keep a dead peer from stalling a web page.
 */
object PeerClient {
    private const val TIMEOUT_MS = 3_000

    data class Reply(val status: Int, val body: String) {
        val ok: Boolean get() = status in 200..299
    }

    fun get(
        baseUrl: String,
        path: String,
        token: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = TIMEOUT_MS,
    ): Reply? = call(baseUrl, path, token, "GET", null, headers, timeoutMs)

    fun post(
        baseUrl: String,
        path: String,
        token: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = TIMEOUT_MS,
    ): Reply? = call(baseUrl, path, token, "POST", body, headers, timeoutMs)

    private fun call(
        baseUrl: String,
        path: String,
        token: String,
        method: String,
        payload: String?,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): Reply? {
        var conn: HttpURLConnection? = null
        val started = System.nanoTime()
        return try {
            val c = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = method
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            c.instanceFollowRedirects = false
            c.setRequestProperty("Accept", "application/json")
            if (token.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $token")
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (payload != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            }
            val status = c.responseCode
            val stream: InputStream? = if (status in 200..299) c.inputStream else c.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() } ?: ""
            if (Trace.enabled) {
                Trace.event(
                    "http.out", "method" to method, "path" to path, "url" to baseUrl, "status" to status,
                    "ms" to Trace.millis(started), "bytes" to body.length, "peer" to true,
                )
            }
            Reply(status, body)
        } catch (e: Exception) {
            Log.w(HubServer.TAG, "peer $method $baseUrl$path failed: ${e.message}")
            if (Trace.enabled) {
                Trace.event(
                    "http.out", "method" to method, "path" to path, "url" to baseUrl,
                    "ms" to Trace.millis(started), "err" to Trace.describe(e), "peer" to true,
                )
            }
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }
}
