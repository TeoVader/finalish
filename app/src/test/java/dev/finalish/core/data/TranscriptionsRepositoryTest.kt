package dev.finalish.core.data

import android.app.Application
import dev.finalish.core.network.DemoInterceptor
import dev.finalish.core.network.Network
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TranscriptionsRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun downloadsViaPlainGetWithoutAuthHeaderCachesInMemoryAndNeverWritesSignedUrlToDisk() = runBlocking {
        val cacheDir = tmp.newFolder("cache")
        var apiCalls = 0
        var downloadCalls = 0
        var apiVersionHeader: String? = null
        var downloadAuthHeader: String? = "UNSET"

        val apiClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                apiVersionHeader = req.header("api-version")
                val path = req.url.encodedPath.removePrefix("/v4/")
                val body = when {
                    path == "accounts/a1/files/f1/transcriptions" -> """
                        {"data":[{"id":"t1","file_id":"f1","display_name":"English (US)","locale":"en-US","source":"generated","status":"success","updated_at":"2026-10-28T15:06:47Z"}],"links":{"next":null}}
                    """.trimIndent()
                    path == "accounts/a1/transcriptions/t1" -> """
                        {"data":{"id":"t1","file_id":"f1","display_name":"English (US)","locale":"en-US","source":"generated","status":"success","updated_at":"2026-10-28T15:06:47Z"}}
                    """.trimIndent()
                    path == "accounts/a1/transcriptions/t1/download" -> {
                        apiCalls++
                        """{"data":{"url":"https://script.frame.io/v1/script?sig=secret-signature&format=vtt","expires_at":"2099-01-01T00:00:00Z"}}"""
                    }
                    else -> """{"errors":[{"detail":"Not found"}]}"""
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val plainClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                downloadCalls++
                downloadAuthHeader = req.header("Authorization")
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("WEBVTT\n\n00:00:01.000 --> 00:00:03.000\nHello world\n".toResponseBody("text/vtt".toMediaType()))
                    .build()
            }
            .build()

        val repo = FrameioRepository(Network.api(apiClient), JsonCache(cacheDir), plainClient)

        val tracks = repo.transcriptions("a1", "f1")
        assertEquals(1, tracks.size)
        assertEquals("English (US)", tracks.single().displayName)
        assertEquals("experimental", apiVersionHeader)

        val single = repo.transcription("a1", "t1")
        assertEquals("t1", single.id)
        assertTrue(single.isReady)

        val vtt1 = repo.downloadTranscriptionText("a1", "t1", format = "vtt", versionStamp = single.updatedAt)
        val vtt2 = repo.downloadTranscriptionText("a1", "t1", format = "vtt", versionStamp = single.updatedAt)
        assertEquals(vtt1, vtt2)
        assertTrue(vtt1.contains("Hello world"))
        assertEquals(1, apiCalls)
        assertEquals(1, downloadCalls)
        assertNull("Signed URL download must never include Authorization header", downloadAuthHeader)

        // Signed URL must never be written to disk cache.
        val diskFiles = cacheDir.walkTopDown().filter(File::isFile).toList()
        assertTrue(diskFiles.none { it.readText().contains("secret-signature") })

        // Clearing cache forces a fresh fetch.
        repo.clearCache()
        repo.downloadTranscriptionText("a1", "t1", format = "vtt", versionStamp = single.updatedAt)
        assertEquals(2, apiCalls)
        assertEquals(2, downloadCalls)
    }

    @Test fun demoInterceptorServesTranscriptionsAndFormats() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor(DemoInterceptor { true }).build()
        val api = Network.api(client)
        val tracks = api.transcriptions("acc-demo", "v1").data
        assertEquals(2, tracks.size)
        assertEquals("en-US", tracks.first().locale)

        val dl = api.transcriptionDownload("acc-demo", tracks.first().id, format = "vtt").data
        assertTrue(dl.url.startsWith("https://script.frame.io/demo/transcriptions/"))
        val vtt = client.newCall(Request.Builder().url(dl.url).get().build()).execute().use { it.body.string() }
        assertTrue(vtt.startsWith("WEBVTT"))

        val srtDl = api.transcriptionDownload("acc-demo", tracks.first().id, format = "srt", locale = "it-IT").data
        val srt = client.newCall(Request.Builder().url(srtDl.url).get().build()).execute().use { it.body.string() }
        assertTrue(srt.contains("00:00:00,500 --> 00:00:04,200"))
        assertTrue(srt.contains("marea"))
    }
}
