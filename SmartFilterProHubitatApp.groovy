/**
 * SmartFilterPro Thermostat Bridge (Hubitat) (2025-10-18; "(8-State)" dropped from the name in 1.0.15)
 *   - Posts runtime and telemetry directly to Core with Bubble-issued JWT
 *   - 8-State classification: Cooling_Fan, Cooling, Heating_Fan, Heating, AuxHeat_Fan, AuxHeat, Fan_only, Fan_off
 *   - Automatically refreshes core_token if Core returns 401
 *
 * Key Changes:
 *   - Updated state classification to 8-state system
 *   - Maps boolean flags for heating/cooling/fan states
 *   - Uses eventType for equipment_status field
 *   - Tracks auxiliary heat separately
 *
 * © 2025 Eric Hanfman — Apache 2.0
 */

import groovy.transform.Field

/* ============================== CONSTANTS ============================== */

// An environment is a PAIR: the Bubble app the hub logs into and the Core
// Ingest service it posts to. They must match — Bubble mints the core_token
// with that environment's secret, so a token from the test Bubble is
// rejected by production Core. The "Use Test Environment" option switches
// BOTH (it used to switch Bubble only, leaving Core on production, so test
// telemetry was posted with a test token and rejected). Defaults to live so
// a production install never talks to the dev environment.
@Field static final String BUBBLE_BASE_LIVE = "https://smartfilterpro.com/api/1.1/wf"
@Field static final String BUBBLE_BASE_TEST = "https://smartfilterpro.com/version-test/api/1.1/wf"
@Field static final String CORE_INGEST_URL_LIVE = "https://core.smartfilterpro.com/ingest/v1/events:batch"
@Field static final String CORE_INGEST_URL_TEST = "https://core-ingest-dev.up.railway.app/ingest/v1/events:batch"

// APP_VERSION must equal "version" in packageManifest.json (and
// DRIVER_VERSION in both drivers). scripts/check_manifest.py enforces it in
// CI; the release workflow tags main as v<version> once they agree.
@Field static final String  APP_VERSION = "1.0.16"
@Field static final String  VERSION_CHECK_URL = "https://raw.githubusercontent.com/smartfilterpro/smartfilterpro-hubitat-app/main/packageManifest.json"

// "Sign in with SmartFilterPro" (OAuth authorization code + PKCE). The hub
// opens SmartFilterPro's hub_connect page, where the user signs in however
// they signed up (Apple, Google or email); SmartFilterPro sends the browser
// back with a one-time code, and the hub swaps it at the hub_token workflow
// for this hub's tokens. It is the only way to link a hub: the old email +
// password sign-in was removed in 1.0.12 (Apple and Google accounts have no
// password, and the hub should never hold one).
//
// The redirect goes through Hubitat's cloud: a fixed redirect_uri, with the
// route back to this app in `state` (Hubitat's documented OAuth pattern).
// SmartFilterPro returns `state` untouched, so its allowlist only needs the
// one fixed address. PKCE binds the code to this hub: it is useless without
// the verifier, which never leaves the hub until the swap.
@Field static final String HUB_CONNECT_URL_LIVE = "https://smartfilterpro.com/hub_connect"
@Field static final String HUB_CONNECT_URL_TEST = "https://smartfilterpro.com/version-test/hub_connect"
@Field static final String OAUTH_CLIENT_ID = "hubitat"
@Field static final String OAUTH_REDIRECT_URI = "https://cloud.hubitat.com/oauth/stateredirect"
// A sign-in started from the app page must finish within this long.
@Field static final Long OAUTH_PENDING_TTL_MS = 15L * 60L * 1000L

@Field static final Integer DEFAULT_HTTP_TIMEOUT = 30
@Field static final Integer TOKEN_SKEW_SECONDS = 60
// While Bubble rejects the hub's sign-in, retry at most this often instead
// of on every queued event (each attempt is two Bubble calls).
@Field static final Long AUTH_RETRY_INTERVAL_MS = 15L * 60L * 1000L

// Dedup window for Mode_Change events. Multiple overlapping thermostat
// attribute subscriptions (thermostatOperatingState, thermostatFanMode, etc.)
// can all fire within a few milliseconds for a single physical transition.
// We drop any Mode_Change whose equipment_status matches the most recently
// posted Mode_Change within this window.
@Field static final Long MODE_CHANGE_DEDUP_WINDOW_MS = 3000L

// Throttle window for Telemetry_Update events. A single environmental
// tick (e.g. temperature + humidity arriving together) fires multiple
// attribute events, each of which would otherwise post a Telemetry_Update
// and burn a sequence number. At most one Telemetry_Update is posted per
// device per window; Mode_Change and CONNECTIVITY_CHANGE are never
// throttled.
@Field static final Long TELEMETRY_MIN_INTERVAL_MS = 60000L

// Runtime checkpoints. Core rejects any single runtime_seconds over 24h, so
// a run reported only as one total when it ends (a fan left "on" for days)
// was lost entirely, and nothing showed while it ran. Instead, while a run
// continues, runtimeCheckpoint() (every 15 minutes) confirms with the hub
// that the thermostat is still reachable and running the same way and posts
// the runtime since the previous report (runtime_type CHECKPOINT). Every
// END, mode switch and forced close carries only the runtime not yet
// reported. Pieces are contiguous whole seconds, so Core joins them into one
// session and splits it at local midnight. Contract: core-ingest
// docs/EVENT_SCHEMA.md, "Runtime: END totals and checkpoints".
@Field static final Long CHECKPOINT_INTERVAL_MS = 900000L      // 15 min
// Runtime is only counted while something confirms the session: an event
// from the thermostat, or a scheduled check that finds it reachable. With no
// confirmation for this long (hub off, device not reporting) the session is
// closed AT its last confirmation, and the next confirmation that shows the
// equipment running starts a new session. The gap is never counted.
@Field static final Long UNCONFIRMED_LIMIT_MS = 3600000L       // 1 h
// Longest single piece posted. Normal checkpoints are ~15 min; this only
// splits catch-up after a reboot, or a session started by an older version.
@Field static final Long MAX_PIECE_SECONDS = 3600L
// A scheduled check that finds less than this unreported only confirms.
@Field static final Long MIN_CHECKPOINT_SECONDS = 60L

/* ============================== METADATA ============================== */

definition(
    name: "SmartFilterPro Thermostat Bridge",
    namespace: "smartfilterpro",
    author: "Eric Hanfman",
    description: "Tracks your thermostat's heating, cooling and fan runtime for SmartFilterPro filter tracking.",
    category: "Convenience",
    importUrl: "https://raw.githubusercontent.com/smartfilterpro/smartfilterpro-hubitat-app/main/SmartFilterProHubitatApp.groovy",
    iconUrl: "https://51568b615cebbb736b16194a197c101f.cdn.bubble.io/f1752759064237x462020606147641540/sfp%20image.svg",
    iconX2Url: "https://51568b615cebbb736b16194a197c101f.cdn.bubble.io/f1752759064237x462020606147641540/sfp%20image.svg"
)

/* ============================== PREFERENCES ============================== */

preferences {
    page name: "mainPage"
    page name: "linkPage"
    page name: "selectHvacPage"
    page name: "statusPage"
}

/* ============================== MAIN PAGE ============================== */

def mainPage() {
    dynamicPage(name: "mainPage", title: "SmartFilterPro", install: true, uninstall: true) {
        if (state.updateAvailable && state.latestVersion) {
            section("Update Available") {
                paragraph "<b>Version ${state.latestVersion} is available!</b> You are running ${APP_VERSION}."
                paragraph "Update via Hubitat Package Manager or download from GitHub."
            }
        }

        section("Hubitat Thermostat Device") {
            input "thermostat", "capability.thermostat",
                  title: "Thermostat device on this hub",
                  description: "The thermostat this app reads heating, cooling and fan activity from",
                  required: false, submitOnChange: true
        }

        section("Account Link") {
            if (state.sfpAccessToken && state.sfpUserId && state.sfpAuthBrokenSince) {
                // Tokens are stored but SmartFilterPro no longer accepts
                // them: "Linked" here would hide that nothing is arriving.
                String hvName = state.sfpHvacName ?: "(not selected)"
                String since = new Date(state.sfpAuthBrokenSince as Long).format("MMM d, h:mm a", location?.timeZone ?: TimeZone.getDefault())
                paragraph "<b>⚠️ Sign-in expired</b> — SmartFilterPro has rejected this hub's sign-in since ${since}, so runtime for ${hvName} is not being recorded. Sign in again below; queued events are sent as soon as it works."
                _signInHref("Sign In Again")
                if (state.lastLoginError) paragraph "Last attempt: ${state.lastLoginError}"
            } else if (state.sfpAccessToken && state.sfpUserId) {
                Map choices = _allHvacChoices()
                if (choices.isEmpty() && !state.sfpHvacId) {
                    paragraph "Linked ✅ but your SmartFilterPro account has no thermostats yet. Add your thermostat in the SmartFilterPro app, then tap Sign in with SmartFilterPro again."
                    _signInHref("Sign in with SmartFilterPro")
                } else {
                    paragraph "Linked ✅ SmartFilterPro thermostat: ${state.sfpHvacName ?: '(not selected)'}"
                    if (_statusOnly()) {
                        paragraph "Status only: this hub shows ${state.sfpHvacName}'s filter status and can reset it. Its runtime comes from its own connection to SmartFilterPro, so nothing is sent from this hub."
                    }
                    if (choices.size() > 1) {
                        href "selectHvacPage", title: (state.sfpHvacId ? "Switch Thermostat" : "Choose Thermostat"),
                             description: "Your account has ${choices.size()} thermostats. Pick the one this hub controls, or one to show the status of."
                    }
                }
                href "linkPage", title: "Re-link",
                     description: "Sign in again (also refreshes your thermostat list)"
            } else {
                paragraph "Sign in with the account you use in the SmartFilterPro app. Apple, Google and email sign-ins all work."
                _signInHref("Sign in with SmartFilterPro")
                if (state.lastLoginError) paragraph "Last attempt: ${state.lastLoginError}"
            }
        }

        section("Options") {
            input "useTestEnvironment", "bool",
                 title: "Use Test Environment (version-test)",
                 description: "Routes all SmartFilterPro cloud calls (the Bubble app AND the Core runtime service) to the development environment. Leave OFF for normal use.",
                 defaultValue: false, submitOnChange: true
            input "enableDebugLogging", "bool", title: "Enable Debug Logging", defaultValue: true
            input "httpTimeout", "number", title: "HTTP Timeout (seconds)",
                 defaultValue: DEFAULT_HTTP_TIMEOUT, range: "5..120"
            input "createStatusDevice", "bool", title: "Create Status Device",
                 description: "Creates a device showing filter health and runtime",
                 defaultValue: false, submitOnChange: true
            input "createResetDevice", "bool", title: "Create Reset Button",
                 description: "Creates a button device to reset filter tracking",
                 defaultValue: false, submitOnChange: true
        }

        section("Update Notifications") {
            input "updateNotifyDevices", "capability.notification",
                 title: "Notify these devices when an app update is available or the hub's sign-in expires",
                 description: "e.g. Hubitat mobile app, Pushover, SMS",
                 multiple: true, required: false
        }

        section("Devices") {
            def statusDev = getStatusDevice()
            def resetDev = getResetDevice()
            if (statusDev) {
                paragraph "📊 Status Device: ${statusDev.displayName}"
            } else if (settings.createStatusDevice) {
                paragraph "📊 Status device will be created when you click Done"
            }
            if (resetDev) {
                paragraph "🔄 Reset Button: ${resetDev.displayName}"
            } else if (settings.createResetDevice) {
                paragraph "🔄 Reset button will be created when you click Done"
            }
        }

        section("Status") {
            href "statusPage", title: "View Last Bubble Status (20min poll)",
                 description: "Shows last ha_therm_status from Bubble"
        }

        section("About") {
            paragraph "SmartFilterPro v${APP_VERSION}"
        }
    }
}

/* ============================== LINK / HVAC SELECTION ============================== */

def linkPage() {
    dynamicPage(name: "linkPage", title: "Link SmartFilterPro", install: false, uninstall: false) {
        section("Sign In") {
            paragraph "Sign in with the account you use in the SmartFilterPro app. Apple, Google and email sign-ins all work."
            _signInHref("Sign in with SmartFilterPro")
        }

        if (state.lastLoginError) {
            section("Last Error") { paragraph "${state.lastLoginError}" }
        }

        Map choices = _allHvacChoices()
        if (choices.size() > 1) {
            section("SmartFilterPro Thermostat") {
                href "selectHvacPage", title: (state.sfpHvacId ? "Switch Thermostat" : "Choose Thermostat"),
                     description: "Current: ${state.sfpHvacName ?: '(not selected)'} — ${choices.size()} thermostats on your account"
            }
        }
    }
}

def selectHvacPage() {
    Map opts = _allHvacChoices()
    // The pick is saved as soon as it is made (submitOnChange re-runs this
    // page), so there is no separate save step and it can be changed later.
    _saveHvacChoice(settings.chosenHvac?.toString(), opts)
    Map labels = [:]
    opts.each { k, v -> labels[k] = _isStatusOnlyId(k as String) ? "${v} (status only)".toString() : v }
    dynamicPage(name: "selectHvacPage", title: "SmartFilterPro Thermostat", install: false, uninstall: false) {
        section("Which SmartFilterPro thermostat does this hub control?") {
            if (opts.isEmpty()) {
                paragraph "No thermostats were returned for your account. Add one in the SmartFilterPro app, then sign in again."
            } else {
                input "chosenHvac", "enum", title: "Thermostat", required: false,
                      options: labels, defaultValue: state.sfpHvacId, submitOnChange: true
                if (!state.sfpHvacId) {
                    paragraph "Pick one to start recording runtime."
                } else if (_statusOnly()) {
                    paragraph "Saved ✅ ${state.sfpHvacName}, status only. This hub shows its filter status and can reset it, but sends no runtime: it reaches SmartFilterPro through its own connection."
                } else {
                    paragraph "Saved ✅ ${state.sfpHvacName ?: state.sfpHvacId}. Runtime from this hub is recorded for it."
                }
                if (labels.values().any { it.toString().endsWith("(status only)") }) {
                    paragraph "<small>Status only: thermostats connected to SmartFilterPro some other way (for example Ecobee or Nest). Pick one to see its filter status here.</small>"
                }
            }
        }
    }
}

/** Store the picked thermostat if it is one of the account's. */
private void _saveHvacChoice(String id, Map opts) {
    if (!id || !opts.containsKey(id) || id == state.sfpHvacId?.toString()) return
    String before = state.sfpHvacName ?: state.sfpHvacId
    state.sfpHvacId = id
    state.sfpHvacName = opts[id]?.toString()
    log.info "SmartFilterPro thermostat ${before ? "switched from ${before} " : ""}set to ${state.sfpHvacName}${_statusOnly() ? ' (status only)' : ''}"
}

/** This hub's own (Hubitat) thermostats, then the account's others (status only); id -> name. */
private Map _allHvacChoices() {
    Map all = [:]
    if (state.sfpHvacChoices instanceof Map) all.putAll(state.sfpHvacChoices as Map)
    if (state.sfpStatusChoices instanceof Map) {
        (state.sfpStatusChoices as Map).each { k, v -> if (!all.containsKey(k)) all[k] = v }
    }
    return all
}

private boolean _isStatusOnlyId(String id) {
    if (!id) return false
    Map own = (state.sfpHvacChoices instanceof Map) ? (state.sfpHvacChoices as Map) : [:]
    Map other = (state.sfpStatusChoices instanceof Map) ? (state.sfpStatusChoices as Map) : [:]
    return !own.containsKey(id) && other.containsKey(id)
}

