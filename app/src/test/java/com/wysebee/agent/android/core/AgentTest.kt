package com.wysebee.agent.android.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/** A Wysebee Cloud on 127.0.0.1 that speaks the link's routes, with its Auth0 (`/auth/`), as
 *  wysebee-agent-osx's tests/common. */
class FakeCloud : Dispatcher() {
    val server = MockWebServer().also { it.dispatcher = this; it.start() }
    val url: String get() = server.url("").toString().trimEnd('/')
    @Volatile var claimed = false
    @Volatile var startStatus = 200
    @Volatile var pollStatus = 200
    @Volatile var secretHash: String? = null
    val calls = ConcurrentLinkedQueue<JSONObject>()
    val cancelled = ConcurrentLinkedQueue<String>()
    val results = CopyOnWriteArrayList<JSONObject>()
    val statuses = CopyOnWriteArrayList<JSONObject>()
    val starts = CopyOnWriteArrayList<JSONObject>()
    @Volatile var unpaired = false

    /** What the web config says: "oidc" (the Android app's application), "code" (none), "open"
     *  (self-hosted, no sign-in). */
    @Volatile var signIn = "oidc"
    /** The issuer the web config names; null: this cloud's own `/auth/`. */
    @Volatile var issuer: String? = null
    /** The endpoints discovery names; null: this cloud's own. */
    @Volatile var tokenEndpoint: String? = null
    @Volatile var tokenStatus = 200
    @Volatile var tokenAnswer: JSONObject? = null
    @Volatile var offersStatus = 200
    @Volatile var claimStatus = 200
    /** The authorize request's PKCE challenge, checked against the token request's verifier. */
    @Volatile var challenge: String? = null
    /** Offers made and not yet used; the test may forget them (the cloud's ran out). */
    val offers: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    val offerTokens = CopyOnWriteArrayList<String?>()
    val claims = CopyOnWriteArrayList<Pair<String?, JSONObject>>()
    /** An offer's `/start` answers a code, not an agent (no cloud does). */
    @Volatile var offerAnswersCode = false
    /** Names the person's agents have: "free" (no device: reconnect), "held" (another device: replace), "other". */
    val taken = java.util.concurrent.ConcurrentHashMap<String, String>()

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.path ?: ""
        val raw = request.body.readUtf8()
        val auth = request.getHeader("Authorization")?.removePrefix("Bearer ")
        val p = LinkClient.PREFIX
        if (path == SignIn.WEB_CONFIG) {
            val a = when (signIn) {
                "oidc" -> JSONObject().put("mode", "oidc").put("issuer", issuer ?: "$url/auth").put("client_id", "site").put("desktop_client_id", "desktop")
                    .put("android_client_id", "android-app").put("audience", "https://app.wysebee.example/api").put("connection", JSONObject.NULL)
                "open" -> JSONObject().put("mode", "none")
                else -> JSONObject().put("mode", "oidc").put("issuer", "$url/auth").put("client_id", "site").put("android_client_id", JSONObject.NULL)
            }
            return json(200, JSONObject().put("edition", if (signIn == "open") "selfhost" else "cloud").put("auth", a))
        }
        if (path == "/auth/.well-known/openid-configuration") {
            return json(200, JSONObject().put("authorization_endpoint", "$url/auth/authorize").put("token_endpoint", tokenEndpoint ?: "$url/auth/oauth/token"))
        }
        if (path == "/auth/oauth/token") {
            val form = raw.split('&').associate { java.net.URLDecoder.decode(it.substringBefore('='), "UTF-8") to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            if (tokenStatus != 200) return json(tokenStatus, JSONObject().put("error", "invalid_grant"))
            val ok = form["grant_type"] == "authorization_code" && form["client_id"] == "android-app" && form["code"] == CODE &&
                form["redirect_uri"] == SignIn.REDIRECT_URI && SignIn.Pkce.of(form["code_verifier"].orEmpty()).challenge == challenge
            if (!ok) return json(403, JSONObject().put("error", "invalid_grant"))
            return json(200, tokenAnswer ?: JSONObject().put("access_token", ACCESS).put("id_token", idToken("Ada", "ada@example.com")))
        }
        val body = if (raw.isBlank()) JSONObject() else JSONObject(raw)
        if (path == "$p/offers") {
            offerTokens += auth
            if (offersStatus != 200) return json(offersStatus, JSONObject().put("detail", "Sign in."))
            if (signIn != "open" && auth != ACCESS) return json(401, JSONObject().put("detail", "Sign in."))
            val o = "offer-${offerTokens.size}"
            offers += o
            return json(200, JSONObject().put("token", o).put("expires_in", 600))
        }
        if (path == "$p/claim") {
            claims += auth to body
            if (claimStatus != 200) return json(claimStatus, JSONObject().put("detail", "Sign in."))
            if (auth != ACCESS || body.optString("code") != "ABCDEFGH" || !body.optBoolean("reconnect")) return json(400, JSONObject().put("detail", "Bad claim."))
            val name = body.getString("name")
            if (taken[name] == "held" && !body.optBoolean("replace")) return nameTaken(name)
            claimed = true
            return json(200, JSONObject().put("agent", JSONObject().put("name", "ada-android").put("label", name)))
        }
        if (path == "$p/start") {
            starts += body
            if (startStatus != 200) return json(startStatus, JSONObject().put("detail", "No such kind.").put("code", "invalid_kind"))
            if (body.has("offer")) {
                if (!offers.remove(body.getString("offer"))) return json(404, JSONObject().put("detail", "That sign-in has run out.").put("code", "offer_unknown"))
                val name = body.getString("name")
                if (taken.containsKey(name)) {
                    offers += body.getString("offer")
                    return nameTaken(name)
                }
                secretHash = body.getString("secret_hash")
                claimed = true
                if (offerAnswersCode) return json(200, JSONObject().put("id", "link1").put("code", "ABCDEFGH").put("expires_in", 600))
                return json(200, JSONObject().put("id", "link1").put("code", JSONObject.NULL).put("expires_in", 0)
                    .put("agent", JSONObject().put("name", "phone").put("label", "Phone")))
            }
            secretHash = body.getString("secret_hash")
            return json(200, JSONObject().put("id", "link1").put("code", "ABCDEFGH").put("expires_in", 600))
        }
        if (auth == null || Secrets.sha256Hex(auth) != secretHash) return json(401, JSONObject().put("code", "unpaired"))
        return when {
            path.startsWith("$p/link1/poll") -> {
                statuses += body.getJSONObject("status")
                if (pollStatus != 200) return json(pollStatus, JSONObject().put("code", "x"))
                if (!claimed) return json(200, JSONObject().put("state", "pending").put("expires_in", 500))
                val out = JSONArray()
                while (true) out.put(calls.poll() ?: break)
                val gone = JSONArray()
                while (true) gone.put(cancelled.poll() ?: break)
                if (out.length() == 0 && gone.length() == 0) Thread.sleep(20)
                json(200, JSONObject().put("state", "paired").put("agent", JSONObject().put("name", "phone").put("label", "Phone"))
                    .put("calls", out).put("cancelled", gone))
            }
            path.startsWith("$p/link1/calls/") && path.endsWith("/result") -> {
                results += body.put("call", path.split("/")[6])
                MockResponse().setResponseCode(204)
            }
            path == "$p/link1" && request.method == "DELETE" -> { unpaired = true; MockResponse().setResponseCode(204) }
            else -> json(404, JSONObject().put("code", "nope"))
        }
    }

