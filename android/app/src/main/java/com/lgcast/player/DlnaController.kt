package com.lgcast.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread

object DidlBuilder {
    fun buildItem(
        itemId: String,
        parentId: String,
        title: String,
        uri: String,
        mimeType: String,
        size: Long? = null,
    ): String {
        val safeUri = MediaUtils.xmlEscape(uri)
        val safeTitle = MediaUtils.xmlEscape(title)
        val sizeAttr = if (size != null) """ size="$size"""" else ""
        return """<item id="${MediaUtils.xmlEscape(itemId)}" parentID="${MediaUtils.xmlEscape(parentId)}" restricted="1">""" +
            "<dc:title>$safeTitle</dc:title>" +
            "<upnp:class>object.item.videoItem</upnp:class>" +
            """<res protocolInfo="http-get:*:$mimeType:${MediaUtils.DLNA_FLAGS}"$sizeAttr>$safeUri</res>""" +
            "</item>"
    }

    fun buildContainer(containerId: String, parentId: String, title: String, childCount: Int): String =
        """<container id="${MediaUtils.xmlEscape(containerId)}" parentID="${MediaUtils.xmlEscape(parentId)}" restricted="1" searchable="0" childCount="$childCount">""" +
            "<dc:title>${MediaUtils.xmlEscape(title)}</dc:title>" +
            "<upnp:class>object.container.storageFolder</upnp:class>" +
            "</container>"

    fun wrapDidl(innerXml: String): String =
        """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">$innerXml</DIDL-Lite>"""
}

object SsdpDiscovery {
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val probeHttp = OkHttpClient.Builder()
        .connectTimeout(350, TimeUnit.MILLISECONDS)
        .readTimeout(700, TimeUnit.MILLISECONDS)
        .build()

