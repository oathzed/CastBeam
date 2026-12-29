package com.example.browser

import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.WebResourceResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.TimeUnit

private const val TAG = "AdBlockEngine"
private const val FILTER_DIR_NAME = "ublock_filters"
private const val META_FILE_NAME = "meta.json"
private const val REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L
private const val MAX_FILTER_BYTES = 8 * 1024 * 1024 // 8 MB per list guard

enum class AdResourceType {
    MAIN_FRAME,
    SUBDOCUMENT,
    SCRIPT,
    STYLESHEET,
    IMAGE,
    MEDIA,
    XHR,
    OTHER
}

data class AdBlockFilterListStatus(
    val id: String,
    val name: String,
    val url: String,
    val ruleCount: Int = 0,
    val cached: Boolean = false
)

data class AdBlockStats(
    val networkRuleCount: Int = 0,
    val cosmeticRuleCount: Int = 0,
    val isUpdating: Boolean = false,
    val lastUpdatedAtMs: Long = 0L,
    val totalBlockedSession: Int = 0,
    val filterLists: List<AdBlockFilterListStatus> = emptyList(),
    val lastError: String? = null
)

/**
 * uBlock Origin–compatible network + cosmetic filter engine for CastBeam's built-in WebView browser.
 *
 * Features:
 * - Instant zero-latency built-in baseline filter rules (ads, trackers, VAST/IMA video ads, popunders)
 * - Background download & 24h local cache of official uBlock Origin `uAssetsCDN` filter lists
 *   (`filters.min.txt`, `quick-fixes.min.txt`, `badware.min.txt`, `easylist.txt`, `easyprivacy.txt`)
 * - 4-byte packed-ASCII hash indexing + domain-suffix trie lookups for sub-millisecond
 *   `shouldInterceptRequest` filtering without regex bottlenecks
 * - Exception (`@@`), `$third-party`, `$domain=`, resource-type options, cosmetic CSS injection (`##`),
 *   and popup/redirect shielding
 */
object AdBlockEngine {

    private data class RemoteFilterSource(
        val id: String,
        val name: String,
        val fileName: String,
        val url: String
    )

    private val OFFICIAL_SOURCES = listOf(
        RemoteFilterSource(
            id = "ubo_filters",
            name = "uBlock Filters – Ads",
            fileName = "filters.min.txt",
            url = "https://ublockorigin.github.io/uAssetsCDN/filters/filters.min.txt"
        ),
        RemoteFilterSource(
            id = "ubo_quick_fixes",
            name = "uBlock Filters – Quick fixes",
            fileName = "quick-fixes.min.txt",
            url = "https://ublockorigin.github.io/uAssetsCDN/filters/quick-fixes.min.txt"
        ),
        RemoteFilterSource(
            id = "ubo_badware",
            name = "uBlock Filters – Badware risks",
            fileName = "badware.min.txt",
            url = "https://ublockorigin.github.io/uAssetsCDN/filters/badware.min.txt"
        ),
        RemoteFilterSource(
            id = "easylist",
            name = "EasyList",
            fileName = "easylist.txt",
            url = "https://ublockorigin.github.io/uAssetsCDN/thirdparties/easylist.txt"
        ),
        RemoteFilterSource(
            id = "easyprivacy",
            name = "EasyPrivacy",
            fileName = "easyprivacy.txt",
            url = "https://ublockorigin.github.io/uAssetsCDN/thirdparties/easyprivacy.txt"
        )
    )

    private const val OPT_THIRD_PARTY = 1 shl 0
    private const val OPT_FIRST_PARTY = 1 shl 1
    private const val OPT_SCRIPT = 1 shl 2
    private const val OPT_IMAGE = 1 shl 3
    private const val OPT_STYLESHEET = 1 shl 4
    private const val OPT_XHR = 1 shl 5
    private const val OPT_SUBDOCUMENT = 1 shl 6
    private const val OPT_MEDIA = 1 shl 7
    private const val OPT_POPUP = 1 shl 8
    private const val OPT_OTHER = 1 shl 9
    private const val OPT_TYPE_MASK = OPT_SCRIPT or OPT_IMAGE or OPT_STYLESHEET or OPT_XHR or OPT_SUBDOCUMENT or OPT_MEDIA or OPT_OTHER