/**
 * The chosen thermostat reaches SmartFilterPro through its own connection
 * (Ecobee, Nest, ...). The hub shows its status and can reset its filter but
 * must not send runtime for it: that would count the same runs twice.
 */
private boolean _statusOnly() {
    return _isStatusOnlyId(state.sfpHvacId?.toString())
}

def statusPage() {
    Map shown = state.sfpLastStatus ?: [:]
    def jsonPretty = groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(shown))

    def bufferSize = state.eventBuffer?.size() ?: 0
    def oldestSeq = bufferSize > 0 ? state.eventBuffer?.first()?.event?.sequence_number : null
    def newestSeq = bufferSize > 0 ? state.eventBuffer?.last()?.event?.sequence_number : null

    Map seqMap = (atomicState.lastSequenceByDevice as Map) ?: [:]
    String currentKey = (state.sfpHvacId ?: "").toString()
    def currentSeq = currentKey ? seqMap[currentKey] : null

    dynamicPage(name: "statusPage", title: "Last Bubble Status (Polled)", install: false, uninstall: false) {
        section("Event Buffer") {
            paragraph "Buffered Events: ${bufferSize}/200"
            paragraph "Current Sequence: ${currentSeq ?: '(uninitialized)'}"
            if (seqMap.size() > 1) {
                paragraph "All Device Counters: ${seqMap}"
            }
            if (bufferSize > 0) {
                paragraph "Sequence Range: ${oldestSeq} - ${newestSeq}"
            }
        }
        section("Outbox (Reliable Delivery)") {
            Integer outboxDepth = ((atomicState.outbox as List)?.size() ?: 0) as Integer
            Integer dropCount = (atomicState.outboxDroppedCount ?: 0) as Integer
            Long lastFlush = atomicState.outboxLastFlushAt as Long
            String lastResult = atomicState.outboxLastFlushResult ?: "never"
            Long lastDropAt = atomicState.outboxLastDropAt as Long

            paragraph "Queue depth: ${outboxDepth}/${OUTBOX_MAX_ENTRIES}"
            paragraph "Last flush: " + (lastFlush ? "${((now() - lastFlush) / 1000L) as Integer}s ago (${lastResult})" : "never")
            paragraph "Dropped (lifetime): ${dropCount}"
            if (dropCount > 0 && lastDropAt) {
                paragraph "Last drop: ${((now() - lastDropAt) / 1000L) as Integer}s ago"
            }
        }
        section("Runtime Session") {
            String rtKey = settings.thermostat ? _rtKey(settings.thermostat) : null
            Map rt = _rtSession(rtKey)
            if (rt) {
                paragraph "Running: ${rt.status} since ${new Date(rt.startMs as Long)}"
                paragraph "Reported to Core up to: ${new Date(rt.reportedUntilMs as Long)}"
                paragraph "Last confirmed: ${new Date(_rtConfirmed(rtKey, rt))}"
            } else {
                paragraph "No open session (${_rtLastStatus(rtKey) ?: 'Idle'})"
            }
        }
        section("Polled from ha_therm_status") {
            paragraph "<pre>${jsonPretty}</pre>"
        }
        section("Info") {
            paragraph "This data is polled every 20 minutes from Bubble's ha_therm_status endpoint"
        }
    }
}

/* ============================== MAPPINGS ============================== */

mappings {
    path("/oauth/callback") { action: [ GET: "oauthCallback" ] }
}

/* ============================== UTILITIES ============================== */

private String hubUidSafe() {
    try { return getHubUID() } catch (e) { return location?.hubs?.first()?.id }
}
private String getOrCreateAppToken() {
    if (!state.appAccessToken) { createAccessToken(); state.appAccessToken = state.accessToken }
    return state.appAccessToken
}

private boolean checkDeviceReachable(def dev) {
    try {
        // Method 1: Check deviceAlive attribute (most reliable for Hubitat LAN/cloud devices)
        def deviceAlive = dev.currentValue("deviceAlive")
        if (deviceAlive != null) {
            boolean alive = deviceAlive.toString().toLowerCase() == "true"
            if (!alive) {
                if (enableDebugLogging) log.debug "Device ${dev.displayName} has deviceAlive=false"
                return false
            }
            // deviceAlive is true — device is confirmed reachable
            if (enableDebugLogging) log.debug "Device ${dev.displayName} has deviceAlive=true"
            return true
        }

        // Method 2: Check device health status (if available)
        // Hubitat getStatus() returns "ACTIVE" or "INACTIVE" (not "offline")
        def healthStatus = dev.getStatus()
        if (healthStatus && healthStatus.toLowerCase() == "inactive") {
            if (enableDebugLogging) log.debug "Device ${dev.displayName} is INACTIVE per getStatus()"
            return false
        }

        // Method 3: Check if device has recent activity (within last 24 hours)
        def lastActivity = dev.getLastActivity()
        if (lastActivity) {
            long lastActivityMs = lastActivity.time
            long twentyFourHoursAgo = now() - (24 * 60 * 60 * 1000)
            if (lastActivityMs < twentyFourHoursAgo) {
                if (enableDebugLogging) log.debug "Device ${dev.displayName} hasn't reported in 24+ hours"
                return false
            }
        }

        // Method 4: Check if critical attributes are null (might indicate offline)
        def temp = dev.currentTemperature
        def opState = dev.currentThermostatOperatingState
        if (temp == null && opState == null) {
            if (enableDebugLogging) log.warn "Device ${dev.displayName} has null critical attributes"
            return false
        }

        // If all checks pass, device is reachable
        return true

    } catch (Exception e) {
        log.warn "Error checking device reachability: ${e.message}"
        // Default to true if we can't determine status
        return true
    }
}

/**
 * Debug function to diagnose online status issues.
 * Call from Hubitat IDE or add a button to trigger it.
 * Check logs for which condition is causing is_reachable to be false.
 */
def debugOnlineStatus() {
    log.info "========== ONLINE STATUS DIAGNOSTIC =========="

    // 1. Check if thermostat is configured
    if (!settings.thermostat) {
        log.error "❌ No thermostat selected in settings"
        return
    }
    log.info "✅ Thermostat: ${settings.thermostat.displayName}"

    // 2. Check device attributes
    def temp = settings.thermostat.currentTemperature
    def opState = settings.thermostat.currentThermostatOperatingState
    def fanMode = settings.thermostat.currentThermostatFanMode
    def lastActivity = settings.thermostat.getLastActivity()
    def healthStatus = settings.thermostat.getStatus()
    def deviceAlive = settings.thermostat.currentValue("deviceAlive")

    log.info "📊 Current Temperature: ${temp}"
    log.info "📊 Operating State: ${opState}"
    log.info "📊 Fan Mode: ${fanMode}"
    log.info "📊 Health Status: ${healthStatus}"
    log.info "📊 Device Alive: ${deviceAlive}"
    log.info "📊 Last Activity: ${lastActivity}"

    // 3. Check what checkDeviceReachable returns
    boolean isReachable = checkDeviceReachable(settings.thermostat)
    log.info "🔍 checkDeviceReachable() returns: ${isReachable}"

    // 4. Check individual reachability conditions
    log.info "--- Reachability Checks ---"

    // Check 1: deviceAlive attribute (most reliable)
    if (deviceAlive != null) {
        boolean alive = deviceAlive.toString().toLowerCase() == "true"
        log.info "   deviceAlive: '${deviceAlive}' (alive=${alive}) — this is the primary check"
    } else {
        log.info "   deviceAlive: null (attribute not present, falling through to other checks)"
    }

    // Check 2: Health status
    if (healthStatus) {
        log.info "   Health status: '${healthStatus}' (inactive check: ${healthStatus.toLowerCase() == 'inactive'})"
    } else {
        log.info "   Health status: null (skipping check)"
    }

    // Check 3: Last activity time
    if (lastActivity) {
        long lastActivityMs = lastActivity.time
        long twentyFourHoursAgo = now() - (24 * 60 * 60 * 1000)
        long minutesAgo = (now() - lastActivityMs) / 60000
        boolean tooOld = (lastActivityMs < twentyFourHoursAgo)
        log.info "   Last activity: ${minutesAgo} minutes ago (>24hr check: ${tooOld})"
    } else {
        log.info "   Last activity: null (skipping check)"
    }

    // Check 4: Null attributes
    boolean bothNull = (temp == null && opState == null)
    log.info "   Null attributes check: temp=${temp}, opState=${opState}, bothNull=${bothNull}"

    // 5. Check authentication state
    log.info "--- Authentication State ---"
    log.info "   sfpAccessToken: ${state.sfpAccessToken ? 'SET' : 'NOT SET'}"
    log.info "   sfpUserId: ${state.sfpUserId ?: 'NOT SET'}"
    log.info "   sfpHvacId: ${state.sfpHvacId ?: 'NOT SET'}"
    log.info "   sfpCoreToken: ${state.sfpCoreToken ? 'SET' : 'NOT SET'}"

    // 6. Build and show what payload WOULD be sent
    log.info "--- Payload Preview ---"
    String op = settings.thermostat.currentThermostatOperatingState ?: "idle"
    String fan = settings.thermostat.currentThermostatFanMode ?: "auto"
    String equipStatus = classifyState(op, fan, false)

    log.info "   device_id: ${state.sfpHvacId}"
    log.info "   is_reachable: ${isReachable}"
    log.info "   equipment_status: ${equipStatus}"
    log.info "   temperature_f: ${temp}"

    log.info "========== END DIAGNOSTIC =========="

    // Return summary
    if (!isReachable) {
        log.warn "⚠️ ISSUE FOUND: Device is being marked as NOT REACHABLE"
        log.warn "   Check the conditions above to see which check is failing"
    } else if (!state.sfpAccessToken) {
        log.warn "⚠️ ISSUE FOUND: Not authenticated with SmartFilterPro"
    } else if (!state.sfpHvacId) {
        log.warn "⚠️ ISSUE FOUND: No HVAC ID configured"
    } else {
        log.info "✅ All checks passed - device should show as online"
    }
}

/* ============================== LOGIN / HVAC ============================== */

/* ------------------------- Sign in with SmartFilterPro ------------------------- */

/** External link that starts "Sign in with SmartFilterPro" in a browser tab. */
private void _signInHref(String title) {
    href name: "sfpSignIn", title: title, style: "external",
         description: "Opens smartfilterpro.com in a new tab",
         url: _oauthAuthorizeUrl()
}

/**
 * The hub_connect address for this hub. The PKCE verifier behind it is kept
 * in state until the sign-in finishes or OAUTH_PENDING_TTL_MS passes, so the
 * page can re-render (every submitOnChange does) without invalidating a tab
 * the user already opened.
 */
private String _oauthAuthorizeUrl() {
    Map pending = _oauthPending()
    String routeBack = "${hubUidSafe()}/apps/${app.id}/oauth/callback?access_token=${getOrCreateAppToken()}"
    String base = settings?.useTestEnvironment ? HUB_CONNECT_URL_TEST : HUB_CONNECT_URL_LIVE
    Map q = [
        client               : OAUTH_CLIENT_ID,
        redirect_uri         : OAUTH_REDIRECT_URI,
        state                : routeBack,
        code_challenge       : _pkceChallenge(pending.verifier as String),
        code_challenge_method: "S256",
    ]
    return base + "?" + q.collect { k, v -> "${k}=${URLEncoder.encode(v.toString(), 'UTF-8')}" }.join("&")
}

/** The sign-in in progress, started fresh when there is none, it expired, or the environment changed. */
private Map _oauthPending() {
    Map p = state.sfpOauthPending as Map
    boolean test = settings?.useTestEnvironment ? true : false
    if (!p?.verifier || (now() - (p.createdAt as Long)) > OAUTH_PENDING_TTL_MS || (p.test as Boolean) != test) {
        p = [verifier: _randomVerifier(), createdAt: now(), test: test]
        state.sfpOauthPending = p
    }
    return p
}

/** 64 characters from two random UUIDs (SecureRandom): inside PKCE's 43-128 limit and alphabet. */
private String _randomVerifier() {
    return (UUID.randomUUID().toString() + UUID.randomUUID().toString()).replace("-", "")
}

/** PKCE S256: base64url(SHA-256(verifier)) with no padding. */
private String _pkceChallenge(String verifier) {
    byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(verifier.getBytes("UTF-8"))
    return digest.encodeBase64().toString().replace('+', '-').replace('/', '_').replaceAll('=+$', '')
}

/**
 * Hubitat's cloud forwards the browser here with SmartFilterPro's one-time
 * code. Swap it at hub_token (with the verifier) for this hub's tokens.
 * The code is single-use either way, so the pending sign-in is cleared
 * after any attempt and the next tap of the button starts a new one.
 */
def oauthCallback() {
    String code = params?.code?.toString()
    Map pending = state.sfpOauthPending as Map
    state.remove("sfpOauthPending")

    if (params?.error) {
        state.lastLoginError = "Sign-in was cancelled on smartfilterpro.com"
        return _html("Sign-in was cancelled", "Back in Hubitat, tap Sign in with SmartFilterPro to try again.")
    }
    if (!code) {
        state.lastLoginError = "Sign-in returned no code"
        return _html("Sign-in didn't finish", "Back in Hubitat, tap Sign in with SmartFilterPro to try again.")
    }
    if (!pending?.verifier || (now() - (pending.createdAt as Long)) > OAUTH_PENDING_TTL_MS) {
        state.lastLoginError = "Sign-in link expired"
        return _html("That sign-in link has expired", "Back in Hubitat, tap Sign in with SmartFilterPro again for a fresh one.")
    }

    try {
        Map tokenResp
        httpPost([
            uri: bubbleUrl("hub_token"),
            contentType: "application/json",
            body: [
                code         : code,
                code_verifier: pending.verifier,
                redirect_uri : OAUTH_REDIRECT_URI,
                client       : OAUTH_CLIENT_ID,
            ],
            timeout: (settings.httpTimeout ?: DEFAULT_HTTP_TIMEOUT)
        ]) { resp -> tokenResp = resp.data as Map }

        Map body = _bubbleBody(tokenResp)
        if (!body?.access_token) {
            // Never log the body: on success it holds tokens. The error is a short code.
            log.warn "Sign in with SmartFilterPro: no tokens returned (${body?.error ?: 'no error given'})"
            state.lastLoginError = "SmartFilterPro didn't accept the sign-in (${body?.error ?: 'no tokens'})"
            return _html("SmartFilterPro didn't accept that sign-in", "Back in Hubitat, tap Sign in with SmartFilterPro to try again.")
        }

        _applySignIn(body, "Sign in with SmartFilterPro")
        Map got = _allHvacChoices()
        String next = got.isEmpty() ? "Your SmartFilterPro account has no thermostats yet. Add your thermostat in the SmartFilterPro app, then come back to Hubitat and tap Sign in with SmartFilterPro again." :
                      _needsHvacChoice() ? "Next, back in Hubitat, choose which thermostat this hub controls." :
                      "Your hub is linked. There's nothing else to do."
        _html("Signed in to SmartFilterPro", next, true)
    } catch (e) {
        log.error "Sign in with SmartFilterPro failed: ${e.class.simpleName}: ${e.message}"
        state.lastLoginError = "Sign-in failed: ${e.class.simpleName}"
        _html("Sign-in failed", "Back in Hubitat, wait a minute and tap Sign in with SmartFilterPro again.")
    }
}

/**
 * Store what hub_token returned. The Core token's expiry is
 * core_token_expires_at (expires_at is still read in case an older Bubble
 * workflow answers).
 */
