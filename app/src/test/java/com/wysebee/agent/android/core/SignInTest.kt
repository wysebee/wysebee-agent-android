package com.wysebee.agent.android.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SignInTest {
    @Test fun modes() {
        val oidc = JSONObject().put("auth", JSONObject().put("issuer", " https://auth.wysebee.example ").put("android_client_id", "a")
            .put("desktop_client_id", "d").put("audience", "aud").put("connection", JSONObject.NULL))
        assertEquals(SignIn.Mode.Oidc("https://auth.wysebee.example/", "a", "aud", ""), SignIn.modeOf(oidc))
        // The desktop apps' application is not the Android app's: no sign-in here.
        val desktopOnly = JSONObject().put("auth", JSONObject().put("issuer", "https://auth.wysebee.example/").put("desktop_client_id", "d"))
        assertEquals(SignIn.Mode.Code, SignIn.modeOf(desktopOnly))
        assertEquals(SignIn.Mode.Open, SignIn.modeOf(JSONObject().put("edition", "selfhost").put("auth", JSONObject().put("mode", "none"))))
        assertEquals(SignIn.Mode.Code, SignIn.modeOf(JSONObject().put("auth", JSONObject().put("mode", "none"))))
        assertEquals(SignIn.Mode.Code, SignIn.modeOf(JSONObject()))
    }

    @Test fun endpoints() {
        fun d(a: String, t: String) = JSONObject().put("authorization_endpoint", a).put("token_endpoint", t)
        assertEquals("https://a/authorize" to "https://a/token", SignIn.endpointsOf(d("https://a/authorize", "https://a/token")))
        assertEquals("http://localhost:1/a" to "http://127.0.0.1:1/t", SignIn.endpointsOf(d("http://localhost:1/a", "http://127.0.0.1:1/t")))
        assertNull(SignIn.endpointsOf(d("http://a/authorize", "https://a/token")))
        assertNull(SignIn.endpointsOf(d("https://a/authorize", "not a url")))
        assertNull(SignIn.endpointsOf(JSONObject()))
    }

    @Test fun pkceAndTheAuthorizeUrl() {
        // RFC 7636's own example.
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", SignIn.Pkce.of("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk").challenge)
        assertEquals(43, SignIn.Pkce.new().verifier.length)
        val url = SignIn.authorizeUrl("https://a/authorize?x=1", "c", "", "Username-Password", "ch", "st", signUp = false, fresh = true)!!
        assertEquals(
            "https://a/authorize?x=1&response_type=code&client_id=c&redirect_uri=com.wysebee.android%3A%2F%2Fauth.wysebee.com%2Fandroid%2Fcom.wysebee.android%2Fcallback" +
                "&scope=openid%20profile%20email&state=st&code_challenge=ch&code_challenge_method=S256&connection=Username-Password&prompt=login",
            url,
        )
        assertNull(SignIn.authorizeUrl("nowhere", "c", "", "", "ch", "st", signUp = false, fresh = false))
    }

    @Test fun theCodeThatCameBack() {
        val r = SignIn.REDIRECT_URI
        assertEquals(SignIn.Back.Code("a b"), SignIn.codeOf("$r?code=a%20b&state=s#frag", "s"))
        assertEquals(SignIn.Back.Cancelled, SignIn.codeOf("$r?error=access_denied", "s"))
        assertEquals(SignIn.Back.Failed, SignIn.codeOf("$r?error=login_required&state=s", "s"))
        assertEquals(SignIn.Back.Failed, SignIn.codeOf("$r?code=&state=s", "s"))
        assertEquals(SignIn.Back.Failed, SignIn.codeOf("$r?code=x&state=t", "s"))
        assertEquals(SignIn.Back.Failed, SignIn.codeOf(r, "s"))
        assertEquals(SignIn.Back.Failed, SignIn.codeOf("$r?code=x&state=%zz", "s"))
        assertNull(SignIn.codeOf("${r}2?code=x&state=s", "s"))
        assertNull(SignIn.codeOf("https://evil.example/?code=x&state=s", "s"))
    }

    @Test fun whoSignedIn() {
        assertEquals(Account("Ada", "ada@example.com"), SignIn.accountOf(FakeCloud.idToken("Ada", "ada@example.com")))
        // Auth0 names an account its email when it knows no name: shown once.
        assertEquals(Account("", "ada@example.com"), SignIn.accountOf(FakeCloud.idToken("ada@example.com", "ada@example.com")))
        assertEquals(Account("", ""), SignIn.accountOf("not a token"))
        assertEquals(Account("", ""), SignIn.accountOf("a.!!!.c"))
        assertEquals(Account("", ""), SignIn.accountOf(""))
    }
}
