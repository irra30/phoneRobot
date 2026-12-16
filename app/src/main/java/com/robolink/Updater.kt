package com.robolink

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Updates from GitHub Releases: every signed build of main is published as release v1.<run> with
 * RoboLink.apk (see .github/workflows/build-apk.yml). The version code is the run number, so a
 * release is newer when its number is above BuildConfig.VERSION_CODE. Android always asks the user
 * to confirm the install.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/irra30/phoneRobot/releases/latest"
    private const val ASSET = "RoboLink.apk"

    data class Release(val code: Int, val name: String, val url: String, val size: Long, val notes: String)

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val release: Release) : State
        data class Downloading(val release: Release, val percent: Int) : State
        data class Ready(val release: Release, val file: File) : State
        data class Failed(val message: String) : State
    }

    val state = MutableStateFlow<State>(State.Idle)

    /** "v1.23" -> 23 */
    fun codeOf(tag: String): Int? = Regex("""^v?\d+\.(\d+)$""").find(tag.trim())?.groupValues?.get(1)?.toIntOrNull()

    fun parseRelease(json: String): Release? {
        val o = JSONObject(json)
        val code = codeOf(o.optString("tag_name")) ?: return null
        val assets = o.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.optString("name") == ASSET) {
                return Release(code, o.optString("name").ifEmpty { "1.$code" }, a.getString("browser_download_url"),
                    a.optLong("size"), o.optString("body"))
            }
        }
        return null
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 20_000
        instanceFollowRedirects = true
        setRequestProperty("User-Agent", "RoboLink-Android")
    }

    suspend fun check() {
        if (state.value is State.Downloading || state.value is State.Checking) return
        state.value = State.Checking
        state.value = withContext(Dispatchers.IO) {
            try {
                val c = open(LATEST)
                c.setRequestProperty("Accept", "application/vnd.github+json")
                if (c.responseCode != 200) return@withContext State.Failed("בדיקת עדכון נכשלה (${c.responseCode})")
                val r = parseRelease(c.inputStream.bufferedReader().use { it.readText() })
                    ?: return@withContext State.Failed("לא נמצא קובץ התקנה בגרסה האחרונה")
                if (r.code > BuildConfig.VERSION_CODE) State.Available(r) else State.UpToDate
            } catch (e: Exception) {
                State.Failed("אין חיבור לאינטרנט? (${e.javaClass.simpleName})")
            }
        }
    }

    suspend fun download(ctx: Context, r: Release) {
        if (state.value is State.Downloading) return
        state.value = State.Downloading(r, 0)
        state.value = withContext(Dispatchers.IO) {
            val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() }
            val out = File(dir, "RoboLink-${r.code}.apk")
            try {
                val c = open(r.url)
                if (c.responseCode != 200) return@withContext State.Failed("ההורדה נכשלה (${c.responseCode})")
                val total = if (r.size > 0) r.size else c.contentLengthLong
                var done = 0L
                var lastPct = -1
                c.inputStream.use { input ->
                    out.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            o.write(buf, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else 0
                            if (pct != lastPct) { lastPct = pct; state.value = State.Downloading(r, pct) }
                        }
                    }
                }
                if (r.size > 0 && out.length() != r.size) {
                    out.delete()
                    return@withContext State.Failed("ההורדה נקטעה – נסה שוב")
                }
                State.Ready(r, out)
            } catch (e: Exception) {
                out.delete()
                State.Failed("ההורדה נכשלה (${e.javaClass.simpleName})")
            }
        }
    }

    /** Android 8+: the user must allow this app to install apps once. */
    fun canInstall(ctx: Context) = Build.VERSION.SDK_INT < 26 || ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) {
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Opens Android's installer for the downloaded APK (it updates the app in place). */
    fun install(ctx: Context, file: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", file)
        ctx.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
