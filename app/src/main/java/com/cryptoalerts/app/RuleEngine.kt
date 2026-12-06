package com.cryptoalerts.app

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class Candle(
    val openTime: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val closed: Boolean
) {
    val body get() = abs(close - open)
    val range get() = high - low
    val bullish get() = close > open
    val bearish get() = close < open
    val upperWick get() = high - max(open, close)
    val lowerWick get() = min(open, close) - low
}

data class Hit(val alert: Alert, val message: String, val candleTime: Long, val ideal: Boolean = false)

/**
 * Checks all rules against incoming candles.
 * Pure logic, no Android code, so the strategy settings are easy to change here.
 */
class RuleEngine {

    companion object {
        const val RSI_LEN = 14
        const val EMA_FAST = 12           // the EMA a BackBurner higher low should ideally touch
        const val EMA_TREND = 21          // trend filter on the higher timeframe
        const val EMA_TOUCH_TOL = 0.002   // within 0.2 % of EMA12 counts as touching
        const val REARM_GAP = 10.0        // RSI must recover this far above the oversold level before a new signal
    }

    private class SigState(var armed: Boolean = true, var idealDone: Boolean = false)

    private val md = HashMap<String, Series>()          // "SYMBOL|interval" -> candles
    private val lastPrice = HashMap<String, Double>()    // symbol -> last price
    private val sig = HashMap<String, SigState>()        // alert id -> signal state
    val status = HashMap<String, String>()               // alert id -> live status line for the screen

    private fun key(symbol: String, interval: String) = "$symbol|$interval"
    fun series(symbol: String, interval: String) = md.getOrPut(key(symbol, interval)) { Series() }
    fun seed(symbol: String, interval: String, candles: List<Candle>) = series(symbol, interval).seed(candles)

    fun onCandle(symbol: String, interval: String, c: Candle, alerts: List<Alert>): List<Hit> {
        val hits = ArrayList<Hit>()
        val s = series(symbol, interval)
        val prev = s.closed.lastOrNull { it.openTime < c.openTime }
        s.update(c)

        val before = lastPrice[symbol]
        val now = c.close
        lastPrice[symbol] = now

        for (a in alerts) {
            if (!a.enabled || a.symbol != symbol) continue
            when (a.rule) {
                Rule.BACKBURNER -> backBurner(a, bull = true)?.let { hits += it }
                Rule.BEAR_BACKBURNER -> backBurner(a, bull = false)?.let { hits += it }
                Rule.SUPERSTACK -> superStack(a)?.let { hits += it }

                Rule.PRICE_ABOVE ->
                    if (before != null && before < a.level && now >= a.level)
                        hits += Hit(a, "$symbol crossed above ${fmt(a.level)} (now ${fmt(now)})", c.openTime)
                Rule.PRICE_BELOW ->
                    if (before != null && before > a.level && now <= a.level)
                        hits += Hit(a, "$symbol crossed below ${fmt(a.level)} (now ${fmt(now)})", c.openTime)

                else -> {
                    if (a.timeframe != interval) continue
                    if (a.lastFiredCandle == c.openTime) continue
                    val msg = check(a, c, prev, symbol)
                    if (msg != null) hits += Hit(a, msg, c.openTime)
                }
            }
        }
        // forget state of deleted alerts
        val ids = alerts.map { it.id }.toSet()
        sig.keys.retainAll(ids); status.keys.retainAll(ids)
        return hits
    }

    // ------------------------------------------------------------------ BackBurner (Bull and Bear)
    /**
     * Bull: higher timeframe in an uptrend + lower timeframe RSI oversold = likely higher low.
     *       Ideal when the higher-timeframe candle dips to its EMA 12.
     * Bear: higher timeframe in a downtrend + lower timeframe RSI overbought = bounce likely ends (lower high).
     *       Ideal when the higher-timeframe candle bounces up to its EMA 12.
     *   1H trend ← 5m RSI · 4H ← 15m · Daily ← 1H · Weekly ← 4H · Monthly ← Daily
     */
    private fun backBurner(a: Alert, bull: Boolean): Hit? {
        val hi = a.timeframe
        val lo = BB_PAIRS[hi] ?: return null
        val sLo = series(a.symbol, lo)
        val sHi = series(a.symbol, hi)
        val rsi = Ind.rsi(sLo.closes(), RSI_LEN)
        val hc = sHi.closes()
        val e12 = Ind.ema(hc, EMA_FAST)
        val e21 = Ind.ema(hc, EMA_TREND)
        val live = sHi.live()
        if (rsi == null || e12 == null || e21 == null || live == null) {
            status[a.id] = "Loading candle history…"
            return null
        }
        val price = hc.last()
        val inTrend = if (bull) price > e21 && e12 > e21 else price < e21 && e12 < e21
        val touching = if (bull) live.low <= e12 * (1 + EMA_TOUCH_TOL) else live.high >= e12 * (1 - EMA_TOUCH_TOL)
        val lvl = a.level
        val extreme = if (bull) rsi < lvl else rsi > lvl
        val nearExtreme = if (bull) rsi < lvl + 5 else rsi > lvl - 5
        val recovered = if (bull) rsi > lvl + REARM_GAP else rsi < lvl - REARM_GAP
        val trendWord = if (bull) "uptrend" else "downtrend"

        status[a.id] = "RSI ${tfName(lo)} ${f1(rsi)} · ${tfName(hi)} " +
            (if (inTrend) "$trendWord ✓" else "no $trendWord ✗") +
            " · EMA12 ${fmt(e12)}" + (if (touching) " touched ✓" else "")

        val st = sig.getOrPut(a.id) { SigState() }
        if (recovered) { st.armed = true; st.idealDone = false; return null }
        if (!inTrend) return null

        val name = if (bull) "Bull BackBurner" else "Bear BackBurner"
        val base = "${a.symbol} $name: ${tfName(lo)} ${if (bull) "oversold" else "overbought"} (RSI ${f1(rsi)}) " +
            "in ${tfName(hi)} $trendWord — possible ${tfName(hi)} ${if (bull) "higher low" else "lower high"}"
        if (st.armed && extreme) {
            st.armed = false
            st.idealDone = touching
            return Hit(a, if (touching) "⭐ $base, touching ${tfName(hi)} EMA12 ${fmt(e12)}" else base,
                live.openTime, ideal = touching)
        }
        // already alerted, but now price reaches EMA12 while RSI is still near the extreme → upgrade to ideal
        if (!st.armed && !st.idealDone && touching && nearExtreme) {
            st.idealDone = true
            return Hit(a, "⭐ $base, now touching ${tfName(hi)} EMA12 ${fmt(e12)}", live.openTime, ideal = true)
        }
        return null
    }