    private fun nameTaken(name: String): MockResponse {
        val o = JSONObject().put("detail", "You already have an agent with that name.").put("code", "name_taken")
            .put("agent", JSONObject().put("name", "ada-android").put("label", name))
        when (taken[name]) {
            "free" -> o.put("reconnect", true)
            "held" -> o.put("reconnect", true).put("replace", true)
            else -> o.put("reconnect", false)
        }
        return json(409, o)
    }

    private fun json(code: Int, o: JSONObject) = MockResponse().setResponseCode(code).setBody(o.toString())

    companion object {
        /** The code the fake provider hands back, and the access token it gives for it. */
        const val CODE = "the-code"
        const val ACCESS = "access-token"

        /** An ID token (unsigned: only read here) with these claims. */
        fun idToken(name: String, email: String): String {
            val enc = java.util.Base64.getUrlEncoder().withoutPadding()
            val claims = JSONObject().put("name", name).put("email", email).toString()
            return "${enc.encodeToString("{}".toByteArray())}.${enc.encodeToString(claims.toByteArray())}.sig"
        }
    }
}

/** The phone's browser: the person signs in at once (or does what [answer] says), and the
 *  provider hands the code back to the agent. */
class FakeBrowser(val cloud: FakeCloud) {
    lateinit var agent: Agent
    val opened = CopyOnWriteArrayList<String>()
    /** "code", "cancel", "error", "state" (another sign-in's), "hold" (nothing yet), "broken" (no browser). */
    @Volatile var answer = "code"

