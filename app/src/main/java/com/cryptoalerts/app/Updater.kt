package com.cryptoalerts.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * Checks GitHub for a newer build of this app and installs it.
 * Every push to the repository builds a new APK and publishes it as a GitHub release.
 */
object Updater {
    data class Release(val build: Int, val notes: String, val apkUrl: String)

    sealed class State {
        object Idle : State()
        object Checking : State()
        object UpToDate : State()
        data class Available(val release: Release) : State()
        data class Downloading(val percent: Int) : State()
        data class Error(val message: String) : State()
    }

    val state = MutableStateFlow<State>(State.Idle)
    private val http = OkHttpClient()

    val currentBuild: Int get() = BuildConfig.VERSION_CODE

    suspend fun check() {
        if (state.value is State.Checking || state.value is State.Downloading) return
        state.value = State.Checking
        state.value = withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .build()
                http.newCall(req).execute().use { resp ->
                    if (resp.code == 404) return@use State.UpToDate // no releases yet, or repo not public
                    if (!resp.isSuccessful) return@use State.Error("Update check failed (${resp.code})")
                    val o = JSONObject(resp.body!!.string())
                    val build = o.getString("tag_name").substringAfterLast("-").toIntOrNull() ?: 0
                    val assets = o.getJSONArray("assets")
                    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                        .firstOrNull { it.getString("name").endsWith(".apk") }
                        ?.getString("browser_download_url")
                    if (build > currentBuild && apk != null)
                        State.Available(Release(build, o.optString("body", "").trim(), apk))
                    else State.UpToDate
                }
            } catch (e: Exception) {
                State.Error("No connection to GitHub")
            }
        }
    }

    /** Downloads the APK and opens Android's installer. */
    suspend fun install(ctx: Context, release: Release) {
        val pm = ctx.packageManager
        if (!pm.canRequestPackageInstalls()) {
            // One-time permission: "Allow from this source"
            ctx.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return
        }
        state.value = State.Downloading(0)
        val file = withContext(Dispatchers.IO) {
            try {
                val dir = File(ctx.cacheDir, "updates").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val out = File(dir, "CryptoAlerts-${release.build}.apk")
                http.newCall(Request.Builder().url(release.apkUrl).build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext null
                    val body = resp.body!!
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        out.outputStream().use { output ->
                            val buf = ByteArray(64 * 1024)
                            var done = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                                done += n
                                if (total > 0) state.value = State.Downloading((done * 100 / total).toInt())
                            }
                        }
                    }
                }
                out
            } catch (e: Exception) {
                null
            }
        }
        if (file == null) {
            state.value = State.Error("Download failed, try again")
            return
        }
        state.value = State.Available(release)
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", file)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }
}