private void _applySignIn(Map body, String how) {
    state.sfpAccessToken  = body.access_token
    state.sfpRefreshToken = body.refresh_token
    state.sfpUserId       = body.user_id
    state.sfpCoreToken    = body.core_token
    state.sfpCoreTokenExp = _normalizeEpochSeconds(body.core_token_expires_at ?: body.expires_at)
    _clearAuthBroken("signed in (${how})")

    // This hub's own thermostats (hvac_id): runtime from the hub is recorded for them.
    Map choices = _idNameMap(body.hvac_id, body.hvac_name)
    state.sfpHvacChoices = choices
    // The account's other thermostats (status_hvac_id), connected to
    // SmartFilterPro some other way: the hub can show their status only.
    // Older hub_token workflows don't send these.
    Map statusChoices = _idNameMap(body.status_hvac_id, body.status_hvac_name)
    choices.keySet().each { statusChoices.remove(it) }
    state.sfpStatusChoices = statusChoices
    Map all = _allHvacChoices()

    // A thermostat chosen under an earlier sign-in that this account doesn't
    // have would post runtime to the wrong (or someone else's) thermostat.
    if (all && state.sfpHvacId && !all.containsKey(state.sfpHvacId.toString())) {
        state.sfpHvacId = null
        state.sfpHvacName = null
        app.removeSetting("chosenHvac")
    }
    // Keep the saved name in step with what SmartFilterPro calls it now.
    if (state.sfpHvacId && all.containsKey(state.sfpHvacId.toString())) {
        state.sfpHvacName = all[state.sfpHvacId.toString()]
    }
    // One thermostat of this hub's own and nothing chosen yet: that's the one.
    // A status-only thermostat is never picked without asking.
    if (choices.size() == 1 && !state.sfpHvacId) {
        state.sfpHvacId = choices.keySet().first()
        state.sfpHvacName = choices.values().first()
    } else if (all.size() > 1) {
        log.info "📋 ${choices.size()} Hubitat thermostat(s) and ${statusChoices.size()} status-only on this account"
    }

    _forgetPasswordSettings()
    state.lastLoginError = null
    log.info "Signed in to SmartFilterPro (${how})"
}

/**
 * The email and password the old sign-in kept in the app's settings. The
 * password was removed after each sign-in, but an email (and a password from
 * a sign-in that failed) could remain.
 */
private void _forgetPasswordSettings() {
    ["loginEmail", "loginPassword"].each { String n ->
        if (settings?.get(n) != null) app.removeSetting(n)
    }
}

/** Signed in, the account has thermostats, and none is chosen yet. */
private boolean _needsHvacChoice() {
    return state.sfpHvacId == null && !_allHvacChoices().isEmpty()
}

/** hub_token's parallel id and name lists (or single values) as id -> name. */
private Map _idNameMap(def idsIn, def namesIn) {
    List ids = idsIn instanceof List ? idsIn : (idsIn ? [idsIn] : [])
    List names = namesIn instanceof List ? namesIn : (namesIn ? [namesIn] : [])
    Map out = [:]
    ids.eachWithIndex { id, idx ->
        if (id) out[id.toString()] = (idx < names.size() && names[idx]) ? names[idx].toString() : id.toString()
    }
    return out
}

/**
 * The page the sign-in ends on. On a phone it opens in the Hubitat app's
 * own browser, the same one that shows the hub's pages, so tapping ✕ there
 * leaves hub management altogether. The page links straight back to this
 * app's settings on the hub instead (works on the home network), and
 * otherwise says to use the back arrow.
 * Phone-sized, in SmartFilterPro's colours; no scripts or outside files.
 */
private def _html(String title, String detail = "", boolean ok = false) {
    String mark = ok ? "&#10003;" : "!"
    String markBg = ok ? "#b5c989" : "#e8b4a0"
    String back = _hubAppPageUrl()
    String page = """<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>SmartFilterPro</title>
<style>
body{margin:0;background:#f6f4ef;color:#2f383a;font:17px/1.5 -apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif}
main{max-width:440px;margin:0 auto;padding:48px 24px}
.mark{width:64px;height:64px;border-radius:50%;background:${markBg};color:#2f383a;font-size:34px;font-weight:700;display:flex;align-items:center;justify-content:center}
h1{font-size:26px;line-height:1.2;margin:24px 0 12px}
p{margin:0 0 16px}
.btn{display:block;margin-top:32px;padding:16px;border-radius:12px;background:#2f383a;color:#f6f4ef;text-align:center;font-weight:600;text-decoration:none}
.back{margin-top:20px;font-size:15px;color:#5a6366}
</style></head><body><main>
<div class="mark">${mark}</div>
<h1>${_esc(title)}</h1>
${detail ? "<p>${_esc(detail)}</p>" : ""}
${back ? "<a class=\"btn\" href=\"${_esc(back)}\">Back to SmartFilterPro settings</a>" : ""}
<p class="back">${back ? "If that button doesn't open, use" : "To get back to Hubitat, use"} the browser's back arrow. On a phone, don't tap <b>&#10005;</b>: it closes Hubitat's screens too. On a computer, you can close this tab.</p>
</main></body></html>"""
    render(contentType: "text/html", data: page)
}

/** This app's settings page on the hub's own web page, or null when the hub's address is unknown. */
private String _hubAppPageUrl() {
    try {
        String ip = location?.hub?.localIP?.toString()
        return (ip && app?.id) ? "http://${ip}/installedapp/configure/${app.id}" : null
    } catch (e) {
        return null
    }
}

private String _esc(String s) {
    return (s ?: "").replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;")
}

private Map _bubbleBody(Map resp) {
    return (resp?.response ?: resp) as Map
}

/**
 * Build a Bubble workflow URL for the current environment. When the
 * "Use Test Environment" option is on, routes to the version-test
 * (development) database; otherwise to live.
 */
private String bubbleUrl(String workflow) {
    String base = settings?.useTestEnvironment ? BUBBLE_BASE_TEST : BUBBLE_BASE_LIVE
    return "${base}/${workflow}"
}

/**
 * Core Ingest URL for the current environment — the Core that accepts
 * core_tokens minted by the Bubble bubbleUrl() points at.
 */
private String coreIngestUrl() {
    return settings?.useTestEnvironment ? CORE_INGEST_URL_TEST : CORE_INGEST_URL_LIVE
}

/**
 * Inspect an unwrapped Bubble body for a wrapped error. Bubble returns
 * HTTP 200 even on failure, nesting the real status in the body, e.g.
 *   { Body:"...invalid_token...", status:401 }.
 * Returns [ error: boolean, authError: boolean, status: Integer ].
 */
private Map _bubbleResult(Map body) {
    Integer innerStatus = (body?.status instanceof Number) ? (body.status as Integer) : null
    String innerBody = (body?.Body ?: "").toString().toLowerCase()
    boolean authError = (innerStatus == 401) ||
                        innerBody.contains("invalid_token") ||
                        innerBody.contains("expired") ||
                        innerBody.contains("unauthorized")
    boolean isError = authError ||
                      (innerStatus != null && innerStatus >= 400) ||
                      innerBody.contains("\"error\"")
    return [ error: isError, authError: authError, status: innerStatus ]
}

/* ============================== LIFECYCLE ============================== */

def installed() {
    log.info "SmartFilterPro Bridge installed"
    // Per-device sequence counter (atomicState.lastSequenceByDevice) is
    // lazily bootstrapped + legacy-migrated by reserveSequenceNumber()
    // on first use. We deliberately DO NOT touch it here — resetting
    // it on install/update would reintroduce the sequence-reset bug
    // that causes Core to silently dedup every subsequent event until
    // the counter climbs back above its previous high-water mark.
    // Initialize event buffer for backfill
    if (state.eventBuffer == null) {
        state.eventBuffer = []
        log.info "Initialized event buffer"
    }
    initialize()
}

def updated()  {
    log.info "SmartFilterPro Bridge updated"
    _forgetPasswordSettings()
    // Per-device sequence counter (atomicState.lastSequenceByDevice) is
    // lazily bootstrapped + legacy-migrated by reserveSequenceNumber()
    // on first use. We deliberately DO NOT touch it here — resetting
    // it on install/update would reintroduce the sequence-reset bug
    // that causes Core to silently dedup every subsequent event until
    // the counter climbs back above its previous high-water mark.
    // Initialize event buffer if not present
    if (state.eventBuffer == null) {
        state.eventBuffer = []
        log.info "Initialized event buffer"
    }
    unsubscribe()
    unschedule()
    initialize()
}

def initialize() {
    log.info "🔧 Initializing SmartFilterPro Bridge…"

    if (settings.thermostat) {
        log.info "📡 Subscribing to thermostat: ${settings.thermostat.displayName} (ID: ${settings.thermostat.getId()})"
        subscribe(settings.thermostat, "thermostatOperatingState", handleEvent)
        subscribe(settings.thermostat, "temperature", handleEvent)
        subscribe(settings.thermostat, "thermostatFanMode", handleEvent)
        subscribe(settings.thermostat, "humidity", handleEvent)
        subscribe(settings.thermostat, "heatingSetpoint", handleEvent)
        subscribe(settings.thermostat, "coolingSetpoint", handleEvent)
        subscribe(settings.thermostat, "thermostatMode", handleEvent)
        log.info "✅ Subscriptions created"
    } else {
        log.warn "⚠️ No thermostat selected - skipping subscriptions"
    }

    // Handle child device creation/deletion based on settings
    if (settings.createStatusDevice) {
        createStatusDevice()
    } else {
        deleteStatusDevice()
    }

    if (settings.createResetDevice) {
        createResetDevice()
    } else {
        deleteResetDevice()
    }

    // Reconcile child device labels to the current HVAC name. Devices
    // may have been created while state.sfpHvacName still held a login
    // placeholder, or the reset button may have been added after the
    // name was learned — this keeps both labels in sync on every save.
    updateChildDeviceLabels()

    unschedule()
    runEvery30Minutes("heartbeat")
    runEvery5Minutes("checkDeviceHealth")

    // Runtime checkpoint schedule and the hub-restart hook (see
    // _ensureRuntimeHooks), then re-check the thermostat now: a run may
    // have stopped, or gone unconfirmed, while the app was not watching.
    state.runtimeHooksVersion = null
    _ensureRuntimeHooks()
    runIn(10, "runtimeCheckNow")

    // Reliable-delivery outbox safety-net timer. Drains any batches
    // whose nextAttemptAt has elapsed. Fresh POST successes also
    // trigger a drain via runIn(0) — this timer is the fallback for
    // when there's no traffic to piggyback on.
    runEvery1Minute("drainOutbox")

    // Reboot recovery: if the outbox survived from a previous run,
    // try it once the hub has settled. The runIn(30) delay gives
    // networking and any other startup activity time to finish.
    if (atomicState.outbox && (atomicState.outbox as List).size() > 0) {
        log.warn "📤 [outbox] ${(atomicState.outbox as List).size()} batches pending from previous run, scheduling drain"
        runIn(30, "drainOutbox")
    }

    schedule("0 0/20 * * * ?", "pollBubbleStatus")
    runIn(5, "pollBubbleStatus")

    // Check for app updates once daily (at a random minute to spread load)
    def randomMinute = Math.abs(new Random().nextInt() % 60)
    schedule("0 ${randomMinute} 3 * * ?", "checkForUpdate")
    runIn(30, "checkForUpdate")

    log.info "✅ Initialized v${APP_VERSION} | Linked=${!!state.sfpAccessToken} | HVAC=${state.sfpHvacName ?: '(none)'} | User=${state.sfpUserId ?: '(none)'}"
}

def heartbeat() {
    if (enableDebugLogging)
        log.debug "💓 Heartbeat — linked=${!!state.sfpAccessToken}, hvac=${state.sfpHvacId ?: '(none)'}"
}

def checkDeviceHealth() {
    // Runs every 5 minutes on every install, including hubs that received
    // this version through Hubitat Package Manager without the user pressing
    // Done (which is what runs initialize()). Installs the runtime checkpoint
    // schedule there too.
    _ensureRuntimeHooks()

    if (!settings.thermostat) return

    boolean wasReachable = (state.lastKnownReachable != null) ? state.lastKnownReachable : true
    boolean isReachable = checkDeviceReachable(settings.thermostat)

    // Only send update if reachability status changed
    if (wasReachable != isReachable) {
        log.warn "⚠️ Device reachability changed: ${wasReachable} → ${isReachable}"
        state.lastKnownReachable = isReachable

        // Send a status update to Core (only once a SmartFilterPro
        // thermostat is chosen: there is nothing to report it for before)
        if (state.sfpAccessToken && state.sfpHvacId) {
            // Going offline: first report an open run up to its last
            // confirmation. Core skips runtime stamped before events it has
            // already processed, so that runtime must not wait for the
            // close (an hour later, stamped at the confirmation, i.e.
            // before this offline event).
            if (!isReachable) _flushConfirmedRuntime(settings.thermostat, now() as Long)

            String equipmentStatus = _deviceStatus(settings.thermostat)

            Map payload = buildCoreEventFromDevice(
                settings.thermostat,
                "CONNECTIVITY_CHANGE",  // Core expects this event_type for online/offline transitions
                null,                   // runtimeSeconds
                equipmentStatus,        // Equipment status
                null,                   // overrideIsActive (use default)
                isReachable             // overrideIsReachable
            )
            _postToCoreWithJwt(payload)
        }
    }
}

/* ============================== 8-STATE CLASSIFICATION ============================== */

/**
 * /* ============================== 8-STATE CLASSIFICATION ============================== */

/**
 * Classify thermostat state using 8-state system:
 * Cooling_Fan, Cooling, Heating_Fan, Heating, AuxHeat_Fan, AuxHeat, Fan_only, Idle
 *
 * Hubitat Logic:
 *   - operatingState tells us what equipment is running
 *   - fanMode tells us if fan is explicitly on
 *   - Check for auxiliary/emergency heat
 */
private String classifyState(String operatingState, String fanMode, boolean checkAuxHeat = true) {
    String op = (operatingState ?: "idle").toLowerCase()
    String fan = (fanMode ?: "auto").toLowerCase()

    // "pending heat" / "pending cool" mean the thermostat is WAITING to
    // start (e.g. a compressor delay): the equipment is not running yet.
    // They contain "heat"/"cool", so without this they counted as runtime.
    // Same as the other bridges: pending is not running (the fan still is
    // when it is set to on/circulate, below).
    boolean pending = op.contains("pending")
    boolean coolingActive = !pending && op.contains("cool")
    boolean heatingActive = !pending && op.contains("heat")
    boolean fanExplicitlyOn = (fan in ["on", "circulate"])
    boolean fanOnlyMode = (op == "fan only")

    // Check for auxiliary/emergency heat
    // Hubitat may report this in operatingState or we check thermostatMode
    boolean isAuxHeat = checkAuxHeat && !pending && (op.contains("emergency") || op.contains("aux"))

    // Residential forced-air systems always run the fan during heating/cooling,
    // so default to _Fan variants for accurate runtime tracking
    if (isAuxHeat) {
        return "AuxHeat_Fan"
    } else if (coolingActive) {
        return "Cooling_Fan"
    } else if (heatingActive) {
        return "Heating_Fan"
    } else if (fanOnlyMode || fanExplicitlyOn) {
        return "Fan_only"
    } else {
        return "Idle"
    }
}

/* ============================== RUNTIME / EVENTS ============================== */

/**
 * Claim a Mode_Change post slot for the given equipment_status.
 *
 * Returns true if the caller should proceed with posting (no recent duplicate),
 * false if a Mode_Change with the same equipment_status was already posted
 * within MODE_CHANGE_DEDUP_WINDOW_MS.
 *
 * Uses atomicState so concurrent handlers (multiple thermostat attribute
 * events firing within milliseconds of each other) see each other's writes
 * immediately and cannot both pass the dedup check.
 */
