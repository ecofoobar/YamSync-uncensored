package io.github.audiz.censor

import io.github.audiz.AppConfigKeys
import io.github.audiz.AppContextHolder
import io.github.audiz.loadAppConfig
import io.github.audiz.saveAppConfig
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Подмена зацензуренных треков по базе F_ckCensor на Android.
 *
 * Список `list_v2.json` скачивается с GitHub, разбирается общим [CensorListParser] и кладётся
 * в личную папку приложения. При запуске сначала читается кэш, затем список обновляется
 * в фоне раз в час. Если GitHub недоступен — работает последняя копия, а при её отсутствии
 * играют оригиналы.
 */
fun installAndroidCensor() {
    CensorProvider.api = AndroidCensorApi
    AndroidCensorApi.initialize()
}

object AndroidCensorApi : CensorApi {

    override val isSupported: Boolean = true

    private const val LIST_URL =
        "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/list_v2.json"
    private const val CACHE_DIR = "fckcensor"
    private const val CACHE_FILE = "list_v2.json"
    private const val ETAG_FILE = "list_v2.etag"
    private const val REFRESH_MS = 60L * 60L * 1000L
    private const val RETRY_MS = 5L * 60L * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile private var started = false
    @Volatile private var enabled = true
    @Volatile private var data: CensorData? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastUpdated: Long = 0L
    private var refreshJob: Job? = null

    override fun initialize() {
        if (started) return
        synchronized(lock) {
            if (started) return
            started = true
        }
        enabled = loadAppConfig(AppConfigKeys.CENSOR_ENABLED) != "false"
        if (!AppContextHolder.isReady()) {
            started = false
            return
        }
        AppLogger.i("FckCensor", "Инициализация базы замен (включена: $enabled)")
        scope.launch {
            loadCache()
            while (isActive) {
                refreshInternal()
                delay(if (lastError == null) REFRESH_MS else RETRY_MS)
            }
        }
    }

    override fun setEnabled(enabled: Boolean) {
        this.enabled = enabled
        saveAppConfig(AppConfigKeys.CENSOR_ENABLED, enabled.toString())
        AppLogger.i("FckCensor", "Подмена цензуры: ${if (enabled) "включена" else "выключена"}")
        if (enabled && data == null && AppContextHolder.isReady()) {
            refresh()
        }
    }

    override fun isEnabled(): Boolean = enabled

    override fun replacementUrl(trackId: String): String? {
        if (!enabled) return null
        ensureStarted()
        return data?.replacements?.get(trackId.censorBaseId())
    }

    override fun trackMeta(trackId: String): CensorTrackMeta? {
        if (!enabled) return null
        ensureStarted()
        return data?.tracks?.get(trackId.censorBaseId())
    }

    override fun albumMeta(albumId: String): CensorAlbumMeta? {
        if (!enabled) return null
        ensureStarted()
        return data?.albums?.get(albumId.censorBaseId())
    }

    override fun trackAlbum(trackId: String): String? {
        if (!enabled) return null
        ensureStarted()
        return data?.trackAlbums?.get(trackId.censorBaseId())
    }

    override fun artistTrackInsertions(artistId: String): List<CensorTrackInsertion> {
        if (!enabled) return emptyList()
        ensureStarted()
        return data?.artistTracks?.get(artistId.censorBaseId()).orEmpty()
    }

    override fun isCustomTrackId(trackId: String): Boolean =
        CensorListParser.isCustomTrackId(trackId)

    override fun statusText(): String {
        if (!enabled) return "Выключено"
        val d = data
        if (d == null || d.replacements.isEmpty()) {
            return if (lastError != null) "База замен недоступна" else "Загружаем базу замен…"
        }
        val count = d.replacements.size
        val base = "$count ${plural(count, "замена", "замены", "замен")}"
        val suffix = when {
            lastError != null -> "нет связи"
            lastUpdated > 0L -> ago(System.currentTimeMillis() - lastUpdated)
            else -> ""
        }
        return if (suffix.isBlank()) base else "$base · $suffix"
    }

