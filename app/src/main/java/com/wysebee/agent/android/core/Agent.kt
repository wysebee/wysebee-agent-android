package com.wysebee.agent.android.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.IOException

/** How long things take; tests make them short. [signIn]: how long the person has to sign in
 *  in the browser (ms). */
data class Timing(val wait: Int = 20, val backoff: List<Long> = listOf(2_000, 5_000, 15_000, 30_000), val signIn: Long = 10 * 60_000L)

/** What the window shows. */
data class Status(
    val state: State,
    val connected: Boolean = false,
    val message: String? = null,
    val busy: Boolean = false,
    /** Waiting for the person to sign in in the browser. */
    val signingIn: Boolean = false,
    /** A name refused as one of the person's agents already: the window asks what to do. */
    val taken: Taken? = null,
    /** This phone's server has no sign-in the app can do: pair with a code. */
    val codeOnly: Boolean = false,
)

/** A name typed here that is one of the person's agents already: [reconnect] when no device is
 *  on it now (it may be this phone again), [replace] when another device has it (giving it to
 *  this phone unpairs that one). */
data class Taken(val typed: String, val agentName: String, val agentLabel: String, val reconnect: Boolean, val replace: Boolean)

/** A pairing offered to the person who signed in, kept in memory (never written) with their
 *  access token until it is used or runs out. */
private data class KeptOffer(val cloud: String, val token: String, val expiresAt: Long, val accessToken: String?, val account: Account?)

/** A sentence for the person, ending what they asked for. */
private class Say(message: String) : Exception(message)

/**
 * The agent: pairs with Wysebee Cloud, keeps one long poll going, and answers each call with
 * [Ops]. The Mac app's agent.rs, for a phone: no programs, skills or folders — the person allows
 * apps instead, here, and nothing from the cloud changes that.
 */
