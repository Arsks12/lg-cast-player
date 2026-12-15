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
import kotlinx.coroutines.runBlocking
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

    @Volatile
    var authHeaderForUrl: (suspend (url: String, epUrl: String?) -> String?)? = null

    @Volatile
    var gdriveResolver: (suspend (epUrl: String, forceRefresh: Boolean) -> UpstreamInfo?)? = null

    private suspend fun baseReq(url: String, epUrl: String? = null): Request.Builder {
        val b = Request.Builder().url(url).header("User-Agent", MediaUtils.USER_AGENT)
        authHeaderForUrl?.invoke(url, epUrl)?.let { b.header("Authorization", it) }
        return b
    }

    private fun isLocalSeekable(uri: Uri): Boolean {
        if (uri.scheme != "content") return true
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    fis.channel.position(0)
                    true
                }
            } ?: false
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun resolveDirect(ep: Episode): UpstreamInfo {
        if (ep.isLocal) {
            val uri = Uri.parse(ep.url)
            val size = MediaUtils.queryFileSize(context, uri)
            val name = MediaUtils.queryDisplayName(context, uri)
            val seekable = size != null && isLocalSeekable(uri)
            val mime = if (uri.scheme == "content") context.contentResolver.getType(uri) ?: ep.mimeType else ep.mimeType
            return UpstreamInfo(ep.url, size, acceptRanges = seekable, filename = name, contentType = mime)
        }
        cache[ep.url]?.let { return it }
        if (ep.url.startsWith("gdrive://", ignoreCase = true)) {
            gdriveResolver?.invoke(ep.url, false)?.let { info ->
                cache[ep.url] = info
                if (info.size != null && info.acceptRanges) diskCache?.saveMeta(ep.url, info)
                return info
            }
        }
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

    fun resolveSync(ep: Episode): UpstreamInfo = cache[ep.url] ?: runBlocking { resolveDirect(ep) }

    suspend fun resolve(ep: Episode): UpstreamInfo {
        if (ep.isLocal) return resolveDirect(ep)
        cache[ep.url]?.let { return it }
        val mutex = locks.getOrPut(ep.url) { Mutex() }
        return mutex.withLock { resolveDirect(ep) }
    }

    suspend fun forceRefreshAuth(epUrl: String): UpstreamInfo? {
        cache.remove(epUrl)
        return gdriveResolver?.invoke(epUrl, true)?.also { cache[epUrl] = it }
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
        if (ep.isLocal && (totalSize == null || !info.acceptRanges)) {
            streamLocalUnranged(out, ep, totalSize)
            return
        }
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
            } else if (length <= minOf(4L * 1024L * 1024L, chunkBytes.toLong() * 2L) || connections <= 1) {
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

    private fun streamLocalUnranged(out: OutputStream, ep: Episode, totalSize: Long?) {
        val hdr = buildString {
            append("HTTP/1.1 200 OK\r\n")
            appendDlnaHeaders(ep, totalSize)
            append("\r\n")
        }
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.flush()
        try {
            val uri = Uri.parse(ep.url)
            val stream = if (uri.scheme == "content") context.contentResolver.openInputStream(uri) else FileInputStream(File(uri.path ?: ep.url))
            stream?.use { ins ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = ins.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        } catch (_: Exception) {
        }
    }

    private fun copyStreamRange(ins: java.io.InputStream, remainingStart: Long, out: OutputStream) {
        var remaining = remainingStart
        val buf = ByteArray(64 * 1024)
        while (remaining > 0) {
            val n = ins.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        out.flush()
    }

    private fun streamLocalFile(url: String, start: Long, end: Long, out: OutputStream) {
        val len = end - start + 1L
        val uri = Uri.parse(url)
        if (uri.scheme == "content") {
            val soughtOk = try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    FileInputStream(pfd.fileDescriptor).use { fis ->
                        fis.channel.position(start)
                        copyStreamRange(fis, len, out)
                        true
                    }
                } ?: false
            } catch (_: Exception) {
                false
            }
            if (!soughtOk) {
                context.contentResolver.openInputStream(uri)?.use { ins ->
                    var toSkip = start
                    while (toSkip > 0) {
                        val skipped = ins.skip(toSkip)
                        if (skipped <= 0) {
                            if (ins.read() < 0) break
                            toSkip -= 1
                        } else {
                            toSkip -= skipped
                        }
                    }
                    copyStreamRange(ins, len, out)
                }
            }
            return
        }
        FileInputStream(File(uri.path ?: url)).use { stream ->
            stream.channel.position(start)
            copyStreamRange(stream, len, out)
        }
    }

    private fun effectiveConns(ep: Episode, targetUrl: String): Int = when {
        MediaUtils.isLoopbackHost(targetUrl) -> minOf(connections, 2)
        ep.url.startsWith("gdrive://", ignoreCase = true) -> minOf(connections, 4)
        else -> connections
    }.coerceIn(1, 16)

    private suspend fun streamSingleFallback(out: OutputStream, ep: Episode, url: String, rangeHdr: String?) {
        val reqB = Request.Builder().url(url).header("User-Agent", MediaUtils.USER_AGENT)
        dms.metaCache.authHeaderForUrl?.invoke(url, ep.url)?.let { reqB.header("Authorization", it) }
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

    private suspend fun refreshAuthUrl(ep: Episode, currentUrl: String, code: Int, attempt: Int): String? {
        if (code !in listOf(401, 403, 410) || attempt != 0) return null
        if (ep.url.startsWith("gdrive://", ignoreCase = true)) {
            return dms.metaCache.forceRefreshAuth(ep.url)?.finalUrl ?: currentUrl
        }
        dms.metaCache.invalidate(ep.url)
        return dms.metaCache.resolve(ep).finalUrl.ifEmpty { currentUrl }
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
            val reqB = Request.Builder().url(url).header("User-Agent", MediaUtils.USER_AGENT).header("Range", "bytes=$start-$end")
            dms.metaCache.authHeaderForUrl?.invoke(url, ep.url)?.let { reqB.header("Authorization", it) }
            val call = streamClient.newCall(reqB.get().build())
            val reg = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    refreshAuthUrl(ep, url, resp.code, attempt)?.let { url = it; return@use }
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
            val reqB = Request.Builder().url(url).header("User-Agent", MediaUtils.USER_AGENT).header("Range", "bytes=$cStart-$cEnd")
            dms.metaCache.authHeaderForUrl?.invoke(url, ep.url)?.let { reqB.header("Authorization", it) }
            val call = streamClient.newCall(reqB.get().build())
            val reg = coroutineContext[Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    refreshAuthUrl(ep, url, resp.code, attempt)?.let { url = it; return@use }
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

    private suspend fun streamCachedOrDirectRange(
        ep: Episode,
        targetUrl: String,
        s: Long,
        e: Long,
        out: OutputStream,
    ) {
        val len = e - s + 1L
        val hit = diskCache.readCovering(ep.url, s, e)
        if (hit != null && hit.size.toLong() == len) {
            writeClient(out, hit)
            flushClient(out)
        } else {
            streamRangeDirect(ep, targetUrl, s, e, out, cacheKeyUrl = ep.url)
        }
    }

    private suspend fun fetchOrCachedChunk(ep: Episode, targetUrl: String, cStart: Long, cEnd: Long): ByteArray {
        val expLen = (cEnd - cStart + 1L).toInt()
        val cached = diskCache.readCovering(ep.url, cStart, cEnd)
        if (cached != null && cached.size == expLen) return cached
        return fetchChunk(ep, targetUrl, cStart, cEnd)
    }

    private suspend fun streamCachedPrefixWithTopUp(
        ep: Episode,
        targetUrl: String,
        start: Long,
        end: Long,
        cachedUntil: Long,
        maxLookaheadBytes: Long,
        out: OutputStream,
    ): Long = coroutineScope {
        val cSize = chunkBytes.toLong()
        var cursor = start
        val liveReadPos = AtomicLong(cursor)
        val topUpJob = if (cachedUntil < end && diskCache.isEnabled()) {
            launch(Dispatchers.IO) {
                val conns = effectiveConns(ep, targetUrl)
                val nextTopUp = AtomicLong(cachedUntil + 1L)
                val helpers = List(conns) { workerIdx ->
                    launch(Dispatchers.IO) {
                        while (isActive) {
                            val readAt = liveReadPos.get()
                            val consumed = readAt - start
                            if ((consumed < 2L * 1024L * 1024L && (cachedUntil - readAt) > 12L * 1024L * 1024L) ||
                                (workerIdx >= 4 && consumed < 2L * 1024L * 1024L)
                            ) {
                                delay(140)
                                continue
                            }
                            val activeLookahead = if (consumed < 4L * 1024L * 1024L) {
                                minOf(maxLookaheadBytes, 32L * 1024L * 1024L)
                            } else {
                                maxLookaheadBytes
                            }
                            if (nextTopUp.get() >= readAt + activeLookahead) {
                                delay(120)
                                continue
                            }
                            val cStart = nextTopUp.getAndAdd(cSize)
                            if (cStart > end) break
                            val cEnd = minOf(end, cStart + cSize - 1L)
                            if (diskCache.get(ep.url, cStart, (cEnd - cStart + 1L).toInt()) != null) continue
                            try {
                                diskCache.put(ep.url, cStart, fetchChunk(ep, targetUrl, cStart, cEnd))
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
        } finally {
            topUpJob?.cancel()
        }
        cursor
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
            cursor = streamCachedPrefixWithTopUp(ep, targetUrl, cursor, end, cachedUntil, maxLookaheadBytes, out)
            if (cursor > end) return@coroutineScope
        }

        val remainingLength = end - cursor + 1L
        val headLen = minOf(512 * 1024L, remainingLength)
        val diskWindow = maxOf(8, (maxLookaheadBytes / cSize).toInt().coerceAtMost(2048))

        val bodyStart = cursor + headLen
        if (bodyStart > end) {
            streamCachedOrDirectRange(ep, targetUrl, cursor, end, out)
            return@coroutineScope
        }

        val totalChunks = (((end - bodyStart) / cSize) + 1L).toInt()
        val conns = effectiveConns(ep, targetUrl)
        val ramWindow = minOf(maxOf(conns + 2, 10), 14)

        class RamChunk(val data: ByteArray, val held: AtomicBoolean = AtomicBoolean(true))
        val ramMap = ConcurrentHashMap<Int, RamChunk>()
        val ready = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
        val writeIdx = AtomicLong(0L)
        val nextAssign = AtomicLong(0L)

        fun chunkBounds(idx: Int): Pair<Long, Long> {
            val cStart = bodyStart + idx.toLong() * cSize
            return cStart to minOf(end, cStart + cSize - 1L)
        }

        fun ensureDeferred(idx: Int): CompletableDeferred<Unit> =
            ready.getOrPut(idx) { CompletableDeferred() }

        fun releaseRam(rc: RamChunk) {
            if (rc.held.compareAndSet(true, false)) {
                runCatching { globalRamSlots.release() }
            }
        }

        fun storeChunk(idx: Int, cStart: Long, data: ByteArray) {
            if (idx < writeIdx.get() + ramWindow && globalRamSlots.tryAcquire()) {
                ramMap.put(idx, RamChunk(data))?.let { releaseRam(it) }
            } else {
                diskCache.put(ep.url, cStart, data)
            }
            ensureDeferred(idx).complete(Unit)
        }

        // Ramp up progressively so initial 512 KB + first chunks aren't starved behind large lookahead
        val workers = List(conns) { workerIdx ->
            launch(Dispatchers.IO) {
                while (isActive) {
                    val curWrite = writeIdx.get()
                    if (workerIdx >= 4 && curWrite < 1L) {
                        delay(60)
                        continue
                    }
                    val activeWindow = when {
                        curWrite < 1L -> minOf(diskWindow, maxOf(4, minOf(conns, 6)))
                        curWrite < 4L -> minOf(diskWindow, maxOf(10, conns * 2))
                        else -> diskWindow
                    }
                    if (nextAssign.get() >= curWrite + activeWindow) {
                        delay(80)
                        continue
                    }
                    val idxL = nextAssign.getAndIncrement()
                    if (idxL >= totalChunks) break
                    val idx = idxL.toInt()
                    val (cStart, cEnd) = chunkBounds(idx)
                    val def = ensureDeferred(idx)
                    if (def.isCompleted) continue
                    try {
                        storeChunk(idx, cStart, fetchOrCachedChunk(ep, targetUrl, cStart, cEnd))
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
            streamCachedOrDirectRange(ep, targetUrl, cursor, cursor + headLen - 1L, out)
            for (idx in 0 until totalChunks) {
                writeIdx.set(idx.toLong())
                val def = ensureDeferred(idx)
                val (cStart, cEnd) = chunkBounds(idx)

                if (!def.isCompleted && withTimeoutOrNull(3_500L) { def.await(); true } != true && !def.isCompleted) {
                    val hedge = launch(Dispatchers.IO) {
                        runCatching { storeChunk(idx, cStart, fetchChunk(ep, targetUrl, cStart, cEnd)) }
                    }
                    try {
                        def.await()
                    } finally {
                        hedge.cancel()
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
                    val diskData = fetchOrCachedChunk(ep, targetUrl, cStart, cEnd).also { diskCache.put(ep.url, cStart, it) }
                    writeClient(out, diskData)
                }
                if (idx % 2 == 1 || idx == totalChunks - 1) flushClient(out)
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
