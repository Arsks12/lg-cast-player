package com.lgcast.player

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PersistedState(
    val settings: AppSettings = AppSettings(),
    val playlists: List<PersistedTab> = emptyList(),
)

data class PersistedTab(
    val title: String,
    val uriString: String? = null,
    val episodes: List<Episode> = emptyList(),
)

class CastRepository private constructor(private val appContext: Context) {
    private val gson: Gson = GsonBuilder().setPrettyPrinting().create()
    private val configFile = File(appContext.filesDir, "lg_cast_state.json")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val streamCache = PersistentStreamCache(File(appContext.cacheDir, "stream_cache"))
    val metaCache = UpstreamMetaCache(appContext, streamCache)
    val dms = MediaServerConfig(serverName = "LG-Cast", baseUrl = "http://127.0.0.1:8765", metaCache = metaCache)
    val gena = GenaEventManager(dms)
    val proxy = ConcurrentProxyServer(appContext, dms, gena, diskCache = streamCache)

    var ssdpAdvertiser: SsdpAdvertiser? = null
        private set

    var dlnaClient: DlnaClient? = null
        private set

    var kodiClient: KodiClient? = null
        private set

    var playbackController: PlaylistPlaybackController? = null
        private set

    private var nextPlId = 2

    private val _playlists = MutableStateFlow<List<PlaylistTab>>(listOf(PlaylistTab(1, "Playlist 1")))
    val playlists: StateFlow<List<PlaylistTab>> = _playlists.asStateFlow()

    private val _viewPlId = MutableStateFlow(1)
    val viewPlId: StateFlow<Int> = _viewPlId.asStateFlow()

    private val _playingPlId = MutableStateFlow<Int?>(null)
    val playingPlId: StateFlow<Int?> = _playingPlId.asStateFlow()

    private val _devices = MutableStateFlow<List<DlnaDevice>>(emptyList())
    val devices: StateFlow<List<DlnaDevice>> = _devices.asStateFlow()

    private val _selectedDevice = MutableStateFlow<DlnaDevice?>(null)
    val selectedDevice: StateFlow<DlnaDevice?> = _selectedDevice.asStateFlow()

    private val _playback = MutableStateFlow(PlaybackSnapshot())
    val playback: StateFlow<PlaybackSnapshot> = _playback.asStateFlow()

    private val _volume = MutableStateFlow(15 to false) // volume, muted
    val volume: StateFlow<Pair<Int, Boolean>> = _volume.asStateFlow()

    private val _subsOn = MutableStateFlow(true)
    val subsOn: StateFlow<Boolean> = _subsOn.asStateFlow()

    private val _playerMode = MutableStateFlow("DLNA")
    val playerMode: StateFlow<String> = _playerMode.asStateFlow()

    val driveClient = GoogleDriveClient()
    private val _driveAccounts = MutableStateFlow<List<GoogleDriveAccount>>(emptyList())
    val driveAccounts: StateFlow<List<GoogleDriveAccount>> = _driveAccounts.asStateFlow()

    private val _activeDriveAccountId = MutableStateFlow<String?>(null)
    val activeDriveAccountId: StateFlow<String?> = _activeDriveAccountId.asStateFlow()

    private val _kodiTracks = MutableStateFlow<KodiTrackState?>(null)
    val kodiTracks: StateFlow<KodiTrackState?> = _kodiTracks.asStateFlow()

    private val _serverAddress = MutableStateFlow("Starting...")
    val serverAddress: StateFlow<String> = _serverAddress.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val errors: SharedFlow<String> = _errors.asSharedFlow()

    val ssap = LgWebOsSsapClient(appContext) { log(it) }
    val ssapStatus: StateFlow<SsapStatus> = ssap.status

    private val playPauseMutex = Mutex()
    private val deviceLock = Any()
    private val logLock = Any()
    private val devRenewMutex = Mutex()
    @Volatile
    private var playJob: Job? = null
    private val devHttp = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var desiredPlaying: Boolean = false

    @Volatile
    private var lastProgressSaveMs: Long = 0L

    var settings = AppSettings()
        private set

    @Volatile
    private var serverStarted = false

    @Volatile
    private var serverPort = 8765

    @Volatile
    var baseUrl: String = "http://127.0.0.1:8765"
        private set

    init {
        loadState()
        _playerMode.value = settings.playerMode
        metaCache.gdriveResolver = { epUrl, forceRefresh ->
            GoogleDriveClient.parseGDriveUrl(epUrl)?.let { (acctId, fileId) ->
                val acct = settings.googleAccounts.firstOrNull { it.id == acctId }
                    ?: settings.googleAccounts.firstOrNull()
                    ?: throw RuntimeException("Google Drive account is not signed in")
                if (forceRefresh) {
                    driveClient.getValidAccessToken(acct, forceRefresh = true) { saveState() }
                }
                val item = driveClient.getFileMeta(acct, fileId) { saveState() }
                val (ext, mime) = MediaUtils.detectExtAndMime(item.name, item.name, item.mimeType)
                UpstreamInfo(
                    finalUrl = GoogleDriveClient.mediaDownloadUrl(fileId),
                    size = item.size,
                    acceptRanges = item.size != null,
                    filename = if (item.name.endsWith(ext, true)) item.name else "${item.name}$ext",
                    contentType = mime,
                )
            }
        }
        metaCache.authHeaderForUrl = { url, epUrl ->
            val gPair = epUrl?.let { GoogleDriveClient.parseGDriveUrl(it) }
            if (gPair != null || url.contains("googleapis.com/drive/v3/", ignoreCase = true)) {
                val acct = gPair?.first?.let { id -> settings.googleAccounts.firstOrNull { it.id == id } }
                    ?: settings.googleAccounts.firstOrNull { it.id == settings.activeDriveAccountId }
                    ?: settings.googleAccounts.firstOrNull()
                acct?.let { a ->
                    val tok = driveClient.getValidAccessToken(a) { saveState() }
                    "Bearer $tok"
                }
            } else {
                null
            }
        }
    }

    fun isKodiMode(): Boolean = settings.playerMode.equals("KODI", ignoreCase = true)

