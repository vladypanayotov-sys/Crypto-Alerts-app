package com.cryptoalerts.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException

private val Bull = Color(0xFF26A69A)
private val Bear = Color(0xFFEF5350)
private val Bounce = Color(0xFFFFB300)

enum class Screen { HOME, COMPASS, SPOTLIGHT }

/** Top level: switches between the home screen and the two scanner pages, and owns the alert editor. */
@Composable
fun App() {
    val ctx = LocalContext.current
    var screen by rememberSaveable { mutableStateOf(Screen.HOME) }
    var editing by remember { mutableStateOf<Alert?>(null) }
    BackHandler(enabled = screen != Screen.HOME) { screen = Screen.HOME }

    when (screen) {
        Screen.HOME -> HomeScreen(onOpen = { screen = it }, onEdit = { editing = it })
        Screen.COMPASS -> CompassScreen(onBack = { screen = Screen.HOME }, onAddAlert = { editing = it })
        Screen.SPOTLIGHT -> SpotlightScreen(onBack = { screen = Screen.HOME }, onAddAlert = { editing = it })
    }

    editing?.let { draft ->
        AlertDialogEditor(
            initial = draft,
            onDismiss = { SoundPlayer.stop(); editing = null },
            onSave = { saved ->
                SoundPlayer.stop()
                AlertStore.upsert(ctx, saved.copy(lastFiredCandle = 0))
                if (saved.enabled && !LivePrices.running.value) PriceService.start(ctx)
                editing = null
            }
        )
    }
}

/** A BackBurner alert for a coin found by a scanner, ready to save. */
private fun backBurnerDraft(symbol: String, bull: Boolean, tf: ScanTf) = Alert(
    symbol = symbol,
    rule = if (bull) Rule.BACKBURNER else Rule.BEAR_BACKBURNER,
    level = if (bull) 30.0 else 70.0,
    timeframe = tf.bbTimeframe ?: "1h"
)

// =====================================================================================
// Shared pieces
// =====================================================================================

@Composable
fun MenuCard(icon: String, title: String, subtitle: String, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(icon, fontSize = 26.sp)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text(subtitle, fontSize = 12.sp, color = Color.Gray)
            }
            Text("›", fontSize = 26.sp, color = Color.Gray)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageScaffold(title: String, onBack: () -> Unit, onRefresh: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = { Text(title, fontWeight = FontWeight.Bold) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = { if (onRefresh != null) IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, "Refresh") } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { pad -> Column(Modifier.padding(pad).padding(horizontal = 16.dp), content = content) }
}

@Composable
private fun ModeButtons(left: String, right: String, leftSelected: Boolean, onLeft: () -> Unit, onRight: () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ModeBox(left, leftSelected, Bull, Modifier.weight(1f), onLeft)
        ModeBox(right, !leftSelected, Bear, Modifier.weight(1f), onRight)
    }
}

@Composable
private fun ModeBox(text: String, selected: Boolean, color: Color, modifier: Modifier, onClick: () -> Unit, fontSize: Int = 18) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier.height(58.dp).clip(shape)
            .background(if (selected) color else MaterialTheme.colorScheme.surface)
            .border(2.dp, color, shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontWeight = FontWeight.Bold, fontSize = fontSize.sp, textAlign = TextAlign.Center,
            lineHeight = (fontSize + 2).sp, color = if (selected) Color.White else color)
    }
}

/** The table of timeframes to pick from. */
@Composable
private fun TimeframeGrid(selected: ScanTf?, onPick: (ScanTf) -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SCAN_TFS.chunked(5).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { tf ->
                    val sel = tf == selected
                    Box(
                        Modifier.weight(1f).height(40.dp).clip(shape)
                            .background(if (sel) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface)
                            .border(1.dp, if (sel) MaterialTheme.colorScheme.primary else Color(0xFF363A45), shape)
                            .clickable { onPick(tf) },
                        contentAlignment = Alignment.Center
                    ) { Text(tf.label, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal, fontSize = 14.sp) }
                }
                repeat(5 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun ScanProgress(done: Int, total: Int) {
    Column(Modifier.fillMaxWidth().padding(vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(if (total == 0) "Loading Binance markets…" else "Scanning Binance… $done / $total coins", color = Color.LightGray)
        Spacer(Modifier.height(8.dp))
        if (total > 0) LinearProgressIndicator(progress = { done.toFloat() / total }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, color = Color.Gray, fontSize = 14.sp, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp))
}

private fun trendChip(t: Trend) = when (t) {
    Trend.UP -> "▲"
    Trend.DOWN -> "▼"
    Trend.SIDE -> "▬"
}

private fun trendColor(t: Trend) = when (t) {
    Trend.UP -> Bull
    Trend.DOWN -> Bear
    Trend.SIDE -> Color.Gray
}
private fun pct(v: Double) = String.format(java.util.Locale.US, "%+.2f%%", v)

private fun cap(v: Double) = when {
    v >= 1e9 -> String.format(java.util.Locale.US, "\$%.1fB", v / 1e9)
    else -> String.format(java.util.Locale.US, "\$%.0fM", v / 1e6)
}

@Composable
private fun CoinRow(title: String, price: Double, change: Double, detail: @Composable () -> Unit, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                detail()
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(fmt(price), fontSize = 14.sp)
                Text(pct(change) + " 24h", fontSize = 12.sp, color = if (change >= 0) Bull else Bear)
            }
        }
    }
}

