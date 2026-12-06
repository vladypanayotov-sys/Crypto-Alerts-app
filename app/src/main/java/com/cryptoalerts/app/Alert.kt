package com.cryptoalerts.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The conditions the app can watch for. */
enum class Rule(val label: String, val needsLevel: Boolean, val usesTimeframe: Boolean) {
    BACKBURNER("Bull BackBurner (higher low)", true, true),
    BEAR_BACKBURNER("Bear BackBurner (lower high)", true, true),
    SUPERSTACK("SuperStack (all TFs oversold)", true, false),
    PRICE_ABOVE("Price crosses above level", true, false),
    PRICE_BELOW("Price crosses below level", true, false),
    CLOSE_ABOVE("Candle closes above level", true, true),
    CLOSE_BELOW("Candle closes below level", true, true),
    BREAK_PREV_HIGH("Breaks previous candle high", false, true),
    BREAK_PREV_LOW("Breaks previous candle low", false, true),
    BULLISH_ENGULFING("Bullish engulfing candle", false, true),
    BEARISH_ENGULFING("Bearish engulfing candle", false, true),
    BULLISH_PIN_BAR("Bullish pin bar (hammer)", false, true),
    BEARISH_PIN_BAR("Bearish pin bar (shooting star)", false, true),
    BIG_CANDLE("Candle moves more than X %", true, true);

    /** Level alerts switch themselves off after firing; the others keep running. */
    val oneShot: Boolean get() = this == PRICE_ABOVE || this == PRICE_BELOW ||
        this == CLOSE_ABOVE || this == CLOSE_BELOW

    /** Rules with a second "ideal / strong" sound. */
    val hasIdeal: Boolean get() = this == BACKBURNER || this == BEAR_BACKBURNER || this == SUPERSTACK

    val isBackBurner: Boolean get() = this == BACKBURNER || this == BEAR_BACKBURNER
}

val TIMEFRAMES = listOf("1m", "3m", "5m", "15m", "30m", "1h", "2h", "4h", "1d", "1w")

/** BackBurner: trend timeframe -> the lower timeframe whose RSI extreme marks the higher low (Bull) or lower high (Bear). */
val BB_PAIRS = linkedMapOf(
    "1h" to "5m",
    "4h" to "15m",
    "1d" to "1h",
    "1w" to "4h",
    "1M" to "1d"
)

/** SuperStack: every one of these must be oversold at the same time. */
val SS_TFS = listOf("5m", "15m", "30m", "1h", "4h", "12h", "1d")

fun tfName(tf: String) = when (tf) {
    "1h" -> "1H"; "2h" -> "2H"; "4h" -> "4H"; "12h" -> "12H"
    "1d" -> "Daily"; "1w" -> "Weekly"; "1M" -> "Monthly"
    else -> tf
}

fun bbLabel(high: String, bull: Boolean = true) =
    "${tfName(high)} ${if (bull) "uptrend" else "downtrend"} · ${tfName(BB_PAIRS[high] ?: "")} ${if (bull) "oversold" else "overbought"}"

