package io.github.homeboxnfc.data

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** A release on GitHub that is newer than the installed app. */
data class AppUpdate(val version: String, val url: String, val notes: String)

/** Compares version names like "0.5.0", "v0.5.1" and "0.5.0-dev.17". */
object Versions {
    /** The numbers at the start: "0.5.0-dev.17" → [0, 5, 0]. */
    fun numbers(version: String): List<Int> =
        version.trim().removePrefix("v").substringBefore('-').substringBefore('+')
            .split('.').map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }

    /**
     * True if [latest] is a newer release than [current]. A test build ("0.5.0-dev.17") counts as
     * its release ("0.5.0"), so it isn't offered the version it was built as.
     */
    fun isNewer(latest: String, current: String): Boolean {
        val a = numbers(latest)
        val b = numbers(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** GitHub's generated release notes, made readable as plain text. */
    fun plainNotes(body: String): String = body.lines()
        .map { it.trim() }
        .filterNot { it.startsWith("**Full Changelog**") || it.startsWith("<!--") }
        .map { line ->
            line.removePrefix("## ").removePrefix("### ").removePrefix("# ")
                .replace(Regex("^[*-] "), "• ")
                .replace(Regex(" by @\\S+ in https://\\S+"), "")
                .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
        }
        .joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim()
}

/**
 * Checks GitHub once a day for a newer release, since the app isn't in an app store. Only asks
 * GitHub for the latest release; nothing about the phone or Homebox is sent.
 */
class UpdateChecker(private val context: Context, private val prefs: Prefs) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _available = MutableStateFlow(cached())
    /** The newer release, if the last check found one. */
    val available: StateFlow<AppUpdate?> = _available.asStateFlow()

    val currentVersion: String
        get() = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
        } catch (e: Exception) {
            "0"
        }

    private fun cached(): AppUpdate? {
        val v = prefs.updateLatestVersion
        if (v.isBlank() || !Versions.isNewer(v, currentVersion)) return null
        return AppUpdate(v, prefs.updateLatestUrl.ifBlank { RELEASES_URL }, prefs.updateLatestNotes)
    }

    /** Checks in the background if it's on and the last check was over a day ago. */
    fun checkIfDue() {
        if (!prefs.checkUpdates) return
        if (System.currentTimeMillis() - prefs.updateLastCheck < DAY_MS) return
        scope.launch { runCatching { check() } }
    }

    /** Checks now. Returns a line to show, e.g. "You have the latest version (0.5.0)." */
    suspend fun checkNow(): String = withContext(Dispatchers.IO) {
        try {
            val found = check()
            if (found != null) "Version ${found.version} is available." else "You have the latest version ($currentVersion)."
        } catch (e: Exception) {
            "Couldn't check GitHub: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun turnedOff() {
        _available.value = null
    }

    private fun check(): AppUpdate? {
        val request = Request.Builder()
            .url(LATEST_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "homebox-nfc")
            .build()
        val json = http.newCall(request).execute().use { response ->
            if (response.code == 404) {
                // No release published yet.
                prefs.updateLastCheck = System.currentTimeMillis()
                return null
            }
            if (!response.isSuccessful) error("GitHub answered ${response.code}")
            JSONObject(response.body.string())
        }
        val version = json.optString("tag_name").removePrefix("v")
        prefs.updateLastCheck = System.currentTimeMillis()
        if (version.isBlank()) return null
        prefs.updateLatestVersion = version
        prefs.updateLatestUrl = json.optString("html_url").ifBlank { RELEASES_URL }
        prefs.updateLatestNotes = Versions.plainNotes(json.optString("body"))
        val found = cached()
        _available.value = found
        return found
    }

    companion object {
        const val RELEASES_URL = "https://github.com/airlie/homebox-nfc/releases"
        private const val LATEST_API = "https://api.github.com/repos/airlie/homebox-nfc/releases/latest"
        private const val DAY_MS = 24L * 60 * 60 * 1000
    }
}