    private fun refreshServerIp(targetTvIp: String? = null) {
        val lanIp = NetworkUtils.getBestLanIp(appContext, targetTvIp)
        baseUrl = "http://$lanIp:$serverPort"
        dms.baseUrl = baseUrl
        playbackController?.baseUrl = baseUrl
        _serverAddress.value = "$lanIp:$serverPort"
    }

    fun log(msg: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "[$stamp] $msg"
        Log.i("LGCast", line)
        synchronized(logLock) {
            val cur = _logs.value.toMutableList()
            cur.add(line)
            if (cur.size > 250) cur.removeAt(0)
            _logs.value = cur
        }
    }

    @Volatile
    private var cachePruneJobStarted = false

    fun ensureServerStarted() {
        if (serverStarted) return
        synchronized(this) {
            if (serverStarted) return
            proxy.setConcurrency(settings.connections, (settings.chunkMb * 1024 * 1024).toInt())
            proxy.configureCache(settings.cacheMaxGb, settings.cacheAutoCleanDays, settings.readAheadMb)
            val port = proxy.start(8765)
            serverPort = port
            refreshServerIp(_selectedDevice.value?.ip)
            syncPlaylistsToDms()

            ssdpAdvertiser = SsdpAdvertiser(dms, port).also { it.start() }
            serverStarted = true
            startPeriodicCachePrune()
            maybeAutoRenewDevSession()
            log("Media Server ready at $baseUrl")
        }
    }

    private fun startPeriodicCachePrune() {
        if (cachePruneJobStarted) return
        cachePruneJobStarted = true
        scope.launch {
            while (true) {
                delay(6 * 60 * 60 * 1000L)
                runCatching { proxy.pruneCache() }
                maybeAutoRenewDevSession()
            }
        }
    }

    fun stopServer() {
        saveState()
        val oldCtrl: PlaylistPlaybackController?
        synchronized(deviceLock) {
            oldCtrl = playbackController
            playbackController = null
            dlnaClient = null
            kodiClient = null
            _selectedDevice.value = null
            desiredPlaying = false
            oldCtrl?.shutdown()
            ssap.disconnect()
            ssdpAdvertiser?.stop()
            ssdpAdvertiser = null
            proxy.stop()
            serverStarted = false
        }
        _playback.value = _playback.value.copy(
            state = "STOPPED",
            status = "OK",
            isBuffering = false,
        )
        if (oldCtrl != null) {
            scope.launch {
                runCatching { oldCtrl.stop() }
            }
        }
    }

    @Volatile
    private var lastRestoreAtMs = 0L

    fun restoreLastTvIfNeeded() {
        synchronized(deviceLock) {
            val now = System.currentTimeMillis()
            if (_selectedDevice.value != null || (now - lastRestoreAtMs) < 5_000L) return
            lastRestoreAtMs = now
        }
        val lastIp = settings.lastTvIp?.trim()
        if (!lastIp.isNullOrEmpty()) {
            connectByIp(lastIp)
        } else {
            scanTvs()
        }
    }

    fun scanTvs() {
        log("Scanning Wi-Fi / Hotspot for LG TVs...")
        val lastIp = settings.lastTvIp
        scope.launch {
            if (serverStarted) refreshServerIp(_selectedDevice.value?.ip)
            var found = SsdpDiscovery.discoverRenderers(3000, null)
            if (found.isEmpty() && !lastIp.isNullOrBlank()) {
                SsdpDiscovery.fetchDeviceInfo("http://$lastIp:1686/", lastIp)?.let { found = listOf(it) }
            }
            _devices.value = found
            if (found.isEmpty()) {
                log("No DLNA TV found on Wi-Fi / Hotspot.")
            } else {
                val chosen = found.firstOrNull { it.friendlyName.contains("LG", ignoreCase = true) } ?: found.first()
                if (_selectedDevice.value == null) selectDevice(chosen)
            }
        }
    }

    fun connectByIp(ip: String) {
        val trimmed = ip.trim()
        if (trimmed.isEmpty()) return
        log("Connecting to TV at $trimmed...")
        scope.launch {
            if (serverStarted) refreshServerIp(trimmed)
            val found = SsdpDiscovery.discoverRenderers(2500, trimmed)
            if (found.isNotEmpty()) {
                val merged = (_devices.value.filter { it.ip != trimmed } + found)
                _devices.value = merged
                selectDevice(found.first())
            } else if (isKodiMode()) {
                val probe = KodiClient(
                    ip = trimmed,
                    portProvider = { settings.kodiPort },
                    userProvider = { settings.kodiUser },
                    passProvider = { settings.kodiPass },
                )
                val kodiUp = runCatching { probe.ping() }.getOrDefault(false)
                val synthetic = DlnaDevice(
                    ip = trimmed,
                    friendlyName = if (kodiUp) "Kodi on LG ($trimmed)" else "LG / Kodi ($trimmed)",
                    manufacturer = "Kodi",
                    location = "",
                    avTransportUrl = "",
                    renderingControlUrl = null,
                )
                val merged = (_devices.value.filter { it.ip != trimmed } + synthetic)
                _devices.value = merged
                selectDevice(synthetic)
            } else {
                log("TV not reachable at $trimmed")
            }
        }
    }

    fun selectDevice(dev: DlnaDevice) {
        synchronized(deviceLock) {
            val prevDev = _selectedDevice.value
            if (prevDev != null && prevDev.ip == dev.ip && prevDev.avTransportUrl == dev.avTransportUrl && playbackController != null) {
                return
            }
            _selectedDevice.value = dev
            if (serverStarted) refreshServerIp(dev.ip)
            settings.lastTvIp = dev.ip
            saveState()

            rebuildPlaybackController(dev)
        }
        val modeName = if (isKodiMode()) "Kodi mode" else "LG Media Player mode"
        log("Connected to ${dev.friendlyName} (${dev.ip}) • $modeName")
        if (ssap.hasSavedKey(dev.ip)) {
            ssap.connect(dev.ip)
        }
        scope.launch {
            runCatching {
                val client = dlnaClient
                if (client != null) {
                    val v = client.getVolume()
                    val m = client.getMute()
                    _volume.value = v to m
                    client.getSubtitle()?.let { _subsOn.value = it }
                } else {
                    kodiClient?.let { kc ->
                        if (kc.ping()) {
                            _volume.value = kc.getVolume() to kc.getMute()
                            kc.getSubtitle()?.let { _subsOn.value = it }
                        }
                    }
                }
            }
        }
    }

