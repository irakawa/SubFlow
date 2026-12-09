package com.subflow.pipeline

import com.subflow.R
import com.subflow.data.ApiKeys
import com.subflow.utils.L10n
import com.subflow.utils.Net
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * translation cascade: DeepL when a key is set, then the free google gtx, google clients5, mymemory,
 * and last the on-device ML Kit translator, which has no quota.
 * returns null if every provider is down. batches lines so cues keep context.
 */
object TranslationEngine {

    /** cues per request. bigger batch, fewer requests. */
    const val BATCH_SIZE = 25

    @Volatile private var lastFail: String? = null

    /** rare separator that survives translation. */
    private const val SEP = "\n␟\n"

    /** splits into request-sized chunks without ever cutting a line or the SEP marker. */
    private fun chunkBySep(joined: String, maxChars: Int): List<String> {
        val lines = joined.split(SEP)
        val chunks = mutableListOf<String>()
        val sb = StringBuilder()
        for (line in lines) {
            val addLen = line.length + if (sb.isEmpty()) 0 else SEP.length
            if (sb.isNotEmpty() && sb.length + addLen > maxChars) {
                chunks += sb.toString(); sb.setLength(0)
            }
            if (sb.isNotEmpty()) sb.append(SEP)
            sb.append(line)
        }
        if (sb.isNotEmpty()) chunks += sb.toString()
        return chunks.ifEmpty { listOf(joined) }
    }

    /** a translation plus the provider that made it, so a retry can pick another. */
    data class MtResult(val lines: List<String>, val provider: String)

    /**
     * Runs one provider call, turning a failure into null.
     *
     * Cancellation is not a failure. Swallowing it marked healthy providers unhealthy
     * and wrote "provider failed" lines into the user-facing log while the search was
     * already being torn down.
     */
    internal suspend fun attempt(call: suspend () -> String?): String? =
        try {
            call()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }

    /**
     * Translates [lines] into [targetLang], preserving line count.
     *
     * @param unhealthy providers that already failed for this file; tried last so a
     *   rate-limited service isn't hammered, and removed again on success.
     * @param avoid a provider to skip entirely, used when retrying a nonsense batch.
     * @return the translation, or null if every provider failed.
     */
    suspend fun translateLines(
        lines: List<String>,
        sourceLang: String,
        targetLang: String = "tr",
        unhealthy: MutableSet<String>? = null,
        avoid: Collection<String> = emptyList(),
        onLog: suspend (String) -> Unit
    ): MtResult? {
        if (lines.isEmpty()) return MtResult(emptyList(), "none")
        val src = normalizeLang(sourceLang)
        if (src == targetLang) return MtResult(lines, "passthrough")
        val joined = lines.joinToString(SEP)
        val deeplKey = ApiKeys.deepl.ifBlank { null }?.takeIf { it != disabledDeeplKey }

        val providers = buildList<Pair<String, suspend () -> String?>> {
            if (deeplKey != null) add("DeepL" to { deepl(lines, src, targetLang, deeplKey)?.joinToString(SEP) })
            add("Google" to { googleGtx(joined, src, targetLang) })
            add("GoogleDict" to { googleDict(joined, src, targetLang) })
            if (System.currentTimeMillis() >= myMemoryBlockedUntil) {
                add("MyMemory" to { myMemoryBatch(lines, src, targetLang)?.joinToString(SEP) })
            }
            add("OnDevice" to { onDevice(lines, src, targetLang, onLog)?.joinToString(SEP) })
        }.filterNot { it.first in avoid }
            .sortedBy { if (unhealthy?.contains(it.first) == true) 1 else 0 }
        return runProviders(lines, src, targetLang, providers, unhealthy, onLog)
    }

    internal suspend fun runProviders(
        lines: List<String>,
        src: String,
        targetLang: String,
        providers: List<Pair<String, suspend () -> String?>>,
        unhealthy: MutableSet<String>?,
        onLog: suspend (String) -> Unit
    ): MtResult? {
        for ((name, provider) in providers) {
            val alreadyFailed = unhealthy?.contains(name) == true
            lastFail = null
            var result = attempt { provider() }
            if (result == null && !alreadyFailed && lastFail?.contains("429") == true) {
                delay(RATE_LIMIT_RETRY_MS)
                lastFail = null
                result = attempt { provider() }
            }
            var failDetail = lastFail
            if (result != null) {
                val parts = result.split("␟").map { it.trim() }
                val cleaned = if (parts.size == lines.size) parts else {
                    val byLine = result.split('\n').map { it.trim() }.filter { it != "␟" && it.isNotBlank() }
                    if (byLine.size == lines.size) byLine else null
                }
                if (cleaned != null && !isEcho(lines, cleaned, src, targetLang)) {
                    onLog(L10n.t(R.string.log_translate_provider, name))
                    unhealthy?.remove(name)
                    return MtResult(cleaned, name)
                }
                failDetail = if (cleaned == null) "lines ${parts.size}/${lines.size}" else "echo"
            }
            unhealthy?.add(name)
            onLog(L10n.t(R.string.log_provider_fail, name + (failDetail?.let { " · $it" } ?: "")))
        }
        return null
    }

