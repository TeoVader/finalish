package dev.finalish.ui

import androidx.core.net.toUri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SessionUploadUriTest {
    private val pkg = "dev.finalish"

    private fun allowed(uri: String, resolveProvider: (String) -> String? = { null }): Boolean =
        isSafeSharedUploadUri(uri.toUri(), pkg, resolveProvider)

    @Test fun `accepts external content URIs`() {
        assertTrue(allowed("content://com.android.providers.media.documents/document/video%3A42"))
        assertTrue(allowed("CONTENT://com.google.android.apps.photos.contentprovider/0/1/clip.mp4"))
    }

    @Test fun `rejects non-content schemes`() {
        assertFalse(allowed("file:///data/data/dev.finalish/files/uploads.json"))
        assertFalse(allowed("https://example.com/clip.mp4"))
        assertFalse(allowed("android.resource://dev.finalish/raw/test"))
        assertFalse(allowed("content:///missing-authority"))
    }

    @Test fun `rejects own FileProvider including userinfo prefix and case variations`() {
        assertFalse(allowed("content://dev.finalish.files/feedback/1/logs.txt"))
        assertFalse(allowed("content://0@dev.finalish.files/feedback/1/logs.txt"))
        assertFalse(allowed("content://10@DEV.FINALISH.FILES/offline/clip.mp4"))
        assertFalse(allowed("content://user:pass@dev.finalish.files/offline/clip.mp4"))
    }

    @Test fun `rejects any other ContentProvider belonging to this package`() {
        assertFalse(
            allowed("content://dev.finalish.customprovider/item/1") { auth ->
                if (auth == "dev.finalish.customprovider") pkg else null
            },
        )
        assertTrue(
            allowed("content://com.other.app.provider/item/1") { auth ->
                if (auth == "com.other.app.provider") "com.other.app" else null
            },
        )
    }
}
