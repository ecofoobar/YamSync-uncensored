package io.github.audiz.api

import io.github.audiz.censor.CensorProvider
import io.github.audiz.censor.censorBaseId
import io.github.audiz.censor.censorSyntheticTrack
import io.github.audiz.censor.withCensorMetadata
import io.github.audiz.models.*
import kotlinx.coroutines.CancellationException

class MusicRepository(
    val context: ApiSessionContext = ApiSessionContext(),
    val searchClient: SearchClient = SearchClient(context),
    val playlistsClient: PlaylistsClient = PlaylistsClient(context, searchClient),
    val mediaStreamClient: MediaStreamClient = MediaStreamClient(context),
    val ynisonService: YnisonService = YnisonService(context.client),
    val waveClient: WaveClient = WaveClient(context, ynisonService)
) {
    fun getAccessToken(): String = context.accessToken

    fun getSessionToken(): String = context.accessToken

    fun updateAccessToken(newToken: String) {
        context.updateAccessToken(newToken)
    }

    fun updateSessionCookie(newCookie: String) {
        updateAccessToken(newCookie)
    }

    suspend fun getUserId(): String? = context.getUserId()

    suspend fun getAccountUid(): String? = context.getAccountUid()

    suspend fun getAccountPlusInfo(): Boolean = context.getAccountPlusInfo()

    suspend fun getLikedArtists(): List<FullArtistInfo> = playlistsClient.getLikedArtists()

    suspend fun getLikedArtistIds(): Set<Long> = playlistsClient.getLikedArtistIds()

    suspend fun likeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.likeTrack(trackIdWithAlbum)

    suspend fun unlikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.unlikeTrack(trackIdWithAlbum)

    suspend fun dislikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.dislikeTrack(trackIdWithAlbum)

    suspend fun undislikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.undislikeTrack(trackIdWithAlbum)

    suspend fun searchInstant(query: String): YandexMusicResponse =
        searchClient.searchInstant(query).withCensoredTracks()

    suspend fun searchSuggestions(query: String): YandexMusicResponse =
        searchClient.searchInstant(query, pageSize = 6, types = "artist,track").withCensoredTracks()

    private fun YandexMusicResponse.withCensoredTracks(): YandexMusicResponse {
        val result = result ?: return this
        val results = result.results.map { item ->
            val track = item.track
            if (track == null) item else item.copy(track = track.withCensorMetadata())
        }
        return copy(result = result.copy(results = results))
    }

    suspend fun getTrackIds(artistId: String): YandexArtistTrackIdsResponse {
        val response = searchClient.getTrackIds(artistId)
        val extra = CensorProvider.api.artistTrackInsertions(artistId)
        if (extra.isEmpty()) return response
        val merged = response.result.toMutableList()
        val have = merged.mapTo(HashSet()) { it.censorBaseId() }
        for (insertion in extra) {
            if (!have.add(insertion.trackId)) continue
            val at = if (insertion.index < 0) {
                merged.size + insertion.index + 1
            } else {
                insertion.index
            }
            merged.add(at.coerceIn(0, merged.size), insertion.trackId)
        }
        return response.copy(result = merged)
    }

    suspend fun getTracksDetails(trackIds: List<String>): YandexTracksDetailsResponse {
        val api = CensorProvider.api
        // Свои треки базы Яндекс не знает: с ними в запросе он мог не ответить и про остальные.
        val knownIds = trackIds.filterNot { api.isCustomTrackId(it) }
        val response = if (knownIds.isEmpty()) {
            YandexTracksDetailsResponse()
        } else {
            searchClient.getTracksDetails(knownIds)
        }
        val tracks = response.result.map { it.withCensorMetadata() }.toMutableList()
        val have = tracks.mapTo(HashSet()) { it.id.censorBaseId() }
        for (rawId in trackIds) {
            val id = rawId.censorBaseId()
            if (have.add(id)) {
                censorSyntheticTrack(id)?.let { tracks.add(it) }
            }
        }
        return response.copy(result = tracks)
    }

    suspend fun getLikesPlaylistUuid(): String =
        playlistsClient.getLikesPlaylistUuid()

    suspend fun getPlaylistWithTracksByUuid(uuid: String): Pair<List<String>, List<FullTrackInfo>> {
        val (ids, tracks) = playlistsClient.getPlaylistWithTracksByUuid(uuid)
        return ids to tracks.map { it.withCensorMetadata() }
    }

    suspend fun getPlaylistTrackIdsByUuid(uuid: String): List<String> =
        playlistsClient.getPlaylistTrackIdsByUuid(uuid)

    suspend fun getPlaylistWithTracksByUidKind(uid: Long, kind: Long): Pair<List<String>, List<FullTrackInfo>> {
        val (ids, tracks) = playlistsClient.getPlaylistWithTracksByUidKind(uid, kind)
        return ids to tracks.map { it.withCensorMetadata() }
    }

    suspend fun getAlbumWithTracks(albumId: Long): Pair<List<String>, List<FullTrackInfo>> {
        val (ids, tracks) = playlistsClient.getAlbumWithTracks(albumId)
        val decorated = tracks.map { it.withCensorMetadata() }.toMutableList()
        val album = CensorProvider.api.albumMeta(albumId.toString())
        val volumes = album?.volumes.orEmpty()
        if (volumes.isEmpty()) return ids to decorated

        val wanted = volumes.flatten()
        val byId = decorated.associateByTo(LinkedHashMap()) { it.id.censorBaseId() }
        for (id in wanted) {
            if (!byId.containsKey(id)) censorSyntheticTrack(id)?.let { byId[id] = it }
        }
        // Удалённые треки, которых не было в ответе альбома, добираем пакетным запросом.
        val missing = wanted.filter {
            !byId.containsKey(it) && !CensorProvider.api.isCustomTrackId(it)
        }
        if (missing.isNotEmpty()) {
            try {
                searchClient.getTracksDetails(missing).result
                    .map { it.withCensorMetadata() }
                    .forEach { byId[it.id.censorBaseId()] = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Остальные треки альбома всё равно покажем.
            }
        }
        val ordered = wanted.mapNotNull { byId[it] }
        return if (ordered.isEmpty()) ids to decorated else wanted to ordered
    }

    suspend fun getPlaylistTrackIds(uid: Long, kind: Long): List<String> =
        playlistsClient.getPlaylistTrackIds(uid, kind)

    suspend fun getPersonalPlaylists(): List<PersonalPlaylistItemData> =
        playlistsClient.getPersonalPlaylists()

    suspend fun getEditorialShowcase(): EditorialShowcaseData {
        val showcase = playlistsClient.getEditorialShowcase()
        return showcase.copy(charts = showcase.charts.map { it.withCensoredTracks() })
    }

    suspend fun getChart(chartId: String = "russia"): ChartCollection? =
        playlistsClient.getChart(chartId)?.withCensoredTracks()

    private fun ChartCollection.withCensoredTracks(): ChartCollection = copy(
        tracks = tracks.map { entry -> entry.copy(track = entry.track.withCensorMetadata()) }
    )

    private fun RotorSessionResponse.withCensoredTracks(): RotorSessionResponse = copy(
        sequence = sequence.map { item ->
            val track = item.track
            if (track == null) item else item.copy(track = track.withCensorMetadata())
        }
    )

    suspend fun getUserPlaylists(): List<PlaylistInfo> =
        playlistsClient.getUserPlaylists()

    suspend fun getPlaylistDetails(uid: Long, kind: Long): YandexPlaylistDetails? =
        playlistsClient.getPlaylistDetails(uid, kind)

    suspend fun addTrackToPlaylist(kind: Long, trackId: String, albumId: Long? = null): Boolean =
        playlistsClient.addTrackToPlaylist(kind, trackId, albumId)

    suspend fun removeTrackFromPlaylist(kind: Long, trackId: String): Boolean =
        playlistsClient.removeTrackFromPlaylist(kind, trackId)

    suspend fun createPlaylist(title: String, visibility: String = "public"): PlaylistInfo? =
        playlistsClient.createPlaylist(title, visibility)

    suspend fun renamePlaylist(kind: Long, newTitle: String, uid: Long? = null): PlaylistInfo? =
        playlistsClient.renamePlaylist(kind, newTitle, uid)

    suspend fun getHistoryTrackIds(): List<String> =
        playlistsClient.getHistoryTrackIds()

    suspend fun downloadTrackAudio(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null
    ): DownloadedTrackAudio =
        mediaStreamClient.downloadTrackAudio(trackId, quality, customTimestamp)

    suspend fun getBatchTrackDownloadInfo(
        trackIds: List<String>,
        quality: String = "1",
        customTimestamp: String? = null
    ): Map<String, BatchTrackDownloadInfo> =
        mediaStreamClient.getBatchTrackDownloadInfo(trackIds, quality, customTimestamp)

    suspend fun downloadTrackAudioFromInfo(info: BatchTrackDownloadInfo): DownloadedTrackAudio =
        mediaStreamClient.downloadTrackAudioFromInfo(info)

    suspend fun getTrackStreamMeta(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null
    ): TrackStreamMeta =
        mediaStreamClient.getTrackStreamMeta(trackId, quality, customTimestamp)

    suspend fun fetchEncryptedRange(directUrl: String, startByte: Long, endByte: Long): ByteArray =
        mediaStreamClient.fetchEncryptedRange(directUrl, startByte, endByte)

    suspend fun fetchBytes(url: String): ByteArray =
        mediaStreamClient.fetchBytes(url)

    suspend fun fetchContentLength(url: String): Long? =
        mediaStreamClient.fetchContentLength(url)

    suspend fun fetchImageBytes(url: String): ByteArray? =
        mediaStreamClient.fetchImageBytes(url)

    suspend fun fetchYnisonWaveSessionId(): String? =
        waveClient.fetchYnisonWaveSessionId()

    suspend fun getWavePersonalCatalog(): WavePersonalCatalog =
        waveClient.getWavePersonalCatalog()

    val lastYnisonHost: String? get() = waveClient.lastYnisonHost

    val lastYnisonError: String? get() = waveClient.lastYnisonError

    suspend fun cloneRotorSessionRaw(waveSessionId: String): String =
        waveClient.cloneRotorSessionRaw(waveSessionId)

    fun parseRotorResponse(jsonStr: String): RotorSessionResponse =
        waveClient.parseRotorResponse(jsonStr).withCensoredTracks()

    suspend fun cloneRotorSession(waveSessionId: String): RotorSessionResponse =
        waveClient.cloneRotorSession(waveSessionId).withCensoredTracks()

    suspend fun createRotorSessionRaw(seeds: List<String>): String =
        waveClient.createRotorSessionRaw(seeds)

    suspend fun createRotorSession(seeds: List<String>): RotorSessionResponse =
        waveClient.createRotorSession(seeds).withCensoredTracks()

    suspend fun getRotorNextTracks(
        radioSessionId: String,
        feedbacks: List<RotorFeedbackItem>,
        remainingQueue: List<String> = emptyList()
    ): RotorSessionResponse =
        waveClient.getRotorNextTracks(radioSessionId, feedbacks, remainingQueue).withCensoredTracks()

    suspend fun getRotorNextTracks(
        radioSessionId: String,
        batchId: String,
        currentTrackIdWithAlbum: String,
        playedSeconds: Double,
        remainingQueue: List<String> = emptyList(),
        eventType: String = "skip"
    ): RotorSessionResponse =
        waveClient.getRotorNextTracks(
            radioSessionId = radioSessionId,
            batchId = batchId,
            currentTrackIdWithAlbum = currentTrackIdWithAlbum,
            playedSeconds = playedSeconds,
            remainingQueue = remainingQueue,
            eventType = eventType
        ).withCensoredTracks()

    suspend fun getRotorNextTracksRaw(
        radioSessionId: String,
        feedbacks: List<RotorFeedbackItem>,
        remainingQueue: List<String> = emptyList()
    ): String =
        waveClient.getRotorNextTracksRaw(radioSessionId, feedbacks, remainingQueue)

    suspend fun sendRotorFeedbackTrackStarted(
        radioSessionId: String,
        batchId: String,
        trackIdWithAlbum: String,
        timestamp: String = currentIsoUtcTimestamp()
    ): Boolean =
        waveClient.sendRotorFeedbackTrackStarted(radioSessionId, batchId, trackIdWithAlbum, timestamp)

    suspend fun sendPlayReport(
        trackId: String,
        albumId: String,
        radioSessionId: String,
        batchId: String,
        totalPlayedSeconds: Double,
        endPositionSeconds: Double,
        trackLengthSeconds: Double,
        startTimestamp: String,
        endTimestamp: String = currentIsoUtcTimestamp(),
        changeReason: String = "finish",
        playId: String = generatePlayUuid()
    ): Boolean =
        waveClient.sendPlayReport(
            trackId = trackId,
            albumId = albumId,
            radioSessionId = radioSessionId,
            batchId = batchId,
            totalPlayedSeconds = totalPlayedSeconds,
            endPositionSeconds = endPositionSeconds,
            trackLengthSeconds = trackLengthSeconds,
            startTimestamp = startTimestamp,
            endTimestamp = endTimestamp,
            changeReason = changeReason,
            playId = playId
        )
}
