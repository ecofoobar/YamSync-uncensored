@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)

package io.github.audiz.censor

import io.github.audiz.AppConfigKeys
import io.github.audiz.currentTimeMillis
import io.github.audiz.fileLastModifiedMs
import io.github.audiz.loadAppConfig
import io.github.audiz.readTextFile
import io.github.audiz.saveAppConfig
import io.github.audiz.util.AppLogger
import io.github.audiz.writeTextFileAtomic
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.HTTPMethod
import platform.Foundation.NSData
import platform.Foundation.NSFileManager
import platform.Foundation.NSHTTPURLResponse
import platform.Foundation.NSLock
import platform.Foundation.NSMutableURLRequest
import platform.Foundation.NSURL
import platform.Foundation.NSURLSession
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUserDomainMask
import platform.Foundation.dataTaskWithRequest
import platform.Foundation.getBytes
import platform.Foundation.setValue
import kotlin.coroutines.resume
import kotlin.concurrent.Volatile

/**
 * Подмена зацензуренных треков по базе F_ckCensor на iOS.
 *
 * Список `list_v2.json` скачивается через NSURLSession, разбирается общим [CensorListParser]
 * и кладётся в Application Support. При запуске сначала читается кэш, затем список
 * обновляется в фоне раз в час; без сети работает последняя копия.
 */
fun installIosCensor() {
    CensorProvider.api = IosCensorApi
    IosCensorApi.initialize()
}

object IosCensorApi : CensorApi {

    override val isSupported: Boolean = true

    private const val LIST_URL =
        "https://raw.githubusercontent.com/fcensor-data/FkCensorData/refs/heads/main/list_v2.json"
    private const val CACHE_DIR = "fckcensor"
    private const val CACHE_FILE = "list_v2.json"
    private const val ETAG_FILE = "list_v2.etag"
    private const val REFRESH_MS = 60L * 60L * 1000L
    private const val RETRY_MS = 5L * 60L * 1000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = NSLock()

    @Volatile private var started = false
    @Volatile private var enabled = true
    @Volatile private var data: CensorData? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastUpdated: Long = 0L
    private var refreshJob: Job? = null

    override fun initialize() {
        stateLock.lock()
        if (started) {
            stateLock.unlock()
            return
        }
        started = true
        stateLock.unlock()

        enabled = loadAppConfig(AppConfigKeys.CENSOR_ENABLED) != "false"
        AppLogger.i("FckCensor", "Инициализация базы замен iOS (включена: $enabled)")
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
        if (enabled && data == null) {
            refresh()
        }
    }

    override fun isEnabled(): Boolean = enabled

    override fun replacementUrl(trackId: String): String? {
        if (!enabled) return null
        return data?.replacements?.get(trackId.censorBaseId())
    }

    override fun trackMeta(trackId: String): CensorTrackMeta? {
        if (!enabled) return null
        return data?.tracks?.get(trackId.censorBaseId())
    }

    override fun albumMeta(albumId: String): CensorAlbumMeta? {
        if (!enabled) return null
        return data?.albums?.get(albumId.censorBaseId())
    }

    override fun trackAlbum(trackId: String): String? {
        if (!enabled) return null
        return data?.trackAlbums?.get(trackId.censorBaseId())
    }

