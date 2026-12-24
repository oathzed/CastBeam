package com.example.stremio

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

object StremioClient {

    const val CINEMETA_MANIFEST_URL = "https://v3-cinemeta.strem.io/manifest.json"
    private const val CINEMETA_BASE_URL = "https://v3-cinemeta.strem.io"
    private const val MAX_JSON_BYTES = 3 * 1024 * 1024L

    fun isSeriesType(type: String): Boolean {
        return when (type.lowercase(Locale.ROOT)) {
            "series", "tv", "show", "anime" -> true
            else -> false
        }
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun normalizeManifestUrl(raw: String): String? {
        var trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("stremio://", ignoreCase = true)) {
            trimmed = "https://" + trimmed.substring("stremio://".length)
        } else if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed = "https://$trimmed"
        }

        // Strip optional URL fragment before normalizing path/query
        trimmed = trimmed.substringBefore('#')

        // Encode characters that real Stremio addon config paths commonly contain (like '|')
        // without double-encoding existing %XX sequences.
        val queryStart = trimmed.indexOf('?')
        val beforeQuery = if (queryStart >= 0) trimmed.substring(0, queryStart) else trimmed
        val queryPart = if (queryStart >= 0) trimmed.substring(queryStart) else ""
        val sanitizedBeforeQuery = buildString(beforeQuery.length + 16) {
            for (ch in beforeQuery) {
                when (ch) {
                    '|' -> append("%7C")
                    ' ' -> append("%20")
                    '{' -> append("%7B")
                    '}' -> append("%7D")
                    '[' -> append("%5B")
                    ']' -> append("%5D")
                    '^' -> append("%5E")
                    '`' -> append("%60")
                    '"' -> append("%22")
                    '\\' -> append("%5C")
                    else -> append(ch)
                }
            }
        }

        val candidate = sanitizedBeforeQuery + queryPart
        val httpUrl = candidate.toHttpUrlOrNull() ?: return null
        if (httpUrl.scheme != "http" && httpUrl.scheme != "https") return null
        if (httpUrl.host.isBlank()) return null

        val rawPath = httpUrl.encodedPath
        val finalPath = when {
            rawPath.endsWith("/manifest.json", ignoreCase = true) -> rawPath
            rawPath.isBlank() || rawPath == "/" -> "/manifest.json"
            else -> rawPath.trimEnd('/') + "/manifest.json"
        }