    private fun rebuildPlaybackController(dev: DlnaDevice, stopPrevious: Boolean = false) {
        var createdCtrl: PlaylistPlaybackController? = null
        synchronized(deviceLock) {
            val oldCtrl = playbackController
            playbackController = null
            oldCtrl?.shutdown()
            if (stopPrevious && oldCtrl != null) {
                scope.launch { runCatching { oldCtrl.stop() } }
            }

            val dlna = if (dev.avTransportUrl.isNotBlank()) DlnaClient(dev) else null
            dlnaClient = dlna

            val kodi = KodiClient(
                ip = dev.ip,
                portProvider = { settings.kodiPort },
                userProvider = { settings.kodiUser },
                passProvider = { settings.kodiPass },
                ensureKodiRunning = { ensureKodiOpenViaSsap(dev.ip) },
                onLog = { log(it) },
            )
            kodiClient = kodi

            val transport: TvPlayerTransport = if (isKodiMode() || dlna == null) kodi else dlna

            val pTab = getTab(_playingPlId.value) ?: getViewTab()
            val initialIdx = _playback.value.currentIdx.coerceIn(0, maxOf(0, pTab.episodes.lastIndex))
            val ctrl = PlaylistPlaybackController(
                dlna = transport,
                baseUrl = baseUrl,
                metaCache = metaCache,
                onState = { snap ->
                    if (playbackController !== createdCtrl) return@PlaylistPlaybackController
                    val prev = _playback.value
                    val kept = if (
                        snap.state in listOf("STOPPED", "NO_MEDIA_PRESENT") &&
                        snap.relSec == 0 &&
                        prev.plId == snap.plId &&
                        prev.currentIdx == snap.currentIdx &&
                        prev.relSec > 0
                    ) {
                        snap.copy(
                            relSec = prev.relSec,
                            durSec = prev.durSec,
                            relTime = prev.relTime,
                            duration = prev.duration,
                        )
                    } else {
                        snap
                    }
                    _playback.value = kept
                },
                onLog = { log(it) },
                onProgress = { ep, relSec, durSec, finished ->
                    if (playbackController === createdCtrl) {
                        recordEpisodeProgress(ep, relSec, durSec, finished)
                    }
                },
                onPlayFallback = { if (!isKodiMode()) ssap.sendMediaPlay() else false },
            )
            createdCtrl = ctrl
            ctrl.autoplay = settings.autoplay
            ctrl.updatePlaylist(pTab.episodes, pTab.plId)
            ctrl.setInitialIndex(initialIdx)
            playbackController = ctrl
            ctrl.startMonitor()
        }
    }

    private suspend fun ensureKodiOpenViaSsap(tvIp: String) {
        log("Kodi HTTP (${tvIp}:${settings.kodiPort}) unreachable — checking TV...")
        if (ssap.status.value.state != SsapState.PAIRED) {
            if (ssap.hasSavedKey(tvIp)) {
                ssap.connect(tvIp)
                for (i in 0 until 15) {
                    if (ssap.status.value.state == SsapState.PAIRED) break
                    delay(250)
                }
            }
        }
        if (ssap.status.value.state != SsapState.PAIRED) {
            log("Pair TV Remote once to auto-launch Kodi, or open Kodi manually on TV.")
            return
        }
        val fgApp = ssap.getForegroundAppId().orEmpty()
        if (fgApp.contains("kodi", ignoreCase = true)) {
            log("Kodi ($fgApp) is already open on TV, but HTTP port ${settings.kodiPort} refused connection.")
            return
        }
        val appId = ssap.findInstalledAppId("kodi", "org.xbmc.kodi")
        val launchRes = ssap.launchApp(appId)
        if (launchRes.isFailure) {
            log("SSAP launch Kodi failed: ${launchRes.exceptionOrNull()?.message}")
            return
        }
        log("Launched Kodi ($appId) on TV — waiting for JSON-RPC...")
        val kodi = kodiClient ?: return
        for (i in 0 until 24) {
            delay(500)
            if (kodi.ping()) {
                delay(500)
                log("Kodi ready on TV.")
                return
            }
        }
    }

    fun setPlayerMode(mode: String) {
        val norm = if (mode.equals("KODI", ignoreCase = true)) "KODI" else "DLNA"
        if (settings.playerMode == norm) return
        settings.playerMode = norm
        settings.schemaVersion = 4
        _playerMode.value = norm
        _kodiTracks.value = null
        saveState()
        _selectedDevice.value?.let { dev ->
            rebuildPlaybackController(dev, stopPrevious = true)
        }
        log(if (norm == "KODI") "Switched Player Mode → Kodi on LG TV" else "Switched Player Mode → LG Media Player (DLNA)")
    }

    private fun launchViaSsap(onDone: ((String) -> Unit)? = null, task: suspend (DlnaDevice) -> Result<String>) {
        val dev = _selectedDevice.value ?: run {
            val msg = "Select an LG TV first."
            log(msg)
            onDone?.invoke(msg)
            return
        }
        if (ssap.status.value.state != SsapState.PAIRED) {
            ssap.connect(dev.ip)
            val msg = "Pairing TV Remote first — click Allow on TV screen, then try again."
            log(msg)
            onDone?.invoke(msg)
            return
        }
        scope.launch {
            val msg = task(dev).getOrElse { it.message ?: "TV command failed" }
            log(msg)
            onDone?.invoke(msg)
        }
    }

    fun launchKodiOnTv(onDone: ((String) -> Unit)? = null) = launchViaSsap(onDone) {
        ssap.launchApp(ssap.findInstalledAppId("kodi", "org.xbmc.kodi"))
    }

