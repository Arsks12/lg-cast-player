package com.lgcast.player

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class KodiClient(
    val ip: String,
    private val portProvider: () -> Int,
    private val userProvider: () -> String,
    private val passProvider: () -> String,
    private val ensureKodiRunning: (suspend () -> Unit)? = null,
    private val onLog: (String) -> Unit = {},
) : TvPlayerTransport {

    private val gson = Gson()
    private val seq = AtomicInteger(1)
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private val shortClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(4500, TimeUnit.MILLISECONDS)
        .build()

    private val longClient = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var authRequired = false

    @Volatile
    private var pendingUri: String? = null

    @Volatile
    private var lastOpenedUri: String? = null

    @Volatile
    private var pendingQueueUris: List<String> = emptyList()

    @Volatile
    private var pendingQueueIdx: Int = 0

    @Volatile
    private var syncedQueueUris: List<String> = emptyList()

    @Volatile
    private var openingGraceUntilMs: Long = 0L

    @Volatile
    private var cachedPollTsMs: Long = 0L

    @Volatile
    private var cachedTransport: Pair<String, String> = "STOPPED" to "OK"

    @Volatile
    private var cachedPosition: Triple<String, String, String> = Triple("00:00:00", "00:00:00", "")

    private fun endpoint(): String = "http://$ip:${portProvider()}/jsonrpc"

    private fun buildAuthHeader(forceBasic: Boolean): String? {
        val user = userProvider().trim()
        val pass = passProvider()
        if (!forceBasic && !authRequired && pass.isEmpty() && (user.isEmpty() || user == "kodi")) {
            return null
        }
        return Credentials.basic(user.ifEmpty { "kodi" }, pass)
    }

    private fun postJson(bodyText: String, longTimeout: Boolean = false): JsonElement {
        val client = if (longTimeout) longClient else shortClient
        val url = endpoint()
        var forceAuth = authRequired
        for (attempt in 0..1) {
            val reqB = Request.Builder()
                .url(url)
                .post(bodyText.toRequestBody(jsonMedia))
            buildAuthHeader(forceAuth)?.let { reqB.header("Authorization", it) }

            client.newCall(reqB.build()).execute().use { resp ->
                if (resp.code == 401) {
                    if (attempt == 0 && !forceAuth) {
                        authRequired = true
                        forceAuth = true
                    } else {
                        throw RuntimeException("Kodi HTTP 401 Unauthorized — check Kodi username/password in Settings")
                    }
                } else {
                    val txt = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        throw RuntimeException("Kodi HTTP ${resp.code}")
                    }
                    if (txt.isBlank()) {
                        throw RuntimeException("Empty response from Kodi JSON-RPC")
                    }
                    return JsonParser.parseString(txt)
                }
            }
        }
        throw RuntimeException("Kodi authentication failed")
    }

    private fun rpc(method: String, params: Map<String, Any?>? = null, longTimeout: Boolean = false): JsonElement? {
        val obj = JsonObject().apply {
            addProperty("jsonrpc", "2.0")
            addProperty("method", method)
            addProperty("id", seq.getAndIncrement())
            if (params != null) {
                add("params", gson.toJsonTree(params))
            }
        }
        val root = postJson(obj.toString(), longTimeout = longTimeout).asJsonObject
        root.getAsJsonObject("error")?.let { err ->
            val msg = err.get("message")?.asString ?: "Kodi error"
            throw RuntimeException(msg)
        }
        return root.get("result")
    }

    private fun rpcBatch(calls: List<Pair<String, Map<String, Any?>?>>): List<JsonObject> {
        val arr = JsonArray()
        for ((method, params) in calls) {
            val obj = JsonObject().apply {
                addProperty("jsonrpc", "2.0")
                addProperty("method", method)
                addProperty("id", seq.getAndIncrement())
                if (params != null) add("params", gson.toJsonTree(params))
            }
            arr.add(obj)
        }
        val parsed = postJson(arr.toString(), longTimeout = false)
        if (!parsed.isJsonArray) return emptyList()
        return parsed.asJsonArray.mapNotNull { if (it.isJsonObject) it.asJsonObject else null }
    }

    fun ping(): Boolean = try {
        rpc("JSONRPC.Ping")?.asString == "pong"
    } catch (_: Exception) {
        false
    }

    private fun activeVideoPlayerId(): Int? {
        val res = rpc("Player.GetActivePlayers") ?: return null
        if (!res.isJsonArray) return null
        var firstPid: Int? = null
        for (el in res.asJsonArray) {
            val obj = el.asJsonObject
            val pid = obj.get("playerid")?.asInt ?: continue
            val type = obj.get("type")?.asString.orEmpty()
            if (type == "video") return pid
            if (firstPid == null) firstPid = pid
        }
        return firstPid
    }

    private fun invalidatePollCache() {
        cachedPollTsMs = 0L
    }

    override fun setAvTransportUri(uri: String, title: String, mimeType: String, size: Long?) {
        pendingUri = uri
        lastOpenedUri = uri
        invalidatePollCache()
    }

    override fun setPlaylistQueue(uris: List<String>, startZeroIdx: Int) {
        pendingQueueUris = uris.toList()
        pendingQueueIdx = startZeroIdx.coerceIn(0, maxOf(0, uris.size - 1))
    }

    override fun shouldStopBeforePlay(): Boolean {
        val uris = pendingQueueUris
        if (uris.isEmpty()) return true
        if (!ping()) return false
        return !isKodiQueueMatching(uris)
    }

    private fun isKodiQueueMatching(uris: List<String>): Boolean {
        if (uris.isEmpty() || syncedQueueUris != uris) return false
        val items = runCatching {
            rpc(
                "Playlist.GetItems",
                mapOf("playlistid" to 1, "properties" to listOf("file")),
            )?.asJsonObject?.getAsJsonArray("items")
        }.getOrNull() ?: return false
        if (items.size() != uris.size) return false
        for (i in uris.indices) {
            val f = items[i].asJsonObject.get("file")?.asString
            if (f != uris[i]) return false
        }
        return true
    }

    override fun syncPlaylistQueue(uris: List<String>) {
        if (uris.isEmpty() || syncedQueueUris.isEmpty() || syncedQueueUris == uris) return
        if (!ping()) return
        if (uris.size > syncedQueueUris.size && uris.subList(0, syncedQueueUris.size) == syncedQueueUris) {
            val tail = uris.subList(syncedQueueUris.size, uris.size).map { mapOf("file" to it) }
            runCatching {
                rpc("Playlist.Add", mapOf("playlistid" to 1, "item" to tail))
                syncedQueueUris = uris.toList()
            }
        }
    }

    override fun setNextAvTransportUri(uri: String, title: String, mimeType: String, size: Long?) {
        // PlaylistPlaybackController + Kodi playlistid=1 handle episode advancement cleanly.
    }

    private fun ensureKodiPlaylistMatches(uris: List<String>): Boolean {
        if (uris.isEmpty()) return false
        if (isKodiQueueMatching(uris)) return true

        // Stop active playback so Kodi releases the current playlist item before Playlist.Clear
        if (activeVideoPlayerId() != null) {
            runCatching {
                val pid = activeVideoPlayerId()
                if (pid != null) rpc("Player.Stop", mapOf("playerid" to pid))
            }
            for (i in 0 until 8) {
                Thread.sleep(120)
                if (activeVideoPlayerId() == null) break
            }
        }

        // Sequential Playlist.Clear -> verify empty -> Playlist.Add (avoids Kodi batch race leaving old item 0)
        rpc("Playlist.Clear", mapOf("playlistid" to 1))
        for (attempt in 0 until 5) {
            val sz = runCatching {
                rpc("Playlist.GetProperties", mapOf("playlistid" to 1, "properties" to listOf("size")))
                    ?.asJsonObject?.get("size")?.asInt ?: 0
            }.getOrDefault(0)
            if (sz == 0) break
            runCatching {
                rpc("Playlist.Remove", mapOf("playlistid" to 1, "position" to 0))
                rpc("Playlist.Clear", mapOf("playlistid" to 1))
            }
            Thread.sleep(100)
        }

        val items = uris.map { mapOf("file" to it) }
        rpc("Playlist.Add", mapOf("playlistid" to 1, "item" to items), longTimeout = true)
        syncedQueueUris = uris.toList()
        return true
    }

    override fun play() {
        val toOpen = pendingUri
        if (toOpen != null) {
            pendingUri = null
            if (!ping()) {
                if (ensureKodiRunning != null) {
                    runBlocking { ensureKodiRunning.invoke() }
                }
                if (!ping()) {
                    throw RuntimeException(
                        "Kodi not responding at $ip:${portProvider()}. On TV open Kodi → Settings → Services → Control → enable 'Allow remote control via HTTP' (port ${portProvider()}).",
                    )
                }
            }
            openingGraceUntilMs = System.currentTimeMillis() + 5000L
            invalidatePollCache()
            val queue = pendingQueueUris
            val pos = pendingQueueIdx
            if (queue.isNotEmpty() && runCatching { ensureKodiPlaylistMatches(queue) }.getOrDefault(false)) {
                rpc("Player.Open", mapOf("item" to mapOf("playlistid" to 1, "position" to pos)), longTimeout = true)
            } else {
                rpc("Player.Open", mapOf("item" to mapOf("file" to toOpen)), longTimeout = true)
            }
            return
        }

        val pid = activeVideoPlayerId()
        if (pid != null) {
            rpc("Player.PlayPause", mapOf("playerid" to pid, "play" to true))
            invalidatePollCache()
        } else if (!lastOpenedUri.isNullOrBlank()) {
            openingGraceUntilMs = System.currentTimeMillis() + 5000L
            rpc("Player.Open", mapOf("item" to mapOf("file" to lastOpenedUri)), longTimeout = true)
            invalidatePollCache()
        }
    }

    override fun pause() {
        val pid = activeVideoPlayerId() ?: return
        rpc("Player.PlayPause", mapOf("playerid" to pid, "play" to false))
        invalidatePollCache()
    }

    override fun stop() {
        pendingUri = null
        openingGraceUntilMs = 0L
        invalidatePollCache()
        runCatching {
            val pid = activeVideoPlayerId() ?: return@runCatching
            rpc("Player.Stop", mapOf("playerid" to pid))
        }
    }

    override fun seek(targetHms: String) {
        val pid = activeVideoPlayerId() ?: throw RuntimeException("No active Kodi player")
        val sec = MediaUtils.parseHms(targetHms).coerceAtLeast(0)
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        rpc(
            "Player.Seek",
            mapOf(
                "playerid" to pid,
                "value" to mapOf(
                    "time" to mapOf(
                        "hours" to h,
                        "minutes" to m,
                        "seconds" to s,
                        "milliseconds" to 0,
                    ),
                ),
            ),
            longTimeout = true,
        )
        invalidatePollCache()
    }

    override fun getSubtitle(): Boolean? {
        return runCatching {
            val pid = activeVideoPlayerId() ?: return@runCatching null
            val props = rpc(
                "Player.GetProperties",
                mapOf("playerid" to pid, "properties" to listOf("subtitleenabled")),
            )?.asJsonObject ?: return@runCatching null
            props.get("subtitleenabled")?.asBoolean
        }.getOrNull()
    }

    override fun setSubtitle(enabled: Boolean) {
        val pid = activeVideoPlayerId() ?: throw RuntimeException("No active Kodi player")
        rpc("Player.SetSubtitle", mapOf("playerid" to pid, "subtitle" to if (enabled) "on" else "off"))
    }

    fun getTracks(): KodiTrackState? {
        val pid = activeVideoPlayerId() ?: return null
        val props = rpc(
            "Player.GetProperties",
            mapOf(
                "playerid" to pid,
                "properties" to listOf(
                    "audiostreams",
                    "currentaudiostream",
                    "subtitles",
                    "currentsubtitle",
                    "subtitleenabled",
                ),
            ),
        )?.asJsonObject ?: return null

        val activeAudioIdx = props.getAsJsonObject("currentaudiostream")?.get("index")?.asInt ?: -1
        val audioTracks = props.getAsJsonArray("audiostreams")?.mapNotNull { el ->
            val o = el.asJsonObject
            KodiAudioTrack(
                index = o.get("index")?.asInt ?: return@mapNotNull null,
                name = o.get("name")?.asString.orEmpty(),
                language = o.get("language")?.asString.orEmpty(),
                codec = o.get("codec")?.asString.orEmpty(),
                channels = o.get("channels")?.asInt ?: 0,
            )
        } ?: emptyList()

        val activeSubIdx = props.getAsJsonObject("currentsubtitle")?.get("index")?.asInt ?: -1
        val subEnabled = props.get("subtitleenabled")?.asBoolean ?: false
        val subTracks = props.getAsJsonArray("subtitles")?.mapNotNull { el ->
            val o = el.asJsonObject
            KodiSubtitleTrack(
                index = o.get("index")?.asInt ?: return@mapNotNull null,
                name = o.get("name")?.asString.orEmpty(),
                language = o.get("language")?.asString.orEmpty(),
                isForced = o.get("isforced")?.asBoolean ?: false,
                isDefault = o.get("isdefault")?.asBoolean ?: false,
            )
        } ?: emptyList()

        return KodiTrackState(
            audioTracks = audioTracks,
            activeAudioIdx = activeAudioIdx,
            subtitleTracks = subTracks,
            activeSubIdx = activeSubIdx,
            subtitleEnabled = subEnabled,
        )
    }

    fun setAudioStream(index: Int) {
        val pid = activeVideoPlayerId() ?: throw RuntimeException("No active Kodi player")
        rpc("Player.SetAudioStream", mapOf("playerid" to pid, "stream" to index))
    }

    fun setSubtitleTrack(index: Int) {
        val pid = activeVideoPlayerId() ?: throw RuntimeException("No active Kodi player")
        rpc("Player.SetSubtitle", mapOf("playerid" to pid, "subtitle" to index, "enable" to true))
    }

    fun sendInput(action: String) {
        val method = when (action.uppercase()) {
            "UP" -> "Input.Up"
            "DOWN" -> "Input.Down"
            "LEFT" -> "Input.Left"
            "RIGHT" -> "Input.Right"
            "ENTER", "OK", "SELECT" -> "Input.Select"
            "BACK" -> "Input.Back"
            "INFO" -> "Input.Info"
            "MENU", "OSD" -> "Input.ShowOSD"
            "CONTEXT" -> "Input.ContextMenu"
            "HOME" -> "Input.Home"
            else -> return
        }
        rpc(method)
    }

    fun getVolume(): Int {
        val props = rpc("Application.GetProperties", mapOf("properties" to listOf("volume")))?.asJsonObject
        return props?.get("volume")?.asInt ?: 100
    }

    fun setVolume(volume: Int) {
        rpc("Application.SetVolume", mapOf("volume" to volume.coerceIn(0, 100)))
    }

    fun getMute(): Boolean {
        val props = rpc("Application.GetProperties", mapOf("properties" to listOf("muted")))?.asJsonObject
        return props?.get("muted")?.asBoolean ?: false
    }

    fun setMute(muted: Boolean) {
        rpc("Application.SetMute", mapOf("mute" to muted))
    }

    private fun refreshPollStateIfStale() {
        val now = System.currentTimeMillis()
        if (now - cachedPollTsMs < 450L) return

        val pid = activeVideoPlayerId()
        if (pid == null) {
            val state = if (now < openingGraceUntilMs) "TRANSITIONING" else "STOPPED"
            cachedTransport = state to "OK"
            cachedPosition = Triple("00:00:00", "00:00:00", "")
            cachedPollTsMs = now
            return
        }

        val batch = rpcBatch(
            listOf(
                "Player.GetProperties" to mapOf("playerid" to pid, "properties" to listOf("speed", "time", "totaltime")),
                "Player.GetItem" to mapOf("playerid" to pid, "properties" to listOf("file")),
            ),
        )
        val propsRes = batch.getOrNull(0)?.getAsJsonObject("result")
        val itemRes = batch.getOrNull(1)?.getAsJsonObject("result")?.getAsJsonObject("item")

        val speed = propsRes?.get("speed")?.asInt ?: 1
        val state = if (speed == 0) "PAUSED_PLAYBACK" else "PLAYING"
        if (state == "PLAYING") openingGraceUntilMs = 0L

        fun parseKodiTime(obj: JsonObject?): String {
            if (obj == null) return "00:00:00"
            val h = obj.get("hours")?.asInt ?: 0
            val m = obj.get("minutes")?.asInt ?: 0
            val s = obj.get("seconds")?.asInt ?: 0
            return MediaUtils.formatHms(h * 3600 + m * 60 + s)
        }

        val relStr = parseKodiTime(propsRes?.getAsJsonObject("time"))
        val durStr = parseKodiTime(propsRes?.getAsJsonObject("totaltime"))
        val fileUri = itemRes?.get("file")?.asString.orEmpty()

        cachedTransport = state to "OK"
        cachedPosition = Triple(relStr, durStr, fileUri)
        cachedPollTsMs = System.currentTimeMillis()
    }

    override fun getTransportInfo(): Pair<String, String> {
        refreshPollStateIfStale()
        return cachedTransport
    }

    override fun getPositionInfo(): Triple<String, String, String> {
        refreshPollStateIfStale()
        return cachedPosition
    }
}
