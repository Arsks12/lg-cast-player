package com.lgcast.player

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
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

        fun <T : DatagramSocket> spawnUdpWorker(create: () -> T, send: (T) -> Unit): Thread = thread(isDaemon = true) {
            var sock: T? = null
            try {
                sock = create()
                send(sock)
                collectFromSocket(sock)
            } catch (_: Exception) {
            } finally {
                runCatching { sock?.close() }
            }
        }

        val workers = mutableListOf<Thread>()
        if (lanIfaces.isNotEmpty()) {
            for (li in lanIfaces) {
                // 1. Multicast M-SEARCH forced out of this specific interface (Hotspot SoftAP + Wi-Fi)
                workers += spawnUdpWorker({
                    MulticastSocket(0).apply { soTimeout = 450; runCatching { networkInterface = li.iface } }
                }) { mSock ->
                    mSock.send(DatagramPacket(msg, msg.size, group, 1900))
                    mSock.send(DatagramPacket(msg, msg.size, group, 1900))
                }

                // 2. Unicast UDP M-SEARCH bound to this interface's local IP (bypasses Hotspot multicast drops)
                workers += spawnUdpWorker({
                    DatagramSocket(InetSocketAddress(li.address, 0)).apply { soTimeout = 450 }
                }) { uSock ->
                    val prefix = li.ip.substringBeforeLast('.') + "."
                    val targets = if (!targetIp.isNullOrBlank()) listOf(targetIp)
                    else (arpIps.filter { it.startsWith(prefix) } + NetworkUtils.subnetHosts24(li.ip)).distinct()
                    targets.forEach { host ->
                        runCatching { uSock.send(DatagramPacket(msg, msg.size, InetAddress.getByName(host), 1900)) }
                    }
                }
            }
        } else {
            workers += spawnUdpWorker({ DatagramSocket().apply { soTimeout = 500 } }) { sock ->
                sock.send(DatagramPacket(msg, msg.size, group, 1900))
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

    private fun rcUrl(): String =
        device.renderingControlUrl ?: throw RuntimeException("RenderingControl unavailable on TV")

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
        val desired = if (enabled) "ON" else "OFF"
        soap(rcUrl(), RC_SERVICE, "X_SetSubtitle", "<InstanceID>0</InstanceID><DesiredSubtitle>$desired</DesiredSubtitle>")
    }

    fun getVolume(): Int {
        val rc = device.renderingControlUrl ?: return 0
        return tagText(soap(rc, RC_SERVICE, "GetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel>"), "CurrentVolume")?.toIntOrNull() ?: 0
    }

    fun setVolume(volume: Int) {
        soap(rcUrl(), RC_SERVICE, "SetVolume", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredVolume>${volume.coerceIn(0, 100)}</DesiredVolume>")
    }

    fun getMute(): Boolean {
        val rc = device.renderingControlUrl ?: return false
        val v = tagText(soap(rc, RC_SERVICE, "GetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel>"), "CurrentMute") ?: "0"
        return v == "1" || v.equals("true", ignoreCase = true)
    }

    fun setMute(muted: Boolean) {
        val v = if (muted) "1" else "0"
        soap(rcUrl(), RC_SERVICE, "SetMute", "<InstanceID>0</InstanceID><Channel>Master</Channel><DesiredMute>$v</DesiredMute>")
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
    private val onPlayFallback: (suspend () -> Boolean)? = null,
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
    private var manualStopAtMs: Long = 0L
    private var lastStateName: String = "STOPPED"
    private var lastMonitorEmittedIdle: Boolean = false
    @Volatile
    private var seekJob: Job? = null
    private val seekSoapMutex = Mutex()
    private var loadingEpisode: Boolean = false
    private var playGeneration: Long = 0L

    @Volatile
    private var disposed: Boolean = false

    @Volatile
    private var expectedUriConfirmIdx: Int = -1

    @Volatile
    private var expectedUriConfirmUntilMs: Long = 0L

    @Volatile
    private var launchAutoPlayUntilMs: Long = 0L

    private var launchAutoPlayAttempts: Int = 0
    private var lastLaunchAutoPlayAtMs: Long = 0L

    private var lastObservedTrackIdx: Int = -1
    private var consecutiveTrackIdxHits: Int = 0

    fun bumpGenerationForPreempt(): Long = synchronized(lock) {
        playGeneration += 1L
        playGeneration
    }

    private fun isBufferingState(s: String): Boolean = s == "TRANSITIONING" || s == "LG_TRANSITIONING" || s == "BUFFERING"
    private fun isPausedState(s: String): Boolean = s == "PAUSED_PLAYBACK" || s == "PAUSED"
    private fun isStoppedState(s: String): Boolean = s == "STOPPED" || s == "NO_MEDIA_PRESENT"

    private fun clearSeekHoldLocked() {
        seekHoldTarget = null
        seekLastTvRel = -1
        seekSawTransitionOrJump = false
    }

    private fun clearSeekAndResumeLocked(resetResume: Boolean = true) {
        if (resetResume) pendingResumeSec = 0
        seekHoldDispatched = false
        clearSeekHoldLocked()
        seekJob?.cancel()
        seekJob = null
    }

    private fun buildStoppedSnap(
        pl: Int = plId,
        idx: Int = currentIdx,
        rel: Int = lastRelSec,
        dur: Int = lastDurSec,
    ) = PlaybackSnapshot(
        state = "STOPPED",
        status = "OK",
        relSec = rel,
        durSec = dur,
        relTime = MediaUtils.formatHms(rel),
        duration = MediaUtils.formatHms(dur),
        currentIdx = idx,
        plId = pl,
        isBuffering = false,
    )

    private fun updateSeekHoldLocked(state: String, relSec: Int) {
        val holdT = seekHoldTarget ?: return
        val now = System.currentTimeMillis()
        val pastMinSettle = seekHoldDispatched && (now - seekHoldDispatchedAtMs >= 1200L)
        if (isBufferingState(state) || relSec == 0 || (seekLastTvRel > 0 && kotlin.math.abs(relSec - seekLastTvRel) >= 8)) {
            seekSawTransitionOrJump = true
        }
        val landed = pastMinSettle && state == "PLAYING" && relSec > 0 &&
            (kotlin.math.abs(relSec - holdT) <= 8 || seekSawTransitionOrJump)
        if (now > seekHoldDeadlineMs || (seekHoldDispatched && isStoppedState(state)) || landed) {
            clearSeekHoldLocked()
        } else {
            seekLastTvRel = relSec
        }
    }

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
        if (disposed || monitorJob?.isActive == true) return
        monitorJob = scope.launch {
            while (isActive && !disposed) {
                delay(1500)
                if (disposed) break
                try {
                    val emptyCheck = synchronized(lock) {
                        if (disposed || loadingEpisode) null else episodes.isEmpty() to plId
                    }
                    if (emptyCheck == null) continue
                    if (emptyCheck.first) {
                        val emitIdle = synchronized(lock) {
                            hasPlayed = false
                            manualStop = false
                            launchAutoPlayUntilMs = 0L
                            expectedUriConfirmUntilMs = 0L
                            clearSeekAndResumeLocked(resetResume = true)
                            lastRelSec = 0
                            lastDurSec = 0
                            lastStateName = "STOPPED"
                            (!lastMonitorEmittedIdle).also { if (it) lastMonitorEmittedIdle = true }
                        }
                        if (emitIdle) onState(buildStoppedSnap(pl = emptyCheck.second, idx = 0, rel = 0, dur = 0))
                        continue
                    }

                    val (state, status) = dlna.getTransportInfo()
                    val (relTime, duration, trackUri) = dlna.getPositionInfo()
                    if (disposed) break
                    val relSec = MediaUtils.parseHms(relTime)
                    val durSec = MediaUtils.parseHms(duration)
                    val uriM = Regex("(?:/pl/(\\d+))?/ep/(\\d+)(?=[/.]|$)").find(trackUri)

                    var shouldAdvance = false
                    var shouldKickPausedLaunch = false
                    var launchKickGen = 0L
                    var syncedIdx: Int? = null
                    var syncedGen = 0L
                    var skipPoll = false
                    var forceIdleStopped = false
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
                        if (disposed || loadingEpisode || episodes.isEmpty()) {
                            skipPoll = true
                            return@synchronized
                        }
                        val activePl = plId
                        val uriPl = uriM?.groupValues?.get(1)?.toIntOrNull() ?: activePl
                        val uriEpNum = uriM?.groupValues?.get(2)?.toIntOrNull() ?: 0
                        val trackIsOurs = uriM != null && uriPl == activePl && uriEpNum in 1..episodes.size
                        val nowMs = System.currentTimeMillis()

                        // Guard against stale stop teardown, ambient TV transitions (HDMI/menus/other apps), or pre-play idle
                        if (manualStop) {
                            if (isStoppedState(state) || (nowMs - manualStopAtMs) < 6_000L || state != "PLAYING" || !trackIsOurs) {
                                forceIdleStopped = true
                            } else {
                                manualStop = false
                                manualStopAtMs = 0L
                            }
                        } else if (!hasPlayed && pendingResumeSec <= 0 && seekHoldTarget == null && nowMs >= launchAutoPlayUntilMs) {
                            val canAttachPlaying = state == "PLAYING" && trackIsOurs
                            val canAttachPaused = isPausedState(state) && trackIsOurs && durSec > 0
                            if (!canAttachPlaying && !canAttachPaused) {
                                forceIdleStopped = true
                            }
                        }

                        if (forceIdleStopped) {
                            lastStateName = "STOPPED"
                            snapIdx = currentIdx
                            snapPl = activePl
                            snapLastRel = lastRelSec
                            snapLastDur = lastDurSec
                            lastMonitorEmittedIdle = false
                            return@synchronized
                        }

                        lastStateName = state
                        lastMonitorEmittedIdle = false
                        if (trackIsOurs && state == "PLAYING") {
                            val tvOneBased = uriEpNum
                            val tvZeroBased = tvOneBased - 1
                            if (tvZeroBased == expectedUriConfirmIdx) {
                                expectedUriConfirmUntilMs = 0L
                            }
                            if (tvZeroBased != currentIdx) {
                                val inGraceWindow = expectedUriConfirmIdx == currentIdx && nowMs < expectedUriConfirmUntilMs
                                if (!inGraceWindow) {
                                    if (lastObservedTrackIdx == tvZeroBased) {
                                        consecutiveTrackIdxHits += 1
                                    } else {
                                        lastObservedTrackIdx = tvZeroBased
                                        consecutiveTrackIdxHits = 1
                                    }
                                    if (consecutiveTrackIdxHits >= 2) {
                                        consecutiveTrackIdxHits = 0
                                        lastObservedTrackIdx = -1
                                        if (lastDurSec > 0 && lastRelSec >= maxOf(0, lastDurSec - 35)) {
                                            prevFinishedEp = episodes.getOrNull(currentIdx)
                                            prevFinishedDur = lastDurSec
                                        }
                                        currentIdx = tvZeroBased
                                        expectedUriConfirmIdx = tvZeroBased
                                        expectedUriConfirmUntilMs = 0L
                                        hasPlayed = true
                                        pendingResumeSec = 0
                                        seekHoldTarget = null
                                        lastRelSec = if (relSec > 0) relSec else 0
                                        lastDurSec = if (durSec > 0) durSec else 0
                                        syncedIdx = tvOneBased
                                        syncedGen = playGeneration
                                    }
                                }
                            } else {
                                lastObservedTrackIdx = -1
                                consecutiveTrackIdxHits = 0
                            }
                        } else if (!isBufferingState(state)) {
                            lastObservedTrackIdx = -1
                            consecutiveTrackIdxHits = 0
                        }

                        updateSeekHoldLocked(state, relSec)

                        if (state == "PLAYING" || isPausedState(state) || (isBufferingState(state) && (hasPlayed || relSec > 0))) {
                            if (state == "PLAYING") {
                                hasPlayed = true
                                launchAutoPlayUntilMs = 0L
                            }
                            if (!hasPlayed && !manualStop && dlna is DlnaClient && isPausedState(state)) {
                                val inLaunchWindow = nowMs < launchAutoPlayUntilMs && launchAutoPlayAttempts < 3
                                if (inLaunchWindow && (nowMs - lastLaunchAutoPlayAtMs) >= 2_500L) {
                                    launchAutoPlayAttempts += 1
                                    lastLaunchAutoPlayAtMs = nowMs
                                    shouldKickPausedLaunch = true
                                    launchKickGen = playGeneration
                                }
                            }
                            if (durSec > 0) lastDurSec = durSec
                            if (seekHoldTarget == null) {
                                if (pendingResumeSec <= 0 && relSec > 0) lastRelSec = relSec
                                if (pendingResumeSec <= 0 && lastRelSec > 0) {
                                    activeEp = episodes.getOrNull(currentIdx)
                                    progressRel = lastRelSec
                                    progressDur = lastDurSec
                                }
                            }
                        } else if (isStoppedState(state) && hasPlayed && seekHoldTarget == null) {
                            val nearEnd = lastDurSec > 0 && lastRelSec >= maxOf(0, lastDurSec - 25)
                            if (nearEnd) {
                                prevFinishedEp = episodes.getOrNull(currentIdx)
                                prevFinishedDur = lastDurSec
                                hasPlayed = false
                                if (autoplay && !manualStop) shouldAdvance = true
                            }
                        }
                        snapIdx = currentIdx
                        snapPl = activePl
                        snapHold = seekHoldTarget
                        snapPending = pendingResumeSec
                        snapLastRel = lastRelSec
                        snapLastDur = lastDurSec
                    }

                    if (skipPoll) continue
                    if (forceIdleStopped) {
                        onState(buildStoppedSnap(pl = snapPl, idx = snapIdx, rel = snapLastRel, dur = snapLastDur))
                        continue
                    }

                    val tvPaused = isPausedState(state)
                    val isTransientZero = ((isBufferingState(state) || tvPaused) && relSec == 0 && snapLastRel > 0) ||
                        (snapPending > 0 && snapLastRel > 0)
                    val effRelSec = snapHold ?: if (isTransientZero) snapLastRel else relSec
                    val effDurSec = if (durSec == 0 && snapLastDur > 0 && !isStoppedState(state)) snapLastDur else durSec
                    val effRelStr = if (snapHold != null || isTransientZero) MediaUtils.formatHms(effRelSec) else relTime
                    val effDurStr = if (effDurSec != durSec) MediaUtils.formatHms(effDurSec) else duration
                    val effBuffering = snapHold != null || (snapPending > 0 && !tvPaused) || isBufferingState(state)
                    onState(PlaybackSnapshot(state, status, effRelSec, effDurSec, effRelStr, effDurStr, snapIdx, snapPl, effBuffering))

                    prevFinishedEp?.let { onProgress?.invoke(it, 0, prevFinishedDur, true) }
                    if (activeEp != null && progressRel > 5) {
                        val finished = progressDur > 0 && progressRel >= maxOf(0, progressDur - 25)
                        onProgress?.invoke(activeEp!!, if (finished) 0 else progressRel, progressDur, finished)
                    }

                    if (syncedIdx != null) {
                        val ep = episodes.getOrNull(syncedIdx!! - 1)
                        if (ep != null) onLog("TV switched to ${ep.index}/${episodes.size}: ${ep.title}")
                        queueNextAsync(syncedIdx!! + 1, syncedGen)
                    } else if (shouldAdvance) {
                        nextEpisode()
                    } else if (shouldKickPausedLaunch) {
                        scope.launch {
                            val active = !disposed && synchronized(lock) {
                                playGeneration == launchKickGen && !hasPlayed && !manualStop
                            }
                            if (active) {
                                val played = runCatching {
                                    dispatchPlayWithRetry(checkGen = launchKickGen, initialWaitMs = 0L)
                                    true
                                }.getOrDefault(false)
                                if (played) onLog("Auto-started playback after TV buffering")
                            }
                        }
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
            if (disposed) return@withContext
            playGeneration += 1L
            gen = playGeneration
            loadingEpisode = true
            currentIdx = oneBased - 1
            expectedUriConfirmIdx = oneBased - 1
            expectedUriConfirmUntilMs = System.currentTimeMillis() + 15_000L
            lastObservedTrackIdx = -1
            consecutiveTrackIdxHits = 0
            manualStop = true
            hasPlayed = false
            clearSeekAndResumeLocked(resetResume = true)
            pendingResumeSec = targetResume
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

        var playSucceeded = false
        try {
            dlna.setPlaylistQueue(queueUris, oneBased - 1)
            val stoppedFirst = dlna.shouldStopBeforePlay()
            if (stoppedFirst) {
                runCatching { dlna.stop() }
                delay(350)
                if (dlna is DlnaClient) {
                    for (w in 0 until 4) {
                        if (synchronized(lock) { playGeneration != gen || disposed }) return@withContext
                        val st = runCatching { dlna.getTransportInfo().first }.getOrNull()
                        if (st !in listOf("TRANSITIONING", "LG_TRANSITIONING")) break
                        delay(250)
                    }
                }
            }
            if (synchronized(lock) { playGeneration != gen || disposed }) return@withContext
            retryDlnaAction(attempts = 3, delayMs = 700L, abortCheck = { synchronized(lock) { playGeneration != gen || disposed } }) {
                dlna.setAvTransportUri(uri, ep.title, ep.mimeType, size)
            }
            if (synchronized(lock) { playGeneration != gen || disposed }) return@withContext
            dispatchPlayWithRetry(checkGen = gen, initialWaitMs = if (dlna is DlnaClient) 350L else 0L)
            playSucceeded = true
        } finally {
            synchronized(lock) {
                if (playGeneration == gen) {
                    loadingEpisode = false
                    manualStop = false
                    if (playSucceeded) {
                        expectedUriConfirmUntilMs = System.currentTimeMillis() + 12_000L
                        if (dlna is DlnaClient) {
                            launchAutoPlayUntilMs = System.currentTimeMillis() + 25_000L
                            launchAutoPlayAttempts = 0
                            lastLaunchAutoPlayAtMs = System.currentTimeMillis()
                        }
                    } else {
                        expectedUriConfirmUntilMs = 0L
                        launchAutoPlayUntilMs = 0L
                        clearSeekAndResumeLocked(resetResume = true)
                        lastStateName = "STOPPED"
                    }
                }
            }
        }
        if (synchronized(lock) { playGeneration != gen || disposed }) return@withContext

        queueNextAsync(oneBased + 1, gen)
        val sizeTxt = if (size != null) String.format(" (%.1f MB)", size / (1024.0 * 1024.0)) else ""
        onLog("Playing ${ep.index}/${list.size}: ${ep.title}$sizeTxt")

        if (targetResume >= 10) {
            scope.launch {
                applyPendingResumeSeek(oneBased - 1, targetResume, gen)
            }
        }
    }

    private fun isTransientDlnaError(err: Throwable): Boolean {
        val m = err.message.orEmpty()
        return m.contains("501") || m.contains("701") || m.contains("710") || m.contains("402") ||
            m.contains("timeout", ignoreCase = true) || m.contains("Action Failed", ignoreCase = true) ||
            m.contains("Transition not available", ignoreCase = true) || m.contains("Seek mode", ignoreCase = true)
    }

    private suspend fun retryDlnaAction(
        attempts: Int,
        delayMs: Long,
        abortCheck: () -> Boolean = { false },
        action: () -> Unit,
    ) {
        var lastErr: Exception? = null
        for (i in 0 until attempts) {
            if (abortCheck()) return
            try {
                action()
                return
            } catch (e: Exception) {
                lastErr = e
                if (!isTransientDlnaError(e) || i == attempts - 1) throw e
                delay(delayMs)
            }
        }
        throw lastErr ?: RuntimeException("DLNA action failed")
    }

    private suspend fun dispatchPlayWithRetry(checkGen: Long? = null, initialWaitMs: Long = 0L) {
        if (dlna !is DlnaClient) {
            dlna.play()
            return
        }
        if (initialWaitMs > 0) delay(initialWaitMs)
        var lastErr: Exception? = null
        var triedSsapFallback = false
        for (attempt in 0 until 7) {
            if (disposed || (checkGen != null && synchronized(lock) { playGeneration != checkGen })) return
            val curState = runCatching { dlna.getTransportInfo().first }.getOrNull()
            if (curState == "PLAYING") return

            suspend fun pollAndPlayViaFallback(): Boolean {
                val fb = onPlayFallback ?: return false
                if (!runCatching { fb.invoke() }.getOrDefault(false)) return false
                repeat(2) { step ->
                    delay(if (step == 0) 800L else 900L)
                    val st = runCatching { dlna.getTransportInfo().first }.getOrNull()
                    if (st == "PLAYING") {
                        onLog("Started playback via TV remote control")
                        return true
                    }
                    if (!isBufferingState(st.orEmpty())) return false
                }
                return false
            }

            try {
                dlna.play()
                return
            } catch (e: Exception) {
                lastErr = e
                if (runCatching { dlna.getTransportInfo().first }.getOrNull() == "PLAYING") return
                if (!isTransientDlnaError(e) || attempt == 6) break
                if (attempt >= 2 && !triedSsapFallback) {
                    triedSsapFallback = true
                    if (pollAndPlayViaFallback()) return
                }
                delay(if (attempt < 2) 650L else 900L)
            }
        }
        if (runCatching { dlna.getTransportInfo().first }.getOrNull() == "PLAYING") return
        throw lastErr ?: RuntimeException("Play failed")
    }

    private suspend fun applyPendingResumeSeek(expectedIdx: Int, targetSec: Int, expectedGen: Long) {
        val hms = MediaUtils.formatHms(targetSec)
        var nonLoadingAttempts = 0
        var playingWaitWithoutDur = 0
        for (attempt in 0 until 45) {
            delay(500)
            val valid = synchronized(lock) {
                currentIdx == expectedIdx && pendingResumeSec == targetSec && playGeneration == expectedGen
            }
            if (!valid) return
            if (synchronized(lock) { loadingEpisode }) continue
            val st = runCatching { dlna.getTransportInfo().first }.getOrNull() ?: continue
            if (st == "PLAYING") {
                val durStr = runCatching { dlna.getPositionInfo().second }.getOrDefault("00:00:00")
                if (MediaUtils.parseHms(durStr) <= 0 && playingWaitWithoutDur < 10) {
                    playingWaitWithoutDur += 1
                    continue
                }
                for (seekTry in 0..4) {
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
                    delay(1200)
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

    private fun queueNextAsync(nextOneBased: Int, expectedGen: Long) {
        if (!autoplay || disposed) return
        val list = episodes
        if (nextOneBased > list.size) return
        val ep = list[nextOneBased - 1]
        val uri = namedProxyUrl(ep, plId)
        scope.launch {
            try {
                val size = metaCache.resolveSync(ep).size
                if (disposed || synchronized(lock) { playGeneration != expectedGen }) return@launch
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
    suspend fun resume() = withContext(Dispatchers.IO) {
        synchronized(lock) {
            manualStop = false
            manualStopAtMs = 0L
        }
        dispatchPlayWithRetry(initialWaitMs = 0L)
    }
    fun stop() {
        val stopSnap: PlaybackSnapshot
        synchronized(lock) {
            playGeneration += 1L
            loadingEpisode = false
            launchAutoPlayUntilMs = 0L
            expectedUriConfirmIdx = -1
            expectedUriConfirmUntilMs = 0L
            manualStop = true
            manualStopAtMs = System.currentTimeMillis()
            hasPlayed = false
            clearSeekAndResumeLocked(resetResume = true)
            lastStateName = "STOPPED"
            lastMonitorEmittedIdle = false
            stopSnap = buildStoppedSnap()
        }
        onState(stopSnap)
        runCatching { dlna.stop() }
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
                    retryDlnaAction(attempts = 2, delayMs = 1000L, abortCheck = { synchronized(lock) { seekHoldTarget != clamped } }) {
                        dlna.seek(hms)
                    }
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
        disposed = true
        synchronized(lock) {
            playGeneration += 1L
            loadingEpisode = false
            expectedUriConfirmUntilMs = 0L
            launchAutoPlayUntilMs = 0L
            clearSeekAndResumeLocked(resetResume = true)
        }
        monitorJob?.cancel()
        monitorJob = null
        runCatching { scope.cancel() }
    }
}
