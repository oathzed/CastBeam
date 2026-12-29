package com.example.browser

import android.os.Process
import android.util.Base64
import android.util.Log
import android.webkit.CookieManager
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val TAG = "LocalStreamProxy"

/**
 * HTTP relay that injects browser headers (`Referer`, `Origin`, `User-Agent`, `Cookie`)
 * onto EVERY playlist, AES-128 key, and media segment request, and exposes extensionless
 * HLS/DASH endpoints with clean `.m3u8`/`.mpd`/`.mp4` paths.
 *
 * - For LibVLC / Chromecast playback: binds strictly to loopback (`127.0.0.1`).
 * - For DLNA / Roku TVs on the same home Wi-Fi: [registerLan] binds an on-demand
 *   relay restricted exclusively to private LAN clients and adds DLNA streaming headers.
 */
object LocalStreamProxy {

    data class Session(
        val id: String,
        val rootUrl: String,
        val extension: String,
        val referer: String?,
        val origin: String?,
        val userAgent: String?,
        val cookies: String?,
        @Volatile var dropOrigin: Boolean = false,
        @Volatile var dropReferer: Boolean = false
    )

    private const val MAX_SESSIONS = 32
    private const val MAX_SHORT_URLS_PER_SESSION = 2048
    @Volatile
    private var pinnedSessionId: String? = null
    private val sessions: MutableMap<String, Session> = Collections.synchronizedMap(
        LinkedHashMap<String, Session>(MAX_SESSIONS, 0.75f, true)
    )
    private val shortUrlMaps: MutableMap<String, MutableMap<String, String>> = Collections.synchronizedMap(
        LinkedHashMap<String, MutableMap<String, String>>(MAX_SESSIONS, 0.75f, true)
    )
    private val reverseUrlMaps: MutableMap<String, MutableMap<String, String>> = Collections.synchronizedMap(
        LinkedHashMap<String, MutableMap<String, String>>(MAX_SESSIONS, 0.75f, true)
    )
    private val urlCounter = java.util.concurrent.atomic.AtomicLong(1L)
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var loopbackSocket: ServerSocket? = null

    @Volatile
    private var loopbackPort: Int = 0

    @Volatile
    private var lanSocket: ServerSocket? = null

    @Volatile
    private var lanPort: Int = 0

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    @Synchronized
    private fun ensureLoopbackStarted(): Int {
        val existing = loopbackSocket
        if (existing != null && !existing.isClosed && loopbackPort > 0) {
            return loopbackPort
        }
        val socket = ServerSocket(0, 48, InetAddress.getByName("127.0.0.1"))
        loopbackSocket = socket
        loopbackPort = socket.localPort
        executor.execute { acceptLoop(socket, lanOnly = false) }
        Log.d(TAG, "Loopback proxy listening on 127.0.0.1:$loopbackPort")
        return loopbackPort
    }

    @Synchronized
    private fun ensureLanStarted(): Int {
        val existing = lanSocket
        if (existing != null && !existing.isClosed && lanPort > 0) {
            return lanPort
        }
        val socket = ServerSocket(0, 48, InetAddress.getByName("0.0.0.0"))
        lanSocket = socket
        lanPort = socket.localPort
        executor.execute { acceptLoop(socket, lanOnly = true) }
        Log.d(TAG, "LAN TV relay listening on 0.0.0.0:$lanPort")
        return lanPort
    }

    /**
     * Registers a stream for local LibVLC / Chromecast playback using `127.0.0.1`.
     */
    fun register(
        targetUrl: String,
        extension: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?,
        deriveOriginIfMissing: Boolean = true,
        dropRefererInitially: Boolean = false
    ): String {
        val port = ensureLoopbackStarted()
        val session = storeSession(
            targetUrl,
            extension,
            referer,
            origin,
            userAgent,
            cookies,
            deriveOriginIfMissing,
            dropRefererInitially
        )
        return "http://127.0.0.1:$port/s/${session.id}/stream.${session.extension}"
    }