    override fun artistTrackInsertions(artistId: String): List<CensorTrackInsertion> {
        if (!enabled) return emptyList()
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
            lastUpdated > 0L -> ago(currentTimeMillis() - lastUpdated)
            else -> ""
        }
        return if (suffix.isBlank()) base else "$base · $suffix"
    }

    override fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch { refreshInternal() }
    }

    // ---------- обновление и кэш ----------

    private class Fetched(val code: Int, val text: String?, val etag: String?)

    private suspend fun fetch(): Fetched {
        val url = NSURL.URLWithString(LIST_URL)
            ?: throw IllegalStateException("некорректный адрес списка замен")
        val request = NSMutableURLRequest.requestWithURL(url)
            ?: throw IllegalStateException("не создался запрос списка замен")
        request.HTTPMethod = "GET"
        request.setValue("YamSync", forHTTPHeaderField = "User-Agent")
        readEtag()?.takeIf { it.isNotBlank() }?.let {
            request.setValue(it, forHTTPHeaderField = "If-None-Match")
        }
        return suspendCancellableCoroutine { continuation ->
            val task = NSURLSession.sharedSession.dataTaskWithRequest(request) { data, response, error ->
                if (!continuation.isActive) return@dataTaskWithRequest
                if (error != null) {
                    continuation.resumeWith(
                        Result.failure(IllegalStateException(error.localizedDescription))
                    )
                    return@dataTaskWithRequest
                }
                val http = response as? NSHTTPURLResponse
                val code = http?.statusCode?.toInt() ?: 0
                val text = data?.let { dataToString(it) }
                continuation.resume(
                    Fetched(
                        code = code,
                        text = text,
                        etag = http?.allHeaderFields?.get("ETag") as? String
                    )
                )
            }
            continuation.invokeOnCancellation { task.cancel() }
            task.resume()
        }
    }

    private suspend fun refreshInternal() {
        try {
            val fetched = fetch()
            when {
                fetched.code == 304 -> {
                    lastUpdated = currentTimeMillis()
                    lastError = null
                }
                fetched.code !in 200..299 -> setError("HTTP ${fetched.code}")
                else -> {
                    val parsed = CensorListParser.parse(fetched.text.orEmpty())
                    if (parsed == null || parsed.replacements.isEmpty()) {
                        setError("в списке нет замен")
                    } else {
                        data = parsed
                        lastUpdated = currentTimeMillis()
                        lastError = null
                        saveCache(fetched.text.orEmpty(), fetched.etag)
                        AppLogger.i("FckCensor", "База замен обновлена: ${parsed.replacements.size} замен")
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            setError(t.message ?: t.toString())
        }
    }

    private fun loadCache() {
        val dir = cacheDir() ?: return
        val path = "$dir/$CACHE_FILE"
        if (!NSFileManager.defaultManager.fileExistsAtPath(path)) return
        try {
            val text = readTextFile(path) ?: return
            val parsed = CensorListParser.parse(text)
            if (parsed != null && parsed.replacements.isNotEmpty()) {
                data = parsed
                lastUpdated = fileLastModifiedMs(path) ?: 0L
                AppLogger.i("FckCensor", "База замен прочитана из кэша: ${parsed.replacements.size} замен")
            }
        } catch (t: Throwable) {
            AppLogger.e("FckCensor", "Не удалось прочитать кэш базы замен: ${t.message}", t)
        }
    }

    private fun saveCache(text: String, etag: String?) {
        try {
            val dir = cacheDir() ?: return
            val target = "$dir/$CACHE_FILE"
            val tmp = "$dir/$CACHE_FILE.tmp"
            writeTextFileAtomic(tmp, text)
            if (NSFileManager.defaultManager.fileExistsAtPath(target)) {
                NSFileManager.defaultManager.removeItemAtPath(target, error = null)
            }
            NSFileManager.defaultManager.moveItemAtPath(tmp, target, error = null)
            etag?.takeIf { it.isNotBlank() }?.let { writeTextFileAtomic("$dir/$ETAG_FILE", it) }
        } catch (t: Throwable) {
            AppLogger.e("FckCensor", "Не удалось сохранить кэш базы замен: ${t.message}", t)
        }
    }

    private fun readEtag(): String? = try {
        val dir = cacheDir() ?: return null
        val path = "$dir/$ETAG_FILE"
        if (NSFileManager.defaultManager.fileExistsAtPath(path)) readTextFile(path)?.trim() else null
    } catch (_: Throwable) {
        null
    }

    private fun dataToString(data: NSData): String {
        val size = data.length.toInt()
        if (size <= 0) return ""
        val bytes = ByteArray(size)
        bytes.usePinned { pinned ->
            data.getBytes(pinned.addressOf(0), data.length)
        }
        return bytes.decodeToString()
    }

    private fun cacheDir(): String? {
        val base = NSSearchPathForDirectoriesInDomains(
            NSApplicationSupportDirectory,
            NSUserDomainMask,
            true
        ).firstOrNull() as? String ?: return null
        val dir = "$base/$CACHE_DIR"
        val manager = NSFileManager.defaultManager
        if (!manager.fileExistsAtPath(dir)) {
            manager.createDirectoryAtPath(
                dir,
                withIntermediateDirectories = true,
                attributes = null,
                error = null
            )
        }
        return dir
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