        val defaultPort = (httpUrl.scheme == "https" && httpUrl.port == 443) ||
            (httpUrl.scheme == "http" && httpUrl.port == 80)
        val portPart = if (defaultPort) "" else ":${httpUrl.port}"
        val encodedQuery = httpUrl.encodedQuery?.let { "?$it" }.orEmpty()
        return "${httpUrl.scheme}://${httpUrl.host}$portPart$finalPath$encodedQuery"
    }

    private fun extractBaseUrl(manifestUrl: String): String {
        val noQuery = manifestUrl.substringBefore('?')
        return noQuery
            .replace(Regex("/manifest\\.json$", RegexOption.IGNORE_CASE), "")
            .trimEnd('/')
    }

    private fun extractQuerySuffix(manifestUrl: String): String {
        val qIdx = manifestUrl.indexOf('?')
        return if (qIdx >= 0) manifestUrl.substring(qIdx) else ""
    }

    suspend fun fetchManifest(rawUrl: String): Result<StremioAddon> = withContext(Dispatchers.IO) {
        val normalized = normalizeManifestUrl(rawUrl)
            ?: return@withContext Result.failure(IllegalArgumentException("Enter a valid Stremio addon URL (http, https, or stremio://)."))

        runCatching {
            val json = fetchJsonObject(normalized)
            parseManifest(json, normalized)
        }
    }

    fun parseManifest(json: JSONObject, manifestUrl: String): StremioAddon {
        val id = json.optString("id").trim()
        val name = json.optString("name").trim()
        if (id.isBlank() || name.isBlank()) {
            throw IOException("Invalid Stremio manifest: missing id or name.")
        }
        val version = json.optString("version", "1.0.0").ifBlank { "1.0.0" }
        val description = json.optString("description").trim()
        val logoUrl = json.optString("logo").trim().takeIf {
            it.startsWith("http://", true) || it.startsWith("https://", true)
        }

        val types = mutableSetOf<String>()
        val typesArr = json.optJSONArray("types")
        if (typesArr != null) {
            for (i in 0 until typesArr.length()) {
                typesArr.optString(i).trim().lowercase(Locale.ROOT).takeIf { it.isNotBlank() }?.let(types::add)
            }
        }

        val idPrefixes = mutableListOf<String>()
        val prefixesArr = json.optJSONArray("idPrefixes")
        if (prefixesArr != null) {
            for (i in 0 until prefixesArr.length()) {
                prefixesArr.optString(i).trim().takeIf { it.isNotBlank() }?.let(idPrefixes::add)
            }
        }

        val resources = mutableSetOf<String>()
        val streamTypes = mutableSetOf<String>()
        val streamIdPrefixes = mutableListOf<String>()
        val resourcesArr = json.optJSONArray("resources")
        if (resourcesArr != null) {
            for (i in 0 until resourcesArr.length()) {
                val entry = resourcesArr.opt(i)
                when (entry) {
                    is String -> entry.trim().lowercase(Locale.ROOT).takeIf { it.isNotBlank() }?.let(resources::add)
                    is JSONObject -> {
                        val rName = entry.optString("name").trim().lowercase(Locale.ROOT)
                        if (rName.isNotBlank()) resources.add(rName)
                        val rTypes = entry.optJSONArray("types")
                        if (rTypes != null) {
                            for (t in 0 until rTypes.length()) {
                                val typeVal = rTypes.optString(t).trim().lowercase(Locale.ROOT)
                                if (typeVal.isNotBlank()) {
                                    types.add(typeVal)
                                    if (rName == "stream") {
                                        streamTypes.add(typeVal)
                                    }
                                }
                            }
                        }
                        if (rName == "stream") {
                            val rPrefixes = entry.optJSONArray("idPrefixes")
                            if (rPrefixes != null) {
                                for (p in 0 until rPrefixes.length()) {
                                    rPrefixes.optString(p).trim()
                                        .takeIf { it.isNotBlank() && it !in streamIdPrefixes }
                                        ?.let(streamIdPrefixes::add)
                                }
                            }
                        }
                    }
                }
            }
        }

        val catalogs = mutableListOf<StremioCatalogRef>()
        val catalogsArr = json.optJSONArray("catalogs")
        if (catalogsArr != null) {
            for (i in 0 until catalogsArr.length()) {
                val cat = catalogsArr.optJSONObject(i) ?: continue
                val catType = cat.optString("type").trim().lowercase(Locale.ROOT)
                val catId = cat.optString("id").trim()
                if (catType.isBlank() || catId.isBlank()) continue
                val catName = cat.optString("name").trim().ifBlank { catType.replaceFirstChar { it.uppercase() } }
                var supportsSearch = false

                val extraSupported = cat.optJSONArray("extraSupported")
                if (extraSupported != null) {
                    for (e in 0 until extraSupported.length()) {
                        if (extraSupported.optString(e).equals("search", ignoreCase = true)) {
                            supportsSearch = true
                        }
                    }
                }
                val extraArr = cat.optJSONArray("extra")
                if (extraArr != null) {
                    for (e in 0 until extraArr.length()) {
                        val exObj = extraArr.optJSONObject(e)
                        if (exObj?.optString("name").equals("search", ignoreCase = true)) {
                            supportsSearch = true
                        }
                    }
                }

                catalogs.add(
                    StremioCatalogRef(
                        type = catType,
                        id = catId,
                        name = catName,
                        supportsSearch = supportsSearch
                    )
                )
            }
        }

        return StremioAddon(
            id = id,
            name = name,
            version = version,
            description = description,
            manifestUrl = manifestUrl,
            baseUrl = extractBaseUrl(manifestUrl),
            logoUrl = logoUrl,
            resources = resources,
            types = types,
            idPrefixes = idPrefixes,
            catalogs = catalogs,
            enabled = true,
            streamTypes = streamTypes,
            streamIdPrefixes = streamIdPrefixes
        )
    }

    suspend fun searchCatalog(
        rawQuery: String,
        addons: List<StremioAddon>
    ): List<StremioCatalogItem> = coroutineScope {
        val query = rawQuery.trim()
        if (query.isEmpty()) return@coroutineScope emptyList()

        val encodedQuery = encodePathSegment(query)
        val targets = mutableListOf<CatalogSearchTarget>()

        addons.filter { it.enabled }.forEach { addon ->
            val qSuffix = extractQuerySuffix(addon.manifestUrl)
            addon.catalogs.filter { it.supportsSearch }.take(4).forEach { cat ->
                targets.add(
                    CatalogSearchTarget(
                        url = "${addon.baseUrl}/catalog/${encodePathSegment(cat.type)}/${encodePathSegment(cat.id)}/search=$encodedQuery.json$qSuffix",
                        type = cat.type,
                        addonName = addon.name,
                        addonBaseUrl = addon.baseUrl
                    )
                )
            }
        }

        // Always include official Cinemeta movie & series fallback when installed addons
        // don't provide searchable movie/series catalogs (very common for stream-only addons).
        val hasMovieCatalog = targets.any { it.type == "movie" }
        val hasSeriesCatalog = targets.any { it.type == "series" }
        if (!hasMovieCatalog) {
            targets.add(
                CatalogSearchTarget(
                    url = "$CINEMETA_BASE_URL/catalog/movie/top/search=$encodedQuery.json",
                    type = "movie",
                    addonName = "Cinemeta",
                    addonBaseUrl = CINEMETA_BASE_URL
                )
            )
        }
        if (!hasSeriesCatalog) {
            targets.add(
                CatalogSearchTarget(
                    url = "$CINEMETA_BASE_URL/catalog/series/top/search=$encodedQuery.json",
                    type = "series",
                    addonName = "Cinemeta",
                    addonBaseUrl = CINEMETA_BASE_URL
                )
            )
        }

        val fetchedLists = targets.map { target ->
            async(Dispatchers.IO) {
                runCatching {
                    val json = fetchJsonObject(target.url)
                    parseCatalogMetas(json.optJSONArray("metas"), target)
                }.getOrDefault(emptyList())
            }
        }.awaitAll()

        val deduped = LinkedHashMap<String, StremioCatalogItem>()
        fetchedLists.flatten().forEach { item ->
            val key = "${item.type}:${item.id}"
            if (!deduped.containsKey(key)) {
                deduped[key] = item
            }
        }

        // Rank exact title + year matches first (e.g. "avatar 2009" -> Avatar (2009) at #1)
        val yearMatch = YEAR_REGEX.find(query)?.value
        val titleQuery = query.replace(YEAR_REGEX, "").trim().lowercase(Locale.ROOT)
        deduped.values.sortedByDescending { item ->
            scoreCatalogMatch(item, titleQuery, yearMatch)
        }.take(24)
    }

    private fun scoreCatalogMatch(item: StremioCatalogItem, titleQuery: String, yearQuery: String?): Int {
        val lower = item.name.lowercase(Locale.ROOT)
        var score = 0
        when {
            titleQuery.isNotEmpty() && lower == titleQuery -> score += 120
            titleQuery.isNotEmpty() && lower.startsWith(titleQuery) -> score += 70
            titleQuery.isNotEmpty() && lower.contains(titleQuery) -> score += 40
        }
        if (yearQuery != null && item.year != null && item.year.contains(yearQuery)) {
            score += 90
        }
        if (item.type == "movie") score += 10
        if (!item.posterUrl.isNullOrBlank()) score += 5
        return score
    }

    private fun parseCatalogMetas(
        metas: JSONArray?,
        target: CatalogSearchTarget
    ): List<StremioCatalogItem> {
        if (metas == null) return emptyList()
        val results = mutableListOf<StremioCatalogItem>()
        for (i in 0 until metas.length().coerceAtMost(20)) {
            val obj = metas.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val name = obj.optString("name").trim()
            if (id.isBlank() || name.isBlank()) continue
            val type = obj.optString("type").trim().lowercase(Locale.ROOT).ifBlank { target.type }
            val releaseInfo = obj.optString("releaseInfo").trim()
            val year = YEAR_REGEX.find(releaseInfo)?.value ?: obj.optString("year").trim().takeIf { it.isNotBlank() }
            val poster = obj.optString("poster").trim().takeIf {
                it.startsWith("http://", true) || it.startsWith("https://", true)
            }
            val desc = obj.optString("description").trim().takeIf { it.isNotBlank() }
            val runtime = parseRuntimeMinutes(obj.optString("runtime"))
            results.add(
                StremioCatalogItem(
                    id = id,
                    type = type,
                    name = name,
                    year = year,
                    posterUrl = poster,
                    description = desc,
                    runtimeMinutes = runtime,
                    sourceAddonName = target.addonName,
                    sourceAddonBaseUrl = target.addonBaseUrl
                )
            )
        }
        return results
    }

    suspend fun fetchMeta(
        item: StremioCatalogItem,
        addons: List<StremioAddon>
    ): StremioMetaDetails? = withContext(Dispatchers.IO) {
        val strippedId = stripImdbPrefix(item.id)
        val sourceBase = item.sourceAddonBaseUrl.trimEnd('/')
        val sourceAddon = addons.firstOrNull { it.baseUrl.trimEnd('/').equals(sourceBase, ignoreCase = true) }

        val candidateUrls = buildList {
            // Query the catalog addon that produced this item first (essential for tmdb:/kitsu: IDs carrying imdb_id)
            if (sourceBase.isNotBlank() && (sourceAddon == null || sourceAddon.supportsMeta || !item.id.startsWith("tt", ignoreCase = true))) {
                val qSuffix = sourceAddon?.let { extractQuerySuffix(it.manifestUrl) }.orEmpty()
                add("$sourceBase/meta/${encodePathSegment(item.type)}/${encodePathSegment(item.id)}.json$qSuffix")
            }
            addons.filter { it.enabled && it.supportsMeta }
                .filter { it.types.isEmpty() || it.types.any { t -> t.equals(item.type, true) } }
                .forEach { addon ->
                    val qSuffix = extractQuerySuffix(addon.manifestUrl)
                    add("${addon.baseUrl}/meta/${encodePathSegment(item.type)}/${encodePathSegment(item.id)}.json$qSuffix")
                    if (strippedId != null && strippedId != item.id) {
                        add("${addon.baseUrl}/meta/${encodePathSegment(item.type)}/${encodePathSegment(strippedId)}.json$qSuffix")
                    }
                }
            val cinemetaId = strippedId ?: item.id.takeIf { it.startsWith("tt", ignoreCase = true) }
            if (cinemetaId != null) {
                val cinemetaType = if (isSeriesType(item.type)) "series" else "movie"
                add("$CINEMETA_BASE_URL/meta/$cinemetaType/${encodePathSegment(cinemetaId)}.json")
            }
        }.distinct()

        var bestMeta: StremioMetaDetails? = null
        for (url in candidateUrls) {
            val parsed = runCatching {
                val metaObj = fetchJsonObject(url).optJSONObject("meta") ?: return@runCatching null
                val episodes = mutableListOf<StremioEpisode>()
                val videos = metaObj.optJSONArray("videos")
                if (videos != null) {
                    for (i in 0 until videos.length()) {
                        val v = videos.optJSONObject(i) ?: continue
                        val vId = v.optString("id").trim()
                        if (vId.isBlank()) continue
                        val season = v.optInt("season", 0)
                        val ep = v.optInt("episode", v.optInt("number", 0))
                        if (season <= 0 || ep <= 0) continue
                        val epTitle = v.optString("title").ifBlank { v.optString("name") }
                            .ifBlank { "Episode $ep" }
                        episodes.add(
                            StremioEpisode(
                                id = vId,
                                season = season,
                                episode = ep,
                                title = epTitle,
                                released = v.optString("released").trim().takeIf { it.isNotBlank() }
                            )
                        )
                    }
                }
                val sortedEpisodes = episodes.sortedWith(compareBy<StremioEpisode> { it.season }.thenBy { it.episode })
                val releaseInfo = metaObj.optString("releaseInfo").trim()
                val year = YEAR_REGEX.find(releaseInfo)?.value ?: item.year
                val imdbId = parseImdbId(metaObj) ?: strippedId
                StremioMetaDetails(
                    id = item.id,
                    type = item.type,
                    name = metaObj.optString("name").ifBlank { item.name },
                    year = year,
                    posterUrl = metaObj.optString("poster").takeIf {
                        it.startsWith("http://", true) || it.startsWith("https://", true)
                    } ?: item.posterUrl,
                    description = metaObj.optString("description").trim().takeIf { it.isNotBlank() } ?: item.description,
                    runtimeMinutes = parseRuntimeMinutes(metaObj.optString("runtime")) ?: item.runtimeMinutes,
                    episodes = sortedEpisodes,
                    imdbId = imdbId
                )
            }.getOrNull()
            if (parsed != null) {
                if (bestMeta == null) bestMeta = parsed
                // Stop early once we have episodes (for series) or an IMDb ID (for movies)
                val needsEpisodes = isSeriesType(item.type) && parsed.episodes.isEmpty()
                val needsImdb = parsed.imdbId == null
                if (!needsEpisodes && !needsImdb) {
                    return@withContext parsed
                }
                if (bestMeta.episodes.isEmpty() && parsed.episodes.isNotEmpty()) {
                    bestMeta = parsed.copy(imdbId = parsed.imdbId ?: bestMeta.imdbId)
                } else if (bestMeta.imdbId == null && parsed.imdbId != null) {
                    bestMeta = bestMeta.copy(imdbId = parsed.imdbId)
                }
            }
        }
        bestMeta
    }

    /**
     * Resolves a canonical IMDb ID (`tt...`) for catalog items whose IDs use non-IMDb prefixes
     * (like `tmdb:...`, `kitsu:...`, `trakt:...`, or `imdb:tt...`) by checking Cinemeta with
     * strict title + year matching so IMDb-only streaming addons can still return streams.
     */
    suspend fun resolveImdbIdFallback(item: StremioCatalogItem): String? = withContext(Dispatchers.IO) {
        stripImdbPrefix(item.id)?.let { return@withContext it }
        if (item.name.isBlank()) return@withContext null

        val searchTypes = buildList {
            val lower = item.type.lowercase(Locale.ROOT)
            if (lower == "movie" || lower == "film") {
                add("movie")
            } else if (lower == "series" || lower == "tv" || lower == "show" || lower == "anime") {
                add("series")
            } else {
                add("movie")
                add("series")
            }
        }
        val targetNorm = normalizeTitleForMatch(item.name)
        val targetYear = item.year?.let { YEAR_REGEX.find(it)?.value?.toIntOrNull() }
        val encodedQuery = encodePathSegment(item.name.trim())

        var bestId: String? = null
        var bestScore = 0
        for (sType in searchTypes) {
            val url = "$CINEMETA_BASE_URL/catalog/$sType/top/search=$encodedQuery.json"
            val metas = runCatching {
                fetchJsonObject(url).optJSONArray("metas")
            }.getOrNull() ?: continue
            for (i in 0 until metas.length().coerceAtMost(12)) {
                val obj = metas.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                if (!IMDB_ID_REGEX.matches(id)) continue
                val candidateName = obj.optString("name").trim()
                val candidateNorm = normalizeTitleForMatch(candidateName)
                if (candidateNorm != targetNorm) continue

                val candidateYear = YEAR_REGEX.find(obj.optString("releaseInfo"))?.value?.toIntOrNull()
                    ?: obj.optString("year").trim().toIntOrNull()
                val score = when {
                    targetYear != null && candidateYear != null && targetYear == candidateYear -> 100
                    targetYear != null && candidateYear != null && kotlin.math.abs(targetYear - candidateYear) <= 1 -> 85
                    targetYear == null -> 70
                    else -> 0
                }
                if (score > bestScore) {
                    bestScore = score
                    bestId = id
                }
            }
        }
        bestId
    }

    suspend fun fetchStreams(
        type: String,
        videoId: String,
        addons: List<StremioAddon>,
        runtimeMinutes: Int?,
        fallbackVideoIds: List<String> = emptyList()
    ): StremioStreamQueryResult = coroutineScope {
        val candidateIds = buildList {
            if (videoId.isNotBlank()) add(videoId)
            stripImdbPrefix(videoId)?.let { add(it) }
            fallbackVideoIds.forEach { fb ->
                if (fb.isNotBlank()) add(fb)
                stripImdbPrefix(fb)?.let { add(it) }
            }
        }.distinct()

        val candidateTypes = buildList {
            val lower = type.lowercase(Locale.ROOT)
            add(lower)
            when (lower) {
                "tv", "show", "anime" -> add("series")
                "film" -> add("movie")
            }
        }.distinct()

        // Pair each enabled streaming addon with the matching (type, videoId) candidates (primary + optional IMDb fallback)
        val addonQueries = addons
            .filter { it.enabled && it.supportsStreams }
            .mapNotNull { addon ->
                val pairs = buildList {
                    for (cId in candidateIds) {
                        for (cType in candidateTypes) {
                            if (addon.supportsStreamFor(cType, cId)) {
                                add(cType to cId)
                                break
                            }
                        }
                    }
                }.distinct().take(2)
                if (pairs.isEmpty()) null else addon to pairs
            }

        if (addonQueries.isEmpty()) {
            return@coroutineScope StremioStreamQueryResult(emptyList(), emptyList(), 0)
        }

        val defaultRuntime = runtimeMinutes ?: if (isSeriesType(type)) 45 else 110

        val results = addonQueries.map { (addon, pairs) ->
            async(Dispatchers.IO) {
                val qSuffix = extractQuerySuffix(addon.manifestUrl)
                val collected = mutableListOf<StremioStream>()
                var lastError: Throwable? = null
                for ((qType, qId) in pairs) {
                    val url = "${addon.baseUrl}/stream/${encodePathSegment(qType)}/${encodePathSegment(qId)}.json$qSuffix"
                    runCatching {
                        val json = fetchJsonObject(url)
                        parseStreams(json.optJSONArray("streams"), addon, defaultRuntime)
                    }.onSuccess { streams ->
                        if (streams.isNotEmpty()) {
                            collected.addAll(streams)
                            return@async addon.name to Result.success<List<StremioStream>>(collected)
                        }
                    }.onFailure { err ->
                        lastError = err
                    }
                }
                val err = lastError
                if (collected.isNotEmpty()) {
                    addon.name to Result.success<List<StremioStream>>(collected)
                } else if (err != null) {
                    addon.name to Result.failure<List<StremioStream>>(err)
                } else {
                    addon.name to Result.success(emptyList<StremioStream>())
                }
            }
        }.awaitAll()

        val allStreams = mutableListOf<StremioStream>()
        val errors = mutableListOf<String>()
        val seenKeys = mutableSetOf<String>()

        results.forEach { (addonName, outcome) ->
            outcome.onSuccess { list ->
                list.forEach { stream ->
                    if (seenKeys.add(stream.key)) {
                        allStreams.add(stream)
                    }
                }
            }.onFailure { err ->
                errors.add("$addonName: ${err.message ?: "Request failed"}")
            }
        }

        StremioStreamQueryResult(
            streams = allStreams,
            addonErrors = errors,
            queriedAddonCount = addonQueries.size
        )
    }

    private fun stripImdbPrefix(rawId: String): String? {
        val trimmed = rawId.trim()
        val match = when {
            trimmed.startsWith("imdb:", ignoreCase = true) -> trimmed.substring(5)
            else -> return null
        }
        return match.takeIf { IMDB_ID_PREFIX_MATCH_REGEX.containsMatchIn(it) }
    }

    private fun parseImdbId(metaObj: JSONObject): String? {
        val directCandidates = listOf(
            metaObj.optString("imdb_id"),
            metaObj.optString("imdbId"),
            metaObj.optString("id"),
            metaObj.optJSONObject("behaviorHints")?.optString("defaultVideoId").orEmpty()
        )
        for (raw in directCandidates) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val withoutPrefix = trimmed.removePrefix("imdb:").removePrefix("IMDB:")
            val match = IMDB_ID_EXTRACT_REGEX.find(withoutPrefix)?.groupValues?.getOrNull(1)
            if (match != null) return match
        }
        val links = metaObj.optJSONArray("links")
        if (links != null) {
            for (i in 0 until links.length()) {
                val url = links.optJSONObject(i)?.optString("url").orEmpty()
                val match = IMDB_LINK_REGEX.find(url)?.groupValues?.getOrNull(1)
                if (match != null) return match
            }
        }
        return null
    }

    private fun normalizeTitleForMatch(raw: String): String {
        return raw.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]"), "")
    }

    private fun parseStreams(
        array: JSONArray?,
        addon: StremioAddon,
        defaultRuntimeMinutes: Int
    ): List<StremioStream> {
        if (array == null) return emptyList()
        val parsed = mutableListOf<StremioStream>()
        for (i in 0 until array.length().coerceAtMost(80)) {
            val obj = array.optJSONObject(i) ?: continue
            val directUrl = obj.optString("url").trim().takeIf {
                it.startsWith("http://", true) || it.startsWith("https://", true)
            }
            val infoHash = obj.optString("infoHash").trim().takeIf { it.isNotBlank() }
            if (directUrl == null && infoHash == null) continue

            val rawName = obj.optString("name").trim()
            val rawDesc = obj.optString("description").trim()
            val rawTitle = obj.optString("title").trim()
            val combinedText = listOf(rawName, rawTitle, rawDesc).filter { it.isNotBlank() }.joinToString("\n")

            val hints = obj.optJSONObject("behaviorHints")
            val notWebReady = hints?.optBoolean("notWebReady", false) == true
            val hintSize = hints?.optLong("videoSize", -1L)?.takeIf { it > 0L }
            val filename = hints?.optString("filename")?.trim().orEmpty()

            val headers = mutableMapOf<String, String>()
            val proxyHeaders = hints?.optJSONObject("proxyHeaders")?.optJSONObject("request")
            if (proxyHeaders != null) {
                val keys = proxyHeaders.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = proxyHeaders.optString(k).trim()
                    if (k.isNotBlank() && v.isNotBlank()) {
                        headers[k] = v
                    }
                }
            }

            val parsedSize = hintSize ?: parseFileSizeBytes(combinedText)
            val (qualityLabel, resolutionPixels) = parseQuality("$combinedText $filename")
            val codecHint = parseCodecHint("$combinedText $filename")
            val ext = inferExtension(directUrl, filename)
            val estimatedMbps = estimateBitrateMbps(parsedSize, defaultRuntimeMinutes, resolutionPixels)

            val headline = when {
                rawName.isNotBlank() -> rawName.replace('\n', ' ').trim()
                qualityLabel != null -> "$qualityLabel · ${addon.name}"
                else -> addon.name
            }
            val detail = listOf(rawTitle, rawDesc)
                .firstOrNull { it.isNotBlank() }
                ?.replace('\n', ' ')
                ?.replace(Regex("\\s+"), " ")
                ?.trim()

            val key = directUrl ?: "ih:${infoHash}:${obj.optInt("fileIdx", -1)}:${addon.id}"
            parsed.add(
                StremioStream(
                    key = key,
                    url = directUrl,
                    title = headline.take(120),
                    subtitle = detail?.take(220),
                    addonName = addon.name,
                    addonId = addon.id,
                    infoHash = infoHash,
                    qualityLabel = qualityLabel,
                    resolutionPixels = resolutionPixels,
                    fileSizeBytes = parsedSize,
                    estimatedBitrateMbps = estimatedMbps,
                    codecHint = codecHint,
                    headers = headers,
                    notWebReady = notWebReady,
                    extension = ext
                )
            )
        }
        return parsed
    }

    private fun fetchJsonObject(url: String): JSONObject {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json, */*")
            .header(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
            )
            .build()

        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException("HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IOException("Empty response")
            val contentLength = body.contentLength()
            if (contentLength > MAX_JSON_BYTES) {
                throw IOException("Response too large")
            }
            val bytes = body.byteStream().use { stream ->
                val out = ArrayList<ByteArray>()
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(buf)
                    if (read == -1) break
                    total += read
                    if (total > MAX_JSON_BYTES) throw IOException("Response too large")
                    out.add(buf.copyOf(read))
                }
                val combined = ByteArray(total.toInt())
                var offset = 0
                for (chunk in out) {
                    System.arraycopy(chunk, 0, combined, offset, chunk.size)
                    offset += chunk.size
                }
                combined
            }
            return JSONObject(String(bytes, Charsets.UTF_8))
        }
    }

    private fun encodePathSegment(value: String): String {
        // Keep literal ':' (RFC 3986 pchar) because Stremio addons expect /stream/series/tt1234567:1:1.json
        return URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("%3A", ":")
    }

    private fun parseRuntimeMinutes(raw: String?): Int? {
        if (raw.isNullOrBlank()) return null
        val match = RUNTIME_REGEX.find(raw) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()?.takeIf { it in 5..600 }
    }

    private fun parseQuality(text: String): Pair<String?, Int> {
        val lower = text.lowercase(Locale.ROOT)
        return when {
            "2160p" in lower || Regex("\\b4k\\b").containsMatchIn(lower) || "uhd" in lower -> "4K" to 2160
            "1440p" in lower || "2k" in lower -> "1440p" to 1440
            "1080p" in lower || "fhd" in lower -> "1080p" to 1080
            "720p" in lower -> "720p" to 720
            "480p" in lower -> "480p" to 480
            "360p" in lower -> "360p" to 360
            else -> null to 0
        }
    }

    private fun parseCodecHint(text: String): String? {
        val upper = text.uppercase(Locale.ROOT)
        val tags = buildList {
            when {
                "DOLBY VISION" in upper || Regex("\\bDV\\b").containsMatchIn(upper) -> add("DV")
                "HDR10+" in upper -> add("HDR10+")
                "HDR" in upper -> add("HDR")
            }
            when {
                "HEVC" in upper || "H265" in upper || "H.265" in upper || "X265" in upper -> add("HEVC")
                "AV1" in upper -> add("AV1")
                "H264" in upper || "H.264" in upper || "X264" in upper -> add("H.264")
            }
            if ("REMUX" in upper) add("REMUX")
        }
        return tags.take(2).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    private fun parseFileSizeBytes(text: String): Long? {
        val match = FILE_SIZE_REGEX.find(text) ?: return null
        val value = match.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
        val unit = match.groupValues[2].uppercase(Locale.ROOT)
        val bytes = when {
            unit.startsWith("T") -> value * 1024.0 * 1024.0 * 1024.0 * 1024.0
            unit.startsWith("G") -> value * 1024.0 * 1024.0 * 1024.0
            unit.startsWith("M") -> value * 1024.0 * 1024.0
            else -> return null
        }
        return bytes.roundToLong().takeIf { it in 5_000_000L..250_000_000_000L }
    }

    private fun inferExtension(url: String?, filename: String): String {
        val candidate = (url?.substringBefore('?')?.substringBefore('#').orEmpty() + " " + filename)
            .lowercase(Locale.ROOT)
        val known = listOf("m3u8", "mpd", "mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "flv")
        for (ext in known) {
            if (Regex("\\.$ext(\\b|$)").containsMatchIn(candidate)) return ext
        }
        return "mp4"
    }

    private fun estimateBitrateMbps(sizeBytes: Long?, runtimeMinutes: Int, resolutionPixels: Int): Float {
        if (sizeBytes != null && runtimeMinutes > 0) {
            val seconds = runtimeMinutes * 60.0
            val mbps = (sizeBytes * 8.0) / seconds / 1_000_000.0
            if (mbps in 0.2..160.0) {
                return ((mbps * 10).roundToLong() / 10f)
            }
        }
        // Fallback tier estimates when stream addon omits video size
        return when {
            resolutionPixels >= 2160 -> 24.0f
            resolutionPixels >= 1440 -> 12.0f
            resolutionPixels >= 1080 -> 8.0f
            resolutionPixels >= 720 -> 4.0f
            resolutionPixels >= 480 -> 1.8f
            resolutionPixels > 0 -> 1.0f
            else -> 5.0f
        }
    }

    private data class CatalogSearchTarget(
        val url: String,
        val type: String,
        val addonName: String,
        val addonBaseUrl: String
    )

    private val YEAR_REGEX = Regex("\\b(19\\d{2}|20\\d{2})\\b")
    private val RUNTIME_REGEX = Regex("(\\d{1,3})\\s*min", RegexOption.IGNORE_CASE)
    private val FILE_SIZE_REGEX = Regex("(\\d+(?:[.,]\\d+)?)\\s*(TB|TiB|GB|GiB|MB|MiB)\\b", RegexOption.IGNORE_CASE)
    private val IMDB_ID_REGEX = Regex("^tt\\d+$", RegexOption.IGNORE_CASE)
    private val IMDB_ID_PREFIX_MATCH_REGEX = Regex("^tt\\d+(:|$)", RegexOption.IGNORE_CASE)
    private val IMDB_ID_EXTRACT_REGEX = Regex("^(tt\\d+)(?::|$)", RegexOption.IGNORE_CASE)
    private val IMDB_LINK_REGEX = Regex("imdb\\.com/title/(tt\\d+)", RegexOption.IGNORE_CASE)
}