    /**
     * Registers a stream for external LAN TVs (Samsung/LG/Sony DLNA, Roku) using
     * the phone's Wi-Fi IPv4 address so the TV can pull playlists, keys, and segments directly.
     */
    fun registerLan(
        targetUrl: String,
        extension: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?,
        deriveOriginIfMissing: Boolean = true,
        dropRefererInitially: Boolean = false
    ): String? {
        val wifiIp = getLocalWifiIpv4() ?: return null
        val port = ensureLanStarted()
        val session = storeSession(
            targetUrl,
            extension,
            referer,
            origin,
            userAgent,
            cookies,
            deriveOriginIfMissing,
            dropRefererInitially
        )
        return "http://$wifiIp:$port/s/${session.id}/stream.${session.extension}"
    }

    private fun storeSession(
        targetUrl: String,
        extension: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?,
        deriveOriginIfMissing: Boolean = true,
        dropRefererInitially: Boolean = false
    ): Session {
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val cleanExt = extension.lowercase(Locale.US).ifBlank { "m3u8" }
        val resolvedOrigin = origin?.takeIf { it.isNotBlank() }
            ?: if (deriveOriginIfMissing && !dropRefererInitially) StreamResolver.deriveOrigin(referer) else null
        val session = Session(
            id = id,
            rootUrl = targetUrl,
            extension = cleanExt,
            referer = referer?.takeIf { it.isNotBlank() },
            origin = resolvedOrigin,
            userAgent = userAgent?.takeIf { it.isNotBlank() },
            cookies = cookies?.takeIf { it.isNotBlank() },
            dropOrigin = dropRefererInitially || (!deriveOriginIfMissing && origin.isNullOrBlank()),
            dropReferer = dropRefererInitially
        )
        synchronized(sessions) {
            if (sessions.size >= MAX_SESSIONS) {
                val iterator = sessions.entries.iterator()
                while (iterator.hasNext() && sessions.size >= MAX_SESSIONS) {
                    val entry = iterator.next()
                    if (entry.key != pinnedSessionId) {
                        val removedId = entry.key
                        iterator.remove()
                        shortUrlMaps.remove(removedId)
                        reverseUrlMaps.remove(removedId)
                    }
                }
            }
            sessions[id] = session
        }
        return session
    }

    fun extractSessionId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val match = Regex("""/(?:s|u)/([^/?#]+)/""").find(url) ?: return null
        return match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    /**
     * Pins the currently casting proxy session so browsing other pages can never
     * evict its playlists, keys, or segments mid-stream.
     */
    fun pinActiveUrl(url: String?) {
        pinnedSessionId = extractSessionId(url)
    }

    /**
     * Converts a LAN proxy URL (`http://<wifiIp>:<lanPort>/s/...`) to a loopback URL
     * (`http://127.0.0.1:<loopbackPort>/s/...`) when falling back to local LibVLC.
     */
    fun toLoopbackUrl(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val path = uri.rawPath ?: return url
        if (!path.startsWith("/s/") && !path.startsWith("/u/")) return url
        val port = ensureLoopbackStarted()
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return "http://127.0.0.1:$port$path$query"
    }

