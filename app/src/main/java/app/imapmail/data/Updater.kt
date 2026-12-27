package app.imapmail.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import app.imapmail.BuildConfig
import app.imapmail.bg.InstallReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class Update(val versionCode: Long, val name: String, val apkUrl: String, val notes: String)

/**
 * In-app updates from the GitHub releases of a public repository. A release is tagged "v<versionCode>"
 * and carries one .apk. Android itself refuses an APK that is not signed with the installed app's key.
 */
object Updater {

    private const val PREFS = "updates"
    private const val DAY_MS = 24 * 60 * 60 * 1000L

    fun repo(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("repo", null) ?: BuildConfig.UPDATE_REPO

    fun setRepo(ctx: Context, repo: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("repo", repo.trim()).apply()
    }

    /** True at most once a day, for the automatic check at start. */
    fun dueForCheck(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - p.getLong("checked", 0L) < DAY_MS) return false
        p.edit().putLong("checked", now).apply()
        return true
    }

    private fun open(url: String): HttpURLConnection {
        require(url.startsWith("https://")) { "Updates must use https" }
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "PatronoraMail")
        }
    }

    /** The newer release, or null when this version is current. */
    suspend fun check(ctx: Context): Update? = withContext(Dispatchers.IO) {
        val repo = repo(ctx)
        require(Regex("[\\w.-]+/[\\w.-]+").matches(repo)) { "Set the update repository first (owner/name)" }
        val c = open("https://api.github.com/repos/$repo/releases/latest")
        try {
            check(c.responseCode == 200) { "No release found (HTTP ${c.responseCode})" }
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            val code = o.getString("tag_name").removePrefix("v").toLongOrNull() ?: error("Unrecognised release tag")
            val installed = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
            if (code <= installed) return@withContext null
            val assets = o.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") } ?: error("The release has no APK")
            Update(code, o.optString("name"), apk.getString("browser_download_url"), o.optString("body"))
        } finally {
            c.disconnect()
        }
    }

    /** Downloads the APK and hands it to Android's installer, which asks the person to confirm. */
    suspend fun downloadAndInstall(ctx: Context, update: Update, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        val file = File(ctx.cacheDir, "update.apk")
        val c = open(update.apkUrl)
        try {
            check(c.responseCode == 200) { "Download failed (HTTP ${c.responseCode})" }
            val total = c.contentLengthLong
            var done = 0L
            c.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        done += n
                        if (total > 0) progress((done * 100 / total).toInt())
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        val info = ctx.packageManager.getPackageArchiveInfo(file.path, PackageManager.GET_META_DATA)
        check(info?.packageName == ctx.packageName) { "The downloaded file is not this app" }
        install(ctx, file)
    }

    private fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val id = installer.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        installer.openSession(id).use { session ->
            session.openWrite("app.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val result = PendingIntent.getBroadcast(
                ctx, id, Intent(ctx, InstallReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(result.intentSender)
        }
    }
}
