package com.cryptoalerts.app

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Plays the alert's own sound at alarm volume, so it is heard even when notifications are quiet. */
object SoundPlayer {
    private const val MAX_PLAY_MS = 20_000L
    private var player: MediaPlayer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val stopRunnable = Runnable { stop() }

    fun defaultUri(): Uri =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

    @Synchronized
    fun play(ctx: Context, soundUri: String?) {
        stop()
        val uri = soundUri?.let { Uri.parse(it) } ?: defaultUri()
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                setDataSource(ctx.applicationContext, uri)
                setOnCompletionListener { stop() }
                prepare()
                start()
            }
            handler.postDelayed(stopRunnable, MAX_PLAY_MS)
        } catch (e: Exception) {
            // Sound file missing or unreadable: fall back to the default alarm
            if (soundUri != null) play(ctx, null)
        }
        vibrate(ctx)
    }

    @Synchronized
    fun stop() {
        handler.removeCallbacks(stopRunnable)
        player?.let {
            runCatching { if (it.isPlaying) it.stop() }
            it.release()
        }
        player = null
    }

    private fun vibrate(ctx: Context) {
        val v: Vibrator = if (Build.VERSION.SDK_INT >= 31)
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else @Suppress("DEPRECATION") (ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
        v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 400, 200, 400), -1))
    }
}
