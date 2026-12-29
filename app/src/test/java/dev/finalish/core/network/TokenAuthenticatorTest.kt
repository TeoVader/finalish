package dev.finalish.core.network

import dev.finalish.core.auth.AuthManager
import dev.finalish.core.auth.SecureStore
import javax.crypto.KeyGenerator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TokenAuthenticatorTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After fun tearDown() = scope.cancel()

    @Test fun `never authenticates cleartext HTTP requests`() {
        val app = RuntimeEnvironment.getApplication()
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = SecureStore(app) { key }.apply {
            put(mapOf("access" to "old-tok", "refresh" to "ref-tok"))
        }
        var hitNetwork = false
        val http = OkHttpClient.Builder().addInterceptor {
            hitNetwork = true
            error("should not hit network")
        }.build()
        val auth = AuthManager(app, http, AppJson, scope, store)
        val authenticator = TokenAuthenticator(auth)

        val httpReq = Request.Builder().url("http://api.frame.io/v4/me").build()
        val response = Response.Builder()
            .request(httpReq)
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .body("".toResponseBody())
            .build()

        assertNull(authenticator.authenticate(null, response))
        assertNull(if (hitNetwork) "network hit" else null)
    }
}