    override fun refresh() {
        ensureStarted()
        if (!AppContextHolder.isReady()) return
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch { refreshInternal() }
    }

    private fun ensureStarted() {
        if (!started && AppContextHolder.isReady()) initialize()
    }

    // ---------- обновление и кэш ----------

    private fun refreshInternal() {
        val connection = try {
            (URL(LIST_URL).openConnection() as HttpURLConnection).apply {
                connectTimeout = 30_000
                readTimeout = 40_000
                instanceFollowRedirects = true
                useCaches = false
                setRequestProperty("User-Agent", "YamSync")
                readEtag()?.takeIf { it.isNotBlank() }?.let { setRequestProperty("If-None-Match", it) }
            }
        } catch (t: Throwable) {
            setError("не открывается соединение: ${t.message}")
            return
        }

        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_MODIFIED) {
                lastUpdated = System.currentTimeMillis()
                lastError = null
                return
            }
            if (code !in 200..299) {
                setError("HTTP $code")
                return
            }
            val text = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsed = CensorListParser.parse(text)
            if (parsed == null || parsed.replacements.isEmpty()) {
                setError("в списке нет замен")
                return
            }
            data = parsed
            lastUpdated = System.currentTimeMillis()
            lastError = null
            saveCache(text, connection.getHeaderField("ETag"))
            AppLogger.i("FckCensor", "База замен обновлена: ${parsed.replacements.size} замен")
        } catch (t: Throwable) {
            setError(t.message ?: t.toString())
        } finally {
            connection.disconnect()
        }
    }

    private fun loadCache() {
        val file = cacheFile() ?: return
        if (!file.exists()) return
        try {
            val parsed = CensorListParser.parse(file.readText(Charsets.UTF_8))
            if (parsed != null && parsed.replacements.isNotEmpty()) {
                data = parsed
                lastUpdated = file.lastModified()
                AppLogger.i("FckCensor", "База замен прочитана из кэша: ${parsed.replacements.size} замен")
            }
        } catch (t: Throwable) {
            AppLogger.e("FckCensor", "Не удалось прочитать кэш базы замен: ${t.message}", t)
        }
    }

    private fun saveCache(text: String, etag: String?) {
        try {
            val dir = cacheDir() ?: return
            dir.mkdirs()
            val tmp = File(dir, "$CACHE_FILE.tmp")
            tmp.writeText(text, Charsets.UTF_8)
            val target = File(dir, CACHE_FILE)
            if (target.exists()) target.delete()
            tmp.renameTo(target)
            etag?.takeIf { it.isNotBlank() }?.let { File(dir, ETAG_FILE).writeText(it) }
        } catch (t: Throwable) {
            AppLogger.e("FckCensor", "Не удалось сохранить кэш базы замен: ${t.message}", t)
        }
    }

    private fun readEtag(): String? = try {
        cacheDir()?.let { File(it, ETAG_FILE) }?.takeIf { it.exists() }?.readText()?.trim()
    } catch (_: Throwable) {
        null
    }

    private fun cacheDir(): File? = contextFilesDir()?.let { File(it, CACHE_DIR) }

    private fun cacheFile(): File? = cacheDir()?.let { File(it, CACHE_FILE) }

    private fun contextFilesDir(): File? = try {
        if (AppContextHolder.isReady()) AppContextHolder.appContext.filesDir else null
    } catch (_: Throwable) {
        null
    }

    private fun setError(message: String) {
        lastError = message
        AppLogger.e("FckCensor", "База замен: $message")
    }

    private fun plural(count: Int, one: String, few: String, many: String): String {
        val mod10 = count % 10
        val mod100 = count % 100
        return when {
            mod10 == 1 && mod100 != 11 -> one
            mod10 in 2..4 && mod100 !in 12..14 -> few
            else -> many
        }
    }

    private fun ago(millis: Long): String = when {
        millis < 0L -> ""
        millis < 120_000L -> "только что"
        millis < 3_600_000L -> "${millis / 60_000L} мин назад"
        millis < 86_400_000L -> "${millis / 3_600_000L} ч назад"
        else -> "${millis / 86_400_000L} дн назад"
    }
}
