package com.example.data.repository

import com.example.data.model.PicksResponse
import com.example.data.model.StockPick
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Self-contained on-device scraper that discovers and parses Moneycontrol
 * "Trade Spotlight" articles directly, so the app never depends on any other
 * external app or repository.
 */
class MoneycontrolSpotlightScraper(
    private val client: OkHttpClient,
) {

    suspend fun scrapeLatestPicks(nowMillis: Long = System.currentTimeMillis()): PicksResponse? =
        withContext(Dispatchers.IO) {
            val urls = discoverArticleUrls()
            if (urls.isEmpty()) return@withContext null

            val semaphore = Semaphore(MAX_CONCURRENT_ARTICLES)
            val articlePicks = coroutineScope {
                urls.map { url ->
                    async {
                        semaphore.withPermit {
                            val html = fetchText(url) ?: return@withPermit emptyList()
                            parseArticleHtml(html, url, nowMillis)
                        }
                    }
                }.awaitAll().flatten()
            }

            if (articlePicks.isEmpty()) return@withContext null

            val cutoffDate = formatUtcDate(nowMillis - LOOKBACK_DAYS * MILLIS_PER_DAY)
            val deduped = LinkedHashMap<String, StockPick>()
            for (pick in articlePicks) {
                if (pick.date < cutoffDate) continue
                val key = "${pick.stock.trim().lowercase(Locale.US)}|${pick.call.uppercase(Locale.US)}|${pick.date}"
                deduped[key] = pick
            }

            val sortedPicks = deduped.values.sortedWith(
                compareByDescending<StockPick> { it.date }.thenBy { it.stock },
            )
            if (sortedPicks.isEmpty()) return@withContext null

            val uniqueArticles = sortedPicks.mapNotNull { it.link.takeIf(String::isNotBlank) }.toSet().size
            PicksResponse(
                updated = formatUtcIso(nowMillis),
                days = LOOKBACK_DAYS,
                articles = uniqueArticles,
                picks = sortedPicks,
            )
        }

    private fun discoverArticleUrls(): List<String> {
        val seen = LinkedHashSet<String>()
        for (sourceUrl in DISCOVERY_URLS) {
            val body = fetchText(sourceUrl) ?: continue
            ARTICLE_URL_REGEX.findAll(body).forEach { match ->
                val clean = match.value.substringBefore('?').trim()
                seen.add(clean)
            }
            if (seen.size >= MAX_ARTICLES) break
        }
        return seen.take(MAX_ARTICLES)
    }

    private fun fetchText(url: String): String? {
        return try {
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-IN,en;q=0.9")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val LOOKBACK_DAYS = 10
        private const val MAX_ARTICLES = 12
        private const val MAX_CONCURRENT_ARTICLES = 4
        private const val MILLIS_PER_DAY = 86_400_000L

        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

        private val DISCOVERY_URLS = listOf(
            "https://www.moneycontrol.com/news/tags/trade-spotlight.html",
            "https://www.moneycontrol.com/rss/marketsnews.xml",
            "https://www.moneycontrol.com/news/business/markets/",
        )

        private val ARTICLE_URL_REGEX = Regex(
            """https?://www\.moneycontrol\.com/news/[a-z0-9\-/]*trade-spotlight[a-z0-9\-/]*\.html""",
            RegexOption.IGNORE_CASE,
        )

        private val HEADER_REGEX = Regex(
            """^([A-Za-z][A-Za-z0-9&.\- ]{1,55}?)[ \t]*(?:\||\(|\-|:)[ \t]*CMP[ \t]*[:\-]?[ \t]*(?:Rs\.?|₹)?[ \t]*(\d[\d,]*(?:\.\d+)?)\)?""",
            setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE),
        )

        private val CALL_REGEX = Regex(
            """(?:Strategy|Action|Call|Recommendation|View)\s*[:\-]\s*(Buy|Sell)\b|\b(Buy|Sell)\s+(?:call|rating|recommendation)\b""",
            RegexOption.IGNORE_CASE,
        )

        private val TARGET_LINE_REGEX = Regex(
            """(?:Targets?|Target\s*Price)\s*[:\-]\s*([^\n.;|]{1,80})""",
            RegexOption.IGNORE_CASE,
        )

        private val TARGET_PROSE_REGEX = Regex(
            """targets?\s+(?:of|at)?\s*(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?)(?:\s*(?:,|/|and|-|to)\s*(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?))?""",
            RegexOption.IGNORE_CASE,
        )

        private val STOP_LOSS_REGEX = Regex(
            """(?:Stop[\s\-]*Loss|SL)\s*[:\-]?\s*(?:of|at)?\s*(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?)""",
            RegexOption.IGNORE_CASE,
        )

        private val NUMBER_REGEX = Regex("""(?:Rs\.?|₹)?\s*(\d[\d,]*(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

        private val PERIOD_LABEL_REGEX = Regex(
            """(?:Time\s*frame|Horizon|Period|Duration)\s*[:\-]\s*([A-Za-z0-9 \-]{3,32})""",
            RegexOption.IGNORE_CASE,
        )

        private val PERIOD_NUMERIC_REGEX = Regex(
            """\b(\d+(?:\s*-\s*\d+)?\s+(?:trading\s+)?(?:sessions?|days?|weeks?|months?))\b""",
            RegexOption.IGNORE_CASE,
        )

        private val PERIOD_KEYWORD_REGEX = Regex(
            """\b(Swing|Long-term|Short-term|Positional|Intraday|MOSt Overnight)\b""",
            RegexOption.IGNORE_CASE,
        )

        private val KNOWN_BROKERS = listOf(
            "Axis Direct",
            "Teji Mandi",
            "Angel One",
            "Choice Broking",
            "Motilal Oswal",
            "HDFC Securities",
            "ICICI Direct",
            "ICICI Securities",
            "Kotak Securities",
            "Kotak Neo",
            "Anand Rathi",
            "Prabhudas Lilladher",
            "JM Financial Services",
            "JM Financial",
            "Mirae Asset ShareKhan",
            "Sharekhan",
            "Religare Broking",
            "LKP Securities",
            "Nirmal Bang",
            "Bonanza Portfolio",
            "Bonanza",
            "Mehta Equities",
            "Samco Securities",
            "Geojit Financial Services",
            "Geojit",
            "GEPL Capital",
            "Ventura Securities",
            "StoxBox",
            "SBI Securities",
            "Centrum Broking",
            "Renaissance",
            "Jainam",
            "Waves Strategy Advisors",
            "Master Capital",
            "Ashika Stock Broking",
            "KRChoksey",
            "Bajaj Broking",
            "Indsec Securities",
            "Yes Securities",
            "Emkay Global",
            "Nuvama",
            "IIFL Securities",
            "5paisa",
            "Asit C Mehta",
        )

        fun parseArticleHtml(
            rawHtml: String,
            url: String,
            nowMillis: Long = System.currentTimeMillis(),
        ): List<StockPick> {
            val title = extractTitle(rawHtml)
            val dateStr = extractDate(rawHtml, nowMillis)
            val text = stripHtml(rawHtml)
            val matches = HEADER_REGEX.findAll(text).toList()
            if (matches.isEmpty()) return emptyList()

            val picks = mutableListOf<StockPick>()
            for (index in matches.indices) {
                val m = matches[index]
                val stock = m.groupValues[1].replace(Regex("""\s+"""), " ").trim(' ', '|', ':', '-')
                if (stock.length < 2 || stock.length > 60) continue
                val cmp = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: continue
                if (cmp <= 0.0) continue

                val start = m.range.last + 1
                val end = if (index + 1 < matches.size) {
                    matches[index + 1].range.first
                } else {
                    minOf(text.length, start + 1800)
                }
                if (start >= end) continue
                val block = text.substring(start, end)

                val call = detectCall(block)
                val targets = detectTargets(block)
                val stopLoss = detectStopLoss(block)
                if (targets.isEmpty() && stopLoss == null) continue

                picks.add(
                    StockPick(
                        stock = stock,
                        cmp = cmp,
                        call = call,
                        targets = targets,
                        stopLoss = stopLoss,
                        period = detectPeriod(block),
                        broker = detectBroker(block),
                        date = dateStr,
                        link = url,
                        title = title,
                    ),
                )
            }
            return picks
        }

        private fun detectCall(block: String): String {
            val m = CALL_REGEX.find(block)
            if (m != null) {
                val value = (m.groupValues[1].ifEmpty { m.groupValues[2] }).uppercase(Locale.US)
                return if (value == "SELL") "SELL" else "BUY"
            }
            val head = block.take(260)
            val hasSell = Regex("""\bsell\b""", RegexOption.IGNORE_CASE).containsMatchIn(head)
            val hasBuy = Regex("""\bbuy\b""", RegexOption.IGNORE_CASE).containsMatchIn(head)
            return if (hasSell && !hasBuy) "SELL" else "BUY"
        }

        private fun detectTargets(block: String): List<Double> {
            TARGET_LINE_REGEX.find(block)?.let { m ->
                val nums = extractNumbers(m.groupValues[1])
                if (nums.isNotEmpty()) return nums
            }
            TARGET_PROSE_REGEX.find(block)?.let { m ->
                val nums = listOfNotNull(
                    m.groupValues.getOrNull(1)?.takeIf(String::isNotBlank)?.replace(",", "")?.toDoubleOrNull(),
                    m.groupValues.getOrNull(2)?.takeIf(String::isNotBlank)?.replace(",", "")?.toDoubleOrNull(),
                ).filter { it > 0.0 }
                if (nums.isNotEmpty()) return nums
            }
            return emptyList()
        }

        private fun detectStopLoss(block: String): Double? {
            return STOP_LOSS_REGEX.find(block)
                ?.groupValues?.getOrNull(1)
                ?.replace(",", "")
                ?.toDoubleOrNull()
                ?.takeIf { it > 0.0 }
        }

        private fun extractNumbers(text: String): List<Double> {
            return NUMBER_REGEX.findAll(text)
                .mapNotNull { it.groupValues[1].replace(",", "").toDoubleOrNull() }
                .filter { it > 0.0 }
                .toList()
        }

        private fun detectBroker(block: String): String? {
            val lower = block.lowercase(Locale.US)
            KNOWN_BROKERS.firstOrNull { lower.contains(it.lowercase(Locale.US)) }?.let { return it }
            val fallback = Regex(
                """(?:analyst|research|broker|view)\s*(?:at|by|:)\s*([A-Z][A-Za-z0-9 &.\-]{2,35})""",
            ).find(block)
            return fallback?.groupValues?.getOrNull(1)?.trim(' ', '.', ',', ';', ':')
        }

        private fun detectPeriod(block: String): String? {
            PERIOD_LABEL_REGEX.find(block)?.let {
                return it.groupValues[1].trim(' ', '.', ',', ';')
            }
            PERIOD_NUMERIC_REGEX.find(block)?.let {
                return it.groupValues[1].trim()
            }
            PERIOD_KEYWORD_REGEX.find(block)?.let {
                return it.groupValues[1].trim()
            }
            return null
        }

        private fun extractTitle(rawHtml: String): String {
            Regex(
                """<meta[^>]+property=["']og:title["'][^>]+content=["']([^"']+)["']""",
                RegexOption.IGNORE_CASE,
            ).find(rawHtml)?.let {
                return decodeHtmlEntities(it.groupValues[1]).trim()
            }
            Regex("""<h1[^>]*>(.*?)</h1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                .find(rawHtml)?.let {
                    return decodeHtmlEntities(it.groupValues[1].replace(Regex("""<[^>]+>"""), " "))
                        .replace(Regex("""\s+"""), " ")
                        .trim()
                }
            return "Trade Spotlight"
        }

        private fun extractDate(rawHtml: String, nowMillis: Long): String {
            val patterns = listOf(
                Regex(""""datePublished"\s*:\s*"(\d{4}-\d{2}-\d{2})""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+property=["']article:published_time["'][^>]+content=["'](\d{4}-\d{2}-\d{2})""", RegexOption.IGNORE_CASE),
                Regex("""<meta[^>]+name=["']publish-date["'][^>]+content=["'](\d{4}-\d{2}-\d{2})""", RegexOption.IGNORE_CASE),
            )
            for (pat in patterns) {
                pat.find(rawHtml)?.let { return it.groupValues[1] }
            }
            return formatUtcDate(nowMillis)
        }

        private fun stripHtml(rawHtml: String): String {
            var cleaned = rawHtml.replace(
                Regex("""<(script|style|noscript)[^>]*>.*?</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)),
                " ",
            )
            cleaned = cleaned.replace(
                Regex("""</(p|div|h[1-6]|li|tr|br)\s*>""", RegexOption.IGNORE_CASE),
                "\n",
            )
            cleaned = cleaned.replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            cleaned = cleaned.replace(Regex("""<[^>]+>"""), " ")
            cleaned = decodeHtmlEntities(cleaned)
            return cleaned.lines()
                .map { it.replace(Regex("""\s+"""), " ").trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n")
        }

        private fun decodeHtmlEntities(input: String): String {
            return input
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&apos;", "'")
                .replace("&nbsp;", " ")
                .replace("&#8377;", "₹")
                .replace("&#x20B9;", "₹")
                .replace(Regex("""&#(\d+);""")) { m ->
                    m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
                }
        }

        private fun formatUtcDate(millis: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(millis))
        }

        private fun formatUtcIso(millis: Long): String {
            return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.format(Date(millis))
        }
    }
}
