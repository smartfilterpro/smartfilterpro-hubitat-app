/**
 * "Sign in with SmartFilterPro" (OAuth + PKCE) tests for
 * SmartFilterProHubitatApp.groovy, run through tests/HubitatHarness.groovy.
 *
 *   tests/run_tests.sh
 */
import java.security.MessageDigest

import static HubitatHarness.t

String appPath = args ? args[0] : "SmartFilterProHubitatApp.groovy"

int passed = 0
List failures = []

def test = { String name, Closure body ->
    try {
        body.call()
        passed++
        println "  PASS  ${name}"
    } catch (Throwable e) {
        failures << name
        println "  FAIL  ${name}: ${e.class.simpleName} ${e.message?.readLines()?.take(6)?.join(' | ')}"
        if (System.getenv("HARNESS_TRACE")) e.printStackTrace()
    }
}

def check = { boolean cond, String msg -> if (!cond) throw new AssertionError(msg) }
def harness = { new HubitatHarness(appPath) }

/** The query parameters of a URL, decoded. */
def query = { String url ->
    Map out = [:]
    url.substring(url.indexOf('?') + 1).split('&').each { String kv ->
        int i = kv.indexOf('=')
        out[URLDecoder.decode(kv.substring(0, i), 'UTF-8')] = URLDecoder.decode(kv.substring(i + 1), 'UTF-8')
    }
    out
}

/** What SmartFilterPro's hub_token does with PKCE: base64url(sha256(verifier)). */
def s256 = { String v ->
    MessageDigest.getInstance("SHA-256").digest(v.getBytes("UTF-8")).encodeBase64().toString()
        .replace('+', '-').replace('/', '_').replaceAll('=+$', '')
}

/** Start a sign-in on a fresh (unlinked) hub; returns the hub_connect URL. */
def startSignIn = { HubitatHarness h ->
    String url = null
    h.exec { url = h.app._oauthAuthorizeUrl() }
    url
}

/** hub_token as Bubble runs it: checks the code and the PKCE verifier. */
def bubbleHubToken = { String expectedChallenge, Map tokens ->
    return { Map req ->
        if (req.code != "code-1" || s256(req.code_verifier as String) != expectedChallenge) return [error: "invalid_grant"]
        tokens
    }
}

Map twoThermostats = [access_token: "access-oauth", refresh_token: "refresh-oauth", expires_in: 3600,
                      user_id: "user-apple", hvac_id: ["hv-1", "hv-2"], hvac_name: ["Upstairs", "Downstairs"],
                      core_token: "core-oauth", core_token_expires_at: 1795000000]

println "\n(a) PKCE"
test("the S256 challenge matches the RFC 7636 example") {
    def h = harness()
    String c = null
    h.exec { c = h.app._pkceChallenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk") }
    check(c == "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "got ${c}")
}

println "\n(b) the hub_connect link"
test("asks SmartFilterPro to send the code back through Hubitat's cloud to this app") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    String url = startSignIn(h)
    Map q = query(url)
    check(url.startsWith("https://smartfilterpro.com/hub_connect?"), url)
    check(q.client == "hubitat", "client ${q.client}")
    check(q.redirect_uri == "https://cloud.hubitat.com/oauth/stateredirect", "redirect_uri ${q.redirect_uri}")
    check(q.state == "hub-1/apps/7/oauth/callback?access_token=app-token-1", "state ${q.state}")
    check(q.code_challenge_method == "S256", "method ${q.code_challenge_method}")
    String verifier = h.stateStore.sfpOauthPending.verifier
    check(verifier.length() >= 43 && verifier.length() <= 128 && verifier ==~ /[A-Za-z0-9\-._~]+/, "verifier shape")
    check(q.code_challenge == s256(verifier), "challenge is S256 of the stored verifier")
    check(!url.contains(verifier), "the verifier never leaves the hub in the link")
}

test("the link stays the same while the page re-renders, and changes with the environment or after 15 minutes") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    String first = startSignIn(h)
    h.clock += 5 * 60000L
    check(startSignIn(h) == first, "same link on re-render")
    h.settings.useTestEnvironment = true
    String testUrl = startSignIn(h)
    check(testUrl.startsWith("https://smartfilterpro.com/version-test/hub_connect?"), testUrl)
    check(query(testUrl).code_challenge != query(first).code_challenge, "new verifier for the test environment")
    h.clock += 16 * 60000L
    check(query(startSignIn(h)).code_challenge != query(testUrl).code_challenge, "new verifier after it expired")
}

