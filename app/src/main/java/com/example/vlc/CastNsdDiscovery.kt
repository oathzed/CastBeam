package com.example.vlc

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import java.net.Inet4Address
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

private const val NSD_TAG = "CastNsdDiscovery"
private const val GOOGLE_CAST_SERVICE_TYPE = "_googlecast._tcp."
private const val AMAZON_WHISPERPLAY_SERVICE_TYPE = "_amzn-wplay._tcp."
private const val AIRPLAY_SERVICE_TYPE = "_airplay._tcp."
private const val KODI_SERVICE_TYPE = "_xbmc-jsonrpc-h._tcp."
private const val CASTBEAM_TV_SERVICE_TYPE = "_castbeam-tv._tcp."

data class NsdCastDevice(
    val id: String,
    val serviceName: String,
    val displayName: String,
    val modelName: String?,
    val ipAddress: String,
    val port: Int,
    val canVideo: Boolean,
    val canAudio: Boolean,
    val protocol: CastProtocol = CastProtocol.CHROMECAST
)

/**
 * Discovers Chromecast / Google Cast devices (including NVIDIA Shield TV, Android TV,
 * Google TV, and Nest speakers) using Android's system mDNS daemon ([NsdManager]).
 *
 * Running this alongside LibVLC's `microdns_renderer` avoids common failures where
 * raw multicast sockets miss Ethernet-wired TVs or dual-band/mesh Wi-Fi devices.
 */
