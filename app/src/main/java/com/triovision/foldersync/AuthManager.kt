package com.triovision.foldersync

import android.app.Activity
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

class AuthException(val code: String, message: String) : IOException(message)
class NotSignedInException : IOException("Please sign in to OneDrive first.")

/**
 * Microsoft identity platform (OAuth 2.0 authorization-code flow + PKCE) for a public
 * client. No client secret. The browser returns to folderbridge://auth.
 */
class AuthManager(private val store: TokenStore, private val http: OkHttpClient) {

    companion object {
        private val AUTHORITY = "https://login.microsoftonline.com/${BuildConfig.TENANT}/oauth2/v2.0"
        const val SCOPES = "Files.ReadWrite offline_access User.Read"
    }

    private val mutex = Mutex()

    // In-memory copy of the access token: avoids decrypting prefs on every request.
    @Volatile private var memToken: String? = null
    @Volatile private var memExpiresAt = 0L

    @Volatile private var signedInCache: Boolean? = null

    fun isSignedIn(): Boolean =
        signedInCache ?: (store.refreshToken != null).also { signedInCache = it }
    fun hasPendingSignIn(): Boolean = store.pkceState != null

    fun signOut() {
        store.clearAll()
        memToken = null
        memExpiresAt = 0L
        signedInCache = false
    }

    // ---- Step 1: open the Microsoft sign-in page ----
    fun signIn(activity: Activity) {
        val verifier = randomUrlSafe(64)
        val challenge = base64Url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
        val state = randomUrlSafe(16)
        store.pkceVerifier = verifier
        store.pkceState = state

        val uri = Uri.parse("$AUTHORITY/authorize").buildUpon()
            .appendQueryParameter("client_id", BuildConfig.CLIENT_ID)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", BuildConfig.REDIRECT_URI)
            .appendQueryParameter("response_mode", "query")
            .appendQueryParameter("scope", SCOPES)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("prompt", "select_account")
            .build()
        CustomTabsIntent.Builder().build().launchUrl(activity, uri)
    }

    // ---- Step 2: browser came back to folderbridge://auth?code=... ----
    suspend fun handleRedirect(uri: Uri) {
        val error = uri.getQueryParameter("error")
        if (error != null) {
            clearPending()
            throw AuthException(error, uri.getQueryParameter("error_description") ?: error)
        }
        val code = uri.getQueryParameter("code") ?: throw IOException("No authorization code returned.")
        if (uri.getQueryParameter("state") != store.pkceState) {
            clearPending()
            throw IOException("Sign-in response did not match the request. Please try again.")
        }
        val verifier = store.pkceVerifier ?: throw IOException("Sign-in session expired. Please try again.")
        try {
            val json = tokenRequest(
                mapOf(
                    "client_id" to BuildConfig.CLIENT_ID,
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to BuildConfig.REDIRECT_URI,
                    "code_verifier" to verifier,
                    "scope" to SCOPES
                )
            )
            saveTokens(json)
        } finally {
            clearPending()
        }
    }

    // ---- Tokens ----
    suspend fun accessToken(): String {
        memToken?.let { if (System.currentTimeMillis() < memExpiresAt - 120_000) return it }
        mutex.withLock {
            val now = System.currentTimeMillis()
            memToken?.let { if (now < memExpiresAt - 120_000) return it }
            val t = store.accessToken
            if (t != null && now < store.expiresAt - 120_000) {
                memToken = t
                memExpiresAt = store.expiresAt
                return t
            }
            return refreshLocked()
        }
    }

    /** [stale] = the token that just got a 401; if someone already refreshed it, do nothing. */
    suspend fun forceRefresh(stale: String? = null) {
        mutex.withLock {
            if (stale != null && memToken != null && memToken != stale) return
            refreshLocked()
        }
    }

    private suspend fun refreshLocked(): String {
        val rt = store.refreshToken ?: throw NotSignedInException()
        try {
            val json = tokenRequest(
                mapOf(
                    "client_id" to BuildConfig.CLIENT_ID,
                    "grant_type" to "refresh_token",
                    "refresh_token" to rt,
                    "scope" to SCOPES
                )
            )
            saveTokens(json)
        } catch (e: AuthException) {
            if (e.code == "invalid_grant" || e.code == "interaction_required") {
                store.clearAll()
                memToken = null
                memExpiresAt = 0L
                signedInCache = false
                throw NotSignedInException()
            }
            throw e
        }
        return store.accessToken ?: throw NotSignedInException()
    }

    private fun saveTokens(j: JSONObject) {
        store.accessToken = j.getString("access_token")
        val rt = j.optString("refresh_token")
        if (rt.isNotEmpty()) store.refreshToken = rt
        signedInCache = store.refreshToken != null
        store.expiresAt = System.currentTimeMillis() + j.optLong("expires_in", 3600) * 1000
        memToken = store.accessToken
        memExpiresAt = store.expiresAt
    }

    private fun clearPending() {
        store.pkceVerifier = null
        store.pkceState = null
    }

    private suspend fun tokenRequest(form: Map<String, String>): JSONObject = withContext(Dispatchers.IO) {
        val body = FormBody.Builder().apply { form.forEach { (k, v) -> add(k, v) } }.build()
        val req = Request.Builder().url("$AUTHORITY/token").post(body).build()
        http.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            val json = try { JSONObject(text) } catch (_: Exception) { JSONObject() }
            if (!r.isSuccessful) {
                throw AuthException(json.optString("error"), json.optString("error_description", "HTTP ${r.code}"))
            }
            json
        }
    }

    private fun randomUrlSafe(bytes: Int): String {
        val b = ByteArray(bytes)
        SecureRandom().nextBytes(b)
        return base64Url(b)
    }

    private fun base64Url(b: ByteArray): String =
        Base64.encodeToString(b, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
}
