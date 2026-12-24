package dev.kento.data.settings

import android.content.Context
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

data class KentoRelease(val tag: String, val notes: String, val apk: String?) {
    val page: String get() = ReleaseCheck.HOME + "/releases/tag/" + tag
    fun newerThan(version: String): Boolean {
        val latest = ReleaseCheck.parts(tag) ?: return false
        val current = ReleaseCheck.parts(version) ?: return false
        return latest.indices.firstOrNull { latest[it] != current[it] }?.let { latest[it] > current[it] } ?: false
    }
}

object ReleaseCheck {
    const val HOME = "https://github.com/emmzde/Kento"
    private const val ENDPOINT = "https://api.github.com/repos/emmzde/Kento/releases/latest"
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(15, TimeUnit.SECONDS).build()
    }
    private const val PREFERENCES = "kento.release"
    private const val KEY = "latest"
    private const val PERIODIC = "kento-release-weekly"
    private val format = Regex("""v?(\d{1,8})\.(\d{1,8})\.(\d{1,8})""")
    internal fun parts(tag: String) = format.matchEntire(tag)?.groupValues?.drop(1)?.map { it.toInt() }

    internal fun decode(raw: String): KentoRelease {
        val data = Json.parseToJsonElement(raw).jsonObject
        require(data["draft"]?.jsonPrimitive?.booleanOrNull != true && data["prerelease"]?.jsonPrimitive?.booleanOrNull != true)
        val tag = data.getValue("tag_name").jsonPrimitive.content
        require(parts(tag) != null)
        val apk = "$HOME/releases/download/$tag/Kento.apk"
        val hasAsset = (data["assets"] as? JsonArray).orEmpty().any {
            val item = it as? JsonObject ?: return@any false
            item["name"]?.jsonPrimitive?.content == "Kento.apk" && item["browser_download_url"]?.jsonPrimitive?.content == apk
        }
        return KentoRelease(tag, data["body"]?.jsonPrimitive?.contentOrNull.orEmpty().trim().take(12_000),
            apk.takeIf { hasAsset })
    }
    fun cached(context: Context): KentoRelease? {
        val cached = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).getString(KEY, null) ?: return null
        return runCatching { decode(cached) }.getOrNull()
    }
    /** The caller can replace transport in tests, never the release origin in user settings. */
    internal fun latest(client: OkHttpClient): Pair<String, KentoRelease> {
        val request = Request.Builder().url(ENDPOINT).header("Accept", "application/vnd.github+json").build()
        val raw = client.newCall(request).execute().use { response ->
            check(response.isSuccessful)
            val source = checkNotNull(response.body).source()
            require(!source.request(512L * 1024 + 1))
            source.readUtf8()
        }
        return raw to decode(raw)
    }
    suspend fun fetch(context: Context): KentoRelease = withContext(Dispatchers.IO) {
        val (raw, result) = latest(http)
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit().putString(KEY, raw).apply()
        result
    }
    fun schedule(context: Context, enabled: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!enabled) { wm.cancelUniqueWork(PERIODIC); return }
        val required = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        val request = PeriodicWorkRequestBuilder<ReleaseWorker>(7, TimeUnit.DAYS)
            .setInitialDelay(7, TimeUnit.DAYS).setConstraints(required).build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
    }
}

class ReleaseWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        return try {
            if (SettingsStore(applicationContext).profiles.first().weeklyUpdates) ReleaseCheck.fetch(applicationContext)
            Result.success()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Result.failure() }
    }
}
