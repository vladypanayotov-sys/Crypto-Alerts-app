package com.cryptoalerts.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts Live after the phone restarts or the app is updated, if the user had it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                AlertStore.load(ctx)
                PriceService.ensureRunning(ctx)
            }
        }
    }
}