private boolean _claimModeChangeSlot(String equipmentStatus) {
    String uid = state.sfpUserId
    String devId = settings.thermostat?.getId()?.toString()
    if (!uid || !devId) return true   // Can't dedup without keys; fail open

    String keyLastType = "lastModeChangePostType_${uid}-${devId}"
    String keyLastTime = "lastModeChangePostTime_${uid}-${devId}"

    String lastType = atomicState[keyLastType]
    Long lastTime   = (atomicState[keyLastTime] as Long) ?: 0L
    Long nowMs      = now()

    if (lastType == equipmentStatus && (nowMs - lastTime) < MODE_CHANGE_DEDUP_WINDOW_MS) {
        if (enableDebugLogging) {
            log.debug "⏭️ Dedup: skipping duplicate Mode_Change (${equipmentStatus}) — last posted ${nowMs - lastTime}ms ago"
        }
        return false
    }

    // Claim the slot BEFORE posting so a concurrent handler sees it.
    atomicState[keyLastType] = equipmentStatus
    atomicState[keyLastTime] = nowMs
    return true
}

/**
 * Claim a Telemetry_Update post slot for the configured thermostat.
 *
 * Returns true if the caller should proceed with posting, false if a
 * Telemetry_Update was already posted for this device within
 * TELEMETRY_MIN_INTERVAL_MS. Only the Telemetry_Update path consults
 * this — Mode_Change and CONNECTIVITY_CHANGE are never throttled.
 *
 * Uses atomicState so concurrent handlers (temperature and humidity
 * events firing within milliseconds of each other) see each other's
 * writes immediately and cannot both pass the throttle check. Same
 * pattern as _claimModeChangeSlot.
 */
private boolean _claimTelemetrySlot() {
    String uid = state.sfpUserId
    String devId = settings.thermostat?.getId()?.toString()
    if (!uid || !devId) return true   // Can't throttle without keys; fail open

    String keyLastTime = "lastTelemetryPostTime_${uid}-${devId}"

    Long lastTime = (atomicState[keyLastTime] as Long) ?: 0L
    Long nowMs    = now()

    if ((nowMs - lastTime) < TELEMETRY_MIN_INTERVAL_MS) {
        if (enableDebugLogging) {
            log.debug "⏭️ Throttle: skipping Telemetry_Update — last posted ${nowMs - lastTime}ms ago"
        }
        return false
    }

    // Claim the slot BEFORE posting so a concurrent handler sees it.
    atomicState[keyLastTime] = nowMs
    return true
}

def handleEvent(evt) {
    if (enableDebugLogging)
        log.debug "🔔 Event received: ${evt.name} = ${evt.value} from ${evt.displayName}"

    def dev = settings.thermostat
    if (!dev) {
        if (enableDebugLogging) log.warn "⚠️ handleEvent: No thermostat configured, skipping"
        return
    }

    if (!state.sfpAccessToken) {
        if (enableDebugLogging) log.warn "⚠️ handleEvent: Not linked (no access token), skipping"
        return
    }

    // Signed in, but no SmartFilterPro thermostat chosen yet (the account
    // has several and none is picked, or the one saved isn't on this
    // account any more). There is nothing to record the event for: it used
    // to be posted with an empty device_id, which Core rejects. A run that
    // was open is forgotten too, so it can't be counted for whichever
    // thermostat is picked later.
    if (!state.sfpHvacId) {
        if (enableDebugLogging) log.warn "⚠️ handleEvent: No SmartFilterPro thermostat chosen, skipping"
        _rtForget(_rtKey(dev))
        return
    }

    Long nowMs = now() as Long

    String op = dev.currentThermostatOperatingState?.toLowerCase() ?: "idle"
    String fanMode = dev.currentThermostatFanMode?.toLowerCase() ?: "auto"
    String thermostatMode = dev.currentThermostatMode?.toLowerCase() ?: "auto"

    // Check reachability once per event so every payload carries current status
    boolean isReachable = checkDeviceReachable(dev)

    boolean isStateChangingEvent = (evt.name in ["thermostatOperatingState", "thermostatFanMode"])

    String uid = state.sfpUserId
    String devId = dev.getId().toString()
    String keyLastThermostatMode = "lastThermostatMode_${uid}-${devId}"
    String lastThermostatMode = state[keyLastThermostatMode] ?: "auto"
    boolean thermostatModeChanged = (thermostatMode != lastThermostatMode)

    if (thermostatModeChanged && enableDebugLogging) {
        log.debug "🔄 Thermostat mode changed: ${lastThermostatMode} → ${thermostatMode}"
    }

    // Runtime session bookkeeping (see CHECKPOINT_INTERVAL_MS). A session
    // nobody confirmed for over UNCONFIRMED_LIMIT_MS is closed at its last
    // confirmation BEFORE this event is handled; this event then confirms
    // what the thermostat is doing now (and starts a new session if it is
    // running).
    String k = _rtPrepare(dev, nowMs)
    _closeIfUnconfirmed(dev, k, nowMs)
    _rtMarkConfirmed(k, nowMs)
    Map session = _rtSession(k)

    // Classify current state using 8-state system
    String equipmentStatus = classifyState(op, fanMode, true)
    boolean isActive = (equipmentStatus != "Idle")

    boolean wasActive = (session != null)
    String lastEquipmentStatus = session ? (session.status as String) : (_rtLastStatus(k) ?: "Idle")

    if (enableDebugLogging) {
        log.debug "📊 State: op=${op}, fanMode=${fanMode}, thermostatMode=${thermostatMode}, equipment_status=${equipmentStatus}, isActive=${isActive}, isStateChange=${isStateChangingEvent}"
    }

    boolean equipmentModeChanged = (equipmentStatus != lastEquipmentStatus)

    // Handle thermostat mode change (environmental update)
    if (thermostatModeChanged && !equipmentModeChanged && !isStateChangingEvent) {
        if (enableDebugLogging) log.debug "📊 Thermostat mode changed (${lastThermostatMode} → ${thermostatMode})"

        state[keyLastThermostatMode] = thermostatMode

        if (!_claimModeChangeSlot(equipmentStatus)) {
            return
        }

        // ✅ Use "Mode_Change" for event_type, but current state for equipment_status
        Map payload = buildCoreEventFromDevice(dev, "Mode_Change", null, equipmentStatus, isActive, isReachable, nowMs)
        payload.previous_status = lastEquipmentStatus
        state.sfpLastCorePayload = payload

        _postToCoreWithJwt(payload)
        return
    }

    // Handle environmental telemetry updates (no state change)
    if (!isStateChangingEvent && !equipmentModeChanged) {
        if (enableDebugLogging) log.debug "📊 Telemetry update (environmental change)"

        // Core keeps ONE event per (device, event_type, equipment_status,
        // recorded_at). Checkpoints are Telemetry_Updates that end on the
        // open session's whole-second grid (start + n s); a plain one posted
        // on that exact millisecond first would make Core drop the
        // checkpoint, runtime and all. Keep plain telemetry off the grid.
        Long telemetryMs = (session && ((nowMs - (session.startMs as Long)) % 1000L) == 0L) ? nowMs + 1L : nowMs

        // ✅ Use "Telemetry_Update" for event_type, but current state for equipment_status
        Map payload = buildCoreEventFromDevice(dev, "Telemetry_Update", null, equipmentStatus, isActive, isReachable, telemetryMs)
        payload.previous_status = lastEquipmentStatus
        state.sfpLastCorePayload = payload

        // Throttle the POST (not the local bookkeeping above): a single
        // environmental tick fires temperature and humidity events back to
        // back, each of which would burn a sequence number.
        if (!_claimTelemetrySlot()) {
            return
        }

        _postToCoreWithJwt(payload)
        return
    }

    // Session START (inactive → active)
    if (isActive && !wasActive) {
        if (enableDebugLogging) log.debug "🏁 Session START: ${equipmentStatus}"
        state[keyLastThermostatMode] = thermostatMode
        _startSession(dev, k, equipmentStatus, nowMs, isReachable, lastEquipmentStatus)
        return
    }

    // Session END (active → inactive) or equipment mode switch while active
    // (Heating → Cooling, etc.). Both report ONLY the runtime not yet
    // reported by a checkpoint, under the status that ran.
    //
    // This replaces a 5 s "recently posted runtime" debounce that skipped
    // the second of two quick transitions: on an active → active switch it
    // left the session start in place, so the next segment's runtime
    // included the skipped segment's time under the wrong status. Duplicate
    // handling of ONE transition (two attribute events for the same change)
    // is now prevented by claiming the session in atomicState before
    // posting (_rtReplaceSession), and, if two handlers still race, by the
    // piece's deterministic source_event_id, which Core dedupes.
    if (wasActive && equipmentModeChanged) {
        if (enableDebugLogging) log.debug "${isActive ? '🔄 Equipment mode switch' : '🛑 Session END'}: ${lastEquipmentStatus} → ${equipmentStatus}"
        state[keyLastThermostatMode] = thermostatMode
        _endSession(dev, k, session, nowMs, equipmentStatus, isReachable, isActive ? "switch" : "end")
        return
    }

    // State-changing event while active (fan mode changed, etc.)
    if (isActive && isStateChangingEvent && !equipmentModeChanged) {
        if (enableDebugLogging) log.debug "🔄 State change: ${evt.name} changed to ${evt.value}"

        // Update state BEFORE posting to prevent race conditions with concurrent events
        state[keyLastThermostatMode] = thermostatMode

        if (!_claimModeChangeSlot(equipmentStatus)) {
            return
        }

        Map payload = buildCoreEventFromDevice(dev, "Mode_Change", null, equipmentStatus, true, isReachable, nowMs)
        payload.previous_status = lastEquipmentStatus
        state.sfpLastCorePayload = payload

        _postToCoreWithJwt(payload)
        return
    }

    // State-changing event while inactive
    if (!isActive && isStateChangingEvent && !equipmentModeChanged) {
        if (enableDebugLogging) log.debug "🔄 State change while idle: ${evt.name} changed to ${evt.value}"

        // Update state BEFORE posting to prevent race conditions with concurrent events
        _rtSetLastStatus(k, equipmentStatus)
        state[keyLastThermostatMode] = thermostatMode

        if (!_claimModeChangeSlot(equipmentStatus)) {
            return
        }

        Map payload = buildCoreEventFromDevice(dev, "Mode_Change", null, equipmentStatus, false, isReachable, nowMs)
        payload.previous_status = lastEquipmentStatus
        state.sfpLastCorePayload = payload

        _postToCoreWithJwt(payload)
        return
    }
}

/* ============================== RUNTIME SESSIONS / CHECKPOINTS ============================== */

// Session state lives in atomicState, keyed per user + thermostat:
//   rtSession_<k>    open session: [status, startMs, reportedUntilMs], or absent when idle
//   rtConfirmed_<k>  last time the thermostat's state was confirmed (epoch ms)
//   rtLastStatus_<k> last classified equipment status (also "Idle")
// atomicState (not state) because the scheduled checkpoint and attribute
// events run concurrently, and plain state is only saved when a handler
// returns. Hub state survives reboots, so a session resumes from its last
// report (or is closed at its last confirmation if that is over an hour old).

/** Scheduled every 15 minutes (see _ensureRuntimeHooks). */
def runtimeCheckpoint() {
    def dev = settings.thermostat
    if (!dev || !state.sfpAccessToken || !state.sfpHvacId) return
    try {
        _runtimeCheck(dev, now() as Long)
    } catch (Exception e) {
        log.error "❌ Runtime checkpoint failed: ${e.message}"
    }
}

/**
 * One-off re-check (after initialize() or a restart). A separate handler
 * from the 15-minute schedule so runIn's overwrite can't replace it.
 */
def runtimeCheckNow() {
    runtimeCheckpoint()
}

/**
 * location "systemStart": the hub rebooted. Ask the thermostat for fresh
 * values (a stop may have happened while the hub was down, and the cached
 * attribute would still say running), then re-check shortly after.
 */
def hubRestarted(evt) {
    log.info "🔁 Hub restarted — re-checking the runtime session"
    def dev = settings.thermostat
    if (dev && state.sfpAccessToken) {
        String k = _rtKey(dev)
        if (k && _rtSession(k)) {
            try {
                if (dev.hasCommand("refresh")) dev.refresh()
            } catch (Exception e) {
                logDebug "Thermostat refresh after restart failed: ${e.message}"
            }
        }
    }
    runIn(60, "runtimeCheckNow")
}

/**
 * Install the checkpoint schedule and the restart hook once per app
 * version. Called from initialize() and from checkDeviceHealth(), whose
 * 5-minute schedule already exists on every hub, so an update that never
 * ran initialize() still gets checkpoints.
 */
private void _ensureRuntimeHooks() {
    if (state.runtimeHooksVersion == APP_VERSION) return
    runEvery15Minutes("runtimeCheckpoint")
    subscribe(location, "systemStart", "hubRestarted")
    state.runtimeHooksVersion = APP_VERSION
    log.info "⏱️ Runtime checkpoints scheduled every ${(CHECKPOINT_INTERVAL_MS / 60000L) as Integer} min"
}

/**
 * Confirm the thermostat's current state with the hub and act on it:
 *   - open session unconfirmed for over an hour: close it at its last
 *     confirmation (whatever happened since is unknown)
 *   - thermostat not reachable: no confirmation, nothing else to do
 *   - still running the same way: post a checkpoint
 *   - stopped or switched without the app seeing the event: handle it like
 *     that event, at the time the hub recorded the change
 *   - running with no session (start missed, or closed unconfirmed): start
 *     a new session now
 */
private void _runtimeCheck(def dev, Long nowMs) {
    String k = _rtPrepare(dev, nowMs)
    if (!k) return
    _closeIfUnconfirmed(dev, k, nowMs)

    if (!checkDeviceReachable(dev)) {
        if (_rtSession(k)) log.warn "⚠️ Runtime check: thermostat not reachable — session not confirmed"
        return
    }

    Map session = _rtSession(k)
    Long prevConfirmed = _rtConfirmed(k, session)
    _rtMarkConfirmed(k, nowMs)
    String status = _deviceStatus(dev)

    if (session && session.status == status) {
        _postCheckpoint(dev, k, session, nowMs, true, MIN_CHECKPOINT_SECONDS)
        return
    }

    if (session) {
        // When the change happened: the hub's timestamp on the attribute,
        // else the previous confirmation (never counting unconfirmed time).
        Long changedAt = _statusChangedAt(dev) ?: prevConfirmed
        Long endMs = Math.min(nowMs, Math.max(changedAt, session.reportedUntilMs as Long))
        log.warn "⚠️ Runtime check: thermostat is ${status}, app was tracking ${session.status} — handling the missed change at ${new Date(endMs).toInstant()}"
        _endSession(dev, k, session, endMs, status, true, "missed")
        return
    }

    if (status != "Idle") {
        log.warn "⚠️ Runtime check: thermostat is ${status} with no open session — starting one now"
        _startSession(dev, k, status, nowMs, true, _rtLastStatus(k) ?: "Idle")
    }
}

/**
 * Close an open session whose last confirmation is more than
 * UNCONFIRMED_LIMIT_MS ago, AT that confirmation. Returns true if closed.
 */
private boolean _closeIfUnconfirmed(def dev, String k, Long nowMs) {
    Map session = _rtSession(k)
    if (!session) return false
    Long confirmed = _rtConfirmed(k, session)
    if (nowMs - confirmed <= UNCONFIRMED_LIMIT_MS) return false
    log.warn "⚠️ ${session.status} session not confirmed for ${((nowMs - confirmed) / 60000L) as Integer} min — closing it at the last confirmation (${new Date(confirmed).toInstant()})"
    _endSession(dev, k, session, confirmed, "Idle", checkDeviceReachable(dev), "unconfirmed")
    return true
}

