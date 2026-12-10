# CLAUDE.md

Guidance for working in this repository: **Wysebee Agent for Android**, an Android app that pairs
with Wysebee Cloud and lets one agent operate the phone — read the screen, screenshot, tap, type,
swipe, scroll, keys, open apps — through an accessibility service, only in the apps the person
allowed in its window. It runs no model. README.md says how to build, run and test it. It is the
sibling of `wysebee-agent-osx` (read its CLAUDE.md: the same rules apply where they fit).

## What binds

- **This repository is public.** Never write internal design documents, private paths, other
  repositories' internals, dev, staging or tunnel addresses, release keys or release steps into it.
- **The link protocol is the contract** with Wysebee Cloud and Wysebee Assistant. A change to it
  is a change in all of them: ask the maintainers first.
- **Never widen what the agent can do without the maintainers' say**: the person allows apps
  here, one by one (never "every app"), never the cloud; never this
  app itself; never a password field; never a picture of a banking, payment, investing or
  password app (`core/Sensitive.kt`); System UI only with its own switch (`State.systemUi`);
  nothing while the phone is locked (`Device.locked`); refused while paused; no op the
  protocol does not list.
  Each is a decision, not a detail.
- **The secret is only in the Keystore-sealed file** (`device/KeystoreSecrets.kt`), never in
  the state file or a log, and goes only to the cloud the link was made with (no redirects).
- **Tests inject everything**: the phone (`Device`, `UiNode`: `FakeDevice`, `FakeNode`), the
  secret store (`MemorySecrets`), the cloud (`FakeCloud`, MockWebServer on 127.0.0.1), the
  state file (a temporary folder). No test reaches the internet or a real phone.
- **The person signs in to pair** (`core/SignIn.kt`, `Agent.signIn`; the Mac app's sign-in):
  the phone's browser, as Wysebee Agent for Android's own Auth0 Native application — its client
  id read from the cloud's web config (`auth.android_client_id`), **never written here, and no
  client secret** (PKCE) — back to the app's own scheme (`SignIn.REDIRECT_URI`, the
  manifest's filter, `MainActivity.signInAnswer`), then `POST /offers` as the person and
  `/start` with the offer: paired at once, as a new agent. **The access token is kept in memory
  only** (`KeptOffer`), until the pairing is made or the offer runs out; the state file holds
  who signed in (`State.account`), never a token. A name already the person's is asked about
  (`Status.taken`): "Use …" (no device on it) or "Move it to this phone" (`replace`: the other
  device is unpaired) — a code started here and claimed as the person (`/claim` with
  `reconnect`). Unpair is **Sign out**; the next sign-in asks for the person again
  (`State.signedOut`, `prompt=login`). A cloud whose sign-in the app cannot do pairs with a
  code (`Status.codeOnly`, `Agent.startPairing`).
- **The server is the build's** (`DEFAULT_CLOUD_URL`, `https://app.wysebee.com`): the window
  has no way to change it, and a server an older version saved in the state file is ignored.
  A link and a pending pairing keep their own.
- **Do not bump the version unless asked.** It lives in `app/build.gradle.kts` only; releases
  are made outside this repository.

## Layout

```
app/src/main/java/com/wysebee/agent/android/
  core/          plain Kotlin, no Android class: everything testable on the JVM
    Secrets.kt   SecretStore, MemorySecrets, the secret and its SHA-256
    State.kt     State (the file: link, pending, paused, allowed apps, who signed in),
                 StateStore (atomic writes)
    LinkClient.kt the protocol's HTTP calls: start (with a sign-in's offer, or not), poll,
                 result, unpair; signing in's: getJson, token, offer, claim
    SignIn.kt    signing in: modeOf (the web config), endpointsOf, Pkce, authorizeUrl, codeOf
                 (the callback), accountOf (the ID token)
    CloudAddress.kt a server's host, for saying it
    Device.kt    Device and UiNode: the phone as the ops see it
    Snapshot.kt  the screen as text with refs
    Sensitive.kt the apps never screenshotted: banking, payment, investing, password
    Ops.kt       every op: the gates (paused, service, allowed app, own app, password), then the act
    Agent.kt     pairing (sign in, a taken name's reconnect, or a code), the poll loop, calls
                 beside it, pause, allow, sign out (unpair)
  device/        the Android side
    AgentAccessibilityService.kt  Device over AccessibilityService (gestures, global actions,
                 takeScreenshot, windows); AndroidNode.kt  UiNode over AccessibilityNodeInfo;
    KeystoreSecrets.kt
  AgentApp.kt    holds the Agent and runs its loop while the process lives; opens the browser
  ui/MainActivity.kt  the window (Compose): service state, signing in, pause, apps (a picker
                 with a checkbox each), the cloud it uses; takes the sign-in's callback
scripts/         build.sh [dev|release], install.sh [dev] (installs a build already made)
app/src/test/    FakeDevice / FakeNode (Fakes.kt), FakeCloud with its fake Auth0 and FakeBrowser
                 (AgentTest.kt), SignIn, Ops, Snapshot, State tests
```

## How the pieces behave (and why)

- **No foreground service.** The loop runs in the process; the system keeps a bound
  accessibility service alive, which keeps the process alive. Service off and window closed, the
  process may die and the cloud shows the phone offline — honest, since it could do nothing.
- **A poll is cut short only when the link changes** (`Agent.edit`): a poll's answer may carry
  calls the cloud hands out once, so pausing or allowing an app never cancels it. Both are read
  at each call (`Ops` takes `Policy` per call); the next poll reports the pause.
- **One op at a time** (`Ops.hands`). Refs are the latest snapshot's (`Ops.refs`); a ref is
  refreshed before use and refused if gone or in an app not allowed.
- **Gates are in `Ops.gate`**: the active window's package must be allowed and not this app.
  `android_key` and `android_launch` (which checks its own target) are the only acting ops that
  skip it, so the agent can always leave an app it may not use.
- **Typing** sets the text with `ACTION_SET_TEXT`; a stand-in field (Contacts' search bar) that
  refuses it but moves focus on tap gets the text typed into the newly focused field.
- **Settling**: after an op, wait until 300 ms pass with no accessibility event (at most 2 s,
  4 s after a launch), so the next snapshot reads the new screen.
- **401 forgets everything** (link, secret, allowed apps, pause, who signed in): a new pairing
  is a new agent.
- **Both builds catch the same callback** (`com.wysebee.android://…`): with the dev and the
  release app on one phone, Android may ask which one opens it; pick the one signing in.

## Known limits

- English only. Android 11+.
- Apps that draw their own UI (games, Flutter without semantics, WebViews with little
  accessibility) give thin snapshots: use `android_screenshot` and coordinates.
- `FLAG_SECURE` screens (banking apps, some sign-ins) cannot be screenshotted.
- Not reachable while the screen is locked; the agent cannot unlock the phone.

## Testing

```bash
./gradlew testDebugUnitTest
```

Every test passes, every time. Cover new core code with a real test against the fakes; keep the
Android layer (`device/`, `ui/`) thin enough to need none.
