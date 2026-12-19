package com.luqman.luckysaver.resolve

import com.luqman.luckysaver.core.IgJson
import com.luqman.luckysaver.core.IgLink
import com.luqman.luckysaver.core.IgLinkParser
import com.luqman.luckysaver.core.MediaItem
import com.luqman.luckysaver.core.FailureKind
import com.luqman.luckysaver.core.ResolveException
import com.luqman.luckysaver.core.Shortcode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

interface MediaResolver {
    val name: String
    fun supports(link: IgLink): Boolean
    suspend fun resolve(link: IgLink): List<MediaItem>
}

/** Logged-in private web API. Handles posts, reels, stories, highlights, profile pictures. */
class ApiResolver(
    private val http: OkHttpClient,
    private val session: IgSession,
    private val endpoints: () -> IgEndpoints = { IgEndpoints() },
    private val preferSmaller: () -> Boolean = { false },
) : MediaResolver {
    override val name = "api"
    override fun supports(link: IgLink) = session.isLoggedIn && link !is IgLink.Share

    override suspend fun resolve(link: IgLink): List<MediaItem> = when (link) {
        is IgLink.Post -> {
            val root = getJson(endpoints().mediaInfoPath(Shortcode.toMediaId(link.shortcode)))
            val items = root.optJSONArray("items")
                ?: throw ResolveException("Instagram returned nothing for that post", FailureKind.UNREADABLE)
            (0 until items.length()).flatMap { IgJson.parseMedia(items.getJSONObject(it), preferSmaller()) }
        }
        is IgLink.Story -> {
            val userId = userInfo(link.username).getString("id")
            val nodes = IgJson.parseReels(getJson(endpoints().reelsPath(userId)))
            if (nodes.isEmpty()) throw ResolveException(
                "@${link.username} has no stories right now, or you can't see them",
                FailureKind.PRIVATE_ACCOUNT,
            )
            val picked = link.storyPk?.let { pk -> nodes.filter { it.optString("pk") == pk }.ifEmpty { nodes } } ?: nodes
            picked.flatMap { IgJson.parseMedia(it, preferSmaller()) }.map { it.copy(isStory = true) }
        }
        is IgLink.Highlight -> {
            val nodes = IgJson.parseReels(getJson(endpoints().reelsPath("highlight:${link.highlightId}")))
            if (nodes.isEmpty()) throw ResolveException(
                "That highlight is empty or not visible to you", FailureKind.PRIVATE_ACCOUNT,
            )
            nodes.flatMap { IgJson.parseMedia(it, preferSmaller()) }.map { it.copy(isStory = true) }
        }
        is IgLink.Profile -> {
            val user = userInfo(link.username)
            val url = user.optString("profile_pic_url_hd").ifEmpty { user.optString("profile_pic_url") }
            if (url.isEmpty()) throw ResolveException("That account has no profile picture", FailureKind.NOT_FOUND)
            listOf(
                MediaItem(
                    key = "${user.optString("id")}_pfp", kind = com.luqman.luckysaver.core.MediaKind.IMAGE,
                    url = url, thumbnailUrl = url, width = 0, height = 0, owner = link.username,
                    shortcode = "profile", takenAt = System.currentTimeMillis() / 1000, caption = null,
                )
            )
        }
        is IgLink.Share -> emptyList()
    }

    /**
     * Stories for several accounts in one call. The endpoint accepts a comma-separated reel_ids,
     * so watching ten accounts costs one request rather than ten — which matters a great deal
     * when this runs on a timer.
     */
    suspend fun storiesFor(userIds: List<String>): StoriesResult {
        if (userIds.isEmpty()) return StoriesResult(emptyList(), emptyMap())
        val root = getJson(endpoints().reelsPath(userIds.joinToString(",")))
        val nodes = IgJson.parseReels(root)
        // Each reel carries its owner's current picture, so avatars stay fresh at no extra cost.
        val avatars = nodes.mapNotNull { n ->
            val user = n.optJSONObject("user") ?: return@mapNotNull null
            val id = user.optString("pk").ifEmpty { user.optString("id") }
            val pic = user.optString("profile_pic_url")
            if (id.isEmpty() || pic.isEmpty()) null else id to pic
        }.toMap()
        return StoriesResult(
            items = nodes.flatMap { IgJson.parseMedia(it, preferSmaller()) }.map { it.copy(isStory = true) },
            avatars = avatars,
        )
    }

    /**
     * Resolves a username to the numeric id, which is what the watchlist stores. Goes through
     * search rather than web_profile_info: Instagram answers the latter with a 429 page for
     * logged-in sessions even on a first request, while search is what its own web client uses.
     */
    suspend fun lookupUser(username: String): LookedUpUser {
        val name = username.removePrefix("@").trim()
        val users = getJson(endpoints().userSearchPath(name)).optJSONArray("users") ?: JSONArray()
        val user = (0 until users.length())
            .mapNotNull { users.optJSONObject(it)?.optJSONObject("user") }
            .firstOrNull { it.optString("username").equals(name, ignoreCase = true) }
            ?: throw ResolveException("There is no account called @$name", FailureKind.NOT_FOUND)
        val id = user.optString("pk").ifEmpty { user.optString("pk_id") }.ifEmpty { user.optString("id") }
        if (id.isEmpty()) throw ResolveException("Instagram didn't say which account that is", FailureKind.UNREADABLE)
        return LookedUpUser(
            id = id,
            username = user.optString("username").ifEmpty { name },
            avatarUrl = user.optString("profile_pic_url").ifEmpty { null },
        )
    }

    private suspend fun userInfo(username: String): JSONObject =
        getJson(endpoints().userInfoPath(username))
            .optJSONObject("data")?.optJSONObject("user")
            ?: throw ResolveException("There is no account called @$username", FailureKind.NOT_FOUND)

    private suspend fun getJson(path: String): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(IgSession.IG_ORIGIN + path).apply {
            session.headers(endpoints().appId, endpoints().userAgent).forEach { (k, v) -> header(k, v) }
        }.build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            // Instagram's soft block arrives as 401 with require_login set and a "wait a few
            // minutes" message. Checking the login wall first reads that as a dead session and
            // sends the user off to log in, which cannot help and costs another request.
            val softBlocked = resp.code == 429 ||
                body.contains("wait a few minutes", ignoreCase = true) ||
                body.contains("rate limit", ignoreCase = true) ||
                body.contains("Please wait", ignoreCase = true)
            val loginWall = !softBlocked && (
                resp.code == 401 || resp.code == 403 ||
                    body.contains("login_required") || body.contains("checkpoint_required")
                )
            when {
                softBlocked -> {
                    val suggested = resp.header("Retry-After")?.toLongOrNull()?.times(1000) ?: 0
                    throw ResolveException(
                        "Instagram asked us to slow down", FailureKind.RATE_LIMITED,
                        retryAfterMs = suggested,
                    )
                }
                loginWall -> {
                    Log.w(TAG, "login wall on $path: HTTP ${resp.code} ${body.take(200)}")
                    // A 401/403 can mean the endpoint or headers were rejected, not that the
                    // session died. Ask an endpoint that only needs a live session before deciding.
                    if (probeSession() != SessionState.REJECTED) throw ResolveException(
                        "Instagram rejected this request (HTTP ${resp.code}: ${serverMessage(body)}). " +
                            "You are still logged in; the endpoint may have changed.",
                        FailureKind.UNREADABLE,
                    )
                    throw ResolveException("Instagram signed this device out", FailureKind.SESSION_EXPIRED)
                }
                resp.code == 404 -> throw ResolveException(
                    "That post no longer exists, or the account is private to you",
                    FailureKind.NOT_FOUND,
                )
                !resp.isSuccessful -> throw ResolveException(
                    "Instagram returned HTTP ${resp.code}", FailureKind.UNKNOWN,
                )
                !body.trimStart().startsWith("{") -> {
                    Log.w(TAG, "non-JSON reply on $path: HTTP ${resp.code} ${body.take(200)}")
                    if (probeSession() != SessionState.REJECTED) throw ResolveException(
                        "Instagram sent a page instead of data for this request (endpoint may have moved)",
                        FailureKind.UNREADABLE,
                    )
                    throw ResolveException(
                        "Instagram sent a page instead of data, which usually means the session is stale",
                        FailureKind.SESSION_EXPIRED,
                    )
                }
            }
            JSONObject(body)
        }
    }

    private fun serverMessage(body: String): String =
        runCatching { JSONObject(body).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: body.take(80)

    /**
     * Asks an endpoint that only needs a live session. Callers must only declare the session
     * dead on [SessionState.REJECTED], or a network blip signs the user out.
     */
    private fun probeSession(): SessionState = try {
        val req = Request.Builder().url(IgSession.IG_ORIGIN + "/api/v1/accounts/current_user/?edit=true").apply {
            session.headers(endpoints().appId, endpoints().userAgent).forEach { (k, v) -> header(k, v) }
        }.build()
        http.newCall(req).execute().use { r -> SessionProbe.classify(r.code, r.body?.string().orEmpty()) }
    } catch (e: IOException) {
        SessionState.UNKNOWN
    }

    /** The probe for the Connection panel, off the main thread. */
    suspend fun checkSession(): SessionState = withContext(Dispatchers.IO) { probeSession() }

    private companion object {
        const val TAG = "LuckySaverApi"
    }
}