/**
 * Report an open session up to its last confirmation (before an offline
 * event). The confirmation is usually an event whose Telemetry_Update was
 * posted at that instant, and Core skips runtime stamped before events it
 * already processed, so the piece ends on the first whole second AFTER the
 * confirmation (less than a second past it), never at or before it.
 */
private void _flushConfirmedRuntime(def dev, Long nowMs) {
    String k = _rtKey(dev)
    if (!k) return
    Map session = _rtSession(k)
    if (!session) return
    Long fromMs = session.reportedUntilMs as Long
    Long confirmed = _rtConfirmed(k, session)
    if (confirmed <= fromMs) return
    Long toMs = fromMs + ((((confirmed - fromMs) as long).intdiv(1000L) as long) + 1L) * 1000L
    _postCheckpoint(dev, k, session, Math.min(nowMs, toMs), true, 1L)
}

/** Open a session at atMs and post the START Mode_Change. */
private void _startSession(def dev, String k, String status, Long atMs, boolean reachable, String previousStatus) {
    Map next = [status: status, startMs: atMs, reportedUntilMs: atMs]
    if (!_rtReplaceSession(k, null, next)) {
        logDebug "⏭️ Session already started by a concurrent handler"
        return
    }
    _rtSetLastStatus(k, status)
    _rtMarkConfirmed(k, atMs)

    if (!_claimModeChangeSlot(status)) return

    Map payload = buildCoreEventFromDevice(dev, "Mode_Change", null, status, true, reachable, atMs)
    payload.previous_status = previousStatus
    state.sfpLastCorePayload = payload
    _postToCoreWithJwt(payload)
}

/**
 * End the open session at endMs: post the runtime not yet reported, under
 * the status that ran, as a Mode_Change whose equipment_status is
 * newStatus. When newStatus is active (a mode switch) a new session starts
 * where the old one's reported runtime ends.
 *
 * The session is claimed (replaced in atomicState) BEFORE posting, so a
 * concurrent handler can't report the same time again. Runtime is never
 * subject to the Mode_Change dedup window: the old code cleared the session
 * and then let the dedup drop the END, losing the session's runtime.
 */
private void _endSession(def dev, String k, Map session, Long endMs, String newStatus, boolean reachable, String reason) {
    String oldStatus = session.status as String
    Long startMs = session.startMs as Long
    Long fromMs = session.reportedUntilMs as Long
    List pieces = _runtimePieces(fromMs, endMs)
    Map last = pieces ? (pieces.last() as Map) : [fromMs: fromMs, seconds: 0L, toMs: fromMs]
    boolean newActive = (newStatus != "Idle")

    Map next = newActive ? [status: newStatus, startMs: last.toMs, reportedUntilMs: last.toMs] : null
    if (!_rtReplaceSession(k, session, next)) {
        logDebug "⏭️ ${oldStatus} session already ended by a concurrent handler"
        return
    }
    _rtSetLastStatus(k, newStatus)

    List batch = []
    // A long remainder (only after a restart or an upgrade mid-run) is
    // split; all but the last piece are checkpoints of the old status.
    if (pieces.size() > 1) {
        pieces.subList(0, pieces.size() - 1).each { batch << _checkpointEvent(dev, oldStatus, startMs, it as Map, reachable) }
    }
    Map payload = buildCoreEventFromDevice(dev, "Mode_Change", (last.seconds as Long).intValue(), newStatus, newActive, reachable, last.toMs as Long)
    payload.previous_status = oldStatus
    payload.source_event_id = _pieceId(startMs, last.fromMs as Long)
    batch << payload

    Long totalSeconds = (pieces.sum { it.seconds as Long } ?: 0L) as Long
    log.info "⏱️ ${oldStatus} ${reason}: +${totalSeconds}s since last report → ${newStatus}"

    boolean slotFree = _claimModeChangeSlot(newStatus)
    if (!slotFree && totalSeconds == 0L) return   // nothing but a duplicate state change

    state.sfpLastCorePayload = payload
    _postToCoreWithJwt(batch.size() == 1 ? batch[0] : batch)
}

/**
 * Post the open session's runtime since the last report, up to toMs, as
 * CHECKPOINT pieces, if at least minSeconds are unreported.
 */
private void _postCheckpoint(def dev, String k, Map session, Long toMs, boolean reachable, Long minSeconds) {
    List pieces = _runtimePieces(session.reportedUntilMs as Long, toMs)
    Long total = (pieces.sum { it.seconds as Long } ?: 0L) as Long
    if (total < minSeconds) return

    Map next = [status: session.status, startMs: session.startMs, reportedUntilMs: (pieces.last() as Map).toMs]
    if (!_rtReplaceSession(k, session, next)) {
        logDebug "⏭️ Checkpoint skipped: session changed concurrently"
        return
    }
    List batch = pieces.collect { _checkpointEvent(dev, session.status as String, session.startMs as Long, it as Map, reachable) }
    log.info "⏱️ Checkpoint ${session.status}: +${total}s"
    _postToCoreWithJwt(batch.size() == 1 ? batch[0] : batch)
}

/** A CHECKPOINT event for one piece (contract: core-ingest EVENT_SCHEMA.md). */
private Map _checkpointEvent(def dev, String status, Long startMs, Map piece, boolean reachable) {
    Map evt = buildCoreEventFromDevice(dev, "Telemetry_Update", (piece.seconds as Long).intValue(), status, true, reachable, piece.toMs as Long)
    evt.previous_status = status
    evt.runtime_type = "CHECKPOINT"
    evt.source_event_id = _pieceId(startMs, piece.fromMs as Long)
    return evt
}

/**
 * Deterministic id of the runtime piece that starts at fromMs in the
 * session that started at startMs. A retry or gap resend of the same event
 * dedupes in Core, and so does a second report of the same piece by a
 * concurrent handler (checkpoint and END share the scheme for that reason).
 */
private String _pieceId(Long startMs, Long fromMs) {
    return "hubitat-rt:${startMs}:${fromMs}"
}

/**
 * Split fromMs..toMs into contiguous whole-second pieces of at most
 * MAX_PIECE_SECONDS: [fromMs, seconds, toMs]. Each piece ends exactly
 * seconds*1000 after it starts, so consecutive pieces join up in Core; the
 * sub-second remainder stays unreported for the next piece.
 */
private List _runtimePieces(Long fromMs, Long toMs) {
    List pieces = []
    if (fromMs == null || toMs == null || toMs <= fromMs) return pieces
    long remaining = ((toMs - fromMs) as long).intdiv(1000L) as long
    long cursor = fromMs as long
    while (remaining > 0L) {
        long secs = Math.min(remaining, MAX_PIECE_SECONDS as long)
        pieces << [fromMs: cursor, seconds: secs, toMs: cursor + secs * 1000L]
        cursor += secs * 1000L
        remaining -= secs
    }
    return pieces
}

/** Equipment status the hub currently shows, classified like events are. */
private String _deviceStatus(def dev) {
    return classifyState(dev.currentValue("thermostatOperatingState") as String, dev.currentValue("thermostatFanMode") as String, true)
}

/** When the hub last recorded a change to the attributes the status comes from. */
private Long _statusChangedAt(def dev) {
    Long latest = null
    ["thermostatOperatingState", "thermostatFanMode"].each { String attr ->
        try {
            Long t = dev.currentState(attr)?.date?.time as Long
            if (t != null && (latest == null || t > latest)) latest = t
        } catch (Exception e) { /* attribute not supported */ }
    }
    return latest
}

// Same "<user>-<device>" suffix the per-device state keys always used.
private String _rtKey(def dev) {
    String devId = dev?.getId()?.toString()
    return devId ? "${state.sfpUserId}-${devId}".toString() : null
}

private Map _rtSession(String k) {
    if (!k) return null
    Map s = atomicState["rtSession_${k}"] as Map
    if (!s || !s.status || s.startMs == null) return null
    return [status: s.status as String, startMs: s.startMs as Long,
            reportedUntilMs: (s.reportedUntilMs != null ? s.reportedUntilMs : s.startMs) as Long]
}

/**
 * Replace the open session if it is still `expected` (null = none open).
 * Re-reads atomicState right before writing so a concurrent handler that
 * already moved the session on wins and this caller backs off.
 */
private boolean _rtReplaceSession(String k, Map expected, Map next) {
    if (!k) return false
    Map current = _rtSession(k)
    boolean same = (expected == null) ? (current == null) :
        (current != null && current.status == expected.status &&
         (current.startMs as Long) == (expected.startMs as Long) &&
         (current.reportedUntilMs as Long) == (expected.reportedUntilMs as Long))
    if (!same) return false
    if (next) atomicState["rtSession_${k}"] = next
    else atomicState.remove("rtSession_${k}")
    return true
}

/** Drop the open run and its bookkeeping; the next event starts from Idle. */
private void _rtForget(String k) {
    if (!k) return
    if (atomicState["rtSession_${k}"] != null) atomicState.remove("rtSession_${k}")
    if (atomicState["rtConfirmed_${k}"] != null) atomicState.remove("rtConfirmed_${k}")
    if (atomicState["rtLastStatus_${k}"] != null && atomicState["rtLastStatus_${k}"] != "Idle") {
        atomicState["rtLastStatus_${k}"] = "Idle"
    }
}

private String _rtLastStatus(String k) {
    return k ? (atomicState["rtLastStatus_${k}"] as String) : null
}

private void _rtSetLastStatus(String k, String status) {
    if (k) atomicState["rtLastStatus_${k}"] = status
}

/** Last confirmation of the open session: never earlier than what was reported. */
private Long _rtConfirmed(String k, Map session) {
    Long c = k ? (atomicState["rtConfirmed_${k}"] as Long) : null
    Long floor = session ? Math.max(session.startMs as Long, session.reportedUntilMs as Long) : 0L
    return Math.max(c ?: 0L, floor)
}

private void _rtMarkConfirmed(String k, Long atMs) {
    if (!k) return
    Long c = atomicState["rtConfirmed_${k}"] as Long
    if (c == null || atMs > c) atomicState["rtConfirmed_${k}"] = atMs
}

/**
 * Key for the runtime state, migrating a session started by a version
 * before checkpoints (plain state: sessionStart_/wasActive_/
 * lastEquipmentStatus_) on first use. Nothing of that run was reported
 * yet; it counts up to the thermostat's last activity on the hub (its last
 * confirmation), and the first check reports it in pieces.
 */
private String _rtPrepare(def dev, Long nowMs) {
    String k = _rtKey(dev)
    if (!k || atomicState["rtLastStatus_${k}"] != null) return k

    Long legacyStart = state["sessionStart_${k}"] as Long
    boolean legacyActive = (state["wasActive_${k}"] as Boolean) ?: false
    String legacyStatus = state["lastEquipmentStatus_${k}"] as String
    String lastStatus = "Idle"
    if (legacyActive && legacyStart && legacyStatus && legacyStatus != "Idle" && atomicState["rtSession_${k}"] == null) {
        lastStatus = legacyStatus
        Long seen = null
        try { seen = dev.getLastActivity()?.time as Long } catch (Exception e) { /* not available */ }
        Long confirmed = Math.min(nowMs, Math.max(legacyStart, seen ?: legacyStart))
        atomicState["rtSession_${k}"] = [status: legacyStatus, startMs: legacyStart, reportedUntilMs: legacyStart]
        atomicState["rtConfirmed_${k}"] = confirmed
        log.info "⏱️ Took over the ${legacyStatus} session started ${new Date(legacyStart).toInstant()} (last confirmed ${new Date(confirmed).toInstant()})"
    }
    atomicState["rtLastStatus_${k}"] = lastStatus
    ["sessionStart_", "wasActive_", "lastEquipmentStatus_", "lastRuntimePost_"].each { state.remove("${it}${k}".toString()) }
    return k
}

/* ============================== PAYLOAD BUILDER - 8-STATE SYSTEM ============================== */

// atMs: the event time (epoch ms) for timestamp/recorded_at/observed_at,
// default now. A runtime piece is stamped at its END, because Core takes
// the span as timestamp - runtime_seconds .. timestamp.
private Map buildCoreEventFromDevice(def dev, String eventType, Integer runtimeSeconds = null, String equipmentStatus = null, Boolean overrideIsActive = null, Boolean overrideIsReachable = null, Long atMs = null) {
    String userId = state.sfpUserId
    String deviceId = dev.getId().toString()
    String label = dev.label ?: dev.displayName ?: dev.name
    String manufacturer = dev.getDataValue("manufacturer") ?: "Hubitat"
    String model = dev.getDataValue("model") ?: "Unknown Model"
    String modelNumber = dev.deviceNetworkId ?: "Unknown"
    String op = dev.currentThermostatOperatingState
    String fanMode = dev.currentThermostatFanMode
    String thermostatMode = dev.currentThermostatMode
    Double temp = dev.currentTemperature
    Double heat = dev.currentHeatingSetpoint
    Double cool = dev.currentCoolingSetpoint
    Double humidity = dev.currentHumidity
    def payloadRaw = [
        version: APP_VERSION,
        temperature: temp,
        humidity: humidity,
        thermostatMode: thermostatMode,
        thermostatOperatingState: op,
        thermostatFanMode: fanMode,
        heatingSetpoint: heat,
        coolingSetpoint: cool,
        thermostatSetpoint: dev.currentThermostatSetpoint,
        supportedThermostatModes: dev.supportedThermostatModes?.toString(),
        supportedThermostatFanModes: dev.supportedThermostatFanModes?.toString()
    ]

    // Default to true (if we're sending an event, we have data from the device)
    // Allow override for health check scenarios
    boolean isReachable = (overrideIsReachable != null) ? overrideIsReachable : true

    String ts = new Date((atMs != null ? atMs : now()) as Long).toInstant().toString()

    // Use 8-state equipment status
	String finalEquipStatus = equipmentStatus ?: "Idle"
	Boolean finalIsActive = (overrideIsActive != null) ? overrideIsActive : (finalEquipStatus != "Idle")

    // Map 8-state system to boolean flags
    boolean isCooling = (finalEquipStatus == "Cooling_Fan" || finalEquipStatus == "Cooling")
    boolean isHeating = (finalEquipStatus == "Heating_Fan" || finalEquipStatus == "Heating" ||
                        finalEquipStatus == "AuxHeat_Fan" || finalEquipStatus == "AuxHeat")
    boolean isFanOnly = (finalEquipStatus == "Fan_only")

    return [
        device_id: state.sfpHvacId,
        workspace_id: userId,
        user_id: userId,
        device_name: label,
        manufacturer: manufacturer,
        model: model,
        model_number: modelNumber,
        device_type: "thermostat",
        source: "hubitat",
        source_vendor: "hubitat",
        connection_source: "hubitat",
        frontend_id: state.sfpHvacId,
        firmware_version: dev.getDataValue("firmwareVersion"),
        serial_number: dev.getDataValue("serialNumber"),
        timezone: location?.timeZone?.ID ?: "UTC",
        
        // Use 8-state boolean flags
        last_mode: thermostatMode,
        thermostat_mode: thermostatMode,
        thermostatOperatingState: op,
        thermostatFanMode: fanMode,
        last_is_cooling: isCooling,
        last_is_heating: isHeating,
        last_is_fan_only: isFanOnly,
        last_equipment_status: finalEquipStatus,  // Use 8-state value
        is_reachable: isReachable,
        
        last_temperature: temp,
        temperature_f: temp,
        humidity: humidity,
        last_humidity: humidity,
        last_heat_setpoint: heat,
        heat_setpoint_f: heat,
        last_cool_setpoint: cool,
        cool_setpoint_f: cool,
        
        event_type: eventType,
        equipment_status: finalEquipStatus,  // Use 8-state value
        is_active: finalIsActive,
        runtime_seconds: runtimeSeconds,
        // sequence_number is reserved in _postToCoreWithJwt, AFTER the
        // dedup check (_claimModeChangeSlot) has passed, so duplicate
        // events that get blocked never consume a sequence number.
        timestamp: ts,
        recorded_at: ts,
        observed_at: ts,
        payload_raw: payloadRaw
    ]
}

