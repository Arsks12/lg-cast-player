package com.lgcast.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class CastService : Service() {
    companion object {
        const val CHANNEL_ID = "lg_cast_keepalive"
        const val NOTIF_ID = 1001
        const val ACTION_START = "com.lgcast.player.START"
        const val ACTION_PLAY_PAUSE = "com.lgcast.player.PLAY_PAUSE"
        const val ACTION_NEXT = "com.lgcast.player.NEXT"
        const val ACTION_STOP = "com.lgcast.player.STOP"
        const val ACTION_APP_EXIT = "com.lgcast.player.APP_EXIT"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun ensureRunning(context: Context) {
            val intent = Intent(context, CastService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var notifJob: Job? = null
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var mediaSession: MediaSession? = null

    private var lastNotifKey: String = ""
    private var lastNotifPostMs: Long = 0L

    @Volatile
    private var exitingByUser = false

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        exitingByUser = false
        createNotificationChannel()
        acquireKeepAliveLocks()

        val repo = CastRepository.get(this)
        repo.ensureServerStarted()
        setupMediaSession(repo)
        repo.restoreLastTvIfNeeded()

        val initial = buildNotification("LG Cast Player", "WakeLock held • DLNA Server ready", isPlaying = false)
        startForegroundCompat(initial)

        notifJob = scope.launch {
            combine(repo.playback, repo.playingPlId, repo.playlists, repo.selectedDevice, repo.serverAddress) { snap, plId, tabs, dev, addr ->
                val tab = tabs.firstOrNull { it.plId == plId }
                val ep = tab?.episodes?.getOrNull(snap.currentIdx)
                val title = ep?.title ?: (dev?.friendlyName ?: "LG Cast Player")
                val playing = ep != null && snap.state == "PLAYING"
                val buffering = ep != null && (snap.isBuffering || snap.state in listOf("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING"))
                val sub = if (ep != null) {
                    "${tab.title} • ${ep.index}/${tab.episodes.size} • ${snap.relTime} / ${snap.duration}"
                } else {
                    "WakeLock held • DLNA: $addr"
                }
                val stateKey = "$title|$playing|$buffering|${ep?.index ?: -1}|${dev?.ip ?: ""}|$addr"
                listOf(title, sub, playing, buffering, snap.relSec, snap.durSec, stateKey)
            }.collect { payload ->
                if (exitingByUser) return@collect
                val title = payload[0] as String
                val sub = payload[1] as String
                val playing = payload[2] as Boolean
                val buffering = payload[3] as Boolean
                val relSec = payload[4] as Int
                val durSec = payload[5] as Int
                val stateKey = payload[6] as String

                updateMediaSessionState(title, playing, buffering, relSec, durSec)

                val now = System.currentTimeMillis()
                if (stateKey != lastNotifKey || (playing && now - lastNotifPostMs >= 20_000L)) {
                    lastNotifKey = stateKey
                    lastNotifPostMs = now
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification(title, sub, playing))
                }
            }
        }
    }

    private fun setupMediaSession(repo: CastRepository) {
        val ms = MediaSession(this, "LGCastPlayer").apply {
            setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS,
            )
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() = repo.togglePlayPause()
                override fun onPause() = repo.togglePlayPause()
                override fun onSkipToNext() = repo.nextEpisode()
                override fun onSkipToPrevious() = repo.prevEpisode()
                override fun onSeekTo(pos: Long) = repo.seekToSeconds((pos / 1000L).toInt())
                override fun onStop() = repo.stopPlayback()
            })
            isActive = true
        }
        mediaSession = ms
    }

    private fun updateMediaSessionState(
        title: String,
        playing: Boolean,
        buffering: Boolean,
        relSec: Int,
        durSec: Int,
    ) {
        val ms = mediaSession ?: return
        val pbState = when {
            buffering -> PlaybackState.STATE_BUFFERING
            playing -> PlaybackState.STATE_PLAYING
            durSec > 0 || relSec > 0 -> PlaybackState.STATE_PAUSED
            else -> PlaybackState.STATE_STOPPED
        }
        val state = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_STOP,
            )
            .setState(pbState, relSec * 1000L, if (playing) 1.0f else 0.0f)
            .build()
        ms.setPlaybackState(state)
        ms.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "LG Cast Player")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, if (durSec > 0) durSec * 1000L else -1L)
                .build(),
        )
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val repo = CastRepository.get(this)
        repo.ensureServerStarted()
        repo.restoreLastTvIfNeeded()
        repo.maybeAutoRenewDevSession()
        if (cpuWakeLock?.isHeld != true) acquireKeepAliveLocks()

        when (intent?.action) {
            ACTION_PLAY_PAUSE -> repo.togglePlayPause()
            ACTION_NEXT -> repo.nextEpisode()
            ACTION_STOP -> {
                exitingByUser = true
                notifJob?.cancel()
                repo.stopServer()
                releaseKeepAliveLocks()
                runCatching { mediaSession?.isActive = false; mediaSession?.release(); mediaSession = null }
                sendBroadcast(Intent(ACTION_APP_EXIT).setPackage(packageName))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!exitingByUser) {
            runCatching { acquireKeepAliveLocks() }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        notifJob?.cancel()
        scope.cancel()
        releaseKeepAliveLocks()
        runCatching { mediaSession?.isActive = false; mediaSession?.release(); mediaSession = null }
        if (!exitingByUser) {
            CastRepository.get(this).stopServer()
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireKeepAliveLocks() {
        try {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (cpuWakeLock == null) {
                cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LGCastPlayer::CpuWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (cpuWakeLock?.isHeld != true) {
                cpuWakeLock?.acquire()
            }
        } catch (_: Exception) {
        }
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            if (wifiLock == null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "LGCast:WifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) wifiLock?.acquire()
            if (multicastLock == null) {
                multicastLock = wm.createMulticastLock("LGCast:MulticastLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld != true) multicastLock?.acquire()
        } catch (_: Exception) {
        }
    }

    private fun releaseKeepAliveLocks() {
        runCatching { if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            runCatching { nm.deleteNotificationChannel("lg_cast_playback") }
            val ch = NotificationChannel(CHANNEL_ID, "LG TV Casting (Keep Alive)", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Persistent WakeLock, streaming proxy, and TV playback controls"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(title: String, sub: String, isPlaying: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val playPauseIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CastService::class.java).setAction(ACTION_PLAY_PAUSE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val nextIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CastService::class.java).setAction(ACTION_NEXT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, CastService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this).setPriority(Notification.PRIORITY_LOW)
        }

        builder
            .setSmallIcon(R.drawable.ic_cast_play)
            .setContentTitle(title)
            .setContentText(sub)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play),
                    if (isPlaying) "Pause" else "Play",
                    playPauseIntent,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_next),
                    "Next",
                    nextIntent,
                ).build(),
            )
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_stop),
                    "Stop & Exit",
                    stopIntent,
                ).build(),
            )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        return builder.build()
    }
}
