package com.lgcast.player

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.w3c.dom.Element
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.withTimeoutOrNull

class UpstreamMetaCache(
    private val context: Context,
    private val diskCache: PersistentStreamCache? = null,
) {
    private val cache = ConcurrentHashMap<String, UpstreamInfo>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val client = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun getCached(url: String): UpstreamInfo? = cache[url]

    fun setCached(url: String, info: UpstreamInfo) {
        cache[url] = info
    }

    fun invalidate(url: String) {
        cache.remove(url)
    }

    fun resolveSync(ep: Episode): UpstreamInfo {
        if (ep.isLocal) {
            val uri = Uri.parse(ep.url)
            val size = MediaUtils.queryFileSize(context, uri)
            val name = MediaUtils.queryDisplayName(context, uri)
            return UpstreamInfo(ep.url, size, acceptRanges = size != null, filename = name, contentType = ep.mimeType)
        }
        cache[ep.url]?.let { return it }
        val info = probeHttp(ep.url)
        if (info.size != null && info.acceptRanges) {
            cache[ep.url] = info
            diskCache?.saveMeta(ep.url, info)
            return info
        }
        diskCache?.loadMeta(ep.url)?.let {
            cache[ep.url] = it
            return it
        }
        cache[ep.url] = info
        return info
    }

    suspend fun resolve(ep: Episode): UpstreamInfo {
        if (ep.isLocal) {
            val uri = Uri.parse(ep.url)
            val size = MediaUtils.queryFileSize(context, uri)
            val name = MediaUtils.queryDisplayName(context, uri)
            return UpstreamInfo(ep.url, size, acceptRanges = size != null, filename = name, contentType = ep.mimeType)
        }
        cache[ep.url]?.let { return it }
        val mutex = locks.getOrPut(ep.url) { Mutex() }
        return mutex.withLock {
            cache[ep.url]?.let { return it }
            val info = probeHttp(ep.url)
            if (info.size != null && info.acceptRanges) {
                cache[ep.url] = info
                diskCache?.saveMeta(ep.url, info)
                return info
            }
            diskCache?.loadMeta(ep.url)?.let {
                cache[ep.url] = it
                return it
            }
            cache[ep.url] = info
            info
        }
    }

    fun probeHttp(url: String): UpstreamInfo {
        var finalUrl = url
        var size: Long? = null
        var acceptRanges = false
        var filename: String? = null
        var contentType: String? = null

        try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", MediaUtils.USER_AGENT)
                .header("Range", "bytes=0-0")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                finalUrl = resp.request.url.toString()
                contentType = resp.header("Content-Type")
                val cd = resp.header("Content-Disposition") ?: ""
                val mFn = Regex("""filename\*?=(?:UTF-8'')?"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE).find(cd)
                if (mFn != null) {
                    filename = runCatching { URLDecoder.decode(mFn.groupValues[1].trim(), "UTF-8") }.getOrNull()
                }
                val cr = resp.header("Content-Range") ?: ""
                val mSz = Regex("""/(\d+)$""").find(cr)
                if (mSz != null) {
                    size = mSz.groupValues[1].toLongOrNull()
                    acceptRanges = true
                } else if (resp.code == 200) {
                    size = resp.header("Content-Length")?.toLongOrNull()
                    acceptRanges = resp.header("Accept-Ranges").equals("bytes", ignoreCase = true)
                }
            }
        } catch (_: Exception) {
        }

        if (size == null) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", MediaUtils.USER_AGENT)
                    .head()
                    .build()
                client.newCall(req).execute().use { resp ->
                    finalUrl = resp.request.url.toString()
                    contentType = contentType ?: resp.header("Content-Type")
                    size = resp.header("Content-Length")?.toLongOrNull()
                    if (resp.header("Accept-Ranges").equals("bytes", ignoreCase = true)) {
                        acceptRanges = true
                    }
                }
            } catch (_: Exception) {
            }
        }
        return UpstreamInfo(finalUrl, size, acceptRanges, filename, contentType)
    }
}

class ConcurrentProxyServer(
    private val context: Context,
    private val dms: MediaServerConfig,
    val gena: GenaEventManager,
    @Volatile var connections: Int = 6,
    @Volatile var chunkBytes: Int = 2 * 1024 * 1024,
    @Volatile var readAheadMb: Int = 384,
    val diskCache: PersistentStreamCache = PersistentStreamCache(File(context.cacheDir, "stream_cache")),
) {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    private var running = false

    private class ClientDisconnectedException(cause: Throwable) : Exception(cause)

    // Bounded RAM cache across all active TV connections (max 14 hot chunks ~= 28 MB); overflow spills to persistent LRU disk cache (10 GB default).
    private val globalRamSlots = Semaphore(14)

    init {
        runCatching { File(context.cacheDir, "lg_cast_forward.bin").delete() }
    }

    val streamClient: OkHttpClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .dispatcher(
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 24
            },
        )
        .connectionPool(ConnectionPool(24, 2, TimeUnit.MINUTES))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun configureCache(maxGb: Float, autoCleanDays: Int, lookaheadMb: Int = readAheadMb) {
        readAheadMb = lookaheadMb.coerceIn(32, 4096)
        diskCache.configure(maxGb, autoCleanDays)
    }

    fun getCacheStats(): CacheStats = diskCache.stats()

    fun pruneCache() = diskCache.pruneAndTrim()

    fun clearCache() = diskCache.clearAll()

    private fun writeClient(out: OutputStream, buf: ByteArray, len: Int = buf.size) {
        try {
            out.write(buf, 0, len)
        } catch (e: Exception) {
            throw ClientDisconnectedException(e)
        }
    }

    private fun flushClient(out: OutputStream) {
        try {
            out.flush()
        } catch (e: Exception) {
            throw ClientDisconnectedException(e)
        }
    }

    fun setConcurrency(conns: Int, chunkSz: Int) {
        connections = conns.coerceIn(1, 16)
        chunkBytes = maxOf(256 * 1024, chunkSz)
    }

    fun start(preferredPort: Int = 8765): Int {
        scope.cancel()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val ss = runCatching {
            ServerSocket(preferredPort).apply { reuseAddress = true }
        }.getOrElse {
            ServerSocket(0).apply { reuseAddress = true }
        }
        serverSocket = ss
        running = true
        acceptThread = thread(isDaemon = true) {
            while (running) {
                try {
                    val client = ss.accept()
                    client.tcpNoDelay = true
                    runCatching { client.sendBufferSize = 512 * 1024 }
                    scope.launch { handleSocket(client) }
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }
        return ss.localPort
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        scope.cancel()
    }

    private suspend fun handleSocket(socket: Socket) {
        try {
            socket.use { sock ->
                val input = BufferedInputStream(sock.getInputStream(), 16 * 1024)
                val out = sock.getOutputStream()

                val headerBytes = readHeaderBlock(input) ?: return
                val headerText = String(headerBytes, Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                if (lines.isEmpty()) return

                val reqParts = lines[0].split(" ")
                if (reqParts.size < 2) return
                val method = reqParts[0].uppercase()
                val rawTarget = reqParts[1]
                val path = rawTarget.substringBefore("?")

                val headers = linkedMapOf<String, String>()
                for (i in 1 until lines.size) {
                    val colon = lines[i].indexOf(':')
                    if (colon > 0) {
                        headers[lines[i].substring(0, colon).trim().lowercase()] = lines[i].substring(colon + 1).trim()
                    }
                }

                val contentLen = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (contentLen > 0) readExact(input, contentLen) else ByteArray(0)

                when {
                    path == "/dms/device.xml" -> sendXml(out, method == "HEAD", dms.deviceXml())
                    path == "/dms/cds.xml" -> sendXml(out, method == "HEAD", MediaServerConfig.CDS_SCPD_XML)
                    path == "/dms/cms.xml" -> sendXml(out, method == "HEAD", MediaServerConfig.CMS_SCPD_XML)
                    path.startsWith("/dms/event/") -> handleEvent(out, method, path, headers)
                    path == "/dms/control/cds" && method == "POST" -> handleCdsPost(out, headers, body)
                    path == "/dms/control/cms" && method == "POST" -> handleCmsPost(out, headers)
                    else -> {
                        val epMatch = Regex("^(?:/pl/(\\d+))?/ep/(\\d+)(?:/[^/]+|\\.[^/]+)?$").matchEntire(path)
                        if (epMatch == null) {
                            sendSimple(out, 404, "Not Found", "Not found")
                        } else {
                            val plId = epMatch.groupValues[1].toIntOrNull()
                            val epIdx = epMatch.groupValues[2].toInt()
                            val ep = dms.resolveEpisode(plId, epIdx)
                            if (ep == null) {
                                sendSimple(out, 404, "Not Found", "Episode not found")
                            } else {
                                handleEpisode(out, method, headers["range"], ep)
                            }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
        }
    }

    private fun readHeaderBlock(input: BufferedInputStream): ByteArray? {
        val buf = java.io.ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                matched == 1 && b == '\n'.code -> 2
                matched == 3 && b == '\n'.code -> return buf.toByteArray()
                else -> if (b == '\r'.code) 1 else 0
            }
            if (buf.size() > 64 * 1024) return null
        }
    }

    private fun readExact(input: BufferedInputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(out, off, len - off)
            if (n <= 0) break
            off += n
        }
        return out
    }

    private fun sendSimple(out: OutputStream, code: Int, reason: String, text: String) {
        val b = text.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.write(b)
        out.flush()
    }

    private fun sendXml(out: OutputStream, headOnly: Boolean, xml: String) {
        val b = xml.toByteArray(Charsets.UTF_8)
        val hdr = "HTTP/1.1 200 OK\r\nContent-Type: text/xml; charset=\"utf-8\"\r\nContent-Length: ${b.size}\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        if (!headOnly) out.write(b)
        out.flush()
    }

    private fun handleEvent(out: OutputStream, method: String, path: String, headers: Map<String, String>) {
        val svc = path.substringAfterLast("/")
        if (method == "SUBSCRIBE") {
            if (svc == "cds") {
                val (code, sid) = gena.subscribe(headers["sid"], headers["callback"])
                if (code == 412) {
                    sendSimple(out, 412, "Precondition Failed", "")
                } else {
                    val hdr = "HTTP/1.1 200 OK\r\nSID: $sid\r\nTIMEOUT: Second-300\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            } else {
                val sid = headers["sid"] ?: "uuid:${java.util.UUID.randomUUID()}"
                val hdr = "HTTP/1.1 200 OK\r\nSID: $sid\r\nTIMEOUT: Second-300\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        } else {
            if (svc == "cds") gena.unsubscribe(headers["sid"])
            val hdr = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            out.flush()
        }
    }

    private fun soapOk(service: String, action: String, inner: String): String =
        """<?xml version="1.0" encoding="utf-8"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:${action}Response xmlns:u="$service">$inner</u:${action}Response></s:Body></s:Envelope>"""

    private fun handleCdsPost(out: OutputStream, headers: Map<String, String>, body: ByteArray) {
        val svc = "urn:schemas-upnp-org:service:ContentDirectory:1"
        val soapAction = headers["soapaction"]?.trim('"') ?: ""
        val action = soapAction.substringAfter("#", "")

        when (action) {
            "Browse" -> {
                val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                val root = factory.newDocumentBuilder().parse(ByteArrayInputStream(body)).documentElement
                val objId = firstTag(root, "ObjectID") ?: "0"
                val flag = firstTag(root, "BrowseFlag") ?: "BrowseDirectChildren"
                val start = firstTag(root, "StartingIndex")?.toIntOrNull() ?: 0
                val count = firstTag(root, "RequestedCount")?.toIntOrNull() ?: 0
                val (didl, returned, total) = dms.browse(objId, flag, start, count)
                sendXml(
                    out,
                    false,
                    soapOk(
                        svc,
                        "Browse",
                        "<Result>${MediaUtils.xmlEscape(didl)}</Result>" +
                            "<NumberReturned>$returned</NumberReturned>" +
                            "<TotalMatches>$total</TotalMatches>" +
                            "<UpdateID>${dms.systemUpdateId}</UpdateID>",
                    ),
                )
            }
            "GetSystemUpdateID" -> sendXml(out, false, soapOk(svc, action, "<Id>${dms.systemUpdateId}</Id>"))
            "GetSearchCapabilities" -> sendXml(out, false, soapOk(svc, action, "<SearchCaps></SearchCaps>"))
            "GetSortCapabilities" -> sendXml(out, false, soapOk(svc, action, "<SortCaps></SortCaps>"))
            else -> sendSimple(out, 404, "Not Found", "Unsupported action")
        }
    }

    private fun handleCmsPost(out: OutputStream, headers: Map<String, String>) {
        val svc = "urn:schemas-upnp-org:service:ConnectionManager:1"
        val soapAction = headers["soapaction"]?.trim('"') ?: ""
        val action = soapAction.substringAfter("#", "")

        when (action) {
            "GetProtocolInfo" -> {
                val src = MediaUtils.MIME_BY_EXT.values.toSet().joinToString(",") { "http-get:*:$it:*" }
                sendXml(out, false, soapOk(svc, action, "<Source>$src</Source><Sink></Sink>"))
            }
            "GetCurrentConnectionIDs" -> sendXml(out, false, soapOk(svc, action, "<ConnectionIDs>0</ConnectionIDs>"))
            "GetCurrentConnectionInfo" -> sendXml(
                out,
                false,
                soapOk(
                    svc,
                    action,
                    "<RcsID>-1</RcsID><AVTransportID>-1</AVTransportID><ProtocolInfo></ProtocolInfo>" +
                        "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>" +
                        "<Direction>Output</Direction><Status>OK</Status>",
                ),
            )
            else -> sendSimple(out, 404, "Not Found", "Unsupported action")
        }
    }

    private fun firstTag(root: Element, name: String): String? {
        val n = root.getElementsByTagNameNS("*", name)
        return if (n.length > 0) n.item(0).textContent else null
    }

    private suspend fun handleEpisode(out: OutputStream, method: String, rangeHdr: String?, ep: Episode) {
        val info = dms.metaCache.resolve(ep)

        if (method == "HEAD") {
            val hdr = buildString {
                append("HTTP/1.1 200 OK\r\n")
                appendDlnaHeaders(ep, info.size)
                append("\r\n")
            }
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }

        val totalSize = info.size
        if (totalSize == null || !info.acceptRanges) {
            streamSingleFallback(out, ep, info.finalUrl, rangeHdr)
            return
        }

        val (start, end, status) = if (rangeHdr != null) {
            val parsed = parseRange(rangeHdr, totalSize)
            if (parsed == null) {
                val hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$totalSize\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            Triple(parsed.first, parsed.second, 206)
        } else {
            Triple(0L, totalSize - 1L, 200)
        }

        val length = end - start + 1L
        val statusText = if (status == 206) "Partial Content" else "OK"
        val hdr = buildString {
            append("HTTP/1.1 $status $statusText\r\n")
            appendDlnaHeaders(ep, length)
            if (status == 206) append("Content-Range: bytes $start-$end/$totalSize\r\n")
            append("\r\n")
        }
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.flush()

        try {
            if (ep.isLocal) {
                streamLocalFile(ep.url, start, end, out)
            } else if (length <= minOf(512 * 1024L, chunkBytes.toLong()) || connections <= 1) {
                var cursor = start
                while (cursor <= end) {
                    val hit = diskCache.readCovering(ep.url, cursor, end) ?: break
                    writeClient(out, hit)
                    cursor += hit.size.toLong()
                }
                flushClient(out)
                if (cursor <= end) {
                    streamRangeDirect(ep, info.finalUrl, cursor, end, out, cacheKeyUrl = if ((end - cursor + 1L) <= chunkBytes) ep.url else null)
                }
            } else {
                streamRangeConcurrent(ep, info.finalUrl, start, end, out)
            }
        } catch (_: Exception) {
        }
    }

    private fun StringBuilder.appendDlnaHeaders(ep: Episode, contentLength: Long?) {
        append("Content-Type: ${ep.mimeType}\r\n")
        append("Accept-Ranges: bytes\r\n")
        append("transferMode.dlna.org: Streaming\r\n")
        append("contentFeatures.dlna.org: ${MediaUtils.DLNA_FLAGS}\r\n")
        if (contentLength != null) append("Content-Length: $contentLength\r\n")
        append("Connection: close\r\n")
    }

    private fun parseRange(hdr: String, total: Long): Pair<Long, Long>? {
        val m = Regex("""^bytes=(\d*)-(\d*)$""").matchEntire(hdr.trim()) ?: return null
        val sRaw = m.groupValues[1]
        val eRaw = m.groupValues[2]
        if (sRaw.isEmpty() && eRaw.isEmpty()) return null
        val start: Long
        val end: Long
        if (sRaw.isEmpty()) {
            val suffix = eRaw.toLongOrNull() ?: return null
            if (suffix <= 0) return null
            start = maxOf(0L, total - suffix)
            end = total - 1L
        } else {
            start = sRaw.toLongOrNull() ?: return null
            end = if (eRaw.isEmpty()) total - 1L else (eRaw.toLongOrNull() ?: return null)
        }
        if (start >= total || start > end) return null
        return start to minOf(end, total - 1L)
    }

    private fun streamLocalFile(url: String, start: Long, end: Long, out: OutputStream) {
        var remaining = end - start + 1L
        val buf = ByteArray(64 * 1024)
        val uri = Uri.parse(url)
        val fis = if (uri.scheme == "content") {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return
            FileInputStream(pfd.fileDescriptor).also {
                // Keep pfd referenced until closed via channel or wrapper
                try {
                    it.channel.position(start)
                    while (remaining > 0) {
                        val n = it.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        remaining -= n
                    }
                    out.flush()
                } finally {
                    runCatching { it.close() }
                    runCatching { pfd.close() }
                }
                return
            }
        } else {
            FileInputStream(File(uri.path ?: url))
        }
        fis.use { stream ->
            stream.channel.position(start)
            while (remaining > 0) {
                val n = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
        }
    }

    private fun streamSingleFallback(out: OutputStream, ep: Episode, url: String, rangeHdr: String?) {
        val reqB = Request.Builder().url(url).header("User-Agent", MediaUtils.USER_AGENT)
        if (rangeHdr != null) reqB.header("Range", rangeHdr)
        streamClient.newCall(reqB.build()).execute().use { resp ->
            val cl = resp.header("Content-Length")?.toLongOrNull()
            val cr = resp.header("Content-Range")
            val hdr = buildString {
                append("HTTP/1.1 ${resp.code} ${resp.message.ifEmpty { "OK" }}\r\n")
                appendDlnaHeaders(ep, cl)
                if (cr != null) append("Content-Range: $cr\r\n")
                append("\r\n")
            }
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            val bodyStream = resp.body?.byteStream() ?: return
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = bodyStream.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
    }

    private suspend fun streamRangeDirect(
        ep: Episode,
        targetUrl: String,
        start: Long,
        end: Long,
        out: OutputStream,
        cacheKeyUrl: String? = null,
    ) {
        var url = targetUrl
        val buf = ByteArray(64 * 1024)
        val expectedLen = (end - start + 1L)
        val shouldCapture = cacheKeyUrl != null && diskCache.isEnabled() && expectedLen in 1L..(4L * 1024L * 1024L)
        for (attempt in 0..2) {
            coroutineContext.ensureActive()
            val call = streamClient.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", MediaUtils.USER_AGENT)
                    .header("Range", "bytes=$start-$end")
                    .get()
                    .build(),
            )
            val reg = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    if (resp.code in listOf(401, 403, 410) && attempt == 0) {
                        dms.metaCache.invalidate(ep.url)
                        url = dms.metaCache.resolve(ep).finalUrl
                        return@use
                    }
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                    val bs = resp.body?.byteStream() ?: return
                    val capStream = if (shouldCapture) ByteArrayOutputStream(expectedLen.toInt()) else null
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = bs.read(buf)
                        if (n <= 0) break
                        writeClient(out, buf, n)
                        capStream?.write(buf, 0, n)
                    }
                    flushClient(out)
                    if (capStream != null && capStream.size().toLong() == expectedLen) {
                        diskCache.put(cacheKeyUrl!!, start, capStream.toByteArray())
                    }
                    return
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (cd: ClientDisconnectedException) {
                throw cd
            } catch (e: Exception) {
                if (attempt == 2) throw e
                delay(300L * (attempt + 1))
            } finally {
                reg?.dispose()
            }
        }
    }

    private suspend fun fetchChunk(ep: Episode, targetUrl: String, cStart: Long, cEnd: Long): ByteArray {
        val expected = (cEnd - cStart + 1).toInt()
        var url = targetUrl
        for (attempt in 0..3) {
            coroutineContext.ensureActive()
            val call = streamClient.newCall(
                Request.Builder()
                    .url(url)
                    .header("User-Agent", MediaUtils.USER_AGENT)
                    .header("Range", "bytes=$cStart-$cEnd")
                    .get()
                    .build(),
            )
            val reg = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    if (resp.code in listOf(401, 403, 410) && attempt == 0) {
                        dms.metaCache.invalidate(ep.url)
                        url = dms.metaCache.resolve(ep).finalUrl
                        return@use
                    }
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                    val bs = resp.body?.byteStream() ?: return@use
                    val data = ByteArray(expected)
                    var totalRead = 0
                    while (totalRead < expected) {
                        coroutineContext.ensureActive()
                        val n = bs.read(data, totalRead, expected - totalRead)
                        if (n <= 0) break
                        totalRead += n
                    }
                    if (totalRead == expected) return data
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                if (attempt == 3) throw e
            } finally {
                reg?.dispose()
            }
            delay(250L * (attempt + 1))
        }
        throw RuntimeException("Incomplete chunk $cStart-$cEnd")
    }

    private suspend fun streamRangeConcurrent(
        ep: Episode,
        targetUrl: String,
        start: Long,
        end: Long,
        rawOut: OutputStream,
    ) = coroutineScope {
        val out = BufferedOutputStream(rawOut, 128 * 1024)
        val cSize = chunkBytes.toLong()
        val maxLookaheadBytes = if (diskCache.isEnabled()) {
            val wantBytes = readAheadMb.coerceIn(32, 4096).toLong() * 1024L * 1024L
            minOf(wantBytes, maxOf(32L * 1024L * 1024L, (diskCache.maxBytes * 8L) / 10L))
        } else {
            28L * 1024L * 1024L
        }

        var cursor = start
        val cachedUntil = diskCache.contiguousEnd(ep.url, cursor)
        if (cachedUntil >= cursor) {
            val liveReadPos = AtomicLong(cursor)
            val topUpJob = if (cachedUntil < end && diskCache.isEnabled()) {
                launch(Dispatchers.IO) {
                    val conns = connections.coerceIn(2, 16)
                    val nextTopUp = AtomicLong(cachedUntil + 1L)
                    val helpers = List(conns) {
                        launch(Dispatchers.IO) {
                            while (isActive) {
                                val readAt = liveReadPos.get()
                                if (nextTopUp.get() >= readAt + maxLookaheadBytes) {
                                    delay(120)
                                    continue
                                }
                                val cStart = nextTopUp.getAndAdd(cSize)
                                if (cStart > end) break
                                val cEnd = minOf(end, cStart + cSize - 1L)
                                val expLen = (cEnd - cStart + 1L).toInt()
                                if (diskCache.get(ep.url, cStart, expLen) != null) continue
                                try {
                                    val data = fetchChunk(ep, targetUrl, cStart, cEnd)
                                    diskCache.put(ep.url, cStart, data)
                                } catch (ce: CancellationException) {
                                    throw ce
                                } catch (_: Throwable) {
                                    break
                                }
                            }
                        }
                    }
                    helpers.forEach { it.join() }
                }
            } else {
                null
            }

            try {
                while (cursor <= end) {
                    coroutineContext.ensureActive()
                    val hit = diskCache.readCovering(ep.url, cursor, end) ?: break
                    writeClient(out, hit)
                    cursor += hit.size.toLong()
                    liveReadPos.set(cursor)
                    if (cursor - start < 2 * 1024 * 1024 || (cursor / cSize) % 2L == 0L || cursor > end) {
                        flushClient(out)
                    }
                }
                flushClient(out)
                if (cursor > end) return@coroutineScope
            } finally {
                topUpJob?.cancel()
            }
        }

        val remainingLength = end - cursor + 1L
        val headLen = minOf(512 * 1024L, remainingLength)
        val diskWindow = maxOf(8, (maxLookaheadBytes / cSize).toInt().coerceAtMost(2048))

        val bodyStart = cursor + headLen
        if (bodyStart > end) {
            val hit = diskCache.readCovering(ep.url, cursor, end)
            if (hit != null && hit.size.toLong() == remainingLength) {
                writeClient(out, hit)
                flushClient(out)
            } else {
                streamRangeDirect(ep, targetUrl, cursor, end, out, cacheKeyUrl = ep.url)
            }
            return@coroutineScope
        }

        val totalChunks = (((end - bodyStart) / cSize) + 1L).toInt()
        val conns = connections.coerceIn(2, 16)
        val ramWindow = minOf(maxOf(conns + 2, 10), 14)

        class RamChunk(val data: ByteArray, val held: AtomicBoolean = AtomicBoolean(true))
        val ramMap = ConcurrentHashMap<Int, RamChunk>()
        val ready = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        val writeIdx = AtomicLong(0L)
        val nextAssign = AtomicLong(0L)

        fun chunkBounds(idx: Int): Pair<Long, Long> {
            val cStart = bodyStart + idx.toLong() * cSize
            val cEnd = minOf(end, cStart + cSize - 1L)
            return cStart to cEnd
        }

        fun ensureDeferred(idx: Int): CompletableDeferred<Unit> =
            ready.getOrPut(idx) { CompletableDeferred() }

        fun releaseRam(rc: RamChunk) {
            if (rc.held.compareAndSet(true, false)) {
                runCatching { globalRamSlots.release() }
            }
        }

        fun storeChunk(idx: Int, cStart: Long, data: ByteArray) {
            val nearWriter = idx < writeIdx.get() + ramWindow
            if (nearWriter && globalRamSlots.tryAcquire()) {
                val rc = RamChunk(data)
                val prev = ramMap.put(idx, rc)
                if (prev != null) releaseRam(prev)
            } else {
                diskCache.put(ep.url, cStart, data)
            }
            ensureDeferred(idx).complete(Unit)
        }

        // Launch continuous worker pool filling persistent 10 GB LRU cache ahead of TV playback without head-of-line stalls
        val workers = List(conns) {
            launch(Dispatchers.IO) {
                while (isActive) {
                    val curWrite = writeIdx.get()
                    if (nextAssign.get() >= curWrite + diskWindow) {
                        delay(80)
                        continue
                    }
                    val idxL = nextAssign.getAndIncrement()
                    if (idxL >= totalChunks) break
                    val idx = idxL.toInt()
                    val (cStart, cEnd) = chunkBounds(idx)
                    val expLen = (cEnd - cStart + 1L).toInt()
                    val def = ensureDeferred(idx)
                    if (def.isCompleted) continue
                    try {
                        val cached = diskCache.readCovering(ep.url, cStart, cEnd)
                        if (cached != null && cached.size == expLen) {
                            storeChunk(idx, cStart, cached)
                        } else {
                            val data = fetchChunk(ep, targetUrl, cStart, cEnd)
                            storeChunk(idx, cStart, data)
                        }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: Throwable) {
                        def.completeExceptionally(e)
                        break
                    }
                }
            }
        }

        try {
            // Fast first-512 KB startup while all workers are already pulling chunks ahead in parallel
            val headCached = diskCache.readCovering(ep.url, cursor, cursor + headLen - 1L)
            if (headCached != null && headCached.size.toLong() == headLen) {
                writeClient(out, headCached)
                flushClient(out)
            } else {
                streamRangeDirect(ep, targetUrl, cursor, cursor + headLen - 1L, out, cacheKeyUrl = ep.url)
            }

            for (idx in 0 until totalChunks) {
                writeIdx.set(idx.toLong())
                val def = ensureDeferred(idx)
                val (cStart, cEnd) = chunkBounds(idx)
                val expLen = (cEnd - cStart + 1L).toInt()

                // If next chunk stalls > 3.5 s while TV is waiting, hedge on a fresh HTTP socket
                if (!def.isCompleted) {
                    val doneFast = withTimeoutOrNull(3_500L) {
                        def.await()
                        true
                    }
                    if (doneFast != true && !def.isCompleted) {
                        val hedge = launch(Dispatchers.IO) {
                            runCatching {
                                val data = fetchChunk(ep, targetUrl, cStart, cEnd)
                                storeChunk(idx, cStart, data)
                            }
                        }
                        try {
                            def.await()
                        } finally {
                            hedge.cancel()
                        }
                    }
                } else {
                    def.await()
                }
                ready.remove(idx)

                val ram = ramMap.remove(idx)
                if (ram != null) {
                    try {
                        writeClient(out, ram.data)
                        diskCache.put(ep.url, cStart, ram.data)
                    } finally {
                        releaseRam(ram)
                    }
                } else {
                    val diskData = diskCache.get(ep.url, cStart, expLen)
                        ?: fetchChunk(ep, targetUrl, cStart, cEnd).also { diskCache.put(ep.url, cStart, it) }
                    writeClient(out, diskData)
                }
                if (idx % 2 == 1 || idx == totalChunks - 1) {
                    flushClient(out)
                }
            }
            flushClient(out)
        } finally {
            workers.forEach { it.cancel() }
            ramMap.values.forEach { releaseRam(it) }
            ramMap.clear()
            ready.clear()
        }
    }
}
