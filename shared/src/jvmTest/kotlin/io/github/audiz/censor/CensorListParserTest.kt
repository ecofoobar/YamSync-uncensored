package io.github.audiz.censor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CensorListParserTest {

    private val listJson = """
        {
          "sources": [{
            "tracks": {
              "10": {"title": "Верное название", "artists": [{"id": 5, "name": "Артист"}],
                     "__fckCensor": {"insertionIndex": -1}},
              "11": {"durationMs": 1000},
              "600000001000001": {"title": "Свой трек", "artists": [{"id": 5, "name": "Артист"}]}
            },
            "albums": {
              "100": {"title": "Альбом", "artists": [{"id": 5, "name": "Артист"}],
                      "releaseDate": "2019-05-01T00:00:00+03:00",
                      "volumes": [[{"id": "10"}, {"id": 11}], [{"id": "600000001000001"}]]}
            },
            "artists": {"5": {"__fckCensor": {"popular": ["10", "11"]}}},
            "artistsInsertions": {"7": {"tracks": [{"releaseId": "11", "index": 0}]}},
            "tracksStorages": [{
              "urlTemplate": "raw.githubusercontent.com/x/data/tracks/%%",
              "trackIds": [10, {"id": 11, "durationMs": 2000, "v": 3}, "600000001000001"],
              "tracks": {"12": {"url": "https://example.com/a.mp3", "durationMs": 3000}}
            }]
          }]
        }
    """.trimIndent()

    @Test
    fun parsesReplacementsAndMetadata() {
        val data = assertNotNull(CensorListParser.parse(listJson))
        assertEquals(4, data.replacements.size)
        assertEquals(
            "https://raw.githubusercontent.com/x/data/tracks/10",
            data.replacements["10"],
        )
        assertEquals(
            "https://raw.githubusercontent.com/x/data/tracks/11?v=3",
            data.replacements["11"],
        )
        assertEquals("https://example.com/a.mp3", data.replacements["12"])
        assertEquals("Верное название", data.tracks["10"]?.title)
        assertEquals(2000L, data.tracks["11"]?.durationMs)
        assertEquals("Свой трек", data.tracks["600000001000001"]?.title)
        assertEquals("Альбом", data.albums["100"]?.title)
        assertEquals(2019, data.albums["100"]?.year)
        assertEquals(listOf("600000001000001"), data.albums["100"]?.volumes?.get(1))
        assertEquals("100", data.trackAlbums["10"])
        assertEquals("100", data.trackAlbums["600000001000001"])
    }

    @Test
    fun artistInsertionsFollowPopularOrder() {
        val data = assertNotNull(CensorListParser.parse(listJson))
        val derived = data.artistTracks["5"].orEmpty()
        assertEquals(listOf("10"), derived.map { it.trackId })
        val explicit = data.artistTracks["7"].orEmpty()
        assertEquals(listOf("11"), explicit.map { it.trackId })
    }

    @Test
    fun customIdsAreRecognised() {
        assertTrue(CensorListParser.isCustomTrackId("600000001000001"))
        assertTrue(!CensorListParser.isCustomTrackId("25168291"))
        assertTrue(!CensorListParser.isCustomTrackId("600000002000000"))
    }
}
