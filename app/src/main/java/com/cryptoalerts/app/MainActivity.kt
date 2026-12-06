package com.cryptoalerts.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val Green = Color(0xFF26A69A)
private val Red = Color(0xFFEF5350)

class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        AlertStore.load(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF2962FF),
                    background = Color(0xFF131722),
                    surface = Color(0xFF1E222D),
                    surfaceVariant = Color(0xFF2A2E39)
                )
            ) { App() }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(onOpen: (Screen) -> Unit, onEdit: (Alert) -> Unit) {
    val ctx = LocalContext.current
    val alerts by AlertStore.alerts.collectAsStateWithLifecycle()
    val prices by LivePrices.prices.collectAsStateWithLifecycle()
    val statuses by LivePrices.status.collectAsStateWithLifecycle()
    val running by LivePrices.running.collectAsStateWithLifecycle()
    val connected by LivePrices.connected.collectAsStateWithLifecycle()
    val update by Updater.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    // Check for a new build every time the app comes to the front, not only on a cold start
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        PriceService.ensureRunning(ctx)   // Live comes back on by itself unless the user tapped Stop
        scope.launch { Updater.check() }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Crypto Alerts", fontWeight = FontWeight.Bold)
                        Text("Build ${Updater.currentBuild}", fontSize = 12.sp, color = Color.Gray)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = {
                onEdit(Alert(symbol = "BTCUSDT", rule = Rule.BACKBURNER, level = 30.0, timeframe = "1h"))
            }) { Icon(Icons.Default.Add, "Add alert") }
        }
    ) { pad ->
        Column(Modifier.padding(pad).padding(horizontal = 16.dp)) {
            StatusCard(running, connected, onToggle = {
                if (running) PriceService.stop(ctx) else PriceService.start(ctx)
            })
            Spacer(Modifier.height(8.dp))
            MenuCard("🧭", "Trend Compass", "Which coins are trending up or down on each timeframe") { onOpen(Screen.COMPASS) }
            Spacer(Modifier.height(8.dp))
            MenuCard("🔦", "In the Spotlight", "Coin trend in its USDT/USDC pair vs its BTC pair") { onOpen(Screen.SPOTLIGHT) }
            UpdateCard(update,
                onCheck = { scope.launch { Updater.check() } },
                onInstall = { r -> scope.launch { Updater.install(ctx, r) } })
            BatteryHint()
            Spacer(Modifier.height(12.dp))
            if (alerts.isEmpty()) {
                Text(
                    "No alerts yet. Tap + to add one.",
                    color = Color.Gray, modifier = Modifier.padding(top = 24.dp)
                )
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 88.dp)) {
                items(alerts, key = { it.id }) { a ->
                    AlertRow(
                        a, prices[a.symbol], statuses[a.id],
                        onClick = { onEdit(a) },
                        onToggle = { on ->
                            AlertStore.upsert(ctx, a.copy(enabled = on, lastFiredCandle = 0))
                            if (on && !running) PriceService.start(ctx)
                        },
                        onDelete = { AlertStore.delete(ctx, a.id) }
                    )
                }
            }
        }
    }
}

@Composable
fun StatusCard(running: Boolean, connected: Boolean, onToggle: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(12.dp).clip(CircleShape).background(
                    when {
                        running && connected -> Green
                        running -> Color(0xFFFFB300)
                        else -> Color.Gray
                    }
                )
            )
            Spacer(Modifier.width(10.dp))
            Text(
                when {
                    running && connected -> "Live · watching Binance"
                    running -> "Connecting…"
                    else -> "Monitoring is off"
                },
                Modifier.weight(1f)
            )
            Button(onClick = onToggle) { Text(if (running) "Stop" else "Start") }
        }
    }
}

@SuppressLint("BatteryLife")
@Composable
fun BatteryHint() {
    val ctx = LocalContext.current
    val pm = ctx.getSystemService(PowerManager::class.java)
    var ignoring by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(ctx.packageName)) }
    if (!ignoring) {
        TextButton(onClick = {
            ctx.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
            )
            ignoring = true
        }) { Text("Allow running in background (recommended)") }
    }
}

@Composable
fun AlertRow(a: Alert, price: Double?, status: String?, onClick: () -> Unit, onToggle: (Boolean) -> Unit, onDelete: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(a.symbol, fontWeight = FontWeight.Bold, fontSize = 17.sp)
                    if (price != null) {
                        Spacer(Modifier.width(8.dp))
                        val color = if (a.rule.needsLevel && !a.rule.hasIdeal && a.rule != Rule.BIG_CANDLE)
                            (if (price >= a.level) Green else Red) else Color.LightGray
                        Text(fmt(price), color = color, fontSize = 14.sp)
                    }
                }
                Text(a.describe(), fontSize = 14.sp, color = Color.LightGray)
                if (status != null && a.enabled) Text(status, fontSize = 12.sp, color = Color(0xFF90CAF9))
                Text(
                    "🔔 ${a.soundName}" + if (a.rule.hasIdeal) "  ⭐ ${a.soundName2}" else "",
                    fontSize = 12.sp, color = Color.Gray
                )
            }
            Switch(checked = a.enabled, onCheckedChange = onToggle)
            IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, "Delete", tint = Color.Gray) }
        }
    }
}

