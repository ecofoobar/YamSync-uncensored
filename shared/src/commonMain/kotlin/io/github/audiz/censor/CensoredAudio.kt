package io.github.audiz.censor

import io.github.audiz.api.MusicRepository
import io.github.audiz.models.BatchTrackDownloadInfo
import io.github.audiz.models.DownloadedTrackAudio

/**
 * Загрузка трека с учётом базы замен F_ckCensor.
 *
 * Замена — обычный mp3-файл на GitHub, без AES. Если замены нет, работает штатная загрузка
 * Яндекса с расшифровкой.
 */
internal object CensoredAudio {

    suspend fun download(
        repository: MusicRepository,
        trackId: String,
        quality: String,
    ): DownloadedTrackAudio {
        val url = CensorProvider.api.replacementUrl(trackId)
        if (url != null) {
            val bytes = repository.fetchBytes(url)
            return DownloadedTrackAudio(result = bytes, type = "mp3", bitrate = 320)
        }
        return repository.downloadTrackAudio(trackId, quality = quality)
    }

    /** Пакетная информация для предзагрузки: файл замены не требует подписи и ключа. */
    fun batchInfo(trackId: String): BatchTrackDownloadInfo? {
        val cleanId = trackId.censorBaseId()
        val url = CensorProvider.api.replacementUrl(cleanId) ?: return null
        return BatchTrackDownloadInfo(
            trackId = cleanId,
            codec = "mp3",
            bitrate = 320,
            key = "",
            url = url,
            plain = true,
        )
    }
}
