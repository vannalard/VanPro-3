package com.example

import com.example.model.VideoItem
import com.example.player.LocalRemoteControlServer
import com.example.player.RemotePlaybackState
import com.example.player.RemoteSearchResponse
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalRemoteControlServerTest {

    @Test
    fun `remote requires session token and accepts playback commands`() {
        val toggleCount = AtomicInteger()
        val nextCount = AtomicInteger()
        val playCount = AtomicInteger()
        val enqueueCount = AtomicInteger()
        val queuePlayIndex = AtomicInteger(-1)
        val server = LocalRemoteControlServer.startForAddress(
            address = "127.0.0.1",
            onTogglePlayback = { toggleCount.incrementAndGet() },
            onNext = { nextCount.incrementAndGet() },
            onPlayVideo = { _, _ -> playCount.incrementAndGet() },
            onEnqueueVideo = { _, _ -> enqueueCount.incrementAndGet() },
            onPlayQueueItem = queuePlayIndex::set,
            searchVideos = { query, pageToken ->
                assertEquals("test song", query)
                if (pageToken == null) {
                    RemoteSearchResponse(
                        items = listOf(
                            VideoItem("abcdefghijk", "Search song", "https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg")
                        ),
                        nextPageToken = "page-2"
                    )
                } else {
                    assertEquals("page-2", pageToken)
                    RemoteSearchResponse(
                        items = listOf(
                            VideoItem("lmnopqrstuv", "Next song", "https://i.ytimg.com/vi/lmnopqrstuv/mqdefault.jpg")
                        )
                    )
                }
            },
            searchSuggestions = { query ->
                assertEquals("test", query)
                listOf("test song", "test music")
            },
            playbackState = {
                RemotePlaybackState(
                    title = "Current song",
                    isPlaying = true,
                    queue = listOf(VideoItem("abcdefghijk", "Current song", "")),
                    currentIndex = 0
                )
            }
        )

        try {
            val baseUrl = server.url.substringBefore("/?token=")
            val token = server.url.substringAfter("token=")
            assertEquals(403, request("$baseUrl/api/state").responseCode)

            val page = request(server.url).let { connection ->
                assertEquals(200, connection.responseCode)
                connection.inputStream.bufferedReader().use { it.readText() }
            }
            assertTrue(page.contains("VanPro Remote"))
            assertTrue(page.contains("id=\"suggestions\""))
            assertTrue(page.contains("className='thumb'"))
            assertTrue(page.contains("id=\"search-tab\""))
            assertTrue(page.contains("id=\"queue-tab\""))
            assertTrue(page.contains("touchend"))
            assertTrue(page.contains("viewport-fit=cover"))
            assertTrue(page.contains("height:100vh;height:100dvh"))
            assertTrue(page.contains("env(safe-area-inset-top)"))
            assertTrue(page.contains("text-overflow:ellipsis"))
            assertTrue(page.contains("class=\"list results-list\""))
            assertTrue(page.contains("grid-template-columns:repeat(2,minmax(0,1fr))"))
            assertFalse(page.contains("auto-fill"))
            assertTrue(page.contains("flex:0 0 auto;flex-direction:column"))
            assertTrue(page.contains("className='result-thumb'"))
            assertTrue(page.contains("padding-top:56.25%"))
            assertTrue(page.contains("min-height:220px"))
            assertTrue(page.contains("overflow-y:auto;overscroll-behavior:contain"))
            assertTrue(page.contains("#status:empty{display:none}"))
            assertTrue(page.contains("-webkit-line-clamp:5"))
            assertTrue(page.contains("เพิ่มเข้าลิสต์"))
            assertTrue(page.contains("card.onclick=()=>command('play',item)"))

            val stateResponse = request("$baseUrl/api/state", token)
            assertEquals(200, stateResponse.responseCode)
            val state = stateResponse.inputStream.bufferedReader().use { it.readText() }
            assertTrue(state.contains("Current song"))
            assertTrue(state.contains("\"isPlaying\":true"))
            assertTrue(state.contains("\"currentIndex\":0"))
            assertTrue(state.contains("\"videoId\":\"abcdefghijk\""))
            assertEquals(
                "https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg",
                JSONObject(state).getJSONArray("queue").getJSONObject(0).getString("thumbnail")
            )

            val searchResponse = postJson(baseUrl, token, "/api/search", """{"query":"test song"}""")
            assertEquals(200, searchResponse.responseCode)
            val search = searchResponse.inputStream.bufferedReader().use { it.readText() }
            assertTrue(search.contains("\"videoId\":\"abcdefghijk\""))
            assertTrue(search.contains("Search song"))
            assertEquals(
                "https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg",
                JSONObject(search).getJSONArray("items").getJSONObject(0).getString("thumbnail")
            )
            assertEquals("page-2", JSONObject(search).getString("nextPageToken"))
            val nextPageResponse = postJson(
                baseUrl,
                token,
                "/api/search",
                """{"query":"test song","pageToken":"page-2"}"""
            )
            assertEquals(200, nextPageResponse.responseCode)
            val nextPage = JSONObject(nextPageResponse.inputStream.bufferedReader().use { it.readText() })
            assertEquals(
                "Next song",
                nextPage.getJSONArray("items").getJSONObject(0).getString("title")
            )
            assertTrue(nextPage.isNull("nextPageToken"))
            val suggestionsResponse = postJson(
                baseUrl,
                token,
                "/api/suggestions",
                """{"query":"test"}"""
            )
            assertEquals(200, suggestionsResponse.responseCode)
            val suggestions = suggestionsResponse.inputStream.bufferedReader().use { it.readText() }
            assertTrue(suggestions.contains("test song"))
            assertTrue(suggestions.contains("test music"))
            assertEquals(200, postCommand(baseUrl, token, "toggle").responseCode)
            assertEquals(200, postCommand(baseUrl, token, "next").responseCode)
            assertEquals(
                200,
                postJson(
                    baseUrl,
                    token,
                    "/api/control",
                    """{"command":"play","videoId":"abcdefghijk","title":"Selected song"}"""
                ).responseCode
            )
            assertEquals(
                200,
                postJson(
                    baseUrl,
                    token,
                    "/api/control",
                    """{"command":"enqueue","videoId":"abcdefghijk","title":"Queued song"}"""
                ).responseCode
            )
            assertEquals(
                200,
                postJson(baseUrl, token, "/api/control", """{"command":"playQueue","index":0}""").responseCode
            )
            assertEquals(400, postCommand(baseUrl, token, "delete").responseCode)
            assertEquals(403, postCommand(baseUrl, null, "next").responseCode)
            assertEquals(1, toggleCount.get())
            assertEquals(1, nextCount.get())
            assertEquals(1, playCount.get())
            assertEquals(1, enqueueCount.get())
            assertEquals(0, queuePlayIndex.get())
        } finally {
            server.close()
        }
    }

    private fun request(url: String, token: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 2_000
            readTimeout = 2_000
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
        }

    private fun postCommand(baseUrl: String, token: String?, command: String): HttpURLConnection {
        return postJson(baseUrl, token, "/api/control", """{"command":"$command"}""")
    }

    private fun postJson(
        baseUrl: String,
        token: String?,
        path: String,
        json: String
    ): HttpURLConnection {
        val connection = request("$baseUrl$path", token).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        connection.outputStream.use {
            it.write(json.toByteArray())
        }
        return connection
    }
}