data class Alert(
    val id: String = UUID.randomUUID().toString(),
    val symbol: String,            // e.g. BTCUSDT
    val rule: Rule,
    val level: Double = 0.0,       // price level; % for BIG_CANDLE; RSI level for BackBurner (Bull: oversold, Bear: overbought) and SuperStack
    val level2: Double = 20.0,     // SuperStack: "teens" level for the strong signal
    val timeframe: String = "15m", // BackBurner: the trend (higher) timeframe
    val soundUri: String? = null,  // null = default alarm sound
    val soundName: String = "Default alarm",
    val soundUri2: String? = null, // ideal / strong signal sound (null = same as main sound)
    val soundName2: String = "Same as main sound",
    val enabled: Boolean = true,
    val lastFiredCandle: Long = 0L // open time of the candle that last fired (prevents repeats)
) {
    /** All Binance candle streams this alert needs. */
    val intervals: List<String>
        get() = when (rule) {
            Rule.BACKBURNER, Rule.BEAR_BACKBURNER -> listOf(BB_PAIRS[timeframe] ?: "5m", timeframe)
            Rule.SUPERSTACK -> SS_TFS
            else -> listOf(if (rule.usesTimeframe) timeframe else "1m")
        }

    fun describe(): String = when (rule) {
        Rule.BACKBURNER -> "Bull BackBurner · ${bbLabel(timeframe)} · RSI < ${fmt(level)}"
        Rule.BEAR_BACKBURNER -> "Bear BackBurner · ${bbLabel(timeframe, false)} · RSI > ${fmt(level)}"
        Rule.SUPERSTACK -> "SuperStack · 7 TFs RSI < ${fmt(level)} · strong < ${fmt(level2)}"
        else -> buildString {
            append(rule.label)
            if (rule.needsLevel) append(if (rule == Rule.BIG_CANDLE) ": ${fmt(level)}%" else ": ${fmt(level)}")
            if (rule.usesTimeframe) append(" · $timeframe")
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("symbol", symbol).put("rule", rule.name)
        .put("level", level).put("level2", level2).put("timeframe", timeframe)
        .put("soundUri", soundUri ?: JSONObject.NULL).put("soundName", soundName)
        .put("soundUri2", soundUri2 ?: JSONObject.NULL).put("soundName2", soundName2)
        .put("enabled", enabled).put("lastFiredCandle", lastFiredCandle)

    companion object {
        fun fromJson(o: JSONObject) = Alert(
            id = o.getString("id"),
            symbol = o.getString("symbol"),
            rule = Rule.valueOf(o.getString("rule")),
            level = o.optDouble("level", 0.0),
            level2 = o.optDouble("level2", 20.0),
            timeframe = o.optString("timeframe", "15m"),
            soundUri = if (o.isNull("soundUri")) null else o.optString("soundUri"),
            soundName = o.optString("soundName", "Default alarm"),
            soundUri2 = if (o.isNull("soundUri2")) null else o.optString("soundUri2"),
            soundName2 = o.optString("soundName2", "Same as main sound"),
            enabled = o.optBoolean("enabled", true),
            lastFiredCandle = o.optLong("lastFiredCandle", 0L)
        )
    }
}

fun fmt(v: Double): String =
    if (v >= 1000) String.format(java.util.Locale.US, "%,.2f", v)
    else if (v >= 1) String.format(java.util.Locale.US, "%.4f", v).trimEnd('0').trimEnd('.')
    else String.format(java.util.Locale.US, "%.8f", v).trimEnd('0').trimEnd('.')

fun f1(v: Double): String = String.format(java.util.Locale.US, "%.1f", v)

/** Saves alerts on the phone and shares them between the screen and the background service. */
object AlertStore {
    private const val PREFS = "alerts"
    private const val KEY = "list"
    private val _alerts = MutableStateFlow<List<Alert>>(emptyList())
    val alerts: StateFlow<List<Alert>> = _alerts
    private var loaded = false

    @Synchronized
    fun load(ctx: Context) {
        if (loaded) return
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]")
        val arr = JSONArray(raw)
        _alerts.value = (0 until arr.length()).mapNotNull {
            runCatching { Alert.fromJson(arr.getJSONObject(it)) }.getOrNull()
        }
        loaded = true
    }

    @Synchronized
    private fun save(ctx: Context, list: List<Alert>) {
        _alerts.value = list
        val arr = JSONArray().apply { list.forEach { put(it.toJson()) } }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    fun upsert(ctx: Context, alert: Alert) {
        val list = _alerts.value.toMutableList()
        val i = list.indexOfFirst { it.id == alert.id }
        if (i >= 0) list[i] = alert else list.add(alert)
        save(ctx, list)
    }

    fun delete(ctx: Context, id: String) = save(ctx, _alerts.value.filterNot { it.id == id })
}

/** Live data written by the service and shown on screen. */
object LivePrices {
    val prices = MutableStateFlow<Map<String, Double>>(emptyMap())
    val status = MutableStateFlow<Map<String, String>>(emptyMap()) // alert id -> live RSI / trend line
    val connected = MutableStateFlow(false)
    val running = MutableStateFlow(false)
}
