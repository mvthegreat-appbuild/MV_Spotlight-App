package com.example.data.repository

import android.content.Context
import com.example.data.model.PicksResponse
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request

enum class DataSource {
    REMOTE,
    OFFLINE_CACHE,
    BUNDLED_SNAPSHOT,
}

sealed interface PicksFetchResult {
    data class Success(
        val data: PicksResponse,
        val source: DataSource,
    ) : PicksFetchResult

    data class Error(
        val message: String,
    ) : PicksFetchResult
}

interface PicksDataSource {
    suspend fun fetchPicks(): PicksFetchResult
}

class PicksRepository(
    context: Context,
    private val client: OkHttpClient = defaultClient(),
    private val scraper: MoneycontrolSpotlightScraper = MoneycontrolSpotlightScraper(client),
) : PicksDataSource {

    private val appContext = context.applicationContext
    private val cacheFile = File(appContext.filesDir, CACHE_FILENAME)
    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()
    private val adapter = moshi.adapter(PicksResponse::class.java)

    override suspend fun fetchPicks(): PicksFetchResult = withContext(Dispatchers.IO) {
        val remoteJson = fetchRemoteJson()
        val remoteParsed = remoteJson?.let(::parseJson)?.takeIf { it.picks.isNotEmpty() }

        // If our own repo JSON is fresh (updated within 12 hours) and has broker info, use it immediately.
        if (remoteParsed != null && isFresh(remoteParsed) && hasBrokerInfo(remoteParsed)) {
            writeCache(remoteJson)
            return@withContext PicksFetchResult.Success(remoteParsed, DataSource.REMOTE)
        }

        // Otherwise scrape Moneycontrol Trade Spotlight directly on-device so the app
        // stays completely independent and never fails if a remote repo workflow lags.
        val scraped = scraper.scrapeLatestPicks()
        if (scraped != null && scraped.picks.isNotEmpty()) {
            val basePicks = (remoteParsed?.picks
                ?: readCache()?.let(::parseJson)?.picks
                ?: readBundledAsset()?.let(::parseJson)?.picks
                ?: emptyList())
                .filter { !it.broker.isNullOrBlank() }
            val merged = mergePicks(scraped, basePicks)
            writeCache(adapter.toJson(merged))
            return@withContext PicksFetchResult.Success(merged, DataSource.REMOTE)
        }

        if (remoteParsed != null && remoteJson != null) {
            writeCache(remoteJson)
            return@withContext PicksFetchResult.Success(remoteParsed, DataSource.REMOTE)
        }

        val cachedJson = readCache()
        if (cachedJson != null) {
            val parsed = parseJson(cachedJson)
            if (parsed != null) {
                return@withContext PicksFetchResult.Success(parsed, DataSource.OFFLINE_CACHE)
            }
        }

        val bundledJson = readBundledAsset()
        if (bundledJson != null) {
            val parsed = parseJson(bundledJson)
            if (parsed != null) {
                return@withContext PicksFetchResult.Success(parsed, DataSource.BUNDLED_SNAPSHOT)
            }
        }

        PicksFetchResult.Error("Unable to load picks. Check internet connection and try again.")
    }

    private fun hasBrokerInfo(response: PicksResponse): Boolean {
        return response.picks.any { !it.broker.isNullOrBlank() }
    }

    private fun isFresh(response: PicksResponse, nowMillis: Long = System.currentTimeMillis()): Boolean {
        val updatedMillis = parseIsoMillis(response.updated) ?: return false
        return (nowMillis - updatedMillis) in 0L..FRESHNESS_WINDOW_MS
    }

    private fun parseIsoMillis(isoString: String): Long? {
        val normalized = Regex("""\.(\d{3})\d+""").replace(isoString) { ".${it.groupValues[1]}" }
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
        )
        for (pattern in patterns) {
            try {
                val sdf = java.text.SimpleDateFormat(pattern, java.util.Locale.US)
                if (pattern.endsWith("'Z'")) {
                    sdf.timeZone = java.util.TimeZone.getTimeZone("UTC")
                }
                val parsed = sdf.parse(normalized)
                if (parsed != null) return parsed.time
            } catch (_: Exception) {
                // Try next pattern
            }
        }
        return null
    }

    private fun mergePicks(
        scraped: PicksResponse,
        existingPicks: List<com.example.data.model.StockPick>,
    ): PicksResponse {
        val cutoffMillis = System.currentTimeMillis() - scraped.days * 86_400_000L
        val cutoffDate = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date(cutoffMillis))

        val map = LinkedHashMap<String, com.example.data.model.StockPick>()
        for (pick in existingPicks) {
            if (pick.date >= cutoffDate) {
                val key = "${pick.stock.trim().lowercase(java.util.Locale.US)}|${pick.call.uppercase(java.util.Locale.US)}|${pick.date}"
                map[key] = pick
            }
        }
        for (pick in scraped.picks) {
            if (pick.date >= cutoffDate) {
                val key = "${pick.stock.trim().lowercase(java.util.Locale.US)}|${pick.call.uppercase(java.util.Locale.US)}|${pick.date}"
                val prev = map[key]
                map[key] = if (pick.broker.isNullOrBlank() && prev != null && !prev.broker.isNullOrBlank()) {
                    pick.copy(broker = prev.broker)
                } else {
                    pick
                }
            }
        }
        val sorted = map.values.sortedWith(
            compareByDescending<com.example.data.model.StockPick> { it.date }.thenBy { it.stock },
        )
        val articles = sorted.mapNotNull { it.link.takeIf(String::isNotBlank) }.toSet().size
        return PicksResponse(
            updated = scraped.updated,
            days = scraped.days,
            articles = articles,
            picks = sorted,
        )
    }

    private fun fetchRemoteJson(): String? {
        return try {
            val url = "$PICKS_JSON_URL?t=${System.currentTimeMillis()}"
            val request = Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .header("Accept", "application/json")
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body?.string()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseJson(raw: String): PicksResponse? {
        return try {
            adapter.fromJson(raw)
        } catch (_: Exception) {
            null
        }
    }

    private fun writeCache(raw: String) {
        try {
            cacheFile.writeText(raw, Charsets.UTF_8)
        } catch (_: Exception) {
            // Non-fatal cache write failure
        }
    }

    private fun readCache(): String? {
        return try {
            if (cacheFile.exists()) cacheFile.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    private fun readBundledAsset(): String? {
        return try {
            appContext.assets.open(BUNDLED_ASSET_NAME).bufferedReader(Charsets.UTF_8).use {
                it.readText()
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val PICKS_JSON_URL =
            "https://raw.githubusercontent.com/mvthegreat-appbuild/MV_Spotlight/main/picks.json"
        private const val CACHE_FILENAME = "picks_cache_v2.json"
        private const val BUNDLED_ASSET_NAME = "picks.json"
        private const val FRESHNESS_WINDOW_MS = 12L * 60L * 60L * 1000L

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
