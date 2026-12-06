package com.cryptoalerts.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class Trend { UP, DOWN, SIDE }

/**
 * A timeframe for the scanners. Binance has no 2D, 2W, 3M, 6M or 12M candles,
 * so those are built by merging daily, weekly or monthly candles.
 */
data class ScanTf(val label: String, val interval: String, val group: Int = 1, val limit: Int = 120) {
    val bbTimeframe: String? get() = if (group == 1 && interval in BB_PAIRS.keys) interval else null
}

val SCAN_TFS = listOf(
    ScanTf("5m", "5m"), ScanTf("15m", "15m"), ScanTf("1H", "1h"), ScanTf("4H", "4h"),
    ScanTf("12H", "12h"), ScanTf("1D", "1d"), ScanTf("2D", "1d", 2, 240), ScanTf("1W", "1w"),
    ScanTf("2W", "1w", 2, 240), ScanTf("1M", "1M", 1, 1000), ScanTf("3M", "1M", 3, 1000),
    ScanTf("6M", "1M", 6, 1000), ScanTf("12M", "1M", 12, 1000)
)

data class Market(
    val symbol: String, val base: String, val quote: String,
    val price: Double, val change: Double, val quoteVolume: Double,
    val marketCap: Double // in USD; 0 when Binance gives no supply data
)

data class CoinTrend(
    val base: String, val symbol: String, val price: Double, val change: Double,
    val marketCap: Double, val trend: Trend, val distPct: Double
)

data class PairTrend(
    val base: String, val usdSymbol: String, val btcSymbol: String,
    val price: Double, val change: Double, val marketCap: Double,
    val usdTrend: Trend, val btcTrend: Trend, val usdDist: Double, val btcDist: Double
)

/** Reads market data for coins on Binance (free, no account) and works out each coin's trend. */
object Scanner {
    private const val API = "https://data-api.binance.vision/api/v3"
    // Binance's own coin list: trading status + circulating supply (for market cap)
    private const val PRODUCTS = "https://www.binance.com/bapi/asset/v2/public/asset-service/product/get-products?includeEtf=false"
    private const val CACHE_MS = 3 * 60_000L

    /** Only coins with at least this market cap are scanned. */
    const val MIN_MARKET_CAP = 20_000_000.0
    /** The biggest coins (by market cap) that are scanned — keeps scans fast. */
    const val UNIVERSE = 300
    /** How many coins each list shows: the strongest ones. */
    const val TOP = 20

    private val http = OkHttpClient.Builder().readTimeout(20, TimeUnit.SECONDS).build()
    private val limiter = Semaphore(8)

    private val STABLES = setOf(
        "USDT", "USDC", "FDUSD", "TUSD", "USDP", "DAI", "BUSD", "EUR", "EURI", "AEUR", "GBP", "TRY",
        "BRL", "ARS", "UST", "USTC", "PAXG", "USD1", "XUSD", "BFUSD", "USDE", "RLUSD", "PYUSD", "WBTC", "WBETH", "BNSOL"
    )

    /** Binance tags for things that are not crypto coins. */
    private val NOT_CRYPTO_TAGS = setOf("bStocks", "tCommodities", "stablecoin")

    private var markets: List<Market>? = null
    private var marketsAt = 0L
    private val compassCache = HashMap<String, Pair<Long, List<CoinTrend>>>()
    private val spotlightCache = HashMap<String, Pair<Long, List<PairTrend>>>()

    // ---------------------------------------------------------------- markets

