/*
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package io.element.android.appnav.antintwrk

import android.webkit.CookieManager
import io.element.android.appnav.BuildConfig
import kotlinx.collections.immutable.toImmutableList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal enum class AntintwrkAuthStage { LOGIN, DEVICE, TOTP, SETUP_REQUIRED, AUTHENTICATED }
internal data class AntintwrkSocialStatus(val notifications: Int, val profileIdentity: String?, val avatar: String? = null, val name: String? = null)
internal class AntintwrkRegistrationRequired(val ticket: String, val email: String, val firstName: String, val surname: String) : Exception()
internal class AntintwrkRequestError(val code: String, val httpStatus: Int? = null) : Exception()
internal class AntintwrkAccountError(val messageForUser: String) : Exception()
internal data class AntintwrkProviderChallenge(val csrf: String, val options: JSONObject)
internal enum class AntintwrkDeviceMethod(val wireValue: String) { APPROVED_DEVICE("device"), EMAIL("email") }
internal data class AntintwrkDeviceConfirmation(
    val approvedDevice: Boolean,
    val email: Boolean,
    val emailPending: Boolean,
    val requestCode: String?,
)

internal data class AntintwrkAuthSession(
    val stage: AntintwrkAuthStage,
    val csrf: String,
    val profileIdentity: String? = null,
    val matrixUserId: String? = null,
    val domainBinding: String? = null,
    val deviceConfirmation: AntintwrkDeviceConfirmation? = null,
)

/** No logging interceptor, password persistence, browser redirects or bearer tokens. */
internal class AntintwrkNativeAuthClient(
    val origin: String = BuildConfig.ANTINTWRK_SOCIAL_ORIGIN,
    private val http: OkHttpClient = io.element.android.libraries.network.antintwrk.AntintwrkRegionalTransport.configure(
        OkHttpClient.Builder()
    ).followRedirects(false).followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS).build(),
    private val transferEpoch: Long? = null,
) {
    companion object {
        const val USER_AGENT = "ANTINTWRK Android native-client/1.0 app/${BuildConfig.ANTINTWRK_APP_VERSION} (+https://qwertynetworks.com)"
        private const val FORM_PROOF = "__Host-qsn-passkey"
    }

    private suspend fun post(
        action: String,
        fields: Map<String, String> = emptyMap(),
        cookieSnapshot: String? = null,
        captureFormProof: ((String) -> Unit)? = null,
    ): String {
        if (cookieSnapshot == null) AntintwrkSocialCookieEpoch.awaitClear()
        return withContext(Dispatchers.IO) {
        val epoch = transferEpoch ?: if (action in setOf("login", "passkey", "google", "google-register")) {
            AntintwrkSocialCookieEpoch.advance()
        } else {
            AntintwrkSocialCookieEpoch.current()
        }
        val cookies = CookieManager.getInstance()
        val body = FormBody.Builder().add("action", action).apply { fields.forEach { (key, value) -> add(key, value) } }.build()
        val request = Request.Builder().url("$origin/antintwrk_mobile.php")
            .header("Origin", origin).header("X-Antintwrk-Client", "native").header("User-Agent", USER_AGENT)
            .header("Cookie", cookieSnapshot ?: cookies.getCookie(origin).orEmpty()).post(body).build()
        http.newCall(request).apply {
            if (action in setOf("messenger-recipient", "social-domain-issue", "social-domain-consume")) timeout().timeout(8, TimeUnit.SECONDS)
        }.execute().use { response ->
            if (cookieSnapshot == null) {
                synchronized(AntintwrkSocialCookieEpoch.monitor) {
                    AntintwrkSocialCookieEpoch.check(epoch)
                    response.headers.values("Set-Cookie").forEach { cookies.setCookie(origin, it) }
                    cookies.flush()
                }
            }
            // The engine completes these actions with a local redirect. Never follow it;
            // callers must still fetch the cookie-backed admission stage.
            if (response.code == 302 && response.header("Location") == "/" &&
                action in setOf("login", "passkey", "device-verify")) {
                    return@withContext ""
                }
            require(response.body.contentLength() <= 65536) { "Response size" }
            val source = response.body.source()
            source.request(65537)
            require(source.buffer.size <= 65536) { "Request failed" }
            val result = source.buffer.readUtf8()
            if (!response.isSuccessful) throw AntintwrkRequestError(runCatching { JSONObject(result).optString("error") }.getOrDefault(""), response.code)
            if (captureFormProof != null) {
                response.headers.values("Set-Cookie").mapNotNull { Cookie.parse(request.url, it) }
                    .singleOrNull { it.name == FORM_PROOF && it.hostOnly && it.secure && it.path == "/" && it.expiresAt > System.currentTimeMillis() }
                    ?.value?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }?.let(captureFormProof)
            }
            result
        }
        }
    }

    suspend fun messengerHandoff(query: String, csrf: String): JSONObject =
        JSONObject(post("messenger-handoff", mapOf("query" to query, "csrf" to csrf)))

    suspend fun transferSocialSession(target: String, admission: AntintwrkAuthSession): AntintwrkAuthSession {
        require(target in AntintwrkSocialOrigins.allowed && target != origin && admission.stage == AntintwrkAuthStage.AUTHENTICATED)
        val epoch = AntintwrkSocialCookieEpoch.current()
        val receiver = AntintwrkNativeAuthClient(target, http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build(), epoch)
        val receiving = receiver.session()
        if (receiving.stage == AntintwrkAuthStage.AUTHENTICATED && receiving.matrixUserId == admission.matrixUserId) return receiving
        val binding = requireNotNull(receiving.domainBinding)
        val issued = JSONObject(post("social-domain-issue", mapOf("target" to target, "binding" to binding, "csrf" to admission.csrf)))
        require(issued.getString("matrixUserId") == admission.matrixUserId)
        val ticket = issued.getString("ticket").also { require(it.matches(Regex("[a-f0-9]{64}"))) }
        val consumed = JSONObject(receiver.post("social-domain-consume", mapOf("ticket" to ticket, "csrf" to receiving.csrf)))
        require(consumed.getString("matrixUserId") == admission.matrixUserId)
        return receiver.session().also {
            synchronized(AntintwrkSocialCookieEpoch.monitor) { AntintwrkSocialCookieEpoch.check(epoch) }
            require(it.stage == AntintwrkAuthStage.AUTHENTICATED && it.matrixUserId == admission.matrixUserId)
        }
    }

    internal fun routingClient(): AntintwrkNativeAuthClient = AntintwrkNativeAuthClient(
        origin,
        http.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).callTimeout(4, TimeUnit.SECONDS).build()
    )

    internal suspend fun routingSession(): AntintwrkAuthSession = routingClient().session()

    internal suspend fun storeRequest(action: String, actor: String, csrf: String, fields: Map<String, String>, cookies: String): JSONObject {
        require(action in setOf("store-catalog", "store-order", "store-verify"))
        return JSONObject(post(action, fields + mapOf("actor" to actor, "csrf" to csrf), cookieSnapshot = cookies)).also {
            require(it.optBoolean("ok") && it.optString("matrixUserId") == actor)
        }
    }

    suspend fun messengerRecipient(target: String, csrf: String): JSONObject =
        JSONObject(post("messenger-recipient", mapOf("target" to target, "csrf" to csrf)))

    suspend fun recoverySecret(actor: String, operation: String, csrf: String): String? = withContext(Dispatchers.IO) {
        require(operation in setOf("read", "create"))
        val ticket = JSONObject(post("messenger-recovery", mapOf("operation" to operation, "csrf" to csrf)))
        require(ticket.getString("matrixUserId") == actor)
        val payload = JSONObject().put("operation", operation).put("assertion", ticket.getString("assertion"))
        val request = Request.Builder().url("https://auth.antimsg.com/social-identity/recovery")
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        http.newCall(request).execute().use { response ->
            require(response.isSuccessful)
            val source = response.body.source()
            source.request(4097)
            require(source.buffer.size <= 4096)
            val result = JSONObject(source.buffer.readUtf8())
            require(result.getString("matrixUserId") == actor)
            if (result.isNull("secret")) {
                null
            } else {
                result.getString("secret").also {
                require(it.matches(Regex("[A-Za-z0-9_-]{64}")))
            }
            }
        }
    }

    suspend fun session(cookieSnapshot: String? = null): AntintwrkAuthSession =
        decodeSession(post("session", cookieSnapshot = cookieSnapshot))

    private fun decodeSession(payload: String): AntintwrkAuthSession {
        val json = JSONObject(payload)
        val csrf = json.getString("csrf")
        require(csrf.matches(Regex("[a-f0-9]{64}")))
        val stage = AntintwrkAuthStage.valueOf(json.getString("stage"))
        val confirmation = if (stage == AntintwrkAuthStage.DEVICE && json.has("deviceConfirmation")) {
            val methods = json.getJSONObject("deviceConfirmation")
            val email = methods.getBoolean("email")
            val emailPending = if (methods.has("emailPending")) methods.getBoolean("emailPending") else false
            val requestCode = if (methods.has("requestCode")) {
                methods.getString("requestCode").also { require(it.matches(Regex("[A-F0-9]{8}"))) }
            } else {
                null
            }
            require(!emailPending || email && requestCode == null)
            AntintwrkDeviceConfirmation(methods.getBoolean("approvedDevice"), email, emailPending, requestCode)
        } else {
            null
        }
        return AntintwrkAuthSession(
            stage,
            csrf,
            json.optString("profileIdentity").takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,100}")) },
            json.optString("matrixUserId").takeIf { io.element.android.libraries.matrix.api.user.AntintwrkMatrixIdentity.socialId(it) != null },
            json.optString("domainBinding").takeIf { it.matches(Regex("[a-f0-9]{64}")) },
            confirmation,
        )
    }

    suspend fun login(email: String, password: String, language: String, csrf: String): AntintwrkAuthSession {
        val result = post("login", mapOf("email" to email.trim(), "password" to password, "lng" to language, "csrf" to csrf)).trim()
        if (result.isNotEmpty() && result != "OK") throw accountError(result)
        return session().also { require(it.stage != AntintwrkAuthStage.LOGIN) { "Sign in failed" } }
    }

    suspend fun providerOptions(provider: String, csrf: String): JSONObject = JSONObject(post("$provider-options", mapOf("csrf" to csrf)))
    suspend fun providerChallenge(provider: String): AntintwrkProviderChallenge {
        require(provider in setOf("passkey", "google"))
        // Login-page state can outlive the binding cookie, especially after logout.
        // Capture a fresh cookie-backed CSRF and retain it for this one-use challenge.
        val csrf = session().csrf
        return AntintwrkProviderChallenge(csrf, providerOptions(provider, csrf))
    }
    suspend fun providerSignIn(provider: String, credential: String, ticket: String, csrf: String): AntintwrkAuthSession {
        val result = try {
            post(provider, mapOf("credential" to credential, "ticket" to ticket, "csrf" to csrf)).trim()
        } catch (error: AntintwrkRequestError) {
            if (provider == "passkey" && error.code == "CREDENTIAL_INVALID") throw AntintwrkPasskeyFailure("PK-VERIFY", verification = true)
            throw error
        }
        if (provider == "passkey") {
            if (result.isNotEmpty() && result != "OK") throw accountError(result)
        } else {
            val json = JSONObject(result)
            if (json.has("registrationTicket")) {
                throw AntintwrkRegistrationRequired(
                json.getString("registrationTicket"),
                    json.getString("email"),
                    json.optString("firstName"),
                    json.optString("surname"),
            )
            }
            require(json.optBoolean("ok"))
        }
        return session().also {
            if (it.stage == AntintwrkAuthStage.LOGIN && provider == "passkey") throw AntintwrkPasskeyFailure("PK-SESSION", verification = true)
            require(it.stage != AntintwrkAuthStage.LOGIN)
        }
    }

    suspend fun requestAccount(action: String, fields: Map<String, String>, csrf: String) {
        require(action in setOf("register", "reset"))
        val result = post(action, fields + ("csrf" to csrf)).trim()
        if (result != "OK") {
            throw accountError(result)
        }
    }

    private fun accountError(result: String) = AntintwrkAccountError(
        android.text.Html.fromHtml(result, android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim().take(300)
    )

    suspend fun registerGoogle(fields: Map<String, String>, ticket: String, csrf: String): AntintwrkAuthSession {
        require(JSONObject(post("google-register", fields + mapOf("ticket" to ticket, "csrf" to csrf))).optBoolean("ok"))
        return session().also { require(it.stage != AntintwrkAuthStage.LOGIN) }
    }

    suspend fun status(csrf: String): AntintwrkSocialStatus {
        val json = JSONObject(post("status", mapOf("csrf" to csrf)))
        return AntintwrkSocialStatus(
            json.getInt("notifications").coerceIn(0, 9999),
            json.optString("profileIdentity").takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,100}")) },
            json.optString("profileAvatar").takeIf { it.isNotBlank() },
            json.optString("profileName").takeIf { it.isNotBlank() }
        )
    }

    suspend fun searchPeople(query: String, csrf: String): io.element.android.libraries.matrix.api.user.MatrixSearchUserResults {
        val json = JSONObject(post("messenger-search", mapOf("query" to query.take(60), "csrf" to csrf)))
        val rows = json.getJSONArray("results")
        val people = (0 until rows.length().coerceAtMost(24)).mapNotNull { index ->
            val item = rows.getJSONObject(index)
            val id = item.optString("userId")
            if (io.element.android.libraries.matrix.api.user.AntintwrkMatrixIdentity.socialId(id) == null) {
                null
            } else {
                io.element.android.libraries.matrix.api.user.MatrixUser(io.element.android.libraries.matrix.api.core.UserId(id), item.optString("displayName"))
            }
        }
        return io.element.android.libraries.matrix.api.user.MatrixSearchUserResults(people.toImmutableList(), json.optBoolean("limited"))
    }

    suspend fun avatar(value: String): android.graphics.Bitmap? = withContext(Dispatchers.IO) {
        val policy = AntintwrkWebPolicy(origin)
        val url = policy.canonical(if (value.startsWith("/")) origin + value else value)
        if (!policy.sameOrigin(url)) return@withContext null
        val request = Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful || response.body.contentLength() > 2_000_000) return@withContext null
            val source = response.body.source()
            source.request(2_000_001)
            if (source.buffer.size > 2_000_000) return@withContext null
            val bytes = source.buffer.readByteArray()
            val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) return@withContext null
            options.inJustDecodeBounds = false
            options.inSampleSize = (maxOf(options.outWidth, options.outHeight) / 96).coerceAtLeast(1)
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }
    }

    suspend fun startDevice(csrf: String, method: AntintwrkDeviceMethod? = null) {
        val fields = mapOf("csrf" to csrf)
        post("device-start", if (method == null) fields else fields + ("method" to method.wireValue))
    }

    suspend fun push(action: String, csrf: String, fields: Map<String, String> = emptyMap(), cookieSnapshot: String? = null): JSONObject {
        require(action in setOf("push-settings", "push-preferences", "push-subscribe", "push-unsubscribe"))
        return JSONObject(post(action, fields + ("csrf" to csrf), cookieSnapshot))
    }

    suspend fun confirm(stage: AntintwrkAuthStage, code: String, csrf: String): AntintwrkAuthSession {
        val result = post(if (stage == AntintwrkAuthStage.DEVICE) "device-verify" else "totp", mapOf("code" to code, "csrf" to csrf))
        if (stage == AntintwrkAuthStage.TOTP) require(org.json.JSONArray(result).optString(0) == "OK")
        return session()
    }

    /** Clear immediately; return only in-memory snapshots for bounded server cleanup. */
    fun clearLocalSessions(): Map<String, String> = clearCookieState { cookies ->
        AntintwrkSocialOrigins.allowed.mapNotNull { target ->
            cookies.getCookie(target)?.takeIf(String::isNotBlank)?.let { target to it }
        }.toMap()
    }

    fun clearLocalSession(): String = clearCookieState { it.getCookie(origin).orEmpty() }

    private fun <T> clearCookieState(snapshot: (CookieManager) -> T): T = synchronized(AntintwrkSocialCookieEpoch.monitor) {
        val clearing = AntintwrkSocialCookieEpoch.beginClear()
        val cookies = CookieManager.getInstance()
        val previous = snapshot(cookies)
        // This is the app-private WebView jar, not Chrome's browser cookies. Cookie
        // names alone cannot delete Domain/Path/HttpOnly variants or MAS SSO state.
        try {
            android.webkit.WebStorage.getInstance().deleteAllData()
            cookies.removeAllCookies {
                runCatching { cookies.flush() }.fold(
                    onSuccess = { clearing.complete(Unit) },
                    onFailure = { clearing.completeExceptionally(it) },
                )
            }
        } catch (failure: Exception) {
            clearing.completeExceptionally(failure)
            throw failure
        }
        previous
    }

    suspend fun revokeSocialSessions(snapshots: Map<String, String>, actor: String?, pushFid: String) = supervisorScope {
        if (actor == null) return@supervisorScope
        for ((target, snapshot) in snapshots) {
            require(target in AntintwrkSocialOrigins.allowed)
            launch {
                val client = AntintwrkNativeAuthClient(target, http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build())
                try {
                    client.revokeSnapshot(snapshot, actor, if (target == origin) pushFid else "")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Local sign-out has completed, and the other host has its own cleanup.
                }
            }
        }
    }

    private suspend fun revokeSnapshot(snapshot: String, actor: String, pushFid: String) {
        var proof: String? = null
        val session = decodeSession(post("session", cookieSnapshot = snapshot, captureFormProof = { proof = it }))
        if (session.stage != AntintwrkAuthStage.AUTHENTICATED || session.matrixUserId != actor) return
        val cookies = proof?.let { fresh ->
            (snapshot.split(';').map(String::trim).filterNot { it.substringBefore('=') == FORM_PROOF } + "$FORM_PROOF=$fresh").joinToString("; ")
        } ?: snapshot
        if (pushFid.isNotEmpty()) {
            try {
                push("push-unsubscribe", session.csrf, mapOf("fid" to pushFid), cookies)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed push unsubscribe must still allow revocation of the old session.
            }
        }
        logout(session.csrf, cookies)
    }

    suspend fun logout(csrf: String, cookieSnapshot: String? = null) {
        try {
            post("logout", mapOf("csrf" to csrf), cookieSnapshot)
        } finally {
            if (cookieSnapshot == null) clearLocalSession()
        }
    }
}