    fun discoverRenderers(timeoutMs: Int = 3000, targetIp: String? = null): List<DlnaDevice> {
        val locations = ConcurrentHashMap<String, String>()
        val msg = (
            "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: 239.255.255.250:1900\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n"
            ).toByteArray(Charsets.US_ASCII)

        val lanIfaces = NetworkUtils.getLanInterfaces()
        val arpIps = NetworkUtils.readArpIps()
        val deadline = System.currentTimeMillis() + timeoutMs
        val group = InetAddress.getByName("239.255.255.250")
        val locRegex = Regex("(?im)^LOCATION:\\s*(.+)$")

        fun collectFromSocket(sock: DatagramSocket) {
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    sock.receive(pkt)
                    val ip = pkt.address.hostAddress ?: continue
                    if (targetIp != null && ip != targetIp) continue
                    val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val m = locRegex.find(text)
                    if (m != null) {
                        locations[m.groupValues[1].trim()] = ip
                    }
                } catch (_: Exception) {
                    if (System.currentTimeMillis() >= deadline) break
                }
            }
        }

        val workers = mutableListOf<Thread>()
        if (lanIfaces.isNotEmpty()) {
            for (li in lanIfaces) {
                // 1. Multicast M-SEARCH forced out of this specific interface (Hotspot SoftAP + Wi-Fi)
                workers += thread(isDaemon = true) {
                    var mSock: MulticastSocket? = null
                    try {
                        mSock = MulticastSocket(0).apply {
                            soTimeout = 450
                            runCatching { networkInterface = li.iface }
                        }
                        mSock.send(DatagramPacket(msg, msg.size, group, 1900))
                        mSock.send(DatagramPacket(msg, msg.size, group, 1900))
                        collectFromSocket(mSock)
                    } catch (_: Exception) {
                    } finally {
                        runCatching { mSock?.close() }
                    }
                }

                // 2. Unicast UDP M-SEARCH bound to this interface's local IP (bypasses Hotspot multicast drops)
                workers += thread(isDaemon = true) {
                    var uSock: DatagramSocket? = null
                    try {
                        uSock = DatagramSocket(InetSocketAddress(li.address, 0)).apply {
                            soTimeout = 450
                        }
                        val unicastTargets = linkedSetOf<String>()
                        if (!targetIp.isNullOrBlank()) {
                            unicastTargets.add(targetIp)
                        } else {
                            val prefix = li.ip.substringBeforeLast('.') + "."
                            for (a in arpIps) {
                                if (a.startsWith(prefix)) unicastTargets.add(a)
                            }
                            for (h in NetworkUtils.subnetHosts24(li.ip)) {
                                unicastTargets.add(h)
                            }
                        }
                        for (host in unicastTargets) {
                            runCatching {
                                val addr = InetAddress.getByName(host)
                                uSock.send(DatagramPacket(msg, msg.size, addr, 1900))
                            }
                        }
                        collectFromSocket(uSock)
                    } catch (_: Exception) {
                    } finally {
                        runCatching { uSock?.close() }
                    }
                }
            }
        } else {
            workers += thread(isDaemon = true) {
                var sock: DatagramSocket? = null
                try {
                    sock = DatagramSocket().apply { soTimeout = 500 }
                    sock.send(DatagramPacket(msg, msg.size, group, 1900))
                    collectFromSocket(sock)
                } catch (_: Exception) {
                } finally {
                    runCatching { sock?.close() }
                }
            }
        }

        for (w in workers) {
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(100L)
            runCatching { w.join(rem + 200L) }
        }

        val devices = mutableListOf<DlnaDevice>()
        for ((loc, ip) in locations) {
            fetchDeviceInfo(loc, ip)?.let { devices.add(it) }
        }
        if (devices.isEmpty() && !targetIp.isNullOrBlank()) {
            fetchDeviceInfo("http://$targetIp:1686/", targetIp)?.let { devices.add(it) }
        }

        // 3. Direct port 1686 HTTP fallback (for Hotspot devices that drop UDP 1900 completely)
        if (devices.isEmpty() && targetIp.isNullOrBlank()) {
            val arpUnique = arpIps.distinct()
            if (arpUnique.isNotEmpty()) {
                devices += probeLgPort1686(arpUnique)
            }
            if (devices.isEmpty()) {
                val subnetAll = linkedSetOf<String>()
                for (li in lanIfaces) {
                    for (h in NetworkUtils.subnetHosts24(li.ip)) {
                        if (h !in arpUnique) subnetAll.add(h)
                    }
                }
                if (subnetAll.isNotEmpty()) {
                    devices += probeLgPort1686(subnetAll.toList())
                }
            }
        }
        return devices.distinctBy { it.avTransportUrl }
    }

    private fun probeLgPort1686(hosts: List<String>): List<DlnaDevice> = runBlocking(Dispatchers.IO) {
        val sem = Semaphore(48)
        hosts.map { ip ->
            async {
                sem.withPermit {
                    fetchDeviceInfo("http://$ip:1686/", ip, probeHttp)
                }
            }
        }.awaitAll().filterNotNull()
    }

    fun fetchDeviceInfo(location: String, ip: String, client: OkHttpClient = http): DlnaDevice? {
        return try {
            val req = Request.Builder().url(location).get().build()
            val xmlBytes = client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.bytes() ?: return null
            }
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
            val devList = doc.getElementsByTagNameNS("urn:schemas-upnp-org:device-1-0", "device")
            if (devList.length == 0) return null
            val devEl = devList.item(0) as Element

            val friendly = firstText(devEl, "friendlyName") ?: "Unknown TV"
            val manufacturer = firstText(devEl, "manufacturer") ?: ""

            var avUrl: String? = null
            var rcUrl: String? = null
            val base = URL(location)
            val svcs = devEl.getElementsByTagNameNS("urn:schemas-upnp-org:device-1-0", "service")
            for (i in 0 until svcs.length) {
                val svc = svcs.item(i) as Element
                val svcType = firstText(svc, "serviceType") ?: ""
                val ctrl = firstText(svc, "controlURL")?.trim() ?: continue
                val full = URL(base, ctrl).toString()
                if (svcType.contains("AVTransport")) avUrl = full
                if (svcType.contains("RenderingControl")) rcUrl = full
            }
            if (avUrl == null) return null
            DlnaDevice(ip, friendly, manufacturer, location, avUrl, rcUrl)
        } catch (_: Exception) {
            null
        }
    }

    private fun firstText(parent: Element, localName: String): String? {
        val nodes = parent.getElementsByTagNameNS("*", localName)
        if (nodes.length == 0) return null
        return nodes.item(0).textContent?.trim()
    }
}

