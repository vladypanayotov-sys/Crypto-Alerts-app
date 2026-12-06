package com.cryptoalerts.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Runs in the background, keeps a live connection to Binance's free market-data stream,
 * checks every candle against your alerts and plays the alert's sound when one fires.
 */
class PriceService : Service() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_STOP_SOUND = "stop_sound"
        private const val CH_MONITOR = "monitor"
        private const val CH_ALERTS = "alerts_v1"
        private const val ONGOING_ID = 1
        private const val WS_BASE = "wss://data-stream.binance.vision/stream?streams="
        private const val REST_BASE = "https://data-api.binance.vision/api/v3/klines"

        private const val PREFS = "monitor"
        private const val KEY_WANTED = "wanted"

        /** True when the user switched Live on and has not tapped Stop since. */
        fun wanted(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WANTED, false)

        private fun setWanted(ctx: Context, on: Boolean) =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_WANTED, on).apply()

        fun start(ctx: Context) {
            setWanted(ctx, true)
            launch(ctx)
        }

        /** Only the Stop button calls this, so Live stays off only when the user chose it. */
        fun stop(ctx: Context) {
            setWanted(ctx, false)
            ctx.startService(Intent(ctx, PriceService::class.java).setAction(ACTION_STOP))
        }

        /** Brings Live back after an app update, a phone restart, or the phone closing it to save battery. */
        fun ensureRunning(ctx: Context) {
            if (wanted(ctx) && !LivePrices.running.value) launch(ctx)
        }

        private fun launch(ctx: Context) {
            try {
                ctx.startForegroundService(Intent(ctx, PriceService::class.java).setAction(ACTION_START))
            } catch (e: Exception) {
                // Android refused a background start; it will start next time the app is opened
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val engine = RuleEngine()
    private var socket: WebSocket? = null
    private var currentStreams: Set<String> = emptySet()
    private var generation = 0
    private var reconnectJob: Job? = null
    private var backoffMs = 2_000L
    private var wakeLock: PowerManager.WakeLock? = null
    private var stopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AlertStore.load(this)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopping = true
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_SOUND -> {
                SoundPlayer.stop()
                return START_STICKY
            }
        }
        goForeground("Connecting…")
        if (!LivePrices.running.value) {
            LivePrices.running.value = true
            acquireWakeLock()
            // Reconnect whenever the set of needed streams changes (alert added, removed, switched off)
            scope.launch {
                AlertStore.alerts
                    .map { list -> streamsFor(list) }
                    .distinctUntilChanged()
                    .collect { streams -> connect(streams) }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopping = true
        LivePrices.running.value = false
        LivePrices.connected.value = false
        socket?.close(1000, "bye")
        scope.cancel()
        SoundPlayer.stop()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    // ---------------------------------------------------------------- connection

    private fun streamsFor(list: List<Alert>): Set<String> =
        list.filter { it.enabled }
            .flatMap { a -> a.intervals.map { "${a.symbol.lowercase()}@kline_$it" } }
            .toSortedSet()

    @Synchronized
    private fun connect(streams: Set<String>) {
        reconnectJob?.cancel()
        socket?.close(1000, "reload")
        socket = null
        currentStreams = streams
        val gen = ++generation
        LivePrices.connected.value = false

        if (streams.isEmpty()) {
            updateOngoing("No active alerts")
            return
        }
        scope.launch {
            seedHistory(streams)
            if (gen != generation) return@launch
            val url = WS_BASE + streams.joinToString("/")
            socket = http.newWebSocket(Request.Builder().url(url).build(), Listener(gen))
        }
    }

    /** Loads recent candle history for every stream so RSI and EMA are ready immediately. */
    private fun seedHistory(streams: Set<String>) {
        val now = System.currentTimeMillis()
        for (s in streams) {
            val symbol = s.substringBefore("@").uppercase()
            val interval = s.substringAfter("@kline_")
            try {
                val req = Request.Builder()
                    .url("$REST_BASE?symbol=$symbol&interval=$interval&limit=500").build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val arr = JSONArray(resp.body!!.string())
                    val candles = (0 until arr.length()).map { i ->
                        val k = arr.getJSONArray(i)
                        Candle(
                            k.getLong(0), k.getString(1).toDouble(), k.getString(2).toDouble(),
                            k.getString(3).toDouble(), k.getString(4).toDouble(),
                            closed = k.getLong(6) < now
                        )
                    }
                    synchronized(engine) { engine.seed(symbol, interval, candles) }
                }
            } catch (_: Exception) { /* network hiccup: history fills up from the live stream */ }
        }
    }

    private fun scheduleReconnect(gen: Int) {
        if (stopping || gen != generation) return
        LivePrices.connected.value = false
        updateOngoing("Reconnecting…")
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
            if (gen == generation) connect(currentStreams)
        }
    }

    private inner class Listener(private val gen: Int) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (gen != generation) return
            backoffMs = 2_000L
            LivePrices.connected.value = true
            val n = AlertStore.alerts.value.count { it.enabled }
            updateOngoing("Watching $n alert${if (n == 1) "" else "s"}")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (gen != generation) return
            try {
                handleMessage(text)
            } catch (_: Exception) { }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = scheduleReconnect(gen)
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = scheduleReconnect(gen)
    }

    // ---------------------------------------------------------------- rules

    private fun handleMessage(text: String) {
        val data = JSONObject(text).optJSONObject("data") ?: return
        if (data.optString("e") != "kline") return
        val symbol = data.getString("s")
        val k = data.getJSONObject("k")
        val interval = k.getString("i")
        val candle = Candle(
            openTime = k.getLong("t"),
            open = k.getString("o").toDouble(),
            high = k.getString("h").toDouble(),
            low = k.getString("l").toDouble(),
            close = k.getString("c").toDouble(),
            closed = k.getBoolean("x")
        )
        LivePrices.prices.value = LivePrices.prices.value + (symbol to candle.close)

        val (hits, status) = synchronized(engine) {
            engine.onCandle(symbol, interval, candle, AlertStore.alerts.value) to HashMap(engine.status)
        }
        LivePrices.status.value = status
        for (h in hits) fire(h)
    }

    private fun fire(hit: Hit) {
        val a = hit.alert
        // Level alerts switch off after firing; patterns remember the candle so they fire once per candle
        if (!a.rule.hasIdeal) {
            val updated = if (a.rule.oneShot) a.copy(enabled = false) else a.copy(lastFiredCandle = hit.candleTime)
            AlertStore.upsert(this, updated)
        }

        SoundPlayer.play(this, if (hit.ideal && a.soundUri2 != null) a.soundUri2 else a.soundUri)

        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopSound = PendingIntent.getService(
            this, 1, Intent(this, PriceService::class.java).setAction(ACTION_STOP_SOUND),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = NotificationCompat.Builder(this, CH_ALERTS)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle((if (hit.ideal) "⭐ IDEAL · " else "") + "${a.symbol} · ${a.rule.label}")
            .setContentText(hit.message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(hit.message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setContentIntent(open)
            .setDeleteIntent(stopSound)
            .addAction(0, "Stop sound", stopSound)
            .setAutoCancel(true)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), n)
        }
    }

    // ---------------------------------------------------------------- notifications

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_MONITOR, "Price monitor", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while alerts are being watched"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERTS, "Price alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Fired alerts (the app plays each alert's own sound)"
                setSound(null, null)       // the app plays the custom sound itself
                enableVibration(false)     // and vibrates itself
            }
        )
    }

    private fun ongoing(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH_MONITOR)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Crypto Alerts")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun goForeground(text: String) {
        ServiceCompat.startForeground(
            this, ONGOING_ID, ongoing(text),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
    }

    private fun updateOngoing(text: String) {
        if (stopping) return
        runCatching { getSystemService(NotificationManager::class.java).notify(ONGOING_ID, ongoing(text)) }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CryptoAlerts::monitor").apply {
            setReferenceCounted(false)
            acquire()
        }
    }
}