class Agent(
    private val store: StateStore,
    private val secrets: SecretStore,
    private val link: LinkClient,
    device: () -> Device?,
    private val own: String,
    /** The server this build pairs with (BuildConfig.DEFAULT_CLOUD_URL). */
    val defaultCloud: String,
    private val deviceName: String,
    private val version: String,
    private val scope: CoroutineScope,
    private val timing: Timing = Timing(),
    private val now: () -> Long = System::currentTimeMillis,
    /** Opens the provider's sign-in page in the phone's browser; throws when it cannot. */
    private val openUrl: (String) -> Unit = {},
) {
    private val _status = MutableStateFlow(Status(store.load()))
    val status: StateFlow<Status> = _status.asStateFlow()
    private val kicks = MutableStateFlow(0)
    private val running = HashMap<String, Job>()
    /** One pairing at a time: signing in, reconnecting, a code. */
    private val pairing = Mutex()
    @Volatile private var offer: KeptOffer? = null
    /** The sign-in the browser will hand back: its `state`, and where the answer goes. */
    @Volatile private var waiting: Pair<String, CompletableDeferred<SignIn.Back>>? = null

    val ops = Ops(device, { state.let { Policy(it.paused, it.allowed.map(AllowedApp::pkg).toSet(), it.systemUi) } }, own)

    val state: State get() = _status.value.state

    /** The server this phone is paired with, is pairing with, or would pair with. */
    fun cloudUrl(): String = state.cloudUrl(defaultCloud)

    /** Starts the loop; it runs until [scope] ends. */
    fun start(): Job = scope.launch { loop() }

    // ---- what the person does in the window ----

    /** Signs in (or, [signUp], makes an account) in the phone's browser and pairs this phone as a
     *  new agent called [typed] — no code. A name that is one of the person's agents already is
     *  said in the status ([Status.taken]) and answers null: the person then uses that agent
     *  ([reconnect]) or types another. A server whose sign-in the app cannot do says so
     *  ([Status.codeOnly]): pair with a code ([startPairing]). Returns an English error, or null. */
    suspend fun signIn(typed: String, signUp: Boolean = false): String? = said {
        val name = checkedName(typed)
        pairing.withLock {
            if (state.link != null || state.pending != null) throw Say("This phone is already pairing or paired.")
            _status.update { it.copy(taken = null, message = null) }
            val cloud = cloudUrl()
            val (first, kept) = offerFor(cloud, signUp)
            var o = first
            val started = try {
                try {
                    startWith(cloud, name, o)
                } catch (e: CloudRefusal) {
                    // An offer kept from a refused name may have run out meanwhile: sign in again.
                    if (e.code != "offer_unknown" || !kept) throw e
                    offer = null
                    o = newOffer(cloud, signUp)
                    startWith(cloud, name, o)
                }
            } catch (e: CloudRefusal) {
                takenOf(name, e)?.let { taken -> _status.update { it.copy(taken = taken) }; return@said null }
                if (e.code == "offer_unknown") offer = null
                if (e.code == "invalid_kind") throw Say("This Wysebee Cloud does not pair Android agents yet.")
                throw e
            }
            val agent = started.agent ?: run { secrets.clear(); throw Say("Wysebee Cloud's answer could not be read.") }
            keepPaired(started.id, cloud, agent, o.account)
            null
        }
    }

    /** `/start` with [o]'s offer, under a new secret (forgotten again when the cloud says no). */
    private suspend fun startWith(cloud: String, name: String, o: KeptOffer): LinkClient.Started {
        val secret = keepNewSecret()
        return try {
            link.start(cloud, KIND, name, Secrets.sha256Hex(secret), deviceName, version, o.token)
        } catch (e: Exception) {
            secrets.clear()
            throw e
        }
    }

    /** The person chose to use the agent their name is already ([Status.taken]): pair this phone
     *  with it — it keeps its chats, settings and tools. A code is started here and claimed as
     *  the signed-in person (their token, kept from the sign-in; signed in again if it has gone).
     *  With [replace] (the person was told another device has it, and that continuing unpairs
     *  that one), the cloud unpairs that device first. Returns an English error, or null. */
    suspend fun reconnect(replace: Boolean = false): String? = said {
        pairing.withLock {
            // Pairing puts the name aside: a taken name means this phone is not paired.
            val taken = _status.value.taken ?: throw Say("There is no agent to use: type a name and sign in.")
            val cloud = cloudUrl()
            val (o, _) = offerFor(cloud, false)
            val secret = keepNewSecret()
            try {
                val started = link.start(cloud, KIND, taken.typed, Secrets.sha256Hex(secret), deviceName, version)
                if (started.code.isEmpty()) throw Say("Wysebee Cloud's answer could not be read.")
                // Nobody polls that code if the claim fails: the cloud lets it run out.
                val agent = link.claim(cloud, o.accessToken, started.code, taken.typed, replace)
                keepPaired(started.id, cloud, agent, o.account)
                null
            } catch (e: Exception) {
                secrets.clear()
                if (e is SignedOut) offer = null
                if (e is CloudRefusal) takenOf(taken.typed, e)?.let { again -> _status.update { it.copy(taken = again) }; return@said null }
                throw e
            }
        }
    }

    /** The person will type another name instead of using the agent theirs is already. */
    fun declineTaken() = _status.update { it.copy(taken = null, message = null) }

    /** The browser handed [uri] back to the app: the sign-in's answer, if it is the one awaited.
     *  True when it was. */
    fun signInAnswer(uri: String): Boolean {
        val (st, answer) = waiting ?: return false
        val back = SignIn.codeOf(uri, st) ?: return false
        return answer.complete(back)
    }

    /** Stops waiting for the person to sign in in the browser. */
    fun cancelSignIn() {
        waiting?.second?.complete(SignIn.Back.Cancelled)
    }

    /** Pairs with a code typed in Wysebee: for a server whose sign-in the app cannot do. Returns
     *  an English error, or null when the code is showing. */
    suspend fun startPairing(typed: String): String? = said {
        val name = checkedName(typed)
        pairing.withLock {
            if (state.link != null || state.pending != null) throw Say("This phone is already pairing or paired.")
            _status.update { it.copy(taken = null, message = null) }
            val cloud = cloudUrl()
            val secret = keepNewSecret()
            val started = try {
                link.start(cloud, KIND, name, Secrets.sha256Hex(secret), deviceName, version)
            } catch (e: Exception) {
                secrets.clear()
                if (e is CloudRefusal && e.code == "invalid_kind") throw Say("This Wysebee Cloud does not pair Android agents yet.")
                throw e
            }
            try {
                edit { it.copy(pending = Pending(started.id, started.code, now() + started.expiresIn * 1000L, name, cloud)) }
            } catch (e: Exception) {
                secrets.clear()
                throw Say(KEEP_FAILED.format(e.message ?: e.javaClass.simpleName))
            }
            null
        }
    }

    fun cancelPairing() {
        secrets.clear()
        edit { it.copy(pending = null) }
    }

    // ---- signing in ----

    /** The offer to pair with: the one kept from this sign-in, else a new one (signing in). */
    private suspend fun offerFor(cloud: String, signUp: Boolean): Pair<KeptOffer, Boolean> {
        offer?.let { if (it.cloud == cloud && it.expiresAt > now() + 5_000) return it to true }
        offer = null
        return newOffer(cloud, signUp) to false
    }

    /** A pairing offered to whoever signs in now (or, self-hosted and open, the owner), kept. */
    private suspend fun newOffer(cloud: String, signUp: Boolean): KeptOffer {
        val config = link.getJson(cloud + SignIn.WEB_CONFIG)
        val (token, account) = when (val mode = SignIn.modeOf(config)) {
            SignIn.Mode.Code -> {
                _status.update { it.copy(codeOnly = true) }
                throw Say("This server's sign-in cannot be done from the app. Pair with a code instead.")
            }
            SignIn.Mode.Open -> null to null
            is SignIn.Mode.Oidc -> browserSignIn(mode, signUp)
        }
        val o = link.offer(cloud, token)
        return KeptOffer(cloud, o.token, now() + o.expiresIn * 1000L, token, account).also { offer = it }
    }

    /** Signs in in the phone's browser (OpenID Connect, PKCE, back to the app's own scheme): the
     *  person's access token and who they are. */
    private suspend fun browserSignIn(mode: SignIn.Mode.Oidc, signUp: Boolean): Pair<String, Account> {
        val cant = "Wysebee's sign-in could not be reached. Check your connection, then try again."
        val discovery = try { link.getJson("${mode.issuer}.well-known/openid-configuration") } catch (e: IOException) { throw Say(cant) }
        val (authorize, tokenEndpoint) = SignIn.endpointsOf(discovery) ?: throw Say(cant)
        val pkce = SignIn.Pkce.new()
        val st = SignIn.randomString(16)
        val url = SignIn.authorizeUrl(authorize, mode.clientId, mode.audience, mode.connection, pkce.challenge, st, signUp, state.signedOut)
            ?: throw Say(cant)
        val answer = CompletableDeferred<SignIn.Back>()
        waiting = st to answer
        val back = try {
            try {
                openUrl(url)
            } catch (e: Exception) {
                throw Say("Your browser could not be opened: ${e.message ?: e.javaClass.simpleName}")
            }
            _status.update { it.copy(signingIn = true) }
            withTimeoutOrNull(timing.signIn) { answer.await() } ?: throw Say("Signing in took too long. Try again.")
        } finally {
            waiting = null
            _status.update { it.copy(signingIn = false) }
        }
        val code = when (back) {
            is SignIn.Back.Code -> back.code
            SignIn.Back.Cancelled -> throw Say("Signing in was cancelled.")
            SignIn.Back.Failed -> throw Say("Signing in did not work. Try again.")
        }
        val tokens = link.token(tokenEndpoint, mode.clientId, code, pkce.verifier, SignIn.REDIRECT_URI)
        return tokens.accessToken to SignIn.accountOf(tokens.idToken)
    }

    /** A pairing the cloud made, paired at once: the link into the state file. */
    private fun keepPaired(id: String, cloud: String, agent: Pair<String, String>, account: Account?) {
        try {
            edit { it.copy(link = Link(id, cloud, agent.first, agent.second), pending = null, paused = false, account = account, signedOut = false) }
        } catch (e: Exception) {
            secrets.clear()
            throw Say(KEEP_FAILED.format(e.message ?: e.javaClass.simpleName))
        }
        // Used: an offer pairs once.
        offer = null
        _status.update { it.copy(taken = null, message = null, codeOnly = false) }
    }

    /** A new secret, kept before the cloud hears of it: a phone that cannot keep it pairs nothing. */
    private fun keepNewSecret(): String {
        val secret = Secrets.newSecret()
        try {
            secrets.set(secret)
        } catch (e: Exception) {
            throw Say(KEEP_FAILED.format(e.message ?: e.javaClass.simpleName))
        }
        return secret
    }

    /** A name refused as one of the person's agents already, from the cloud's `name_taken`. */
    private fun takenOf(typed: String, e: CloudRefusal): Taken? {
        if (e.code != "name_taken") return null
        val a = e.body.optJSONObject("agent") ?: return null
        val handle = a.optString("name").ifEmpty { return null }
        return Taken(typed, handle, a.optString("label").ifEmpty { handle }, e.body.optBoolean("reconnect", false), e.body.optBoolean("replace", false))
    }

    private fun checkedName(typed: String): String {
        val name = typed.trim()
        if (name.isEmpty() || name.length > 60 || name.any { it == '\n' || it == '\r' }) throw Say("Type a name for the agent: one line, at most 60 characters.")
        return name
    }

    /** Runs a pairing step: its sentence for the person (said in the status too), or null. */
    private suspend fun said(block: suspend () -> String?): String? {
        _status.update { it.copy(busy = true) }
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Say) {
            note(e.message)
        } catch (e: SignedOut) {
            note(e.message)
        } catch (e: CloudRefusal) {
            note(e.message)
        } catch (e: IOException) {
            note("Wysebee Cloud (${CloudAddress.host(cloudUrl())}) could not be reached: ${e.message ?: "no connection"}.")
        } finally {
            _status.update { it.copy(busy = false) }
        }
    }

    /** Signs out here and tells the cloud (best effort): the agent stays in Wysebee, without a
     *  phone. The next sign-in asks for the person again. */
    suspend fun unpair() {
        val l = state.link
        val secret = secrets.get()
        stopCalls(null)
        forget(null)
        edit { it.copy(signedOut = true) }
        if (l != null && secret != null) runCatching { link.unpair(l.cloudUrl, l.id, secret) }
    }

    fun setPaused(paused: Boolean) {
        if (paused) stopCalls(Ops.PAUSED)
        edit { it.copy(paused = paused) }
    }

    /** Allows each of [apps] the person ticked, in order; never this app, none twice. */
    fun allow(apps: List<App>) = edit { s ->
        val more = apps.filter { a -> a.pkg != own && s.allowed.none { it.pkg == a.pkg } }.distinctBy { it.pkg }
        if (more.isEmpty()) s else s.copy(allowed = s.allowed + more.map { AllowedApp(it.pkg, it.label) })
    }

    fun allow(app: App) = allow(listOf(app))

    /** The notification shade and quick settings, besides the apps. */
    fun setSystemUi(on: Boolean) = edit { it.copy(systemUi = on) }

    fun disallow(pkg: String) = edit { s -> s.copy(allowed = s.allowed.filter { it.pkg != pkg }) }


    fun dismissMessage() = _status.update { it.copy(message = null) }

    // ---- the loop ----

    private suspend fun loop() {
        var failures = 0
        while (true) {
            val gen = kicks.value
            val s = state
            val ok = try {
                when {
                    s.link != null -> pollPaired(s.link, gen)
                    s.pending != null -> pollPending(s.pending, gen)
                    else -> { _status.update { it.copy(connected = false) }; kicks.first { it != gen }; true }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                false
            }
            if (ok) failures = 0 else {
                _status.update { it.copy(connected = false) }
                val pause = timing.backoff[minOf(failures, timing.backoff.size - 1)]
                failures++
                untilKicked(gen) { delay(pause) }
            }
        }
    }

    private suspend fun pollPending(p: Pending, gen: Int): Boolean {
        val secret = secrets.get() ?: run { edit { it.copy(pending = null) }; return true }
        val answer = untilKicked(gen) { link.poll(p.cloudUrl, p.id, secret, statusBody(), timing.wait) } ?: return true
        if (state.pending?.id != p.id) return true
        when (answer) {
            is LinkClient.Poll.Pending -> {}
            is LinkClient.Poll.Paired -> {
                edit { it.copy(pending = null, link = Link(p.id, p.cloudUrl, answer.agentName, answer.agentLabel), paused = false) }
                _status.update { it.copy(connected = true, message = null) }
                handle(answer)
            }
            is LinkClient.Poll.Refused -> { secrets.clear(); edit { it.copy(pending = null) }; note(answer.message) }
            LinkClient.Poll.Expired -> { secrets.clear(); edit { it.copy(pending = null) }; note("The code ran out before it was typed in Wysebee. Pair again.") }
            LinkClient.Poll.Unpaired -> { secrets.clear(); edit { it.copy(pending = null) }; note("Wysebee no longer knows this pairing. Pair again.") }
        }
        return true
    }

    private suspend fun pollPaired(l: Link, gen: Int): Boolean {
        val secret = secrets.get() ?: run { forget("The pairing's secret is gone from this phone. Pair again."); return true }
        val answer = untilKicked(gen) { link.poll(l.cloudUrl, l.id, secret, statusBody(), timing.wait) } ?: return true
        if (state.link?.id != l.id) return true
        when (answer) {
            is LinkClient.Poll.Paired -> {
                _status.update { it.copy(connected = true) }
                if (answer.agentLabel.isNotEmpty() && (answer.agentLabel != l.agentLabel || answer.agentName != l.agentName)) {
                    edit { it.copy(link = it.link?.copy(agentName = answer.agentName, agentLabel = answer.agentLabel)) }
                }
                handle(answer)
            }
            LinkClient.Poll.Unpaired -> { stopCalls(null); forget("Unpaired in Wysebee.") }
            else -> _status.update { it.copy(connected = true) }
        }
        return true
    }

    private fun handle(answer: LinkClient.Poll.Paired) {
        val l = state.link ?: return
        synchronized(running) { answer.cancelled.forEach { running.remove(it)?.cancel() } }
        for (call in answer.calls) {
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val outcome = ops.run(call.op, call.args)
                val gone = synchronized(running) { running.remove(call.id) == null }
                if (gone) return@launch
                answer(l, call.id, outcome)
            }
            synchronized(running) { running[call.id] = job }
            job.start()
        }
    }

    private suspend fun answer(l: Link, callId: String, outcome: Outcome) {
        val secret = secrets.get() ?: return
        // Twice at most: a lost answer leaves the model waiting until its timeout.
        repeat(2) { attempt ->
            try {
                link.result(l.cloudUrl, l.id, secret, callId, outcome)
                return
            } catch (e: IOException) {
                if (attempt == 0) delay(timing.backoff.first())
            }
        }
    }

    /** Stops what runs; answers each call with [why], or nothing when null. */
    private fun stopCalls(why: String?) {
        val l = state.link
        val stopped = synchronized(running) { running.toMap().also { running.clear() } }
        stopped.forEach { (id, job) ->
            job.cancel()
            if (why != null && l != null) scope.launch { answer(l, id, Outcome.Failed(why)) }
        }
    }

    private fun forget(message: String?) {
        secrets.clear()
        edit { it.copy(link = null, pending = null, paused = false, allowed = emptyList(), systemUi = false, account = null) }
        _status.update { it.copy(connected = false, message = message) }
    }

    private fun statusBody(): JSONObject =
        JSONObject().put("paused", state.paused).put("extension_version", version).put("browser", deviceName.take(32))

    private fun note(message: String?): String? {
        _status.update { it.copy(message = message) }
        return message
    }

    private fun edit(change: (State) -> State) {
        synchronized(this) {
            val before = state
            val after = change(before)
            if (after == before) return
            store.save(after)
            _status.update { it.copy(state = after) }
            // Only a new or ended link cuts the poll short. A poll cut short may lose calls the
            // cloud handed out in its answer (each is handed out once), so a pause or an allowed
            // app never does: both are read at each call, and the next poll reports the pause.
            if (before.link?.id != after.link?.id || before.pending?.id != after.pending?.id) kicks.update { it + 1 }
        }
    }

    /** Runs [block], or gives up on it (null) as soon as the state changes. */
    private suspend fun <T> untilKicked(gen: Int, block: suspend () -> T): T? = coroutineScope {
        val work = async { block() }
        val kicked = async { kicks.first { it != gen } }
        select {
            work.onAwait { kicked.cancel(); it }
            kicked.onAwait { work.cancel(); null }
        }
    }

    companion object {
        /** This app's agent type (the link protocol). */
        const val KIND = "wysebee-android"
        /** Something this phone could not keep in its own storage while pairing. */
        const val KEEP_FAILED = "This phone could not keep the pairing in Wysebee Agent's storage: %s. Try again; if it fails again, clear the app's storage in Settings › Apps."
    }
}