/** Runs a scan whenever the timeframe or refresh counter changes; cancels the old scan if the choice changes. */
@Composable
private fun <T> rememberScan(tf: ScanTf?, refresh: Int, run: suspend (ScanTf, Boolean, (Int, Int) -> Unit) -> List<T>): ScanState<T> {
    var state by remember { mutableStateOf(ScanState<T>()) }
    LaunchedEffect(tf, refresh) {
        if (tf == null) return@LaunchedEffect
        state = ScanState(loading = true)
        state = try {
            ScanState(items = run(tf, refresh > 0) { d, t -> state = state.copy(done = d, total = t) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ScanState(error = "Couldn't reach Binance. Check your internet and tap ↻.")
        }
    }
    return state
}

data class ScanState<T>(
    val loading: Boolean = false, val done: Int = 0, val total: Int = 0,
    val items: List<T>? = null, val error: String? = null
)

// =====================================================================================
// Trend Compass
// =====================================================================================

@Composable
fun CompassScreen(onBack: () -> Unit, onAddAlert: (Alert) -> Unit) {
    var bull by rememberSaveable { mutableStateOf(true) }
    var tfLabel by rememberSaveable { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val tf = SCAN_TFS.firstOrNull { it.label == tfLabel }
    val scan = rememberScan(tf, refresh) { t, force, p -> Scanner.compass(t, force, p) }

    PageScaffold("🧭 Trend Compass", onBack, onRefresh = if (tf != null) ({ refresh += 1 }) else null) {
        ModeButtons("Bull", "Bear", bull, { bull = true }, { bull = false })
        Spacer(Modifier.height(12.dp))
        TimeframeGrid(tf) { tfLabel = it.label }
        Spacer(Modifier.height(10.dp))

        when {
            tf == null -> Hint("Pick Bull or Bear, then a timeframe, to see the 20 strongest Binance coins " +
                "in an ${if (bull) "uptrend" else "downtrend"} on that timeframe (market cap ≥ \$20M).")
            scan.loading -> ScanProgress(scan.done, scan.total)
            scan.error != null -> Hint(scan.error)
            scan.items != null -> {
                val want = if (bull) Trend.UP else Trend.DOWN
                // Strength = how far price is from its EMA21 in the trend direction
                val all = scan.items.filter { it.trend == want }
                    .sortedByDescending { if (bull) it.distPct else -it.distPct }
                val list = all.take(Scanner.TOP)
                Text(
                    "Top ${list.size} strongest ${tf.label} ${if (bull) "uptrends" else "downtrends"}",
                    fontWeight = FontWeight.Bold, color = if (bull) Bull else Bear
                )
                Text("${all.size} of ${scan.items.size} coins (market cap ≥ \$20M) are in this trend · " +
                    "tap a coin to set a ${if (bull) "Bull" else "Bear"} BackBurner alert",
                    fontSize = 12.sp, color = Color.Gray)
                Spacer(Modifier.height(8.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(list, key = { it.symbol }) { c ->
                        CoinRow(c.base, c.price, c.change, detail = {
                            Text("MC ${cap(c.marketCap)} · ${pct(c.distPct)} vs EMA21", fontSize = 12.sp, color = Color.Gray)
                        }, onClick = { onAddAlert(backBurnerDraft(c.symbol, bull, tf)) })
                    }
                }
            }
        }
    }
}

// =====================================================================================
// In the Spotlight
// =====================================================================================

@Composable
fun SpotlightScreen(onBack: () -> Unit, onAddAlert: (Alert) -> Unit) {
    // 0 = Uptrend, 1 = Downtrend ⭐ potential bounce, 2 = Downtrend
    var mode by rememberSaveable { mutableIntStateOf(0) }
    var tfLabel by rememberSaveable { mutableStateOf<String?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    val tf = SCAN_TFS.firstOrNull { it.label == tfLabel }
    val scan = rememberScan(tf, refresh) { t, force, p -> Scanner.spotlight(t, force, p) }
    val modeColor = when (mode) { 0 -> Bull; 1 -> Bounce; else -> Bear }

    PageScaffold("🔦 In the Spotlight", onBack, onRefresh = if (tf != null) ({ refresh += 1 }) else null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ModeBox("Uptrend", mode == 0, Bull, Modifier.weight(1f), { mode = 0 }, fontSize = 15)
            ModeBox("Downtrend\n⭐ Potential bounce", mode == 1, Bounce, Modifier.weight(1f), { mode = 1 }, fontSize = 13)
            ModeBox("Downtrend", mode == 2, Bear, Modifier.weight(1f), { mode = 2 }, fontSize = 15)
        }
        Spacer(Modifier.height(12.dp))
        TimeframeGrid(tf) { tfLabel = it.label }
        Spacer(Modifier.height(10.dp))

        when {
            tf == null -> Hint(
                when (mode) {
                    0 -> "Uptrend: coins in an uptrend on BOTH their USDT/USDC chart and their BTC chart — " +
                        "solid trending foundations. Pick a timeframe."
                    1 -> "Downtrend ⭐ Potential bounce: alts in a confirmed downtrend on their USDT/USDC chart whose " +
                        "BTC chart does NOT confirm the downtrend — strong against BTC, a potential reversal. Pick a timeframe."
                    else -> "Downtrend: coins in a downtrend on BOTH their USDT/USDC chart and their BTC chart. Pick a timeframe."
                }
            )
            scan.loading -> ScanProgress(scan.done, scan.total)
            scan.error != null -> Hint(scan.error)
            scan.items != null -> {
                // Uptrend: up on BOTH charts, strongest = furthest above EMA21 on both combined.
                // Downtrend (potential reversal): confirmed DOWNTREND on the USDT/USDC chart,
                // but the BTC chart does NOT confirm the downtrend (up or sideways) = strong vs BTC.
                // Strongest = biggest gap between the BTC chart and the USD chart.
                // Downtrend: down on BOTH charts, strongest = furthest below EMA21 on both combined.
                val all = when (mode) {
                    0 -> scan.items.filter { it.usdTrend == Trend.UP && it.btcTrend == Trend.UP }
                        .sortedByDescending { it.usdDist + it.btcDist }
                    1 -> scan.items.filter { it.usdTrend == Trend.DOWN && it.btcTrend != Trend.DOWN }
                        .sortedByDescending { it.btcDist - it.usdDist }
                    else -> scan.items.filter { it.usdTrend == Trend.DOWN && it.btcTrend == Trend.DOWN }
                        .sortedBy { it.usdDist + it.btcDist }
                }
                val list = all.take(Scanner.TOP)
                Text(
                    when (mode) {
                        0 -> "Top ${list.size} strongest: up on both USD and BTC charts · ${tf.label}"
                        1 -> "Top ${list.size} ⭐ potential bounces: USD downtrend, BTC not · ${tf.label}"
                        else -> "Top ${list.size} strongest: down on both USD and BTC charts · ${tf.label}"
                    },
                    fontWeight = FontWeight.Bold, color = modeColor
                )
                Text("${all.size} of ${scan.items.size} coins (market cap ≥ \$20M) match · tap a coin to set an alert",
                    fontSize = 12.sp, color = Color.Gray)
                Spacer(Modifier.height(8.dp))
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                    items(list, key = { it.base }) { c ->
                        CoinRow(c.base, c.price, c.change, detail = {
                            Text("MC ${cap(c.marketCap)}", fontSize = 12.sp, color = Color.Gray)
                            Row {
                                Text("${c.usdSymbol.removePrefix(c.base)} ${trendChip(c.usdTrend)}",
                                    fontSize = 13.sp, color = trendColor(c.usdTrend), fontWeight = FontWeight.Bold)
                                Text("   ·   ", fontSize = 13.sp, color = Color.Gray)
                                Text("BTC ${trendChip(c.btcTrend)}",
                                    fontSize = 13.sp, color = trendColor(c.btcTrend), fontWeight = FontWeight.Bold)
                            }
                        }, onClick = {
                            // USD chart up → look for higher lows; USD chart down → look for lower highs
                            onAddAlert(backBurnerDraft(c.usdSymbol, c.usdTrend == Trend.UP, tf))
                        })
                    }
                }
            }
        }
    }
}