/* ============================== CORE POST / TOKEN ============================== */

/**
 * Public entrypoint for posting events to Core.
 *
 * Ports the bridge-core delivery semantics (sequence number + outbound log
 * BEFORE the POST, retry transports, never resend rejections):
 *   - Reserve a sequence number per event (reserveSequenceNumber: seeded
 *     with epoch ms, monotonic per device, in atomicState)
 *   - Buffer each event into state.eventBuffer for gap backfill
 *     (the ONLY place that calls addToEventBuffer in the fresh path)
 *   - Write the batch to the outbox (atomicState, persisted immediately
 *     and across reboots) BEFORE the POST, so a hub that dies or reboots
 *     mid-send retries it from the outbox instead of losing it. Plain
 *     state (the event buffer) is only saved when the handler returns.
 *   - No valid core_token: keep the batch in the outbox for drainOutbox,
 *     which refreshes the token, instead of dropping it
 *   - Call _doCorePost for the actual HTTP work
 *   - On "ok": remove it from the outbox, handle gaps, schedule a
 *     piggyback outbox drain
 *   - On "permanent": remove it, log, bump dropped counter, return false
 *   - On "transient": leave it in the outbox for retry, return false
 *
 * Returns true only if the POST actually succeeded. A queued transient
 * failure returns false so callers can still reason about
 * "did this event reach Core right now" vs. "is it queued."
 */
private boolean _postToCoreWithJwt(Object body) {
    if (enableDebugLogging) log.debug "🚀 _postToCoreWithJwt called"
    if (_statusOnly()) {
        // The chosen thermostat reports through its own connection; sending
        // this hub's runtime for it would count the same runs twice.
        if (enableDebugLogging) log.debug "Status only (${state.sfpHvacName}): runtime not sent"
        return true
    }

    List batch = (body instanceof List) ? (body as List) : [body]

    // An event with no device_id can't be stored by Core (it answers 200 and
    // skips it), so sending one only burns a sequence number and an outbox
    // slot. Callers check for a chosen thermostat first; this catches any
    // path that doesn't.
    List unaddressed = batch.findAll { !((it as Map).device_id) }
    if (unaddressed) {
        log.warn "⚠️ Not sending ${unaddressed.size()} event(s) with no SmartFilterPro thermostat chosen"
        batch = batch - unaddressed
        if (!batch) return false
    }

    // Reserve sequence numbers ONLY for events we're actually posting.
    // By this point the dedup check (_claimModeChangeSlot) in handleEvent
    // has already passed, so blocked duplicate events never consume a
    // sequence number. Reserved here (before buffering) because both the
    // event buffer and Core dedup key on sequence_number.
    batch.each { evt ->
        Map event = evt as Map
        if (!event.sequence_number) {
            event.sequence_number = reserveSequenceNumber((event.device_id ?: state.sfpHvacId) as String)
        }
    }

    // Buffer events on the fresh path only. Outbox drain retries
    // call _doCorePost directly and skip buffering, so this is the
    // sole entry point into addToEventBuffer.
    batch.each { addToEventBuffer(it as Map) }

    // Outbound log before the POST. Retried no sooner than the first
    // backoff step, so the drain doesn't race this attempt.
    boolean queued = enqueueOutbox(batch, "in_flight")

    if (!_ensureCoreTokenValid()) {
        log.warn "❌ No valid core_token available; ${queued ? 'kept ' + batch.size() + ' event(s) in the outbox for retry' : 'outbox full, event(s) dropped'}"
        if (!queued) bumpOutboxDroppedCount()
        return false
    }

    if (enableDebugLogging) {
        log.debug "📤 POST to Core: ${coreIngestUrl()}"
        log.debug "📤 Body (${batch.size()} events):"
        batch.each { evt ->
            log.debug "   → device_id: ${evt.device_id}, event_type: ${evt.event_type}, equipment_status: ${evt.equipment_status}, is_reachable: ${evt.is_reachable}, sequence=${evt.sequence_number}, runtime=${evt.runtime_seconds}"
        }
    }

    Map result = _doCorePost(batch, false)

    if (result.kind == "ok") {
        removeFromOutbox(batch)
        log.info "✅ Core POST OK (${result.status}) — ${batch.size()} event(s)"
        try {
            if (result.data?.gaps) {
                logDebug "⚠️ Core detected ${result.data.gaps.size()} gap(s)"
                handleGapResponse(result.data.gaps as List)
            }
        } catch (Exception ge) {
            logDebug "Could not parse gap response: ${ge.message}"
        }
        // Piggyback drain via runIn(0) instead of a direct call so we
        // yield to Hubitat's scheduler. Prevents re-entrancy (drain
        // can't call back into _postToCoreWithJwt while we're still
        // inside the current handler's HTTP callback) and gives the
        // drain its own try/catch envelope.
        if (atomicState.outbox && (atomicState.outbox as List).size() > 0) {
            runIn(0, "drainOutbox")
        }
        return true
    }

    if (result.kind == "permanent") {
        removeFromOutbox(batch)
        log.error "❌ Core permanent error (${result.reason}) — dropping ${batch.size()} event(s): ${result.error}"
        bumpOutboxDroppedCount()
        return false
    }

    // Transient: already in the outbox, retried by drainOutbox.
    log.warn "⚠️ Core transient error (${result.reason}) — ${queued ? 'left ' + batch.size() + ' event(s) in the outbox for retry' : 'outbox full, event(s) dropped'}"
    if (!queued) bumpOutboxDroppedCount()
    return false
}

/**
 * Pure HTTP POST to Core. No side effects on buffer, outbox, or
 * sequence counter. Handles its own 401-refresh internally, bounded
 * to a single recursion via the isRetry flag.
 *
 * Result shape (matched on .kind as an exact string literal):
 *   [kind: "ok",        status: Integer, data: Object]
 *   [kind: "permanent", reason: String,  error: String]
 *   [kind: "transient", reason: String,  error: String]
 */
private Map _doCorePost(List batch, boolean isRetry) {
    String token = state.sfpCoreToken ?: ""
    Integer timeoutSec = (settings.httpTimeout ?: DEFAULT_HTTP_TIMEOUT) as Integer

    if (isRetry) log.info "🔄 RETRY: Attempting Core post with refreshed token..."

    Map params = [
        uri: coreIngestUrl(),
        contentType: "application/json",
        requestContentType: "application/json",
        timeout: timeoutSec,
        headers: [ Authorization: "Bearer ${token}" ],
        body: batch
    ]

    try {
        int status = 0
        def respData = null
        httpPost(params) { resp ->
            status = resp.status
            respData = resp.data
            if (enableDebugLogging) {
                log.debug "📥 Core response status: ${resp.status}"
                log.debug "📥 Core response data: ${resp.data}"
            }
        }
        if (status >= 200 && status < 300) {
            if (isRetry) log.info "✅ RETRY SUCCESSFUL!"
            return [kind: "ok", status: status, data: respData]
        }
        // Some Core 401s arrive HERE — delivered to the success closure
        // instead of being thrown ("soft 401"). Without this branch an
        // expired JWT falls through to "transient" and gets retried via
        // the outbox forever with the same dead token, never refreshing.
        // Mirror the catch-block refresh path, keyed on the status code.
        if (status == 401 && !isRetry) {
            log.warn "⚠️ Core 401 (no throw) — refreshing token and retrying"
            if (_issueCoreTokenOrLog()) {
                return _doCorePost(batch, true)
            }
            // Couldn't get a new token (Bubble down, network): the payload
            // isn't wrong, so keep it for retry instead of dropping it.
            return [kind: "transient", reason: "401_refresh_failed", error: "status=401"]
        }
        // Other non-2xx that somehow didn't throw. Treat as transient so
        // the outbox retries — if it's actually a permanent client
        // error, the next attempt will throw and reclassify.
        log.warn "⚠️ Core returned non-2xx without throwing: ${status}"
        return [kind: "transient", reason: "non_2xx_${status}", error: "status=${status}"]
    } catch (Exception e) {
        String errMsg = e.toString()
        // Prefer the real HTTP status when the exception exposes it
        // (Hubitat's HttpResponseException does), then fall back to
        // matching the message/body — some 401s surface only the body
        // text ("invalid_token" / "Access token expired") with no code.
        Integer exStatus = null
        try {
            if (e.respondsTo("getStatusCode")) exStatus = e.getStatusCode() as Integer
        } catch (ignored) { /* sandbox / no such method */ }
        String lower = errMsg.toLowerCase()
        boolean is401 = (exStatus == 401) ||
                        errMsg.contains("401") ||
                        lower.contains("unauthorized") ||
                        lower.contains("invalid_token") ||
                        lower.contains("access token expired")
        boolean is4xx = _isHttpClientError(errMsg)

        if (is401 && !isRetry) {
            log.warn "⚠️ Core 401 — refreshing token and retrying"
            if (_issueCoreTokenOrLog()) {
                return _doCorePost(batch, true)
            }
            return [kind: "transient", reason: "401_refresh_failed", error: errMsg]
        }

        if (is4xx) {
            log.error "❌ Core 4xx: ${errMsg}"
            return [kind: "permanent", reason: "4xx", error: errMsg]
        }

        log.error "❌ Core post exception: ${e.message}"
        return [kind: "transient", reason: "exception_${e.class.simpleName}", error: errMsg]
    }
}

/**
 * Normalize an epoch timestamp to SECONDS.
 *
 * Bubble may return expires_at in either seconds or milliseconds.
 * _ensureCoreTokenValid compares state.sfpCoreTokenExp against
 * now()/1000 (seconds), so a milliseconds value would make the token
 * look valid for centuries and silently disable proactive refresh
 * (the app would only ever refresh reactively via 401s). Anything
 * above 10,000,000,000 (~year 2286 as seconds) can only be
 * milliseconds, so divide it down.
 */
private Long _normalizeEpochSeconds(val) {
    if (val == null) return null
    Long l = val as Long
    return (l > 10000000000L) ? ((l / 1000L) as Long) : l
}

private boolean _ensureCoreTokenValid() {
    Long exp = (state.sfpCoreTokenExp as Long)
    Long nowSec = (now() / 1000L) as Long

    if (state.sfpCoreToken && exp && nowSec < (exp - TOKEN_SKEW_SECONDS)) {
        if (enableDebugLogging) 
            log.debug "✅ Core token valid (expires in ${exp - nowSec}s)"
        return true
    }

    if (enableDebugLogging)
        log.debug "🔄 Core token expired, requesting new one..."

    return _issueCoreTokenOrLog()
}

private boolean _issueCoreTokenOrLog(boolean isRetry = false) {
    String at = (state.sfpAccessToken ?: "")
    if (!at) {
        log.warn "❌ Cannot issue core token — no Bubble access_token"
        return false
    }

    // Bubble already refused this hub's sign-in: don't ask again on every
    // queued event, only every AUTH_RETRY_INTERVAL_MS (it still recovers on
    // its own if the problem was on Bubble's side). Signing in again clears it.
    if (!isRetry && state.sfpAuthBrokenSince) {
        Long last = (state.sfpAuthLastAttemptMs ?: 0L) as Long
        if (now() - last < AUTH_RETRY_INTERVAL_MS) {
            if (enableDebugLogging) log.debug "⏸️ Sign-in expired; next token attempt in ${((AUTH_RETRY_INTERVAL_MS - (now() - last)) / 60000L) as Long} min"
            return false
        }
    }
    state.sfpAuthLastAttemptMs = now()

    try {
        log.info "🔄 Requesting new core_token from Bubble..."

        Map respMap
        httpPost([
            uri: bubbleUrl("issue_core_token_hub"),
            contentType: "application/json",
            requestContentType: "application/json",
            headers: [ Authorization: "Bearer ${at}" ],
            body: [ user_id: state.sfpUserId ],
            timeout: (settings.httpTimeout ?: DEFAULT_HTTP_TIMEOUT)
        ]) { resp -> respMap = resp.data }

        Map body = _bubbleBody(respMap)

        String core = (body?.core_token ?: body?.token ?: "").toString()
        Long exp = _normalizeEpochSeconds(body?.core_token_exp ?: body?.exp ?: body?.expires_at)

        if (core) {
            state.sfpCoreToken = core
            state.sfpCoreTokenExp = exp
            _clearAuthBroken("core token issued")
            log.info "✅ Core token refreshed (exp: ${exp})"
            return true
        }

        // Soft 401: Bubble rejected our access_token in the response body
        // (status:401 / invalid_token) rather than throwing, so the catch
        // block below never runs. Mirror its self-heal path here — refresh
        // the access_token once and re-issue. Without this an expired
        // access_token never recovers and events are dropped until a manual
        // re-link, even though the refresh_token is sitting right there.
        Map authCheck = _bubbleResult(body)
        if (authCheck.authError && !isRetry && _refreshBubbleAccessToken()) {
            return _issueCoreTokenOrLog(true)
        }

        log.error "❌ Core token response missing token: ${body}"
        return false
    } catch (Exception e) {
        String msg = e.toString()
        String lower = msg.toLowerCase()
        boolean authFail = msg.contains("401") || lower.contains("unauthorized") ||
                           lower.contains("invalid_token") || lower.contains("access token expired")
        // Bubble rejected our access_token itself. Try the stored
        // refresh_token once, then re-issue. Without this an expired
        // access_token never self-heals — it's not refreshed anywhere
        // else — and the device goes silent until a manual re-link.
        if (authFail && !isRetry && _refreshBubbleAccessToken()) {
            return _issueCoreTokenOrLog(true)
        }
        log.error "❌ Failed to issue core token: ${e.message}"
        return false
    }
}

/**
 * Exchange the stored refresh_token for a fresh access_token (and, if
 * Bubble returns them, a rotated refresh_token / core_token). Called
 * when Bubble rejects the current access_token as expired/invalid.
 * Returns true only if a new access_token was obtained.
 *
 * Assumes the hubitat_refresh_token workflow accepts
 * { user_id, refresh_token } and returns at least an access_token.
 * Parsing is defensive about field names to tolerate minor contract
 * differences; a mismatch just logs and returns false (no worse than
 * the prior silent-failure behaviour).
 */
private boolean _refreshBubbleAccessToken() {
    String rt = (state.sfpRefreshToken ?: "")
    if (!rt) {
        log.warn "❌ Cannot refresh — no Bubble refresh_token stored (re-link required)"
        _markAuthBroken("no refresh token stored")
        return false
    }

    try {
        log.info "🔄 Refreshing Bubble access_token via refresh_token..."

        Map respMap
        httpPost([
            uri: bubbleUrl("hubitat_refresh_token"),
            contentType: "application/json",
            requestContentType: "application/json",
            body: [ user_id: state.sfpUserId, refresh_token: rt ],
            timeout: (settings.httpTimeout ?: DEFAULT_HTTP_TIMEOUT)
        ]) { resp -> respMap = resp.data }

        Map body = _bubbleBody(respMap)
        String newAccess = (body?.access_token ?: body?.token ?: "").toString()
        if (!newAccess) {
            log.error "❌ Refresh response missing access_token: ${body}"
            // Bubble answered and said no (soft 401 / invalid_token): the
            // refresh token is dead and only signing in again fixes it.
            if (_bubbleResult(body).authError) _markAuthBroken("refresh token rejected")
            return false
        }

        state.sfpAccessToken = newAccess
        // Bubble may rotate the refresh token; keep the newest if present.
        if (body?.refresh_token) state.sfpRefreshToken = body.refresh_token
        // Some refresh flows also hand back a fresh core_token.
        if (body?.core_token) {
            state.sfpCoreToken = body.core_token
            if (body?.expires_at) state.sfpCoreTokenExp = _normalizeEpochSeconds(body.expires_at)
        }
        log.info "✅ Bubble access_token refreshed"
        return true
    } catch (Exception e) {
        String lower = e.toString().toLowerCase()
        if (lower.contains("401") || lower.contains("invalid_token") || lower.contains("unauthorized")) {
            _markAuthBroken("refresh token rejected")
        }
        log.error "❌ Failed to refresh Bubble access_token: ${e.message} (re-link may be required)"
        return false
    }
}