println "\n(c) the callback"
test("swaps the code at hub_token with the verifier and stores this hub's tokens") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    h.settings.loginPassword = "old-password"
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = bubbleHubToken(q.code_challenge, twoThermostats)
    h.clock += 60000L
    h.web("oauthCallback", [code: "code-1", state: q.state])

    check(h.hubTokenRequests.size() == 1, "one hub_token call")
    Map req = h.hubTokenRequests[0]
    check(req.uri == "https://smartfilterpro.com/api/1.1/wf/hub_token", req.uri)
    check(req.body.redirect_uri == "https://cloud.hubitat.com/oauth/stateredirect" && req.body.client == "hubitat", "${req.body}")
    def s = h.stateStore
    check(s.sfpAccessToken == "access-oauth" && s.sfpRefreshToken == "refresh-oauth" && s.sfpUserId == "user-apple", "tokens stored")
    check(s.sfpCoreToken == "core-oauth" && s.sfpCoreTokenExp == 1795000000L, "core token and its expiry (core_token_expires_at)")
    check(s.sfpHvacChoices == ["hv-1": "Upstairs", "hv-2": "Downstairs"], "thermostat choices ${s.sfpHvacChoices}")
    check(s.sfpHvacId == null, "two thermostats: the user picks one")
    check(s.sfpOauthPending == null, "pending sign-in cleared")
    check(!h.settings.containsKey("loginPassword"), "any saved password is removed")
    check(h.rendered.last().data.contains("Signed in") && h.rendered.last().data.contains("choose which thermostat"), "${h.rendered.last().data}")
    check(!h.log.lines.any { it.toString().contains("access-oauth") || it.toString().contains("code-1") }, "tokens and the code are never logged")
}

test("one thermostat is selected automatically; a re-link to another account drops the old choice") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    h.stateStore.sfpHvacId = "old-thermostat"
    h.stateStore.sfpHvacName = "Old"
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = bubbleHubToken(q.code_challenge, twoThermostats + [hvac_id: "hv-9", hvac_name: "Hall"])
    h.web("oauthCallback", [code: "code-1", state: q.state])
    check(h.stateStore.sfpHvacId == "hv-9" && h.stateStore.sfpHvacName == "Hall", "auto-selected ${h.stateStore.sfpHvacId}")
}

test("an expired sign-in is cleared by signing in again") {
    def h = harness()
    h.install(t("2026-11-24 09:00:00"))
    h.stateStore.sfpAuthBrokenSince = t("2026-11-24 08:00:00")
    h.clock = t("2026-11-24 10:00:00")
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = bubbleHubToken(q.code_challenge, twoThermostats + [hvac_id: ["e2e-hubitat"], hvac_name: ["Hall"]])
    h.web("oauthCallback", [code: "code-1", state: q.state])
    check(h.stateStore.sfpAuthBrokenSince == null, "no longer marked expired")
    check(h.stateStore.sfpHvacId == "e2e-hubitat", "same thermostat kept")
}

test("a code SmartFilterPro refuses stores nothing and the next tap starts over") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = { Map req -> [error: "invalid_grant"] }
    h.web("oauthCallback", [code: "code-1", state: q.state])
    check(h.stateStore.sfpAccessToken == null, "no tokens stored")
    check(h.stateStore.lastLoginError?.contains("invalid_grant"), "error shown on the page: ${h.stateStore.lastLoginError}")
    check(h.stateStore.sfpOauthPending == null, "spent verifier cleared")
    check(query(startSignIn(h)).code_challenge != q.code_challenge, "a new verifier for the next try")
}

test("a callback with no sign-in in progress (or an expired one) never calls SmartFilterPro") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    h.hubTokenAnswer = { Map req -> twoThermostats }
    h.web("oauthCallback", [code: "code-1"])
    Map q = query(startSignIn(h))
    h.clock += 16 * 60000L
    h.web("oauthCallback", [code: "code-1", state: q.state])
    check(h.hubTokenRequests.isEmpty(), "hub_token not called")
    check(h.stateStore.sfpAccessToken == null, "nothing stored")
    check(h.rendered.last().data.contains("expired"), "${h.rendered.last().data}")
}

test("cancelling on smartfilterpro.com is reported, not treated as an error to retry") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = { Map req -> twoThermostats }
    h.web("oauthCallback", [error: "access_denied", state: q.state])
    check(h.hubTokenRequests.isEmpty(), "hub_token not called")
    check(h.rendered.last().data.contains("cancelled"), "${h.rendered.last().data}")
}

