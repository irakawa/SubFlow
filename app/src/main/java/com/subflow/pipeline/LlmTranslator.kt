package com.subflow.pipeline

import com.subflow.data.ApiKeys
import com.subflow.models.LangCatalog
import com.subflow.utils.Net
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal object LlmTranslator {

    const val CHUNK_BATCHES = 4

    data class Endpoint(
        val name: String,
        val url: String,
        val models: List<String>,
        val headers: Map<String, String>,
        val minIntervalMs: Long
    )

    data class Chunk(val lines: List<String>, val flagged: Map<Int, String>, val provider: String)

    private const val GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions"
    private val GEMINI_MODELS = listOf("gemini-3.5-flash-lite", "gemini-flash-lite-latest")
    private const val POLLINATIONS_URL = "https://text.pollinations.ai/openai"
    private const val POLLINATIONS_MODEL = "openai-fast"

    private val softIssues = setOf("honorific lost", "profanity was softened or dropped")

    private val lastCallAt = ConcurrentHashMap<String, Long>()
    private val blockedUntil = ConcurrentHashMap<String, Long>()

    fun endpoints(): List<Endpoint> {
        val now = System.currentTimeMillis()
        return buildList {
            ApiKeys.gemini.ifBlank { null }?.let {
                add(Endpoint("Gemini", GEMINI_URL, GEMINI_MODELS, mapOf("Authorization" to "Bearer $it"), 4_500L))
            }
            add(Endpoint("Pollinations", POLLINATIONS_URL, listOf(POLLINATIONS_MODEL), emptyMap(), 46_000L))
        }.filter { (blockedUntil[it.name] ?: 0L) <= now }
    }

    fun available(): Boolean = endpoints().isNotEmpty()

    internal fun systemPrompt(sourceLang: String, targetLang: String): String {
        val source = LangCatalog.englishNameOrCode(sourceLang)
        val target = LangCatalog.englishNameOrCode(targetLang)
        val turkish = if (targetLang != "tr") "" else """
- Turkish grammar must be flawless: correct case, possessive and plural suffixes, vowel harmony, apostrophe before suffixes on proper names (Walter'a, Hana-chan'ı), natural SOV order.
- Use "sen" for one person in casual talk and "siz" for a group or for respectful address (boss, stranger, police, elders). Decide from the scene, not from the English word "you".
- "God" is "Tanrı", never "Allah" (keep idioms like "inşallah" only if the source means them).
- A question particle "mı/mi" is only used for a real question; a name said in surprise is "Akaishi-san?!" or "Akaishi-san...", not "Akaishi-san mı?".
- Swear words keep their force: "shit" -> "siktir/hassiktir/bok", "fuck you" -> "siktir git", "what the hell" -> "ne halt/ne lan", "shut the hell up" -> "kapa çeneni lan", "son of a bitch" -> "orospu çocuğu", "bastard" -> "piç", "asshole" -> "göt herif", "smart-ass" -> "ukala".
- Japanese words left in English subtitles are translated by meaning ("baka" -> "aptal/salak", "kuso" -> "kahretsin/siktir", "nakama" -> "yoldaş"); only names and honorifics stay Japanese."""
        return """You are a professional $source-to-$target subtitle translator. The lines are fictional dialogue from a film or TV subtitle file; faithful translation of everything in them, including violence and swearing, is the job. Translate the numbered subtitle lines the way a skilled human subtitler would.
- Translate meaning, intent and tone, never word by word. Rebuild each sentence in natural $target; lines that continue one sentence across cues must read naturally together, but every line keeps its own content.
- Keep each character's voice, personality and emotion: casual stays casual, formal stays formal, rude stays rude, jokes stay jokes.
- No censorship. Profanity, insults, slang and sexual language keep exactly the same strength. Never soften, never mask with asterisks, never drop them, and never add profanity that is not in the source.
- Adapt idioms, jokes, puns and units so they land for a $target viewer (e.g. pounds to kilos).
- Keep names, honorifics (-san, -kun, -chan, -sama, -senpai, -sensei, -dono), HTML tags like <i>, and stutters ("W-what" becomes a stutter on the first letter of the translated word).
- Translate sound cues in [brackets] briefly. Keep a speaker label like "CHAD:" as the name.$turkish
- Output exactly one line per input line, in the same order, formatted "N. translation", and nothing else."""
    }

    internal fun userMessage(lines: List<String>, context: List<Pair<String, String>>): String = buildString {
        if (context.isNotEmpty()) {
            append("Previous lines, already translated, for context only:\n")
            context.forEach { (src, out) -> append("- ").append(src).append(" => ").append(out).append('\n') }
            append('\n')
        }
        append("Translate these lines:\n")
        lines.forEachIndexed { i, line -> append(i + 1).append(". ").append(line).append('\n') }
    }

    private val refusal = Regex("""(can['’]?t|cannot|unable to) (help|assist|comply)|I['’]m sorry""", RegexOption.IGNORE_CASE)

    private val numbered = Regex("""^\s*(\d+)[.)]\s?(.*)$""")

    internal fun parse(reply: String, count: Int): List<String>? {
        val found = HashMap<Int, String>()
        for (line in reply.lines()) {
            val m = numbered.find(line) ?: continue
            val n = m.groupValues[1].toIntOrNull() ?: continue
            if (n in 1..count && n !in found) found[n] = m.groupValues[2].trim()
        }
        if (found.size < count * MIN_COVERAGE) return null
        return (1..count).map { found[it].orEmpty() }
    }

    private const val MIN_COVERAGE = 0.8

    private val honorific = Regex("""\p{L}+-(san|kun|chan|sama|senpai|sensei|dono)\b""", RegexOption.IGNORE_CASE)
    private val tag = Regex("""</?[a-zA-Z][^>]*>""")
    private val englishWords = setOf(
        "the", "you", "and", "that", "what", "this", "have", "with", "your", "just", "know",
        "they", "will", "don't", "it's", "i'm", "about", "going", "want", "right", "there"
    )

    internal fun looksUntranslated(src: String, dst: String): Boolean =
        dst.isBlank() || (dst.equals(src, ignoreCase = true) &&
            src.lowercase().split(Regex("[^\\p{L}']+")).count { it in englishWords } >= 2)

    internal fun problems(source: List<String>, out: List<String>, sourceLang: String, targetLang: String): Map<Int, String> {
        val issues = HashMap<Int, String>()
        for (i in source.indices) {
            val src = source[i]
            val dst = out.getOrElse(i) { "" }
            if (src.isBlank()) continue
            when {
                dst.isBlank() -> issues[i] = "empty translation"
                sourceLang != targetLang && looksUntranslated(src, dst) -> issues[i] = "left untranslated"
                tag.findAll(src).count() != tag.findAll(dst).count() -> issues[i] = "formatting tags lost"
                honorific.findAll(src).any { h -> !dst.contains(h.groupValues[1], ignoreCase = true) } ->
                    issues[i] = "honorific lost"
                dst.length > src.length * 4 + 20 -> issues[i] = "much longer than the source"
                targetLang == "tr" &&
                    dst.lowercase().split(Regex("[^\\p{L}']+")).count { it in englishWords } >= 2 ->
                    issues[i] = "English words left in the line"
                targetLang == "tr" && SlangDictionary.looksSanitized(src, dst) ->
                    issues[i] = "profanity was softened or dropped"
            }
        }
        return issues
    }

    private val transient = setOf("HTTP 429", "HTTP 500", "HTTP 502", "HTTP 503", "HTTP 504", "SocketTimeoutException", "InterruptedIOException")

    private suspend fun call(endpoint: Endpoint, system: String, user: String): Pair<String?, String?> {
        var result: Pair<String?, String?> = null to null
        for (model in endpoint.models) {
            for (backoffMs in listOf(0L, 5_000L, 20_000L)) {
                if (backoffMs > 0) delay(backoffMs)
                result = call(endpoint, model, system, user)
                if (result.second !in transient) break
            }
            if (result.second != "HTTP 404") break
        }
        return result
    }

    private suspend fun call(endpoint: Endpoint, model: String, system: String, user: String): Pair<String?, String?> {
        val wait = (lastCallAt[endpoint.name] ?: 0L) + endpoint.minIntervalMs - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        lastCallAt[endpoint.name] = System.currentTimeMillis()
        val body = JSONObject()
            .put("model", model)
            .put("temperature", 0.3)
            .put(
                "messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user))
            )
            .toString()
        val req = Request.Builder().url(endpoint.url)
            .header("User-Agent", Net.USER_AGENT)
            .apply { endpoint.headers.forEach { (k, v) -> header(k, v) } }
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            Net.execute(req, callTimeoutSec = 180, httpClient = Net.slowClient) { resp ->
                if (!resp.isSuccessful) return@execute null to "HTTP ${resp.code}"
                val text = with(Net) { resp.bodyText() }
                val content = runCatching {
                    JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
                }.getOrNull()
                if (content.isNullOrBlank()) null to "empty reply" else content to null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null to e.javaClass.simpleName
        }
    }

    private fun block(endpoint: Endpoint, error: String?) {
        val pause = when (error) {
            "HTTP 400", "HTTP 401", "HTTP 403", "HTTP 404" -> 6 * 60 * 60_000L
            "HTTP 402", "HTTP 429" -> 10 * 60_000L
            else -> 2 * 60_000L
        }
        blockedUntil[endpoint.name] = System.currentTimeMillis() + pause
    }

    suspend fun translateChunk(
        lines: List<String>,
        context: List<Pair<String, String>>,
        sourceLang: String,
        targetLang: String,
        onLog: suspend (String) -> Unit
    ): Chunk? {
        val system = systemPrompt(sourceLang, targetLang)
        for (endpoint in endpoints()) {
            val (reply, error) = call(endpoint, system, userMessage(lines, context))
            if (reply == null) {
                block(endpoint, error)
                val hint = if (error == "HTTP 400" || error == "HTTP 401" || error == "HTTP 403") " (API key rejected?)" else ""
                onLog("${endpoint.name} · ${error ?: "?"}$hint")
                continue
            }
            val out = parse(reply, lines.size)?.toMutableList() ?: run {
                onLog("${endpoint.name} · " + if (refusal.containsMatchIn(reply)) "refused this part" else "line count mismatch")
                null
            } ?: continue
            if (targetLang != sourceLang && LangDetect.detect(out.joinToString("\n")).let { it != null && it != targetLang }) {
                onLog("${endpoint.name} · wrong output language")
                continue
            }
            var issues = problems(lines, out, sourceLang, targetLang)
            if (issues.isNotEmpty()) {
                val repairUser = buildString {
                    append("Your translation of these lines has problems. Retranslate only them, same numbering, format \"N. translation\".\n")
                    issues.toSortedMap().forEach { (i, why) ->
                        append(i + 1).append(". ").append(lines[i]).append("   [your line: ").append(out[i])
                            .append(" — problem: ").append(why).append("]\n")
                    }
                }
                val (fixReply, _) = call(endpoint, system, repairUser)
                if (fixReply != null) {
                    for (line in fixReply.lines()) {
                        val m = numbered.find(line) ?: continue
                        val i = (m.groupValues[1].toIntOrNull() ?: continue) - 1
                        if (i in issues.keys) out[i] = m.groupValues[2].trim()
                    }
                    issues = problems(lines, out, sourceLang, targetLang)
                }
            }
            return Chunk(out, issues.filterValues { it !in softIssues }, endpoint.name)
        }
        return null
    }
}