    private const val RATE_LIMIT_RETRY_MS = 2000L

    @Volatile private var disabledDeeplKey: String? = null
    @Volatile private var myMemoryBlockedUntil = 0L

    internal fun deeplTarget(code: String): String = when (code) {
        "en" -> "EN-US"
        "pt" -> "PT-PT"
        else -> code.uppercase()
    }

    private val deeplSources = setOf(
        "ar", "bg", "cs", "da", "de", "el", "en", "es", "et", "fi", "fr", "hu", "id", "it", "ja", "ko",
        "lt", "lv", "nb", "nl", "pl", "pt", "ro", "ru", "sk", "sl", "sv", "tr", "uk", "zh"
    )

    internal fun deeplHost(key: String): String =
        if (key.endsWith(":fx")) "https://api-free.deepl.com" else "https://api.deepl.com"

    private suspend fun deepl(lines: List<String>, src: String, target: String, key: String): List<String>? {
        val nonBlank = lines.indices.filter { lines[it].isNotBlank() }
        if (nonBlank.isEmpty()) return lines
        val payload = JSONObject()
            .put("text", JSONArray(nonBlank.map { lines[it] }))
            .put("target_lang", deeplTarget(target))
        if (src in deeplSources) payload.put("source_lang", src.uppercase())
        val (resp, err) = Net.postJsonDetailed(
            deeplHost(key) + "/v2/translate",
            payload.toString(),
            mapOf("Authorization" to "DeepL-Auth-Key $key")
        )
        if (resp == null) {
            when (err) {
                "HTTP 403" -> { disabledDeeplKey = key; lastFail = L10n.t(R.string.reason_key_rejected) }
                "HTTP 456" -> { disabledDeeplKey = key; lastFail = L10n.t(R.string.reason_quota_used) }
                else -> lastFail = err
            }
            return null
        }
        val arr = runCatching { JSONObject(resp).getJSONArray("translations") }.getOrNull()
        if (arr == null || arr.length() != nonBlank.size) { lastFail = "parse"; return null }
        val out = lines.toMutableList()
        nonBlank.forEachIndexed { k, i -> out[i] = arr.getJSONObject(k).optString("text") }
        return out
    }

    /**
     * detects a provider echoing the input back instead of translating.
     * true when most content lines come back identical, or the batch still reads
     * as the source language. names and numbers are ignored.
     */
    private fun isEcho(input: List<String>, output: List<String>, src: String, targetLang: String): Boolean {
        if (src == targetLang || input.size != output.size) return false
        var comparable = 0
        var echoed = 0
        for (i in input.indices) {
            val a = input[i].trim()
            val b = output[i].trim()
            if (a.count { it.isLetter() } < 4) continue // skip names/numbers
            comparable++
            if (a.equals(b, ignoreCase = true)) echoed++
        }
        if (comparable >= 2 && echoed >= (comparable + 1) / 2) return true // majority echoed
        // batch still reads as source language
        val joined = output.joinToString(" ")
        if (joined.length >= 40) {
            val detected = LangDetect.detect(joined)
            if (detected != null && detected == src && detected != targetLang) return true
        }
        return false
    }

    private fun normalizeLang(lang: String): String = when (val l = lang.lowercase()) {
        "en", "eng", "english" -> "en"
        "ja", "jp", "jpn", "japanese" -> "ja"
        "zh", "cn", "chi", "chinese" -> "zh"
        "ko", "kr", "kor", "korean" -> "ko"
        "de", "ger", "german" -> "de"
        "es", "spa", "spanish" -> "es"
        "fr", "fre", "french" -> "fr"
        "it", "ita", "italian" -> "it"
        "pt", "por", "portuguese" -> "pt"
        "ru", "rus", "russian" -> "ru"
        "ar", "ara", "arabic" -> "ar"
        "nl", "dut", "dutch" -> "nl"
        "pl", "pol", "polish" -> "pl"
        "id", "ind", "indonesian" -> "id"
        "tr", "tur", "turkish" -> "tr"
        // unknown 2-letter code passes through, defaulting to en would use the wrong source
        else -> if (l.length == 2) l else "en"
    }