    fun testKodiConnection(onDone: (Boolean, String) -> Unit) {
        val dev = _selectedDevice.value ?: return onDone(false, "Select or add your LG TV IP first.")
        scope.launch {
            val res = runCatching {
                val kc = KodiClient(dev.ip, { settings.kodiPort }, { settings.kodiUser }, { settings.kodiPass })
                if (kc.ping()) {
                    true to "Connected to Kodi at ${dev.ip}:${settings.kodiPort}"
                } else {
                    false to "No response at ${dev.ip}:${settings.kodiPort}. Open Kodi on TV and enable Settings → Services → Control → Allow remote control via HTTP."
                }
            }.getOrElse { e -> false to (e.message ?: "Connection failed") }
            onDone(res.first, res.second)
        }
    }

    fun refreshKodiTracks(onDone: ((KodiTrackState?) -> Unit)? = null) {
        val kc = kodiClient ?: return run { onDone?.invoke(null) }
        scope.launch {
            val st = runCatching { kc.getTracks() }.getOrNull()
            _kodiTracks.value = st
            st?.let { _subsOn.value = it.subtitleEnabled }
            onDone?.invoke(st)
        }
    }

    private fun runKodiTrackCmd(label: String, onDone: ((String) -> Unit)?, cmd: KodiClient.() -> Unit) {
        val kc = kodiClient ?: return
        scope.launch {
            val msg = runCatching {
                kc.cmd()
                _kodiTracks.value = kc.getTracks()
                label
            }.getOrElse { "$label failed: ${it.message}" }
            log(msg)
            onDone?.invoke(msg)
        }
    }

    fun selectKodiAudioTrack(index: Int, onDone: ((String) -> Unit)? = null) =
        runKodiTrackCmd("Audio track switched", onDone) { setAudioStream(index) }

    fun selectKodiSubtitleTrack(index: Int, onDone: ((String) -> Unit)? = null) =
        runKodiTrackCmd("Subtitle track switched", onDone) {
            setSubtitleTrack(index)
            _subsOn.value = true
        }

    fun sendKodiInput(action: String) {
        val kc = kodiClient ?: return
        scope.launch {
            runCatching { kc.sendInput(action) }.onFailure { log("Kodi input error: ${it.message}") }
        }
    }

    fun getTab(plId: Int?): PlaylistTab? = _playlists.value.firstOrNull { it.plId == plId }

    fun getViewTab(): PlaylistTab = getTab(_viewPlId.value) ?: _playlists.value.first()

    fun setViewPlaylist(plId: Int) {
        if (_playlists.value.any { it.plId == plId }) {
            _viewPlId.value = plId
        }
    }

    fun createNewPlaylist() {
        val list = _playlists.value.toMutableList()
        val id = nextPlId++
        val tab = PlaylistTab(id, "Playlist ${list.size + 1}")
        list.add(tab)
        _playlists.value = list
        _viewPlId.value = id
        syncPlaylistsToDms()
        saveState()
        log("Created '${tab.title}'")
    }

    fun renamePlaylist(plId: Int, newName: String) {
        val name = newName.trim()
        if (name.isEmpty()) return
        val list = _playlists.value.map {
            if (it.plId == plId) it.copy(title = name) else it
        }
        _playlists.value = list
        syncPlaylistsToDms()
        saveState()
    }

    fun closePlaylist(plId: Int) {
        val list = _playlists.value.toMutableList()
        if (list.size <= 1) {
            val soleId = list[0].plId
            list[0] = PlaylistTab(soleId, "Playlist 1")
            _playlists.value = list
            _viewPlId.value = soleId
            _playingPlId.value = null
            desiredPlaying = false
            playbackController?.updatePlaylist(emptyList(), soleId)
            _playback.value = PlaybackSnapshot(plId = soleId)
        } else {
            val removed = list.firstOrNull { it.plId == plId }
            list.removeAll { it.plId == plId }
            _playlists.value = list
            if (_viewPlId.value == plId) _viewPlId.value = list.first().plId
            if (_playingPlId.value == plId) {
                _playingPlId.value = null
                desiredPlaying = false
                playbackController?.updatePlaylist(emptyList(), list.first().plId)
                _playback.value = PlaybackSnapshot(plId = list.first().plId)
            }
            if (removed != null) log("Closed '${removed.title}'")
        }
        syncPlaylistsToDms()
        saveState()
    }

    fun clearActivePlaylist() {
        val tab = getViewTab()
        updateTabEpisodes(tab.plId, emptyList())
    }

    fun updateTabEpisodes(plId: Int, newEps: List<Episode>, newTitle: String? = null, uriString: String? = null) {
        val reindexed = newEps.mapIndexed { idx, ep -> ep.copy(index = idx + 1) }.toMutableList()
        _playlists.value = _playlists.value.map { tab ->
            if (tab.plId == plId) {
                tab.copy(
                    title = newTitle ?: tab.title,
                    uriString = uriString ?: tab.uriString,
                    episodes = reindexed,
                )
            } else {
                tab
            }
        }
        syncPlaylistsToDms()
        if (_playingPlId.value == plId) {
            playbackController?.updatePlaylist(reindexed, plId)
            if (reindexed.isEmpty()) {
                _playingPlId.value = null
                desiredPlaying = false
                _playback.value = PlaybackSnapshot(plId = plId)
            }
        }
        saveState()
    }

    fun addOrLoadM3u(title: String, uriStr: String?, eps: List<Episode>, recordRecent: Boolean = true) {
        if (eps.isEmpty()) return
        val list = _playlists.value.toMutableList()
        val existing = if (uriStr != null) list.firstOrNull { it.uriString == uriStr } else null
        val targetId: Int
        if (existing != null) {
            targetId = existing.plId
            updateTabEpisodes(targetId, eps, title, uriStr)
        } else if (list.size == 1 && list[0].episodes.isEmpty() && list[0].uriString == null) {
            targetId = list[0].plId
            updateTabEpisodes(targetId, eps, title, uriStr)
        } else {
            val id = nextPlId++
            val reindexed = eps.mapIndexed { i, ep -> ep.copy(index = i + 1) }.toMutableList()
            list.add(PlaylistTab(id, title, uriStr, reindexed))
            _playlists.value = list
            targetId = id
            syncPlaylistsToDms()
            saveState()
        }
        _viewPlId.value = targetId
        if (recordRecent && uriStr != null) {
            settings.recentPlaylists.removeAll { it.uri == uriStr }
            settings.recentPlaylists.add(0, RecentItem(title, uriStr))
            if (settings.recentPlaylists.size > 8) {
                settings.recentPlaylists = settings.recentPlaylists.take(8).toMutableList()
            }
            saveState()
        }
        log("Loaded '$title' (${eps.size} items)")
    }