class CastNsdDiscovery(
    context: Context,
    private val onDevicesChanged: (List<NsdCastDevice>) -> Unit,
    private val onStatusChanged: (active: Boolean, error: String?) -> Unit
) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val nsdManager: NsdManager? =
        appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val callbackExecutor = Executors.newSingleThreadExecutor()

    private val discoveredDevices = linkedMapOf<String, NsdCastDevice>()
    private val serviceInfoCallbacks = linkedMapOf<String, Any>()
    private val pendingResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var isResolvingLegacy = false
    @Volatile
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var fireTvListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var airPlayListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var kodiListener: NsdManager.DiscoveryListener? = null
    @Volatile
    private var castBeamTvListener: NsdManager.DiscoveryListener? = null
    private var isActive = false
    private var isReleased = false
    private val discoveryGeneration = AtomicInteger(0)

    fun start(clearExisting: Boolean = false) {
        if (isReleased) return
        val manager = nsdManager ?: run {
            postStatus(active = false, error = "Android NSD service unavailable.")
            return
        }

        stop(clearDevices = clearExisting)

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(NSD_TAG, "NSD startDiscoveryFailed code=$errorCode")
                mainHandler.post {
                    isActive = false
                    discoveryListener = null
                    postStatus(active = false, error = nsdErrorMessage(errorCode))
                }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(NSD_TAG, "NSD stopDiscoveryFailed code=$errorCode")
            }

            override fun onDiscoveryStarted(serviceType: String?) {
                Log.d(NSD_TAG, "NSD discovery started for $serviceType")
                mainHandler.post {
                    isActive = true
                    postStatus(active = true, error = null)
                }
            }

            override fun onDiscoveryStopped(serviceType: String?) {
                Log.d(NSD_TAG, "NSD discovery stopped for $serviceType")
                mainHandler.post {
                    isActive = false
                    postStatus(active = false, error = null)
                }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_googlecast", ignoreCase = true)) return
                mainHandler.post {
                    if (isReleased) return@post
                    resolveDiscoveredService(manager, serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val name = serviceInfo.serviceName.orEmpty()
                val key = deviceKey(CastProtocol.CHROMECAST, name)
                mainHandler.post {
                    unregisterServiceInfoCallbackFor(manager, key)
                    val removed = discoveredDevices.remove(key)
                    if (removed != null) {
                        publishDevices()
                    }
                }
            }
        }

        val gen = discoveryGeneration.incrementAndGet()
        callbackExecutor.execute {
            if (isReleased || discoveryGeneration.get() != gen) return@execute
            try {
                discoveryListener = listener
                manager.discoverServices(GOOGLE_CAST_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (t: Throwable) {
                Log.w(NSD_TAG, "Unable to start NSD discovery", t)
                mainHandler.post {
                    if (discoveryListener === listener) {
                        discoveryListener = null
                        isActive = false
                        postStatus(
                            active = false,
                            error = t.localizedMessage ?: "Unable to start local network discovery."
                        )
                    }
                }
            }
        }

        // Secondary discovery for Amazon Fire TV (Whisperplay mDNS)
        val wplayListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.d(NSD_TAG, "Fire TV NSD start failed code=$errorCode")
                mainHandler.post { fireTvListener = null }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {
                Log.d(NSD_TAG, "Fire TV NSD started for $serviceType")
            }
            override fun onDiscoveryStopped(serviceType: String?) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_amzn-wplay", ignoreCase = true)) return
                mainHandler.post {
                    if (isReleased) return@post
                    resolveDiscoveredService(manager, serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val name = serviceInfo.serviceName.orEmpty()
                val key = deviceKey(CastProtocol.DIAL, name)
                mainHandler.post {
                    unregisterServiceInfoCallbackFor(manager, key)
                    if (discoveredDevices.remove(key) != null) {
                        publishDevices()
                    }
                }
            }
        }
        callbackExecutor.execute {
            if (isReleased || discoveryGeneration.get() != gen) return@execute
            try {
                fireTvListener = wplayListener
                manager.discoverServices(AMAZON_WHISPERPLAY_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, wplayListener)
            } catch (t: Throwable) {
                if (fireTvListener === wplayListener) fireTvListener = null
                Log.d(NSD_TAG, "Fire TV NSD discovery skipped", t)
            }
        }

        // Tertiary discovery for AirPlay receivers (_airplay._tcp.)
        val apListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.d(NSD_TAG, "AirPlay NSD start failed code=$errorCode")
                mainHandler.post { airPlayListener = null }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {
                Log.d(NSD_TAG, "AirPlay NSD started for $serviceType")
            }
            override fun onDiscoveryStopped(serviceType: String?) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_airplay", ignoreCase = true)) return
                mainHandler.post {
                    if (isReleased) return@post
                    resolveDiscoveredService(manager, serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val name = serviceInfo.serviceName.orEmpty()
                val key = deviceKey(CastProtocol.AIRPLAY, name)
                mainHandler.post {
                    unregisterServiceInfoCallbackFor(manager, key)
                    if (discoveredDevices.remove(key) != null) {
                        publishDevices()
                    }
                }
            }
        }
        callbackExecutor.execute {
            if (isReleased || discoveryGeneration.get() != gen) return@execute
            try {
                airPlayListener = apListener
                manager.discoverServices(AIRPLAY_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, apListener)
            } catch (t: Throwable) {
                if (airPlayListener === apListener) airPlayListener = null
                Log.d(NSD_TAG, "AirPlay NSD discovery skipped", t)
            }
        }

        // Quaternary discovery for Kodi HTTP JSON-RPC receivers (_xbmc-jsonrpc-h._tcp.)
        val kListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.d(NSD_TAG, "Kodi NSD start failed code=$errorCode")
                mainHandler.post { kodiListener = null }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {
                Log.d(NSD_TAG, "Kodi NSD started for $serviceType")
            }
            override fun onDiscoveryStopped(serviceType: String?) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_xbmc-jsonrpc-h", ignoreCase = true)) return
                mainHandler.post {
                    if (isReleased) return@post
                    resolveDiscoveredService(manager, serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val name = serviceInfo.serviceName.orEmpty()
                val key = deviceKey(CastProtocol.KODI, name)
                mainHandler.post {
                    unregisterServiceInfoCallbackFor(manager, key)
                    if (discoveredDevices.remove(key) != null) {
                        publishDevices()
                    }
                }
            }
        }
        callbackExecutor.execute {
            if (isReleased || discoveryGeneration.get() != gen) return@execute
            try {
                kodiListener = kListener
                manager.discoverServices(KODI_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, kListener)
            } catch (t: Throwable) {
                if (kodiListener === kListener) kodiListener = null
                Log.d(NSD_TAG, "Kodi NSD discovery skipped", t)
            }
        }

        // Fifth discovery for CastBeam TV Companion built-in player (_castbeam-tv._tcp.)
        val tvListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.d(NSD_TAG, "CastBeam TV NSD start failed code=$errorCode")
                mainHandler.post { castBeamTvListener = null }
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {
                Log.d(NSD_TAG, "CastBeam TV NSD started for $serviceType")
            }
            override fun onDiscoveryStopped(serviceType: String?) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val type = serviceInfo.serviceType.orEmpty()
                if (!type.contains("_castbeam-tv", ignoreCase = true)) return
                mainHandler.post {
                    if (isReleased) return@post
                    resolveDiscoveredService(manager, serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {
                if (serviceInfo == null || isReleased) return
                val name = serviceInfo.serviceName.orEmpty()
                val key = deviceKey(CastProtocol.CASTBEAM_TV, name)
                mainHandler.post {
                    unregisterServiceInfoCallbackFor(manager, key)
                    if (discoveredDevices.remove(key) != null) {
                        publishDevices()
                    }
                }
            }
        }
        callbackExecutor.execute {
            if (isReleased || discoveryGeneration.get() != gen) return@execute
            try {
                castBeamTvListener = tvListener
                manager.discoverServices(CASTBEAM_TV_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, tvListener)
            } catch (t: Throwable) {
                if (castBeamTvListener === tvListener) castBeamTvListener = null
                Log.d(NSD_TAG, "CastBeam TV NSD discovery skipped", t)
            }
        }
    }

    fun stop(clearDevices: Boolean = false) {
        discoveryGeneration.incrementAndGet()
        val manager = nsdManager
        val listener = discoveryListener
        val wplayListener = fireTvListener
        val apListener = airPlayListener
        val kListener = kodiListener
        val tvListener = castBeamTvListener
        discoveryListener = null
        fireTvListener = null
        airPlayListener = null
        kodiListener = null
        castBeamTvListener = null
        isActive = false
        pendingResolveQueue.clear()
        isResolvingLegacy = false

        val callbacks = serviceInfoCallbacks.values.toList()
        serviceInfoCallbacks.clear()

        if (manager != null && (callbacks.isNotEmpty() || listener != null || wplayListener != null || apListener != null || kListener != null || tvListener != null)) {
            runCatching {
                callbackExecutor.execute {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        for (cb in callbacks) {
                            try {
                                @Suppress("UNCHECKED_CAST")
                                manager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
                            } catch (_: Throwable) {
                            }
                        }
                    }
                    listOfNotNull(listener, wplayListener, apListener, kListener, tvListener).forEach { l ->
                        try {
                            manager.stopServiceDiscovery(l)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        }

        if (clearDevices) {
            discoveredDevices.clear()
            publishDevices()
        }
        postStatus(active = false, error = null)
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        stop(clearDevices = true)
        try {
            callbackExecutor.shutdownNow()
        } catch (_: Throwable) {
        }
    }

    private fun deviceKey(protocol: CastProtocol, serviceName: String): String =
        "${protocol.name}:$serviceName"

    private fun protocolForServiceType(serviceType: String?): CastProtocol {
        val normalized = serviceType.orEmpty().lowercase(java.util.Locale.US)
        return when {
            normalized.contains("_castbeam-tv") -> CastProtocol.CASTBEAM_TV
            normalized.contains("_xbmc-jsonrpc-h") -> CastProtocol.KODI
            normalized.contains("_airplay") -> CastProtocol.AIRPLAY
            normalized.contains("_amzn-wplay") -> CastProtocol.DIAL
            else -> CastProtocol.CHROMECAST
        }
    }

    private fun resolveDiscoveredService(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        val serviceName = serviceInfo.serviceName.orEmpty()
        if (serviceName.isBlank()) return
        val key = deviceKey(protocolForServiceType(serviceInfo.serviceType), serviceName)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerInfoCallbackApi34(manager, key, serviceName, serviceInfo)
        } else {
            // Legacy NsdManager.resolveService throws FAILURE_ALREADY_ACTIVE if called concurrently
            if (pendingResolveQueue.none { deviceKey(protocolForServiceType(it.serviceType), it.serviceName.orEmpty()) == key }) {
                pendingResolveQueue.addLast(serviceInfo)
            }
            pumpLegacyResolveQueue(manager)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerInfoCallbackApi34(
        manager: NsdManager,
        deviceKey: String,
        serviceName: String,
        serviceInfo: NsdServiceInfo
    ) {
        unregisterServiceInfoCallbackFor(manager, deviceKey)
        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                Log.w(NSD_TAG, "ServiceInfoCallback registration failed for $serviceName code=$errorCode")
            }

            override fun onServiceUpdated(info: NsdServiceInfo) {
                val device = toCastDevice(info, info.hostAddresses) ?: return
                mainHandler.post {
                    if (isReleased) return@post
                    discoveredDevices[deviceKey(device.protocol, device.serviceName)] = device
                    publishDevices()
                }
            }

            override fun onServiceLost() {
                mainHandler.post {
                    if (isReleased) return@post
                    if (discoveredDevices.remove(deviceKey) != null) {
                        publishDevices()
                    }
                }
            }

            override fun onServiceInfoCallbackUnregistered() {
                // No-op
            }
        }
        try {
            serviceInfoCallbacks[deviceKey] = callback
            manager.registerServiceInfoCallback(serviceInfo, callbackExecutor, callback)
        } catch (t: Throwable) {
            serviceInfoCallbacks.remove(deviceKey)
            Log.w(NSD_TAG, "registerServiceInfoCallback failed for $serviceName", t)
        }
    }

    private fun unregisterServiceInfoCallbackFor(manager: NsdManager, deviceKey: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val cb = serviceInfoCallbacks.remove(deviceKey) ?: return
            try {
                @Suppress("UNCHECKED_CAST")
                manager.unregisterServiceInfoCallback(cb as NsdManager.ServiceInfoCallback)
            } catch (_: Throwable) {
            }
        }
    }

    private fun pumpLegacyResolveQueue(manager: NsdManager) {
        if (isResolvingLegacy || isReleased) return
        val next = pendingResolveQueue.removeFirstOrNull() ?: return
        isResolvingLegacy = true

        @Suppress("DEPRECATION")
        try {
            manager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    Log.w(NSD_TAG, "resolveService failed for ${serviceInfo?.serviceName} code=$errorCode")
                    mainHandler.post {
                        isResolvingLegacy = false
                        pumpLegacyResolveQueue(manager)
                    }
                }

                override fun onServiceResolved(info: NsdServiceInfo?) {
                    val hosts = info?.host?.let { listOf(it) }.orEmpty()
                    val device = info?.let { toCastDevice(it, hosts) }
                    mainHandler.post {
                        isResolvingLegacy = false
                        if (device != null && !isReleased) {
                            discoveredDevices[deviceKey(device.protocol, device.serviceName)] = device
                            publishDevices()
                        }
                        pumpLegacyResolveQueue(manager)
                    }
                }
            })
        } catch (t: Throwable) {
            Log.w(NSD_TAG, "resolveService threw for ${next.serviceName}", t)
            isResolvingLegacy = false
            pumpLegacyResolveQueue(manager)
        }
    }

    private fun toCastDevice(info: NsdServiceInfo, hosts: List<InetAddress>): NsdCastDevice? {
        val preferredHost = hosts.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?: hosts.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            ?: hosts.firstOrNull()
        val ip = preferredHost?.hostAddress?.substringBefore('%') ?: return null
        val attrs = info.attributes.orEmpty()

        val protocol = protocolForServiceType(info.serviceType)
        val isFireTv = protocol == CastProtocol.DIAL
        val isAirPlay = protocol == CastProtocol.AIRPLAY
        val isKodi = protocol == CastProtocol.KODI
        val isCastBeamTv = protocol == CastProtocol.CASTBEAM_TV
        val port = info.port.takeIf { it in 1..65535 } ?: when {
            isCastBeamTv -> 8765
            isKodi -> 8080
            isAirPlay -> 7000
            else -> 8009
        }

        val friendlyName = attrs["fn"]?.toUtf8()?.takeIf { it.isNotBlank() }
            ?: attrs["n"]?.toUtf8()?.takeIf { it.isNotBlank() }
        val modelName = attrs["md"]?.toUtf8()?.takeIf { it.isNotBlank() }
            ?: attrs["model"]?.toUtf8()?.takeIf { it.isNotBlank() }
            ?: when {
                isCastBeamTv -> "CastBeam TV Player"
                isKodi -> "Kodi JSON-RPC"
                isAirPlay -> "AirPlay Receiver"
                isFireTv -> "Amazon Fire TV"
                else -> null
            }
        val deviceId = attrs["id"]?.toUtf8()?.takeIf { it.isNotBlank() }
            ?: attrs["deviceid"]?.toUtf8()?.takeIf { it.isNotBlank() }
            ?: info.serviceName.orEmpty().ifBlank { ip }
        val capabilityMask = attrs["ca"]?.toUtf8()?.toIntOrNull()

        val canVideo = if (isAirPlay || isKodi || isCastBeamTv) true else capabilityMask?.let { (it and 0x01) != 0 } ?: true
        val canAudio = if (isAirPlay || isKodi || isCastBeamTv) true else capabilityMask?.let { (it and 0x04) != 0 } ?: true

        val serviceName = info.serviceName.orEmpty()
        val strippedName = serviceName
            .substringBefore("._googlecast")
            .substringBefore("._amzn-wplay")
            .substringBefore("._airplay")
            .substringBefore("._xbmc-jsonrpc-h")
            .substringBefore("._castbeam-tv")
        val cleanFallbackName = (if (isAirPlay || isKodi || isCastBeamTv) strippedName else strippedName.replace('-', ' '))
            .replace(Regex("\\s+[a-fA-F0-9]{20,}$"), "")
            .trim()
            .ifBlank {
                modelName ?: when {
                    isCastBeamTv -> "CastBeam TV ($ip)"
                    isKodi -> "Kodi ($ip)"
                    isAirPlay -> "AirPlay Device ($ip)"
                    isFireTv -> "Fire TV ($ip)"
                    else -> "Cast Device ($ip)"
                }
            }

        val idPrefix = when {
            isCastBeamTv -> "nsd:castbeamtv:"
            isKodi -> "nsd:kodi:"
            isAirPlay -> "nsd:airplay:"
            isFireTv -> "nsd:firetv:"
            else -> "nsd:"
        }

        return NsdCastDevice(
            id = "$idPrefix$deviceId",
            serviceName = serviceName.ifBlank { deviceId },
            displayName = friendlyName ?: cleanFallbackName,
            modelName = modelName,
            ipAddress = ip,
            port = port,
            canVideo = canVideo,
            canAudio = canAudio,
            protocol = protocol
        )
    }

    private fun ByteArray.toUtf8(): String = String(this, StandardCharsets.UTF_8).trim()

    private fun publishDevices() {
        onDevicesChanged(discoveredDevices.values.toList())
    }

    private fun postStatus(active: Boolean, error: String?) {
        onStatusChanged(active, error)
    }

    private fun nsdErrorMessage(errorCode: Int): String = when (errorCode) {
        NsdManager.FAILURE_INTERNAL_ERROR -> "Local discovery error — try rescanning."
        NsdManager.FAILURE_MAX_LIMIT -> "Too many active network scans — try again."
        NsdManager.FAILURE_ALREADY_ACTIVE -> "Network scan is already running."
        else -> "NSD discovery failed (code $errorCode)."
    }
}
