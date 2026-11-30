package io.github.audiz.censor

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.TrackArtistInfo
import io.github.audiz.models.TrackInfo
import kotlin.concurrent.Volatile

/** Исполнитель из базы замен F_ckCensor. */
data class CensorArtist(val id: Long, val name: String)

/** Исправленные данные трека из базы замен. Пустые поля означают «как в Яндексе». */
data class CensorTrackMeta(
    val title: String? = null,
    val version: String? = null,
    val artists: List<CensorArtist> = emptyList(),
    val coverUri: String? = null,
    val durationMs: Long? = null,
    val explicit: Boolean = false,
)

/** Альбом из базы замен: исправленные данные и восстановленный трек-лист. */
data class CensorAlbumMeta(
    val title: String? = null,
    val year: Int? = null,
    val coverUri: String? = null,
    val artists: List<CensorArtist> = emptyList(),
    val volumes: List<List<String>> = emptyList(),
)

/** Трек, который база велит показать в профиле исполнителя. */
data class CensorTrackInsertion(val trackId: String, val index: Int)

/**
 * Платформенная реализация базы замен. На Android её регистрирует `AndroidCensorApi`,
 * на остальных платформах остаётся пустая заглушка.
 */
interface CensorApi {
    val isSupported: Boolean get() = false

    fun initialize() = Unit

    fun setEnabled(enabled: Boolean) = Unit

    fun isEnabled(): Boolean = false

    fun replacementUrl(trackId: String): String? = null

    fun trackMeta(trackId: String): CensorTrackMeta? = null

    fun albumMeta(albumId: String): CensorAlbumMeta? = null

    fun trackAlbum(trackId: String): String? = null

    /** Вставки в профиль исполнителя: удалённые треки и треки, добавленные базой. */
    fun artistTrackInsertions(artistId: String): List<CensorTrackInsertion> = emptyList()

    fun isCustomTrackId(trackId: String): Boolean = false

    fun statusText(): String = "Подмена не поддерживается"

    fun refresh() = Unit
}

object CensorProvider {
    private val noop = object : CensorApi {}

    @Volatile
    var api: CensorApi = noop
}

fun String.censorBaseId(): String = substringBefore(':')

/** Показывать ли звёздочку F_ckCensor: звук или метаданные трека подменяются. */
val FullTrackInfo.isCensored: Boolean
    get() = censorReplaced ||
        CensorProvider.api.replacementUrl(id) != null ||
        CensorProvider.api.trackMeta(id) != null

/**
 * Применить исправленные данные из базы замен к треку.
 *
 * Меняются только заполненные поля: если в базе названия нет, остаётся яндексовое. Трек,
 * у которого есть замена звука, помечается доступным — иначе плеер откажется его играть.
 */
fun FullTrackInfo.withCensorMetadata(): FullTrackInfo {
    val api = CensorProvider.api
    val baseId = id.censorBaseId()
    val meta = api.trackMeta(baseId)
    val replacement = api.replacementUrl(baseId)
    if (meta == null && replacement == null) return this

    val albumId = albums.firstOrNull()?.id?.toString() ?: api.trackAlbum(baseId)
    val albumMeta = albumId?.let { api.albumMeta(it) }

    val artists = meta?.artists
    val artistList = if (!artists.isNullOrEmpty()) {
        artists.map { FullArtistInfo(id = it.id, name = it.name, available = true) }
    } else {
        this.artists
    }

    val albumList = when {
        albums.isNotEmpty() -> albums.mapIndexed { index, album ->
            if (index != 0) album else album.copy(
                title = albumMeta?.title?.takeIf { it.isNotBlank() } ?: album.title,
                year = albumMeta?.year ?: album.year,
            )
        }
        albumId != null && albumMeta != null -> listOf(
            FullAlbumInfo(
                id = albumId.toLongOrNull() ?: 0L,
                title = albumMeta.title.orEmpty(),
                year = albumMeta.year,
                trackCount = albumMeta.volumes.sumOf { it.size },
            )
        )
        albumId != null -> listOf(FullAlbumInfo(id = albumId.toLongOrNull() ?: 0L))
        else -> albums
    }

    return copy(
        title = meta?.title?.takeIf { it.isNotBlank() } ?: title,
        version = meta?.version?.takeIf { it.isNotBlank() } ?: version,
        available = available || replacement != null,
        durationMs = meta?.durationMs?.takeIf { it > 0 } ?: durationMs,
        artists = artistList,
        coverUri = meta?.coverUri?.takeIf { it.isNotBlank() } ?: coverUri,
        albums = albumList,
        censorReplaced = true,
    )
}

/** То же для короткой карточки трека из поиска. */
fun TrackInfo.withCensorMetadata(): TrackInfo {
    val api = CensorProvider.api
    val meta = api.trackMeta(id.censorBaseId()) ?: return this
    val artists = meta.artists
    return copy(
        title = meta.title?.takeIf { it.isNotBlank() } ?: title,
        durationMs = meta.durationMs?.takeIf { it > 0 } ?: durationMs,
        artists = if (artists.isNotEmpty()) {
            artists.map { TrackArtistInfo(id = it.id, name = it.name) }
        } else {
            this.artists
        },
        coverUri = meta.coverUri?.takeIf { it.isNotBlank() } ?: coverUri,
    )
}

/**
 * Трек, которого сервер уже не отдаёт (удалён или создан в базе): собираем из записи.
 * Возвращает null, если в базе нет даже названия.
 */
fun censorSyntheticTrack(trackId: String): FullTrackInfo? {
    val api = CensorProvider.api
    val baseId = trackId.censorBaseId()
    val meta = api.trackMeta(baseId) ?: return null
    val title = meta.title?.takeIf { it.isNotBlank() } ?: return null
    val albumId = api.trackAlbum(baseId)
    val albumMeta = albumId?.let { api.albumMeta(it) }
    return FullTrackInfo(
        id = baseId,
        title = title,
        version = meta.version,
        available = api.replacementUrl(baseId) != null,
        durationMs = meta.durationMs ?: 0L,
        artists = meta.artists.map { FullArtistInfo(id = it.id, name = it.name, available = true) },
        albums = albumId?.let {
            listOf(
                FullAlbumInfo(
                    id = it.toLongOrNull() ?: 0L,
                    title = albumMeta?.title.orEmpty(),
                    year = albumMeta?.year,
                    trackCount = albumMeta?.volumes?.sumOf { vol -> vol.size } ?: 0,
                )
            )
        } ?: emptyList(),
        coverUri = meta.coverUri ?: albumMeta?.coverUri,
        censorReplaced = true,
    )
}