    /**
     * google gtx endpoint, no key needed.
     * response: [[[translation, original, ...], ...], null, "src", ...]
     */
    private suspend fun googleGtx(text: String, src: String, target: String): String? {
        val out = StringBuilder()
        for (chunk in chunkBySep(text, 3000)) {
            val enc = java.net.URLEncoder.encode(chunk, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single" +
                "?client=gtx&sl=$src&tl=$target&dt=t&q=$enc"
            val (body, err) = Net.getStringDetailed(url)
            if (body == null) { lastFail = err; return null }
            val segments = runCatching { JSONArray(body).getJSONArray(0) }.getOrNull()
                ?: run { lastFail = "parse"; return null }
            if (out.isNotEmpty()) out.append(SEP) // separator between chunks
            for (i in 0 until segments.length()) {
                val seg = segments.optJSONArray(i) ?: continue
                out.append(seg.optString(0))
            }
        }
        return out.toString().ifBlank { null }
    }

    /**
     * google clients5 endpoint. same engine as gtx but a separate quota pool,
     * so it survives when gtx starts 429ing mid-file.
     * response: ["translated text"]
     */
    private suspend fun googleDict(text: String, src: String, target: String): String? {
        val out = StringBuilder()
        for (chunk in chunkBySep(text, 2500)) {
            val enc = java.net.URLEncoder.encode(chunk, "UTF-8")
            val url = "https://clients5.google.com/translate_a/t" +
                "?client=dict-chrome-ex&sl=$src&tl=$target&q=$enc"
            val (body, err) = Net.getStringDetailed(url)
            if (body == null) { lastFail = err; return null }
            // usually ["text"], but some inputs yield [["text","src"]]
            val t = runCatching {
                when (val first = JSONArray(body).opt(0)) {
                    is String -> first
                    is JSONArray -> first.optString(0)
                    else -> null
                }
            }.getOrNull()
            if (t.isNullOrBlank()) { lastFail = "parse"; return null }
            if (out.isNotEmpty()) out.append(SEP) // separator between chunks
            out.append(t)
        }
        return out.toString().ifBlank { null }
    }

    private suspend fun myMemoryBatch(lines: List<String>, src: String, target: String): List<String>? {
        // mymemory caps at ~500 bytes, go line by line
        val out = mutableListOf<String>()
        for (line in lines) {
            if (line.isBlank()) { out += line; continue }
            // long line goes in pieces so nothing gets truncated
            val sb = StringBuilder()
            for (piece in line.chunked(490)) {
                val enc = java.net.URLEncoder.encode(piece, "UTF-8")
                val (resp, err) = Net.getStringDetailed(
                    "https://api.mymemory.translated.net/get?q=$enc&langpair=$src|$target"
                )
                if (resp == null) {
                    if (err == "HTTP 429") blockMyMemoryForToday()
                    lastFail = err
                    return null
                }
                val t = runCatching {
                    JSONObject(resp).getJSONObject("responseData").optString("translatedText")
                }.getOrNull() ?: run { lastFail = "parse"; return null }
                if (t.contains("MYMEMORY WARNING", true)) {
                    blockMyMemoryForToday()
                    lastFail = L10n.t(R.string.reason_quota_used)
                    return null
                }
                sb.append(t)
            }
            out += sb.toString()
        }
        return out
    }

    private const val ON_DEVICE_MODEL_TIMEOUT_MS = 5 * 60_000L
    private const val ON_DEVICE_BATCH_TIMEOUT_MS = 60_000L

    private val onDeviceClients = java.util.concurrent.ConcurrentHashMap<String, com.google.mlkit.nl.translate.Translator>()
    private val onDeviceReady = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    private suspend fun <T> com.google.android.gms.tasks.Task<T>.await(): T =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            addOnSuccessListener { if (cont.isActive) cont.resume(it) {} }
            addOnFailureListener { if (cont.isActive) cont.resumeWith(Result.failure(it)) }
        }

    private suspend fun onDevice(
        lines: List<String>,
        src: String,
        target: String,
        onLog: suspend (String) -> Unit
    ): List<String>? {
        val from = com.google.mlkit.nl.translate.TranslateLanguage.fromLanguageTag(src)
        val to = com.google.mlkit.nl.translate.TranslateLanguage.fromLanguageTag(target)
        if (from == null || to == null) { lastFail = "unsupported"; return null }
        val key = "$from>$to"
        val translator = onDeviceClients.getOrPut(key) {
            com.google.mlkit.nl.translate.Translation.getClient(
                com.google.mlkit.nl.translate.TranslatorOptions.Builder()
                    .setSourceLanguage(from)
                    .setTargetLanguage(to)
                    .build()
            )
        }
        if (key !in onDeviceReady) {
            onLog(L10n.t(R.string.log_ondevice_model))
            kotlinx.coroutines.withTimeoutOrNull(ON_DEVICE_MODEL_TIMEOUT_MS) { translator.downloadModelIfNeeded().await() }
                ?: run { lastFail = "model download timed out"; return null }
            onDeviceReady += key
        }
        return kotlinx.coroutines.withTimeoutOrNull(ON_DEVICE_BATCH_TIMEOUT_MS) {
            lines.map { line -> if (line.isBlank()) line else translator.translate(line).await() }
        } ?: run { lastFail = "timed out"; null }
    }

    private fun blockMyMemoryForToday() {
        val day = 24L * 60 * 60 * 1000
        myMemoryBlockedUntil = (System.currentTimeMillis() / day + 1) * day
    }
}
