package com.cryptoalerts.app

import kotlin.math.max

/** Candle history for one symbol + timeframe: closed candles plus the one still forming. */
class Series {
    val closed = ArrayList<Candle>()
    var current: Candle? = null

    fun seed(candles: List<Candle>) {
        closed.clear(); current = null
        for (c in candles) if (c.closed) closed.add(c) else current = c
        trim()
    }

    fun update(c: Candle) {
        val last = closed.lastOrNull()
        if (last != null && c.openTime < last.openTime) return // stale
        if (c.closed) {
            if (last != null && last.openTime == c.openTime) closed[closed.size - 1] = c else closed.add(c)
            current = null
            trim()
        } else if (last == null || c.openTime > last.openTime) {
            current = c
        }
    }

    /** Closes including the live candle, like TradingView's real-time RSI. */
    fun closes(): List<Double> {
        val list = ArrayList<Double>(closed.size + 1)
        closed.forEach { list.add(it.close) }
        current?.let { list.add(it.close) }
        return list
    }

    fun live(): Candle? = current ?: closed.lastOrNull()

    private fun trim() {
        while (closed.size > 600) closed.removeAt(0)
    }
}

object Ind {
    /** RSI with Wilder smoothing — same formula as TradingView's ta.rsi. */
    fun rsi(closes: List<Double>, len: Int = 14): Double? {
        if (closes.size < len + 1) return null
        var gain = 0.0
        var loss = 0.0
        for (i in 1..len) {
            val d = closes[i] - closes[i - 1]
            if (d > 0) gain += d else loss -= d
        }
        var ag = gain / len
        var al = loss / len
        for (i in len + 1 until closes.size) {
            val d = closes[i] - closes[i - 1]
            ag = (ag * (len - 1) + max(d, 0.0)) / len
            al = (al * (len - 1) + max(-d, 0.0)) / len
        }
        return when {
            al == 0.0 -> 100.0
            ag == 0.0 -> 0.0
            else -> 100 - 100 / (1 + ag / al)
        }
    }

    /** Exponential moving average, seeded with a simple average. */
    fun ema(values: List<Double>, len: Int): Double? {
        if (values.size < len) return null
        var e = values.subList(0, len).average()
        val k = 2.0 / (len + 1)
        for (i in len until values.size) e = values[i] * k + e * (1 - k)
        return e
    }
}
