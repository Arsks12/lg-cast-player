package com.lgcast.player

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class PlaylistGroup(
    val plId: Int,
    val title: String,
    val episodes: List<Episode>,
)

class MediaServerConfig(
    val serverName: String = "LG-Cast",
    @Volatile var baseUrl: String,
    val metaCache: UpstreamMetaCache,
) {
    val udn: String = "uuid:${UUID.nameUUIDFromBytes("LG-Cast-Android-MediaServer".toByteArray())}"

    @Volatile
    var playlists: Map<Int, PlaylistGroup> = emptyMap()
        private set

    @Volatile
    var activePlId: Int = 1

    @Volatile
    var systemUpdateId: Int = 1
        private set

    fun updatePlaylists(groups: List<PlaylistGroup>, activeId: Int? = null) {
        val map = LinkedHashMap<Int, PlaylistGroup>()
        for (g in groups) map[g.plId] = g
        playlists = map
        if (activeId != null && map.containsKey(activeId)) {
            activePlId = activeId
        } else if (map.isNotEmpty()) {
            activePlId = map.keys.first()
        }
        systemUpdateId += 1
    }

    fun resolveEpisode(plId: Int?, idx: Int): Episode? {
        val pid = plId ?: activePlId
        val pl = playlists[pid] ?: return null
        return pl.episodes.firstOrNull { it.index == idx }
    }

    fun epUri(ep: Episode, plId: Int): String = "$baseUrl/pl/$plId/ep/${ep.index}${ep.ext}"

    fun deviceXml(): String = """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <device>
    <deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>
    <friendlyName>${MediaUtils.xmlEscape(serverName)}</friendlyName>
    <manufacturer>LG-Cast</manufacturer>
    <modelName>Android DLNA Playlist Server</modelName>
    <modelNumber>1.0</modelNumber>
    <UDN>$udn</UDN>
    <dlna:X_DLNADOC>DMS-1.50</dlna:X_DLNADOC>
    <serviceList>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ContentDirectory:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ContentDirectory</serviceId>
        <SCPDURL>/dms/cds.xml</SCPDURL>
        <controlURL>/dms/control/cds</controlURL>
        <eventSubURL>/dms/event/cds</eventSubURL>
      </service>
      <service>
        <serviceType>urn:schemas-upnp-org:service:ConnectionManager:1</serviceType>
        <serviceId>urn:upnp-org:serviceId:ConnectionManager</serviceId>
        <SCPDURL>/dms/cms.xml</SCPDURL>
        <controlURL>/dms/control/cms</controlURL>
        <eventSubURL>/dms/event/cms</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""

    fun browse(objectId: String, browseFlag: String, start: Int, count: Int): Triple<String, Int, Int> {
        val list = playlists.values.toList()
        if (browseFlag == "BrowseMetadata") {
            if (objectId == "0") {
                return Triple(DidlBuilder.wrapDidl(DidlBuilder.buildContainer("0", "-1", "Root", list.size)), 1, 1)
            }
            if (objectId == "1") {
                val pl = playlists[activePlId]
                if (pl != null) {
                    return Triple(DidlBuilder.wrapDidl(DidlBuilder.buildContainer("1", "0", pl.title, pl.episodes.size)), 1, 1)
                }
            }
            Regex("^pl-(\\d+)$").matchEntire(objectId)?.let { m ->
                val pl = playlists[m.groupValues[1].toInt()]
                if (pl != null) {
                    return Triple(DidlBuilder.wrapDidl(DidlBuilder.buildContainer(objectId, "0", pl.title, pl.episodes.size)), 1, 1)
                }
            }
            Regex("^(?:pl-(\\d+)-)?ep-(\\d+)$").matchEntire(objectId)?.let { m ->
                val pid = m.groupValues[1].toIntOrNull() ?: activePlId
                val ep = resolveEpisode(pid, m.groupValues[2].toInt())
                if (ep != null) {
                    val size = metaCache.getCached(ep.url)?.size
                    return Triple(
                        DidlBuilder.wrapDidl(DidlBuilder.buildItem(objectId, "pl-$pid", ep.title, epUri(ep, pid), ep.mimeType, size)),
                        1,
                        1,
                    )
                }
            }
            return Triple(DidlBuilder.wrapDidl(""), 0, 0)
        }

        if (objectId == "0") {
            val total = list.size
            val end = if (count > 0) minOf(total, start + count) else total
            val sliced = if (start < total) list.subList(start, end) else emptyList()
            val items = sliced.joinToString("") { pl ->
                DidlBuilder.buildContainer("pl-${pl.plId}", "0", pl.title, pl.episodes.size)
            }
            return Triple(DidlBuilder.wrapDidl(items), sliced.size, total)
        }

        val pid = if (objectId == "1") {
            activePlId
        } else {
            Regex("^pl-(\\d+)$").matchEntire(objectId)?.groupValues?.get(1)?.toIntOrNull()
        }

        if (pid != null) {
            val pl = playlists[pid]
            if (pl != null) {
                val total = pl.episodes.size
                val end = if (count > 0) minOf(total, start + count) else total
                val sliced = if (start < total) pl.episodes.subList(start, end) else emptyList()
                val xml = sliced.joinToString("") { ep ->
                    val size = metaCache.getCached(ep.url)?.size
                    DidlBuilder.buildItem("pl-$pid-ep-${ep.index}", "pl-$pid", ep.title, epUri(ep, pid), ep.mimeType, size)
                }
                return Triple(DidlBuilder.wrapDidl(xml), sliced.size, total)
            }
        }
        return Triple(DidlBuilder.wrapDidl(""), 0, 0)
    }

    companion object {
        const val CDS_SCPD_XML = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>Browse</name>
      <argumentList>
        <argument><name>ObjectID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ObjectID</relatedStateVariable></argument>
        <argument><name>BrowseFlag</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_BrowseFlag</relatedStateVariable></argument>
        <argument><name>Filter</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Filter</relatedStateVariable></argument>
        <argument><name>StartingIndex</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Index</relatedStateVariable></argument>
        <argument><name>RequestedCount</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>SortCriteria</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SortCriteria</relatedStateVariable></argument>
        <argument><name>Result</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Result</relatedStateVariable></argument>
        <argument><name>NumberReturned</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>TotalMatches</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Count</relatedStateVariable></argument>
        <argument><name>UpdateID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_UpdateID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action><name>GetSearchCapabilities</name><argumentList><argument><name>SearchCaps</name><direction>out</direction><relatedStateVariable>SearchCapabilities</relatedStateVariable></argument></argumentList></action>
    <action><name>GetSortCapabilities</name><argumentList><argument><name>SortCaps</name><direction>out</direction><relatedStateVariable>SortCapabilities</relatedStateVariable></argument></argumentList></action>
    <action><name>GetSystemUpdateID</name><argumentList><argument><name>Id</name><direction>out</direction><relatedStateVariable>SystemUpdateID</relatedStateVariable></argument></argumentList></action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ObjectID</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Result</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_BrowseFlag</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Filter</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SortCriteria</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Index</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Count</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_UpdateID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>SearchCapabilities</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>SortCapabilities</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>SystemUpdateID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>ContainerUpdateIDs</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

        const val CMS_SCPD_XML = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>GetProtocolInfo</name>
      <argumentList>
        <argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>
        <argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action><name>GetCurrentConnectionIDs</name><argumentList><argument><name>ConnectionIDs</name><direction>out</direction><relatedStateVariable>CurrentConnectionIDs</relatedStateVariable></argument></argumentList></action>
    <action>
      <name>GetCurrentConnectionInfo</name>
      <argumentList>
        <argument><name>ConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>RcsID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_RcsID</relatedStateVariable></argument>
        <argument><name>AVTransportID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_AVTransportID</relatedStateVariable></argument>
        <argument><name>ProtocolInfo</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ProtocolInfo</relatedStateVariable></argument>
        <argument><name>PeerConnectionManager</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionManager</relatedStateVariable></argument>
        <argument><name>PeerConnectionID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>Direction</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Direction</relatedStateVariable></argument>
        <argument><name>Status</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionStatus</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>CurrentConnectionIDs</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionStatus</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionManager</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Direction</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_AVTransportID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_RcsID</name><dataType>i4</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
    }
}

class GenaEventManager(private val dms: MediaServerConfig) {
    private val subs = ConcurrentHashMap<String, Pair<String, Int>>()
    private val http = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    fun subscribe(existingSid: String?, callbackHeader: String?): Pair<Int, String?> {
        val m = Regex("<(https?://[^>]+)>").find(callbackHeader ?: "")
        if (!existingSid.isNullOrBlank() && m == null) {
            if (!subs.containsKey(existingSid)) return 412 to null
            return 200 to existingSid
        }
        val sid = existingSid ?: "uuid:${UUID.randomUUID()}"
        if (m != null) {
            subs[sid] = m.groupValues[1] to 0
            thread(isDaemon = true) { sendNotify(sid) }
        }
        return 200 to sid
    }

    fun unsubscribe(sid: String?) {
        if (!sid.isNullOrBlank()) subs.remove(sid)
    }

    fun notifyAllSubscribers() {
        for (sid in subs.keys.toList()) {
            thread(isDaemon = true) { sendNotify(sid) }
        }
    }

    private fun sendNotify(sid: String) {
        val entry = subs[sid] ?: return
        val (cbUrl, seq) = entry
        subs[sid] = cbUrl to (seq + 1)

        val uid = dms.systemUpdateId
        val ids = listOf("0,$uid") + dms.playlists.keys.map { "pl-$it,$uid" }
        val containerIds = MediaUtils.xmlEscape(ids.joinToString(","))

        val body = """<?xml version="1.0" encoding="utf-8"?>""" +
            """<e:propertyset xmlns:e="urn:schemas-upnp-org:event-1-0">""" +
            "<e:property><SystemUpdateID>$uid</SystemUpdateID></e:property>" +
            "<e:property><ContainerUpdateIDs>$containerIds</ContainerUpdateIDs></e:property>" +
            "</e:propertyset>"

        try {
            val req = Request.Builder()
                .url(cbUrl)
                .method("NOTIFY", body.toRequestBody("text/xml; charset=utf-8".toMediaType()))
                .header("NT", "upnp:event")
                .header("NTS", "upnp:propchange")
                .header("SID", sid)
                .header("SEQ", seq.toString())
                .build()
            http.newCall(req).execute().close()
        } catch (_: Exception) {
        }
    }
}

class SsdpAdvertiser(private val dms: MediaServerConfig, private val port: Int) {
    private val searchTargets = listOf(
        "upnp:rootdevice",
        "urn:schemas-upnp-org:device:MediaServer:1",
        "urn:schemas-upnp-org:service:ContentDirectory:1",
        "urn:schemas-upnp-org:service:ConnectionManager:1",
    )

    @Volatile
    private var running = false
    private var listenThread: Thread? = null
    private var announceThread: Thread? = null

    private fun entries(): List<Pair<String, String>> {
        val list = mutableListOf(dms.udn to dms.udn)
        for (st in searchTargets) list.add(st to "${dms.udn}::$st")
        return list
    }

    private fun matchingIpForPeer(peerIp: String?): String {
        val ifaces = NetworkUtils.getLanInterfaces()
        if (!peerIp.isNullOrBlank()) {
            val prefix = peerIp.substringBeforeLast('.') + "."
            ifaces.firstOrNull { it.ip.startsWith(prefix) }?.let { return it.ip }
        }
        ifaces.firstOrNull()?.let { return it.ip }
        val host = runCatching { java.net.URI(dms.baseUrl).host }.getOrNull()
        return if (!host.isNullOrBlank()) host else "127.0.0.1"
    }

    fun start() {
        if (running) return
        running = true

        listenThread = thread(isDaemon = true) {
            var mSock: MulticastSocket? = null
            try {
                mSock = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(1900))
                    soTimeout = 1000
                }
                val group = InetAddress.getByName("239.255.255.250")
                val joinedKeys = mutableSetOf<String>()
                fun ensureJoined() {
                    val ifaces = NetworkUtils.getLanInterfaces()
                    if (ifaces.isNotEmpty()) {
                        for (li in ifaces) {
                            val key = "${li.iface.name}:${li.ip}"
                            if (joinedKeys.add(key)) {
                                runCatching { mSock.joinGroup(InetSocketAddress(group, 1900), li.iface) }
                            }
                        }
                    } else if (joinedKeys.add("__default__")) {
                        runCatching { mSock.joinGroup(group) }
                    }
                }
                ensureJoined()
                var lastJoinCheck = System.currentTimeMillis()

                val buf = ByteArray(4096)
                val dateFmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }
                while (running) {
                    val now = System.currentTimeMillis()
                    if (now - lastJoinCheck >= 5_000L) {
                        lastJoinCheck = now
                        ensureJoined()
                    }
                    try {
                        val pkt = DatagramPacket(buf, buf.size)
                        mSock.receive(pkt)
                        val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                        if (!text.startsWith("M-SEARCH")) continue
                        val stReq = Regex("(?im)^ST:\\s*(.+)$").find(text)?.groupValues?.get(1)?.trim() ?: continue
                        val replyIp = matchingIpForPeer(pkt.address?.hostAddress)
                        val loc = "http://$replyIp:$port/dms/device.xml"
                        for ((nt, usn) in entries()) {
                            if (stReq == "ssdp:all" || stReq == nt) {
                                val resp = (
                                    "HTTP/1.1 200 OK\r\n" +
                                        "CACHE-CONTROL: max-age=1800\r\n" +
                                        "DATE: ${dateFmt.format(Date())}\r\n" +
                                        "EXT:\r\n" +
                                        "LOCATION: $loc\r\n" +
                                        "SERVER: Android/14 UPnP/1.0 DLNADOC/1.50 LG-Cast/1.0\r\n" +
                                        "ST: $nt\r\n" +
                                        "USN: $usn\r\n\r\n"
                                    ).toByteArray(Charsets.US_ASCII)
                                runCatching { mSock.send(DatagramPacket(resp, resp.size, pkt.address, pkt.port)) }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { mSock?.close() }
            }
        }

        announceThread = thread(isDaemon = true) {
            try {
                val group = InetAddress.getByName("239.255.255.250")
                while (running) {
                    sendNotifyAll(group, "ssdp:alive")
                    var slept = 0
                    while (running && slept < 25_000) {
                        Thread.sleep(500)
                        slept += 500
                    }
                }
                sendNotifyAll(group, "ssdp:byebye")
            } catch (_: Exception) {
            }
        }
    }

    private fun sendNotifyAll(group: InetAddress, nts: String) {
        val ifaces = NetworkUtils.getLanInterfaces()
        if (ifaces.isNotEmpty()) {
            for (li in ifaces) {
                var sock: MulticastSocket? = null
                try {
                    sock = MulticastSocket(0).apply {
                        runCatching { networkInterface = li.iface }
                    }
                    sendNotify(sock, group, "http://${li.ip}:$port/dms/device.xml", nts)
                } catch (_: Exception) {
                } finally {
                    runCatching { sock?.close() }
                }
            }
        } else {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                sendNotify(sock, group, "${dms.baseUrl}/dms/device.xml", nts)
            } catch (_: Exception) {
            } finally {
                runCatching { sock?.close() }
            }
        }
    }

    private fun sendNotify(sock: DatagramSocket, group: InetAddress, loc: String, nts: String) {
        for ((nt, usn) in entries()) {
            val pkt = (
                "NOTIFY * HTTP/1.1\r\n" +
                    "HOST: 239.255.255.250:1900\r\n" +
                    "CACHE-CONTROL: max-age=1800\r\n" +
                    "LOCATION: $loc\r\n" +
                    "NT: $nt\r\n" +
                    "NTS: $nts\r\n" +
                    "SERVER: Android/14 UPnP/1.0 DLNADOC/1.50 LG-Cast/1.0\r\n" +
                    "USN: $usn\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
            runCatching { sock.send(DatagramPacket(pkt, pkt.size, group, 1900)) }
        }
    }

    fun stop() {
        running = false
    }
}
