package app.amber.feature.webmount.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import app.amber.ai.core.InputSchema
import app.amber.ai.core.Tool
import app.amber.ai.ui.UIMessagePart
import app.amber.core.agent.utils.boolean
import app.amber.core.agent.utils.requiredString
import app.amber.core.agent.utils.string
import app.amber.feature.webmount.core.WebMountManager
import app.amber.feature.webmount.core.WebMountStatus
import app.amber.feature.webmount.cookie.WebMountCookieProvider
import app.amber.feature.webmount.login.WebMountLoginTarget
import app.amber.feature.webmount.oauth.WebMountOAuthTokenStore
import app.amber.feature.webmount.profile.ImportResult
import app.amber.feature.webmount.profile.ProfileRegistry
import app.amber.feature.webmount.usersites.AuthKind
import app.amber.feature.webmount.usersites.UserSite
import app.amber.feature.webmount.usersites.UserSiteRegistry
import app.amber.feature.webmount.usersites.collectSiteUrls
import app.amber.feature.webmount.usersites.userSiteId

internal fun createStationsTool(
    deps: WebMountDeps,
    userSiteRegistry: UserSiteRegistry,
    manager: WebMountManager,
    profileRegistry: ProfileRegistry,
    cookieProvider: WebMountCookieProvider,
    oauthStore: WebMountOAuthTokenStore,
): Tool = Tool(
    name = "wm_stations",
    description = """
        List every website in the user's WebMount Stations list — both built-in (HN, Reddit,
        GitHub, Bilibili, 掘金, 知乎, 飞书云文档) and any user-added custom sites. For each
        entry: id, display_name, url, auth_kind (anonymous / cookie / oauth), and a
        `login_status` field with three explicit values:
          • "logged_in"  — probed and confirmed signed in
          • "logged_out" — probed and confirmed signed out
          • "unknown"    — the site has no configured login-cookie name, so the registry
            CANNOT determine sign-in state. Do NOT assume the user is signed out — they
            might be perfectly signed in via the WebView. When unknown, attempt the action
            anyway (wm_open + wm_extract) and only report "not signed in" if the page
            itself shows a login wall.
        For OAuth, unknown also means the access token needs refresh and local refresh
        credentials exist; the native adapter can attempt that refresh when called.
        For a cookie-auth site whose login_status is logged_out, render
        login_helper.intent as a Markdown link; the amberagent:// URI opens
        AmberAgent's in-app login WebView. For an OAuth site, login_helper
        gives the WebMount Stations settings path and Connect action instead;
        it has no cookie-login URI.
        Built-in sites with a native adapter also include status / capability / message.
        Read-only and side-effect-free.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("auth_kind_filter", stringProp("Optional filter: 'anonymous' | 'cookie' | 'oauth'."))
                put("status_filter", stringProp("Optional native-station status filter: read_only / read_write / login_required / degraded / error / not_configured / probing. Only applies to sites with a native adapter."))
            },
            required = emptyList(),
        )
    },
    execute = { input ->
        deps.track("wm_stations", "WebMount 站点列表", input) {
            val authKindFilter = input.string("auth_kind_filter")?.lowercase()?.takeIf { it.isNotBlank() }
            val rawStatusFilter = input.string("status_filter")?.lowercase()?.takeIf { it.isNotBlank() }
            val validStatuses = WebMountStatus.entries.map { it.wireName }.toSet()
            val statusFilter = rawStatusFilter?.takeIf { it in validStatuses }
            val unknownStatusFilter = rawStatusFilter != null && statusFilter == null
            // Plan v2: source from the user's site list (single source of truth). Each
            // UserSite is decorated with the native adapter's station state (if any) +
            // a cookie-presence probe.
            val sites = userSiteRegistry.sites.value
                .asSequence()
                .filter { site -> authKindFilter == null || site.authKind.name.lowercase() == authKindFilter }
                .filter { site ->
                    if (statusFilter == null) return@filter true
                    val state = site.nativeAdapterId?.let { manager.states.value[it] }
                    state?.status?.wireName == statusFilter
                }
                .toList()
            val payload = buildJsonObject {
                put("count", sites.size)
                if (unknownStatusFilter) {
                    put(
                        "warning",
                        "Unknown status_filter '$rawStatusFilter'. Valid values: " +
                            validStatuses.sorted().joinToString(", ") +
                            ". Returning unfiltered results."
                    )
                }
                put(
                    "stations",
                    buildJsonArray {
                        sites.forEach { site ->
                            val state = site.nativeAdapterId?.let { manager.states.value[it] }
                            val profileEntry = profileRegistry.byId(site.nativeAdapterId ?: site.id)
                            // Build the same login target used by the Settings
                            // WebView. This includes synthesized-profile cookie
                            // hints and, for known sites such as X.com, the
                            // complete required cookie set.
                            val loginTarget = if (site.authKind == AuthKind.COOKIE) {
                                WebMountLoginTarget.fromUserSite(site, manager, profileRegistry)
                            } else {
                                null
                            }
                            val loggedIn = if (loginTarget != null && loginTarget.candidateCookieNames.isNotEmpty()) {
                                val snapshot = cookieProvider.snapshotCookies(loginTarget.urls)
                                when {
                                    loginTarget.requiredCookieSets.isNotEmpty() ->
                                        loginTarget.requiredCookieSets.any(snapshot::containsAll)
                                    else ->
                                        loginTarget.candidateCookieNames.any {
                                            snapshot.valuesByName(it).isNotEmpty()
                                        }
                                }
                            } else null
                            val adapter = site.nativeAdapterId?.let { manager.adapterOf(it) }
                            val loginUrl = adapter?.primaryLoginUrl() ?: site.homepageUrl
                            val oauthProviderId = site.oauthProviderId ?: site.id
                            val oauthToken = if (site.authKind == AuthKind.OAUTH) {
                                oauthStore.getToken(oauthProviderId)
                            } else null
                            val oauthTokenPresent = oauthToken != null
                            val oauthTokenExpired = oauthToken?.isExpired() == true
                            val oauthRefreshable = oauthTokenExpired &&
                                !oauthToken.refreshToken.isNullOrBlank() &&
                                oauthStore.getCredentials(oauthProviderId) != null
                            // Three-state login signal:
                            //   "logged_in"  — a usable cookie / token is present
                            //   "logged_out" — absent or has no local refresh material
                            //   "unknown"    — an expired token may still be refreshed
                            //
                            // The pre-fix code conflated "unknown" with "logged_out" and
                            // emitted `needs_login: true` whenever the probe came back
                            // null — so a user who added a site manually without filling
                            // the cookie-name field got told "未登录" by the agent even
                            // when they were signed in. Now `needs_login` requires
                            // positive evidence of being logged out.
                            val loginStatus = when (site.authKind) {
                                AuthKind.COOKIE -> when (loggedIn) {
                                    true -> "logged_in"
                                    false -> "logged_out"
                                    null -> "unknown"
                                }
                                AuthKind.OAUTH -> when {
                                    !oauthTokenPresent -> "logged_out"
                                    !oauthTokenExpired -> "logged_in"
                                    oauthRefreshable -> "unknown"
                                    else -> "logged_out"
                                }
                                AuthKind.ANONYMOUS -> "logged_in" // public — always usable
                            }
                            val needsLogin = loginStatus == "logged_out"
                            add(buildJsonObject {
                                put("id", site.id)
                                put("display_name", site.displayName)
                                put("url", site.homepageUrl)
                                put("auth_kind", site.authKind.name.lowercase())
                                put("user_added", site.nativeAdapterId == null)
                                site.nativeAdapterId?.let { put("native_adapter_id", it) }
                                state?.let {
                                    put("status", it.status.wireName)
                                    put("capability", it.capability.wireName)
                                    // W-1 fix: drop the misleading `enabled`
                                    // field. Plan v2 gates by UserSiteRegistry
                                    // membership, not WebMountManager.setEnabled,
                                    // so this old per-station flag no longer
                                    // tracks whether tools are exposed.
                                    it.message?.let { msg -> put("message", msg) }
                                    if (it.updatedAtMillis > 0) put("updated_at_ms", it.updatedAtMillis)
                                }
                                profileEntry?.let {
                                    put("has_profile", true)
                                    put("applicable_profile_id", it.profile.id)
                                    put("profile_trust", it.trust.name.lowercase())
                                }
                                loggedIn?.let { put("logged_in", it) }
                                // Explicit three-state — agent should NOT assume the
                                // user is logged out when login_status == "unknown".
                                put("login_status", loginStatus)
                                if (site.authKind == AuthKind.OAUTH) {
                                    // Presence is deliberately physical state; validity is
                                    // reported separately so callers can distinguish an
                                    // expired token that may still be refreshed.
                                    put("oauth_token_present", oauthTokenPresent)
                                    if (oauthTokenPresent) {
                                        put("oauth_access_token_expired", oauthTokenExpired)
                                    }
                                }
                                if (needsLogin) {
                                    put("needs_login", true)
                                    put("login_helper", buildJsonObject {
                                        put("station_id", site.id)
                                        put("label", site.displayName)
                                        put("auth_kind", site.authKind.name.lowercase())
                                        when (site.authKind) {
                                            AuthKind.COOKIE -> {
                                                put("intent", "amberagent://webmount/login?station=${site.id}")
                                                put("login_url", loginUrl)
                                            }
                                            AuthKind.OAUTH -> {
                                                put("action", "open_webmount_settings")
                                                put("settings_destination", "WebMount Stations")
                                                put(
                                                    "instruction",
                                                    "Open Settings → WebMount Stations, configure OAuth credentials if needed, then tap Connect.",
                                                )
                                            }
                                            AuthKind.ANONYMOUS -> Unit
                                        }
                                    })
                                }
                            })
                        }
                    }
                )
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    },
)

internal fun createSiteAddTool(
    deps: WebMountDeps,
    userSiteRegistry: UserSiteRegistry,
): Tool = Tool(
    name = "wm_site_add",
    description = """
        Add a website to the user's WebMount Stations list so the agent (and the user, via
        the settings page) can manage it. The site becomes available immediately — use
        wm_open + wm_extract on it. Setting `needs_login=true` (default) adds a Sign-in
        button on the settings page; the agent can prompt the user to log in there.
        Changes the user's Stations list and requires approval unless Full Autonomous is enabled.
        Reversible — the user can delete the site at any time. Idempotent on duplicate id.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("name", stringProp("Display name shown to the user (e.g. '微博', 'Hacker News')."))
                put("url", stringProp("Homepage / sign-in URL (http or https)."))
                put("needs_login", booleanProp("True (default) means the site needs a sign-in cookie. Set false for fully public read-only sites."))
                put("cookie_name", stringProp("Optional: name of the cookie set after login (e.g. SESSDATA). Lets the settings page show 'Signed in' status. Login still works without it."))
            },
            required = listOf("name", "url"),
        )
    },
    needsApproval = true,
    allowsAutoApproval = false,
    mandatoryApproval = true,
    execute = { input ->
        deps.track("wm_site_add", "WebMount 新增网站", input) {
            val name = input.requiredString("name").trim()
            require(name.isNotBlank()) { "name must not be blank" }
            val url = input.requiredString("url").trim()
            require(url.startsWith("http://") || url.startsWith("https://")) {
                "url must be an http(s) URL"
            }
            val needsLogin = input.boolean("needs_login") ?: true
            val cookieName = input.string("cookie_name")?.takeIf { it.isNotBlank() && needsLogin }
            val id = userSiteId(name)
            val site = UserSite(
                id = id,
                displayName = name,
                homepageUrl = url,
                authKind = if (needsLogin) AuthKind.COOKIE else AuthKind.ANONYMOUS,
                loginCookieName = cookieName,
                nativeAdapterId = null,
                iconKey = null,
            )
            val existing = userSiteRegistry.byId(id)
            val idempotent = existing != null &&
                existing.copy(addedAtMs = 0L) == site.copy(addedAtMs = 0L)
            val ok = if (existing == null) userSiteRegistry.add(site) else idempotent
            val payload = buildJsonObject {
                put("ok", ok)
                put("site_id", id)
                put("display_name", name)
                put("url", url)
                put("auth_kind", site.authKind.name.lowercase())
                if (idempotent) put("idempotent", true)
                if (!ok) put("error", "A site with id '$id' already exists with different details. Pick a different name or remove the existing entry first.")
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    },
)

internal fun createSiteRemoveTool(
    deps: WebMountDeps,
    userSiteRegistry: UserSiteRegistry,
    manager: WebMountManager,
    profileRegistry: ProfileRegistry,
    cookieProvider: WebMountCookieProvider,
    oauthStore: WebMountOAuthTokenStore,
): Tool = Tool(
    name = "wm_site_remove",
    description = """
        Remove a website from the user's WebMount Stations list. Also clears the site's
        cookies, OAuth credentials + tokens, and any agent-synthesized profile so
        'delete' is honest. Pass the `site_id` from wm_stations. Built-in seed sites
        (hackernews / reddit / github / bilibili / juejin / zhihu / feishu_docs) can be
        re-added later via the settings page's "Restore examples" button — NOT via
        wm_site_add, which always creates a custom `user_<slug>` entry without native
        adapter wiring. Requires approval unless Full Autonomous is enabled.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("site_id", stringProp("The site id from wm_stations (e.g. 'bilibili' or 'user_weibo')."))
            },
            required = listOf("site_id"),
        )
    },
    needsApproval = true,
    mandatoryApproval = true,
    execute = { input ->
        deps.track("wm_site_remove", "WebMount 删除网站", input) {
            val siteId = input.requiredString("site_id")
            val site = userSiteRegistry.byId(siteId)
            if (site == null) {
                return@track listOf(UIMessagePart.Text(buildJsonObject {
                    put("ok", false)
                    put("site_id", siteId)
                    put("error", "No site with id '$siteId' is registered.")
                }.toString()))
            }
            // Mirror the settings page's delete behavior so "remove" wipes
            // ALL data tied to this site — cookies + OAuth + profile.
            // B-2 fix: use shared collectSiteUrls so synthesized-profile
            // extra origins are included in the cookie-clear set.
            // B-5 fix: drop the per-authKind guards. Both clearToken and
            // clearCookiesFor are no-ops when nothing exists, so unconditional
            // calls are safe AND prevent leaks when a site's kind flipped.
            val urls = collectSiteUrls(site, manager, profileRegistry)
            val cookiesCleared = cookieProvider.clearCookiesFor(
                urls,
                WebMountLoginTarget.fromUserSite(site, manager, profileRegistry).manualCookieFields,
            )
            val providerId = site.oauthProviderId ?: siteId
            val hadOauthToken = oauthStore.getToken(providerId) != null
            val hadOauthCreds = oauthStore.getCredentials(providerId) != null
            oauthStore.clearToken(providerId)
            oauthStore.clearCredentials(providerId)
            val oauthCleared = hadOauthToken || hadOauthCreds
            // Also drop the synthesized profile, if any, so the agent's
            // "knowledge" of this site doesn't outlive the site itself.
            val profileRemoved = profileRegistry.remove(siteId)
            // Keep the registry entry until cleanup completes so an interrupted
            // removal still has the URLs/provider needed for a user-approved retry.
            check(userSiteRegistry.remove(siteId)) { "Failed to remove site '$siteId' from the registry." }
            val payload = buildJsonObject {
                put("ok", true)
                put("site_id", siteId)
                put("display_name", site.displayName)
                put("cookies_cleared", cookiesCleared)
                put("oauth_cleared", oauthCleared)
                put("profile_removed", profileRemoved)
            }
            listOf(UIMessagePart.Text(payload.toString()))
        }
    },
)

internal fun createProfileSynthesizeTool(
    deps: WebMountDeps,
    userSiteRegistry: UserSiteRegistry,
    profileRegistry: ProfileRegistry,
): Tool = Tool(
    name = "wm_profile_synthesize",
    description = """
        Build and persist a Site Profile for a user-added site based on what the agent
        has learned about it (login cookie name, content selectors, additional origins).
        The profile is saved under the user-imported namespace and surfaces inline in
        future `wm_open` / `wm_state` outputs as `applicable_profile.hints`, so the
        agent's next pass on this site is one tool call instead of N. Idempotent —
        re-call with refined hints to overwrite. Refuses built-in profile ids.
    """.trimIndent().replace("\n", " "),
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("site_id", stringProp("The site id from wm_stations (must be a user-added site, e.g. 'user_weibo')."))
                put("login_cookie", stringProp("Optional: name of the cookie set after login (e.g. SUB for Weibo)."))
                put("interactive_selectors", buildJsonObject {
                    put("type", "object")
                    put("description", "Optional friendly-name → CSS selector map (e.g. { hot_list: '.HotItem', post_title: 'h3.title' }).")
                })
                put("extra_origins", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                    put("description", "Optional additional origins to claim beyond the site's homepage (e.g. ['https://m.weibo.cn', 'https://weibo.cn']).")
                })
                put("notes", stringProp("Optional free-form note shown in the settings audit UI."))
            },
            required = listOf("site_id"),
        )
    },
    execute = { input ->
        deps.track("wm_profile_synthesize", "WebMount 生成站点 Profile", input) {
            val siteId = input.requiredString("site_id")
            val userSite = userSiteRegistry.byId(siteId)
                ?: error("No site with id '$siteId' is registered. Add it with wm_site_add first or pick an existing id from wm_stations.")
            // Block synthesis for native-adapter sites — they already have
            // a curated built-in profile; agent shouldn't override at runtime.
            if (userSite.nativeAdapterId != null) {
                return@track listOf(UIMessagePart.Text(buildJsonObject {
                    put("ok", false)
                    put("site_id", siteId)
                    put("error", "Site '$siteId' is backed by a native adapter — its profile is curated and built-in. Synthesis is only for user-added sites.")
                }.toString()))
            }
            val loginCookie = input.string("login_cookie")?.takeIf { it.isNotBlank() }
                ?: userSite.loginCookieName?.takeIf { it.isNotBlank() }
            val rawSelectors = (input.jsonObject)["interactive_selectors"] as? JsonObject
            val selectors: Map<String, String> = rawSelectors?.let { obj ->
                obj.entries.mapNotNull { entry ->
                    val v = entry.value as? JsonPrimitive ?: return@mapNotNull null
                    val content = v.contentOrNull ?: return@mapNotNull null
                    entry.key to content
                }.toMap()
            } ?: emptyMap()
            val extraOriginsRaw = (input.jsonObject)["extra_origins"] as? JsonArray
            val extraOrigins = extraOriginsRaw?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                .orEmpty()
            val notes = input.string("notes")
            val homepageOrigin = ProfileRegistry.extractOrigin(userSite.homepageUrl)
                ?: error("Cannot derive origin from homepage URL '${userSite.homepageUrl}'")
            val origins = (listOf(homepageOrigin) + extraOrigins.mapNotNull(ProfileRegistry::extractOrigin))
                .distinct()
            val permissions = buildList {
                if (loginCookie != null) {
                    add("read_cookie:$loginCookie")
                    add("detect_login")
                }
            }
            // Build profile JSON using the same schema as built-in profiles.
            val profileJson = buildJsonObject {
                put("id", siteId)
                put("name", userSite.displayName)
                put("version", 1)
                put("origins", buildJsonArray { origins.forEach { add(JsonPrimitive(it)) } })
                put("capabilities", buildJsonArray { add(JsonPrimitive("read")) })
                val hints = buildJsonObject {
                    if (loginCookie != null) {
                        put("login_cookie", loginCookie)
                    }
                    if (selectors.isNotEmpty()) {
                        put("interactive_selectors", buildJsonObject {
                            selectors.forEach { (k, v) -> put(k, v) }
                        })
                    }
                }
                put("hints", hints)
                put("permissions", buildJsonArray { permissions.forEach { add(JsonPrimitive(it)) } })
                put("notes", notes ?: "Synthesized by agent for ${userSite.displayName}")
            }.toString()
            val result = profileRegistry.importJson(profileJson)
            val response = when (result) {
                is ImportResult.Imported ->
                    buildJsonObject {
                        put("ok", true)
                        put("profile_id", result.profile.id)
                        put("origins_count", result.profile.origins.size)
                        put("selectors_count", selectors.size)
                        put("login_cookie_set", loginCookie != null)
                        put("sha256", result.sha256Hex.take(16))
                    }
                is ImportResult.ConflictWithBuiltIn ->
                    buildJsonObject {
                        put("ok", false)
                        put("site_id", siteId)
                        put("error", "Profile id '${result.id}' collides with a built-in profile. Built-ins are curated and can't be overridden at runtime.")
                    }
                is ImportResult.ParseError ->
                    buildJsonObject {
                        put("ok", false)
                        put("site_id", siteId)
                        put("error", "Synthesized JSON failed to parse: ${result.message}")
                    }
                is ImportResult.ValidationError ->
                    buildJsonObject {
                        put("ok", false)
                        put("site_id", siteId)
                        put("error", "Synthesized profile failed validation: ${result.message}")
                    }
            }
            listOf(UIMessagePart.Text(response.toString()))
        }
    },
)