test("the finish page links back to the app on the hub and never says to tap the close button to get back") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    h.app.binding.getVariable("location").hub = [localIP: "192.168.4.2"]
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = bubbleHubToken(q.code_challenge, twoThermostats)
    h.web("oauthCallback", [code: "code-1", state: q.state])
    String page = h.rendered.last().data
    check(page.contains('href="http://192.168.4.2/installedapp/configure/7"') && page.contains("Back to SmartFilterPro settings"), page)
    check(page.contains("back arrow") && !page.contains("or <b>Done</b>"), page)

    def h2 = harness()
    h2.clock = t("2026-11-24 10:00:00")
    Map q2 = query(startSignIn(h2))
    h2.web("oauthCallback", [error: "access_denied", state: q2.state])
    String page2 = h2.rendered.last().data
    check(!page2.contains("installedapp") && page2.contains("back arrow"), "no hub address known: no button, back arrow only")
}

test("the email + password sign-in is gone, and a saved email or password is removed") {
    def h = harness()
    check(!h.app.metaClass.respondsTo(h.app, "cloudLogin"), "no cloudLogin handler (the /login endpoint is gone)")
    check(!new File(appPath).text.contains("hubitat_password"), "the app never calls the password workflow")
    h.install(t("2026-11-24 09:00:00"))
    h.settings.loginEmail = "someone@example.com"
    h.settings.loginPassword = "left-from-a-failed-sign-in"
    h.exec { h.app.updated() }
    check(!h.settings.containsKey("loginEmail") && !h.settings.containsKey("loginPassword"), "settings removed on Done: ${h.settings.keySet()}")
    check(h.stateStore.sfpAccessToken == "access-token-test", "an existing link is kept")
}

println "\n(d) choosing the SmartFilterPro thermostat"
def hrefs = { List page -> page.findAll { it.href }.collect { it.href } }
def text = { List page -> page.findAll { it.paragraph }.collect { it.paragraph }.join(" | ") }
def linked = { HubitatHarness h, Map choices, String chosen ->
    h.install(t("2026-11-25 09:00:00"))
    h.stateStore.sfpHvacChoices = choices
    h.stateStore.sfpHvacId = chosen
    h.stateStore.sfpHvacName = chosen ? choices[chosen] : null
}

test("with several thermostats, Switch Thermostat stays available after one is chosen") {
    def h = harness()
    linked(h, ["hv-1": "Upstairs", "hv-2": "Downstairs"], "hv-1")
    List main = h.showPage("mainPage")
    check(hrefs(main).contains("Switch Thermostat"), "main page offers Switch Thermostat: ${hrefs(main)}")
    check(text(main).contains("SmartFilterPro thermostat: Upstairs"), text(main))
    check(hrefs(h.showPage("linkPage")).contains("Switch Thermostat"), "re-link page offers it too")
}

test("picking a thermostat saves it straight away (no Save step), and it can be changed again") {
    def h = harness()
    linked(h, ["hv-1": "Upstairs", "hv-2": "Downstairs"], null)
    check(hrefs(h.showPage("mainPage")).contains("Choose Thermostat"), "Choose Thermostat when none is chosen")
    List sel = h.showPage("selectHvacPage")
    Map picker = sel.find { it.input == "chosenHvac" }
    check(picker?.options == ["hv-1": "Upstairs", "hv-2": "Downstairs"] && picker.submitOnChange, "picker lists the account's thermostats: ${picker}")
    check(!sel.any { it.href }, "no separate Save Selection link")
    h.settings.chosenHvac = "hv-2"
    h.showPage("selectHvacPage")
    check(h.stateStore.sfpHvacId == "hv-2" && h.stateStore.sfpHvacName == "Downstairs", "saved on pick: ${h.stateStore.sfpHvacId}")
    h.settings.chosenHvac = "hv-1"
    h.showPage("selectHvacPage")
    check(h.stateStore.sfpHvacId == "hv-1" && h.stateStore.sfpHvacName == "Upstairs", "switched back")
    h.settings.chosenHvac = "someone-elses"
    h.showPage("selectHvacPage")
    check(h.stateStore.sfpHvacId == "hv-1", "an id that isn't on the account is ignored")
}

test("an account with no thermostats is told what to do") {
    def h = harness()
    linked(h, [:], null)
    List main = h.showPage("mainPage")
    check(text(main).contains("no thermostats yet"), text(main))
    check(hrefs(main).contains("Sign in with SmartFilterPro"), "offers to sign in again after adding one")
}