@Composable
fun AlertDialogEditor(initial: Alert, onDismiss: () -> Unit, onSave: (Alert) -> Unit) {
    var symbol by remember { mutableStateOf(initial.symbol) }
    var rule by remember { mutableStateOf(initial.rule) }
    var levelText by remember { mutableStateOf(numText(initial.level)) }
    var level2Text by remember { mutableStateOf(numText(initial.level2)) }
    var timeframe by remember { mutableStateOf(initial.timeframe) }
    var soundUri by remember { mutableStateOf(initial.soundUri) }
    var soundName by remember { mutableStateOf(initial.soundName) }
    var soundUri2 by remember { mutableStateOf(initial.soundUri2) }
    var soundName2 by remember { mutableStateOf(initial.soundName2) }

    fun chooseRule(r: Rule) {
        val wasRsi = rule.hasIdeal
        rule = r
        if (r.isBackBurner && timeframe !in BB_PAIRS.keys) timeframe = "1h"
        if (!r.isBackBurner && timeframe !in TIMEFRAMES) timeframe = "15m"
        when {
            r == Rule.BEAR_BACKBURNER -> levelText = "70"     // RSI overbought level
            r.hasIdeal -> levelText = "30"                    // RSI oversold level
            wasRsi -> levelText = ""
        }
    }

    val level = levelText.replace(",", ".").toDoubleOrNull()
    val level2 = level2Text.replace(",", ".").toDoubleOrNull()
    val cleanSymbol = symbol.trim().uppercase().let {
        if (it.isNotEmpty() && !it.endsWith("USDT") && !it.endsWith("USDC") && !it.endsWith("BTC") &&
            !it.endsWith("ETH") && !it.endsWith("EUR") && !it.endsWith("FDUSD")
        ) it + "USDT" else it
    }
    // Is this pair traded on Binance, and what is its market cap?
    var coinInfo by remember { mutableStateOf<String?>(null) }
    var notTraded by remember { mutableStateOf(false) }
    LaunchedEffect(cleanSymbol) {
        coinInfo = null; notTraded = false
        if (cleanSymbol.length < 5) return@LaunchedEffect
        kotlinx.coroutines.delay(500)
        try {
            val m = Scanner.find(cleanSymbol)
            notTraded = m == null
            coinInfo = when {
                m == null -> "⚠ $cleanSymbol is not traded on Binance"
                m.marketCap <= 0 -> "✓ Traded on Binance · market cap unknown"
                m.marketCap < Scanner.MIN_MARKET_CAP -> "⚠ Market cap only \$${"%,.0f".format(m.marketCap / 1e6)}M — below \$20M"
                else -> "✓ Traded on Binance · market cap \$${"%,.0f".format(m.marketCap / 1e6)}M"
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            coinInfo = null // no connection: don't block saving
        }
    }

    val valid = cleanSymbol.length >= 5 && !notTraded &&
        (!rule.needsLevel || (level != null && level > 0)) &&
        (rule != Rule.SUPERSTACK || (level2 != null && level2 > 0))

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (AlertStore.alerts.value.any { it.id == initial.id }) "Edit alert" else "New alert") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = symbol, onValueChange = { symbol = it },
                    label = { Text("Coin (e.g. BTC, ETHUSDT)") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                    supportingText = {
                        Column {
                            if (cleanSymbol != symbol.trim().uppercase() && cleanSymbol.isNotEmpty()) Text("Will use $cleanSymbol")
                            coinInfo?.let { Text(it, color = if (it.startsWith("✓")) Green else Red) }
                        }
                    }
                )
                Picker("Condition", rule.label, Rule.entries.map { it.label }) { i -> chooseRule(Rule.entries[i]) }

                when (rule) {
                    Rule.BACKBURNER, Rule.BEAR_BACKBURNER -> {
                        val bull = rule == Rule.BACKBURNER
                        val keys = BB_PAIRS.keys.toList()
                        Picker(
                            if (bull) "Trend → oversold timeframe" else "Trend → overbought timeframe",
                            bbLabel(timeframe, bull), keys.map { bbLabel(it, bull) }
                        ) { i -> timeframe = keys[i] }
                        NumField(if (bull) "RSI oversold below" else "RSI overbought above", levelText) { levelText = it }
                        Text(
                            if (bull) "Fires when the trend timeframe is in an uptrend (price and EMA12 above EMA21) and " +
                                "the lower timeframe RSI goes oversold — a likely higher low. ⭐ Ideal when price also dips to the trend EMA12."
                            else "Fires when the trend timeframe is in a downtrend (price and EMA12 below EMA21) and " +
                                "the lower timeframe RSI goes overbought — the bounce likely ends in a lower high. ⭐ Ideal when price also reaches the trend EMA12.",
                            fontSize = 12.sp, color = Color.Gray
                        )
                    }
                    Rule.SUPERSTACK -> {
                        NumField("RSI oversold below (all 7 TFs)", levelText) { levelText = it }
                        NumField("⭐ Strong when average RSI below", level2Text) { level2Text = it }
                        Text(
                            "Timeframes: 5m, 15m, 30m, 1H, 4H, 12H, Daily — all must be oversold at the same time.",
                            fontSize = 12.sp, color = Color.Gray
                        )
                    }
                    else -> {
                        if (rule.needsLevel) NumField(if (rule == Rule.BIG_CANDLE) "Move size in %" else "Price level", levelText) { levelText = it }
                        if (rule.usesTimeframe) Picker("Timeframe", timeframe, TIMEFRAMES) { i -> timeframe = TIMEFRAMES[i] }
                    }
                }

                SoundChooser("Sound", soundName, soundUri) { u, n -> soundUri = u; soundName = n }
                if (rule.hasIdeal) {
                    SoundChooser(
                        if (rule.isBackBurner) "⭐ Ideal sound (touching EMA12)" else "⭐ Strong sound (teens)",
                        soundName2, soundUri2 ?: soundUri
                    ) { u, n -> soundUri2 = u; soundName2 = n }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = valid, onClick = {
                onSave(
                    initial.copy(
                        symbol = cleanSymbol, rule = rule, level = level ?: 0.0, level2 = level2 ?: 20.0,
                        timeframe = timeframe, soundUri = soundUri, soundName = soundName,
                        soundUri2 = soundUri2, soundName2 = soundName2, enabled = true
                    )
                )
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

private fun numText(v: Double) = if (v == 0.0) "" else v.toBigDecimal().stripTrailingZeros().toPlainString()

@Composable
fun NumField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
    )
}

/** Pick a built-in phone sound or any audio file, and test it. */
@Composable
fun SoundChooser(label: String, name: String, testUri: String?, onPicked: (String, String) -> Unit) {
    val ctx = LocalContext.current
    val ringtonePicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val uri: Uri? = res.data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            if (uri != null) onPicked(uri.toString(), RingtoneManager.getRingtone(ctx, uri)?.getTitle(ctx) ?: "Phone sound")
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val n = ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "Audio file"
            onPicked(uri.toString(), n)
        }
    }
    Column {
        Text("$label: $name", fontSize = 14.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(onClick = {
                ringtonePicker.launch(Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                    putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALL)
                    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                    putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, label)
                })
            }, contentPadding = PaddingValues(horizontal = 10.dp)) { Text("Phone sound", fontSize = 13.sp) }
            OutlinedButton(
                onClick = { filePicker.launch(arrayOf("audio/*")) },
                contentPadding = PaddingValues(horizontal = 10.dp)
            ) { Text("Audio file", fontSize = 13.sp) }
            IconButton(onClick = { SoundPlayer.play(ctx, testUri) }) { Icon(Icons.Default.PlayArrow, "Test sound") }
        }
    }
}