/**
 * Bubble refused the hub's sign-in (refresh token rejected or missing).
 * Recorded so the app page stops saying "Linked" and token attempts back
 * off; on the first failure, the user's notification devices are told.
 * A network error is NOT a reason: only an answer from Bubble saying no.
 */
private void _markAuthBroken(String reason) {
    if (state.sfpAuthBrokenSince) return
    state.sfpAuthBrokenSince = now()
    state.sfpAuthBrokenReason = reason
    log.error "🔒 SmartFilterPro sign-in expired (${reason}). Runtime is queued but not delivered until you sign in again from the app page."
    _notifyUser("SmartFilterPro: this hub's sign-in has expired, so runtime is not being recorded. Open the SmartFilterPro app on your hub and choose Sign In Again.")
}

private void _clearAuthBroken(String why) {
    if (!state.sfpAuthBrokenSince) return
    state.remove("sfpAuthBrokenSince")
    state.remove("sfpAuthBrokenReason")
    state.remove("sfpAuthLastAttemptMs")
    log.info "🔓 SmartFilterPro sign-in working again (${why})"
}

/* ============================== BUBBLE STATUS POLLING ============================== */

def pollBubbleStatus(boolean isRetry = false) {
    if (!state.sfpAccessToken || !state.sfpHvacId) {
        if (enableDebugLogging) log.debug "⏭️ Skipping status poll (not linked)"
        return
    }

    try {
        if (enableDebugLogging) log.debug "📡 Polling Bubble status…"

        Map respMap
        httpPost([
            uri: bubbleUrl("hubitat_therm_status"),
            contentType: "application/json",
            requestContentType: "application/json",
            headers: [ Authorization: "Bearer ${state.sfpAccessToken}" ],
            body: [ hvac_id: state.sfpHvacId ],
            timeout: (settings.httpTimeout ?: DEFAULT_HTTP_TIMEOUT)
        ]) { resp -> respMap = resp.data }

        Map body = _bubbleBody(respMap)

        // Bubble returns HTTP 200 even on failure, wrapping the real error
        // inside the body, e.g.
        //   { status:"success", response:{ Body:"...invalid_token...", status:401 } }
        // and an unresolved request can also come back as an empty
        // response:{}. Detect both so we never overwrite a good tile with
        // nulls — the cause of the intermittent "blank status".
        Map result = _bubbleResult(body)
        boolean hasPayload = (body?.filterHealth != null) || (body?.deviceName != null)

        if (result.error || !hasPayload) {
            log.warn "⚠️ Status poll returned no valid payload (innerStatus=${result.status}); keeping last known status. Detail: ${body?.Body ?: body}"
            // A wrapped auth error means an expired access_token OR an
            // hvac_id not tied to it. Refresh once and retry; if the id is
            // the problem this still fails and we keep the previous status.
            if (!isRetry && result.authError && _refreshBubbleAccessToken()) {
                pollBubbleStatus(true)
            }
            return
        }

        // Valid payload from here on.
        state.sfpLastStatus = body

        // Update HVAC name if it changed in Bubble
        if (body.deviceName && body.deviceName != state.sfpHvacName) {
            log.info "📝 HVAC name updated: '${state.sfpHvacName}' → '${body.deviceName}'"
            state.sfpHvacName = body.deviceName
        }
        // Reconcile child device labels every poll. setLabel is guarded
        // to a no-op when already correct, so this self-heals any label
        // (e.g. the reset button) that drifted from the current name.
        updateChildDeviceLabels()

        if (enableDebugLogging) {
            log.debug "✅ Bubble status: filterHealth=${body.filterHealth}%, minutesActive=${body.minutesActive}"
        }

        // Update child status device if it exists
        updateStatusDevice(body)

    } catch (Exception e) {
        log.error "❌ Bubble status poll failed: ${e.message}"
    }
}

/* ============================== VERSION CHECK ============================== */

/**
 * Check GitHub for a newer version of the app.
 * Fetches packageManifest.json and compares version to APP_VERSION.
 * Stores result in state.updateAvailable and state.latestVersion.
 */
def checkForUpdate() {
    try {
        logDebug "🔍 Checking for app updates..."

        httpGet([uri: VERSION_CHECK_URL, timeout: 15]) { resp ->
            if (resp.status == 200) {
                def manifest = new groovy.json.JsonSlurper().parseText(resp.data.text)
                String latestVersion = manifest?.version

                if (latestVersion && isNewerVersion(latestVersion, APP_VERSION)) {
                    state.updateAvailable = true
                    state.latestVersion = latestVersion
                    log.info "🆕 Update available: ${APP_VERSION} → ${latestVersion}"
                    // Push once per new version so the daily check doesn't
                    // re-notify for a version the user has already been told about.
                    if (state.notifiedVersion != latestVersion) {
                        sendUpdateNotification(latestVersion)
                        state.notifiedVersion = latestVersion
                    }
                } else {
                    state.updateAvailable = false
                    state.latestVersion = APP_VERSION
                    // Clear so a future update re-arms the notification.
                    state.notifiedVersion = null
                    logDebug "✅ App is up to date (${APP_VERSION})"
                }
            }
        }
    } catch (Exception e) {
        logDebug "Could not check for updates: ${e.message}"
        // Don't clear update state on failure - keep previous result
    }
}

/**
 * Push a "new version available" notification through the user-selected
 * notification device(s) (Hubitat mobile app, Pushover, SMS, etc.).
 * No-op when the user hasn't picked any notification devices.
 */
private void sendUpdateNotification(String latestVersion) {
    _notifyUser("SmartFilterPro: version ${latestVersion} is available (you have ${APP_VERSION}). Update via Hubitat Package Manager.")
}

/** Push a message through the user-selected notification device(s); no-op when none are picked. */
private void _notifyUser(String msg) {
    def devices = settings.updateNotifyDevices
    if (!devices) {
        if (enableDebugLogging) log.debug "No notification devices configured; skipping push"
        return
    }
    devices.each { d ->
        try {
            d.deviceNotification(msg)
            log.info "🔔 Sent notification to ${d.displayName}"
        } catch (Exception e) {
            log.warn "Could not send notification to ${d?.displayName}: ${e.message}"
        }
    }
}

/**
 * Compare semantic versions (e.g. "1.1.0" > "1.0.0").
 * Returns true if remoteVersion is newer than localVersion.
 */
private boolean isNewerVersion(String remoteVersion, String localVersion) {
    try {
        def remote = remoteVersion.tokenize('.').collect { it as Integer }
        def local = localVersion.tokenize('.').collect { it as Integer }

        for (int i = 0; i < Math.max(remote.size(), local.size()); i++) {
            int r = i < remote.size() ? remote[i] : 0
            int l = i < local.size() ? local[i] : 0
            if (r > l) return true
            if (r < l) return false
        }
        return false
    } catch (Exception e) {
        return false
    }
}

private void updateChildDeviceLabels() {
    def statusDev = getStatusDevice()
    if (statusDev) {
        String newLabel = "SmartFilterPro Status${state.sfpHvacName ? ' - ' + state.sfpHvacName : ''}"
        if (statusDev.label != newLabel) {
            statusDev.setLabel(newLabel)
            log.info "📝 Updated status device label: ${newLabel}"
        }
    }

    def resetDev = getResetDevice()
    if (resetDev) {
        String newLabel = "SmartFilterPro Reset${state.sfpHvacName ? ' - ' + state.sfpHvacName : ''}"
        if (resetDev.label != newLabel) {
            resetDev.setLabel(newLabel)
            log.info "📝 Updated reset button label: ${newLabel}"
        }
    }
}

/* ============================== STATUS DEVICE MANAGEMENT ============================== */

private def getStatusDevice() {
    String dni = "sfp-status-${app.id}"
    return getChildDevice(dni)
}

def createStatusDevice() {
    String dni = "sfp-status-${app.id}"
    def existing = getChildDevice(dni)

    if (existing) {
        log.info "📊 Status device already exists: ${existing.displayName}"
        return existing
    }

    try {
        String label = "SmartFilterPro Status${state.sfpHvacName ? ' - ' + state.sfpHvacName : ''}"
        def device = addChildDevice("smartfilterpro", "SmartFilterPro Status Sensor", dni, [
            label: label,
            isComponent: false
        ])
        log.info "✅ Created status device: ${label}"

        // Immediately update with current status if available
        if (state.sfpLastStatus) {
            updateStatusDevice(state.sfpLastStatus)
        }

        return device
    } catch (Exception e) {
        log.error "❌ Failed to create status device: ${e.message}"
        return null
    }
}

def deleteStatusDevice() {
    String dni = "sfp-status-${app.id}"
    def existing = getChildDevice(dni)

    if (existing) {
        try {
            deleteChildDevice(dni)
            log.info "🗑️ Deleted status device"
            return true
        } catch (Exception e) {
            log.error "❌ Failed to delete status device: ${e.message}"
            return false
        }
    }
    return true
}

private void updateStatusDevice(Map status) {
    def device = getStatusDevice()
    if (device && status) {
        device.updateStatus(status)
        if (enableDebugLogging) log.debug "📊 Updated status device with: filterHealth=${status.filterHealth}, minutesActive=${status.minutesActive}"
    }
}

/* ============================== RESET BUTTON DEVICE MANAGEMENT ============================== */

private def getResetDevice() {
    String dni = "sfp-reset-${app.id}"
    return getChildDevice(dni)
}

def createResetDevice() {
    String dni = "sfp-reset-${app.id}"
    def existing = getChildDevice(dni)

    if (existing) {
        log.info "🔄 Reset button already exists: ${existing.displayName}"
        return existing
    }

    try {
        String label = "SmartFilterPro Reset${state.sfpHvacName ? ' - ' + state.sfpHvacName : ''}"
        def device = addChildDevice("smartfilterpro", "SmartFilterPro Reset Button", dni, [
            label: label,
            isComponent: false
        ])
        log.info "✅ Created reset button: ${label}"
        return device
    } catch (Exception e) {
        log.error "❌ Failed to create reset button: ${e.message}"
        return null
    }
}

def deleteResetDevice() {
    String dni = "sfp-reset-${app.id}"
    def existing = getChildDevice(dni)

    if (existing) {
        try {
            deleteChildDevice(dni)
            log.info "🗑️ Deleted reset button"
            return true
        } catch (Exception e) {
            log.error "❌ Failed to delete reset button: ${e.message}"
            return false
        }
    }
    return true
}

/* ============================== SEQUENCE NUMBER HELPERS ============================== */

/**
 * Reserve and advance the sequence number for a given device.
 *
 * Counter is persisted in atomicState.lastSequenceByDevice, a map
 * keyed by device_id so the counter is scoped to the
 * (device_id, source_vendor) tuple Core uses as its dedup key:
 * partial unique index on
 *   (device_id, source_vendor, payload_raw->>'sequence_number')
 * (core-ingest migration 024). A single shared counter would
 * collide as soon as a second device went through this SmartApp.
 *
 * Using atomicState (not plain state) means concurrent event handlers
 * see each other's writes immediately — plain state is only flushed
 * at handler return, which would otherwise allow two concurrent
 * handlers to peek the same value and post two events under the same
 * sequence_number. See _claimModeChangeSlot for the same pattern
 * applied to mode-change dedup.
 *
 * Persistence & bootstrap:
 *   Both state and atomicState survive hub reboots, SmartApp restarts,
 *   code updates via the Hubitat IDE, and crashes. That's the right
 *   place for a counter Core relies on being monotonic across all time.
 *
 *   On the very first call for a device after this code ships — or
 *   after the counter was somehow wiped — we MUST NOT reset to 0.
 *   Core enforces a unique index on
 *   (device_id, source_vendor, sequence_number), so a counter that
 *   rolls back causes Core to silently drop every event until the
 *   counter climbs back above its previous high-water mark. The
 *   canonical production failure: Core had last_sequence_number=5219,
 *   the SmartApp restarted and started posting at sequence_number=7,
 *   every post returned "Inserted 0 events" and the dashboard went
 *   quiet for hours. See smartfilterpro/core-ingest#217 for the
 *   observability-only 🔄 [sequence-reset] warning Core added for
 *   this; Core can't fix it itself without mutating dedup semantics.
 *
 *   To guarantee we leap above any prior high-water mark, the
 *   bootstrap seed is now() — Hubitat's current epoch time in
 *   milliseconds. That's orders of magnitude larger than any integer
 *   counter the previous implementation could have produced (Core's
 *   last_sequence_number for existing devices is a small integer
 *   like 5219, whereas now() is ~1.8e12), so the first event
 *   post-upgrade lands well above the largest
 *   (device_id, 'hubitat', sequence_number) row already in Core.
 *   Subsequent events increment by exactly 1 so Core's gap-detection
 *   (handleGapResponse → getEventsFromBuffer) continues to see a
 *   dense, contiguous tail and doesn't explode the backfill set.
 *
 *   A legacy migration floor is also applied: if the old single-counter
 *   atomicState.sequenceNumber (or even older state.sequenceNumber) is
 *   present from a previous version, we advance past it as well so we
 *   never go backwards. The old keys are then cleared so this branch
 *   is a one-time migration.
 *
 * Concurrency: this is not a true compare-and-swap (Hubitat doesn't
 * expose one), so there's a microsecond-wide TOCTOU window. That's
 * vastly narrower than the handler-lifetime window that existed
 * before and is effectively impossible to hit at Hubitat event rates.
 */
private Long reserveSequenceNumber(String deviceId) {
    // Fallback key. device_id should always be present (state.sfpHvacId),
    // but if it isn't we still want to produce a monotonic sequence
    // without crashing the event path.
    String key = (deviceId ?: "_unknown")

    // Rebuild the map rather than mutating in place. Hubitat's
    // atomicState has returned both live references and snapshots
    // across versions; an explicit put-and-reassign is the only
    // unambiguous write.
    Map counters = [:]
    Map existing = (atomicState.lastSequenceByDevice as Map)
    if (existing != null) counters.putAll(existing)

    Long current = counters[key] as Long

    Long reserved
    if (current == null) {
        // First call for this device since (re)initialization.
        // Bootstrap above:
        //   - any legacy single-counter (older versions of this app
        //     stored the counter in atomicState.sequenceNumber or
        //     state.sequenceNumber), so upgrades don't go backwards.
        //   - now() in epoch milliseconds, which guarantees we leap
        //     above any small-integer high-water mark Core already
        //     has for this device — the real fix for the reset bug.
        Long legacyAtomic = (atomicState.sequenceNumber as Long) ?: 0L
        Long legacyState  = (state.sequenceNumber as Long) ?: 0L
        Long legacyFloor  = Math.max(legacyAtomic, legacyState)
        Long nowFloor     = now() as Long
        reserved = Math.max(nowFloor, legacyFloor + 1L)

        log.info "📊 Bootstrapping sequence counter for device=${key} at ${reserved} (now=${nowFloor}, legacyFloor=${legacyFloor})"

        // One-time cleanup of legacy single-counter keys. Safe because
        // we've already folded their values into the floor above.
        if (atomicState.sequenceNumber != null) {
            log.info "📊 Clearing legacy atomicState.sequenceNumber=${atomicState.sequenceNumber}"
            atomicState.remove("sequenceNumber")
        }
        if (state.sequenceNumber != null) {
            log.info "📊 Clearing legacy state.sequenceNumber=${state.sequenceNumber}"
            state.remove("sequenceNumber")
        }
    } else {
        reserved = current + 1L
    }

    counters[key] = reserved
    atomicState.lastSequenceByDevice = counters
    return reserved
}