    private val EXPLICIT_VIDEO_AD_HOSTS = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "imasdk.googleapis.com",
        "adservice.google.com",
        "spotxchange.com",
        "springserve.com",
        "innovid.com",
        "moatads.com",
        "exoclick.com",
        "exosrv.com",
        "realsrv.com",
        "juicyads.com",
        "trafficjunky.com",
        "trafficjunky.net",
        "adsterra.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "hilltopads.com",
        "monetag.com",
        "clickadu.com",
        "effectivegatecpm.com",
        "highperformanceformat.com",
        "profitableratecpm.com",
        "onclickalgo.com",
        "onclickmax.com",
        "onclicksuper.com",
        "pushame.com",
        "pushance.com"
    )

    private val EXPLICIT_VIDEO_AD_PATH_REGEX = Regex(
        """(/(adserver|vast|vpaid|ima3|preroll|pre[-_]?roll|midroll|postroll)([/?#._-]|$)|/ads([/?#]|$)|1x1\.(mp4|webm|gif))""",
        RegexOption.IGNORE_CASE
    )

    private val SAFE_MEDIA_HOST_HINT_REGEX = Regex(
        """\.(m3u8|m3u|mpd|ism|isml|mp4|m4v|mkv|webm|flv|ts|m2ts|mts|m4s|cmfv|cmfa)(?:$|[/?#&])""",
        RegexOption.IGNORE_CASE
    )

    private data class HostRule(
        val optionsMask: Int = 0,
        val excludedTypeMask: Int = 0,
        val includeDomains: List<String> = emptyList(),
        val excludeDomains: List<String> = emptyList()
    )

    private data class PatternRule(
        val pattern: String,
        val compiledRegex: Regex?,
        val optionsMask: Int = 0,
        val excludedTypeMask: Int = 0,
        val includeDomains: List<String> = emptyList(),
        val excludeDomains: List<String> = emptyList(),
        val anchorHost: String? = null
    )

    private class FilterSnapshot(
        val blockHosts: HashMap<String, List<HostRule>>,
        val allowHosts: HashMap<String, List<HostRule>>,
        val blockHostPatterns: HashMap<String, List<PatternRule>>,
        val allowHostPatterns: HashMap<String, List<PatternRule>>,
        val blockUrlBuckets: HashMap<Int, List<PatternRule>>,
        val allowUrlBuckets: HashMap<Int, List<PatternRule>>,
        val genericCosmetics: List<String>,
        val domainCosmetics: HashMap<String, List<String>>,
        val domainCosmeticExceptions: HashMap<String, List<String>>,
        val networkRuleCount: Int,
        val cosmeticRuleCount: Int
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updateMutex = Mutex()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val TRANSPARENT_1X1_GIF = byteArrayOf(
        0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0x01, 0x00, 0x01, 0x00,
        0x80.toByte(), 0x00, 0x00, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        0x00, 0x00, 0x00, 0x21, 0xF9.toByte(), 0x04, 0x01, 0x00, 0x00,
        0x00, 0x00, 0x2C, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01,
        0x00, 0x00, 0x02, 0x02, 0x44, 0x01, 0x00, 0x3B
    )

    // Built-in baseline ruleset so uBlock-style protection works immediately before remote lists sync
    private val BASELINE_FILTER_RULES = """
        ! CastBeam built-in uBlock Origin baseline rules
        ||googlesyndication.com^
        ||pagead2.googlesyndication.com^
        ||doubleclick.net^
        ||googleadservices.com^
        ||adservice.google.com^
        ||google-analytics.com^
        ||googletagmanager.com^
        ||imasdk.googleapis.com^
        ||s0.2mdn.net^
        ||popads.net^
        ||popcash.net^
        ||propellerads.com^
        ||adsterra.com^
        ||effectivegatecpm.com^
        ||highperformanceformat.com^
        ||profitableratecpm.com^
        ||exoclick.com^
        ||exosrv.com^
        ||realsrv.com^
        ||syndication.exoclick.com^
        ||monetag.com^
        ||hilltopads.com^
        ||clickadu.com^
        ||juicyads.com^
        ||trafficjunky.com^
        ||trafficjunky.net^
        ||taboola.com^
        ||outbrain.com^
        ||mgid.com^
        ||criteo.com^
        ||criteo.net^
        ||pubmatic.com^
        ||adnxs.com^
        ||rubiconproject.com^
        ||openx.net^
        ||casalemedia.com^
        ||smartadserver.com^
        ||moatads.com^
        ||scorecardresearch.com^
        ||quantserve.com^
        ||demdex.net^
        ||omtrdc.net^
        ||spotxchange.com^
        ||springserve.com^
        ||innovid.com^
        ||adroll.com^
        ||histats.com^
        ||statcounter.com^
        ||clarity.ms^
        ||hotjar.com^
        ||mc.yandex.ru^
        ||an.yandex.ru^
        ||onclickalgo.com^
        ||onclickmax.com^
        ||onclicksuper.com^
        ||pushame.com^
        ||pushance.com^
        ||acscdn.com^
        ||amung.us^
        ||whos.amung.us^
        ||adserver.*^
        ||bannerflow.com^
        ||adform.net^
        ||adsafeprotected.com^
        ||doubleverify.com^
        ||amazon-adsystem.com^
        /pagead/js/
        /pagead/ads?
        /vast.xml
        /vpaid.js
        /adserver/
        /popunder.js
        /preroll.mp4
        ##.adsbygoogle
        ##ins.adsbygoogle
        ##[id^="google_ads_iframe"]
        ##[id^="div-gpt-ad"]
        ##.ad-banner
        ##.ad-container
        ##.ad-wrapper
        ##.exo-ad
        ##.mgid-widget
        ##.taboola-widget
        ##.outbrain-widget
    """.trimIndent()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var snapshot: FilterSnapshot = compileRules(listOf(BASELINE_FILTER_RULES))

    private val _stats = MutableStateFlow(
        AdBlockStats(
            networkRuleCount = snapshot.networkRuleCount,
            cosmeticRuleCount = snapshot.cosmeticRuleCount,
            filterLists = OFFICIAL_SOURCES.map {
                AdBlockFilterListStatus(id = it.id, name = it.name, url = it.url)
            }
        )
    )
    val stats: StateFlow<AdBlockStats> = _stats.asStateFlow()

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        if (appContext != null) return
        appContext = ctx

        scope.launch {
            kotlinx.coroutines.delay(500L)
            loadCachedAndMaybeRefresh(ctx, forceRefresh = false)
        }
    }

    fun forceRefreshFilters() {
        val ctx = appContext ?: return
        scope.launch {
            loadCachedAndMaybeRefresh(ctx, forceRefresh = true)
        }
    }

    private suspend fun loadCachedAndMaybeRefresh(context: Context, forceRefresh: Boolean) {
        updateMutex.withLock {
            val dir = File(context.filesDir, FILTER_DIR_NAME).apply { mkdirs() }
            val metaFile = File(dir, META_FILE_NAME)
            var lastUpdatedMs = readLastUpdatedMs(metaFile)

            // 1. Load any already-cached filter files immediately
            rebuildFromCacheDir(dir, lastUpdatedMs, isUpdating = true)

            val needsNetworkRefresh = forceRefresh ||
                (System.currentTimeMillis() - lastUpdatedMs) > REFRESH_INTERVAL_MS ||
                OFFICIAL_SOURCES.any { !File(dir, it.fileName).exists() }

            if (!needsNetworkRefresh) {
                _stats.update { it.copy(isUpdating = false, lastError = null) }
                return
            }

            // 2. Download/refresh official uBlock Origin uAssetsCDN filter lists
            var anyUpdated = false
            var lastFailure: String? = null
            for (source in OFFICIAL_SOURCES) {
                val targetFile = File(dir, source.fileName)
                if (!forceRefresh && targetFile.exists() && (System.currentTimeMillis() - lastUpdatedMs) <= REFRESH_INTERVAL_MS) {
                    continue
                }
                val downloaded = downloadFilterList(source.url, targetFile)
                if (downloaded) {
                    anyUpdated = true
                } else if (!targetFile.exists()) {
                    lastFailure = "Could not download ${source.name}"
                }
            }

            if (anyUpdated) {
                lastUpdatedMs = System.currentTimeMillis()
                writeLastUpdatedMs(metaFile, lastUpdatedMs)
            }

            rebuildFromCacheDir(dir, lastUpdatedMs, isUpdating = false, lastError = lastFailure)
        }
    }

    private fun rebuildFromCacheDir(
        dir: File,
        lastUpdatedMs: Long,
        isUpdating: Boolean,
        lastError: String? = null
    ) {
        val textBlocks = mutableListOf(BASELINE_FILTER_RULES)
        val perSourceStatus = mutableListOf<AdBlockFilterListStatus>()

        for (source in OFFICIAL_SOURCES) {
            val file = File(dir, source.fileName)
            if (file.exists() && file.length() > 0L) {
                val content = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull()
                if (!content.isNullOrBlank()) {
                    textBlocks.add(content)
                    val approxRules = content.lineSequence().count {
                        val t = it.trim()
                        t.isNotEmpty() && !t.startsWith('!') && !t.startsWith('[')
                    }
                    perSourceStatus.add(
                        AdBlockFilterListStatus(
                            id = source.id,
                            name = source.name,
                            url = source.url,
                            ruleCount = approxRules,
                            cached = true
                        )
                    )
                    continue
                }
            }
            perSourceStatus.add(
                AdBlockFilterListStatus(
                    id = source.id,
                    name = source.name,
                    url = source.url,
                    ruleCount = 0,
                    cached = false
                )
            )
        }

        val compiled = compileRules(textBlocks)
        snapshot = compiled
        _stats.update {
            it.copy(
                networkRuleCount = compiled.networkRuleCount,
                cosmeticRuleCount = compiled.cosmeticRuleCount,
                isUpdating = isUpdating,
                lastUpdatedAtMs = lastUpdatedMs,
                filterLists = perSourceStatus,
                lastError = lastError
            )
        }
    }

    private fun downloadFilterList(url: String, targetFile: File): Boolean {
        return try {
            val request = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", "CastBeam/1.0 uBlock-Filter-Client")
                .build()
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return false
                val body = response.body ?: return false
                val len = body.contentLength()
                if (len > MAX_FILTER_BYTES) return false
                val bytes = body.bytes()
                if (bytes.isEmpty() || bytes.size > MAX_FILTER_BYTES) return false
                val temp = File(targetFile.parentFile, "${targetFile.name}.tmp")
                temp.writeBytes(bytes)
                if (targetFile.exists()) targetFile.delete()
                temp.renameTo(targetFile)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Filter download failed for $url", t)
            false
        }
    }

    fun inferResourceType(url: String, acceptHeader: String?, isMainFrame: Boolean): AdResourceType {
        if (isMainFrame) return AdResourceType.MAIN_FRAME
        val accept = acceptHeader.orEmpty().lowercase(Locale.US)
        // Check HTML subdocuments BEFORE "xml" because iframe navigations send
        // "Accept: text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8".
        if (accept.contains("text/html") || accept.contains("application/xhtml+xml")) {
            return AdResourceType.SUBDOCUMENT
        }
        if (accept.contains("text/css")) return AdResourceType.STYLESHEET
        if (accept.contains("image/")) return AdResourceType.IMAGE
        if (accept.contains("video/") || accept.contains("audio/") ||
            accept.contains("mpegurl") || accept.contains("dash+xml") ||
            accept.contains("ms-sstr")
        ) {
            return AdResourceType.MEDIA
        }

        val lowerPath = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        val isJsOrTextAccept = accept.contains("javascript") || accept.startsWith("text/")
        return when {
            lowerPath.endsWith(".js") || lowerPath.endsWith(".mjs") -> AdResourceType.SCRIPT
            lowerPath.endsWith(".css") -> AdResourceType.STYLESHEET
            lowerPath.endsWith(".png") || lowerPath.endsWith(".jpg") || lowerPath.endsWith(".jpeg") ||
                lowerPath.endsWith(".gif") || lowerPath.endsWith(".webp") || lowerPath.endsWith(".svg") ||
                lowerPath.endsWith(".ico") || lowerPath.endsWith(".avif") -> AdResourceType.IMAGE
            lowerPath.endsWith(".ts") && isJsOrTextAccept -> AdResourceType.SCRIPT
            lowerPath.endsWith(".mp4") || lowerPath.endsWith(".m4v") || lowerPath.endsWith(".m3u8") ||
                lowerPath.endsWith(".m3u") || lowerPath.endsWith(".mpd") || lowerPath.endsWith(".ism") ||
                lowerPath.endsWith(".isml") || lowerPath.endsWith(".webm") || lowerPath.endsWith(".mkv") ||
                lowerPath.endsWith(".mov") || lowerPath.endsWith(".avi") || lowerPath.endsWith(".flv") ||
                lowerPath.endsWith(".ts") || lowerPath.endsWith(".m2ts") || lowerPath.endsWith(".mts") ||
                lowerPath.endsWith(".m4s") || lowerPath.endsWith(".cmfv") || lowerPath.endsWith(".cmfa") ||
                lowerPath.endsWith(".aac") || lowerPath.endsWith(".m4a") || lowerPath.endsWith(".mp3") ||
                lowerPath.endsWith(".opus") ||
                url.contains("/ism/manifest", ignoreCase = true) ||
                url.contains("mime=video/", ignoreCase = true) -> AdResourceType.MEDIA
            accept.contains("javascript") -> AdResourceType.SCRIPT
            accept.contains("application/json") || accept.contains("application/xml") || accept.contains("text/xml") -> AdResourceType.XHR
            else -> AdResourceType.OTHER
        }
    }

    fun isExplicitVideoAdUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        val host = extractHost(lower) ?: return false
        if (EXPLICIT_VIDEO_AD_HOSTS.any { isHostOrParent(host, it) }) return true
        return EXPLICIT_VIDEO_AD_PATH_REGEX.containsMatchIn(lower)
    }

    fun shouldBlock(
        requestUrl: String,
        pageUrl: String?,
        resourceType: AdResourceType = AdResourceType.OTHER
    ): Boolean {
        if (resourceType == AdResourceType.MAIN_FRAME) return false
        val lowerUrl = requestUrl.lowercase(Locale.US)
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) return false

        val reqHost = extractHost(lowerUrl) ?: return false
        val pageHost = pageUrl?.let { extractHost(it.lowercase(Locale.US)) }
        val isThirdParty = pageHost != null && !isSameSite(reqHost, pageHost)

        val snap = snapshot
        // Exception rules (@@) take precedence just like uBlock Origin
        if (matchesAnyHostRule(snap.allowHosts, reqHost, pageHost, isThirdParty, resourceType) ||
            matchesAnyHostPattern(snap.allowHostPatterns, reqHost, lowerUrl, pageHost, isThirdParty, resourceType) ||
            matchesAnyBucketPattern(snap.allowUrlBuckets, lowerUrl, pageHost, isThirdParty, resourceType)
        ) {
            return false
        }

        // Never let generic catch-all/popup/substring rules block real video/playlist/segment streams;
        // only block MEDIA if it explicitly matches an explicit ad-video host/path or an explicit $media rule.
        val effectiveMediaCheck = resourceType == AdResourceType.MEDIA && !isExplicitVideoAdUrl(lowerUrl)
        // For iframe HTML subdocuments (embedded players!), only block explicit ad hosts or rules
        // explicitly tagged $subdocument/$frame — never untyped or $xhr rules.
        val isExplicitAdHost = EXPLICIT_VIDEO_AD_HOSTS.any { isHostOrParent(reqHost, it) }
        val requireExplicitSubdoc = resourceType == AdResourceType.SUBDOCUMENT && !isExplicitAdHost

        val blocked = (resourceType == AdResourceType.SUBDOCUMENT && isExplicitAdHost && isThirdParty) ||
            matchesAnyHostRule(
                map = snap.blockHosts,
                reqHost = reqHost,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = resourceType,
                requireExplicitTypeForMedia = effectiveMediaCheck,
                requireExplicitTypeMatch = requireExplicitSubdoc
            ) || matchesAnyHostPattern(
                map = snap.blockHostPatterns,
                reqHost = reqHost,
                lowerUrl = lowerUrl,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = resourceType,
                requireExplicitTypeForMedia = effectiveMediaCheck,
                requireExplicitTypeMatch = requireExplicitSubdoc
            ) || (!effectiveMediaCheck && !requireExplicitSubdoc && matchesAnyBucketPattern(
                buckets = snap.blockUrlBuckets,
                lowerUrl = lowerUrl,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = resourceType
            ))

        if (blocked) {
            _stats.update { it.copy(totalBlockedSession = it.totalBlockedSession + 1) }
        }
        return blocked
    }

    fun shouldBlockNavigation(
        targetUrl: String,
        currentPageUrl: String?,
        hasUserGesture: Boolean,
        isForMainFrame: Boolean = true
    ): Boolean {
        val lowerUrl = targetUrl.lowercase(Locale.US)
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) return true
        // Never block navigation directly to a media stream/playlist
        if (SAFE_MEDIA_HOST_HINT_REGEX.containsMatchIn(lowerUrl) && !isExplicitVideoAdUrl(lowerUrl)) {
            return false
        }
        val targetHost = extractHost(lowerUrl) ?: return false
        val pageHost = currentPageUrl?.let { extractHost(it.lowercase(Locale.US)) }
        val isThirdParty = pageHost != null && !isSameSite(targetHost, pageHost)

        val snap = snapshot
        if (matchesAnyHostRule(snap.allowHosts, targetHost, pageHost, isThirdParty, AdResourceType.SUBDOCUMENT)) {
            return false
        }

        if (EXPLICIT_VIDEO_AD_HOSTS.any { isHostOrParent(targetHost, it) } && (isThirdParty || !hasUserGesture)) {
            _stats.update { it.copy(totalBlockedSession = it.totalBlockedSession + 1) }
            return true
        }

        if (!isForMainFrame) {
            // Subframe (e.g. embedded video player iframe): block ONLY explicit $subdocument rules,
            // NOT $popup rules (many video hosts open popups via window.open while hosting the player in their iframe!).
            val blockedSubframe = matchesAnyHostRule(
                map = snap.blockHosts,
                reqHost = targetHost,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = AdResourceType.SUBDOCUMENT,
                requireExplicitTypeMatch = true
            )
            if (blockedSubframe) {
                _stats.update { it.copy(totalBlockedSession = it.totalBlockedSession + 1) }
            }
            return blockedSubframe
        }

        // Main frame: block ONLY automatic cross-site redirects without a user gesture toward popup/ad domains
        if (!hasUserGesture && isThirdParty) {
            val isAllowedPopup = matchesAnyHostRule(
                map = snap.allowHosts,
                reqHost = targetHost,
                pageHost = pageHost,
                isThirdParty = true,
                resourceType = AdResourceType.OTHER,
                matchPopupOnlyRules = true
            )
            if (isAllowedPopup) return false
            val isPopupTarget = matchesAnyHostRule(
                map = snap.blockHosts,
                reqHost = targetHost,
                pageHost = pageHost,
                isThirdParty = true,
                resourceType = AdResourceType.SUBDOCUMENT,
                matchPopupOnlyRules = true
            )
            if (isPopupTarget) {
                _stats.update { it.copy(totalBlockedSession = it.totalBlockedSession + 1) }
                return true
            }
        }
        return false
    }

    fun isPopupOrAdUrl(targetUrl: String, currentPageUrl: String?): Boolean {
        val lowerUrl = targetUrl.lowercase(Locale.US)
        if (!lowerUrl.startsWith("http://") && !lowerUrl.startsWith("https://")) return true
        val targetHost = extractHost(lowerUrl) ?: return true
        val pageHost = currentPageUrl?.let { extractHost(it.lowercase(Locale.US)) }
        val isThirdParty = pageHost != null && !isSameSite(targetHost, pageHost)

        val snap = snapshot
        // Honor both general host exceptions and explicit @@$popup exceptions
        if (matchesAnyHostRule(snap.allowHosts, targetHost, pageHost, isThirdParty, AdResourceType.OTHER) ||
            matchesAnyHostRule(
                map = snap.allowHosts,
                reqHost = targetHost,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = AdResourceType.OTHER,
                matchPopupOnlyRules = true
            ) ||
            matchesAnyHostPattern(
                map = snap.allowHostPatterns,
                reqHost = targetHost,
                lowerUrl = lowerUrl,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = AdResourceType.OTHER,
                matchPopupOnlyRules = true
            ) ||
            matchesAnyBucketPattern(
                buckets = snap.allowUrlBuckets,
                lowerUrl = lowerUrl,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = AdResourceType.OTHER,
                matchPopupOnlyRules = true
            )
        ) {
            return false
        }
        val blocked = EXPLICIT_VIDEO_AD_HOSTS.any { isHostOrParent(targetHost, it) } ||
            matchesAnyHostRule(
                map = snap.blockHosts,
                reqHost = targetHost,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = AdResourceType.SUBDOCUMENT,
                matchPopupOnlyRules = true
            ) ||
            matchesAnyHostPattern(
                map = snap.blockHostPatterns,
                reqHost = targetHost,
                lowerUrl = lowerUrl,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = AdResourceType.OTHER,
                matchPopupOnlyRules = true
            ) ||
            matchesAnyBucketPattern(
                buckets = snap.blockUrlBuckets,
                lowerUrl = lowerUrl,
                pageHost = pageHost,
                isThirdParty = isThirdParty,
                resourceType = AdResourceType.OTHER,
                matchPopupOnlyRules = true
            )
        if (blocked) {
            _stats.update { it.copy(totalBlockedSession = it.totalBlockedSession + 1) }
        }
        return blocked
    }

    fun emptyBlockedResponse(
        url: String,
        resourceType: AdResourceType = AdResourceType.OTHER
    ): WebResourceResponse {
        val lower = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            resourceType == AdResourceType.SCRIPT || lower.endsWith(".js") || lower.endsWith(".mjs") ->
                WebResourceResponse(
                    "application/javascript",
                    "utf-8",
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream("/* blocked */".toByteArray(StandardCharsets.UTF_8))
                )
            resourceType == AdResourceType.STYLESHEET || lower.endsWith(".css") ->
                WebResourceResponse(
                    "text/css",
                    "utf-8",
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream(ByteArray(0))
                )
            resourceType == AdResourceType.XHR || lower.endsWith(".json") ->
                WebResourceResponse(
                    "application/json",
                    "utf-8",
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream("{}".toByteArray(StandardCharsets.UTF_8))
                )
            resourceType == AdResourceType.IMAGE ||
                lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") ||
                lower.endsWith(".gif") || lower.endsWith(".webp") || lower.endsWith(".svg") ->
                WebResourceResponse(
                    "image/gif",
                    null,
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream(TRANSPARENT_1X1_GIF)
                )
            resourceType == AdResourceType.SUBDOCUMENT ->
                WebResourceResponse(
                    "text/html",
                    "utf-8",
                    200,
                    "OK",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream("<!doctype html><html><body></body></html>".toByteArray(StandardCharsets.UTF_8))
                )
            else ->
                WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    204,
                    "No Content",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream(ByteArray(0))
                )
        }
    }

    /**
     * Builds the injected uBlock Origin cosmetic stylesheet + popup/overlay shield script
     * tailored to the active page domain.
     */
    fun buildCosmeticAndShieldScript(pageUrl: String?): String {
        val snap = snapshot
        val host = pageUrl?.let { extractHost(it.lowercase(Locale.US)) }
        val exceptions = mutableSetOf<String>()
        val selectors = linkedSetOf<String>()

        if (!host.isNullOrBlank()) {
            walkDomainSuffixes(host) { suffix ->
                snap.domainCosmeticExceptions[suffix]?.let { exceptions.addAll(it) }
            }
            walkDomainSuffixes(host) { suffix ->
                snap.domainCosmetics[suffix]?.forEach { sel ->
                    if (sel !in exceptions) selectors.add(sel)
                }
            }
        }

        // Add up to 600 generic uBlock/EasyList cosmetic selectors keeping CSS fast
        var addedGeneric = 0
        for (sel in snap.genericCosmetics) {
            if (sel !in exceptions) {
                selectors.add(sel)
                addedGeneric++
                if (addedGeneric >= 600) break
            }
        }

        val cssRule = if (selectors.isNotEmpty()) {
            selectors.joinToString(",") +
                "{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}"
        } else {
            ""
        }

        val escapedCss = JSONObject.quote(cssRule)
        return """
            (function() {
              try {
                if (!window.__castBeamUboInstalled) {
                  window.__castBeamUboInstalled = true;

                  // 1. Popup/popunder blocking is handled natively in BrowserScreen's
                  // WebChromeClient.onCreateWindow (which blocks non-user-gesture popups and
                  // filters user-clicked popups via AdBlockEngine.isPopupOrAdUrl) so window.open
                  // remains genuine native Chromium and doesn't trip player sandbox detectors.

                  // 2. Strip invisible clickjack overlays positioned over players/viewport (never hide video/iframe players!)
                  var cleanOverlays = function() {
                    try {
                      var vw = window.innerWidth || document.documentElement.clientWidth || 360;
                      var vh = window.innerHeight || document.documentElement.clientHeight || 640;
                      var nodes = document.querySelectorAll('a[target="_blank"], div[style*="z-index"], div[style*="fixed"], iframe[src*="ads"], ins.adsbygoogle');
                      for (var i = 0; i < nodes.length; i++) {
                        var el = nodes[i];
                        if (!el || el.closest('video, .video-js, .jwplayer, .plyr')) continue;
                        if (el.tagName === 'INS' && el.classList && el.classList.contains('adsbygoogle')) {
                          el.style.setProperty('display', 'none', 'important');
                          continue;
                        }
                        if (el.tagName === 'IFRAME') {
                          var src = (el.getAttribute('src') || '').toLowerCase();
                          if (/(doubleclick|googlesyndication|exoclick|juicyads|adserver|trafficjunky)/.test(src)) {
                            el.style.setProperty('display', 'none', 'important');
                          }
                          continue;
                        }
                        var idClass = ((el.id || '') + ' ' + (typeof el.className === 'string' ? el.className : '')).toLowerCase();
                        if (/(player|video|jw-|vjs-|plyr|clappr|art-|dplayer|fluid_)/.test(idClass) && !/(ad-|_ad|adsbox|preroll)/.test(idClass)) {
                          continue;
                        }
                        if (el.querySelector('video,iframe,audio,canvas,object,embed,source,input,button,[role="button"],[class*="player"],[id*="player"]')) {
                          continue;
                        }
                        var cs = window.getComputedStyle(el);
                        if (!cs) continue;
                        var pos = cs.position;
                        var zi = parseInt(cs.zIndex, 10);
                        var op = parseFloat(cs.opacity);
                        if ((pos === 'fixed' || pos === 'absolute') && (isNaN(zi) ? false : zi >= 999)) {
                          var rect = el.getBoundingClientRect();
                          var coversMost = rect.width >= vw * 0.65 && rect.height >= vh * 0.45;
                          var looksInvisible = (!isNaN(op) && op <= 0.05) || (el.innerText.trim().length === 0 && !el.querySelector('img,picture,svg'));
                          if (coversMost && looksInvisible) {
                            el.style.setProperty('pointer-events', 'none', 'important');
                            el.style.setProperty('display', 'none', 'important');
                          }
                        }
                      }
                    } catch (e) {}
                  };

                  document.addEventListener('DOMContentLoaded', cleanOverlays, true);
                  setTimeout(cleanOverlays, 700);
                  setTimeout(cleanOverlays, 2200);
                  if (window.MutationObserver && document.documentElement) {
                    var obs = new MutationObserver(function() {
                      if (window.__uboOverlayTimer) return;
                      window.__uboOverlayTimer = setTimeout(function() {
                        window.__uboOverlayTimer = 0;
                        cleanOverlays();
                      }, 450);
                    });
                    obs.observe(document.documentElement, { childList: true, subtree: true });
                  }
                }

                // 3. Apply or update uBlock Origin cosmetic stylesheet
                var cssText = $escapedCss;
                if (cssText) {
                  var parent = document.head || document.documentElement;
                  if (parent) {
                    var styleEl = document.getElementById('castbeam-ubo-cosmetic');
                    if (!styleEl) {
                      styleEl = document.createElement('style');
                      styleEl.id = 'castbeam-ubo-cosmetic';
                      parent.appendChild(styleEl);
                    }
                    if (styleEl.textContent !== cssText) {
                      styleEl.textContent = cssText;
                    }
                  }
                }
              } catch (err) {}
            })();
        """.trimIndent()
    }

    private fun compileRules(sources: List<String>): FilterSnapshot {
        val blockHosts = HashMap<String, MutableList<HostRule>>(8192)
        val allowHosts = HashMap<String, MutableList<HostRule>>(512)
        val blockHostPatterns = HashMap<String, MutableList<PatternRule>>(1024)
        val allowHostPatterns = HashMap<String, MutableList<PatternRule>>(128)
        val blockUrlBuckets = HashMap<Int, MutableList<PatternRule>>(2048)
        val allowUrlBuckets = HashMap<Int, MutableList<PatternRule>>(256)
        val genericCosmetics = LinkedHashSet<String>(1024)
        val domainCosmetics = HashMap<String, MutableList<String>>(512)
        val domainCosmeticExceptions = HashMap<String, MutableList<String>>(64)

        var networkCount = 0
        var cosmeticCount = 0

        for (rawBlock in sources) {
            rawBlock.lineSequence().forEach { rawLine ->
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith('!') || line.startsWith('[')) return@forEach

                // Cosmetic filters: ##, #@#, domain##, domain#@#
                val cosmeticExIdx = line.indexOf("#@#")
                if (cosmeticExIdx >= 0) {
                    val domainsPart = line.substring(0, cosmeticExIdx).trim()
                    val selector = line.substring(cosmeticExIdx + 3).trim()
                    if (isSafeCssSelector(selector) && domainsPart.isNotEmpty()) {
                        domainsPart.split(',').forEach { rawDom ->
                            val dom = rawDom.trim().lowercase(Locale.US)
                            if (dom.isNotEmpty() && !dom.startsWith('~')) {
                                domainCosmeticExceptions.getOrPut(dom) { mutableListOf() }.add(selector)
                                cosmeticCount++
                            }
                        }
                    }
                    return@forEach
                }

                val cosmeticIdx = line.indexOf("##")
                if (cosmeticIdx >= 0) {
                    // Ignore extended procedural / scriptlet filters (+js, :has-text, etc.)
                    val domainsPart = line.substring(0, cosmeticIdx).trim()
                    val selector = line.substring(cosmeticIdx + 2).trim()
                    if (isSafeCssSelector(selector)) {
                        if (domainsPart.isEmpty()) {
                            if (genericCosmetics.size < 2500) {
                                genericCosmetics.add(selector)
                                cosmeticCount++
                            }
                        } else {
                            domainsPart.split(',').forEach { rawDom ->
                                val dom = rawDom.trim().lowercase(Locale.US)
                                if (dom.isNotEmpty() && !dom.startsWith('~')) {
                                    domainCosmetics.getOrPut(dom) { mutableListOf() }.add(selector)
                                    cosmeticCount++
                                }
                            }
                        }
                    }
                    return@forEach
                }

                // Skip CSS injection / procedural / HTML filters (#$#, #@?#, #?#)
                if (line.contains("#$#") || line.contains("#?#") || line.contains("#@#")) return@forEach

                val isException = line.startsWith("@@")
                var body = if (isException) line.substring(2) else line
                if (body.isEmpty()) return@forEach

                // Parse $options
                var optionsMask = 0
                var excludedTypeMask = 0
                var sawUnsupportedNetworkType = false
                var sawCosmeticOption = false
                var sawDocumentOption = false
                val includeDomains = mutableListOf<String>()
                val excludeDomains = mutableListOf<String>()
                val dollarIdx = body.lastIndexOf('$')
                if (dollarIdx > 0) {
                    val optsRaw = body.substring(dollarIdx + 1)
                    body = body.substring(0, dollarIdx)
                    if (optsRaw.isNotEmpty()) {
                        var skipRule = false
                        optsRaw.split(',').forEach { rawOpt ->
                            val opt = rawOpt.trim().lowercase(Locale.US)
                            when {
                                opt == "badfilter" || opt.startsWith("csp=") ||
                                    opt.startsWith("removeparam=") || opt.startsWith("redirect=") ||
                                    opt.startsWith("redirect-rule=") || opt.startsWith("header=") ||
                                    opt.startsWith("replace=") || opt.startsWith("denyallow=") -> {
                                    skipRule = true
                                }
                                opt == "third-party" || opt == "3p" -> optionsMask = optionsMask or OPT_THIRD_PARTY
                                opt == "~third-party" || opt == "~3p" || opt == "first-party" || opt == "1p" ->
                                    optionsMask = optionsMask or OPT_FIRST_PARTY
                                opt == "script" -> optionsMask = optionsMask or OPT_SCRIPT
                                opt == "~script" -> excludedTypeMask = excludedTypeMask or OPT_SCRIPT
                                opt == "image" -> optionsMask = optionsMask or OPT_IMAGE
                                opt == "~image" -> excludedTypeMask = excludedTypeMask or OPT_IMAGE
                                opt == "stylesheet" || opt == "css" -> optionsMask = optionsMask or OPT_STYLESHEET
                                opt == "~stylesheet" || opt == "~css" -> excludedTypeMask = excludedTypeMask or OPT_STYLESHEET
                                opt == "xmlhttprequest" || opt == "xhr" -> optionsMask = optionsMask or OPT_XHR
                                opt == "~xmlhttprequest" || opt == "~xhr" -> excludedTypeMask = excludedTypeMask or OPT_XHR
                                opt == "subdocument" || opt == "frame" -> optionsMask = optionsMask or OPT_SUBDOCUMENT
                                opt == "~subdocument" || opt == "~frame" -> excludedTypeMask = excludedTypeMask or OPT_SUBDOCUMENT
                                opt == "media" -> optionsMask = optionsMask or OPT_MEDIA
                                opt == "~media" -> excludedTypeMask = excludedTypeMask or OPT_MEDIA
                                opt == "popup" || opt == "popunder" -> optionsMask = optionsMask or OPT_POPUP
                                opt == "~popup" || opt == "~popunder" -> excludedTypeMask = excludedTypeMask or OPT_POPUP
                                opt == "other" -> optionsMask = optionsMask or OPT_OTHER
                                opt == "~other" -> excludedTypeMask = excludedTypeMask or OPT_OTHER
                                opt == "document" || opt == "doc" -> {
                                    sawDocumentOption = true
                                    if (!isException) skipRule = true
                                }
                                opt == "elemhide" || opt == "ehide" || opt == "generichide" ||
                                    opt == "ghide" || opt == "specifichide" || opt == "shide" -> {
                                    sawCosmeticOption = true
                                }
                                opt == "font" || opt == "ping" || opt == "beacon" || opt == "websocket" ||
                                    opt == "object" || opt == "object-subrequest" || opt == "webrtc" ||
                                    opt == "inline-script" || opt == "inline-font" || opt == "cname" || opt == "all" -> {
                                    sawUnsupportedNetworkType = true
                                }
                                opt.startsWith("domain=") || opt.startsWith("from=") -> {
                                    val value = opt.substringAfter('=')
                                    value.split('|').forEach { d ->
                                        val cleanD = d.trim()
                                        if (cleanD.startsWith('~') && cleanD.length > 1) {
                                            excludeDomains.add(cleanD.substring(1))
                                        } else if (cleanD.isNotEmpty()) {
                                            includeDomains.add(cleanD)
                                        }
                                    }
                                }
                            }
                        }
                        if (!isException && (sawUnsupportedNetworkType || sawCosmeticOption) &&
                            (optionsMask and (OPT_TYPE_MASK or OPT_POPUP)) == 0
                        ) {
                            skipRule = true
                        }
                        if (isException && sawCosmeticOption && !sawDocumentOption &&
                            (optionsMask and (OPT_TYPE_MASK or OPT_POPUP)) == 0
                        ) {
                            skipRule = true
                        }
                        if (skipRule) return@forEach
                    }
                }

                // Skip raw regex filters (/pattern/) to keep evaluation non-blocking
                if (body.length >= 2 && body.startsWith('/') && body.endsWith('/')) return@forEach

                val cleanBody = body.lowercase(Locale.US)
                if (cleanBody.length < 4) return@forEach

                // Fast case 1: Domain-anchored rule (||example.com^ or ||example.com/path)
                if (cleanBody.startsWith("||")) {
                    val rest = cleanBody.substring(2)
                    val sepIdx = rest.indexOfFirst { it == '^' || it == '/' || it == '*' || it == '?' }
                    val host = if (sepIdx < 0) rest else rest.substring(0, sepIdx)
                    if (!looksLikeDomain(host)) return@forEach

                    val tail = if (sepIdx < 0) "" else rest.substring(sepIdx)
                    val isPureHostRule = tail.isEmpty() || tail == "^" || tail == "/"
                    if (isPureHostRule) {
                        val rule = HostRule(optionsMask, excludedTypeMask, includeDomains, excludeDomains)
                        val map = if (isException) allowHosts else blockHosts
                        map.getOrPut(host) { mutableListOf() }.add(rule)
                        networkCount++
                    } else {
                        val patternRule = PatternRule(
                            pattern = rest,
                            compiledRegex = compileAbpPattern(rest),
                            optionsMask = optionsMask,
                            excludedTypeMask = excludedTypeMask,
                            includeDomains = includeDomains,
                            excludeDomains = excludeDomains,
                            anchorHost = host
                        )
                        val map = if (isException) allowHostPatterns else blockHostPatterns
                        map.getOrPut(host) { mutableListOf() }.add(patternRule)
                        networkCount++
                    }
                    return@forEach
                }

                // Fast case 2: Substring / path rule indexed by 4-char ASCII signature
                val sig = extractBest4ByteSignature(cleanBody) ?: return@forEach
                val patternRule = PatternRule(
                    pattern = cleanBody,
                    compiledRegex = compileAbpPattern(cleanBody),
                    optionsMask = optionsMask,
                    excludedTypeMask = excludedTypeMask,
                    includeDomains = includeDomains,
                    excludeDomains = excludeDomains
                )
                val map = if (isException) allowUrlBuckets else blockUrlBuckets
                map.getOrPut(sig) { mutableListOf() }.add(patternRule)
                networkCount++
            }
        }

        return FilterSnapshot(
            blockHosts = HashMap(blockHosts),
            allowHosts = HashMap(allowHosts),
            blockHostPatterns = HashMap(blockHostPatterns),
            allowHostPatterns = HashMap(allowHostPatterns),
            blockUrlBuckets = HashMap(blockUrlBuckets),
            allowUrlBuckets = HashMap(allowUrlBuckets),
            genericCosmetics = genericCosmetics.toList(),
            domainCosmetics = HashMap(domainCosmetics),
            domainCosmeticExceptions = HashMap(domainCosmeticExceptions),
            networkRuleCount = networkCount,
            cosmeticRuleCount = cosmeticCount
        )
    }

    private fun matchesAnyHostRule(
        map: Map<String, List<HostRule>>,
        reqHost: String,
        pageHost: String?,
        isThirdParty: Boolean,
        resourceType: AdResourceType,
        requireExplicitTypeForMedia: Boolean = false,
        requireExplicitTypeMatch: Boolean = false,
        matchPopupOnlyRules: Boolean = false
    ): Boolean {
        if (map.isEmpty()) return false
        var matched = false
        walkDomainSuffixes(reqHost) { suffix ->
            if (matched) return@walkDomainSuffixes
            val rules = map[suffix] ?: return@walkDomainSuffixes
            for (rule in rules) {
                if (optionsMatch(
                        mask = rule.optionsMask,
                        excludedTypeMask = rule.excludedTypeMask,
                        includeDomains = rule.includeDomains,
                        excludeDomains = rule.excludeDomains,
                        pageHost = pageHost,
                        isThirdParty = isThirdParty,
                        resourceType = resourceType,
                        requireExplicitTypeForMedia = requireExplicitTypeForMedia,
                        requireExplicitTypeMatch = requireExplicitTypeMatch,
                        matchPopupOnlyRules = matchPopupOnlyRules
                    )
                ) {
                    matched = true
                    break
                }
            }
        }
        return matched
    }

    private fun matchesAnyHostPattern(
        map: Map<String, List<PatternRule>>,
        reqHost: String,
        lowerUrl: String,
        pageHost: String?,
        isThirdParty: Boolean,
        resourceType: AdResourceType,
        requireExplicitTypeForMedia: Boolean = false,
        requireExplicitTypeMatch: Boolean = false,
        matchPopupOnlyRules: Boolean = false
    ): Boolean {
        if (map.isEmpty()) return false
        var matched = false
        walkDomainSuffixes(reqHost) { suffix ->
            if (matched) return@walkDomainSuffixes
            val rules = map[suffix] ?: return@walkDomainSuffixes
            for (rule in rules) {
                if (!optionsMatch(
                        mask = rule.optionsMask,
                        excludedTypeMask = rule.excludedTypeMask,
                        includeDomains = rule.includeDomains,
                        excludeDomains = rule.excludeDomains,
                        pageHost = pageHost,
                        isThirdParty = isThirdParty,
                        resourceType = resourceType,
                        requireExplicitTypeForMedia = requireExplicitTypeForMedia,
                        requireExplicitTypeMatch = requireExplicitTypeMatch,
                        matchPopupOnlyRules = matchPopupOnlyRules
                    )
                ) {
                    continue
                }
                val regex = rule.compiledRegex ?: continue
                if (regex.containsMatchIn(lowerUrl)) {
                    matched = true
                    break
                }
            }
        }
        return matched
    }

    private fun matchesAnyBucketPattern(
        buckets: Map<Int, List<PatternRule>>,
        lowerUrl: String,
        pageHost: String?,
        isThirdParty: Boolean,
        resourceType: AdResourceType,
        matchPopupOnlyRules: Boolean = false
    ): Boolean {
        if (buckets.isEmpty() || lowerUrl.length < 4) return false
        val limit = lowerUrl.length - 4
        for (i in 0..limit) {
            val c0 = lowerUrl[i].code
            val c1 = lowerUrl[i + 1].code
            val c2 = lowerUrl[i + 2].code
            val c3 = lowerUrl[i + 3].code
            if (c0 > 127 || c1 > 127 || c2 > 127 || c3 > 127) continue
            val sig = (c0 shl 24) or (c1 shl 16) or (c2 shl 8) or c3
            val candidates = buckets[sig] ?: continue
            for (rule in candidates) {
                if (!optionsMatch(
                        mask = rule.optionsMask,
                        excludedTypeMask = rule.excludedTypeMask,
                        includeDomains = rule.includeDomains,
                        excludeDomains = rule.excludeDomains,
                        pageHost = pageHost,
                        isThirdParty = isThirdParty,
                        resourceType = resourceType,
                        matchPopupOnlyRules = matchPopupOnlyRules
                    )
                ) {
                    continue
                }
                val regex = rule.compiledRegex
                if (regex != null) {
                    if (regex.containsMatchIn(lowerUrl)) return true
                } else if (lowerUrl.contains(rule.pattern)) {
                    return true
                }
            }
        }
        return false
    }

    private fun optionsMatch(
        mask: Int,
        excludedTypeMask: Int,
        includeDomains: List<String>,
        excludeDomains: List<String>,
        pageHost: String?,
        isThirdParty: Boolean,
        resourceType: AdResourceType,
        requireExplicitTypeForMedia: Boolean = false,
        requireExplicitTypeMatch: Boolean = false,
        matchPopupOnlyRules: Boolean = false
    ): Boolean {
        if ((mask and OPT_THIRD_PARTY) != 0 && !isThirdParty) return false
        if ((mask and OPT_FIRST_PARTY) != 0 && isThirdParty) return false

        val typeMask = mask and OPT_TYPE_MASK
        val isPopupRule = (mask and OPT_POPUP) != 0
        if (matchPopupOnlyRules) {
            if ((excludedTypeMask and OPT_POPUP) != 0) return false
            // Only rules explicitly tagged $popup / $popunder should block user-clicked new tabs
            // or cross-site redirects — never generic untyped EasyList/EasyPrivacy subresource rules.
            if (!isPopupRule) return false
        } else {
            // Popup-only rules ($popup) MUST NOT block subresources, scripts, iframes, or videos!
            if (isPopupRule && typeMask == 0) return false
            val reqBit = when (resourceType) {
                AdResourceType.SCRIPT -> OPT_SCRIPT
                AdResourceType.IMAGE -> OPT_IMAGE
                AdResourceType.STYLESHEET -> OPT_STYLESHEET
                AdResourceType.XHR -> OPT_XHR
                AdResourceType.SUBDOCUMENT -> OPT_SUBDOCUMENT
                AdResourceType.MEDIA -> OPT_MEDIA
                AdResourceType.OTHER -> OPT_OTHER
                AdResourceType.MAIN_FRAME -> 0
            }
            if (reqBit != 0 && (excludedTypeMask and reqBit) != 0) return false
            if (requireExplicitTypeMatch && (typeMask and reqBit) == 0) return false
            if (requireExplicitTypeForMedia && resourceType == AdResourceType.MEDIA && (typeMask and OPT_MEDIA) == 0) {
                return false
            }
            if (typeMask != 0) {
                if (reqBit == 0 || (typeMask and reqBit) == 0) return false
            }
        }

        if (excludeDomains.isNotEmpty() && pageHost != null) {
            if (excludeDomains.any { isHostOrParent(pageHost, it) }) return false
        }
        if (includeDomains.isNotEmpty()) {
            if (pageHost == null || includeDomains.none { isHostOrParent(pageHost, it) }) return false
        }
        return true
    }

    private fun compileAbpPattern(pattern: String): Regex? {
        // Pure literal without wildcards/separators doesn't need regex
        val hasMeta = pattern.indexOf('*') >= 0 || pattern.indexOf('^') >= 0 || pattern.startsWith('|') || pattern.endsWith('|')
        if (!hasMeta) return null

        val sb = StringBuilder(pattern.length * 2)
        var startIdx = 0
        if (pattern.startsWith("||")) {
            sb.append("(?:^|[^a-z0-9._-])(?:[a-z0-9-]+\\.)*")
            startIdx = 2
        } else if (pattern.startsWith('|')) {
            sb.append('^')
            startIdx = 1
        }

        val endIdx = if (pattern.endsWith('|') && pattern.length > startIdx + 1) pattern.length - 1 else pattern.length
        for (i in startIdx until endIdx) {
            when (val ch = pattern[i]) {
                '*' -> sb.append(".*")
                '^' -> sb.append("(?:[^a-z0-9_.-]|$)")
                '.', '+', '?', '(', ')', '[', ']', '{', '}', '\\', '$', '|' -> {
                    sb.append('\\').append(ch)
                }
                else -> sb.append(ch)
            }
        }
        if (endIdx < pattern.length) {
            sb.append('$')
        }
        return runCatching { Regex(sb.toString()) }.getOrNull()
    }

    private fun extractBest4ByteSignature(pattern: String): Int? {
        var best: String? = null
        val cur = StringBuilder()
        for (ch in pattern) {
            if (ch != '*' && ch != '^' && ch != '|' && ch.code in 33..126) {
                cur.append(ch)
                if (cur.length >= 4 && (best == null || cur.length > best.length)) {
                    best = cur.toString()
                }
            } else {
                cur.setLength(0)
            }
        }
        val token = best ?: return null
        if (token.length < 4) return null
        // Skip common URL prefixes like "http" so buckets remain selective
        val offset = if (token.startsWith("http") && token.length >= 8) 4 else 0
        val slice = token.substring(offset, (offset + 4).coerceAtMost(token.length))
        if (slice.length < 4) return null
        return (slice[0].code shl 24) or (slice[1].code shl 16) or (slice[2].code shl 8) or slice[3].code
    }

    private fun isSafeCssSelector(selector: String): Boolean {
        if (selector.length !in 2..220) return false
        if (selector.contains('{') || selector.contains('}') || selector.contains('\n') || selector.contains('\r')) {
            return false
        }
        var brackets = 0
        var parens = 0
        for (ch in selector) {
            when (ch) {
                '[' -> brackets++
                ']' -> { brackets--; if (brackets < 0) return false }
                '(' -> parens++
                ')' -> { parens--; if (parens < 0) return false }
            }
        }
        if (brackets != 0 || parens != 0) return false

        val lower = selector.lowercase(Locale.US)
        if (lower.contains("+js(") ||
            lower.contains(":has-text(") ||
            lower.contains(":matches-path(") ||
            lower.contains(":matches-css(") ||
            lower.contains(":xpath(") ||
            lower.contains(":upward(") ||
            lower.contains(":remove(") ||
            lower.contains(":-abp-") ||
            lower.contains(":style(")
        ) {
            return false
        }
        // Never hide core video/player wrappers unless explicitly marked as an ad class/id
        val mentionsPlayer = lower == "video" || lower.contains("video-js") || lower.contains("jwplayer") ||
            lower.contains(".player") || lower.contains("#player")
        if (mentionsPlayer && !lower.contains("ad")) return false
        return true
    }

    private fun looksLikeDomain(host: String): Boolean {
        if (host.length !in 3..253 || !host.contains('.')) return false
        for (ch in host) {
            val ok = (ch in 'a'..'z') || (ch in '0'..'9') || ch == '.' || ch == '-' || ch == '_'
            if (!ok) return false
        }
        return !host.startsWith('.') && !host.endsWith('.')
    }

    private inline fun walkDomainSuffixes(host: String, block: (String) -> Unit) {
        block(host)
        var dot = host.indexOf('.')
        while (dot >= 0 && dot + 1 < host.length) {
            val sub = host.substring(dot + 1)
            if (sub.indexOf('.') < 0) break
            block(sub)
            dot = host.indexOf('.', dot + 1)
        }
    }

    private fun isHostOrParent(host: String, target: String): Boolean =
        host == target || host.endsWith(".$target")

    private fun isSameSite(hostA: String, hostB: String): Boolean {
        if (hostA == hostB) return true
        val rootA = hostA.split('.').takeLast(2).joinToString(".")
        val rootB = hostB.split('.').takeLast(2).joinToString(".")
        return rootA == rootB
    }

    private fun extractHost(url: String): String? =
        runCatching { Uri.parse(url).host?.lowercase(Locale.US)?.takeIf { it.isNotBlank() } }.getOrNull()

    private fun readLastUpdatedMs(metaFile: File): Long {
        if (!metaFile.exists()) return 0L
        return runCatching {
            JSONObject(metaFile.readText(StandardCharsets.UTF_8)).optLong("lastUpdatedAtMs", 0L)
        }.getOrDefault(0L)
    }

    private fun writeLastUpdatedMs(metaFile: File, timestampMs: Long) {
        runCatching {
            metaFile.writeText(JSONObject().put("lastUpdatedAtMs", timestampMs).toString(), StandardCharsets.UTF_8)
        }
    }

}
