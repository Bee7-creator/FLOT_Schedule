package com.bee7.dayfloat

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Browser-based Google OAuth 2.0 authorization with PKCE for DayFloat.
 *
 * Flow:
 *  1. [buildAuthUri] builds the accounts.google.com authorization URL with
 *     an S256 code challenge plus a random state, and stores the pending
 *     state + verifier in [Prefs] before the system browser is opened
 *     (they must survive the browser hop, so SharedPreferences is used).
 *  2. The browser redirects to `com.googleusercontent.apps.<client-id>:/oauth2redirect`
 *     (the only redirect form Google accepts for Android OAuth clients),
 *     which is caught by the deep-link intent filter registered for
 *     [CalendarPickerActivity]. The redirect Uri is handled in BOTH
 *     onCreate (fresh launch from the browser) and onNewIntent
 *     (singleTask instance already alive).
 *  3. [handleRedirect] verifies the state, exchanges the authorization code
 *     for tokens (PKCE verifier, no client secret - installed-app flow) and
 *     stores them via [Prefs.setGoogleTokens]. The token exchange POSTs the
 *     exact same redirect_uri that was used in the authorization request.
 *  4. [ensureFreshAccessToken] transparently refreshes an expiring access
 *     token using the stored refresh token.
 *
 * Security:
 *  - Only `calendar.readonly` is requested, and the granted scope is
 *    verified after the exchange; any broader grant is rejected.
 *  - Token values are never logged; logs carry only booleans, HTTP codes
 *    and expiry numbers. Failure messages surfaced in the UI never
 *    contain token material either.
 */
object GoogleAuth {

    private const val TAG = "DayFloat"

    /** The only scope DayFloat asks for, strictly read-only. */
    const val SCOPE = "https://www.googleapis.com/auth/calendar.readonly"

    private const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
    private const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"
    private const val REVOKE_ENDPOINT = "https://oauth2.googleapis.com/revoke"

    /** Refresh this long before expiry so an in-flight request never rides a dead token. */
    private const val TOKEN_EXPIRY_SLACK_MS = 60_000L
    private const val HTTP_TIMEOUT_MS = 15_000

    /** Outcome of a deep-link redirect: success flag plus an optional, UI-safe error message. */
    data class AuthResult(val success: Boolean, val error: String? = null)

    private fun clientId(): String = BuildConfig.GOOGLE_CLIENT_ID.trim()

    /** True when the OAuth client ID is available at build time. */
    fun isConfigured(): Boolean = clientId().isNotBlank()

    /** True when a refresh token is stored, i.e. the user completed sign-in. */
    fun isConnected(context: Context): Boolean = Prefs.getGoogleRefreshToken(context).isNotBlank()

    /**
     * Redirect URI for the Android OAuth client: Google auto-accepts
     * `com.googleusercontent.apps.<client-id>:/` style redirects for
     * Android clients. The scheme matches the intent filter in the manifest.
     */
    fun redirectUri(): String =
        "com.googleusercontent.apps." +
            clientId().removeSuffix(".apps.googleusercontent.com") +
            ":/oauth2redirect"

    /**
     * Builds the authorization URI and stores the pending PKCE state and
     * verifier. Returns null when no client ID is configured. Any error
     * from a previous attempt is cleared, because a new attempt starts now.
     */
    fun buildAuthUri(context: Context): Uri? {
        val clientId = clientId()
        if (clientId.isBlank()) return null

        val state = randomUrlSafeToken().take(24)
        val verifier = randomUrlSafeToken()
        Prefs.setGooglePendingAuth(context, state, verifier)
        Prefs.clearGoogleLastError(context)

        return Uri.parse(AUTH_ENDPOINT).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", redirectUri())
            .appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", s256Challenge(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("access_type", "offline")
            .appendQueryParameter("prompt", "consent")
            .appendQueryParameter("include_granted_scopes", "false")
            .build()
    }

