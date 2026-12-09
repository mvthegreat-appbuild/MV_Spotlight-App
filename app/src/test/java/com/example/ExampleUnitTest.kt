package com.example

import com.example.data.model.LiveQuote
import com.example.data.model.PickFormatters
import com.example.data.model.PickStatus
import com.example.data.model.PicksResponse
import com.example.data.model.StockPick
import com.example.data.repository.DataSource
import com.example.data.repository.LiveQuoteDataSource
import com.example.data.repository.LiveQuoteRepository
import com.example.data.repository.PicksDataSource
import com.example.data.repository.PicksFetchResult
import com.example.ui.CallFilter
import com.example.ui.TradeSpotlightViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ExampleUnitTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `computeMetrics matches reference RATNAVEER calculation`() {
        val pick = StockPick(
            stock = "RATNAVEER",
            cmp = 395.0,
            call = "BUY",
            targets = listOf(420.4),
            stopLoss = 382.0,
            period = "MOSt Overnight",
            broker = "Motilal Oswal",
            date = "2026-11-23",
            link = "https://example.com",
        )
        val live = LiveQuote(symbol = "RATNAVEER.NS", shortSymbol = "RATNAVEER", price = 402.5)
        val metrics = PickFormatters.computeMetrics(pick, live)
        assertEquals(true, metrics.isBuy)
        assertEquals("+1.90%", metrics.moveText)
        assertEquals(true, metrics.isMovePositive)
        assertEquals("3.29%", metrics.riskText)
        assertEquals("6.43%", metrics.toT1Text)
        assertEquals("1 : 1.95", metrics.rrT1Text)
        assertEquals(PickStatus.ACTIVE, metrics.status)
    }

    @Test
    fun `computeMetrics detects T1_HIT and SL_HIT for BUY and SELL`() {
        val buyPick = StockPick("StockA", 100.0, "BUY", listOf(110.0, 120.0), 95.0, null, "Broker", "2026-11-22", "https://a")
        assertEquals(PickStatus.T1_HIT, PickFormatters.computeMetrics(buyPick, LiveQuote("A.NS", "A", 112.0)).status)
        assertEquals(PickStatus.SL_HIT, PickFormatters.computeMetrics(buyPick, LiveQuote("A.NS", "A", 94.0)).status)

        val sellPick = StockPick("StockB", 200.0, "SELL", listOf(170.0), 210.0, null, "Broker", "2026-11-22", "https://b")
        val sellMetrics = PickFormatters.computeMetrics(sellPick, LiveQuote("B.NS", "B", 190.0))
        assertEquals("+5.00%", sellMetrics.moveText)
        assertEquals("5.00%", sellMetrics.riskText)
        assertEquals("15.00%", sellMetrics.toT1Text)
        assertEquals("1 : 3.00", sellMetrics.rrT1Text)
        assertEquals(PickStatus.ACTIVE, sellMetrics.status)
    }

    @Test
    fun `cleanStockName strips Futures suffix`() {
        assertEquals("Godrej Consumer Products", LiveQuoteRepository.cleanStockName("Godrej Consumer Products Futures"))
        assertEquals("Blue Star", LiveQuoteRepository.cleanStockName("Blue Star Futures"))
    }

    @Test
    fun `formatInr uses Indian numbering format`() {
        assertEquals("₹11,669", PickFormatters.formatInr(11669.0))
        assertEquals("₹402.5", PickFormatters.formatInr(402.5))
        assertEquals("—", PickFormatters.formatInr(null))
    }

    @Test
    fun `viewModel loads live quotes and filters by call and search query`() = runTest(testDispatcher) {
        val samplePicks = listOf(
            StockPick("Federal Bank", 373.5, "BUY", listOf(385.0), 361.0, null, "Axis Direct", "2026-11-22", "https://a"),
            StockPick("Coforge", 2041.0, "SELL", listOf(1900.0), 2100.0, null, "Renaissance", "2026-11-18", "https://b"),
        )
        val fakeRepo = object : PicksDataSource {
            override suspend fun fetchPicks(): PicksFetchResult {
                return PicksFetchResult.Success(
                    PicksResponse("2026-11-24T04:36:23+00:00", 10, 10, samplePicks),
                    DataSource.REMOTE,
                )
            }
        }
        val fakeLiveRepo = object : LiveQuoteDataSource {
            override suspend fun loadCachedQuotes(): Map<String, LiveQuote> = emptyMap()
            override suspend fun fetchLiveQuotes(stockNames: List<String>): Map<String, LiveQuote> = mapOf(
                "Federal Bank" to LiveQuote("FEDERALBNK.NS", "FEDERALBNK", 380.0),
                "Coforge" to LiveQuote("COFORGE.NS", "COFORGE", 1980.0),
            )
        }
        val vm = TradeSpotlightViewModel(fakeRepo, fakeLiveRepo)
        advanceUntilIdle()

        assertEquals(2, vm.uiState.value.allCount)
        assertEquals(380.0, vm.uiState.value.liveQuotes["Federal Bank"]?.price ?: 0.0, 0.01)

        vm.onFilterSelected(CallFilter.SELL)
        assertEquals(1, vm.uiState.value.filteredPicks.size)
        assertEquals("Coforge", vm.uiState.value.filteredPicks.first().stock)

        vm.onFilterSelected(CallFilter.ALL)
        vm.onSearchQueryChanged("axis")
        assertEquals(1, vm.uiState.value.filteredPicks.size)
        assertEquals("Federal Bank", vm.uiState.value.filteredPicks.first().stock)
    }

    @Test
    fun `calculateInitialDelayToNext830AmMillis and 8PmMillis schedule same day before and next day after`() {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        val before830Am = java.util.Calendar.getInstance(utc).apply {
            set(2026, java.util.Calendar.NOVEMBER, 24, 7, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val delayBefore = com.example.data.sync.DailySyncScheduler.calculateInitialDelayToNext830AmMillis(before830Am, utc)
        assertEquals(90L * 60L * 1000L, delayBefore)

        val after830Am = java.util.Calendar.getInstance(utc).apply {
            set(2026, java.util.Calendar.NOVEMBER, 24, 9, 30, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val delayAfter = com.example.data.sync.DailySyncScheduler.calculateInitialDelayToNext830AmMillis(after830Am, utc)
        assertEquals(23L * 60L * 60L * 1000L, delayAfter)

        val before8Pm = java.util.Calendar.getInstance(utc).apply {
            set(2026, java.util.Calendar.NOVEMBER, 24, 18, 30, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val delayBefore8Pm = com.example.data.sync.DailySyncScheduler.calculateInitialDelayToNext8PmMillis(before8Pm, utc)
        assertEquals(90L * 60L * 1000L, delayBefore8Pm)

        val after8Pm = java.util.Calendar.getInstance(utc).apply {
            set(2026, java.util.Calendar.NOVEMBER, 24, 21, 0, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        val delayAfter8Pm = com.example.data.sync.DailySyncScheduler.calculateInitialDelayToNext8PmMillis(after8Pm, utc)
        assertEquals(23L * 60L * 60L * 1000L, delayAfter8Pm)
    }

    @Test
    fun `MoneycontrolSpotlightScraper parses BUY and SELL picks from article html`() {
        val sampleHtml = """
            <html>
              <head>
                <meta property="og:title" content="Trade Spotlight: How should you trade Federal Bank and Coforge?" />
                <meta property="article:published_time" content="2026-12-08T08:00:00+05:30" />
              </head>
              <body>
                <h3>Federal Bank | CMP: &#8377;373.5</h3>
                <p>Strategy: Buy | Target: Rs 385, Rs 400 | Stop-Loss: Rs 361</p>
                <p>Recommended by Axis Direct for Swing trade.</p>
                <h3>Coforge | CMP: Rs 2,041</h3>
                <p>Strategy: Sell | Target: Rs 1,900 | Stop-Loss: Rs 2,100</p>
                <p>Recommended by Anand Rathi.</p>
              </body>
            </html>
        """.trimIndent()

        val picks = com.example.data.repository.MoneycontrolSpotlightScraper.parseArticleHtml(
            rawHtml = sampleHtml,
            url = "https://www.moneycontrol.com/news/business/markets/trade-spotlight-test.html",
        )
        assertEquals(2, picks.size)

        assertEquals("Federal Bank", picks[0].stock)
        assertEquals(373.5, picks[0].cmp, 0.01)
        assertEquals("BUY", picks[0].call)
        assertEquals(listOf(385.0, 400.0), picks[0].targets)
        assertEquals(361.0, picks[0].stopLoss ?: 0.0, 0.01)
        assertEquals("Axis Direct", picks[0].broker)
        assertEquals("Swing", picks[0].period)
        assertEquals("2026-12-08", picks[0].date)

        assertEquals("Coforge", picks[1].stock)
        assertEquals(2041.0, picks[1].cmp, 0.01)
        assertEquals("SELL", picks[1].call)
        assertEquals(listOf(1900.0), picks[1].targets)
        assertEquals(2100.0, picks[1].stopLoss ?: 0.0, 0.01)
        assertEquals("Anand Rathi", picks[1].broker)
    }

    @Test
    fun `MoneycontrolSpotlightScraper inherits section-level broker across grouped picks`() {
        val groupedHtml = """
            <html>
              <head>
                <meta property="og:title" content="Trade Spotlight" />
                <meta property="article:published_time" content="2026-12-08T08:00:00+05:30" />
              </head>
              <body>
                <p>Here are top picks by Sudeep Shah, Head of Technical Research at SBI Securities:</p>
                <h3>Bank of Baroda | CMP: Rs 274.5</h3>
                <p>Strategy: Buy | Target: Rs 296 | Stop-Loss: Rs 262</p>
                <h3>Vijaya Diagnostic Centre | CMP: Rs 1,533.6</h3>
                <p>Strategy: Buy | Target: Rs 1,650 | Stop-Loss: Rs 1,470</p>
                <p>Meanwhile, Osho Krishan, Senior Analyst at Angel One recommends:</p>
                <h3>Fortis Healthcare | CMP: Rs 825</h3>
                <p>Strategy: Buy | Target: Rs 900, Rs 925 | Stop-Loss: Rs 760</p>
              </body>
            </html>
        """.trimIndent()

        val picks = com.example.data.repository.MoneycontrolSpotlightScraper.parseArticleHtml(
            rawHtml = groupedHtml,
            url = "https://www.moneycontrol.com/news/business/markets/trade-spotlight-grouped.html",
        )
        assertEquals(3, picks.size)
        assertEquals("SBI Securities", picks[0].broker)
        assertEquals("SBI Securities", picks[1].broker)
        assertEquals("Angel One", picks[2].broker)
    }
}