    fun isProxyUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.contains("/s/") && url.contains("/stream.") || url.contains("/u/")
    }

    fun getLocalWifiIpv4(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallbackIp: String? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val ifaceName = iface.name.orEmpty().lowercase(Locale.US)
                if (ifaceName.startsWith("tun") || ifaceName.startsWith("ppp") || ifaceName.startsWith("rmnet")) {
                    continue
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ifaceName.startsWith("wlan") || ifaceName.startsWith("eth") || ifaceName.startsWith("ap")) {
                            return ip
                        }
                        if (fallbackIp == null) fallbackIp = ip
                    }
                }
            }
            fallbackIp
        } catch (_: Exception) {
            null
        }
    }

    private fun isPrivateClient(addr: InetAddress?): Boolean {
        if (addr == null) return false
        return addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
    }

    private fun acceptLoop(server: ServerSocket, lanOnly: Boolean) {
        while (!server.isClosed) {
            try {
                val clientSocket = server.accept()
                if (lanOnly && !isPrivateClient(clientSocket.inetAddress)) {
                    runCatching { clientSocket.close() }
                    continue
                }
                executor.execute { handleClient(clientSocket, isLan = lanOnly) }
            } catch (_: Exception) {
                break
            }
        }
    }

    private fun handleClient(socket: Socket, isLan: Boolean) {
        socket.use { sock ->
            try {
                sock.soTimeout = 30_000
                sock.tcpNoDelay = true
                runCatching { sock.sendBufferSize = 256 * 1024 }
                runCatching { sock.receiveBufferSize = 256 * 1024 }
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase(Locale.US)
                val path = parts[1].substringBefore('?')

                var rangeHeader: String? = null
                var hostHeader: String? = null
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        rangeHeader = line.substringAfter(':').trim()
                    } else if (line.startsWith("Host:", ignoreCase = true)) {
                        hostHeader = line.substringAfter(':').trim()
                    }
                }

                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                val resolved = resolveTarget(path)
                if (resolved == null) {
                    writeSimpleError(out, 404, "Not Found")
                    return
                }
                val (session, targetUrl) = resolved

                val baseOrigin = when {
                    !hostHeader.isNullOrBlank() -> "http://$hostHeader"
                    isLan -> "http://${getLocalWifiIpv4() ?: "127.0.0.1"}:$lanPort"
                    else -> "http://127.0.0.1:$loopbackPort"
                }

                val isExplicitPlaylistRequest = path.endsWith(".m3u8", ignoreCase = true) ||
                    session.extension == "m3u8" && path.startsWith("/s/") ||
                    extractPathExtension(targetUrl) == "m3u8"

                // Kodi's libcurl often sends HEAD before GET. Many live CDNs reject HEAD (403/405),
                // and unrewritten playlist Content-Length values are wrong after URL rewriting.
                if (method == "HEAD" && isExplicitPlaylistRequest) {
                    val headerText = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/vnd.apple.mpegurl\r\n")
                        append("Cache-Control: no-cache\r\n")
                        appendDlnaHeaders(isLiveOrPlaylist = true)
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    return
                }

                val liveCookie = runCatching { CookieManager.getInstance().getCookie(targetUrl) }.getOrNull()
                val cookie = mergeCookies(session.cookies, liveCookie)
                fun buildUpstreamRequest(includeOrigin: Boolean, includeReferer: Boolean): Request {
                    val reqBuilder = Request.Builder()
                        .url(targetUrl)
                        .header("Accept", "*/*")
                        .header("Accept-Language", "en-US,en;q=0.9")
                    if (includeReferer && !session.referer.isNullOrBlank()) reqBuilder.header("Referer", session.referer)
                    if (includeOrigin && !session.origin.isNullOrBlank()) reqBuilder.header("Origin", session.origin)
                    if (!session.userAgent.isNullOrBlank()) reqBuilder.header("User-Agent", session.userAgent)
                    if (!cookie.isNullOrBlank()) reqBuilder.header("Cookie", cookie)
                    if (!rangeHeader.isNullOrBlank() && !isExplicitPlaylistRequest) {
                        reqBuilder.header("Range", rangeHeader)
                    }
                    if (method == "HEAD") {
                        reqBuilder.head()
                    } else {
                        reqBuilder.get()
                    }
                    return reqBuilder.build()
                }

                val sendRefererInitially = !session.dropReferer && !session.referer.isNullOrBlank()
                val sendOriginInitially = !session.dropOrigin && !session.origin.isNullOrBlank()
                var upstreamResp = executeWithRetry(
                    buildUpstreamRequest(
                        includeOrigin = sendOriginInitially,
                        includeReferer = sendRefererInitially
                    )
                )
                if ((upstreamResp.code == 401 || upstreamResp.code == 403) && sendOriginInitially) {
                    upstreamResp.close()
                    val retryNoOrigin = executeWithRetry(
                        buildUpstreamRequest(
                            includeOrigin = false,
                            includeReferer = sendRefererInitially
                        )
                    )
                    if (retryNoOrigin.isSuccessful || retryNoOrigin.code == 206) {
                        session.dropOrigin = true
                        Log.i(TAG, "Upstream succeeded after dropping Origin header for ${session.id}")
                    }
                    upstreamResp = retryNoOrigin
                }
                if ((upstreamResp.code == 401 || upstreamResp.code == 403) && sendRefererInitially) {
                    upstreamResp.close()
                    val retryNoReferer = executeWithRetry(
                        buildUpstreamRequest(
                            includeOrigin = false,
                            includeReferer = false
                        )
                    )
                    if (retryNoReferer.isSuccessful || retryNoReferer.code == 206) {
                        session.dropOrigin = true
                        session.dropReferer = true
                        Log.i(TAG, "Upstream succeeded after dropping Referer header for ${session.id}")
                    }
                    upstreamResp = retryNoReferer
                }

                upstreamResp.use { resp ->
                    val contentType = resp.header("Content-Type").orEmpty()
                    val lowerCt = contentType.substringBefore(';').trim().lowercase(Locale.US)
                    val isDashPath = path.endsWith(".mpd", ignoreCase = true) ||
                        (session.extension == "mpd" && path.startsWith("/s/")) ||
                        extractPathExtension(targetUrl) == "mpd"
                    val isExplicitVideo = (lowerCt.startsWith("video/") || lowerCt.startsWith("audio/")) &&
                        !lowerCt.contains("mpegurl")
                    val isPlaylistCandidate = lowerCt.contains("mpegurl") ||
                        lowerCt.contains("dash+xml") ||
                        isExplicitPlaylistRequest ||
                        isDashPath ||
                        path.startsWith("/s/") ||
                        lowerCt.startsWith("text/") ||
                        lowerCt.startsWith("image/") ||
                        lowerCt.startsWith("binary/") ||
                        lowerCt.contains("xml") ||
                        lowerCt.contains("json") ||
                        lowerCt.isBlank() ||
                        lowerCt == "application/octet-stream" ||
                        lowerCt == "application/x-unknown"

                    if (!resp.isSuccessful && resp.code != 206) {
                        Log.w(TAG, "Upstream HTTP ${resp.code} for $method ${path.take(64)} -> ${targetUrl.take(120)}")
                    }

                    val body = resp.body
                    if (method == "HEAD" || body == null) {
                        val safeCode = if (method == "HEAD" && (resp.code == 403 || resp.code == 405)) 200 else resp.code
                        val safeMessage = if (safeCode == 200) "OK" else resp.message.ifBlank { "OK" }
                        val resolvedCt = resolveSegmentContentType(path, contentType)
                        val headerText = buildString {
                            append("HTTP/1.1 $safeCode $safeMessage\r\n")
                            if (resolvedCt.isNotBlank()) append("Content-Type: $resolvedCt\r\n")
                            if (safeCode == resp.code) {
                                resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                                resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                                resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                            }
                            appendDlnaHeaders(isLiveOrPlaylist = isExplicitPlaylistRequest || isDashPath)
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                        return
                    }

                    if (isPlaylistCandidate && (!isExplicitVideo || isExplicitPlaylistRequest || isDashPath) && resp.isSuccessful) {
                        val rawStream = body.byteStream()
                        val peekBuf = ByteArray(128)
                        var peekLen = 0
                        while (peekLen < peekBuf.size) {
                            val n = rawStream.read(peekBuf, peekLen, peekBuf.size - peekLen)
                            if (n <= 0) break
                            peekLen += n
                        }
                        val prefix = String(peekBuf, 0, peekLen, Charsets.UTF_8)
                            .removePrefix("\uFEFF")
                            .trimStart()
                        val lowerPrefix = prefix.lowercase(Locale.US)

                        if (prefix.startsWith("#EXTM3U")) {
                            val rest = readCappedBytes(rawStream, 2 * 1024 * 1024)
                            val fullPlaylist = String(peekBuf, 0, peekLen, Charsets.UTF_8) +
                                String(rest, Charsets.UTF_8)
                            val finalBaseUrl = resp.request.url.toString()
                            val rewritten = rewriteHlsPlaylist(fullPlaylist, finalBaseUrl, session.id, baseOrigin)
                            val payload = rewritten.toByteArray(Charsets.UTF_8)
                            val headerText = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: application/vnd.apple.mpegurl\r\n")
                                append("Content-Length: ${payload.size}\r\n")
                                append("Cache-Control: no-cache\r\n")
                                appendDlnaHeaders(isLiveOrPlaylist = true)
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                            out.write(payload)
                            out.flush()
                            return
                        } else if (prefix.contains("<MPD", ignoreCase = true) || isDashPath && lowerPrefix.startsWith("<?xml")) {
                            val rest = readCappedBytes(rawStream, 2 * 1024 * 1024)
                            val fullManifest = String(peekBuf, 0, peekLen, Charsets.UTF_8) +
                                String(rest, Charsets.UTF_8)
                            val finalBaseUrl = resp.request.url.toString()
                            val rewritten = rewriteDashManifest(fullManifest, finalBaseUrl)
                            val payload = rewritten.toByteArray(Charsets.UTF_8)
                            val headerText = buildString {
                                append("HTTP/1.1 200 OK\r\n")
                                append("Content-Type: application/dash+xml\r\n")
                                append("Content-Length: ${payload.size}\r\n")
                                append("Cache-Control: no-cache\r\n")
                                appendDlnaHeaders(isLiveOrPlaylist = true)
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                            out.write(payload)
                            out.flush()
                            return
                        } else if (lowerPrefix.startsWith("<!doctype html") || lowerPrefix.startsWith("<html")) {
                            val lowerPath = path.lowercase(Locale.US)
                            val looksLikeMediaTarget = isExplicitPlaylistRequest ||
                                isDashPath ||
                                path.startsWith("/s/") ||
                                lowerPath.endsWith(".ts") ||
                                lowerPath.endsWith(".m4s") ||
                                lowerPath.endsWith(".mp4")
                            if (looksLikeMediaTarget) {
                                Log.w(TAG, "Upstream returned HTML page (HTTP ${resp.code}) for media request ${path.take(64)} -> ${targetUrl.take(120)}")
                                writeSimpleError(out, 502, "Bad Gateway")
                                return
                            }
                        }

                        val resolvedCt = resolveSegmentContentType(path, contentType)
                        val headerText = buildString {
                            append("HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n")
                            append("Content-Type: $resolvedCt\r\n")
                            resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                            resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                            resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                            appendDlnaHeaders(isLiveOrPlaylist = false)
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                        if (peekLen > 0) out.write(peekBuf, 0, peekLen)
                        pipeStream(rawStream, out)
                        out.flush()
                        return
                    }

                    val resolvedCt = resolveSegmentContentType(path, contentType)
                    val headerText = buildString {
                        append("HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n")
                        append("Content-Type: $resolvedCt\r\n")
                        resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                        resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                        resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                        appendDlnaHeaders(isLiveOrPlaylist = isExplicitPlaylistRequest)
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                    pipeStream(body.byteStream(), out)
                    out.flush()
                }
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                val isExpectedDisconnect = msg.contains("Broken pipe", ignoreCase = true) ||
                    msg.contains("Connection reset", ignoreCase = true) ||
                    msg.contains("Socket closed", ignoreCase = true)
                if (!isExpectedDisconnect) {
                    Log.w(TAG, "Proxy request error: ${e.javaClass.simpleName}: $msg")
                }
            }
        }
    }

    private fun StringBuilder.appendDlnaHeaders(isLiveOrPlaylist: Boolean = false) {
        append("transferMode.dlna.org: Streaming\r\n")
        val op = if (isLiveOrPlaylist) "00" else "01"
        append("contentFeatures.dlna.org: DLNA.ORG_OP=$op;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
        append("Access-Control-Allow-Origin: *\r\n")
    }

    private fun resolveSegmentContentType(path: String, upstreamContentType: String): String {
        val lowerPath = path.lowercase(Locale.US)
        val lowerUpstream = upstreamContentType.substringBefore(';').trim().lowercase(Locale.US)
        val isMisleading = lowerUpstream.isBlank() ||
            lowerUpstream == "application/octet-stream" ||
            lowerUpstream == "binary/octet-stream" ||
            lowerUpstream == "application/x-unknown" ||
            lowerUpstream.startsWith("image/") ||
            lowerUpstream.startsWith("text/")
        if (isMisleading) {
            return when {
                lowerPath.endsWith(".m3u8") -> "application/vnd.apple.mpegurl"
                lowerPath.endsWith(".ts") || lowerPath.endsWith(".m2ts") -> "video/mp2t"
                lowerPath.endsWith(".m4s") -> "video/iso.segment"
                lowerPath.endsWith(".mp4") -> "video/mp4"
                lowerPath.endsWith(".aac") -> "audio/aac"
                lowerPath.endsWith(".mp3") -> "audio/mpeg"
                lowerPath.endsWith(".vtt") || lowerPath.endsWith(".webvtt") -> "text/vtt"
                else -> upstreamContentType.ifBlank { "application/octet-stream" }
            }
        }
        return upstreamContentType
    }

    private fun extractPathExtension(url: String): String {
        val withoutQuery = url.substringBefore('?').substringBefore('#')
        val lastSegment = withoutQuery.substringAfterLast('/')
        if (!lastSegment.contains('.')) return ""
        return lastSegment.substringAfterLast('.').lowercase(Locale.US)
    }

    private fun getOrCreateShortToken(sessionId: String, absUrl: String): String {
        synchronized(shortUrlMaps) {
            val rev = reverseUrlMaps.getOrPut(sessionId) {
                LinkedHashMap(64, 0.75f, true)
            }
            val existing = rev[absUrl]
            if (existing != null) return existing

            val fwd = shortUrlMaps.getOrPut(sessionId) {
                LinkedHashMap(64, 0.75f, true)
            }
            if (fwd.size >= MAX_SHORT_URLS_PER_SESSION) {
                val iterator = fwd.entries.iterator()
                repeat(128) {
                    if (iterator.hasNext()) {
                        val oldest = iterator.next()
                        rev.remove(oldest.value)
                        iterator.remove()
                    }
                }
            }
            val token = "t${java.lang.Long.toString(urlCounter.getAndIncrement(), 36)}"
            fwd[token] = absUrl
            rev[absUrl] = token
            return token
        }
    }

    private fun resolveTarget(path: String): Pair<Session, String>? {
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.size < 2) return null
        return when (segments[0]) {
            "s" -> {
                val session = sessions[segments[1]] ?: return null
                session to session.rootUrl
            }
            "u" -> {
                if (segments.size < 3) return null
                val sessionId = segments[1]
                val session = sessions[sessionId] ?: return null
                val tokenOrEncoded = segments[2].substringBefore('.')
                val mappedUrl = synchronized(shortUrlMaps) {
                    shortUrlMaps[sessionId]?.get(tokenOrEncoded)
                }
                if (mappedUrl != null) {
                    return session to mappedUrl
                }
                val decoded = try {
                    String(
                        Base64.decode(tokenOrEncoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                        Charsets.UTF_8
                    )
                } catch (_: Exception) {
                    return null
                }
                if (!decoded.startsWith("http://", ignoreCase = true) &&
                    !decoded.startsWith("https://", ignoreCase = true)
                ) {
                    return null
                }
                session to decoded
            }
            else -> null
        }
    }

    private val allowedHlsExtensions = setOf(
        "m3u8", "m3u", "ts", "m2ts", "mts", "m4s", "mp4", "m4a", "m4v",
        "aac", "mp3", "ac3", "eac3", "vtt", "webvtt", "mkv", "webm"
    )

    private fun rewriteHlsPlaylist(
        content: String,
        baseUrl: String,
        sessionId: String,
        baseOrigin: String
    ): String {
        val uriAttrRegex = Regex("""URI="([^"]+)"""")
        val usesInitMap = content.contains("#EXT-X-MAP", ignoreCase = true)
        var expectVariantPlaylist = false
        var expectMediaSegment = false

        fun proxify(rawRef: String, forcedSuffix: String? = null): String {
            val trimmedRef = rawRef.trim()
                .replace(" ", "%20")
                .replace("|", "%7C")
                .replace("^", "%5E")
                .replace("{", "%7B")
                .replace("}", "%7D")
                .replace("\\", "/")
            val abs = when {
                trimmedRef.startsWith("http://", ignoreCase = true) ||
                    trimmedRef.startsWith("https://", ignoreCase = true) -> trimmedRef
                trimmedRef.startsWith("//") -> {
                    val scheme = runCatching { URI(baseUrl).scheme }.getOrNull() ?: "https"
                    "$scheme:$trimmedRef"
                }
                else -> try {
                    URI(baseUrl).resolve(trimmedRef).toString()
                } catch (_: Exception) {
                    val baseWithoutQuery = baseUrl.substringBefore('?').substringBefore('#')
                    if (trimmedRef.startsWith("/")) {
                        val originMatch = Regex("""^(https?://[^/]+)""").find(baseWithoutQuery)?.groupValues?.getOrNull(1)
                            ?: return rawRef
                        "$originMatch$trimmedRef"
                    } else {
                        val dir = baseWithoutQuery.substringBeforeLast('/')
                        "$dir/$trimmedRef"
                    }
                }
            }
            if (!abs.startsWith("http://", ignoreCase = true) &&
                !abs.startsWith("https://", ignoreCase = true)
            ) {
                return rawRef
            }
            val token = getOrCreateShortToken(sessionId, abs)
            val ext = extractPathExtension(abs)
            val suffix = when {
                forcedSuffix != null -> forcedSuffix
                ext in allowedHlsExtensions -> ".$ext"
                else -> ""
            }
            return "$baseOrigin/u/$sessionId/$token$suffix"
        }

        return content.lines().joinToString("\n") { rawLine ->
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    val upper = trimmed.uppercase(Locale.US)
                    val tagForcedSuffix = when {
                        upper.startsWith("#EXT-X-MEDIA") -> ".m3u8"
                        upper.startsWith("#EXT-X-MAP") -> ".mp4"
                        upper.startsWith("#EXT-X-PART") -> if (usesInitMap) ".m4s" else ".ts"
                        upper.startsWith("#EXT-X-PRELOAD-HINT") -> if (usesInitMap) ".m4s" else ".ts"
                        upper.startsWith("#EXT-X-KEY") -> null
                        else -> null
                    }
                    if (upper.startsWith("#EXT-X-STREAM-INF")) {
                        expectVariantPlaylist = true
                        expectMediaSegment = false
                    } else if (upper.startsWith("#EXTINF")) {
                        expectMediaSegment = true
                        expectVariantPlaylist = false
                    }
                    uriAttrRegex.replace(line) { m ->
                        val ref = m.groupValues[1]
                        val refExt = extractPathExtension(ref)
                        val resolvedSuffix = when {
                            tagForcedSuffix == ".mp4" && refExt == "m4s" -> ".m4s"
                            tagForcedSuffix != null && refExt in allowedHlsExtensions && tagForcedSuffix != ".m3u8" -> ".$refExt"
                            else -> tagForcedSuffix
                        }
                        """URI="${proxify(ref, resolvedSuffix)}""""
                    }
                }
                else -> {
                    val urlExt = extractPathExtension(trimmed)
                    val suffix = when {
                        expectVariantPlaylist -> ".m3u8"
                        expectMediaSegment -> when {
                            urlExt in allowedHlsExtensions -> ".$urlExt"
                            usesInitMap -> ".m4s"
                            // FFmpeg's HLS demuxer in Kodi rejects extensionless or disguised (.jpg/.png/.html) chunks.
                            else -> ".ts"
                        }
                        urlExt in allowedHlsExtensions -> ".$urlExt"
                        else -> ""
                    }
                    expectVariantPlaylist = false
                    expectMediaSegment = false
                    proxify(trimmed, suffix)
                }
            }
        }
    }

    private fun rewriteDashManifest(manifest: String, baseUrl: String): String {
        val baseDir = baseUrl.substringBefore('?').substringBefore('#').let { clean ->
            val slash = clean.lastIndexOf('/')
            if (slash > clean.indexOf("://") + 2) clean.substring(0, slash + 1) else "$clean/"
        }
        val baseUrlTagRegex = Regex("""<BaseURL>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
        if (baseUrlTagRegex.containsMatchIn(manifest)) {
            return baseUrlTagRegex.replace(manifest) { m ->
                val raw = m.groupValues[1].trim()
                if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                    m.value
                } else {
                    val abs = runCatching { URI(baseUrl).resolve(raw).toString() }.getOrDefault("$baseDir$raw")
                    "<BaseURL>$abs</BaseURL>"
                }
            }
        }
        val mpdOpenRegex = Regex("""<MPD\b[^>]*>""", RegexOption.IGNORE_CASE)
        val match = mpdOpenRegex.find(manifest) ?: return manifest
        val insertion = "${match.value}\n  <BaseURL>$baseDir</BaseURL>"
        return manifest.replaceRange(match.range, insertion)
    }

    private fun readCappedBytes(stream: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun pipeStream(input: java.io.InputStream, output: BufferedOutputStream) {
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_FOREGROUND) }
        try {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                // Flush immediately so live TS chunks, fMP4 init atoms, and small MP4 reads never stall
                // waiting for the 64 KB BufferedOutputStream buffer to fill.
                output.flush()
            }
        } finally {
            if (prevPriority != null) {
                runCatching { Process.setThreadPriority(prevPriority) }
            }
        }
    }

    private fun executeWithRetry(request: Request): okhttp3.Response {
        var lastError: IOException? = null
        repeat(2) { attempt ->
            try {
                val resp = client.newCall(request).execute()
                val isTransient = resp.code == 429 || resp.code == 500 ||
                    resp.code == 502 || resp.code == 503 || resp.code == 504
                if (isTransient && attempt == 0) {
                    resp.close()
                    try {
                        Thread.sleep(350L)
                    } catch (_: InterruptedException) {
                    }
                } else {
                    return resp
                }
            } catch (e: IOException) {
                lastError = e
                if (attempt == 0) {
                    try {
                        Thread.sleep(350L)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
        throw lastError ?: IOException("Upstream request failed")
    }

    private fun mergeCookies(primary: String?, secondary: String?): String? {
        val p = primary?.trim().orEmpty()
        val s = secondary?.trim().orEmpty()
        if (p.isEmpty()) return s.ifEmpty { null }
        if (s.isEmpty()) return p
        val merged = LinkedHashMap<String, String>()
        fun absorb(header: String) {
            header.split(';').forEach { part ->
                val trimmed = part.trim()
                val eq = trimmed.indexOf('=')
                if (eq > 0) {
                    val name = trimmed.substring(0, eq).trim()
                    merged[name] = trimmed
                }
            }
        }
        absorb(p)
        absorb(s)
        return merged.values.joinToString("; ").ifEmpty { null }
    }

    private fun writeSimpleError(out: BufferedOutputStream, code: Int, message: String) {
        val text = "HTTP/1.1 $code $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(text.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }
}