/* ============================== EVENT BUFFER HELPERS ============================== */

/**
 * Debug logging helper
 */
private void logDebug(String msg) {
    if (enableDebugLogging) log.debug msg
}

/**
 * Add event to buffer (keep last 200).
 *
 * After the outbox refactor, _postToCoreWithJwt is the sole caller
 * of this function on the fresh path, and drainOutbox deliberately
 * bypasses it on retries. The sequence_number guard below is a
 * defense-in-depth check: if anything ever re-enters this function
 * with an event whose sequence is already buffered, we skip the
 * duplicate so "buffer depth" stays a meaningful metric.
 */
private void addToEventBuffer(Map event) {
    if (state.eventBuffer == null) {
        state.eventBuffer = []
    }

    def seq = event?.sequence_number
    Long seqLong = (seq != null) ? (seq as Long) : null
    if (seqLong != null && state.eventBuffer.any { (it?.event?.sequence_number as Long) == seqLong }) {
        logDebug "📦 Skipping duplicate buffer entry for sequence ${seqLong}"
        return
    }

    def bufferedEvent = [
        event: event,
        buffered_at: now()
    ]

    state.eventBuffer.add(bufferedEvent)

    // Keep only last 200 events
    if (state.eventBuffer.size() > 200) {
        state.eventBuffer = state.eventBuffer.drop(state.eventBuffer.size() - 200)
    }

    logDebug "📦 Buffered event (sequence ${event.sequence_number}), buffer size: ${state.eventBuffer.size()}"
}

/**
 * Retrieve events from buffer by sequence numbers
 */
private List getEventsFromBuffer(List sequences) {
    if (state.eventBuffer == null || sequences == null || sequences.isEmpty()) {
        return []
    }

    // Coerce to Long throughout — sequence numbers are now bootstrapped
    // at now() (epoch ms), which overflows Integer.
    def seqSet = sequences.collect { it as Long } as Set
    def found = []

    state.eventBuffer.each { buffered ->
        def seq = buffered.event?.sequence_number
        if (seq != null && seqSet.contains(seq as Long)) {
            found.add(buffered.event)
        }
    }

    return found
}

/**
 * Handle gaps reported by Core - resend missing events
 */
private void handleGapResponse(List gaps) {
    gaps.each { gap ->
        def deviceId = gap.device_id
        def missingSeqs = gap.missing_sequences

        logDebug "🔍 Core reports gap for ${deviceId}: missing sequences ${missingSeqs}"

        def foundEvents = getEventsFromBuffer(missingSeqs)

        if (foundEvents.isEmpty()) {
            log.warn "⚠️ Could not find ${missingSeqs.size()} missing event(s) in buffer"
            return
        }

        logDebug "✅ Found ${foundEvents.size()} of ${missingSeqs.size()} missing events in buffer"

        resendBufferedEvents(foundEvents)
    }
}

/**
 * Resend buffered events to Core (for gap backfill).
 *
 * Posts through _doCorePost — the same worker _postToCoreWithJwt and
 * drainOutbox use — so this path inherits the 401 token-refresh
 * handling, and enqueues to the outbox on transient failure so a
 * flaky network can't silently lose the one batch that exists
 * specifically to recover lost data.
 *
 * The whole gap is sent as a single batch, exactly as before. The
 * events are NOT re-buffered or re-sequenced here: they came out of
 * state.eventBuffer and already carry their sequence numbers, and
 * drainOutbox retries deliberately skip addToEventBuffer too.
 *
 * Caveat: when this runs from inside drainOutbox (gap reported on a
 * retried batch), a transient enqueue here can be overwritten by
 * drain's final atomicState.outbox write — the same non-atomic
 * read-modify-write window documented on enqueueOutbox. The events
 * stay in state.eventBuffer, so Core re-reports the gap on the next
 * successful post and recovery re-triggers.
 */
private void resendBufferedEvents(List events) {
    if (events == null || events.isEmpty()) {
        return
    }

    log.info "🔄 Resending ${events.size()} buffered event(s) to fill gap"

    Map result = _doCorePost(events, false)

    if (result.kind == "ok") {
        log.info "✅ Successfully backfilled ${events.size()} event(s)"
        return
    }

    if (result.kind == "permanent") {
        log.error "❌ Backfill permanent error (${result.reason}) — dropping ${events.size()} event(s): ${result.error}"
        bumpOutboxDroppedCount()
        return
    }

    // Transient: enqueue for retry via the outbox.
    log.warn "⚠️ Backfill transient error (${result.reason}) — enqueueing ${events.size()} event(s) to outbox"
    enqueueOutbox(events, (result.reason as String) ?: "transient")
}

/* ============================== OUTBOX (RELIABLE DELIVERY) ============================== */

// Bounded outbound log + retry queue. Every fresh batch is written here
// BEFORE its POST and removed when Core answers (ok or a permanent
// rejection); what stays is what Core hasn't acknowledged.
//
// Works in tandem with state.eventBuffer:
//   - eventBuffer handles "Core landed it but reports a gap later"
//     via handleGapResponse / resendBufferedEvents.
//   - outbox handles "the POST never landed" — network errors,
//     timeouts, 5xx from Core, no core_token, and the hub dying or
//     rebooting mid-send (atomicState is written immediately; plain
//     state only when the handler returns).
//
// Entries are full batches (List<Map>) as _doCorePost accepts. Drain
// calls _doCorePost directly and inherits its JWT-refresh path for
// free. Buffering events is _postToCoreWithJwt's responsibility and
// happens ONCE per logical event on the fresh attempt, so drain
// retries don't grow the buffer.

@Field static final Integer OUTBOX_MAX_ENTRIES    = 50
@Field static final Integer OUTBOX_MAX_ATTEMPTS   = 10
@Field static final List    OUTBOX_BACKOFF_SECS   = [30, 60, 120, 300, 600, 1800]

/**
 * Add a batch to the outbox.
 *
 * Called from _postToCoreWithJwt BEFORE the POST (reason "in_flight";
 * removed again by removeFromOutbox when Core answers), and from
 * resendBufferedEvents after a transient failure. The first retry is
 * OUTBOX_BACKOFF_SECS[0] later, so the drain doesn't race the fresh
 * attempt. The event(s) in `batch` are already in state.eventBuffer, so
 * the gap-backfill path still works even if this batch eventually hits
 * the attempt cap and gets dropped.
 *
 * Drop-newest overflow policy: sequence_number advances at reserve
 * time, not at POST success. Dropping an older queued entry would
 * leave a used-but-never-sent sequence number that Core's gap
 * detector would chase forever. Dropping the newest keeps the
 * sequence stream's tail contiguous and deterministic: "we stopped
 * at sequence N, everything ≥ N+k is lost." A fresh batch that finds
 * the outbox full is still POSTed; it is only lost (and counted) if
 * that POST fails.
 *
 * Note: the read-modify-write on atomicState.outbox here is not
 * truly atomic. Two concurrent writers can lose one enqueue. In
 * practice that needs a write racing a drain during an outage;
 * flagged in comments so the next reader doesn't assume otherwise.
 */
private Boolean enqueueOutbox(List batch, String reason) {
    List outbox = (atomicState.outbox ?: []) as List
    boolean fresh = (reason == "in_flight")

    if (outbox.size() >= OUTBOX_MAX_ENTRIES) {
        log.warn "⚠️ [outbox] Full (${outbox.size()}/${OUTBOX_MAX_ENTRIES}), ${fresh ? 'posting without a retry copy' : 'dropping incoming batch'} (reason=${reason}, events=${batch.size()})"
        if (!fresh) bumpOutboxDroppedCount()
        return false
    }

    Long nowMs = now()
    outbox << [
        body: batch,
        firstEnqueuedAt: nowMs,
        nextAttemptAt: nowMs + ((OUTBOX_BACKOFF_SECS[0] as Long) * 1000L),
        attemptCount: 1,
        lastReason: reason
    ]
    atomicState.outbox = outbox

    if (fresh) logDebug "📤 [outbox] Recorded batch before POST (events=${batch.size()}, depth=${outbox.size()})"
    else log.warn "📤 [outbox] Enqueued batch (reason=${reason}, events=${batch.size()}, depth=${outbox.size()})"
    return true
}

/**
 * Remove the outbox entry holding exactly this batch (matched by its
 * events' sequence numbers) once Core has answered it.
 */
private void removeFromOutbox(List batch) {
    Set seqs = batch.collect { ((it as Map).sequence_number) as Long } as Set
    List outbox = (atomicState.outbox ?: []) as List
    List kept = outbox.findAll { entry ->
        Set entrySeqs = (((entry as Map).body ?: []) as List).collect { ((it as Map).sequence_number) as Long } as Set
        entrySeqs != seqs
    }
    if (kept.size() != outbox.size()) atomicState.outbox = kept
}

/**
 * Drain as many outbox entries as possible right now.
 *
 * Called:
 *   - as runIn(0, "drainOutbox") from the 2xx branch of
 *     _postToCoreWithJwt (piggyback on the fresh POST proving the
 *     network is back)
 *   - from runEvery1Minute("drainOutbox") as a safety net
 *   - from initialize() via runIn(30) on reboot if the outbox
 *     survived in atomicState from a previous run
 *
 * Drain rules:
 *   - nextAttemptAt > now()                : defer, keep in outbox
 *   - attemptCount >= OUTBOX_MAX_ATTEMPTS  : drop + bump + CONTINUE
 *   - _doCorePost "ok"                     : remove, continue draining
 *   - _doCorePost "permanent" (4xx)        : drop + bump + CONTINUE
 *   - _doCorePost "transient" (5xx/net)    : reschedule + STOP
 *
 * Per-batch 4xx skip is important: one poisoned batch must not
 * block unrelated batches behind it. But 5xx/network stops the
 * whole drain because it signals "Core is down, don't hammer it."
 */
def drainOutbox() {
    List outbox = (atomicState.outbox ?: []) as List
    if (outbox.isEmpty()) {
        atomicState.outboxLastFlushAt = now()
        atomicState.outboxLastFlushResult = "empty"
        return
    }

    Long nowMs = now()
    List remaining = []
    int delivered = 0
    int deferred  = 0
    int dropped   = 0
    int givenUp   = 0
    boolean stopped = false
    String stopReason = null

    for (int i = 0; i < outbox.size(); i++) {
        def entry = outbox[i] as Map

        if (stopped) {
            // Already hit a transient failure. Append this and all
            // later entries untouched so they get retried next cycle.
            remaining << entry
            continue
        }

        if ((entry.nextAttemptAt as Long) > nowMs) {
            remaining << entry
            deferred++
            continue
        }

        if ((entry.attemptCount as Integer) >= OUTBOX_MAX_ATTEMPTS) {
            log.error "☠️ [outbox] Giving up after ${entry.attemptCount} attempts, events=${(entry.body as List).size()}"
            bumpOutboxDroppedCount()
            givenUp++
            continue
        }

        Map result
        try {
            result = _doCorePost(entry.body as List, false)
        } catch (Exception e) {
            log.error "❌ [outbox] Unexpected throw in _doCorePost: ${e.message}"
            result = [kind: "transient", reason: "uncaught_throw", error: e.message]
        }

        if (result.kind == "ok") {
            delivered++
            // Gap handling is relevant on retry too — Core may detect
            // a gap in the replayed sequence and ask for backfill.
            try {
                if (result.data?.gaps) {
                    handleGapResponse(result.data.gaps as List)
                }
            } catch (Exception ge) {
                logDebug "Could not parse gap response during drain: ${ge.message}"
            }
            continue
        }

        if (result.kind == "permanent") {
            log.error "❌ [outbox] Dropping batch due to permanent error (${result.reason}): ${result.error}"
            bumpOutboxDroppedCount()
            dropped++
            continue
        }

        // Transient: reschedule this entry and stop draining the rest.
        remaining << scheduleRetry(entry, (result.reason as String) ?: "transient")
        stopped = true
        stopReason = (result.reason as String) ?: "transient"
    }

    atomicState.outbox = remaining
    atomicState.outboxLastFlushAt = now()
    atomicState.outboxLastFlushResult = stopped ? "partial" : (remaining.isEmpty() ? "ok" : "partial")

    if (delivered > 0 || givenUp > 0 || dropped > 0 || stopped) {
        log.info "🧹 [outbox] drain: delivered=${delivered}, dropped=${dropped}, givenUp=${givenUp}, deferred=${deferred}, depth=${remaining.size()}${stopped ? ', stopped=' + stopReason : ''}"
    }
}

private Map scheduleRetry(Map entry, String reason) {
    int attempts = ((entry.attemptCount ?: 0) as Integer) + 1
    int idx = Math.min(attempts - 1, OUTBOX_BACKOFF_SECS.size() - 1)
    long base = (OUTBOX_BACKOFF_SECS[idx] as Long) * 1000L
    long jitterMs = (long)(Math.random() * (base * 0.1))   // up to +10%
    return [
        body: entry.body,
        firstEnqueuedAt: entry.firstEnqueuedAt,
        nextAttemptAt: now() + base + jitterMs,
        attemptCount: attempts,
        lastReason: reason
    ]
}

private void bumpOutboxDroppedCount() {
    atomicState.outboxDroppedCount = ((atomicState.outboxDroppedCount ?: 0) as Integer) + 1
    atomicState.outboxLastDropAt = now()
}

private boolean _isHttpClientError(String errMsg) {
    if (!errMsg) return false
    // Hubitat's httpPost throws exceptions with the status code
    // embedded in the message. Match 400-499 excluding 401 (which
    // is handled separately for token-refresh).
    return (errMsg =~ /\b4\d{2}\b/) && !errMsg.contains("401")
}

/* ============================== FILTER RESET ============================== */

def resetNow(boolean isRetry = false) {
    if (!state.sfpAccessToken || !state.sfpHvacId) {
        log.warn "❌ Cannot reset filter - not linked to SmartFilterPro"
        return false
    }

    try {
        log.info "🔄 Resetting filter tracking for HVAC: ${state.sfpHvacName ?: state.sfpHvacId}"

        Map respMap
        httpPost([
            uri: bubbleUrl("hubitat_reset_filter"),
            contentType: "application/json",
            requestContentType: "application/json",
            headers: [ Authorization: "Bearer ${state.sfpAccessToken}" ],
            body: [ hvac_id: state.sfpHvacId ],
            timeout: (settings.httpTimeout ?: DEFAULT_HTTP_TIMEOUT)
        ]) { resp -> respMap = resp.data }

        Map body = _bubbleBody(respMap)

        // Bubble returns HTTP 200 even on failure, wrapping the real error
        // in the body — don't report success on a wrapped auth/error.
        Map result = _bubbleResult(body)
        if (result.error) {
            log.warn "⚠️ Filter reset failed (innerStatus=${result.status}): ${body?.Body ?: body}"
            // On a wrapped auth error, refresh the token and retry once.
            if (!isRetry && result.authError && _refreshBubbleAccessToken()) {
                return resetNow(true)
            }
            return false
        }

        log.info "✅ Filter reset successful: ${body}"

        // Refresh status after reset
        runIn(2, "pollBubbleStatus")

        return true
    } catch (Exception e) {
        log.error "❌ Filter reset failed: ${e.message}"
        return false
    }
}
