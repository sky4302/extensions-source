package eu.kanade.tachiyomi.extension.all.lunaranime

import android.util.Base64
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.NativeWebViewApi
import keiyoushi.utils.TURNSTILE_AREA
import keiyoushi.utils.WebViewScope
import keiyoushi.utils.applicationContext
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@Source
abstract class LunarAnime :
    KeiSource(),
    ConfigurableSource {
    private val preferences by getPreferencesLazy()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_AUTO_UNLOCK
            title = "Auto-unlock with ad points"
            summary = "Earn free ad points and unlock points-locked chapters automatically"
            setDefaultValue(false)
        }.let(screen::addPreference)
    }

    private val apiHost get() = "api.${baseUrl.toHttpUrl().host}"
    private val apiUrl get() = "https://$apiHost"
    private val veilCacheDir by lazy { File(applicationContext.cacheDir, "lunar_veils").apply { mkdirs() } }

    override fun OkHttpClient.Builder.configureClient() = this
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .addInterceptor(::authorize)
        .addInterceptor(VeilInterceptor(CDN_HOST, veilCacheDir))
        .rateLimit(2) { it.host == apiHost }
        .rateLimit(4) { it.host == CDN_HOST }

    private fun authorize(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val token = client.cookieJar.loadForRequest(request.url).firstOrNull { it.name == AUTHORIZATION }?.value
        if (request.url.host != apiHost || token == null) return chain.proceed(request)
        return chain.proceed(request.newBuilder().header(AUTHORIZATION, token).build())
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage = getSearchMangaList(page, "", SortFilter.POPULAR)

    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val url = apiUrl.toHttpUrl().newBuilder().apply {
            addPathSegments("api/manga/recent")
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "30")

            if (lang != "all") {
                addQueryParameter("language", lang)
            }
        }.build()

        val result = client.get(url, Fetch.XHR).parseAs<LunarRecentResponse>()
        return MangasPage(
            mangas = result.mangas.filter { it.slug.isNotEmpty() }.map { it.toSManga() },
            hasNextPage = (result.page * result.limit) < result.totalCount,
        )
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val url = apiUrl.toHttpUrl().newBuilder().apply {
            addPathSegments("api/manga/search")
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "30")
            if (query.isNotBlank()) {
                addQueryParameter("query", query)
            }

            if (lang != "all") {
                addQueryParameter("language", lang)
            }

            filters.forEach { filter ->
                when (filter) {
                    is SortFilter -> {
                        addQueryParameter("sort", filter.toUriPart())
                        addQueryParameter("order", if (filter.state?.ascending == true) "asc" else "desc")
                    }
                    is StatusFilter -> filter.toUriPart()?.let { addQueryParameter("status", it) }
                    is TypeFilter -> filter.toUriPart()?.let { addQueryParameter("country", it) }
                    is FormatFilter -> filter.toUriPart()?.let { addQueryParameter("format", it) }
                    is ContentFilter -> filter.toUriPart()?.let { addQueryParameter("content", it) }
                    is LanguageFilter -> filter.toUriPart()?.let { addQueryParameter("language", it) }
                    is YearFilter -> filter.state.toIntOrNull()?.let { addQueryParameter("year", it.toString()) }
                    is GenreFilter -> {
                        filter.included.takeIf { it.isNotEmpty() }?.let { addQueryParameter("genres", it.joinToString(",")) }
                        filter.excluded.takeIf { it.isNotEmpty() }?.let { addQueryParameter("exclude_genres", it.joinToString(",")) }
                    }
                    else -> {}
                }
            }
        }.build()

        val result = client.get(url, Fetch.XHR).parseAs<LunarSearchResponse>()
        return MangasPage(
            // The site lists blank placeholder rows
            mangas = result.manga.filter { it.slug.isNotEmpty() }.map { it.toSManga() },
            hasNextPage = result.page < result.totalPages,
        )
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        if (segments.size < 2 || segments[0] != "manga") return null

        val manga = SManga.create().apply { this.url = "/manga/${segments[1]}" }
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val slug = manga.url.substringAfterLast("/")

        return SMangaUpdate(
            manga = { if (fetchDetails) fetchMangaDetails(slug) else manga },
            chapters = { if (fetchChapters) fetchChapterList(slug) else chapters },
        )
    }

    private suspend fun fetchMangaDetails(slug: String): SManga {
        val url = apiUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/manga/title")
            .addPathSegment(slug)
            .build()

        return client.get(url, Fetch.XHR).parseAs<LunarMangaResponse>().manga.toSManga()
    }

    override val supportsRelatedMangas = true

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        val url = apiUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/manga")
            .addPathSegment(manga.url.substringAfterLast("/"))
            .addPathSegment("similar")
            .addQueryParameter("limit", "18")
            .build()
        return client.get(url, Fetch.XHR).parseAs<LunarSimilarResponse>().data.map { it.toSManga() }
    }

    private suspend fun fetchChapterList(slug: String): List<SChapter> {
        val passwordUrl = apiUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/manga/password/info")
            .addPathSegment(slug)
            .build()
        val requestUrl = apiUrl.toHttpUrl().newBuilder()
            .addPathSegments("api/manga")
            .addPathSegment(slug)
            .build()
        val (passwordInfo, result) = coroutineScope {
            val passwordInfo = async { client.get(passwordUrl, Fetch.XHR).parseAs<LunarPasswordInfoResponse>() }
            val result = async { client.get(requestUrl, Fetch.XHR).parseAs<LunarChapterListResponse>() }
            passwordInfo.await() to result.await()
        }

        return result.data.filter {
            lang == "all" || it.language == lang
        }.map { chapter ->
            val isLocked = passwordInfo.hasSeriesPassword ||
                passwordInfo.chapterPasswords.any {
                    it.chapterNumber == chapter.chapter && (it.language == null || it.language == chapter.language)
                }
            chapter.toSChapter(slug, isLocked, showLanguage = lang == "all")
        }.reversed()
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = getChapterUrl(chapter).toHttpUrl()
        val (slug, chapterNumber) = chapterUrl.pathSegments.takeLast(2)
        val language = chapterUrl.queryParameter("lang") ?: "en"
        val reader = javaClass.getResource(READER_SCRIPT)!!.readText()
        val args = listOf(slug, chapterNumber, language).joinToString { it.toJsonString() } +
            ", ${DECOY_IMAGE_PATHS.toJsonString()}"
        val script = { step: Int -> "($reader)($args, $step)" }

        val state = readerMutex.withLock { readerTab().read(chapterUrl.toString(), script) }

        val loaded = when {
            state.price != null -> {
                if (!autoUnlock) {
                    val balance = state.balance?.let { ", balance $it" }.orEmpty()
                    error(
                        "This chapter is unlocked with ad points (price ${state.price}$balance). " +
                            "Turn on \"Auto-unlock with ad points\" in the extension settings, or unlock it in WebView.",
                    )
                }
                unlock(slug, chapterNumber, language, state.price, state.balance ?: 0)
                readerMutex.withLock { readerTab().read(chapterUrl.toString(), script) }
                    .takeIf { it.pages != null } ?: error("Unlocked, but the chapter did not load. Open it in WebView.")
            }
            state.reason != null -> error(if ("account" in state.reason) LOGIN_MESSAGE else state.message ?: state.reason)
            else -> state
        }

        pruneOldVeils()
        return loaded.pages.orEmpty().mapIndexed { index, page ->
            val fragment = page.tiles.takeIf { it.isNotEmpty() }?.let { tiles ->
                val key = UUID.randomUUID().toString()
                File(veilCacheDir, key).writeText(LunarVeilCache(tiles).toJsonString())
                "$VEIL_FRAGMENT_PREFIX$key"
            }
            val url = page.url.toHttpUrl().newBuilder().fragment(fragment).build()
            Page(index, imageUrl = url.toString())
        }
    }

    private fun pruneOldVeils() {
        val cutoff = (Clock.System.now() - VEIL_CACHE_TTL).toEpochMilliseconds()
        veilCacheDir.listFiles()?.forEach { file ->
            if (file.lastModified() < cutoff) file.delete()
        }
    }

    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).newBuilder()
        .tag(Page::class.java, page)
        .build()

    private suspend fun unlock(slug: String, chapter: String, language: String, price: Int, balance: Int) {
        var points = balance
        var attempts = 0
        while (points < price) {
            if (attempts++ >= MAX_EARN_ATTEMPTS) error("Not enough ad points yet ($points of $price). Try again shortly.")
            val earned = earnPoints()
            if (earned == null || earned <= points) error("Could not earn ad points right now ($points of $price). Try again shortly.")
            points = earned
        }

        val buyUrl = apiUrl.toHttpUrl().newBuilder().addPathSegments("api/points-lock/buy").build()
        val body = LunarBuyBody("manga", slug, chapter, language).toJsonRequestBody()
        val result = client.post(buyUrl, Fetch.XHR, body, ensureSuccess = false).parseAs<LunarBuyResponse>()
        if (!result.success) error(result.error ?: "Could not unlock this chapter")
    }

    private suspend fun earnPoints(): Int? {
        val grantUrl = baseUrl.toHttpUrl().newBuilder().addPathSegments("px/q").addQueryParameter("p", "1").build()
        val report = "$AD_ZONE:${Clock.System.now().toEpochMilliseconds()}".toRequestBody(TEXT_MEDIA_TYPE)
        val grant = client.post(grantUrl, Fetch.XHR, report, ensureSuccess = false).use { response ->
            if (!response.isSuccessful) return null
            decodeGrant(response.body.string())
        } ?: return null

        val heartbeatUrl = apiUrl.toHttpUrl().newBuilder().addPathSegments("api/presence/heartbeat").build()
        val banked = client.post(heartbeatUrl, Fetch.XHR, LunarHeartbeatBody(grant).toJsonRequestBody(), ensureSuccess = false).use { it.code }
        if (banked == 401) error(LOGIN_MESSAGE)
        if (banked !in 200..299) return null

        val pointsUrl = apiUrl.toHttpUrl().newBuilder().addPathSegments("api/ads/points").build()
        return client.get(pointsUrl, Fetch.XHR).parseAs<LunarAdPoints>().points
    }

    private fun decodeGrant(raw: String): String? {
        val bytes = Base64.decode(raw.trim(), Base64.DEFAULT)
        if (bytes.size < 4) return null
        val decoded = CharArray(bytes.size) { i ->
            val key = if (i < 4) 0 else bytes[(i - 4) % 4].toInt() and 0xFF
            ((bytes[i].toInt() and 0xFF) xor key).toChar()
        }
        return GRANT_REGEX.find(String(decoded))?.value
    }

    private val readerMutex = Mutex()

    private val tabScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var tab: ReaderTab? = null

    private fun readerTab(): ReaderTab = tab?.takeUnless { it.closed } ?: ReaderTab().also { tab = it }

    // One reader tab, kept between chapters
    private inner class ReaderTab {
        private val ready = CompletableDeferred<WebViewScope<Unit>>()

        @Volatile
        private var navigations = 0

        @Volatile
        private var lastUsed = TimeSource.Monotonic.markNow()

        @Volatile
        private var failure: Throwable? = null

        @Volatile
        private var resourceError: String? = null

        @Volatile
        var closed = false
            private set

        init {
            tabScope.launch {
                try {
                    runWebView<Unit>(TAB_TIMEOUT) {
                        userAgent = userAgent.replace(WV_UA_REGEX, "").replace("Version/4.0 ", "")
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        configureNativeWebView()
                        onPageStarted { if (it != "about:blank") navigations++ }
                        onPageFinished { ready.complete(this) }
                        onReceivedError { request, error ->
                            val host = request.url.host.orEmpty()
                            val desc = error.description?.toString().orEmpty()
                            if (host in WATCHED_HOSTS && !desc.contains("ERR_ABORTED", ignoreCase = true)) {
                                resourceError = "$host: $desc (${error.errorCode})"
                            }
                        }
                        interceptRequest(::intercept)
                        injectAtDocumentStart(HOOK_SCRIPT, setOf(baseUrl))
                        poll(IDLE_TIMEOUT / 4) {
                            if (lastUsed.elapsedNow() > IDLE_TIMEOUT) resolve(Unit)
                        }
                        loadData(baseUrl, """<link rel="icon" href="data:,">""")
                    }
                } catch (e: Throwable) {
                    failure = e
                    ready.completeExceptionally(e)
                } finally {
                    closed = true
                }
            }
        }

        @OptIn(NativeWebViewApi::class)
        private fun WebViewScope<Unit>.configureNativeWebView() {
            withNativeWebView { webView ->
                CookieManager.getInstance().apply {
                    setAcceptCookie(true)
                    setAcceptThirdPartyCookies(webView, true)
                }
                webView.settings.databaseEnabled = true
            }
        }

        // Page images stay with the app; 64x64 satisfies the site's naturalWidth > 32 check without tripping 1x1 traps
        private fun intercept(request: WebResourceRequest): WebResourceResponse? {
            val host = request.url.host
            val accept = request.requestHeaders.entries.firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value
            if (accept?.startsWith("image/") != true ||
                (host != CDN_HOST && host != apiHost && host != LEGACY_API_HOST)
            ) {
                return null
            }
            return WebResourceResponse(
                "image/png",
                null,
                200,
                "OK",
                mapOf("Access-Control-Allow-Origin" to "*"),
                ByteArrayInputStream(PLACEHOLDER_PNG),
            )
        }

        suspend fun read(url: String, script: (step: Int) -> String): LunarReaderState {
            val scope = ready.await()
            val before = navigations
            resourceError = null
            scope.evaluateJs("location.assign(${url.toJsonString()})")

            var deadline = TimeSource.Monotonic.markNow() + READ_TIMEOUT
            var checkSince: TimeMark? = null
            var step = 0
            var passVeils = -1
            var pagesSince: TimeMark? = null
            var shown = false
            var sawDecoy = false
            var lastState: LunarReaderState? = null
            try {
                while (true) {
                    if (closed) throw failure as? IOException ?: IOException("The reader was closed, try again", failure)
                    lastUsed = TimeSource.Monotonic.markNow()
                    val state = if (navigations > before) scope.evaluate(script(step))?.parseAs<LunarReaderState?>() else null
                    if (state != null) lastState = state
                    if (state?.pages != null && !state.pendingVeil) {
                        sawDecoy = false
                        val since = if (state.veilCount != passVeils) {
                            passVeils = state.veilCount
                            TimeSource.Monotonic.markNow().also { pagesSince = it }
                        } else {
                            pagesSince ?: TimeSource.Monotonic.markNow().also { pagesSince = it }
                        }
                        // All pages collected and veil tiles settled after reaching the bottom
                        if (state.bottom && since.elapsedNow() >= VEIL_SETTLE) return state
                        if (!state.bottom) step++
                    } else if (state != null && state.total > 0) {
                        if (state.decoy) sawDecoy = true
                        if (state.pendingVeil) pagesSince = null
                        step = if (state.bottom) 0 else step + 1
                    } else if (state != null && (state.price != null || state.reason != null)) {
                        return state
                    } else if (state?.decoy == true) {
                        sawDecoy = true
                    }
                    if (state?.check == true) {
                        val since = checkSince ?: TimeSource.Monotonic.markNow().also { checkSince = it }
                        if (since.elapsedNow() >= CHECK_GRACE) {
                            if (!shown) deadline = TimeSource.Monotonic.markNow() + CHECK_TIMEOUT
                            shown = withContext(Dispatchers.Main) { scope.showToUser(if (state.turnstile) TURNSTILE_AREA else state.area) }
                            if (!shown) throw IOException("Open the chapter in WebView to pass the site's check")
                        }
                    } else if (state != null && shown) {
                        scope.hideFromUser()
                        shown = false
                        checkSince = null
                        deadline = TimeSource.Monotonic.markNow() + READ_TIMEOUT
                    }
                    if (deadline.hasPassedNow()) {
                        val baseMsg = if (sawDecoy) DECOY_IMAGE_MESSAGE else "The chapter did not load, open it in WebView"
                        val stateDetail = lastState?.let {
                            "${it.total} ${it.diag ?: ""} i${it.mounted} c${it.collected} v${it.veilCount} ${it.path}".trim()
                        } ?: "nav=${navigations > before} noState"
                        val detail = listOfNotNull(resourceError, stateDetail).joinToString("; ")
                        throw IOException("$baseMsg [$detail]")
                    }
                    delay(POLL_INTERVAL)
                }
            } catch (e: Throwable) {
                if (sawDecoy) scope.evaluateJs("indexedDB.deleteDatabase('lunar-serenity')")
                closed = true
                scope.resolve(Unit)
                throw e
            } finally {
                if (shown) scope.hideFromUser()
                if (!closed) scope.evaluateJs("location.replace('about:blank')")
            }
        }

        private suspend fun WebViewScope<Unit>.evaluate(script: String): String? = withTimeoutOrNull(SCRIPT_TIMEOUT) {
            suspendCancellableCoroutine { continuation -> evaluateJs(script) { continuation.resume(it) } }
        }
    }

    override val supportsFilterFetching = true

    override suspend fun fetchFilterData(): JsonElement {
        val url = apiUrl.toHttpUrl().newBuilder().addPathSegments("api/manga/search/facets").build()
        return client.get(url, Fetch.XHR).parseAs<JsonElement>()
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        buildList {
            add(SortFilter())
            add(StatusFilter())
            add(TypeFilter())
            add(FormatFilter())
            add(ContentFilter())
            if (lang == "all") add(LanguageFilter())
            add(YearFilter())
            data?.parseAs<LunarFacetsDto>()?.tags?.takeIf { it.isNotEmpty() }?.let { tags -> add(GenreFilter(tags.map { it.name })) }
        },
    )

    companion object {
        private const val LOGIN_MESSAGE = "Log in via WebView to read chapters"
        private const val CDN_HOST = "vault.lunarx.cz"
        private const val LEGACY_API_HOST = "api.lunarx.cz"
        private const val CAP_HOST = "cap.lunarx.cz"
        private val WV_UA_REGEX = Regex(""";\s*wv\b""")
        private val WATCHED_HOSTS = setOf(CDN_HOST, LEGACY_API_HOST, CAP_HOST, "api.lunarx.lol", "lunarx.lol", "js.hcaptcha.com", "hcaptcha.com")
        private const val READER_SCRIPT = "/assets/lunar-reader.js"
        private val TAB_TIMEOUT = 24.hours
        private val IDLE_TIMEOUT = 30.minutes
        private val READ_TIMEOUT = 90.seconds
        private val CHECK_TIMEOUT = 3.minutes
        private val CHECK_GRACE = 1.seconds
        private val POLL_INTERVAL = 500.milliseconds
        private val SCRIPT_TIMEOUT = 10.seconds
        private val VEIL_SETTLE = 2.seconds
        private val VEIL_CACHE_TTL = 1.hours
        private const val AD_ZONE = 11766012
        private val TEXT_MEDIA_TYPE = "text/plain".toMediaType()
        private val PLACEHOLDER_PNG = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAYAAACqaXHeAAAAAXNSR0IArs4c6QAAAARnQU1BAACxjwv8YQUAAAAJcEhZcwAADsMAAA7DAcdvqGQAAAAnSURBVHhe7cEBDQAAAMKg909tDjcgAAAAAAAAAAAAAAAAAAAA4FwNQEAAAQtzTh0AAAAASUVORK5CYII=",
            Base64.DEFAULT,
        )
        private val HOOK_SCRIPT = """
            (() => {
                const HOOK_KEY = Symbol.for('__lunarReaderHook');
                if (window[HOOK_KEY]) return;
                try {
                    Object.defineProperty(Document.prototype, 'hidden', { get: () => false, configurable: true });
                    Object.defineProperty(Document.prototype, 'visibilityState', { get: () => 'visible', configurable: true });
                } catch {}
                if (typeof Storage !== 'undefined') {
                    const origGetItem = Storage.prototype.getItem;
                    Storage.prototype.getItem = function (key) {
                        const val = origGetItem.apply(this, arguments);
                        if (val && key === 'mangaReaderSettings') {
                            try {
                                if (this === window.localStorage) {
                                    const parsed = JSON.parse(val);
                                    if (parsed && typeof parsed === 'object') {
                                        parsed.canvasRenderingEnabled = false;
                                        parsed.onePageViewEnabled = false;
                                        parsed.imageQuality = 100;
                                        return JSON.stringify(parsed);
                                    }
                                }
                            } catch {}
                        }
                        return val;
                    };
                }
                // Blink's compositor suspends native IntersectionObserver in an unattached WebView; compute from layout geometry instead.
                const ioInstances = new Set();
                let ioTimer = null;
                let ioHits = 0;
                function parseRootMargin(str, rw, rh) {
                    const tokens = String(str || '0px').trim().split(/\s+/).filter(Boolean).map((tok) => {
                        const m = tok.match(/^(-?[\d.]+)(px|%)?$/i);
                        const num = m ? Number.parseFloat(m[1]) : 0;
                        return { val: Number.isFinite(num) ? num : 0, pct: m?.[2] === '%' };
                    });
                    const t = tokens[0] || { val: 0, pct: false };
                    const r = tokens[1] || t;
                    const b = tokens[2] || t;
                    const l = tokens[3] || r;
                    return {
                        top: t.pct ? (t.val / 100) * rh : t.val,
                        right: r.pct ? (r.val / 100) * rw : r.val,
                        bottom: b.pct ? (b.val / 100) * rh : b.val,
                        left: l.pct ? (l.val / 100) * rw : l.val,
                    };
                }
                function evaluateObserver(obs) {
                    let rootRect;
                    const root = obs.root;
                    if (root && root.nodeType === 1 && typeof root.getBoundingClientRect === 'function') {
                        rootRect = root.getBoundingClientRect();
                    } else {
                        const vw = window.innerWidth || document.documentElement?.clientWidth || 1080;
                        const vh = window.innerHeight || document.documentElement?.clientHeight || 2400;
                        rootRect = { top: 0, left: 0, right: vw, bottom: vh, width: vw, height: vh };
                    }
                    const m = parseRootMargin(obs.rootMargin, rootRect.width, rootRect.height);
                    const bounds = {
                        top: rootRect.top - m.top,
                        left: rootRect.left - m.left,
                        right: rootRect.right + m.right,
                        bottom: rootRect.bottom + m.bottom,
                    };
                    bounds.width = Math.max(0, bounds.right - bounds.left);
                    bounds.height = Math.max(0, bounds.bottom - bounds.top);
                    const minT = obs._minThreshold;
                    const entries = [];
                    for (const target of [...obs._targets]) {
                        if (!obs._targets.has(target)) continue;
                        const connected = target && (typeof target.isConnected !== 'boolean' || target.isConnected);
                        let tRect = { top: 0, left: 0, right: 0, bottom: 0, width: 0, height: 0 };
                        let hasBox = false;
                        if (connected && typeof target.getBoundingClientRect === 'function') {
                            tRect = target.getBoundingClientRect();
                            const rectsLen = typeof target.getClientRects === 'function' ? target.getClientRects().length : 1;
                            hasBox = tRect.width > 0 || tRect.height > 0 || rectsLen > 0;
                        }
                        let isIntersecting = false;
                        let ratio = 0;
                        let iRect = { top: 0, left: 0, right: 0, bottom: 0, width: 0, height: 0 };
                        if (hasBox) {
                            const left = Math.max(bounds.left, tRect.left);
                            const top = Math.max(bounds.top, tRect.top);
                            const right = Math.min(bounds.right, tRect.right);
                            const bottom = Math.min(bounds.bottom, tRect.bottom);
                            const iw = Math.max(0, right - left);
                            const ih = Math.max(0, bottom - top);
                            const area = tRect.width * tRect.height;
                            if (area > 0) {
                                ratio = Math.min(1, (iw * ih) / area);
                                isIntersecting = iw > 0 && ih > 0 && (minT === 0 ? true : ratio >= minT);
                            } else if (right >= left && bottom >= top) {
                                ratio = 1;
                                isIntersecting = true;
                            }
                            if (isIntersecting) {
                                iRect = { top, left, right, bottom, width: iw, height: ih };
                            }
                        }
                        if (obs._last.get(target) !== isIntersecting) {
                            obs._last.set(target, isIntersecting);
                            if (isIntersecting) ioHits++;
                            entries.push({
                                target,
                                isIntersecting,
                                intersectionRatio: ratio,
                                boundingClientRect: tRect,
                                intersectionRect: iRect,
                                rootBounds: bounds,
                                time: typeof performance !== 'undefined' ? performance.now() : Date.now(),
                            });
                        }
                    }
                    if (entries.length) {
                        try { obs._cb(entries, obs); } catch {}
                    }
                }
                function flushAllObservers() {
                    if (ioInstances.size === 0) return;
                    for (const obs of [...ioInstances]) evaluateObserver(obs);
                }
                function scheduleIoFlush() {
                    if (!ioTimer && typeof setTimeout === 'function') {
                        ioTimer = setTimeout(() => {
                            ioTimer = null;
                            flushAllObservers();
                        }, 16);
                    }
                }
                window.IntersectionObserver = class {
                    constructor(cb, options = {}) {
                        this._cb = cb;
                        this.root = options?.root ?? null;
                        this.rootMargin = String(options?.rootMargin ?? '0px 0px 0px 0px');
                        const rawT = Array.isArray(options?.threshold) ? options.threshold : [options?.threshold ?? 0];
                        this.thresholds = rawT.length ? rawT : [0];
                        this._minThreshold = Math.min(...this.thresholds);
                        this._targets = new Set();
                        this._last = new WeakMap();
                    }
                    observe(target) {
                        if (!target || this._targets.has(target)) return;
                        this._targets.add(target);
                        ioInstances.add(this);
                        scheduleIoFlush();
                    }
                    unobserve(target) {
                        this._targets.delete(target);
                        this._last.delete(target);
                        if (this._targets.size === 0) ioInstances.delete(this);
                    }
                    disconnect() {
                        this._targets.clear();
                        this._last = new WeakMap();
                        ioInstances.delete(this);
                    }
                    takeRecords() { return []; }
                };
                if (typeof window.addEventListener === 'function') {
                    window.addEventListener('scroll', scheduleIoFlush, { passive: true, capture: true });
                    window.addEventListener('resize', scheduleIoFlush, { passive: true });
                }
                if (typeof setInterval === 'function') {
                    setInterval(flushAllObservers, 250);
                }
                const origToDataURL = HTMLCanvasElement.prototype.toDataURL;
                const origDrawImage = CanvasRenderingContext2D.prototype.drawImage;
                const origFetch = window.fetch;
                const origPostMessage = typeof Worker !== 'undefined' ? Worker.prototype.postMessage : null;
                const readyCanvases = new WeakSet();
                const captureCache = new WeakMap();
                const wrappedWorkers = new WeakSet();
                const pendingWorkerIds = new Set();
                let pendingFetchVeils = 0;

                CanvasRenderingContext2D.prototype.drawImage = function (image) {
                    if (
                        image instanceof HTMLImageElement &&
                        arguments.length >= 5 &&
                        arguments[3] === 1 &&
                        arguments[4] === 1 &&
                        typeof image.src === 'string' &&
                        image.src.startsWith('data:image/svg+xml')
                    ) {
                        return;
                    }
                    const result = origDrawImage.apply(this, arguments);
                    if (this && this.canvas) {
                        readyCanvases.add(this.canvas);
                        captureCache.delete(this.canvas);
                    }
                    return result;
                };

                if (typeof origFetch === 'function') {
                    window.fetch = function (input, init) {
                        const url = typeof input === 'string' ? input : (input && input.url) || '';
                        const track = Boolean(
                            init &&
                            init.credentials === 'omit' &&
                            !url.includes('/api/') &&
                            (url.includes('/mangas/') || url.includes('.svg')),
                        );
                        if (track) pendingFetchVeils++;
                        return origFetch.apply(this, arguments).finally(() => {
                            if (track && pendingFetchVeils > 0) pendingFetchVeils--;
                        });
                    };
                }

                if (origPostMessage) {
                    Worker.prototype.postMessage = function (message) {
                        const id = message && (message.op === 'measure' || message.op === 'tile' || message.op === 'patch')
                            ? message.id
                            : null;
                        if (typeof id === 'number') {
                            pendingWorkerIds.add(id);
                            if (!wrappedWorkers.has(this) && typeof this.addEventListener === 'function') {
                                wrappedWorkers.add(this);
                                this.addEventListener('message', (ev) => {
                                    if (ev && ev.data && typeof ev.data.id === 'number') {
                                        pendingWorkerIds.delete(ev.data.id);
                                    }
                                });
                                this.addEventListener('error', () => pendingWorkerIds.clear());
                            }
                        }
                        return origPostMessage.apply(this, arguments);
                    };
                }

                Object.defineProperty(window, HOOK_KEY, {
                    value: {
                        flushObservers: flushAllObservers,
                        ioInfo: () => {
                            let targets = 0;
                            for (const obs of ioInstances) targets += obs._targets.size;
                            return ioInstances.size + ':' + targets + ':' + ioHits;
                        },
                        isReady: (canvas) => readyCanvases.has(canvas),
                        hasPending: () => pendingFetchVeils > 0 || pendingWorkerIds.size > 0,
                        capture: (canvas) => {
                            if (!readyCanvases.has(canvas) || !canvas.width || !canvas.height) return null;
                            const cached = captureCache.get(canvas);
                            if (cached) return cached;
                            try {
                                const webp = origToDataURL.call(canvas, 'image/webp', 0.92);
                                const out = webp.startsWith('data:image/webp') ? webp : origToDataURL.call(canvas, 'image/png');
                                captureCache.set(canvas, out);
                                return out;
                            } catch {
                                return null;
                            }
                        },
                    },
                    enumerable: false,
                    configurable: false,
                    writable: false,
                });
            })();
        """.trimIndent()

        private const val AUTHORIZATION = "Authorization"
        private const val PREF_AUTO_UNLOCK = "auto_unlock_points"
        private const val MAX_EARN_ATTEMPTS = 3
        private val GRANT_REGEX = Regex("""[0-9]{13}\.[A-Za-z0-9_-]{16}\.[A-Za-z0-9_-]{43}""")
    }

    private val autoUnlock get() = preferences.getBoolean(PREF_AUTO_UNLOCK, false)
}
