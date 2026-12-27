package com.example.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.vlc.CastProtocol
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

private const val SSDP_TAG = "SsdpDeviceDiscovery"
private const val SSDP_GROUP = "239.255.255.190"
private const val SSDP_PORT = 1900

data class SsdpDiscoveredDevice(
    val id: String,
    val udn: String,
    val displayName: String,
    val manufacturer: String? = null,
    val modelName: String? = null,
    val ipAddress: String,
    val port: Int,
    val protocol: CastProtocol,
    val avTransportUrl: String? = null,
    val renderingControlUrl: String? = null,
    val dialApplicationUrl: String? = null,
    val canVideo: Boolean = true,
    val canAudio: Boolean = true
)

/**
 * Discovers non-Chromecast smart TVs and streaming devices on the local Wi-Fi network
 * via SSDP (UDP 239.255.255.190:1900):
 * - DLNA / UPnP MediaRenderers (Samsung Tizen, LG webOS, Sony Bravia, Hisense, Xbox, Kodi,
 *   and Fire TV running a DLNA receiver app)
 * - Roku TVs & Roku Players (`roku:ecp`)
 * - DIAL smart TVs / Amazon Fire TV (`urn:dial-multiscreen-org:service:dial:1`)
 */
class SsdpDeviceDiscovery(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val onDevicesChanged: (List<SsdpDiscoveredDevice>) -> Unit,
    private val onStatusChanged: (active: Boolean) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isScanning = AtomicBoolean(false)
    private val isReleased = AtomicBoolean(false)
    private val scanGeneration = AtomicInteger(0)

    private var scanExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val xmlExecutor: ExecutorService = Executors.newFixedThreadPool(4)

    @Volatile
    private var activeSocket: DatagramSocket? = null

    private val discoveredByKey = ConcurrentHashMap<String, SsdpDiscoveredDevice>()
    private val inspectedLocations = ConcurrentHashMap.newKeySet<String>()

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val searchTargets = listOf(
        "urn:schemas-upnp-org:device:MediaRenderer:1",
        "urn:schemas-upnp-org:service:AVTransport:1",
        "roku:ecp",
        "urn:dial-multiscreen-org:service:dial:1",
        "ssdp:all"
    )

    fun start(clearExisting: Boolean = false) {
        if (isReleased.get()) return
        stop(clearDevices = clearExisting)

        val gen = scanGeneration.incrementAndGet()
        inspectedLocations.clear()
        isScanning.set(true)
        postStatus(true)

        try {
            scanExecutor.execute { runSsdpScan(gen) }
        } catch (t: Throwable) {
            Log.w(SSDP_TAG, "Failed launching SSDP scan", t)
            isScanning.set(false)
            postStatus(false)
        }
    }

    fun stop(clearDevices: Boolean = false) {
        scanGeneration.incrementAndGet()
        isScanning.set(false)
        val sock = activeSocket
        activeSocket = null
        try {
            sock?.close()
        } catch (_: Throwable) {
        }
        if (clearDevices) {
            discoveredByKey.clear()
            inspectedLocations.clear()
            publishDevices()
        }
        postStatus(false)
    }

    fun release() {
        if (!isReleased.compareAndSet(false, true)) return
        stop(clearDevices = true)
        runCatching { scanExecutor.shutdownNow() }
        runCatching { xmlExecutor.shutdownNow() }
    }

    private fun runSsdpScan(gen: Int) {
        var socket: DatagramSocket? = null
        try {
            val groupAddr = InetAddress.getByName(SSDP_GROUP)
            socket = DatagramSocket().apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 700
            }
            activeSocket = socket

            // Two staggered rounds maximize response rate across busy mesh Wi-Fi networks
            repeat(2) { round ->
                if (!isCurrentScan(gen)) return
                for (st in searchTargets) {
                    if (!isCurrentScan(gen)) return
                    val query = buildString {
                        append("M-SEARCH * HTTP/1.1\r\n")
                        append("HOST: $SSDP_GROUP:$SSDP_PORT\r\n")
                        append("MAN: \"ssdp:discover\"\r\n")
                        append("MX: 2\r\n")
                        append("ST: $st\r\n")
                        append("\r\n")
                    }
                    val payload = query.toByteArray(Charsets.US_ASCII)
                    val packet = DatagramPacket(payload, payload.size, groupAddr, SSDP_PORT)
                    try {
                        socket.send(packet)
                    } catch (e: Exception) {
                        Log.w(SSDP_TAG, "M-SEARCH send failed for $st", e)
                    }
                }

                val listenUntil = System.currentTimeMillis() + if (round == 0) 3_200L else 2_800L
                val buf = ByteArray(8192)
                while (System.currentTimeMillis() < listenUntil && isCurrentScan(gen)) {
                    val recv = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(recv)
                        val senderIp = recv.address?.hostAddress?.substringBefore('%') ?: continue
                        val raw = String(recv.data, 0, recv.length, Charsets.UTF_8)
                        handleSsdpResponse(gen, senderIp, raw)
                    } catch (_: SocketTimeoutException) {
                        // Continue waiting until deadline
                    } catch (_: Exception) {
                        if (!isCurrentScan(gen)) return
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(SSDP_TAG, "SSDP scan loop ended with error", t)
        } finally {
            try {
                socket?.close()
            } catch (_: Throwable) {
            }
            if (activeSocket === socket) {
                activeSocket = null
            }
            if (scanGeneration.get() == gen) {
                isScanning.set(false)
                postStatus(false)
            }
        }
    }

    private fun isCurrentScan(gen: Int): Boolean =
        !isReleased.get() && isScanning.get() && scanGeneration.get() == gen

    private fun handleSsdpResponse(gen: Int, senderIp: String, raw: String) {
        val headers = parseSsdpHeaders(raw)
        val st = headers["st"].orEmpty()
        val nt = headers["nt"].orEmpty()
        val location = headers["location"]?.trim().orEmpty()
        val usn = headers["usn"]?.trim().orEmpty()
        val server = headers["server"].orEmpty()
        val targetHint = (st.ifBlank { nt }).lowercase(Locale.US)

        if (location.isBlank() || !location.startsWith("http", ignoreCase = true)) {
            return
        }

        val isRoku = targetHint.contains("roku:ecp") || server.contains("roku", ignoreCase = true)
        val isMediaRenderer = targetHint.contains("mediarenderer") || targetHint.contains("avtransport")
        val isDial = targetHint.contains("dial-multiscreen-org") || targetHint.contains("dial:")
        val isInteresting = isRoku || isMediaRenderer || isDial ||
            targetHint.contains("upnp:rootdevice") || targetHint.contains("renderingcontrol")

        if (!isInteresting) return

        val inspectKey = "$senderIp|$location|$isRoku"
        if (!inspectedLocations.add(inspectKey)) return

        try {
            xmlExecutor.execute {
                if (isReleased.get() || scanGeneration.get() != gen) return@execute
                if (isRoku) {
                    inspectRokuDevice(senderIp, location, usn)
                } else {
                    inspectUpnpDevice(senderIp, location, usn, isDialHint = isDial)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun inspectRokuDevice(senderIp: String, location: String, usn: String) {
        val parsedUri = runCatching { URI(location) }.getOrNull()
        val port = parsedUri?.port?.takeIf { it in 1..65535 } ?: 8060
        val deviceInfoUrl = "http://$senderIp:$port/query/device-info"

        var friendlyName: String? = null
        var userDeviceName: String? = null
        var modelName: String? = null
        var serialOrUdn: String? = null

        try {
            val req = Request.Builder().url(deviceInfoUrl).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val xml = resp.body?.string().orEmpty()
                    if (xml.isNotBlank()) {
                        val info = parseSimpleXmlTags(
                            xml,
                            setOf("friendly-device-name", "user-device-name", "model-name", "udn", "serial-number")
                        )
                        friendlyName = info["friendly-device-name"]
                        userDeviceName = info["user-device-name"]
                        modelName = info["model-name"]
                        serialOrUdn = info["udn"] ?: info["serial-number"]
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(SSDP_TAG, "Roku device-info fetch failed for $senderIp:$port", t)
        }

        val display = userDeviceName?.takeIf { it.isNotBlank() }
            ?: friendlyName?.takeIf { it.isNotBlank() }
            ?: modelName?.takeIf { it.isNotBlank() }
            ?: "Roku TV ($senderIp)"
        val udn = serialOrUdn?.ifBlank { null }
            ?: usn.substringBefore("::").ifBlank { "roku:$senderIp:$port" }

        upsertDevice(
            SsdpDiscoveredDevice(
                id = "ssdp:roku:$senderIp",
                udn = udn,
                displayName = display,
                manufacturer = "Roku",
                modelName = modelName ?: "Roku ECP",
                ipAddress = senderIp,
                port = port,
                protocol = CastProtocol.ROKU,
                canVideo = true,
                canAudio = true
            )
        )
    }

    private fun inspectUpnpDevice(
        senderIp: String,
        location: String,
        usn: String,
        isDialHint: Boolean
    ) {
        try {
            val req = Request.Builder().url(location).get().build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                val dialAppUrl = resp.header("Application-URL")?.trim()?.takeIf { it.isNotBlank() }
                val xml = resp.body?.string().orEmpty()
                if (xml.isBlank()) return

                val parsed = parseUpnpDescription(xml, location)
                val ip = runCatching { URI(location).host }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: senderIp
                val port = runCatching { URI(location).port }.getOrNull()
                    ?.takeIf { it in 1..65535 } ?: 80

                val hasAvTransport = !parsed.avTransportUrl.isNullOrBlank()
                val isMediaRendererType = parsed.deviceType.contains("MediaRenderer", ignoreCase = true)
                val isRokuHeader = parsed.manufacturer.contains("Roku", ignoreCase = true) &&
                    parsed.modelName.contains("Roku", ignoreCase = true)
                val isDialDevice = isDialHint || dialAppUrl != null

                val protocol = when {
                    hasAvTransport -> CastProtocol.DLNA
                    isRokuHeader -> CastProtocol.ROKU
                    isDialDevice && !isMediaRendererType -> CastProtocol.DIAL
                    else -> return
                }

                // Ignore DIAL devices that aren't video/TV targets (like printers/routers)
                if (protocol == CastProtocol.DIAL && !looksLikeTvDevice(parsed)) {
                    return
                }

                val name = parsed.friendlyName.ifBlank {
                    listOf(parsed.manufacturer, parsed.modelName)
                        .filter { it.isNotBlank() }
                        .joinToString(" ")
                        .ifBlank { "${protocol.badgeLabel} TV ($ip)" }
                }

                val devicePort = if (protocol == CastProtocol.ROKU) 8060 else port
                val stableId = "ssdp:${protocol.name.lowercase(Locale.US)}:$ip"

                upsertDevice(
                    SsdpDiscoveredDevice(
                        id = stableId,
                        udn = parsed.udn.ifBlank { usn.substringBefore("::").ifBlank { "$ip:$devicePort" } },
                        displayName = name,
                        manufacturer = parsed.manufacturer.takeIf { it.isNotBlank() },
                        modelName = parsed.modelName.takeIf { it.isNotBlank() },
                        ipAddress = ip,
                        port = devicePort,
                        protocol = protocol,
                        avTransportUrl = parsed.avTransportUrl,
                        renderingControlUrl = parsed.renderingControlUrl,
                        dialApplicationUrl = dialAppUrl,
                        canVideo = true,
                        canAudio = true
                    )
                )
            }
        } catch (_: Throwable) {
            // Unreachable or non-UPnP endpoint on the LAN — ignore cleanly
        }
    }

    private fun looksLikeTvDevice(parsed: ParsedUpnpDevice): Boolean {
        val combined = "${parsed.friendlyName} ${parsed.manufacturer} ${parsed.modelName} ${parsed.deviceType}"
            .lowercase(Locale.US)
        return listOf(
            "fire", "amazon", "aft", "tv", "samsung", "lg", "webos", "tizen", "sony",
            "bravia", "hisense", "tcl", "vizio", "roku", "shield", "xbox", "playstation",
            "kodi", "player", "stick", "cube", "media", "screen", "cast", "display", "philips"
        ).any { combined.contains(it) }
    }

    private fun upsertDevice(candidate: SsdpDiscoveredDevice) {
        val key = candidate.ipAddress
        var changed = false
        discoveredByKey.compute(key) { _, existing ->
            if (existing == null) {
                changed = true
                candidate
            } else {
                val existingRank = protocolPriority(existing.protocol)
                val newRank = protocolPriority(candidate.protocol)
                when {
                    newRank > existingRank -> {
                        changed = true
                        candidate.copy(
                            manufacturer = candidate.manufacturer ?: existing.manufacturer,
                            modelName = candidate.modelName ?: existing.modelName,
                            dialApplicationUrl = candidate.dialApplicationUrl ?: existing.dialApplicationUrl
                        )
                    }
                    newRank == existingRank -> {
                        val merged = existing.copy(
                            displayName = if (candidate.displayName.length >= existing.displayName.length &&
                                !candidate.displayName.startsWith("DLNA TV") &&
                                !candidate.displayName.startsWith("Roku TV")
                            ) candidate.displayName else existing.displayName,
                            manufacturer = existing.manufacturer ?: candidate.manufacturer,
                            modelName = existing.modelName ?: candidate.modelName,
                            avTransportUrl = existing.avTransportUrl ?: candidate.avTransportUrl,
                            renderingControlUrl = existing.renderingControlUrl ?: candidate.renderingControlUrl,
                            dialApplicationUrl = existing.dialApplicationUrl ?: candidate.dialApplicationUrl
                        )
                        if (merged != existing) changed = true
                        merged
                    }
                    else -> {
                        val merged = existing.copy(
                            dialApplicationUrl = existing.dialApplicationUrl ?: candidate.dialApplicationUrl,
                            manufacturer = existing.manufacturer ?: candidate.manufacturer
                        )
                        if (merged != existing) changed = true
                        merged
                    }
                }
            }
        }
        if (changed) {
            publishDevices()
        }
    }

    private fun protocolPriority(protocol: CastProtocol): Int = when (protocol) {
        CastProtocol.CHROMECAST -> 7
        CastProtocol.CASTBEAM_TV -> 6
        CastProtocol.KODI -> 5
        CastProtocol.DLNA -> 4
        CastProtocol.ROKU -> 3
        CastProtocol.AIRPLAY -> 2
        CastProtocol.DIAL -> 1
    }

    private fun parseSsdpHeaders(raw: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        raw.lineSequence().drop(1).forEach { line ->
            val colon = line.indexOf(':')
            if (colon > 0) {
                val key = line.substring(0, colon).trim().lowercase(Locale.US)
                val value = line.substring(colon + 1).trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    map[key] = value
                }
            }
        }
        return map
    }

    private data class ParsedUpnpDevice(
        val friendlyName: String = "",
        val manufacturer: String = "",
        val modelName: String = "",
        val udn: String = "",
        val deviceType: String = "",
        val avTransportUrl: String? = null,
        val renderingControlUrl: String? = null
    )

    private fun parseUpnpDescription(xml: String, locationUrl: String): ParsedUpnpDevice {
        var urlBase = locationUrl
        var friendlyName = ""
        var manufacturer = ""
        var modelName = ""
        var udn = ""
        var deviceType = ""
        var avTransportUrl: String? = null
        var renderingControlUrl: String? = null

        var inService = false
        var currentServiceType = ""
        var currentControlUrl = ""
        var currentTag = ""

        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = true }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val tag = parser.name.orEmpty().lowercase(Locale.US)
                    currentTag = tag
                    if (tag == "service") {
                        inService = true
                        currentServiceType = ""
                        currentControlUrl = ""
                    }
                }
                XmlPullParser.TEXT -> {
                    val text = parser.text.orEmpty().trim()
                    if (text.isNotEmpty()) {
                        if (inService) {
                            when (currentTag) {
                                "servicetype" -> currentServiceType = text
                                "controlurl" -> currentControlUrl = text
                            }
                        } else {
                            when (currentTag) {
                                "urlbase" -> urlBase = text
                                "friendlyname" -> if (friendlyName.isBlank()) friendlyName = text
                                "manufacturer" -> if (manufacturer.isBlank()) manufacturer = text
                                "modelname" -> if (modelName.isBlank()) modelName = text
                                "udn" -> if (udn.isBlank()) udn = text
                                "devicetype" -> if (deviceType.isBlank()) deviceType = text
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val tag = parser.name.orEmpty().lowercase(Locale.US)
                    if (tag == "service") {
                        if (currentControlUrl.isNotBlank()) {
                            val resolved = resolveUrl(urlBase, currentControlUrl)
                            if (currentServiceType.contains("AVTransport", ignoreCase = true) && avTransportUrl == null) {
                                avTransportUrl = resolved
                            } else if (currentServiceType.contains("RenderingControl", ignoreCase = true) && renderingControlUrl == null) {
                                renderingControlUrl = resolved
                            }
                        }
                        inService = false
                        currentServiceType = ""
                        currentControlUrl = ""
                    }
                    currentTag = ""
                }
            }
            event = parser.next()
        }

        return ParsedUpnpDevice(
            friendlyName = friendlyName,
            manufacturer = manufacturer,
            modelName = modelName,
            udn = udn,
            deviceType = deviceType,
            avTransportUrl = avTransportUrl,
            renderingControlUrl = renderingControlUrl
        )
    }

    private fun parseSimpleXmlTags(xml: String, targetTags: Set<String>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        var currentTag = ""
        val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> currentTag = parser.name.orEmpty().lowercase(Locale.US)
                XmlPullParser.TEXT -> {
                    val value = parser.text.orEmpty().trim()
                    if (value.isNotEmpty() && currentTag in targetTags) {
                        result[currentTag] = value
                    }
                }
                XmlPullParser.END_TAG -> currentTag = ""
            }
            event = parser.next()
        }
        return result
    }

    private fun resolveUrl(baseUrl: String, relative: String): String {
        return try {
            URI(baseUrl).resolve(relative.trim()).toString()
        } catch (_: Exception) {
            relative.trim()
        }
    }

    private fun publishDevices() {
        val list = discoveredByKey.values.toList()
        mainHandler.post {
            if (!isReleased.get()) {
                onDevicesChanged(list)
            }
        }
    }

    private fun postStatus(active: Boolean) {
        mainHandler.post {
            if (!isReleased.get()) {
                onStatusChanged(active)
            }
        }
    }
}