interface TvPlayerTransport {
    fun setAvTransportUri(uri: String, title: String, mimeType: String, size: Long? = null)
    fun setNextAvTransportUri(uri: String, title: String, mimeType: String, size: Long? = null)
    fun setPlaylistQueue(uris: List<String>, startZeroIdx: Int) {}
    fun syncPlaylistQueue(uris: List<String>) {}
    fun shouldStopBeforePlay(): Boolean = true
    fun play()
    fun pause()
    fun stop()
    fun seek(targetHms: String)
    fun setSubtitle(enabled: Boolean)
    fun getSubtitle(): Boolean?
    fun getTransportInfo(): Pair<String, String>
    fun getPositionInfo(): Triple<String, String, String>
}

class DlnaClient(val device: DlnaDevice) : TvPlayerTransport {
    companion object {
        const val AV_SERVICE = "urn:schemas-upnp-org:service:AVTransport:1"
        const val RC_SERVICE = "urn:schemas-upnp-org:service:RenderingControl:1"
    }

    private val shortClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    private val longClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun soap(
        controlUrl: String,
        service: String,
        action: String,
        innerXml: String,
        longTimeout: Boolean = false,
    ): Element {
        val envelope = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">""" +
            "<s:Body>" +
            """<u:$action xmlns:u="$service">$innerXml</u:$action>""" +
            "</s:Body></s:Envelope>"

        val req = Request.Builder()
            .url(controlUrl)
            .header("SOAPACTION", "\"$service#$action\"")
            .post(envelope.toRequestBody("text/xml; charset=utf-8".toMediaType()))
            .build()

        val client = if (longTimeout) longClient else shortClient
        client.newCall(req).execute().use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) {
                val errText = String(bytes, Charsets.UTF_8)
                val code = Regex("<errorCode>(\\d+)</errorCode>").find(errText)?.groupValues?.get(1)
                val desc = Regex("<errorDescription>([^<]+)</errorDescription>").find(errText)?.groupValues?.get(1)
                val detail = if (code != null && desc != null) "UPnP $code: $desc" else "HTTP ${resp.code}"
                throw RuntimeException("$action failed ($detail)")
            }
            val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            return factory.newDocumentBuilder().parse(ByteArrayInputStream(bytes)).documentElement
        }
    }

    private fun av(action: String, innerXml: String, longTimeout: Boolean = false): Element =
        soap(device.avTransportUrl, AV_SERVICE, action, innerXml, longTimeout)

    override fun setAvTransportUri(uri: String, title: String, mimeType: String, size: Long?) {
        val didl = DidlBuilder.wrapDidl(DidlBuilder.buildItem("0", "-1", title, uri, mimeType, size))
        av(
            "SetAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<CurrentURI>${MediaUtils.xmlEscape(uri)}</CurrentURI>" +
                "<CurrentURIMetaData>${MediaUtils.xmlEscape(didl)}</CurrentURIMetaData>",
            longTimeout = true,
        )
    }

    override fun setNextAvTransportUri(uri: String, title: String, mimeType: String, size: Long?) {
        val didl = DidlBuilder.wrapDidl(DidlBuilder.buildItem("0", "-1", title, uri, mimeType, size))
        av(
            "SetNextAVTransportURI",
            "<InstanceID>0</InstanceID>" +
                "<NextURI>${MediaUtils.xmlEscape(uri)}</NextURI>" +
                "<NextURIMetaData>${MediaUtils.xmlEscape(didl)}</NextURIMetaData>",
        )
    }

    override fun play() {
        av("Play", "<InstanceID>0</InstanceID><Speed>1</Speed>", longTimeout = true)
    }

    override fun pause() {
        av("Pause", "<InstanceID>0</InstanceID>")
    }

    override fun stop() {
        av("Stop", "<InstanceID>0</InstanceID>")
    }

    override fun seek(targetHms: String) {
        av("Seek", "<InstanceID>0</InstanceID><Unit>REL_TIME</Unit><Target>${MediaUtils.xmlEscape(targetHms)}</Target>")
    }

    override fun getSubtitle(): Boolean? {
        val rc = device.renderingControlUrl ?: return null
        val root = soap(rc, RC_SERVICE, "X_GetSubtitle", "<InstanceID>0</InstanceID>")
        return when (tagText(root, "CurrentSubtitle")?.uppercase()) {
            "ON" -> true
            "OFF" -> false
            else -> null
        }
    }

    override fun setSubtitle(enabled: Boolean) {
        val rc = device.renderingControlUrl ?: throw RuntimeException("RenderingControl unavailable on TV")
        val desired = if (enabled) "ON" else "OFF"
        soap(rc, RC_SERVICE, "X_SetSubtitle", "<InstanceID>0</InstanceID><DesiredSubtitle>$desired</DesiredSubtitle>")
    }

    fun getVolume(): Int {
        val rc = device.renderingControlUrl ?: return 0
        val root = soap(rc, RC_SERVICE, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
        return tagText(root, "CurrentVolume")?.toIntOrNull() ?: 0
    }

    fun setVolume(volume: Int) {
        val rc = device.renderingControlUrl ?: throw RuntimeException("RenderingControl unavailable on TV")
        val v = volume.coerceIn(0, 100)
        soap(rc, RC_SERVICE, "SetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>$v</DesiredVolume>")
    }

    fun getMute(): Boolean {
        val rc = device.renderingControlUrl ?: return false
        val root = soap(rc, RC_SERVICE, "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>")
        val v = tagText(root, "CurrentMute") ?: "0"
        return v == "1" || v.equals("true", ignoreCase = true)
    }

    fun setMute(muted: Boolean) {
        val rc = device.renderingControlUrl ?: throw RuntimeException("RenderingControl unavailable on TV")
        val v = if (muted) "1" else "0"
        soap(rc, RC_SERVICE, "SetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>$v</DesiredMute>")
    }

    override fun getTransportInfo(): Pair<String, String> {
        val root = av("GetTransportInfo", "<InstanceID>0</InstanceID>")
        return (tagText(root, "CurrentTransportState") ?: "UNKNOWN") to (tagText(root, "CurrentTransportStatus") ?: "UNKNOWN")
    }

    override fun getPositionInfo(): Triple<String, String, String> {
        val root = av("GetPositionInfo", "<InstanceID>0</InstanceID>")
        val rel = tagText(root, "RelTime") ?: "00:00:00"
        val dur = tagText(root, "TrackDuration") ?: "00:00:00"
        val uri = tagText(root, "TrackURI") ?: ""
        return Triple(rel, dur, uri)
    }

    private fun tagText(root: Element, name: String): String? {
        val nodes = root.getElementsByTagNameNS("*", name)
        if (nodes.length == 0) return null
        return nodes.item(0).textContent?.trim()
    }
}