    fun addNetworkUrl(url: String, customTitle: String, playNow: Boolean, onDone: ((String?) -> Unit)? = null) {
        log("Probing stream URL...")
        scope.launch {
            try {
                val info = metaCache.probeHttp(url)
                val (ext, mime) = MediaUtils.detectExtAndMime(url, info.filename, info.contentType)
                val autoTitle = MediaUtils.extractUrlTitle(url, info.filename)
                val finalTitle = customTitle.trim().ifEmpty { autoTitle }
                val tab = getViewTab()
                val newEp = Episode(tab.episodes.size + 1, finalTitle, url, ext, mime)
                metaCache.setCached(url, info)
                val updated = tab.episodes + newEp
                updateTabEpisodes(tab.plId, updated)
                log("Added: $finalTitle")
                if (playNow) playEpisode(tab.plId, newEp.index)
                onDone?.invoke(null)
            } catch (e: Exception) {
                log("Failed to add URL: ${e.message}")
                onDone?.invoke(e.message)
            }
        }
    }

    fun addLocalUris(uris: List<Uri>, playFirst: Boolean) {
        addMixedUris(uris, playFirst)
    }

    fun addMixedUris(uris: List<Uri>, playFirst: Boolean) {
        if (uris.isEmpty()) return
        val httpUris = uris.filter { it.scheme.equals("http", true) || it.scheme.equals("https", true) }
        val localUris = uris.filterNot { it.scheme.equals("http", true) || it.scheme.equals("https", true) }
        if (httpUris.size == 1 && localUris.isEmpty()) {
            addNetworkUrl(httpUris.first().toString(), "", playNow = playFirst)
            return
        }
        val tab = getViewTab()
        val startIdx = tab.episodes.size + 1
        val added = uris.mapIndexed { i, uri ->
            val uStr = uri.toString()
            if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) {
                val (ext, mime) = MediaUtils.detectExtAndMime(uStr)
                Episode(startIdx + i, MediaUtils.extractUrlTitle(uStr), uStr, ext, mime)
            } else {
                val name = MediaUtils.queryDisplayName(appContext, uri) ?: "Video ${startIdx + i}"
                val (ext, mime) = MediaUtils.detectExtAndMime(uStr, filename = name)
                val title = name.substringBeforeLast('.').ifBlank { name }
                Episode(startIdx + i, title, uStr, ext, mime)
            }
        }
        updateTabEpisodes(tab.plId, tab.episodes + added)
        log("Added ${added.size} video(s)")
        if (playFirst) playEpisode(tab.plId, startIdx)
    }

    fun addDriveItems(accountId: String, items: List<DriveItem>, playFirst: Boolean) {
        val files = items.filter { !it.isDir }
        if (files.isEmpty()) return
        val tab = getViewTab()
        val startIdx = tab.episodes.size + 1
        val added = files.mapIndexed { i, item ->
            val (ext, mime) = MediaUtils.detectExtAndMime(item.name, filename = item.name, contentType = item.mimeType)
            val title = item.name.substringBeforeLast('.').trim().ifBlank { item.name }
            val gUrl = GoogleDriveClient.buildGDriveUrl(accountId, item.id, item.name)
            Episode(startIdx + i, title, gUrl, ext, mime)
        }
        updateTabEpisodes(tab.plId, tab.episodes + added)
        log("Queued ${added.size} video(s) from Google Drive")
        if (playFirst) playEpisode(tab.plId, startIdx)
    }

    fun getActiveDriveAccount(): GoogleDriveAccount? =
        settings.googleAccounts.firstOrNull { it.id == _activeDriveAccountId.value }
            ?: settings.googleAccounts.firstOrNull()

    fun selectDriveAccount(id: String) {
        if (settings.googleAccounts.any { it.id == id }) {
            settings.activeDriveAccountId = id
            _activeDriveAccountId.value = id
            saveState()
        }
    }

    fun addOrReplaceDriveAccount(account: GoogleDriveAccount) {
        settings.googleAccounts.removeAll { it.email.equals(account.email, true) && account.email.isNotBlank() }
        settings.googleAccounts.add(0, account)
        settings.activeDriveAccountId = account.id
        _driveAccounts.value = settings.googleAccounts.toList()
        _activeDriveAccountId.value = account.id
        saveState()
        log("Connected Google Drive (${account.email.ifBlank { account.displayName }})")
    }

    fun removeDriveAccount(id: String) {
        settings.googleAccounts.removeAll { it.id == id }
        if (settings.activeDriveAccountId == id) {
            settings.activeDriveAccountId = settings.googleAccounts.firstOrNull()?.id
        }
        _driveAccounts.value = settings.googleAccounts.toList()
        _activeDriveAccountId.value = settings.activeDriveAccountId
        saveState()
    }

    fun getSavedPosition(url: String): Int = settings.positions[url]?.relSec ?: 0

    fun clearSavedPosition(url: String) {
        if (settings.positions.remove(url) != null) saveState()
    }

    private fun recordEpisodeProgress(ep: Episode, relSec: Int, durSec: Int, finished: Boolean) {
        if (finished || (durSec > 0 && relSec >= maxOf(0, durSec - 25))) {
            val changed = settings.positions.remove(ep.url) != null
            if (changed) saveState()
            return
        }
        if (relSec < 6) return
        val now = System.currentTimeMillis()
        val prev = settings.positions[ep.url]
        settings.positions[ep.url] = SavedPosition(relSec, durSec, now)
        if (settings.positions.size > 400) {
            val oldest = settings.positions.entries.minByOrNull { it.value.updatedAt }?.key
            if (oldest != null) settings.positions.remove(oldest)
        }
        val tabIdx = _playlists.value.indexOfFirst { it.plId == _playingPlId.value }.takeIf { it >= 0 } ?: 0
        settings.lastPlIndex = tabIdx
        settings.lastEpIndex = maxOf(0, ep.index - 1)
        if (prev == null || kotlin.math.abs(relSec - prev.relSec) >= 15 || now - lastProgressSaveMs >= 8_000L) {
            lastProgressSaveMs = now
            saveState()
        }
    }

    private fun launchEpisodeOp(
        ctrl: PlaylistPlaybackController,
        onError: ((Exception) -> Unit)? = null,
        block: suspend PlaylistPlaybackController.() -> Unit,
    ) {
        ctrl.bumpGenerationForPreempt()
        playJob?.cancel()
        playJob = scope.launch {
            playPauseMutex.withLock {
                try {
                    ctrl.block()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onError?.invoke(e) ?: log("Error: ${e.message}")
                }
            }
        }
    }

    fun playEpisode(plId: Int, oneBasedIdx: Int, fromStart: Boolean = false) {
        val ctrl = playbackController
        val tab = getTab(plId)
        if (ctrl == null || tab == null || oneBasedIdx !in 1..tab.episodes.size) {
            log("Select or scan for an LG TV first.")
            return
        }
        val ep = tab.episodes[oneBasedIdx - 1]
        if (fromStart) settings.positions.remove(ep.url)
        val saved = if (fromStart) 0 else getSavedPosition(ep.url)
        settings.lastPlIndex = _playlists.value.indexOfFirst { it.plId == plId }.takeIf { it >= 0 } ?: 0
        settings.lastEpIndex = oneBasedIdx - 1
        saveState()

        _playingPlId.value = plId
        dms.activePlId = plId
        desiredPlaying = true
        ctrl.updatePlaylist(tab.episodes, plId)
        launchEpisodeOp(ctrl, onError = { e ->
            desiredPlaying = false
            _playback.value = _playback.value.copy(state = "STOPPED", isBuffering = false)
            val msg = e.message ?: "Playback failed"
            log("Play error: $msg")
            _errors.tryEmit(msg)
        }) { playEpisode(oneBasedIdx, saved) }
    }

    private suspend fun applyPlayState(ctrl: PlaylistPlaybackController, pause: Boolean) {
        if (pause) {
            ctrl.pause()
            desiredPlaying = false
            _playback.value = _playback.value.copy(state = "PAUSED_PLAYBACK", isBuffering = false)
            saveState()
            log("Paused")
        } else {
            desiredPlaying = true
            ctrl.resume()
            _playback.value = _playback.value.copy(state = "PLAYING", isBuffering = false)
            log("Resumed")
        }
    }

    fun togglePlayPause() {
        val ctrl = playbackController ?: return
        scope.launch {
            playPauseMutex.withLock {
                try {
                    val hasActiveMedia = _playingPlId.value != null && ctrl.episodes.isNotEmpty()
                    val liveState = if (hasActiveMedia) {
                        runCatching { ctrl.getLiveTransportState().first }.getOrElse { _playback.value.state }
                    } else {
                        "STOPPED"
                    }
                    val trackLoaded = hasActiveMedia && runCatching { ctrl.getLiveTrackUri().isNotBlank() }.getOrElse {
                        _playback.value.durSec > 0 || _playback.value.relSec > 0
                    }
                    when {
                        hasActiveMedia && liveState == "PLAYING" -> applyPlayState(ctrl, pause = true)
                        hasActiveMedia && (
                            liveState in listOf("PAUSED_PLAYBACK", "PAUSED", "TRANSITIONING", "LG_TRANSITIONING", "BUFFERING") ||
                                (trackLoaded && liveState !in listOf("NO_MEDIA_PRESENT", "STOPPED"))
                            ) -> applyPlayState(ctrl, pause = false)
                        ctrl.episodes.isNotEmpty() -> {
                            val ep = ctrl.episodes.getOrNull(ctrl.currentIdx)
                            _playingPlId.value = ctrl.plId
                            dms.activePlId = ctrl.plId
                            desiredPlaying = true
                            ctrl.playEpisode(ctrl.currentIdx + 1, ep?.let { getSavedPosition(it.url) } ?: 0)
                        }
                        getViewTab().episodes.isNotEmpty() -> playEpisode(getViewTab().plId, 1)
                    }
                } catch (e: Exception) {
                    desiredPlaying = false
                    val cur = _playback.value
                    _playback.value = cur.copy(
                        state = if (cur.state == "TRANSITIONING") "STOPPED" else cur.state,
                        isBuffering = false,
                    )
                    log("Error: ${e.message}")
                }
            }
        }
    }

    fun stopPlayback() {
        val ctrl = playbackController ?: return
        desiredPlaying = false
        _playback.value = _playback.value.copy(state = "STOPPED", status = "OK", isBuffering = false)
        saveState()
        scope.launch { runCatching { ctrl.stop(); log("Stopped") }.onFailure { log("Error: ${it.message}") } }
    }

    fun nextEpisode() {
        playbackController?.let { launchEpisodeOp(it) { nextEpisode() } }
    }

    fun prevEpisode() {
        playbackController?.let { launchEpisodeOp(it) { prevEpisode() } }
    }

    fun seekToSeconds(sec: Int) {
        playbackController?.requestSeek(sec, debounceMs = 60L)
    }

    fun skipBy(deltaSec: Int) {
        val ctrl = playbackController ?: return
        val cur = _playback.value
        ctrl.skipByDelta(deltaSec, fallbackRel = cur.relSec, fallbackDur = cur.durSec)
    }

    private fun runRcCmd(
        errLabel: String,
        dlnaOp: DlnaClient.() -> Unit,
        kodiOp: KodiClient.() -> Unit,
        onOk: (() -> Unit)? = null,
    ) {
        val dlna = dlnaClient
        val kodi = kodiClient
        if (dlna == null && kodi == null) return
        scope.launch {
            runCatching {
                if (dlna != null) dlna.dlnaOp() else kodi?.kodiOp()
            }.recoverCatching {
                kodi?.kodiOp() ?: throw it
            }.onSuccess {
                onOk?.invoke()
            }.onFailure { log("$errLabel: ${it.message}") }
        }
    }

    fun setVolume(vol: Int) {
        val v = vol.coerceIn(0, 100)
        _volume.value = v to _volume.value.second
        runRcCmd("Volume error", { setVolume(v) }, { setVolume(v) })
    }

    fun toggleMute() {
        val newMute = !_volume.value.second
        _volume.value = _volume.value.first to newMute
        runRcCmd("Mute error", { setMute(newMute) }, { setMute(newMute) }) {
            log(if (newMute) "Muted" else "Unmuted")
        }
    }

    fun setSubtitles(enabled: Boolean) {
        val ctrl = playbackController ?: return
        _subsOn.value = enabled
        scope.launch {
            runCatching {
                ctrl.setSubtitle(enabled)
                log("Subtitles ${if (enabled) "ON" else "OFF"}")
            }.onFailure { log("Subtitle error: ${it.message}") }
        }
    }

    fun pairOrReconnectSsap(forceRepair: Boolean = false) {
        val dev = _selectedDevice.value
        if (dev == null) {
            log("Select or scan for an LG TV first.")
            return
        }
        ssap.connect(dev.ip, forceRepair)
    }

    fun sendTvButton(button: String) {
        val dev = _selectedDevice.value ?: run {
            log("Select an LG TV first.")
            return
        }
        if (ssap.status.value.state != SsapState.PAIRED) {
            ssap.connect(dev.ip)
            return
        }
        scope.launch {
            val ok = ssap.sendButton(button)
            if (!ok) log("TV remote key '$button' failed — try reconnecting remote")
        }
    }

    fun setSystemCaptionSize(size: String, onDone: (String) -> Unit) {
        scope.launch {
            val res = ssap.trySetSystemCaptionSize(size)
            val msg = res.getOrElse { it.message ?: "Not supported by TV firmware" }
            log(msg)
            onDone(msg)
        }
    }

    fun getCacheStats(): CacheStats = proxy.getCacheStats()

    fun clearDiskCache() {
        proxy.clearCache()
        log("Cleared disk cache")
    }

    fun maybeAutoRenewDevSession() {
        if (!settings.devModeAutoRenew) return
        val tok = MediaUtils.extractDevSessionToken(settings.devModeToken) ?: return
        val elapsed = System.currentTimeMillis() - settings.devModeLastRenewMs
        if (settings.devModeLastRenewMs > 0L && elapsed < 24L * 60L * 60L * 1000L) return
        renewDevModeSession(tokenOverride = tok, force = false)
    }

    private fun callDevModeApi(action: String, tok: String): JsonObject {
        val req = Request.Builder()
            .url("https://developer.lge.com/secure/$action?sessionToken=$tok")
            .get()
            .build()
        return devHttp.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}: ${body.take(120)}")
            val parsed = JsonParser.parseString(body.trim())
            if (!parsed.isJsonObject) throw RuntimeException("Invalid JSON response from LG server")
            parsed.asJsonObject
        }
    }

    fun renewDevModeSession(
        tokenOverride: String? = null,
        force: Boolean = true,
        onDone: ((Boolean, String) -> Unit)? = null,
    ) {
        val tok = MediaUtils.extractDevSessionToken(tokenOverride ?: settings.devModeToken)
        if (tok == null) {
            val msg = "Invalid or empty LG Developer Mode session token (alphanumeric only)."
            if (force) log(msg)
            onDone?.invoke(false, msg)
            return
        }
        scope.launch {
            devRenewMutex.withLock {
                if (!force) {
                    if (!settings.devModeAutoRenew) {
                        onDone?.invoke(false, "Auto-renew disabled")
                        return@withLock
                    }
                    val elapsed = System.currentTimeMillis() - settings.devModeLastRenewMs
                    if (settings.devModeLastRenewMs > 0L && elapsed < 24L * 60L * 60L * 1000L) {
                        onDone?.invoke(true, "Already renewed within last 24h")
                        return@withLock
                    }
                }
                settings.devModeToken = tok
                saveState()
                val outcome = runCatching {
                    val obj = callDevModeApi("ResetDevModeSession.dev", tok)
                    if (!obj.get("result")?.asString.equals("success", ignoreCase = true)) {
                        val err = obj.get("errorMsg")?.asString ?: obj.get("message")?.asString ?: obj.toString().take(120)
                        throw RuntimeException("LG server rejected renewal: $err")
                    }
                    val rem = queryDevSessionRemaining(tok)
                    if (rem != null) "LG Dev Mode renewed • Server timer: $rem" else "LG Dev Mode session renewed"
                }
                if (outcome.isSuccess) {
                    settings.devModeLastRenewMs = System.currentTimeMillis()
                    saveState()
                    val okMsg = outcome.getOrThrow()
                    log(okMsg)
                    onDone?.invoke(true, okMsg)
                } else {
                    val errMsg = "Dev Mode renewal failed: ${outcome.exceptionOrNull()?.message}"
                    log(errMsg)
                    onDone?.invoke(false, errMsg)
                }
            }
        }
    }

    private fun queryDevSessionRemaining(tok: String): String? = runCatching {
        val obj = callDevModeApi("CheckDevModeSession.dev", tok)
        if (obj.get("result")?.asString.equals("success", ignoreCase = true)) {
            obj.get("errorMsg")?.asString?.takeIf { it.isNotBlank() }
        } else {
            null
        }
    }.getOrNull()

    fun checkDevModeSession(tokenOverride: String? = null, onDone: (Boolean, String) -> Unit) {
        val tok = MediaUtils.extractDevSessionToken(tokenOverride ?: settings.devModeToken)
            ?: return onDone(false, "Enter a valid Dev Mode token first.")
        scope.launch {
            val rem = queryDevSessionRemaining(tok)
            if (rem != null) onDone(true, "Server timer remaining: $rem")
            else onDone(false, "Could not query LG server timer (check internet or token)")
        }
    }

    fun syncTvDevModeApp(onDone: (String) -> Unit) = launchViaSsap(onDone) {
        val params = JsonObject().apply { addProperty("extend", true) }
        ssap.launchApp("com.palmdts.devmode", params).map { "Sent extend launch to TV Developer Mode app" }
    }

    fun updateSettings(patch: AppSettings.() -> Unit) {
        val oldMode = settings.playerMode
        val oldToken = settings.devModeToken
        settings.patch()
        val normMode = if (settings.playerMode.equals("KODI", ignoreCase = true)) "KODI" else "DLNA"
        val cleanTok = MediaUtils.extractDevSessionToken(settings.devModeToken) ?: settings.devModeToken.trim()
        val modeChanged = normMode != oldMode
        val tokenChanged = cleanTok.isNotEmpty() && cleanTok != oldToken

        settings.connections = settings.connections.coerceIn(1, 16)
        settings.chunkMb = settings.chunkMb.coerceIn(0.25f, 32.0f)
        settings.cacheMaxGb = if (settings.cacheMaxGb <= 0f) 0f else settings.cacheMaxGb.coerceIn(0.5f, 100.0f)
        settings.cacheAutoCleanDays = settings.cacheAutoCleanDays.coerceAtLeast(0)
        settings.readAheadMb = settings.readAheadMb.coerceIn(32, 4096)
        settings.playerMode = normMode
        settings.kodiPort = settings.kodiPort.coerceIn(1, 65535)
        settings.kodiUser = settings.kodiUser.trim().ifEmpty { "kodi" }
        settings.devModeToken = cleanTok
        if (tokenChanged) settings.devModeLastRenewMs = 0L
        settings.schemaVersion = 5

        _playerMode.value = normMode
        proxy.setConcurrency(settings.connections, (settings.chunkMb * 1024 * 1024).toInt())
        proxy.configureCache(settings.cacheMaxGb, settings.cacheAutoCleanDays, settings.readAheadMb)
        playbackController?.autoplay = settings.autoplay
        if (modeChanged) {
            _kodiTracks.value = null
            _selectedDevice.value?.let { rebuildPlaybackController(it, stopPrevious = true) }
        }
        saveState()
        if (tokenChanged && settings.devModeAutoRenew) maybeAutoRenewDevSession()

        val capLabel = if (settings.cacheMaxGb <= 0f) "OFF" else "${settings.cacheMaxGb} GB"
        val cleanLabel = if (settings.cacheAutoCleanDays <= 0) "never" else "${settings.cacheAutoCleanDays}d"
        log("Updated: $normMode, ${settings.connections} conns, ${settings.chunkMb} MB chunks, ${settings.readAheadMb} MB ahead, cache $capLabel (auto-clean: $cleanLabel)")
    }

    private fun syncPlaylistsToDms() {
        val groups = _playlists.value.map { PlaylistGroup(it.plId, it.title, it.episodes) }
        dms.updatePlaylists(groups, _playingPlId.value ?: _viewPlId.value)
        gena.notifyAllSubscribers()
    }

    private fun loadState() {
        try {
            if (!configFile.isFile) return
            val state = gson.fromJson(configFile.readText(Charsets.UTF_8), PersistedState::class.java) ?: return
            settings = state.settings
            @Suppress("USELESS_ELVIS")
            val rawMode = settings.playerMode ?: "DLNA"
            settings.playerMode = if (rawMode.equals("KODI", ignoreCase = true)) "KODI" else "DLNA"
            if (settings.kodiPort <= 0) settings.kodiPort = 8080
            if ((settings.kodiUser as String?) == null) settings.kodiUser = "kodi"
            if ((settings.kodiPass as String?) == null) settings.kodiPass = ""
            if ((settings.devModeToken as String?) == null) settings.devModeToken = ""
            if ((settings.googleAccounts as List<GoogleDriveAccount>?) == null) settings.googleAccounts = mutableListOf()
            if (settings.activeDriveAccountId.isNullOrBlank() && settings.googleAccounts.isNotEmpty()) {
                settings.activeDriveAccountId = settings.googleAccounts.first().id
            }
            _driveAccounts.value = settings.googleAccounts.toList()
            _activeDriveAccountId.value = settings.activeDriveAccountId
            if (settings.schemaVersion < 5) {
                if (settings.cacheMaxGb <= 0f) settings.cacheMaxGb = 10.0f
                if (settings.cacheAutoCleanDays <= 0) settings.cacheAutoCleanDays = 7
                if (settings.readAheadMb <= 0) settings.readAheadMb = 384
                if (settings.schemaVersion < 4) settings.devModeAutoRenew = true
                settings.schemaVersion = 5
                saveState()
            }
            if (state.playlists.isNotEmpty()) {
                val restored = state.playlists.mapIndexed { i, t ->
                    PlaylistTab(i + 1, t.title, t.uriString, t.episodes.toMutableList())
                }
                nextPlId = restored.size + 1
                _playlists.value = restored
                val tabIdx = settings.lastPlIndex.coerceIn(0, restored.lastIndex)
                val targetTab = restored[tabIdx]
                _viewPlId.value = targetTab.plId
                if (targetTab.episodes.isNotEmpty()) {
                    val epIdx = settings.lastEpIndex.coerceIn(0, targetTab.episodes.lastIndex)
                    val ep = targetTab.episodes[epIdx]
                    val saved = settings.positions[ep.url]
                    val rel = saved?.relSec ?: 0
                    val dur = saved?.durSec ?: 0
                    _playingPlId.value = targetTab.plId
                    _playback.value = PlaybackSnapshot(
                        state = "STOPPED",
                        status = "OK",
                        relSec = rel,
                        durSec = dur,
                        relTime = MediaUtils.formatHms(rel),
                        duration = MediaUtils.formatHms(dur),
                        currentIdx = epIdx,
                        plId = targetTab.plId,
                    )
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun saveState() {
        try {
            val tabs = _playlists.value
                .filter { it.episodes.isNotEmpty() || it.uriString != null || _playlists.value.size == 1 }
                .map { PersistedTab(it.title, it.uriString, it.episodes.toList()) }
            configFile.writeText(gson.toJson(PersistedState(settings, tabs)), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    companion object {
        @Volatile
        private var instance: CastRepository? = null

        fun get(context: Context): CastRepository =
            instance ?: synchronized(this) {
                instance ?: CastRepository(context.applicationContext).also { instance = it }
            }
    }
}