    /**
     * Handles an OAuth redirect caught through the deep-link intent filter.
     * Returns an [AuthResult]; on failure the message is also persisted so
     * the Google cards in the picker and on the setup screen can show it.
     */
    fun handleRedirect(context: Context, uri: Uri): AuthResult {
        // Not an OAuth redirect at all - ignore silently, no error state.
        if (!uri.scheme.orEmpty().startsWith("com.googleusercontent.apps")) {
            return AuthResult(false)
        }

        uri.getQueryParameter("error")?.let { error ->
            Log.w(TAG, "OAuth redirect carried error: $error")
            Prefs.clearGooglePendingAuth(context)
            return fail(context, context.getString(R.string.google_err_denied, error))
        }

        val state = uri.getQueryParameter("state")
        val code = uri.getQueryParameter("code")
        if (state.isNullOrBlank() || code.isNullOrBlank()) {
            Log.w(TAG, "OAuth redirect missing state or code")
            return fail(context, context.getString(R.string.google_err_missing_params))
        }
        val pendingState = Prefs.getGooglePendingState(context)
        val verifier = Prefs.getGooglePendingVerifier(context)
        if (pendingState.isBlank() || verifier.isBlank() || pendingState != state) {
            Log.w(TAG, "OAuth state mismatch - dropping redirect")
            Prefs.clearGooglePendingAuth(context)
            return fail(context, context.getString(R.string.google_err_state_mismatch))
        }

        val clientId = clientId()
        if (clientId.isBlank()) {
            return fail(context, context.getString(R.string.google_error_no_client))
        }

        return try {
            val response = postForm(
                TOKEN_ENDPOINT,
                mapOf(
                    "code" to code,
                    "client_id" to clientId,
                    // Must byte-match the redirect_uri sent in the
                    // authorization request or Google rejects the exchange.
                    "redirect_uri" to redirectUri(),
                    "grant_type" to "authorization_code",
                    "code_verifier" to verifier
                )
            )
            val grantedScope = response.optString("scope", "")
            if (!grantedScope.contains(SCOPE)) {
                Log.w(TAG, "Granted scope is missing calendar.readonly - rejecting grant")
                Prefs.clearGooglePendingAuth(context)
                return fail(context, context.getString(R.string.google_err_scope_missing))
            }
            val accessToken = response.optString("access_token", "")
            val refreshToken = response.optString("refresh_token", "")
            val expiresIn = response.optLong("expires_in", 0L)
            if (accessToken.isBlank() || expiresIn <= 0L) {
                Log.w(TAG, "Token exchange response incomplete (expires_in=$expiresIn)")
                return fail(context, context.getString(R.string.google_err_incomplete_token))
            }
            // prompt=consent normally returns a fresh refresh token; keep the
            // previous one as a fallback so an existing connection is not lost.
            val storedRefresh = refreshToken.ifBlank { Prefs.getGoogleRefreshToken(context) }
            Prefs.setGoogleTokens(
                context,
                accessToken,
                storedRefresh,
                System.currentTimeMillis() + expiresIn * 1000L
            )
            Prefs.clearGooglePendingAuth(context)
            Prefs.clearGoogleLastError(context)
            Log.i(TAG, "Google sign-in complete (scope=calendar.readonly, expires_in=$expiresIn)")
            AuthResult(true)
        } catch (t: Throwable) {
            Log.w(TAG, "OAuth token exchange failed", t)
            // t.message is a status code or a transport description; it
            // never contains token material (tokens are not logged).
            val detail = t.message ?: t.javaClass.simpleName
            fail(context, context.getString(R.string.google_err_exchange, detail))
        }
    }

    /** Persists a sign-in failure and returns its [AuthResult]. */
    private fun fail(context: Context, message: String): AuthResult {
        Prefs.setGoogleLastError(context, message)
        return AuthResult(false, message)
    }

    /**
     * Returns a valid access token, refreshing it transparently when it is
     * about to expire. Returns null when the user is not connected or the
     * refresh failed (callers fall back to the offline cache/provider).
     */
    @Synchronized
    fun ensureFreshAccessToken(context: Context): String? {
        if (!isConfigured()) return null
        val now = System.currentTimeMillis()
        val accessToken = Prefs.getGoogleAccessToken(context)
        if (accessToken.isNotBlank() && now < Prefs.getGoogleTokenExpiry(context) - TOKEN_EXPIRY_SLACK_MS) {
            return accessToken
        }

        val refreshToken = Prefs.getGoogleRefreshToken(context)
        if (refreshToken.isBlank()) return null

        return try {
            val response = postForm(
                TOKEN_ENDPOINT,
                mapOf(
                    "client_id" to clientId(),
                    "refresh_token" to refreshToken,
                    "grant_type" to "refresh_token"
                )
            )
            val newAccess = response.optString("access_token", "")
            val expiresIn = response.optLong("expires_in", 0L)
            if (newAccess.isBlank() || expiresIn <= 0L) {
                Log.w(TAG, "Token refresh response incomplete (expires_in=$expiresIn)")
                return null
            }
            Prefs.setGoogleTokens(
                context,
                newAccess,
                refreshToken,
                System.currentTimeMillis() + expiresIn * 1000L
            )
            Log.d(TAG, "Google access token refreshed (expires_in=$expiresIn)")
            newAccess
        } catch (t: Throwable) {
            Log.w(TAG, "Google token refresh failed", t)
            null
        }
    }

    /**
     * Revokes the refresh token (best effort) and clears every stored
n     * Google credential, then falls back to the local data source.
     */
    fun disconnect(context: Context) {
        val refreshToken = Prefs.getGoogleRefreshToken(context)
        if (refreshToken.isNotBlank()) {
            try {
                // Fire-and-forget revoke; the connection is fully drained and
                // disconnected inside postForm, so nothing to close here.
                postForm(REVOKE_ENDPOINT, mapOf("token" to refreshToken))
            } catch (t: Throwable) {
                Log.w(TAG, "Token revoke failed (ignoring)", t)
            }
        }
        Prefs.clearGoogleTokens(context)
        Prefs.clearGooglePendingAuth(context)
        Prefs.clearGoogleLastError(context)
        Prefs.setDataSource(context, Prefs.DATA_SOURCE_LOCAL)
        Log.i(TAG, "Google account disconnected; data source back to local provider")
    }

    // ------------------------------------------------------------------
    // PKCE + low-level HTTP
    // ------------------------------------------------------------------

    private fun randomUrlSafeToken(): String {
        val bytes = ByteArray(64)
        SecureRandom().nextBytes(bytes)
        return Base64.encodeToString(
            bytes,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )
    }

    private fun s256Challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return Base64.encodeToString(
            digest,
            Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
        )
    }

    /**
     * POSTs an application/x-www-form-urlencoded request and parses the
     * JSON response. Error bodies are never logged - they can echo token
     * material - only the HTTP status is.
     */
    private fun postForm(url: String, params: Map<String, String>): JSONObject {
        val body = params.entries.joinToString("&") { entry ->
            URLEncoder.encode(entry.key, "UTF-8") + "=" + URLEncoder.encode(entry.value, "UTF-8")
        }
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            if (status !in 200..299) {
                throw IOException("HTTP $status from ${url.substringBefore('?')}")
            }
            val text = connection.inputStream.bufferedReader().use { it.readText() }
            return JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }
}