    // ------------------------------------------------------------------ SuperStack
    /** RSI oversold on 5m, 15m, 30m, 1H, 4H, 12H and Daily at the same time. Strong when the average is in the teens. */
    private fun superStack(a: Alert): Hit? {
        val rsis = SS_TFS.map { Ind.rsi(series(a.symbol, it).closes(), RSI_LEN) }
        if (rsis.any { it == null }) {
            status[a.id] = "Loading candle history…"
            return null
        }
        val r = rsis.map { it!! }
        val os = a.level
        val allOversold = r.all { it < os }
        val avg = r.average()
        val strong = allOversold && avg < a.level2
        val count = r.count { it < os }

        status[a.id] = SS_TFS.indices.joinToString("  ") { "${tfName(SS_TFS[it])} ${r[it].toInt()}" } +
            "\n$count/${SS_TFS.size} oversold · avg ${f1(avg)}"

        val st = sig.getOrPut(a.id) { SigState() }
        if (r[0] > os + REARM_GAP) { st.armed = true; st.idealDone = false; return null } // 5m recovered
        if (!allOversold) return null

        val now = series(a.symbol, SS_TFS[0]).live()?.openTime ?: 0L
        val base = "${a.symbol} SuperStack: all ${SS_TFS.size} timeframes oversold, avg RSI ${f1(avg)}"
        if (st.armed) {
            st.armed = false
            st.idealDone = strong
            return Hit(a, if (strong) "⭐ $base — in the teens" else base, now, ideal = strong)
        }
        if (!st.idealDone && strong) {
            st.idealDone = true
            return Hit(a, "⭐ $base — now in the teens", now, ideal = true)
        }
        return null
    }

    // ------------------------------------------------------------------ candle patterns
    private fun check(a: Alert, c: Candle, prev: Candle?, s: String): String? {
        val tf = a.timeframe
        return when (a.rule) {
            Rule.BREAK_PREV_HIGH ->
                if (prev != null && c.high > prev.high) "$s broke previous $tf high ${fmt(prev.high)}" else null
            Rule.BREAK_PREV_LOW ->
                if (prev != null && c.low < prev.low) "$s broke previous $tf low ${fmt(prev.low)}" else null
            else -> {
                if (!c.closed) return null
                when (a.rule) {
                    Rule.CLOSE_ABOVE ->
                        if (c.close > a.level) "$s $tf candle closed above ${fmt(a.level)} at ${fmt(c.close)}" else null
                    Rule.CLOSE_BELOW ->
                        if (c.close < a.level) "$s $tf candle closed below ${fmt(a.level)} at ${fmt(c.close)}" else null
                    Rule.BULLISH_ENGULFING ->
                        if (prev != null && prev.bearish && c.bullish &&
                            c.close >= prev.open && c.open <= prev.close && c.body > prev.body
                        ) "$s bullish engulfing on $tf" else null
                    Rule.BEARISH_ENGULFING ->
                        if (prev != null && prev.bullish && c.bearish &&
                            c.close <= prev.open && c.open >= prev.close && c.body > prev.body
                        ) "$s bearish engulfing on $tf" else null
                    Rule.BULLISH_PIN_BAR ->
                        if (c.range > 0 && c.lowerWick >= 2 * c.body &&
                            c.lowerWick >= 0.6 * c.range && c.upperWick <= 0.25 * c.range
                        ) "$s bullish pin bar on $tf" else null
                    Rule.BEARISH_PIN_BAR ->
                        if (c.range > 0 && c.upperWick >= 2 * c.body &&
                            c.upperWick >= 0.6 * c.range && c.lowerWick <= 0.25 * c.range
                        ) "$s bearish pin bar on $tf" else null
                    Rule.BIG_CANDLE -> {
                        val pct = (c.close - c.open) / c.open * 100
                        if (abs(pct) >= a.level) "$s $tf candle moved ${f1(pct)}%" else null
                    }
                    else -> null
                }
            }
        }
    }
}
