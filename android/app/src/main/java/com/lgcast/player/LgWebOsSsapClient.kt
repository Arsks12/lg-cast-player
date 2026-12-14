package com.lgcast.player

import android.annotation.SuppressLint
import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

enum class SsapState {
    DISCONNECTED,
    CONNECTING,
    AWAITING_TV_PROMPT,
    PAIRED,
    ERROR,
}

data class SsapStatus(
    val state: SsapState = SsapState.DISCONNECTED,
    val tvIp: String? = null,
    val message: String = "Pair once to control TV SUB / Audio menus",
)

class LgWebOsSsapClient(
    private val context: Context,
    private val onLog: (String) -> Unit,
) {
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = context.getSharedPreferences("lg_ssap_keys", Context.MODE_PRIVATE)
    private val reqSeq = AtomicInteger(1)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()

    private val client: OkHttpClient = createTvHttpClient()

    @Volatile
    private var mainWs: WebSocket? = null

    @Volatile
    private var pointerWs: WebSocket? = null

    @Volatile
    private var currentIp: String? = null

    @Volatile
    private var manualDisconnect = false

    @Volatile
    private var reconnectAttempt = 0

    private var reconnectJob: Job? = null

    private val _status = MutableStateFlow(SsapStatus())
    val status: StateFlow<SsapStatus> = _status.asStateFlow()

    fun hasSavedKey(tvIp: String): Boolean = !prefs.getString("key_$tvIp", null).isNullOrBlank()

    fun connect(tvIp: String, forceRepair: Boolean = false) {
        val ip = tvIp.trim()
        if (ip.isEmpty()) return
        if (forceRepair) prefs.edit().remove("key_$ip").apply()

        disconnect()
        manualDisconnect = false
        reconnectAttempt = 0
        currentIp = ip
        _status.value = SsapStatus(SsapState.CONNECTING, ip, "Connecting to TV ($ip)...")
        connectToEndpoint(ip, useTls = true, allowFallback = true)
    }

    private fun scheduleReconnect(ip: String) {
        if (manualDisconnect || currentIp != ip || !hasSavedKey(ip)) return
        if (reconnectJob?.isActive == true) return
        val attempt = reconnectAttempt++
        if (attempt >= 8) return
        val delayMs = minOf(15_000L, 2_000L * (attempt + 1))
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!manualDisconnect && currentIp == ip && mainWs == null && hasSavedKey(ip)) {
                _status.value = SsapStatus(SsapState.CONNECTING, ip, "Reconnecting TV remote...")
                connectToEndpoint(ip, useTls = true, allowFallback = true)
            }
        }
    }

    private fun connectToEndpoint(ip: String, useTls: Boolean, allowFallback: Boolean) {
        val url = if (useTls) "wss://$ip:3001" else "ws://$ip:3000"
        val req = Request.Builder().url(url).build()
        var opened = false
        var retriedFallback = false

        mainWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened = true
                sendRegister(webSocket, ip)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMainMessage(ip, text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (mainWs === webSocket) mainWs = null
                if (currentIp != ip) return
                if (!opened && useTls && allowFallback && !retriedFallback) {
                    retriedFallback = true
                    connectToEndpoint(ip, useTls = false, allowFallback = false)
                    return
                }
                failAllPending(t.message ?: "Connection failed")
                if (hasSavedKey(ip) && !manualDisconnect) {
                    _status.value = SsapStatus(SsapState.DISCONNECTED, ip, "Reconnecting TV remote...")
                    scheduleReconnect(ip)
                } else {
                    _status.value = SsapStatus(
                        SsapState.ERROR,
                        ip,
                        "SSAP unreachable (${t.message ?: "Enable 'LG Connect Apps' in TV Settings"})",
                    )
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (mainWs === webSocket) mainWs = null
                if (currentIp == ip && !manualDisconnect) {
                    if (_status.value.state == SsapState.PAIRED) {
                        _status.value = SsapStatus(SsapState.DISCONNECTED, ip, "TV Remote disconnected")
                    }
                    scheduleReconnect(ip)
                }
            }
        })
    }

    private fun sendRegister(ws: WebSocket, ip: String) {
        val savedKey = prefs.getString("key_$ip", null)
        val perms = JsonArray().apply {
            listOf(
                "LAUNCH",
                "LAUNCH_WEBAPP",
                "APP_TO_APP",
                "CLOSE",
                "TEST_OPEN",
                "TEST_PROTECTED",
                "CONTROL_AUDIO",
                "CONTROL_DISPLAY",
                "CONTROL_INPUT_JOYSTICK",
                "CONTROL_INPUT_MEDIA_RECORDING",
                "CONTROL_INPUT_MEDIA_PLAYBACK",
                "CONTROL_INPUT_TV",
                "CONTROL_POWER",
                "READ_APP_STATUS",
                "READ_CURRENT_CHANNEL",
                "READ_INPUT_DEVICE_LIST",
                "READ_NETWORK_STATE",
                "READ_RUNNING_APPS",
                "READ_TV_CHANNEL_LIST",
                "READ_COUNTRY_INFO",
                "READ_SETTINGS",
                "CONTROL_MOUSE_AND_KEYBOARD",
                "READ_INSTALLED_APPS",
            ).forEach { add(it) }
        }
        val manifest = JsonObject().apply {
            addProperty("manifestVersion", 1)
            addProperty("appVersion", "1.0.0")
            add("permissions", perms)
            add("signatures", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("signatureVersion", 1)
                    addProperty(
                        "signature",
                        "eyJhbGdvcml0aG0iOiJSU0EtU0hBMjU2Iiwia2V5SWQiOiJ0ZXN0LXNpZ25pbmctY2VydCIsInNpZ25hdHVyZVZlcnNpb24iOjF9",
                    )
                })
            })
        }
        val payload = JsonObject().apply {
            if (!savedKey.isNullOrBlank()) {
                addProperty("client-key", savedKey)
            } else {
                addProperty("forcePairing", false)
            }
            addProperty("pairingType", "PROMPT")
            add("manifest", manifest)
        }
        val msg = JsonObject().apply {
            addProperty("type", "register")
            addProperty("id", "reg_${reqSeq.getAndIncrement()}")
            add("payload", payload)
        }
        ws.send(msg.toString())
    }

    private fun handleMainMessage(ip: String, text: String) {
        val obj = runCatching { gson.fromJson(text, JsonObject::class.java) }.getOrNull() ?: return
        val type = obj.get("type")?.asString ?: return
        val id = obj.get("id")?.asString
        val payload = obj.getAsJsonObject("payload")

        when (type) {
            "response" -> {
                if (id != null && id.startsWith("reg_")) {
                    val pairingType = payload?.get("pairingType")?.asString
                    if (pairingType == "PROMPT") {
                        _status.value = SsapStatus(
                            SsapState.AWAITING_TV_PROMPT,
                            ip,
                            "Accept pairing prompt on TV screen...",
                        )
                        onLog("LG TV pairing prompt shown — click Accept on TV")
                    }
                } else if (id != null) {
                    pending.remove(id)?.complete(obj)
                }
            }
            "registered" -> {
                reconnectAttempt = 0
                val key = payload?.get("client-key")?.asString
                if (!key.isNullOrBlank()) {
                    prefs.edit().putString("key_$ip", key).apply()
                }
                _status.value = SsapStatus(SsapState.PAIRED, ip, "TV Remote paired & ready")
                onLog("LG TV Remote paired ($ip)")
                scope.launch { openPointerSocket() }
            }
            "error" -> {
                val errMsg = obj.get("error")?.asString ?: "SSAP error"
                if (id != null && pending.containsKey(id)) {
                    pending.remove(id)?.complete(obj)
                } else if (id != null && id.startsWith("reg_")) {
                    // Saved key rejected or user declined prompt
                    prefs.edit().remove("key_$ip").apply()
                    _status.value = SsapStatus(SsapState.ERROR, ip, "Pairing error: $errMsg")
                }
            }
        }
    }

    private suspend fun request(uri: String, payload: JsonObject = JsonObject()): JsonObject? {
        val ws = mainWs ?: return null
        val id = "req_${reqSeq.getAndIncrement()}"
        val def = CompletableDeferred<JsonObject>()
        pending[id] = def
        val body = JsonObject().apply {
            addProperty("type", "request")
            addProperty("id", id)
            addProperty("uri", uri)
            add("payload", payload)
        }
        if (!ws.send(body.toString())) {
            pending.remove(id)
            return null
        }
        return withTimeoutOrNull(4500L) { def.await() }.also { pending.remove(id) }
    }

    private suspend fun openPointerSocket() {
        val resp = request("ssap://com.webos.service.networkinput/getPointerInputSocket") ?: return
        val sockPath = resp.getAsJsonObject("payload")?.get("socketPath")?.asString ?: return
        runCatching { pointerWs?.close(1000, "refresh") }
        val req = Request.Builder().url(sockPath).build()
        pointerWs = client.newWebSocket(req, object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (pointerWs === webSocket) pointerWs = null
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (pointerWs === webSocket) pointerWs = null
            }
        })
    }

    suspend fun sendButton(name: String): Boolean {
        if (_status.value.state != SsapState.PAIRED) return false
        var pws = pointerWs
        if (pws == null) {
            openPointerSocket()
            kotlinx.coroutines.delay(250)
            pws = pointerWs ?: return false
        }
        val frame = "type:button\nname:${name.uppercase()}\n\n"
        return pws.send(frame)
    }

    suspend fun sendMediaPlay(): Boolean {
        if (_status.value.state != SsapState.PAIRED) return false
        val resp = request("ssap://media.controls/play")
        if (resp?.get("type")?.asString == "response" &&
            resp.getAsJsonObject("payload")?.get("returnValue")?.asBoolean == true
        ) {
            return true
        }
        return sendButton("PLAY")
    }

    suspend fun trySetSystemCaptionSize(size: String): Result<String> {
        if (_status.value.state != SsapState.PAIRED) {
            return Result.failure(IllegalStateException("Pair TV Remote first"))
        }
        val settings = JsonObject().apply {
            addProperty("captionEnable", "on")
            addProperty("captionStyle", "manual")
            addProperty("captionSize", size)
        }
        val payload = JsonObject().apply {
            addProperty("category", "caption")
            add("settings", settings)
        }
        val resp = request("ssap://settings/setSystemSettings", payload)
            ?: return Result.failure(RuntimeException("TV did not respond"))
        val type = resp.get("type")?.asString
        val ok = resp.getAsJsonObject("payload")?.get("returnValue")?.asBoolean == true
        return if (type == "response" && ok) {
            Result.success("TV caption size set to $size")
        } else {
            val err = resp.get("error")?.asString ?: "TV blocked remote system caption writes; use TV SUB Menu below"
            Result.failure(RuntimeException(err))
        }
    }

    suspend fun getForegroundAppId(): String? {
        if (_status.value.state != SsapState.PAIRED) return null
        val resp = request("ssap://com.webos.applicationManager/getForegroundAppInfo") ?: return null
        return resp.getAsJsonObject("payload")?.get("appId")?.asString
    }

    suspend fun findInstalledAppId(keyword: String, fallbackId: String): String {
        if (_status.value.state != SsapState.PAIRED) return fallbackId
        val resp = request("ssap://com.webos.applicationManager/listLaunchPoints") ?: return fallbackId
        val list = resp.getAsJsonObject("payload")?.getAsJsonArray("launchPoints") ?: return fallbackId
        for (el in list) {
            val obj = el.asJsonObject
            val id = obj.get("id")?.asString.orEmpty()
            val title = obj.get("title")?.asString.orEmpty()
            if (id.contains(keyword, ignoreCase = true) || title.contains(keyword, ignoreCase = true)) {
                if (id.isNotBlank()) return id
            }
        }
        return fallbackId
    }

    suspend fun launchApp(appId: String, appParams: JsonObject? = null): Result<String> {
        if (_status.value.state != SsapState.PAIRED) {
            return Result.failure(IllegalStateException("Pair TV Remote first"))
        }
        val payload = JsonObject().apply {
            addProperty("id", appId)
            if (appParams != null) {
                add("params", appParams)
            }
        }
        val resp = request("ssap://system.launcher/launch", payload)
            ?: return Result.failure(RuntimeException("TV did not respond"))
        val type = resp.get("type")?.asString
        val ok = resp.getAsJsonObject("payload")?.get("returnValue")?.asBoolean == true
        return if (type == "response" && ok) {
            Result.success("Launched $appId on TV")
        } else {
            val err = resp.get("error")?.asString ?: "Failed to launch $appId on TV"
            Result.failure(RuntimeException(err))
        }
    }

    private fun failAllPending(reason: String) {
        val err = JsonObject().apply {
            addProperty("type", "error")
            addProperty("error", reason)
        }
        pending.keys.toList().forEach { k -> pending.remove(k)?.complete(err) }
    }

    fun disconnect() {
        manualDisconnect = true
        reconnectJob?.cancel()
        reconnectJob = null
        currentIp = null
        runCatching { pointerWs?.close(1000, "disconnect") }
        pointerWs = null
        runCatching { mainWs?.close(1000, "disconnect") }
        mainWs = null
        failAllPending("Disconnected")
        _status.value = SsapStatus(SsapState.DISCONNECTED, null, "Disconnected")
    }

    companion object {
        private fun createTvHttpClient(): OkHttpClient {
            val trustAll = arrayOf<TrustManager>(
                object : X509TrustManager {
                    @SuppressLint("TrustAllX509TrustManager")
                    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

                    @SuppressLint("TrustAllX509TrustManager")
                    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}

                    override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
                },
            )
            val ssl = SSLContext.getInstance("TLS").apply { init(null, trustAll, SecureRandom()) }
            return OkHttpClient.Builder()
                .sslSocketFactory(ssl.socketFactory, trustAll[0] as X509TrustManager)
                .hostnameVerifier { _, _ -> true }
                .pingInterval(20, TimeUnit.SECONDS)
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .build()
        }
    }
}