    fun open(url: String) {
        if (answer == "broken") throw IllegalStateException("no browser")
        opened += url
        val q = url.toHttpUrl()
        cloud.challenge = q.queryParameter("code_challenge")
        val state = q.queryParameter("state")
        val back = SignIn.REDIRECT_URI + when (answer) {
            "code" -> "?code=${FakeCloud.CODE}&state=$state"
            "cancel" -> "?error=access_denied&state=$state"
            "error" -> "?error=server_error&state=$state"
            "state" -> "?code=${FakeCloud.CODE}&state=another"
            else -> return
        }
        agent.signInAnswer(back)
    }

    fun param(i: Int, key: String): String? = opened[i].toHttpUrl().queryParameter(key)
}

class AgentTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var cloud: FakeCloud
    private lateinit var scope: CoroutineScope
    private val secrets = MemorySecrets()
    private val device = FakeDevice()
    private lateinit var agent: Agent
    private lateinit var browser: FakeBrowser
    /** Added to the time: moves this phone's clock forward. */
    @Volatile private var skew = 0L

    @Before fun setUp() {
        cloud = FakeCloud()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        browser = FakeBrowser(cloud)
        agent = make(browser = browser)
        agent.start()
    }

    private fun make(
        store: StateStore = StateStore(File(tmp.root, "state.json")), keep: SecretStore = secrets, at: String = cloud.url,
        browser: FakeBrowser = FakeBrowser(cloud), signInFor: Long = 5_000,
    ) = Agent(
        store, keep, LinkClient(LinkClient.client(OkHttpClient())),
        { device }, "own.pkg", at, "Pixel", "0.1.0", scope, Timing(wait = 0, backoff = listOf(20), signIn = signInFor),
        now = { System.currentTimeMillis() + skew }, openUrl = browser::open,
    ).also { browser.agent = it }

    @After fun tearDown() {
        scope.cancel()
        cloud.server.shutdown()
    }

    private fun until(what: String, test: () -> Boolean) = runBlocking {
        try {
            withTimeout(5_000) { while (!test()) delay(10) }
        } catch (e: Exception) {
            throw AssertionError("Timed out waiting for $what (status ${agent.status.value})")
        }
    }

    private fun pair() = runBlocking {
        assertNull(agent.startPairing("  Phone  "))
        assertEquals("ABCDEFGH", agent.state.pending?.code)
        cloud.claimed = true
        until("paired") { agent.state.link != null }
    }

    @Test fun pairsAsAnAndroidAgent() {
        pair()
        val start = cloud.starts.single()
        assertEquals("wysebee-android", start.getString("kind"))
        assertEquals("Phone", start.getString("name"))
        assertEquals("Pixel", start.getString("browser"))
        assertEquals(Link("link1", cloud.url, "phone", "Phone"), agent.state.link)
        assertEquals(cloud.url, agent.cloudUrl())
        until("connected") { agent.status.value.connected }
        assertEquals("Pixel", cloud.statuses.last().getString("browser"))
        assertEquals(false, cloud.statuses.last().getBoolean("paused"))
        // Kept across a restart.
        assertEquals(agent.state, StateStore(File(tmp.root, "state.json")).load())
    }

    @Test fun aSecretThatCannotBeKeptIsSaidSoAndNoCodeIsMade() = runBlocking {
        val broken = object : SecretStore {
            override fun get(): String? = null
            override fun set(secret: String) = throw java.io.FileNotFoundException("secret.bin.tmp: open failed: ENOENT")
            override fun clear() {}
        }
        val said = make(keep = broken).startPairing("Phone")!!
        assertTrue(said, said.startsWith("This phone could not keep the pairing") && said.contains("ENOENT"))
        assertTrue(cloud.starts.isEmpty())
    }

    @Test fun aStateFileThatCannotBeWrittenIsSaidSo() = runBlocking {
        // Its folder is a file: nothing can be written under it.
        val blocked = File(tmp.root, "blocked").apply { writeText("") }
        val other = make(store = StateStore(File(blocked, "state.json")))
        val said = other.startPairing("Phone")!!
        assertTrue(said, said.startsWith("This phone could not keep the pairing"))
        assertNull(other.state.pending)
        assertNull(secrets.get())
    }

    @Test fun anUnreachableCloudIsSaidSoAndForgetsTheSecret() = runBlocking {
        val said = make(at = "http://127.0.0.1:1").startPairing("Phone")!!
        assertTrue(said, said.startsWith("Wysebee Cloud (127.0.0.1) could not be reached"))
        assertNull(secrets.get())
    }

    private fun signIn(name: String = "  Phone  ", signUp: Boolean = false): String? = runBlocking { agent.signIn(name, signUp) }

    @Test fun signsInAndIsPairedAtOnce() {
        assertNull(signIn())
        // The browser was sent to the provider as the Android app's own application, with PKCE.
        assertEquals("${cloud.url}/auth/authorize", browser.opened.single().substringBefore('?'))
        assertEquals("android-app", browser.param(0, "client_id"))
        assertEquals(SignIn.REDIRECT_URI, browser.param(0, "redirect_uri"))
        assertEquals("code", browser.param(0, "response_type"))
        assertEquals("openid profile email", browser.param(0, "scope"))
        assertEquals("https://app.wysebee.example/api", browser.param(0, "audience"))
        assertEquals("S256", browser.param(0, "code_challenge_method"))
        assertNull(browser.param(0, "connection"))
        assertNull(browser.param(0, "screen_hint"))
        assertNull(browser.param(0, "prompt"))
        // Offered as the person, then started with the offer: no code anywhere.
        assertEquals(listOf<String?>(FakeCloud.ACCESS), cloud.offerTokens)
        val start = cloud.starts.single()
        assertEquals("offer-1", start.getString("offer"))
        assertEquals("wysebee-android", start.getString("kind"))
        assertEquals("Phone", start.getString("name"))
        assertFalse(start.has("reconnect"))
        assertEquals(Link("link1", cloud.url, "phone", "Phone"), agent.state.link)
        assertNull(agent.state.pending)
        assertEquals(Account("Ada", "ada@example.com"), agent.state.account)
        assertEquals(Secrets.sha256Hex(secrets.get()!!), cloud.secretHash)
        until("connected") { agent.status.value.connected }
        val s = agent.status.value
        assertFalse(s.busy || s.signingIn || s.codeOnly)
        assertNull(s.taken)
        // Who signed in is kept across a restart; their token never is.
        assertEquals(agent.state, StateStore(File(tmp.root, "state.json")).load())
        assertFalse(File(tmp.root, "state.json").readText().contains(FakeCloud.ACCESS))
        assertEquals("This phone is already pairing or paired.", signIn("Other"))
    }

    @Test fun signUpOpensTheSignUpFormAndAfterSigningOutTheNextSignInAsksAgain() = runBlocking {
        assertNull(agent.signIn("Phone", signUp = true))
        assertEquals("signup", browser.param(0, "screen_hint"))
        agent.unpair()
        assertTrue(cloud.unpaired)
        assertNull(agent.state.link)
        assertNull(agent.state.account)
        assertTrue(agent.state.signedOut)
        assertTrue(StateStore(File(tmp.root, "state.json")).load().signedOut)
        assertNull(agent.signIn("Phone"))
        assertEquals("login", browser.param(1, "prompt"))
        assertFalse(agent.state.signedOut)
    }

    @Test fun aNameWithNoDeviceOnItIsUsedAgain() = runBlocking {
        cloud.taken["Ada Android"] = "free"
        assertNull(agent.signIn("Ada Android"))
        assertEquals(Taken("Ada Android", "ada-android", "Ada Android", reconnect = true, replace = false), agent.status.value.taken)
        assertNull(agent.state.link)
        assertNull(secrets.get())
        assertNull(agent.reconnect())
        // A code started here and claimed as the person: no second sign-in.
        assertEquals(1, browser.opened.size)
        val (token, claim) = cloud.claims.single()
        assertEquals(FakeCloud.ACCESS, token)
        assertEquals("ABCDEFGH", claim.getString("code"))
        assertEquals("Ada Android", claim.getString("name"))
        assertTrue(claim.getBoolean("reconnect"))
        assertFalse(claim.has("replace"))
        assertFalse(cloud.starts.last().has("offer"))
        assertEquals(Link("link1", cloud.url, "ada-android", "Ada Android"), agent.state.link)
        assertEquals(Account("Ada", "ada@example.com"), agent.state.account)
        assertNull(agent.status.value.taken)
        until("connected") { agent.status.value.connected }
    }

    @Test fun aNameOnAnotherDeviceIsMovedHereOnlyWhenThePersonSaysSo() = runBlocking {
        cloud.taken["Ada Android"] = "held"
        assertNull(agent.signIn("Ada Android"))
        assertEquals(Taken("Ada Android", "ada-android", "Ada Android", reconnect = true, replace = true), agent.status.value.taken)
        // Without replace, the cloud says the name is taken again: still asked.
        assertNull(agent.reconnect())
        assertNull(agent.state.link)
        assertTrue(agent.status.value.taken!!.replace)
        assertNull(agent.reconnect(replace = true))
        assertTrue(cloud.claims.last().second.getBoolean("replace"))
        assertEquals("ada-android", agent.state.link?.agentName)
    }

    @Test fun aTakenNameCanBePutAsideForAnother() = runBlocking {
        cloud.taken["Ada Android"] = "other"
        assertNull(agent.signIn("Ada Android"))
        assertEquals(Taken("Ada Android", "ada-android", "Ada Android", reconnect = false, replace = false), agent.status.value.taken)
        agent.declineTaken()
        assertNull(agent.status.value.taken)
        assertEquals("There is no agent to use: type a name and sign in.", agent.reconnect())
        // The offer kept from the sign-in pairs the next name, without signing in again.
        assertNull(agent.signIn("Phone"))
        assertEquals(1, browser.opened.size)
        assertEquals(listOf("offer-1", "offer-1"), cloud.starts.map { it.getString("offer") })
        assertEquals("phone", agent.state.link?.agentName)
        assertEquals("There is no agent to use: type a name and sign in.", agent.reconnect())
    }

    @Test fun aKeptOfferThatRanOutSignsInAgain() = runBlocking {
        cloud.taken["Ada Android"] = "other"
        assertNull(agent.signIn("Ada Android"))
        // Out by this phone's clock: a new sign-in before starting.
        skew = 11 * 60_000L
        assertNull(agent.signIn("Phone"))
        assertEquals(2, browser.opened.size)
        assertEquals("offer-2", cloud.starts.last().getString("offer"))
        assertNotNull(agent.state.link)
    }

    @Test fun aKeptOfferTheCloudForgotSignsInAgain() = runBlocking {
        cloud.taken["Ada Android"] = "other"
        assertNull(agent.signIn("Ada Android"))
        cloud.offers.clear()
        assertNull(agent.signIn("Phone"))
        assertEquals(2, browser.opened.size)
        assertEquals(listOf("offer-1", "offer-1", "offer-2"), cloud.starts.map { it.getString("offer") })
        assertNotNull(agent.state.link)
    }

    @Test fun aNewOfferTheCloudDoesNotKnowIsSaid() = runBlocking {
        cloud.taken["Ada Android"] = "other"
        assertNull(agent.signIn("Ada Android"))
        // Kept, refused, then a new one refused too: said, and nothing kept.
        cloud.offers.clear()
        cloud.offersStatus = 200
        val forget = Thread { while (!Thread.currentThread().isInterrupted) { cloud.offers.clear(); Thread.sleep(1) } }
        forget.start()
        try {
            assertEquals("That sign-in has run out.", agent.signIn("Phone"))
        } finally {
            forget.interrupt()
        }
        assertNull(agent.state.link)
        assertNull(secrets.get())
        // The next try signs in again.
        assertNull(agent.signIn("Phone"))
        assertEquals(3, browser.opened.size)
    }

    @Test fun signingInThatDoesNotFinishIsSaid() = runBlocking {
        browser.answer = "cancel"
        assertEquals("Signing in was cancelled.", agent.signIn("Phone"))
        browser.answer = "error"
        assertEquals("Signing in did not work. Try again.", agent.signIn("Phone"))
        browser.answer = "state"
        assertEquals("Signing in did not work. Try again.", agent.signIn("Phone"))
        browser.answer = "broken"
        assertEquals("Your browser could not be opened: no browser", agent.signIn("Phone"))
        assertTrue(cloud.starts.isEmpty())
        assertNull(secrets.get())
        assertFalse(agent.status.value.signingIn)
        assertFalse(agent.status.value.busy)
    }

    @Test fun thePersonMayStopWaitingForTheBrowser() = runBlocking {
        browser.answer = "hold"
        val said = async(Dispatchers.IO) { agent.signIn("Phone") }
        until("signing in") { agent.status.value.signingIn }
        // Another app's link, and another URI, are not the answer.
        assertFalse(agent.signInAnswer("https://example.com/callback?code=x"))
        assertFalse(agent.signInAnswer(SignIn.REDIRECT_URI + "x?code=x"))
        agent.cancelSignIn()
        assertEquals("Signing in was cancelled.", said.await())
        assertFalse(agent.status.value.signingIn)
        // Nothing waits now.
        assertFalse(agent.signInAnswer(SignIn.REDIRECT_URI + "?code=x&state=y"))
        agent.cancelSignIn()
    }

    @Test fun signingInMayTakeTooLong() = runBlocking {
        val slow = FakeBrowser(cloud).also { it.answer = "hold" }
        assertEquals("Signing in took too long. Try again.", make(browser = slow, signInFor = 50).signIn("Phone"))
    }

    @Test fun aProviderThatCannotBeUsedIsSaid() = runBlocking {
        val cant = "Wysebee's sign-in could not be reached. Check your connection, then try again."
        cloud.issuer = "http://127.0.0.1:1/auth/"
        assertEquals(cant, agent.signIn("Phone"))
        cloud.issuer = null
        cloud.tokenEndpoint = "http://wysebee.example/token"
        assertEquals(cant, agent.signIn("Phone"))
        cloud.tokenEndpoint = null
        cloud.tokenStatus = 500
        assertEquals("Signing in did not work. Try again.", agent.signIn("Phone"))
        cloud.tokenStatus = 200
        cloud.tokenAnswer = JSONObject().put("token_type", "Bearer")
        assertEquals("Signing in did not work. Try again.", agent.signIn("Phone"))
        // No ID token: nobody to show, paired all the same.
        cloud.tokenAnswer = JSONObject().put("access_token", FakeCloud.ACCESS)
        assertNull(agent.signIn("Phone"))
        assertEquals(Account("", ""), agent.state.account)
    }

    @Test fun aRefusedSignInIsSaidAndSignedInAgainNextTime() = runBlocking {
        cloud.offersStatus = 401
        assertEquals("Your sign-in has run out. Sign in again.", agent.signIn("Phone"))
        cloud.offersStatus = 500
        assertEquals("Sign in.", agent.signIn("Phone"))
        cloud.offersStatus = 200
        cloud.taken["Ada Android"] = "free"
        assertNull(agent.signIn("Ada Android"))
        cloud.claimStatus = 403
        assertEquals("Your sign-in has run out. Sign in again.", agent.reconnect())
        assertNull(agent.state.link)
        assertNull(secrets.get())
        // Its offer was forgotten: using the agent signs in again.
        cloud.claimStatus = 200
        val before = browser.opened.size
        assertNull(agent.reconnect())
        assertEquals(before + 1, browser.opened.size)
        assertNotNull(agent.state.link)
    }

    @Test fun aServerWithoutTheAppsSignInPairsWithACode() = runBlocking {
        cloud.signIn = "code"
        assertEquals("This server's sign-in cannot be done from the app. Pair with a code instead.", agent.signIn("Phone"))
        assertTrue(agent.status.value.codeOnly)
        assertTrue(browser.opened.isEmpty())
        assertNull(agent.startPairing("Phone"))
        assertEquals("ABCDEFGH", agent.state.pending?.code)
    }

    @Test fun anOpenSelfHostedServerOffersWithoutSigningIn() = runBlocking {
        cloud.signIn = "open"
        assertNull(agent.signIn("Phone"))
        assertTrue(browser.opened.isEmpty())
        assertEquals(listOf<String?>(null), cloud.offerTokens)
        assertNotNull(agent.state.link)
        assertNull(agent.state.account)
    }

    @Test fun signingInRefusalsFromTheCloud() = runBlocking {
        assertEquals("Type a name for the agent: one line, at most 60 characters.", agent.signIn(" "))
        cloud.startStatus = 422
        assertEquals("This Wysebee Cloud does not pair Android agents yet.", agent.signIn("Phone"))
        cloud.startStatus = 200
        cloud.offerAnswersCode = true
        assertEquals("Wysebee Cloud's answer could not be read.", agent.signIn("Phone"))
        assertNull(secrets.get())
        assertNull(agent.state.link)
    }

    @Test fun aReconnectWhoseCloudAnswersNoCodeIsSaid() = runBlocking {
        cloud.taken["Ada Android"] = "free"
        assertNull(agent.signIn("Ada Android"))
        val other = make(at = "http://127.0.0.1:1")
        assertEquals("There is no agent to use: type a name and sign in.", other.reconnect())
        cloud.startStatus = 422
        assertEquals("No such kind.", agent.reconnect())
        assertNull(secrets.get())
    }

    @Test fun signedInStateIsKeptAndReadBack() {
        val file = File(tmp.root, "who.json")
        val s = State(link = Link("l", "https://c", "phone", "Phone"), account = Account("Ada", "ada@example.com"), signedOut = true)
        StateStore(file).save(s)
        assertEquals(s, StateStore(file).load())
        // A server an older version kept is ignored: this build's own is used.
        file.writeText("""{"server": "https://elsewhere.example"}""")
        assertEquals(State(), StateStore(file).load())
        assertEquals("https://app.wysebee.example", State().cloudUrl("https://app.wysebee.example"))
    }

    @Test fun badNamesAndRefusedKinds() = runBlocking {
        assertNotNull(agent.startPairing(" "))
        assertNotNull(agent.startPairing("a\nb"))
        assertNotNull(agent.startPairing("x".repeat(61)))
        cloud.startStatus = 422
        assertEquals("This Wysebee Cloud does not pair Android agents yet.", agent.startPairing("Phone"))
        assertNull(agent.state.pending)
        assertNull(secrets.get())
    }

    @Test fun answersCallsWithOps() {
        pair()
        agent.allow(App("com.example", "Example"))
        device.tree = FakeNode().add(FakeNode(text = "Hi", bounds = Bounds(0, 0, 10, 10)))
        cloud.calls += JSONObject().put("id", "c1").put("op", "android_snapshot").put("args", JSONObject())
        cloud.calls += JSONObject().put("id", "c2").put("op", "rm_rf").put("args", JSONObject())
        until("two results") { cloud.results.size == 2 }
        val byId = cloud.results.associateBy { it.getString("call") }
        assertTrue(byId["c1"]!!.getJSONObject("result").getString("snapshot").contains("[1] TextView \"Hi\""))
        assertEquals(false, byId["c2"]!!.getBoolean("ok"))
    }

    @Test fun changingAllowedAppsLosesNoCall() {
        pair()
        // The cloud answers polls slowly with a call in hand; allowing apps meanwhile must not drop it.
        repeat(5) { i ->
            cloud.calls += JSONObject().put("id", "c$i").put("op", "ping").put("args", JSONObject())
            agent.allow(App("com.app$i", "App $i"))
            agent.setPaused(i % 2 == 0)
        }
        until("five results") { cloud.results.size == 5 }
    }

    @Test fun refusesAppsNotAllowed() {
        pair()
        cloud.calls += JSONObject().put("id", "c1").put("op", "android_snapshot").put("args", JSONObject())
        until("a result") { cloud.results.isNotEmpty() }
        assertTrue(cloud.results.single().getString("error").contains("may not operate"))
    }

    @Test fun pauseIsReportedAndRefuses() {
        pair()
        agent.allow(App("com.example", "Example"))
        agent.setPaused(true)
        until("paused reported") { cloud.statuses.lastOrNull()?.optBoolean("paused") == true }
        cloud.calls += JSONObject().put("id", "c1").put("op", "android_key").put("args", JSONObject().put("key", "home"))
        until("a result") { cloud.results.isNotEmpty() }
        assertEquals(Ops.PAUSED, cloud.results.single().getString("error"))
        agent.setPaused(false)
        until("resumed") { cloud.statuses.last().optBoolean("paused") == false }
    }

    @Test fun allowedAppsAreKeptAndOwnNever() {
        pair()
        agent.allow(App("com.example", "Example"))
        agent.allow(App("com.example", "Example"))
        agent.allow(App("own.pkg", "Me"))
        assertEquals(listOf(AllowedApp("com.example", "Example")), agent.state.allowed)
        // Several ticked at once: added in order, none twice, never this app.
        agent.allow(listOf(App("com.b", "B"), App("com.example", "Example"), App("own.pkg", "Me"), App("com.a", "A"), App("com.b", "B")))
        assertEquals(listOf("com.example", "com.b", "com.a"), agent.state.allowed.map { it.pkg })
        agent.allow(emptyList())
        agent.setSystemUi(true)
        assertTrue(agent.state.systemUi)
        agent.disallow("com.example")
        assertEquals(listOf("com.b", "com.a"), agent.state.allowed.map { it.pkg })
    }

    @Test fun unpairedInWysebeeForgetsEverything() {
        pair()
        agent.allow(App("com.example", "Example"))
        agent.setSystemUi(true)
        cloud.secretHash = "other"
        until("forgotten") { agent.state.link == null }
        assertTrue(agent.state.allowed.isEmpty())
        assertTrue(!agent.state.systemUi)
        assertNull(secrets.get())
        assertEquals("Unpaired in Wysebee.", agent.status.value.message)
    }

    @Test fun unpairHereTellsTheCloud() = runBlocking {
        pair()
        agent.unpair()
        assertNull(agent.state.link)
        assertTrue(cloud.unpaired)
    }

    @Test fun expiredCodeAndCancel() = runBlocking {
        assertNull(agent.startPairing("Phone"))
        agent.cancelPairing()
        assertNull(agent.state.pending)
        assertNull(agent.startPairing("Phone"))
        cloud.pollStatus = 410
        until("expired") { agent.state.pending == null }
        assertTrue(agent.status.value.message!!.contains("ran out"))
    }

    @Test fun outagesBackOffAndRecover() {
        pair()
        cloud.pollStatus = 500
        until("offline") { !agent.status.value.connected }
        cloud.pollStatus = 200
        until("back") { agent.status.value.connected }
    }
}