data class StoriesResult(val items: List<MediaItem>, val avatars: Map<String, String>)

data class LookedUpUser(val id: String, val username: String, val avatarUrl: String?)

/** Anonymous fallback: scrapes the public embed page. Public posts/reels only. */
class EmbedResolver(
    private val http: OkHttpClient,
    private val session: IgSession,
    private val endpointsFor: () -> IgEndpoints = { IgEndpoints() },
) : MediaResolver {
    override val name = "embed"
    override fun supports(link: IgLink) = link is IgLink.Post

    override suspend fun resolve(link: IgLink): List<MediaItem> = withContext(Dispatchers.IO) {
        val code = (link as IgLink.Post).shortcode
        val req = Request.Builder()
            .url(IgSession.IG_ORIGIN + endpointsFor().embedPath(code))
            .header("User-Agent", session.userAgent)
            .build()
        val html = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw ResolveException(
                "Embed page returned HTTP ${resp.code}", FailureKind.UNREADABLE,
            )
            resp.body?.string().orEmpty()
        }
        fromContextJson(html, code)?.takeIf { it.isNotEmpty() }
            ?: fromImgTag(html, code)
            ?: throw ResolveException(
                if (session.isLoggedIn) "That post can't be read without a session that can see it"
                else "Log in to download — Instagram no longer serves posts to signed-out apps",
                if (session.isLoggedIn) FailureKind.PRIVATE_ACCOUNT else FailureKind.SESSION_EXPIRED,
            )
    }

    private fun fromContextJson(html: String, code: String): List<MediaItem>? {
        val marker = "\"contextJSON\":\""
        val start = html.indexOf(marker).takeIf { it >= 0 }?.plus(marker.length) ?: return null
        var i = start
        while (i < html.length) {
            if (html[i] == '\\') i += 2 else if (html[i] == '"') break else i++
        }
        return runCatching {
            val decoded = JSONArray("[\"" + html.substring(start, i) + "\"]").getString(0)
            val media = JSONObject(decoded).optJSONObject("gql_data")?.optJSONObject("shortcode_media")
                ?: return null
            IgJson.parseGraphQl(media, code)
        }.getOrNull()
    }

    private fun fromImgTag(html: String, code: String): List<MediaItem>? {
        val src = Regex("""class="EmbeddedMediaImage"[^>]*src="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?: Regex("""src="([^"]+)"[^>]*class="EmbeddedMediaImage"""").find(html)?.groupValues?.get(1)
            ?: return null
        val url = src.replace("&amp;", "&")
        val owner = Regex("""class="UsernameText"[^>]*>([^<]+)<""").find(html)?.groupValues?.get(1) ?: "instagram"
        return listOf(
            MediaItem(
                key = "${Shortcode.toMediaId(code)}_0", kind = com.luqman.luckysaver.core.MediaKind.IMAGE,
                url = url, thumbnailUrl = url, width = 0, height = 0, owner = owner, shortcode = code,
                takenAt = System.currentTimeMillis() / 1000, caption = null,
            )
        )
    }
}

/**
 * Tries resolvers in order; first non-empty result wins. Serialized + throttled so we never
 * hammer Instagram (protects the logged-in account from checkpoints).
 */
class ResolverChain(
    private val http: OkHttpClient,
    private val resolvers: List<MediaResolver>,
    private val rateLimiter: RateLimiter,
    private val cache: ResolveCache = ResolveCache(),
    /** Fired once the session is known to be dead, so the app can ask for a fresh login. */
    private val onSessionExpired: () -> Unit = {},
    /** Fired on a soft block, which earlier versions mistook for a dead session. */
    private val onRateLimited: () -> Unit = {},
) {
    private val mutex = Mutex()
    private var lastCall = 0L

    private val api: ApiResolver? get() = resolvers.filterIsInstance<ApiResolver>().firstOrNull()

    val isRateLimited: Boolean get() = rateLimiter.isCoolingDown

    /** Human-readable time left, for the UI to show instead of a bare error. */
    fun cooldownRemaining(): String = rateLimiter.describeRemaining()

    /** Watchlist check: same throttle and cooldown as everything else on this chain. */
    suspend fun storiesFor(userIds: List<String>): StoriesResult = mutex.withLock {
        val resolver = api?.takeIf { it.supports(IgLink.Story("", null)) }
            ?: throw ResolveException("Log in to check stories", FailureKind.SESSION_EXPIRED)
        guardCooldown()
        throttle()
        try {
            resolver.storiesFor(userIds).also { rateLimiter.recordSuccess() }
        } catch (e: ResolveException) {
            if (e.kind == FailureKind.RATE_LIMITED) throw applyBlock(e)
            if (e.kind == FailureKind.SESSION_EXPIRED) onSessionExpired()
            throw e
        }
    }

    /** User-initiated check for the Connection panel: one request, same throttle and cooldown as the rest. */
    suspend fun checkSession(): SessionState = mutex.withLock {
        val resolver = api ?: return@withLock SessionState.REJECTED
        guardCooldown()
        throttle()
        resolver.checkSession()
    }

    suspend fun lookupUser(username: String): LookedUpUser = mutex.withLock {
        val resolver = api ?: throw ResolveException("Log in first", FailureKind.SESSION_EXPIRED)
        guardCooldown()
        throttle()
        try {
            resolver.lookupUser(username).also { rateLimiter.recordSuccess() }
        } catch (e: ResolveException) {
            if (e.kind == FailureKind.RATE_LIMITED) throw applyBlock(e)
            throw e
        }
    }

    private fun guardCooldown() {
        if (!rateLimiter.isCoolingDown) return
        throw ResolveException(
            "Instagram asked us to slow down. Try again in ${rateLimiter.describeRemaining()}.",
            FailureKind.RATE_LIMITED, retryAfterMs = rateLimiter.remainingMs,
        )
    }

    private suspend fun throttle() {
        val wait = lastCall + rateLimiter.minIntervalMs - System.currentTimeMillis()
        if (wait > 0) delay(wait)
        lastCall = System.currentTimeMillis()
    }

    /** Turns a raw block into a persisted, escalating cooldown and a message with the wait in it. */
    private fun applyBlock(e: ResolveException): ResolveException {
        val wait = rateLimiter.recordBlock(e.retryAfterMs)
        onRateLimited()
        return ResolveException(
            "Instagram asked us to slow down. Waiting ${wait / 60_000} min before trying again.",
            FailureKind.RATE_LIMITED, retryAfterMs = wait, cause = e,
        )
    }

    /** @param fresh skips the cache, for refreshing URLs that have already expired. */
    suspend fun resolve(input: String, fresh: Boolean = false): List<MediaItem> = mutex.withLock {
        if (!fresh) cache.get(input.trim())?.let { return@withLock it }
        guardCooldown()
        var link = IgLinkParser.parse(input)
            ?: throw ResolveException(
                "That isn't an Instagram post, reel, story or profile link", FailureKind.UNSUPPORTED_LINK,
            )
        if (link is IgLink.Share) link = followShare(link.url)

        // Public posts are tried logged-out first: that spends an IP-based quota rather than the
        // account's, which is far smaller and far more closely policed. The session still handles
        // stories, highlights and anything the embed page won't serve.
        val candidates = resolvers.filter { it.supports(link) }
            .sortedBy { if (link is IgLink.Post && it is EmbedResolver) 0 else 1 }
        if (candidates.isEmpty()) {
            throw ResolveException(
                "Log in to download stories, highlights and profiles", FailureKind.SESSION_EXPIRED,
            )
        }
        var lastError: ResolveException? = null
        for (r in candidates) {
            throttle()
            try {
                val items = r.resolve(link)
                if (items.isNotEmpty()) {
                    rateLimiter.recordSuccess()
                    cache.put(input.trim(), items)
                    return@withLock items
                }
            } catch (e: ResolveException) {
                lastError = e
                // Backing off is the whole point of a 429; trying the next resolver makes it worse.
                if (e.kind == FailureKind.RATE_LIMITED) {
                    lastError = applyBlock(e)
                    break
                }
                if (e.kind == FailureKind.SESSION_EXPIRED) break
            } catch (e: IOException) {
                lastError = ResolveException(
                    "No connection to Instagram. Check your network.", FailureKind.NETWORK, cause = e,
                )
            } catch (e: Exception) {
                lastError = ResolveException(
                    "Instagram's response didn't look the way this app expects (${r.name})",
                    FailureKind.UNREADABLE, cause = e,
                )
            }
        }
        lastError?.takeIf { it.needsLogin }?.let { onSessionExpired() }
        throw lastError ?: ResolveException("Nothing downloadable found")
    }

    private suspend fun followShare(url: String): IgLink = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).head().build()
        val finalUrl = http.newCall(req).execute().use { it.request.url.toString() }
        IgLinkParser.parse(finalUrl)?.takeIf { it !is IgLink.Share }
            ?: throw ResolveException("Couldn't expand that share link", FailureKind.UNSUPPORTED_LINK)
    }
}