@Composable
fun Picker(label: String, current: String, options: List<String>, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, fontSize = 12.sp, color = Color.Gray)
        Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
                Text(current, Modifier.weight(1f))
                Text("▾")
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEachIndexed { i, o ->
                    DropdownMenuItem(text = { Text(o) }, onClick = { onPick(i); open = false })
                }
            }
        }
    }
}

@Composable
fun UpdateCard(state: Updater.State, onCheck: () -> Unit, onInstall: (Updater.Release) -> Unit) {
    when (state) {
        is Updater.State.Available, is Updater.State.Downloading -> {
            Spacer(Modifier.height(8.dp))
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF1B3A2F))) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    if (state is Updater.State.Available) {
                        Text("🚀 Update available: build ${state.release.build}", fontWeight = FontWeight.Bold)
                        if (state.release.notes.isNotBlank())
                            Text(state.release.notes, fontSize = 13.sp, color = Color.LightGray)
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { onInstall(state.release) }) { Text("Update now") }
                    } else if (state is Updater.State.Downloading) {
                        Text("Downloading update… ${state.percent}%")
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(progress = { state.percent / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
        is Updater.State.Error -> TextButton(onClick = onCheck) { Text("${state.message} · tap to retry", color = Color.Gray) }
        is Updater.State.UpToDate -> TextButton(onClick = onCheck) { Text("✓ Up to date · check again", color = Color.Gray, fontSize = 13.sp) }
        is Updater.State.Checking -> Text("Checking for updates…", color = Color.Gray, fontSize = 13.sp, modifier = Modifier.padding(12.dp))
        else -> {}
    }
}
