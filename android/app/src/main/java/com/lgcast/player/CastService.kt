package com.lgcast.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class CastService : Service() {
    companion object {
        const val CHANNEL_ID = "lg_cast_playback"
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

        val initial = buildNotification("LG Cast Player", "WakeLock held • DLNA Server ready", isPlaying = false)
        startForegroundCompat(initial)

        notifJob = scope.launch {
            combine(repo.playback, repo.playingPlId, repo.playlists, repo.selectedDevice, repo.serverAddress) { snap, plId, tabs, dev, addr ->
                val tab = tabs.firstOrNull { it.plId == plId }
                val ep = tab?.episodes?.getOrNull(snap.currentIdx)
                val title = ep?.title ?: (dev?.friendlyName ?: "LG Cast Player")
                val playing = snap.state in listOf("PLAYING", "LG_TRANSITIONING")
                val sub = if (ep != null) {
                    "${tab.title} • ${ep.index}/${tab.episodes.size} • ${snap.relTime} / ${snap.duration}"
                } else {
                    "WakeLock held • DLNA: $addr"
                }
                Triple(title, sub, playing)
            }.collect { (title, sub, playing) ->
                if (!exitingByUser) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification(title, sub, playing))
                }
            }
        }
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
        if (cpuWakeLock?.isHeld != true) acquireKeepAliveLocks()

        when (intent?.action) {
            ACTION_PLAY_PAUSE -> repo.togglePlayPause()
            ACTION_NEXT -> repo.nextEpisode()
            ACTION_STOP -> {
                exitingByUser = true
                notifJob?.cancel()
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { repo.playbackController?.stop() }
                }
                repo.stopServer()
                releaseKeepAliveLocks()
                sendBroadcast(Intent(ACTION_APP_EXIT).setPackage(packageName))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep DLNA proxy, WakeLock, and TV monitor running when user swipes app from Recents.
        // Service only stops when user taps Stop & Exit in the notification.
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
        CastRepository.get(this).stopServer()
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
            val ch = NotificationChannel(CHANNEL_ID, "LG TV Casting (Keep Alive)", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Persistent WakeLock, DLNA streaming proxy, and TV playback controls"
                setShowBadge(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(ch)
        }
    }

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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast_play)
            .setContentTitle(title)
            .setContentText(sub)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play, if (isPlaying) "Pause" else "Play", playPauseIntent)
            .addAction(R.drawable.ic_next, "Next", nextIntent)
            .addAction(R.drawable.ic_stop, "Stop & Exit", stopIntent)
            .build()
    }
}
