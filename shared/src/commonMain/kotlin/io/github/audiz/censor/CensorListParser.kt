package io.github.audiz.censor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Разобранный список замен: всё, что нужно плееру и метаданным. */
internal class CensorData(
    val replacements: Map<String, String>,
    val tracks: Map<String, CensorTrackMeta>,
    val albums: Map<String, CensorAlbumMeta>,
    val trackAlbums: Map<String, String>,
    val artistTracks: Map<String, List<CensorTrackInsertion>>,
)

/**
 * Разбор `list_v2.json` проекта F_ckCensor. Общий для Android и iOS, чтобы форматы не разъезжались.
 *
 * Приоритет как у аддона: первый источник побеждает, внутри хранилища явные `tracks` важнее
 * `trackIds`, а первая запись трека в нескольких альбомах определяет его альбом.
 */
internal object CensorListParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private const val CUSTOM_FIRST = 600_000_000_000_000L
    private const val CUSTOM_END = 600_000_002_000_000L

    fun parse(raw: String): CensorData? {
        val root = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (_: Throwable) {
            null
        } ?: return null
        val sources = root["sources"] as? JsonArray ?: return null

        val replacements = LinkedHashMap<String, String>()
        val durations = HashMap<String, Long>()
        val tracks = LinkedHashMap<String, CensorTrackMeta>()
        val albums = LinkedHashMap<String, CensorAlbumMeta>()
        val insertions = HashMap<String, MutableList<CensorTrackInsertion>>()
        val popular = HashMap<String, List<String>>()

        for (sourceElement in sources) {
            val source = sourceElement as? JsonObject ?: continue
            (source["tracks"] as? JsonObject)?.forEach { (id, value) ->
                val obj = value as? JsonObject ?: return@forEach
                if (!tracks.containsKey(id)) tracks[id] = parseTrackMeta(obj)
                parseTrackInsertion(obj, id, insertions)
            }
            (source["albums"] as? JsonObject)?.forEach { (id, value) ->
                val obj = value as? JsonObject ?: return@forEach
                if (!albums.containsKey(id)) albums[id] = parseAlbumMeta(obj)
            }
            (source["artists"] as? JsonObject)?.forEach { (artistId, value) ->
                val fc = (value as? JsonObject)?.get("__fckCensor") as? JsonObject
                val ids = (fc?.get("popular") as? JsonArray)?.mapNotNull { idOf(it) }.orEmpty()
                if (ids.isNotEmpty() && !popular.containsKey(artistId)) popular[artistId] = ids
            }
            (source["artistsInsertions"] as? JsonObject)?.forEach insertionsLoop@ { (artistId, value) ->
                val obj = value as? JsonObject ?: return@insertionsLoop
                (obj["tracks"] as? JsonArray)?.forEach itemLoop@ { item ->
                    val insertion = item as? JsonObject ?: return@itemLoop
                    val id = idOf(insertion["releaseId"]) ?: return@itemLoop
                    val index = insertion.long("index")?.toInt() ?: -1
                    insertions.getOrPut(artistId) { mutableListOf() }
                        .add(CensorTrackInsertion(trackId = id, index = index))
                }
            }
            (source["tracksStorages"] as? JsonArray)?.forEach { storageElement ->
                val storage = storageElement as? JsonObject ?: return@forEach
                parseStorage(storage, replacements, durations)
            }
        }

        val trackAlbums = LinkedHashMap<String, String>()
        for ((albumId, album) in albums) {
            for (volume in album.volumes) {
                for (trackId in volume) {
                    if (!trackAlbums.containsKey(trackId)) trackAlbums[trackId] = albumId
                }
            }
        }

        if (durations.isNotEmpty()) {
            for ((trackId, duration) in durations) {
                val existing = tracks[trackId]
                tracks[trackId] = existing?.copy(durationMs = duration)
                    ?: CensorTrackMeta(durationMs = duration)
            }
        }

        val artistTracks = insertions.mapValues { (artistId, list) ->
            val order = popular[artistId].orEmpty()
            val seen = HashSet<String>()
            list.asSequence()
                .filter { seen.add(it.trackId) }
                .sortedBy { insertion ->
                    order.indexOf(insertion.trackId).takeIf { it >= 0 } ?: order.size
                }
                .toList()
        }

        return CensorData(replacements, tracks, albums, trackAlbums, artistTracks)
    }

    fun isCustomTrackId(trackId: String): Boolean = trackId.censorBaseId().toLongOrNull()
        ?.let { it >= CUSTOM_FIRST && it < CUSTOM_END } == true

    private fun parseTrackMeta(obj: JsonObject): CensorTrackMeta = CensorTrackMeta(
        title = obj.string("title"),
        version = obj.string("version"),
        artists = artistsOf(obj["artists"]),
        coverUri = obj.string("coverUri"),
        durationMs = obj.long("durationMs")?.takeIf { it > 0L },
        explicit = obj.string("contentWarning") == "explicit",
    )

    private fun parseAlbumMeta(obj: JsonObject): CensorAlbumMeta {
        val year = obj.long("year")?.toInt()
            ?: obj.string("releaseDate")?.take(4)?.toIntOrNull()
        return CensorAlbumMeta(
            title = obj.string("title"),
            year = year,
            coverUri = obj.string("coverUri"),
            artists = artistsOf(obj["artists"]),
            volumes = (obj["volumes"] as? JsonArray)?.mapNotNull { volume ->
                (volume as? JsonArray)
                    ?.mapNotNull { idOf(it) }
                    ?.takeIf { it.isNotEmpty() }
            } ?: emptyList(),
        )
    }

    private fun parseTrackInsertion(
        obj: JsonObject,
        trackId: String,
        target: MutableMap<String, MutableList<CensorTrackInsertion>>,
    ) {
        val fc = obj["__fckCensor"] as? JsonObject ?: return
        val index = fc.long("insertionIndex")?.toInt() ?: return
        for (artist in artistsOf(obj["artists"])) {
            target.getOrPut(artist.id.toString()) { mutableListOf() }
                .add(CensorTrackInsertion(trackId = trackId, index = index))
        }
    }

    private fun parseStorage(
        storage: JsonObject,
        replacements: MutableMap<String, String>,
        durations: MutableMap<String, Long>,
    ) {
        val template = storage.string("urlTemplate")
        (storage["tracks"] as? JsonObject)?.forEach { (id, value) ->
            if (replacements.containsKey(id)) return@forEach
            when (value) {
                is JsonPrimitive -> {
                    val raw = value.contentOrNull?.takeIf { it.isNotBlank() } ?: return@forEach
                    urlWithTemplate(template, raw)?.let { replacements[id] = it }
                }
                is JsonObject -> {
                    val raw = value.string("url") ?: return@forEach
                    val url = urlWithTemplate(template, raw) ?: return@forEach
                    replacements[id] = withVersion(url, value["v"])
                    value.long("durationMs")?.takeIf { it > 0L }?.let { ms ->
                        if (!durations.containsKey(id)) durations[id] = ms
                    }
                }
                else -> Unit
            }
        }
        (storage["trackIds"] as? JsonArray)?.forEach { value ->
            val id = idOf(value) ?: return@forEach
            if (replacements.containsKey(id)) return@forEach
            val obj = value as? JsonObject
            val raw = obj?.string("url") ?: id
            val url = urlWithTemplate(template, raw) ?: return@forEach
            replacements[id] = withVersion(url, obj?.get("v"))
            obj?.long("durationMs")?.takeIf { it > 0L }?.let { ms ->
                if (!durations.containsKey(id)) durations[id] = ms
            }
        }
    }

    private fun urlWithTemplate(template: String?, raw: String): String? {
        val url = if (raw.contains("://")) raw else template?.replace("%%", raw) ?: return null
        return if (url.contains("://")) url else "https://$url"
    }

    private fun withVersion(url: String, v: JsonElement?): String {
        val value = (v as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } ?: return url
        return if (url.contains('?')) "$url&v=$value" else "$url?v=$value"
    }

    private fun artistsOf(element: JsonElement?): List<CensorArtist> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val name = obj.string("name") ?: return@mapNotNull null
            CensorArtist(id = obj.long("id") ?: 0L, name = name)
        }
    }

    private fun idOf(element: JsonElement?): String? = when (element) {
        is JsonPrimitive -> element.contentOrNull?.substringBefore(':')?.takeIf { it.isNotBlank() }
        is JsonObject -> idOf(element["id"])
        else -> null
    }

    private fun JsonObject.string(key: String): String? =
        (get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun JsonObject.long(key: String): Long? =
        (get(key) as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
}
