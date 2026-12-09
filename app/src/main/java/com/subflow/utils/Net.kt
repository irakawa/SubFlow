package com.subflow.utils

import com.subflow.optimization.DeviceProfiler
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

// shared http client. timeouts adapt to device tier, per-host throttle of 500ms to avoid ip bans
object Net {

    // plain Chrome-on-Android UA, custom tokens trip Cloudflare's bot checks
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(DeviceProfiler.connectTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(DeviceProfiler.readTimeoutSec, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            // some sites (Addic7ed) set a PHPSESSID mid-redirect and won't serve the page without it
            .cookieJar(InMemoryCookieJar)
            .build()
    }

    // cookies merged by name per host so a session cookie survives responses that don't resend it. not persisted.
    private object InMemoryCookieJar : okhttp3.CookieJar {
        private val store = java.util.concurrent.ConcurrentHashMap<String, MutableMap<String, okhttp3.Cookie>>()

        override fun saveFromResponse(url: okhttp3.HttpUrl, cookies: List<okhttp3.Cookie>) {
            val host = store.getOrPut(url.host) { java.util.concurrent.ConcurrentHashMap() }
            cookies.forEach { host[it.name] = it }
        }

        override fun loadForRequest(url: okhttp3.HttpUrl): List<okhttp3.Cookie> {
            val now = System.currentTimeMillis()
            val host = store[url.host] ?: return emptyList()
            host.entries.removeAll { it.value.expiresAt < now }
            return host.values.filter { it.matches(url) }
        }
    }

    private val throttleMutex = Mutex()
    private val lastRequestAt = HashMap<String, Long>()
    private const val MIN_INTERVAL_MS = 500L

    private suspend fun throttle(url: String) {
        val host = try {
            java.net.URI(url).host ?: "unknown"
        } catch (e: Exception) {
            "unknown"
        }
        var waitMs = 0L
        throttleMutex.withLock {
            val now = System.currentTimeMillis()
            val last = lastRequestAt[host] ?: 0L
            val next = maxOf(now, last + MIN_INTERVAL_MS)
            waitMs = next - now
            lastRequestAt[host] = next
        }
        if (waitMs > 0) delay(waitMs)
    }

    private const val CALL_TIMEOUT_SEC = 45L
    private const val MAX_TEXT_BYTES = 16 * 1024 * 1024
    private const val MAX_FILE_BYTES = 32 * 1024 * 1024

    private class TooLarge : IOException("response too large")

    private fun request(url: String, headers: Map<String, String>, body: RequestBody? = null): Request =
        Request.Builder().url(url)
            .header("User-Agent", USER_AGENT)
            .apply { headers.forEach { (k, v) -> header(k, v) } }
            .apply { if (body != null) post(body) }
            .build()

    val slowClient: OkHttpClient by lazy {
        client.newBuilder().readTimeout(150, TimeUnit.SECONDS).build()
    }

    suspend fun <T> execute(
        req: Request,
        callTimeoutSec: Long = CALL_TIMEOUT_SEC,
        httpClient: OkHttpClient = client,
        read: (Response) -> T
    ): T {
        throttle(req.url.toString())
        val call = httpClient.newCall(req)
        call.timeout().timeout(callTimeoutSec, TimeUnit.SECONDS)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    cont.resumeWith(runCatching { response.use(read) })
                }
            })
        }
    }

    private fun Response.bodyBytes(max: Int): ByteArray {
        val body = body ?: return ByteArray(0)
        if (body.contentLength() > max) throw TooLarge()
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        body.byteStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > max) throw TooLarge()
                out.write(buf, 0, n)
            }
        }
        return out.toByteArray()
    }

    fun Response.bodyText(): String {
        val bytes = bodyBytes(MAX_TEXT_BYTES)
        val charset = body?.contentType()?.charset() ?: Charsets.UTF_8
        return String(bytes, charset).removePrefix("\uFEFF")
    }

    private fun failure(e: Exception): String = (e as? TooLarge)?.message ?: e.javaClass.simpleName

    private suspend fun <T> detailed(req: () -> Request, read: (Response) -> T): Pair<T?, String?> =
        try {
            execute(req()) { resp -> if (resp.isSuccessful) read(resp) to null else null to "HTTP ${resp.code}" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null to failure(e)
        }

    suspend fun getString(url: String, headers: Map<String, String> = emptyMap()): String? =
        getStringDetailed(url, headers).first

    // like getString but returns why it failed (e.g. "HTTP 429") so the log isn't just a silent null
    suspend fun getStringDetailed(url: String, headers: Map<String, String> = emptyMap()): Pair<String?, String?> =
        detailed({ request(url, headers) }) { it.bodyText() }

    // POST variant of getStringDetailed
    suspend fun postJsonDetailed(url: String, json: String, headers: Map<String, String> = emptyMap()): Pair<String?, String?> =
        detailed({ request(url, headers, json.toRequestBody("application/json".toMediaType())) }) { it.bodyText() }

    suspend fun getBytesDetailed(url: String, headers: Map<String, String> = emptyMap()): Pair<ByteArray?, String?> =
        detailed({ request(url, headers) }) { it.bodyBytes(MAX_FILE_BYTES) }

    // xml post for legacy XML-RPC endpoints like OpenSubtitles.org
    suspend fun postXml(url: String, xml: String, headers: Map<String, String> = emptyMap()): String? =
        detailed({ request(url, headers, xml.toRequestBody("text/xml; charset=utf-8".toMediaType())) }) { it.bodyText() }.first

    suspend fun postJson(url: String, json: String, headers: Map<String, String> = emptyMap()): String? =
        postJsonDetailed(url, json, headers).first
}
