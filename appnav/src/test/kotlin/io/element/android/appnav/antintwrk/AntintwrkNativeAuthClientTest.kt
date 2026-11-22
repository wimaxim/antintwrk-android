/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package io.element.android.appnav.antintwrk

import android.webkit.CookieManager
import com.google.common.truth.Truth.assertThat
import io.element.android.appnav.BuildConfig
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AntintwrkNativeAuthClientTest {
    private val server = MockWebServer()
    private val csrf = "a".repeat(64)
    private lateinit var client: AntintwrkNativeAuthClient

    @Before
    fun setup() {
        server.start()
        client = AntintwrkNativeAuthClient(server.url("/").toString().trimEnd('/'))
    }

    @After
    fun cleanup() {
        server.shutdown()
    }

    private fun session(stage: String) = MockResponse().setBody("{\"stage\":\"$stage\",\"csrf\":\"$csrf\"}")

    @Test
    fun `owned native account revokes both sessions at working ingress`() = runBlocking {
        val fixturePath = System.getenv("ANTINTWRK_OWNED_LOGOUT_FIXTURE")
        assumeTrue(fixturePath != null)
        val fixture = JSONObject(File(requireNotNull(fixturePath)).readText())
        val email = fixture.getString("email")
        check(email.matches(Regex("ant-beta-login-[0-9a-f]{16}@example\\.invalid")))
        val actor = "@u${fixture.getInt("actor")}:antintwrk.com"
        val source = AntintwrkSocialOrigins.RUSSIAN
        val receiver = AntintwrkSocialOrigins.PUBLIC
        val transport = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(12, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.scheme == "https" && request.url.host in setOf("antimsg.com", "antintwrk.com"))
                val action = when (request.url.encodedPath) {
                    "/antintwrk_mobile.php" -> (request.body as FormBody).value(0)
                    "/api/identity/bootstrap" -> {
                        check(request.method == "GET")
                        "bootstrap"
                    }
                    else -> error("Unexpected acceptance route")
                }
                check(action in setOf("session", "login", "social-domain-issue", "social-domain-consume", "logout", "bootstrap"))
                val response = chain.proceed(request)
                val refusal = if (response.isSuccessful) {
                    ""
                } else {
                    runCatching { JSONObject(response.peekBody(1024).string()).optString("error") }
                        .getOrDefault("").takeIf { it.matches(Regex("[A-Z_]{1,48}")) }.orEmpty()
                }
                println("ANT_NATIVE_WIRE ${request.url.host} $action ${response.code} $refusal")
                if (response.header("X-Qwerty-Engine") != "rust") {
                    response.close()
                    error("Native request missed the Rust selection")
                }
                response
            }.build()
        suspend fun authenticated(origin: String, session: String, expected: Boolean): Unit = withContext(Dispatchers.IO) {
            val request = Request.Builder().url("$origin/api/identity/bootstrap")
                .header("User-Agent", AntintwrkNativeAuthClient.USER_AGENT)
                .header("Cookie", "__Host-qwerty_engine=rust; $session").build()
            transport.newCall(request).execute().use { response ->
                check(response.isSuccessful)
                val body = response.body.source()
                body.request(8193)
                check(body.buffer.size <= 8192)
                val identity = JSONObject(body.buffer.readUtf8())
                check(identity.getBoolean("authenticated") == expected)
                if (expected) check(identity.getInt("actor_id") == fixture.getInt("actor"))
            }
        }
        val sourceClient = AntintwrkNativeAuthClient(source, transport)
        val receiverClient = AntintwrkNativeAuthClient(receiver, transport)
        sourceClient.clearLocalSessions()
        AntintwrkSocialCookieEpoch.awaitClear()
        val jar = CookieManager.getInstance()
        for (origin in AntintwrkSocialOrigins.allowed) {
            jar.setCookie(origin, "__Host-qwerty_engine=rust; Path=/; Secure; SameSite=Lax")
        }
        var former = emptyMap<String, String>()
        var confirmed = false
        try {
            val guest = sourceClient.session()
            check(guest.stage == AntintwrkAuthStage.LOGIN)
            val signed = sourceClient.login(email, fixture.getString("password"), "en", guest.csrf)
            check(signed.stage == AntintwrkAuthStage.AUTHENTICATED && signed.matrixUserId == actor)
            val transferred = sourceClient.transferSocialSession(receiver, signed)
            check(transferred.stage == AntintwrkAuthStage.AUTHENTICATED && transferred.matrixUserId == actor)

            former = sourceClient.clearLocalSessions()
            AntintwrkSocialCookieEpoch.awaitClear()
            val tokens = listOf(source, receiver).associateWith { origin ->
                val fields = former.getValue(origin).split(';').map(String::trim)
                println("ANT_NATIVE_EMPTY_PENDING ${origin.substringAfter("https://")} ${fields.count { it == "__Host-qwerty_native_pending=" }}")
                fields.single { it.startsWith("__Host-qwerty_session=") }
            }
            check(tokens.getValue(source) != tokens.getValue(receiver))
            for ((origin, token) in tokens) authenticated(origin, token, expected = true)
            sourceClient.revokeSocialSessions(former, actor, "")
            for ((origin, token) in tokens) {
                authenticated(origin, token, expected = false)
                check(jar.getCookie(origin).isNullOrEmpty())
            }
            confirmed = true
        } finally {
            if (!confirmed) {
                val pendingCleanup = if (former.isEmpty()) sourceClient.clearLocalSessions() else former
                sourceClient.revokeSocialSessions(pendingCleanup, actor, "")
            }
        }
    }

    @Test
    fun `native domain transfer retains two sessions and logout revokes both`() = runTest {
        val source = AntintwrkSocialOrigins.RUSSIAN
        val receiver = AntintwrkSocialOrigins.PUBLIC
        val matrix = "@u42:antintwrk.com"
        val binding = "b".repeat(64)
        val receiverCsrf = "c".repeat(64)
        val ticket = "d".repeat(64)
        val sourceToken = "1".repeat(64)
        val receiverToken = "2".repeat(64)
        val cookieManager = CookieManager.getInstance()
        client.clearLocalSession()
        cookieManager.setCookie(source, "__Host-qwerty_session=$sourceToken; Path=/; Secure; HttpOnly; SameSite=Lax")
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            require(request.url.host in setOf("antimsg.com", "antintwrk.com"))
            chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
        }.build()
        val sourceClient = AntintwrkNativeAuthClient(source, transport)
        server.enqueue(
            MockResponse().setBody("""{"stage":"LOGIN","csrf":"$receiverCsrf","domainBinding":"$binding"}""")
                .addHeader("Set-Cookie", "__Host-qsn-passkey=${"3".repeat(64)}; Path=/; Secure; HttpOnly; SameSite=Lax")
        )
        server.enqueue(MockResponse().setBody("""{"ticket":"$ticket","matrixUserId":"$matrix"}"""))
        server.enqueue(
            MockResponse().setBody("""{"matrixUserId":"$matrix"}""")
                .addHeader("Set-Cookie", "__Host-qwerty_session=$receiverToken; Path=/; Secure; HttpOnly; SameSite=Lax")
                .addHeader("Set-Cookie", "__Host-qwerty_native_pending=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0")
        )
        server.enqueue(MockResponse().setBody("""{"stage":"AUTHENTICATED","csrf":"$receiverCsrf","matrixUserId":"$matrix"}"""))

        val admission = AntintwrkAuthSession(AntintwrkAuthStage.AUTHENTICATED, csrf, matrixUserId = matrix)
        assertThat(sourceClient.transferSocialSession(receiver, admission).matrixUserId).isEqualTo(matrix)

        val (bootstrap, issue, consume, restored) = (1..4).map { server.takeRequest(2, TimeUnit.SECONDS)!! }
        assertThat(bootstrap.getHeader("Origin")).isEqualTo(receiver)
        assertThat(bootstrap.getHeader("Cookie").orEmpty()).doesNotContain(sourceToken)
        assertThat(issue.getHeader("Origin")).isEqualTo(source)
        assertThat(issue.getHeader("Cookie")).contains(sourceToken)
        assertThat(issue.body.readUtf8()).isEqualTo("action=social-domain-issue&target=https%3A%2F%2Fantintwrk.com&binding=$binding&csrf=$csrf")
        assertThat(consume.getHeader("Origin")).isEqualTo(receiver)
        assertThat(consume.getHeader("Cookie")).contains("__Host-qsn-passkey=")
        assertThat(consume.getHeader("Cookie")).doesNotContain(sourceToken)
        assertThat(consume.body.readUtf8()).isEqualTo("action=social-domain-consume&ticket=$ticket&csrf=$receiverCsrf")
        assertThat(restored.getHeader("Cookie")).contains("__Host-qwerty_session=$receiverToken")
        assertThat(cookieManager.getCookie(source)).contains("__Host-qwerty_session=$sourceToken")
        assertThat(server.requestCount).isEqualTo(4)

        val refreshedProof = "e".repeat(64)
        val replacementToken = "f".repeat(64)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val sourceRequest = request.getHeader("Origin") == source
                val body = request.body.clone().readUtf8()
                val nonce = if (sourceRequest) csrf else receiverCsrf
                return when (body) {
                    "action=session" -> MockResponse().setBody("""{"stage":"AUTHENTICATED","csrf":"$nonce","matrixUserId":"$matrix"}""").apply {
                        if (sourceRequest) {
                            addHeader("Set-Cookie", "__Host-qsn-passkey=$refreshedProof; Path=/; Secure; HttpOnly; SameSite=Lax")
                            addHeader("Set-Cookie", "__Host-qwerty_session=$replacementToken; Path=/; Secure; HttpOnly; SameSite=Lax")
                        }
                    }
                    "action=logout&csrf=$nonce" -> MockResponse().setBody("OK")
                    else -> MockResponse().setResponseCode(400)
                }
            }
        }
        val snapshots = sourceClient.clearLocalSessions()
        AntintwrkSocialCookieEpoch.awaitClear()
        sourceClient.revokeSocialSessions(snapshots, matrix, "")
        val signOutRequests = (1..4).map { requireNotNull(server.takeRequest(2, TimeUnit.SECONDS)) }
        val byOrigin = signOutRequests.groupBy { it.getHeader("Origin") }
        assertThat(byOrigin.keys).containsExactly(source, receiver)
        for ((origin, expectedToken, otherToken, nonce) in listOf(
            listOf(source, sourceToken, receiverToken, csrf),
            listOf(receiver, receiverToken, sourceToken, receiverCsrf),
        )) {
            val requests = requireNotNull(byOrigin[origin])
            assertThat(requests.map { it.body.readUtf8() }).containsExactly("action=session", "action=logout&csrf=$nonce").inOrder()
            for (request in requests) {
                assertThat(request.getHeader("Cookie")).contains("__Host-qwerty_session=$expectedToken")
                assertThat(request.getHeader("Cookie")).doesNotContain(otherToken)
                assertThat(request.getHeader("Cookie")).doesNotContain(replacementToken)
            }
        }
        assertThat(byOrigin.getValue(source).last().getHeader("Cookie")).contains("__Host-qsn-passkey=$refreshedProof")
        assertThat(cookieManager.getCookie(source).orEmpty()).isEmpty()
        assertThat(cookieManager.getCookie(receiver).orEmpty()).isEmpty()
    }

    @Test
    fun `provider challenge after logout uses a fresh binding for options and verification`() = runTest {
        val origin = server.url("/").toString().trimEnd('/')
        val freshCsrf = "b".repeat(64)
        CookieManager.getInstance().setCookie(origin, "binding=old; Path=/")
        client.clearLocalSession()
        server.enqueue(
            MockResponse().setBody("""{"stage":"LOGIN","csrf":"$freshCsrf"}""")
            .setHeader("Set-Cookie", "binding=new; Path=/")
        )
        server.enqueue(MockResponse().setBody("""{"ticket":"one-use","options":{}}"""))
        val challenge = client.providerChallenge("passkey")
        assertThat(challenge.csrf).isEqualTo(freshCsrf)
        assertThat(server.takeRequest().getHeader("Cookie").orEmpty()).doesNotContain("binding=old")
        val options = server.takeRequest()
        assertThat(options.getHeader("Cookie")).contains("binding=new")
        assertThat(options.body.readUtf8()).isEqualTo("action=passkey-options&csrf=$freshCsrf")
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/"))
        server.enqueue(session("AUTHENTICATED"))
        assertThat(client.providerSignIn("passkey", "fixture", challenge.options.getString("ticket"), challenge.csrf).stage)
            .isEqualTo(AntintwrkAuthStage.AUTHENTICATED)
        val proof = server.takeRequest()
        assertThat(proof.getHeader("Cookie")).contains("binding=new")
        assertThat(proof.body.readUtf8()).contains("csrf=$freshCsrf")
        assertThat(server.takeRequest().body.readUtf8()).isEqualTo("action=session")
    }

    @Test
    fun `a refused passkey proof is shown as plain text and never grants admission`() = runTest {
        server.enqueue(MockResponse().setBody("<b>The passkey request expired. Please try again.</b>"))
        val error = runCatching { client.providerSignIn("passkey", "fixture", "one-use", csrf) }.exceptionOrNull()
        assertThat(error).isInstanceOf(AntintwrkAccountError::class.java)
        assertThat((error as AntintwrkAccountError).messageForUser).isEqualTo("The passkey request expired. Please try again.")
        server.takeRequest()
        assertThat(server.requestCount).isEqualTo(1)
    }

    @Test
    fun `expired and rate limited requests remain distinct and never trigger a login retry`() = runTest {
        for ((status, code) in listOf(403 to "SESSION_EXPIRED", 429 to "RATE_LIMITED", 503 to "UNAVAILABLE")) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("""{"error":"$code"}"""))
            val error = runCatching { client.login("member@example.invalid", "fixture", "en", csrf) }.exceptionOrNull()
            assertThat(error).isInstanceOf(AntintwrkRequestError::class.java)
            assertThat((error as AntintwrkRequestError).code).isEqualTo(code)
            server.takeRequest()
        }
        assertThat(server.requestCount).isEqualTo(3)
    }

    @Test
    fun `bootstrap accepts only declared server stages and sends protected POST headers`() = runTest {
        for (stage in AntintwrkAuthStage.entries) {
            server.enqueue(session(stage.name))
            assertThat(client.session().stage).isEqualTo(stage)
            val request = server.takeRequest()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.getHeader("X-Antintwrk-Client")).isEqualTo("native")
            assertThat(request.getHeader("User-Agent")).isEqualTo(AntintwrkNativeAuthClient.USER_AGENT)
            assertThat(request.getHeader("User-Agent"))
                .isEqualTo("ANTINTWRK Android native-client/1.0 app/${BuildConfig.ANTINTWRK_APP_VERSION} (+https://qwertynetworks.com)")
            assertThat(request.body.readUtf8()).isEqualTo("action=session")
        }
    }

    @Test
    fun `password login requires subsequent server admission rather than successful HTTP alone`() = runTest {
        server.enqueue(MockResponse().setBody(""))
        server.enqueue(session("LOGIN"))
        assertThat(runCatching { client.login("a@example.invalid", "test-value", "ru", csrf) }.isFailure).isTrue()
        server.takeRequest()
        server.takeRequest()
        server.enqueue(MockResponse().setBody("OK"))
        server.enqueue(session("TOTP"))
        assertThat(client.login("a@example.invalid", "test-value", "ru", csrf).stage).isEqualTo(AntintwrkAuthStage.TOTP)
        val body = server.takeRequest().body.readUtf8()
        assertThat(body).contains("csrf=$csrf")
        assertThat(body).contains("lng=ru")
        server.takeRequest()
    }

    @Test
    fun `malformed unknown oversized and failing responses never admit a session`() = runTest {
        for (response in listOf(
                session("UNKNOWN"),
                MockResponse().setBody("{}"),
                MockResponse().setResponseCode(503),
            MockResponse().setChunkedBody("x".repeat(65537), 1024)
            )) {
            server.enqueue(response)
            assertThat(runCatching { client.session() }.isFailure).isTrue()
            server.takeRequest()
        }
    }

    @Test
    fun `device success redirect is not followed and still requires server admission`() = runTest {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/"))
        server.enqueue(session("AUTHENTICATED"))
        assertThat(client.confirm(AntintwrkAuthStage.DEVICE, "1234", csrf).stage).isEqualTo(AntintwrkAuthStage.AUTHENTICATED)
        assertThat(server.takeRequest().body.readUtf8()).contains("action=device-verify")
        assertThat(server.takeRequest().body.readUtf8()).isEqualTo("action=session")
    }

    @Test
    fun `restoring device confirmation reads pending mode and email only starts explicitly`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"stage":"DEVICE","csrf":"$csrf","deviceConfirmation":{"approvedDevice":true,"email":true,"emailPending":false,"requestCode":"12AB34CD"}}"""
            )
        )
        val restored = client.session()
        assertThat(restored.deviceConfirmation).isEqualTo(AntintwrkDeviceConfirmation(true, true, false, "12AB34CD"))
        assertThat(server.takeRequest().body.readUtf8()).isEqualTo("action=session")

        server.enqueue(MockResponse().setBody("""{"stage":"DEVICE","emailPending":true}"""))
        client.startDevice(csrf, AntintwrkDeviceMethod.EMAIL)
        assertThat(server.takeRequest().body.readUtf8()).isEqualTo("action=device-start&csrf=$csrf&method=email")
        server.enqueue(
            MockResponse().setBody(
                """{"stage":"DEVICE","csrf":"$csrf","deviceConfirmation":{"approvedDevice":true,"email":true,"emailPending":true}}"""
            )
        )
        assertThat(client.session().deviceConfirmation).isEqualTo(AntintwrkDeviceConfirmation(true, true, true, null))
        assertThat(server.takeRequest().body.readUtf8()).isEqualTo("action=session")

        server.enqueue(MockResponse().setBody("""["OK"]"""))
        server.enqueue(session("TOTP"))
        assertThat(client.confirm(AntintwrkAuthStage.TOTP, "123456", csrf).stage).isEqualTo(AntintwrkAuthStage.TOTP)
        assertThat(server.takeRequest().body.readUtf8()).contains("action=totp")
        assertThat(server.takeRequest().body.readUtf8()).isEqualTo("action=session")
    }

    @Test
    fun `local engine login redirects require cookie backed admission and are never followed`() = runTest {
        for (stage in listOf("DEVICE", "TOTP", "AUTHENTICATED", "LOGIN")) {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/"))
            server.enqueue(session(stage))
            val result = runCatching { client.login("member@example.invalid", "fixture-password", "en", csrf) }
            if (stage == "LOGIN") {
                assertThat(result.isFailure).isTrue()
            } else {
                assertThat(result.getOrThrow().stage.name).isEqualTo(stage)
            }
            assertThat(server.takeRequest().path).isEqualTo("/antintwrk_mobile.php")
            assertThat(server.takeRequest().body.readUtf8()).isEqualTo("action=session")
        }
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/"))
        server.enqueue(session("TOTP"))
        assertThat(client.providerSignIn("passkey", "fixture", "ticket", csrf).stage).isEqualTo(AntintwrkAuthStage.TOTP)
        server.takeRequest()
        server.takeRequest()
    }

    @Test
    fun `unexpected redirects never trigger admission or follow external links`() = runTest {
        for (location in listOf("https://example.invalid", "/other", "//example.invalid")) {
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", location))
            assertThat(runCatching { client.login("member@example.invalid", "fixture", "en", csrf) }.isFailure).isTrue()
            server.takeRequest()
        }
        assertThat(server.requestCount).isEqualTo(3)
    }

    @Test
    fun `engine password refusal and lockout are displayed as plain text without granting admission`() = runTest {
        for (message in listOf("Incorrect username or password!", "Your account is locked for 15 minutes.")) {
            server.enqueue(MockResponse().setBody("<b>$message</b>"))
            val error = runCatching { client.login("member@example.invalid", "fixture", "en", csrf) }.exceptionOrNull()
            assertThat(error).isInstanceOf(AntintwrkAccountError::class.java)
            assertThat((error as AntintwrkAccountError).messageForUser).isEqualTo(message)
            server.takeRequest()
        }
        assertThat(server.requestCount).isEqualTo(2)
    }

    @Test
    fun `logout clears local social cookies even if server is unavailable`() = runTest {
        val origin = server.url("/").toString().trimEnd('/')
        val cookies = CookieManager.getInstance()
        cookies.setCookie(origin, "native_test=value; Path=/")
        server.enqueue(MockResponse().setResponseCode(503))
        runCatching { client.logout(csrf) }
        assertThat(cookies.getCookie(origin).orEmpty()).doesNotContain("native_test=value")
    }

    @Test
    fun `provider response alone never grants access and challenge binding is sent to server`() = runTest {
        server.enqueue(MockResponse().setBody("{\"nonce\":\"fixture\",\"ticket\":\"ticket\",\"clientId\":\"fixture-client\"}"))
        assertThat(client.providerOptions("google", csrf).getString("nonce")).isEqualTo("fixture")
        assertThat(server.takeRequest().body.readUtf8()).contains("action=google-options")
        server.enqueue(MockResponse().setBody("{\"ok\":true}"))
        server.enqueue(session("LOGIN"))
        assertThat(runCatching { client.providerSignIn("google", "fixture-token", "ticket", csrf) }.isFailure).isTrue()
        val request = server.takeRequest().body.readUtf8()
        assertThat(request).contains("ticket=ticket")
        assertThat(request).contains("csrf=$csrf")
        server.takeRequest()
        server.enqueue(MockResponse().setBody(""))
        server.enqueue(session("TOTP"))
        assertThat(client.providerSignIn("passkey", "fixture-assertion", "ticket", csrf).stage).isEqualTo(AntintwrkAuthStage.TOTP)
        server.takeRequest()
        server.takeRequest()
    }
    @Test
    fun `registration and reset use protected transport and do not imply admission`() = runTest {
        for (action in listOf("register", "reset")) {
            server.enqueue(MockResponse().setBody("OK"))
            client.requestAccount(action, mapOf("email" to "member@example.invalid", "agreement" to "1"), csrf)
            val request = server.takeRequest()
            assertThat(request.method).isEqualTo("POST")
            assertThat(request.body.readUtf8()).contains("action=$action")
            assertThat(request.getHeader("Cookie")).isNotNull()
        }
        server.enqueue(MockResponse().setBody("Please use another email."))
        assertThat(runCatching { client.requestAccount("register", emptyMap(), csrf) }.exceptionOrNull())
            .isInstanceOf(AntintwrkAccountError::class.java)
    }

    @Test
    fun `google newcomer requires a separate consent-bound registration request`() = runTest {
        server.enqueue(MockResponse().setBody("""{"registrationTicket":"one-time","email":"new@example.invalid","firstName":"New"}"""))
        val error = runCatching { client.providerSignIn("google", "opaque", "ticket", csrf) }.exceptionOrNull()
        assertThat(error).isInstanceOf(AntintwrkRegistrationRequired::class.java)
        assertThat((error as AntintwrkRegistrationRequired).ticket).isEqualTo("one-time")
        server.takeRequest()
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        server.enqueue(session("TOTP"))
        assertThat(client.registerGoogle(mapOf("agreement" to "1"), "one-time", csrf).stage).isEqualTo(AntintwrkAuthStage.TOTP)
        assertThat(server.takeRequest().body.readUtf8()).contains("action=google-register")
        server.takeRequest()
    }

    @Test
    fun `invalid profile errors never admit an account`() = runTest {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"PROFILE"}"""))
        val error = runCatching { client.requestAccount("register", emptyMap(), csrf) }.exceptionOrNull()
        assertThat(error).isInstanceOf(AntintwrkRequestError::class.java)
        assertThat((error as AntintwrkRequestError).code).isEqualTo("PROFILE")
    }

    @Test
    fun `logout clears the whole private cookie jar including both domains and SSO`() {
        val cookies = mockk<CookieManager>(relaxed = true)
        every { cookies.getCookie("https://antimsg.com") } returns "fixture_source=ru"
        every { cookies.getCookie("https://antintwrk.com") } returns "fixture_target=public"
        mockkStatic(CookieManager::class)
        every { CookieManager.getInstance() } returns cookies
        every { cookies.removeAllCookies(any()) } answers {
            firstArg<android.webkit.ValueCallback<Boolean>>().onReceiveValue(true)
        }
        try {
            AntintwrkNativeAuthClient().clearLocalSession()
            verify(exactly = 1) { cookies.removeAllCookies(any()) }
            verify(exactly = 0) { cookies.setCookie(any(), any()) }
        } finally {
            unmockkStatic(CookieManager::class)
        }
    }

    @Test
    fun `new admission waits for the asynchronous cookie removal callback`() = runTest {
        val cookies = mockk<CookieManager>(relaxed = true)
        var callback: android.webkit.ValueCallback<Boolean>? = null
        every { cookies.removeAllCookies(any()) } answers { callback = firstArg() }
        mockkStatic(CookieManager::class)
        every { CookieManager.getInstance() } returns cookies
        try {
            client.clearLocalSession()
            server.enqueue(session("LOGIN"))
            val pending = async(start = CoroutineStart.UNDISPATCHED) { client.session() }
            assertThat(server.requestCount).isEqualTo(0)
            requireNotNull(callback).onReceiveValue(true)
            assertThat(pending.await().stage).isEqualTo(AntintwrkAuthStage.LOGIN)
            assertThat(server.takeRequest().getHeader("Cookie").orEmpty()).isEmpty()
        } finally {
            callback?.onReceiveValue(true)
            unmockkStatic(CookieManager::class)
        }
    }

    @Test
    fun `old server logout response cannot replace the next account cookies`() = runTest {
        val origin = server.url("/").toString()
        CookieManager.getInstance().setCookie(origin, "fixture_actor=B; Path=/")
        server.enqueue(MockResponse().setBody("OK").setHeader("Set-Cookie", "fixture_actor=A; Path=/"))
        client.logout(csrf, "fixture_actor=A")
        assertThat(server.takeRequest().getHeader("Cookie")).isEqualTo("fixture_actor=A")
        assertThat(CookieManager.getInstance().getCookie(origin)).contains("fixture_actor=B")
    }

    @Test
    fun `an HTTP response arriving after logout cannot restore a cookie`() = runTest {
        val release = CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                check(release.await(10, TimeUnit.SECONDS))
                return session("LOGIN").setHeader("Set-Cookie", "late_fixture=denied; Path=/")
            }
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { runCatching { client.session() } }
        withContext(Dispatchers.IO) { checkNotNull(server.takeRequest(10, TimeUnit.SECONDS)) }
        client.clearLocalSession()
        release.countDown()
        assertThat(pending.await().isFailure).isTrue()
        assertThat(CookieManager.getInstance().getCookie(server.url("/").toString()).orEmpty()).doesNotContain("late_fixture=")
    }
}