class PlaylistPlaybackController(
    private val dlna: TvPlayerTransport,
    @Volatile var baseUrl: String,
    private val metaCache: UpstreamMetaCache,
    private val onState: (PlaybackSnapshot) -> Unit,
    private val onLog: (String) -> Unit,
    private val onProgress: ((Episode, Int, Int, Boolean) -> Unit)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private val lock = Any()

    @Volatile
    var autoplay: Boolean = true

    @Volatile
    var episodes: List<Episode> = emptyList()
        private set

    @Volatile
    var plId: Int = 1
        private set

    @Volatile
    var currentIdx: Int = 0
        private set

    private var manualStop = false
    private var hasPlayed = false
    private var lastRelSec = 0
    private var lastDurSec = 0

    @Volatile
    private var pendingResumeSec = 0

    @Volatile
    private var seekHoldTarget: Int? = null

    @Volatile
    private var seekHoldDispatched: Boolean = false

    @Volatile
    private var seekHoldDispatchedAtMs: Long = 0L

    @Volatile
    private var seekHoldDeadlineMs: Long = 0L

    private var seekLastTvRel: Int = -1
    private var seekSawTransitionOrJump: Boolean = false
    private var lastStateName: String = "PLAYING"
    @Volatile
    private var seekJob: Job? = null
    private val seekSoapMutex = Mutex()
    private var loadingEpisode: Boolean = false
    private var playGeneration: Long = 0L

    private fun ensureMonitorRunning() {
        if (monitorJob?.isActive != true) {
            startMonitor()
        }
    }

    fun setInitialIndex(idx: Int) {
        synchronized(lock) {
            if (episodes.isNotEmpty()) {
                currentIdx = idx.coerceIn(0, episodes.lastIndex)
            } else {
                currentIdx = maxOf(0, idx)
            }
        }
    }

    fun updatePlaylist(newEpisodes: List<Episode>, newPlId: Int) {
        val uris: List<String>
        synchronized(lock) {
            episodes = newEpisodes.toList()
            plId = newPlId
            if (currentIdx >= episodes.size) {
                currentIdx = maxOf(0, episodes.size - 1)
            }
            uris = episodes.map { namedProxyUrl(it, plId) }
        }
        scope.launch {
            runCatching { dlna.syncPlaylistQueue(uris) }
        }
    }

    fun proxyUrl(ep: Episode, pid: Int = plId): String = "$baseUrl/pl/$pid/ep/${ep.index}${ep.ext}"

    fun namedProxyUrl(ep: Episode, pid: Int = plId): String = MediaUtils.namedProxyUrl(baseUrl, ep, pid)

    fun startMonitor() {
        if (monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            while (isActive) {
                delay(1500)
                try {
                    val isLoadingNow = synchronized(lock) { loadingEpisode }
                    if (isLoadingNow) continue

                    val (state, status) = dlna.getTransportInfo()
                    val (relTime, duration, trackUri) = dlna.getPositionInfo()
                    val relSec = MediaUtils.parseHms(relTime)
                    val durSec = MediaUtils.parseHms(duration)
                    val uriM = Regex("(?:/pl/(\\d+))?/ep/(\\d+)(?=[/.]|$)").find(trackUri)

                    var shouldAdvance = false
                    var syncedIdx: Int? = null
                    var skipPoll = false
                    var snapIdx = 0
                    var snapPl = 1
                    var snapHold: Int? = null
                    var snapPending = 0
                    var snapLastRel = 0
                    var snapLastDur = 0
                    var prevFinishedEp: Episode? = null
                    var prevFinishedDur = 0
                    var activeEp: Episode? = null
                    var progressRel = 0
                    var progressDur = 0

                    synchronized(lock) {
                        if (loadingEpisode) {
                            skipPoll = true
                            return@synchronized
                        }
                        lastStateName = state
                        val activePl = plId
                        val uriPl = uriM?.groupValues?.get(1)?.toIntOrNull() ?: activePl
                        if (uriM != null && uriPl == activePl && state in listOf("PLAYING", "LG_TRANSITIONING", "TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED")) {
                            val tvOneBased = uriM.groupValues[2].toIntOrNull() ?: 0
                            if (tvOneBased in 1..episodes.size && tvOneBased - 1 != currentIdx) {
                                if (lastDurSec > 0 && lastRelSec >= maxOf(0, lastDurSec - 35)) {
                                    prevFinishedEp = episodes.getOrNull(currentIdx)
                                    prevFinishedDur = lastDurSec
                                }
                                currentIdx = tvOneBased - 1
                                hasPlayed = true
                                pendingResumeSec = 0
                                seekHoldTarget = null
                                lastRelSec = if (relSec > 0) relSec else 0
                                lastDurSec = if (durSec > 0) durSec else 0
                                syncedIdx = tvOneBased
                            }
                        }

                        // Manage optimistic seek-hold until TV finishes buffering and lands at the seek target
                        val holdT = seekHoldTarget
                        if (holdT != null) {
                            val now = System.currentTimeMillis()
                            val timedOut = now > seekHoldDeadlineMs
                            val stopped = seekHoldDispatched && state in listOf("STOPPED", "NO_MEDIA_PRESENT")
                            if (state in listOf("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING") || relSec == 0) {
                                seekSawTransitionOrJump = true
                            } else if (seekLastTvRel > 0 && kotlin.math.abs(relSec - seekLastTvRel) >= 8) {
                                seekSawTransitionOrJump = true
                            }
                            val pastMinSettle = seekHoldDispatched && (now - seekHoldDispatchedAtMs >= 1200L)
                            val landedExact = pastMinSettle && state == "PLAYING" && relSec > 0 && kotlin.math.abs(relSec - holdT) <= 8
                            val landedAfterJump = pastMinSettle && state == "PLAYING" && seekSawTransitionOrJump && relSec > 0
                            if (timedOut || stopped || landedExact || landedAfterJump) {
                                seekHoldTarget = null
                                seekLastTvRel = -1
                                seekSawTransitionOrJump = false
                            } else {
                                seekLastTvRel = relSec
                            }
                        }

                        if (state in listOf("PLAYING", "LG_TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED") || (state == "TRANSITIONING" && relSec > 0)) {
                            if (state == "PLAYING" || state == "LG_TRANSITIONING") hasPlayed = true
                            if (durSec > 0) lastDurSec = durSec
                            if (seekHoldTarget == null) {
                                if (pendingResumeSec <= 0 && relSec > 0) lastRelSec = relSec
                                if (pendingResumeSec <= 0 && lastRelSec > 0) {
                                    activeEp = episodes.getOrNull(currentIdx)
                                    progressRel = lastRelSec
                                    progressDur = lastDurSec
                                }
                            }
                        } else if (state in listOf("STOPPED", "NO_MEDIA_PRESENT") && hasPlayed && seekHoldTarget == null) {
                            val nearEnd = lastDurSec > 0 && lastRelSec >= maxOf(0, lastDurSec - 25)
                            if (nearEnd) {
                                prevFinishedEp = episodes.getOrNull(currentIdx)
                                prevFinishedDur = lastDurSec
                                hasPlayed = false
                                if (autoplay && !manualStop) shouldAdvance = true
                            }
                        }
                        snapIdx = currentIdx
                        snapPl = plId
                        snapHold = seekHoldTarget
                        snapPending = pendingResumeSec
                        snapLastRel = lastRelSec
                        snapLastDur = lastDurSec
                    }

                    if (skipPoll) continue

                    val isTransientZero = (state in listOf("TRANSITIONING", "LG_TRANSITIONING", "PAUSED_PLAYBACK", "PAUSED") && relSec == 0 && snapLastRel > 0) ||
                        (snapPending > 0 && snapLastRel > 0)
                    val effRelSec = snapHold ?: if (isTransientZero) snapLastRel else relSec
                    val effDurSec = if (durSec == 0 && snapLastDur > 0 && state !in listOf("STOPPED", "NO_MEDIA_PRESENT")) snapLastDur else durSec
                    val effRelStr = if (snapHold != null || isTransientZero) MediaUtils.formatHms(effRelSec) else relTime
                    val effDurStr = if (effDurSec != durSec) MediaUtils.formatHms(effDurSec) else duration
                    val effBuffering = snapHold != null || snapPending > 0 || state in listOf("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING")
                    onState(PlaybackSnapshot(state, status, effRelSec, effDurSec, effRelStr, effDurStr, snapIdx, snapPl, effBuffering))

                    prevFinishedEp?.let { onProgress?.invoke(it, 0, prevFinishedDur, true) }
                    if (activeEp != null && progressRel > 5) {
                        val finished = progressDur > 0 && progressRel >= maxOf(0, progressDur - 25)
                        onProgress?.invoke(activeEp!!, if (finished) 0 else progressRel, progressDur, finished)
                    }

                    if (syncedIdx != null) {
                        val ep = episodes.getOrNull(syncedIdx!! - 1)
                        if (ep != null) onLog("TV switched to ${ep.index}/${episodes.size}: ${ep.title}")
                        queueNextAsync(syncedIdx!! + 1)
                    } else if (shouldAdvance) {
                        nextEpisode()
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    suspend fun playEpisode(oneBased: Int, resumeSec: Int = 0) = withContext(Dispatchers.IO) {
        val list = episodes
        if (oneBased < 1 || oneBased > list.size) return@withContext
        ensureMonitorRunning()
        val ep = list[oneBased - 1]
        val pid = plId
        val targetResume = maxOf(0, resumeSec)

        val gen: Long
        val initSnap: PlaybackSnapshot
        synchronized(lock) {
            playGeneration += 1L
            gen = playGeneration
            loadingEpisode = true
            currentIdx = oneBased - 1
            manualStop = true
            hasPlayed = false
            pendingResumeSec = targetResume
            seekHoldTarget = null
            seekHoldDispatched = false
            seekLastTvRel = -1
            seekSawTransitionOrJump = false
            seekJob?.cancel()
            seekJob = null
            lastRelSec = targetResume
            lastDurSec = 0
            lastStateName = "TRANSITIONING"
            initSnap = PlaybackSnapshot(
                state = "TRANSITIONING",
                status = "OK",
                relSec = targetResume,
                durSec = 0,
                relTime = MediaUtils.formatHms(targetResume),
                duration = "00:00:00",
                currentIdx = oneBased - 1,
                plId = pid,
                isBuffering = true,
            )
        }
        onState(initSnap)

        val uri = namedProxyUrl(ep, pid)
        val queueUris = list.map { it -> namedProxyUrl(it, pid) }
        val size = metaCache.resolveSync(ep).size

        try {
            dlna.setPlaylistQueue(queueUris, oneBased - 1)
            if (dlna.shouldStopBeforePlay()) {
                try {
                    dlna.stop()
                } catch (_: Exception) {
                }
                delay(250)
            }
            if (synchronized(lock) { playGeneration != gen }) return@withContext
            dlna.setAvTransportUri(uri, ep.title, ep.mimeType, size)
            if (synchronized(lock) { playGeneration != gen }) return@withContext
            dlna.play()
        } finally {
            synchronized(lock) {
                if (playGeneration == gen) {
                    loadingEpisode = false
                    manualStop = false
                }
            }
        }
        if (synchronized(lock) { playGeneration != gen }) return@withContext

        queueNextAsync(oneBased + 1)
        val sizeTxt = if (size != null) String.format(" (%.1f MB)", size / (1024.0 * 1024.0)) else ""
        onLog("Playing ${ep.index}/${list.size}: ${ep.title}$sizeTxt")

        if (targetResume >= 10) {
            scope.launch {
                applyPendingResumeSeek(oneBased - 1, targetResume, gen)
            }
        }
    }

    private suspend fun applyPendingResumeSeek(expectedIdx: Int, targetSec: Int, expectedGen: Long) {
        val hms = MediaUtils.formatHms(targetSec)
        var nonLoadingAttempts = 0
        for (attempt in 0 until 40) {
            delay(500)
            val valid = synchronized(lock) {
                currentIdx == expectedIdx && pendingResumeSec == targetSec && playGeneration == expectedGen
            }
            if (!valid) return
            if (synchronized(lock) { loadingEpisode }) continue
            val st = runCatching { dlna.getTransportInfo().first }.getOrNull() ?: continue
            if (st == "PLAYING") {
                for (seekTry in 0..2) {
                    val stillValid = synchronized(lock) {
                        currentIdx == expectedIdx && pendingResumeSec == targetSec && playGeneration == expectedGen
                    }
                    if (!stillValid) return
                    val ok = runCatching { dlna.seek(hms) }.isSuccess
                    if (ok) {
                        synchronized(lock) {
                            if (pendingResumeSec == targetSec && playGeneration == expectedGen) {
                                val now = System.currentTimeMillis()
                                pendingResumeSec = 0
                                seekHoldTarget = targetSec
                                seekHoldDispatched = true
                                seekHoldDispatchedAtMs = now
                                seekHoldDeadlineMs = now + 15_000L
                                seekLastTvRel = -1
                                seekSawTransitionOrJump = false
                                lastRelSec = targetSec
                            }
                        }
                        onLog("Resumed at $hms")
                        return
                    }
                    delay(1000)
                }
                synchronized(lock) {
                    if (playGeneration == expectedGen) pendingResumeSec = 0
                }
                return
            } else if (st in listOf("STOPPED", "NO_MEDIA_PRESENT")) {
                nonLoadingAttempts += 1
                if (nonLoadingAttempts > 16) {
                    synchronized(lock) {
                        if (playGeneration == expectedGen) pendingResumeSec = 0
                    }
                    return
                }
            }
        }
        synchronized(lock) {
            if (playGeneration == expectedGen) pendingResumeSec = 0
        }
    }

    private fun queueNextAsync(nextOneBased: Int) {
        if (!autoplay) return
        val list = episodes
        if (nextOneBased > list.size) return
        val ep = list[nextOneBased - 1]
        val uri = namedProxyUrl(ep, plId)
        scope.launch {
            try {
                val size = metaCache.resolveSync(ep).size
                dlna.setNextAvTransportUri(uri, ep.title, ep.mimeType, size)
            } catch (_: Exception) {
            }
        }
    }

    suspend fun nextEpisode(): Boolean {
        val nxt = currentIdx + 2
        if (nxt > episodes.size) {
            onLog("Reached end of playlist.")
            return false
        }
        playEpisode(nxt)
        return true
    }

    suspend fun prevEpisode() {
        val prv = currentIdx
        if (prv < 1) {
            onLog("Already at the first episode.")
            return
        }
        playEpisode(prv)
    }

    fun getLiveTransportState(): Pair<String, String> = dlna.getTransportInfo()
    fun getLiveTrackUri(): String = dlna.getPositionInfo().third
    fun pause() = dlna.pause()
    fun resume() = dlna.play()
    fun stop() {
        val stopSnap: PlaybackSnapshot
        synchronized(lock) {
            playGeneration += 1L
            loadingEpisode = false
            manualStop = true
            hasPlayed = false
            pendingResumeSec = 0
            seekHoldTarget = null
            seekHoldDispatched = false
            seekLastTvRel = -1
            seekSawTransitionOrJump = false
            seekJob?.cancel()
            seekJob = null
            lastStateName = "STOPPED"
            stopSnap = PlaybackSnapshot(
                state = "STOPPED",
                status = "OK",
                relSec = lastRelSec,
                durSec = lastDurSec,
                relTime = MediaUtils.formatHms(lastRelSec),
                duration = MediaUtils.formatHms(lastDurSec),
                currentIdx = currentIdx,
                plId = plId,
                isBuffering = false,
            )
        }
        onState(stopSnap)
        dlna.stop()
    }
    fun skipByDelta(deltaSec: Int, fallbackRel: Int, fallbackDur: Int) {
        ensureMonitorRunning()
        val target: Int
        synchronized(lock) {
            val dur = if (lastDurSec > 0) lastDurSec else fallbackDur
            if (dur > 0 && lastDurSec == 0) lastDurSec = dur
            val base = seekHoldTarget ?: (if (lastRelSec > 0) lastRelSec else fallbackRel)
            val maxSec = if (dur > 0) maxOf(0, dur - 2) else Int.MAX_VALUE
            target = (base + deltaSec).coerceIn(0, maxSec)
        }
        requestSeek(target, debounceMs = 450L)
    }

    fun requestSeek(targetSec: Int, debounceMs: Long = 450L) {
        ensureMonitorRunning()
        val snap: PlaybackSnapshot
        val clamped: Int
        synchronized(lock) {
            val maxSec = if (lastDurSec > 0) maxOf(0, lastDurSec - 2) else Int.MAX_VALUE
            clamped = targetSec.coerceIn(0, maxSec)
            seekHoldTarget = clamped
            seekHoldDispatched = false
            seekHoldDispatchedAtMs = 0L
            seekHoldDeadlineMs = System.currentTimeMillis() + 18_000L
            seekLastTvRel = -1
            seekSawTransitionOrJump = false
            lastRelSec = clamped
            seekJob?.cancel()
            val dur = lastDurSec
            snap = PlaybackSnapshot(
                state = lastStateName,
                status = "OK",
                relSec = clamped,
                durSec = dur,
                relTime = MediaUtils.formatHms(clamped),
                duration = MediaUtils.formatHms(dur),
                currentIdx = currentIdx,
                plId = plId,
                isBuffering = true,
            )
        }
        onState(snap)

        seekJob = scope.launch {
            if (debounceMs > 0) delay(debounceMs)
            seekSoapMutex.withLock {
                val activeTarget = synchronized(lock) { seekHoldTarget }
                if (activeTarget != clamped) return@withLock
                val hms = MediaUtils.formatHms(clamped)
                synchronized(lock) {
                    seekHoldDispatched = true
                    seekHoldDispatchedAtMs = System.currentTimeMillis()
                    seekHoldDeadlineMs = seekHoldDispatchedAtMs + 15_000L
                }
                runCatching {
                    dlna.seek(hms)
                    onLog("Seeked to $hms")
                }.onFailure { err ->
                    synchronized(lock) {
                        if (seekHoldTarget == clamped) seekHoldTarget = null
                    }
                    onLog("Seek error: ${err.message}")
                }
            }
        }
    }

    fun seek(targetHms: String) = dlna.seek(targetHms)
    fun setSubtitle(enabled: Boolean) = dlna.setSubtitle(enabled)
    fun getSubtitle(): Boolean? = dlna.getSubtitle()

    fun shutdown() {
        synchronized(lock) {
            playGeneration += 1L
            loadingEpisode = false
            pendingResumeSec = 0
            seekHoldTarget = null
            seekHoldDispatched = false
            seekJob?.cancel()
            seekJob = null
        }
        monitorJob?.cancel()
        monitorJob = null
    }
}
