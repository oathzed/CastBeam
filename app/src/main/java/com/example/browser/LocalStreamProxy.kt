package com.example.browser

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
        val cookies: String?
    )

    private const val MAX_SESSIONS = 32
    @Volatile
    private var pinnedSessionId: String? = null
    private val sessions: MutableMap<String, Session> = Collections.synchronizedMap(
        LinkedHashMap<String, Session>(MAX_SESSIONS, 0.75f, true)
    )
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
        cookies: String?
    ): String {
        val port = ensureLoopbackStarted()
        val session = storeSession(targetUrl, extension, referer, origin, userAgent, cookies)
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
        cookies: String?
    ): String? {
        val wifiIp = getLocalWifiIpv4() ?: return null
        val port = ensureLanStarted()
        val session = storeSession(targetUrl, extension, referer, origin, userAgent, cookies)
        return "http://$wifiIp:$port/s/${session.id}/stream.${session.extension}"
    }

    private fun storeSession(
        targetUrl: String,
        extension: String,
        referer: String?,
        origin: String?,
        userAgent: String?,
        cookies: String?
    ): Session {
        val id = UUID.randomUUID().toString().replace("-", "").take(12)
        val cleanExt = extension.lowercase(Locale.US).ifBlank { "m3u8" }
        val session = Session(
            id = id,
            rootUrl = targetUrl,
            extension = cleanExt,
            referer = referer?.takeIf { it.isNotBlank() },
            origin = origin?.takeIf { it.isNotBlank() } ?: StreamResolver.deriveOrigin(referer),
            userAgent = userAgent?.takeIf { it.isNotBlank() },
            cookies = cookies?.takeIf { it.isNotBlank() }
        )
        synchronized(sessions) {
            if (sessions.size >= MAX_SESSIONS) {
                val iterator = sessions.entries.iterator()
                while (iterator.hasNext() && sessions.size >= MAX_SESSIONS) {
                    val entry = iterator.next()
                    if (entry.key != pinnedSessionId) {
                        iterator.remove()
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

                val out = BufferedOutputStream(sock.getOutputStream())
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
                    targetUrl.lowercase(Locale.US).contains(".m3u8")
                val reqBuilder = Request.Builder()
                    .url(targetUrl)
                    .header("Accept", "*/*")
                if (!session.referer.isNullOrBlank()) reqBuilder.header("Referer", session.referer)
                if (!session.origin.isNullOrBlank()) reqBuilder.header("Origin", session.origin)
                if (!session.userAgent.isNullOrBlank()) reqBuilder.header("User-Agent", session.userAgent)
                val cookie = session.cookies
                    ?: runCatching { CookieManager.getInstance().getCookie(targetUrl) }.getOrNull()
                if (!cookie.isNullOrBlank()) reqBuilder.header("Cookie", cookie)
                if (!rangeHeader.isNullOrBlank() && !isExplicitPlaylistRequest) {
                    reqBuilder.header("Range", rangeHeader)
                }

                if (method == "HEAD") {
                    reqBuilder.head()
                } else {
                    reqBuilder.get()
                }

                executeWithRetry(reqBuilder.build()).use { resp ->
                    val contentType = resp.header("Content-Type").orEmpty()
                    val lowerCt = contentType.substringBefore(';').trim().lowercase(Locale.US)
                    val isPlaylistCandidate = lowerCt.contains("mpegurl") ||
                        targetUrl.lowercase(Locale.US).contains(".m3u8") ||
                        path.endsWith(".m3u8", ignoreCase = true) ||
                        lowerCt.startsWith("text/") ||
                        lowerCt.isBlank() ||
                        lowerCt == "application/octet-stream"

                    val body = resp.body
                    if (method == "HEAD" || body == null) {
                        val headerText = buildString {
                            append("HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n")
                            if (contentType.isNotBlank()) append("Content-Type: $contentType\r\n")
                            resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                            resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                            resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                            appendDlnaHeaders()
                            append("Connection: close\r\n\r\n")
                        }
                        out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                        return
                    }

                    val isExplicitVideo = lowerCt.startsWith("video/") && !lowerCt.contains("mpegurl")
                    if (isPlaylistCandidate && !isExplicitVideo && resp.isSuccessful) {
                        val rawStream = body.byteStream()
                        val peekBuf = ByteArray(64)
                        var peekLen = 0
                        while (peekLen < peekBuf.size) {
                            val n = rawStream.read(peekBuf, peekLen, peekBuf.size - peekLen)
                            if (n <= 0) break
                            peekLen += n
                        }
                        val prefix = String(peekBuf, 0, peekLen, Charsets.UTF_8)
                            .removePrefix("\uFEFF")
                            .trimStart()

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
                                appendDlnaHeaders()
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                            out.write(payload)
                            out.flush()
                            return
                        } else {
                            val headerText = buildString {
                                append("HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n")
                                append("Content-Type: ${contentType.ifBlank { "application/octet-stream" }}\r\n")
                                resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                                resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                                resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                                appendDlnaHeaders()
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                            if (peekLen > 0) out.write(peekBuf, 0, peekLen)
                            pipeStream(rawStream, out)
                            out.flush()
                            return
                        }
                    }

                    val headerText = buildString {
                        append("HTTP/1.1 ${resp.code} ${resp.message.ifBlank { "OK" }}\r\n")
                        append("Content-Type: ${contentType.ifBlank { "application/octet-stream" }}\r\n")
                        resp.header("Content-Length")?.let { append("Content-Length: $it\r\n") }
                        resp.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
                        resp.header("Accept-Ranges")?.let { append("Accept-Ranges: $it\r\n") }
                        appendDlnaHeaders()
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headerText.toByteArray(Charsets.ISO_8859_1))
                    pipeStream(body.byteStream(), out)
                    out.flush()
                }
            } catch (_: Exception) {
                // Broken pipe / closed socket on seek or stop is normal
            }
        }
    }

    private fun StringBuilder.appendDlnaHeaders() {
        append("transferMode.dlna.org: Streaming\r\n")
        append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
        append("Access-Control-Allow-Origin: *\r\n")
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
                val session = sessions[segments[1]] ?: return null
                val encoded = segments[2].substringBefore('.')
                val decoded = try {
                    String(
                        Base64.decode(encoded, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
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

    private fun rewriteHlsPlaylist(
        content: String,
        baseUrl: String,
        sessionId: String,
        baseOrigin: String
    ): String {
        val uriAttrRegex = Regex("""URI="([^"]+)"""")

        fun proxify(rawRef: String): String {
            val abs = try {
                URI(baseUrl).resolve(rawRef.trim()).toString()
            } catch (_: Exception) {
                if (rawRef.startsWith("http", ignoreCase = true)) rawRef.trim() else return rawRef
            }
            val encoded = Base64.encodeToString(
                abs.toByteArray(Charsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
            val suffix = when {
                abs.lowercase(Locale.US).contains(".m3u8") -> ".m3u8"
                abs.lowercase(Locale.US).contains(".m2ts") -> ".m2ts"
                abs.lowercase(Locale.US).contains(".ts") -> ".ts"
                abs.lowercase(Locale.US).contains(".m4s") -> ".m4s"
                abs.lowercase(Locale.US).contains(".mp4") -> ".mp4"
                else -> ""
            }
            return "$baseOrigin/u/$sessionId/$encoded$suffix"
        }

        return content.lines().joinToString("\n") { rawLine ->
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> line
                trimmed.startsWith("#") -> {
                    uriAttrRegex.replace(line) { m ->
                        """URI="${proxify(m.groupValues[1])}""""
                    }
                }
                else -> proxify(trimmed)
            }
        }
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
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            output.write(buf, 0, n)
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

    private fun writeSimpleError(out: BufferedOutputStream, code: Int, message: String) {
        val text = "HTTP/1.1 $code $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(text.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }
}