    private suspend fun get(url: String): String = withContext(Dispatchers.IO) {
        var tries = 0
        var body: String? = null
        while (body == null) {
            val code = http.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (r.isSuccessful) { body = r.body!!.string(); 200 } else r.code
            }
            if (body == null) {
                // too many requests: wait and try again
                if ((code == 429 || code == 418) && tries < 3) { tries++; delay(2_000L * tries) }
                else throw IllegalStateException("Binance answered $code")
            }
        }
        body!!
    }

    /** Every Binance spot pair that is currently TRADING and quoted in USDT, USDC or BTC, with market cap. */
    suspend fun markets(force: Boolean = false): List<Market> {
        markets?.let { if (!force && System.currentTimeMillis() - marketsAt < CACHE_MS) return it }
        val arr = org.json.JSONObject(get(PRODUCTS)).getJSONArray("data")
        data class Raw(val sym: String, val base: String, val quote: String, val price: Double, val open: Double, val qv: Double, val supply: Double)
        val raw = ArrayList<Raw>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.optString("st") != "TRADING") continue          // delisted / halted pairs (e.g. MATIC) are skipped
            val tags = o.optJSONArray("tags")?.let { t -> (0 until t.length()).map { t.optString(it) } } ?: emptyList()
            if (tags.any { it in NOT_CRYPTO_TAGS }) continue        // tokenized stocks, commodities, stablecoins
            val quote = o.optString("q")
            if (quote != "USDT" && quote != "USDC" && quote != "BTC") continue
            val base = o.optString("b")
            if (base.isEmpty() || base in STABLES) continue
            val price = o.optString("c").toDoubleOrNull() ?: continue
            if (price <= 0) continue
            raw += Raw(o.getString("s"), base, quote, price, o.optString("o").toDoubleOrNull() ?: price,
                o.optString("qv").toDoubleOrNull() ?: 0.0, o.optDouble("cs", 0.0))
        }
        // market cap = circulating supply × USD price (USDT price, else USDC)
        val usdPrice = HashMap<String, Double>()
        raw.filter { it.quote == "USDC" }.forEach { usdPrice[it.base] = it.price }
        raw.filter { it.quote == "USDT" }.forEach { usdPrice[it.base] = it.price }
        val supply = HashMap<String, Double>()
        raw.forEach { if (it.supply > 0) supply[it.base] = maxOf(supply[it.base] ?: 0.0, it.supply) }
        val list = raw.map { r ->
            val cap = (supply[r.base] ?: 0.0) * (usdPrice[r.base] ?: 0.0)
            Market(r.sym, r.base, r.quote, r.price, if (r.open > 0) (r.price / r.open - 1) * 100 else 0.0, r.qv, cap)
        }
        markets = list; marketsAt = System.currentTimeMillis()
        return list
    }

    /** Looks up one pair for the alert editor: null if Binance does not trade it. */
    suspend fun find(symbol: String): Market? = markets().firstOrNull { it.symbol == symbol }

    /**
     * The coins that get scanned: one USD pair per coin (USDT, else USDC),
     * market cap at least $20M, the 300 biggest by market cap.
     */
    private fun universe(all: List<Market>): List<Market> {
        val byBase = all.filter { it.quote != "BTC" }.groupBy { it.base }
        return byBase.values.map { l -> l.firstOrNull { it.quote == "USDT" } ?: l.first() }
            .filter { it.marketCap >= MIN_MARKET_CAP }
            .sortedByDescending { it.marketCap }
            .take(UNIVERSE)
    }

    // ---------------------------------------------------------------- candles + trend

    private suspend fun candles(symbol: String, tf: ScanTf): List<Candle>? = limiter.withPermit {
        try {
            val arr = JSONArray(get("$API/klines?symbol=$symbol&interval=${tf.interval}&limit=${tf.limit}"))
            val now = System.currentTimeMillis()
            val raw = (0 until arr.length()).map { i ->
                val k = arr.getJSONArray(i)
                Candle(
                    k.getLong(0), k.getString(1).toDouble(), k.getString(2).toDouble(),
                    k.getString(3).toDouble(), k.getString(4).toDouble(), k.getLong(6) < now
                )
            }
            if (tf.group == 1) raw else merge(raw, tf)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    /** Merges daily → 2D, weekly → 2W, monthly → 3M / 6M / 12M (calendar quarters, halves and years). */
    private fun merge(raw: List<Candle>, tf: ScanTf): List<Candle> {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        fun key(t: Long): Long = when (tf.interval) {
            "1d" -> (t / 86_400_000L) / tf.group
            "1w" -> (t / (7 * 86_400_000L)) / tf.group
            else -> { cal.timeInMillis = t; (cal.get(Calendar.YEAR) * 12L + cal.get(Calendar.MONTH)) / tf.group }
        }
        val out = ArrayList<Candle>()
        var curKey = Long.MIN_VALUE
        for (c in raw) {
            val k = key(c.openTime)
            if (k != curKey || out.isEmpty()) { out += c; curKey = k }
            else {
                val p = out.last()
                out[out.size - 1] = Candle(p.openTime, p.open, maxOf(p.high, c.high), minOf(p.low, c.low), c.close, c.closed)
            }
        }
        return out
    }

    /**
     * Same trend rule as BackBurner: uptrend when price and EMA12 are above EMA21, downtrend when both are below.
     * Very long timeframes (6M, 12M) have too few candles for an EMA21, so there the rule is
     * price above (below) the average of all candles and above (below) the previous close.
     */
    fun trendOf(closes: List<Double>): Pair<Trend, Double>? {
        if (closes.size < 3) return null
        val price = closes.last()
        if (closes.size > RuleEngine.EMA_TREND) {
            val e12 = Ind.ema(closes, RuleEngine.EMA_FAST)!!
            val e21 = Ind.ema(closes, RuleEngine.EMA_TREND)!!
            val t = when {
                price > e21 && e12 > e21 -> Trend.UP
                price < e21 && e12 < e21 -> Trend.DOWN
                else -> Trend.SIDE
            }
            return t to (price / e21 - 1) * 100
        }
        val avg = closes.average()
        val prev = closes[closes.size - 2]
        val t = when {
            price > avg && price > prev -> Trend.UP
            price < avg && price < prev -> Trend.DOWN
            else -> Trend.SIDE
        }
        return t to (price / avg - 1) * 100
    }

    // ---------------------------------------------------------------- Trend Compass

    /** Trend of every scanned coin (USD pair) on one timeframe. */
    suspend fun compass(tf: ScanTf, force: Boolean, progress: (Int, Int) -> Unit): List<CoinTrend> {
        compassCache[tf.label]?.let { (at, l) -> if (!force && System.currentTimeMillis() - at < CACHE_MS) return l }
        val list = universe(markets(force))
        val done = AtomicInteger(0)
        progress(0, list.size)
        val result = coroutineScope {
            list.map { m ->
                async {
                    val c = candles(m.symbol, tf)
                    progress(done.incrementAndGet(), list.size)
                    val t = c?.let { trendOf(it.map { x -> x.close }) } ?: return@async null
                    CoinTrend(m.base, m.symbol, m.price, m.change, m.marketCap, t.first, t.second)
                }
            }.awaitAll().filterNotNull()
        }
        compassCache[tf.label] = System.currentTimeMillis() to result
        return result
    }

    // ---------------------------------------------------------------- In the Spotlight

    /**
     * Each coin's trend against USD (USDT/USDC chart) and against BTC.
     * Binance has a real BTC pair for only a few coins; for the rest the BTC chart is
     * calculated from Binance data as coin/USDT ÷ BTC/USDT — the same ratio TradingView shows.
     */
    suspend fun spotlight(tf: ScanTf, force: Boolean, progress: (Int, Int) -> Unit): List<PairTrend> {
        spotlightCache[tf.label]?.let { (at, l) -> if (!force && System.currentTimeMillis() - at < CACHE_MS) return l }
        val all = markets(force)
        val btcPairs = all.filter { it.quote == "BTC" }.associateBy { it.base }
        val coins = universe(all).filter { it.base != "BTC" }
        val btcUsd = all.firstOrNull { it.symbol == "BTCUSDT" } ?: all.first { it.base == "BTC" && it.quote != "BTC" }
        val btcRef = candles(btcUsd.symbol, tf) ?: throw IllegalStateException("No BTC data")
        val btcClose = btcRef.associate { it.openTime to it.close }
        val done = AtomicInteger(0)
        progress(0, coins.size)
        val result = coroutineScope {
            coins.map { u ->
                async {
                    val cu = candles(u.symbol, tf)
                    val real = btcPairs[u.base]
                    val btcCloses: List<Double>? = if (real != null) candles(real.symbol, tf)?.map { it.close }
                    else cu?.mapNotNull { c -> btcClose[c.openTime]?.takeIf { it > 0 }?.let { c.close / it } }
                    progress(done.incrementAndGet(), coins.size)
                    val tu = cu?.let { trendOf(it.map { x -> x.close }) } ?: return@async null
                    val tb = btcCloses?.let { trendOf(it) } ?: return@async null
                    PairTrend(u.base, u.symbol, real?.symbol ?: "${u.base}/BTC", u.price, u.change, u.marketCap,
                        tu.first, tb.first, tu.second, tb.second)
                }
            }.awaitAll().filterNotNull()
        }
        spotlightCache[tf.label] = System.currentTimeMillis() to result
        return result
    }
}