test("the Hubitat device setting is labelled as the device on this hub") {
    def h = harness()
    linked(h, ["hv-1": "Upstairs"], "hv-1")
    Map dev = h.showPage("mainPage").find { it.input == "thermostat" }
    check(dev?.title == "Thermostat device on this hub", "${dev?.title}")
}

println "\n(e) status-only thermostats (connected to SmartFilterPro some other way)"
Map withStatusOnly = twoThermostats + [hvac_id: ["hv-1"], hvac_name: ["Hub Upstairs"],
                                       status_hvac_id: ["eco-1", "hv-1"], status_hvac_name: ["Ecobee Downstairs", "dupe"]]

test("sign-in keeps the hub's own thermostats and the account's others, marked status only") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = bubbleHubToken(q.code_challenge, withStatusOnly)
    h.web("oauthCallback", [code: "code-1", state: q.state])
    def s = h.stateStore
    check(s.sfpHvacChoices == ["hv-1": "Hub Upstairs"], "own: ${s.sfpHvacChoices}")
    check(s.sfpStatusChoices == ["eco-1": "Ecobee Downstairs"], "status only, without the hub's own: ${s.sfpStatusChoices}")
    check(s.sfpHvacId == "hv-1", "the single Hubitat thermostat is picked, never a status-only one: ${s.sfpHvacId}")
    List sel = h.showPage("selectHvacPage")
    Map picker = sel.find { it.input == "chosenHvac" }
    check(picker.options == ["hv-1": "Hub Upstairs", "eco-1": "Ecobee Downstairs (status only)"], "${picker.options}")
}

test("an account with only status-only thermostats asks which, and says why nothing is sent") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = bubbleHubToken(q.code_challenge, twoThermostats + [hvac_id: [], hvac_name: [],
                                                                         status_hvac_id: ["eco-1"], status_hvac_name: ["Ecobee Downstairs"]])
    h.web("oauthCallback", [code: "code-1", state: q.state])
    check(h.stateStore.sfpHvacId == null, "not picked without asking")
    check(h.rendered.last().data.contains("choose which thermostat"), "${h.rendered.last().data}")
    h.settings.chosenHvac = "eco-1"
    List sel = h.showPage("selectHvacPage")
    check(h.stateStore.sfpHvacId == "eco-1" && h.stateStore.sfpHvacName == "Ecobee Downstairs", "saved")
    check(text(sel).contains("status only"), text(sel))
}

test("a status-only thermostat never gets runtime from this hub") {
    def h = harness()
    linked(h, ["hv-1": "Hub Upstairs"], "eco-1")
    h.stateStore.sfpStatusChoices = ["eco-1": "Ecobee Downstairs"]
    h.stateStore.sfpHvacName = "Ecobee Downstairs"
    h.clock += 60000L
    h.deviceEvent("thermostatOperatingState", "heating")
    h.advanceTo((long) (h.clock + 30L * 60000L))
    h.deviceEvent("thermostatOperatingState", "idle")
    h.advanceTo((long) (h.clock + 10L * 60000L))
    check(h.attempts.isEmpty() && h.core.isEmpty(), "nothing posted to Core: ${h.attempts.size()} attempts")
    check(text(h.showPage("mainPage")).contains("Status only"), "main page explains it")

    // Switching to the hub's own thermostat starts sending again.
    h.stateStore.sfpHvacId = "hv-1"
    h.stateStore.sfpHvacName = "Hub Upstairs"
    h.deviceEvent("thermostatOperatingState", "heating")
    h.advanceTo((long) (h.clock + 5L * 60000L))
    check(!h.core.isEmpty() && h.core.every { it.device_id == "hv-1" }, "runtime goes to the Hubitat thermostat: ${h.core*.device_id}")
}

test("an older hub_token without status lists still works as before") {
    def h = harness()
    h.clock = t("2026-11-24 10:00:00")
    Map q = query(startSignIn(h))
    h.hubTokenAnswer = bubbleHubToken(q.code_challenge, twoThermostats)
    h.web("oauthCallback", [code: "code-1", state: q.state])
    check(h.stateStore.sfpStatusChoices == [:] && h.stateStore.sfpHvacChoices.size() == 2, "${h.stateStore.sfpStatusChoices}")
}

println "\n${passed} passed, ${failures.size()} failed"
if (failures) {
    failures.each { println "  - ${it}" }
    System.exit(1)
}
