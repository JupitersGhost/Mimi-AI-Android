package com.chirasu.mimiai.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class SearchResult(
    val title: String,
    val url: String,
    val snippet: String,
)

data class SearchResponse(
    val query: String,
    val answer: String? = null,
    val results: List<SearchResult> = emptyList(),
)

/**
 * Client for a self-hosted SearXNG instance.
 *
 * SearXNG ships with JSON output DISABLED — only `html` is in `search.formats`, so `?format=json`
 * returns 403 until settings.yml is changed. That's the single most likely failure here, so it is
 * detected and reported explicitly rather than surfacing as a generic HTTP error.
 */
class SearxngClient(private val client: OkHttpClient) {

    /**
     * SearXNG snippets carry engine markup (`<span class="highlight">`) and HTML entities.
     * Left in, the model reads tags aloud as if they were content and they waste context.
     */
    private fun clean(raw: String): String = raw
        .replace(Regex("<[^>]*>"), " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun normalise(baseUrl: String): String {
        val trimmed = baseUrl.trim().removeSuffix("/")
        return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) trimmed
        else "http://$trimmed"
    }

    // `language=auto` is not a valid API value for SearXNG (the UI concept doesn't map to the
    // endpoint) and made it return zero results. "all" is the correct don't-filter value.
    private fun endpoint(baseUrl: String, query: String) =
        "${normalise(baseUrl)}/search?q=${URLEncoder.encode(query, "UTF-8")}" +
            "&format=json&safesearch=0&language=all"

    /**
     * Conversational padding ("as of today's date") is prose, not a query, and general engines
     * return nothing for it. Used for the retry when the literal phrasing finds nothing.
     */
    private fun simplify(query: String): String {
        var q = query.lowercase()
        listOf(
            "as of today's date", "as of todays date", "as of today", "as of right now",
            "as of now", "right now", "can you", "could you", "please", "for me",
            "i want to know", "i'd like to know", "tell me", "let me know",
            "what are the", "what is the", "coming out from", "coming out",
        ).forEach { q = q.replace(it, " ") }
        q = q.replace(Regex("[^\\p{L}\\p{N}\\s.+#-]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        // Long natural-language strings do badly; keep it to the load-bearing words.
        val words = q.split(" ").filter { it.length > 1 }
        return words.take(8).joinToString(" ")
    }

    suspend fun search(
        baseUrl: String,
        query: String,
        limit: Int,
        snippetChars: Int,
    ): SearchResponse = withContext(Dispatchers.IO) {
        val first = searchOnce(baseUrl, query, limit, snippetChars)
        if (first.results.isNotEmpty()) return@withContext first
        // Retry once with the padding stripped before reporting "nothing found".
        val simplified = simplify(query)
        if (simplified.isBlank() || simplified.equals(query.trim(), ignoreCase = true)) {
            return@withContext first
        }
        val second = searchOnce(baseUrl, simplified, limit, snippetChars)
        if (second.results.isNotEmpty()) second.copy(query = "$query → $simplified") else first
    }

    private suspend fun searchOnce(
        baseUrl: String,
        query: String,
        limit: Int,
        snippetChars: Int,
    ): SearchResponse = withContext(Dispatchers.IO) {
        if (baseUrl.isBlank()) error("No SearXNG URL configured")
        val req = Request.Builder()
            .url(endpoint(baseUrl, query))
            // SearXNG's bot detection rejects requests with no/!browser-ish UA on some configs.
            .header("Accept", "application/json")
            .header("User-Agent", "Mimi-AI/1.0")
            .get()
            .build()

        client.newBuilder().callTimeout(20, TimeUnit.SECONDS).build().newCall(req).execute().use { resp ->
            if (resp.code == 403) {
                error("SearXNG refused JSON (403). Add `json` under search.formats in settings.yml, and check server.limiter.")
            }
            if (!resp.isSuccessful) error("SearXNG HTTP ${resp.code}")
            val body = resp.body?.string().orEmpty()
            if (body.trimStart().startsWith("<")) {
                error("SearXNG returned HTML instead of JSON. Enable `json` in search.formats.")
            }
            runCatching {
                val u = java.net.URI(normalise(baseUrl))
                val h = u.host.orEmpty()
                if (TailnetGuard.isTailnetHost(h)) {
                    val p = if (u.port > 0) u.port else 80
                    TailnetGuard.recordReachable("$h:$p")
                }
            }
            val root = JSONObject(body)

            val answer = root.optJSONArray("answers")
                ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } } }
                ?.firstOrNull()

            val arr = root.optJSONArray("results")
            val out = mutableListOf<SearchResult>()
            val seenUrls = mutableSetOf<String>()
            val seenHosts = mutableMapOf<String, Int>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    if (out.size >= limit) break
                    val o = arr.optJSONObject(i) ?: continue
                    val url = o.optStringOrEmpty("url").trim()
                    val title = clean(o.optStringOrEmpty("title"))
                    if (url.isBlank() || title.isBlank()) continue
                    if (!seenUrls.add(url)) continue
                    // Cap per-domain so one site can't fill every slot of a tight context budget.
                    val host = runCatching { java.net.URI(url).host.orEmpty() }.getOrDefault("")
                    val used = seenHosts[host] ?: 0
                    if (host.isNotBlank() && used >= 2) continue
                    seenHosts[host] = used + 1

                    out += SearchResult(
                        title.take(120),
                        url,
                        clean(o.optStringOrEmpty("content")).take(snippetChars),
                    )
                }
            }
            SearchResponse(query, answer?.let { clean(it) }, out)
        }
    }

    /** Human-readable diagnostic for the Settings "Test" button. */
    suspend fun test(baseUrl: String): String = runCatching {
        val r = search(baseUrl, "hello world", limit = 3, snippetChars = 80)
        if (r.results.isEmpty()) "Reachable, but returned no results — check which engines are enabled."
        else "✓ Connected • ${r.results.size} results • top: ${r.results.first().title.take(60)}"
    }.getOrElse { "✕ ${it.message ?: "Unreachable"}" }
}
