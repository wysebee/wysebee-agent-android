package com.wysebee.agent.android.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Signing in to Wysebee from the phone, so pairing needs no QR code and no code (2026-12-10:
 * the Mac app's sign-in, `signin.rs`, brought to Android). [Agent.signIn] drives it:
 *
 * ```
 * GET  <cloud>/api/v1/web/config                  which sign-in the cloud has (modeOf)
 * GET  <issuer>.well-known/openid-configuration   where to sign in (endpointsOf)
 * the phone's browser: authorizeUrl               the person signs in, or signs up
 * REDIRECT_URI?code=…&state=…                     the phone hands it back to the app (codeOf)
 * POST <token endpoint> (code + PKCE)             the person's tokens
 * POST <cloud>/api/v1/agent-links/offers (Bearer) a pairing offered to this phone
 * POST <cloud>/api/v1/agent-links/start (offer)   paired at once, as a new agent
 * ```
 *
 * The app signs in as Wysebee Agent for Android's own Auth0 Native application, which the cloud
 * names in its web config (`auth.android_client_id`; none: pair with a code): authorization code
 * + PKCE, **no client secret** (one in an installed app is no secret), the cloud's API as
 * `audience`. Nothing of the application is in this code but its callback, [REDIRECT_URI], which
 * the application allows and the app's manifest catches. **The access token is kept in memory
 * only**, until the pairing is made or the offer runs out.
 */
object SignIn {
    /** The application's Allowed Callback URL: the app's own scheme. */
    const val REDIRECT_URI = "com.wysebee.android://auth.wysebee.com/android/com.wysebee.android/callback"
    /** Who the person is, and the cloud's API. Nothing offline. */
    const val SCOPE = "openid profile email"
    const val WEB_CONFIG = "/api/v1/web/config"

    /** How a cloud is signed in to, from its web config. */
    sealed interface Mode {
        /** An OpenID provider (Auth0), as the Android app's own application. */
        data class Oidc(val issuer: String, val clientId: String, val audience: String, val connection: String) : Mode
        /** A self-hosted server with no sign-in: anyone here is its owner. */
        data object Open : Mode
        /** None the app can do: pair with a code typed in Wysebee. */
        data object Code : Mode
    }

    /** The mode a web config says. Signing in needs the Android app's own application
     *  (`android_client_id`): the site's and the desktop apps' do not allow its callback. */
    fun modeOf(config: JSONObject): Mode {
        val auth = config.optJSONObject("auth") ?: JSONObject()
        fun text(key: String) = if (auth.isNull(key)) "" else auth.optString(key).trim()
        val issuer = text("issuer")
        val clientId = text("android_client_id")
        if (issuer.isNotEmpty() && clientId.isNotEmpty()) {
            return Mode.Oidc(if (issuer.endsWith('/')) issuer else "$issuer/", clientId, text("audience"), text("connection"))
        }
        if (config.optString("edition") == "selfhost" && auth.optString("mode") == "none") return Mode.Open
        return Mode.Code
    }

    /** The provider's authorize and token endpoints, from its discovery document; null when it
     *  has none, or one that is not https (or http on the phone itself, for tests). */
    fun endpointsOf(discovery: JSONObject): Pair<String, String>? {
        val authorize = discovery.optString("authorization_endpoint")
        val token = discovery.optString("token_endpoint")
        return if (secure(authorize) && secure(token)) authorize to token else null
    }

    private fun secure(url: String): Boolean {
        val u = url.toHttpUrlOrNull() ?: return false
        return u.isHttps || u.host == "127.0.0.1" || u.host == "localhost"
    }

    private fun base64url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** A random URL-safe string of [bytes] random bytes. */
    fun randomString(bytes: Int): String = base64url(ByteArray(bytes).also { SecureRandom().nextBytes(it) })

    /** A PKCE pair: the verifier kept here, and its S256 challenge sent to the provider. */
    data class Pkce(val verifier: String, val challenge: String) {
        companion object {
            fun new(): Pkce = of(randomString(32))
            fun of(verifier: String): Pkce =
                Pkce(verifier, base64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
        }
    }

    /** The provider's sign-in page, for the phone's browser; null when [endpoint] is no address.
     *  [signUp]: Auth0's sign-up form. [fresh]: ask for the person again (`prompt=login`),
     *  after signing out, so another account can be chosen. */
    fun authorizeUrl(endpoint: String, clientId: String, audience: String, connection: String, challenge: String, state: String, signUp: Boolean, fresh: Boolean): String? {
        val b = endpoint.toHttpUrlOrNull()?.newBuilder() ?: return null
        b.addQueryParameter("response_type", "code")
            .addQueryParameter("client_id", clientId)
            .addQueryParameter("redirect_uri", REDIRECT_URI)
            .addQueryParameter("scope", SCOPE)
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
        if (audience.isNotEmpty()) b.addQueryParameter("audience", audience)
        if (connection.isNotEmpty()) b.addQueryParameter("connection", connection)
        if (signUp) b.addQueryParameter("screen_hint", "signup")
        if (fresh) b.addQueryParameter("prompt", "login")
        return b.build().toString()
    }

    /** What came back to [REDIRECT_URI]. */
    sealed interface Back {
        data class Code(val code: String) : Back
        /** The person said no on the provider's page. */
        data object Cancelled : Back
        /** Not our answer (another `state`), or one that could not be read. */
        data object Failed : Back
    }

    /** The code the provider sent back in [uri] (`REDIRECT_URI?code=…&state=…`), or why there is
     *  none; null when [uri] is not the callback at all. */
    fun codeOf(uri: String, state: String): Back? {
        if (uri != REDIRECT_URI && !uri.startsWith("$REDIRECT_URI?")) return null
        val query = uri.substringAfter('?', "").substringBefore('#')
        val fields = query.split('&').filter { it.isNotEmpty() }.associate { part ->
            part.substringBefore('=') to runCatching { URLDecoder.decode(part.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
        }
        fields["error"]?.let { return if (it == "access_denied") Back.Cancelled else Back.Failed }
        val code = fields["code"].orEmpty()
        return if (fields["state"] == state && code.isNotEmpty()) Back.Code(code) else Back.Failed
    }

    /** Who signed in, from the ID token's claims. Read, not verified: it is only shown here,
     *  and the cloud checks the access token itself. */
    fun accountOf(idToken: String): Account {
        val claims = runCatching {
            JSONObject(String(Base64.getUrlDecoder().decode(idToken.split('.')[1].trimEnd('='))))
        }.getOrDefault(JSONObject())
        val email = claims.optString("email")
        val name = claims.optString("name").takeIf { it != email }.orEmpty()
        return Account(name, email)
    }
}
