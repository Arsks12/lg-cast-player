package com.lgcast.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale

data class Episode(
    val index: Int,
    val title: String,
    val url: String,
    val ext: String,
    val mimeType: String,
) {
    val isLocal: Boolean
        get() = url.startsWith("content://") || url.startsWith("file://") || url.startsWith("/")
}

data class PlaylistTab(
    val plId: Int,
    var title: String,
    var uriString: String? = null,
    val episodes: MutableList<Episode> = mutableListOf(),
)

data class UpstreamInfo(
    val finalUrl: String,
    val size: Long?,
    val acceptRanges: Boolean,
    val filename: String?,
    val contentType: String?,
)

data class DlnaDevice(
    val ip: String,
    val friendlyName: String,
    val manufacturer: String,
    val location: String,
    val avTransportUrl: String,
    val renderingControlUrl: String?,
)

data class PlaybackSnapshot(
    val state: String = "STOPPED",
    val status: String = "OK",
    val relSec: Int = 0,
    val durSec: Int = 0,
    val relTime: String = "00:00:00",
    val duration: String = "00:00:00",
    val currentIdx: Int = 0,
    val plId: Int? = null,
    val isBuffering: Boolean = false,
)

data class SavedPosition(
    val relSec: Int = 0,
    val durSec: Int = 0,
    val updatedAt: Long = 0L,
)

data class AppSettings(
    var schemaVersion: Int = 4,
    var connections: Int = 6,
    var chunkMb: Float = 2.0f,
    var autoplay: Boolean = true,
    var cacheMaxGb: Float = 10.0f,
    var cacheAutoCleanDays: Int = 7,
    var readAheadMb: Int = 384,
    var playerMode: String = "DLNA", // "DLNA" or "KODI"
    var kodiPort: Int = 8080,
    var kodiUser: String = "kodi",
    var kodiPass: String = "",
    var devModeToken: String = "",
    var devModeAutoRenew: Boolean = true,
    var devModeLastRenewMs: Long = 0L,
    var lastTvIp: String? = null,
    var lastPlIndex: Int = 0,
    var lastEpIndex: Int = 0,
    var positions: MutableMap<String, SavedPosition> = mutableMapOf(),
    var recentPlaylists: MutableList<RecentItem> = mutableListOf(),
    var googleAccounts: MutableList<GoogleDriveAccount> = mutableListOf(),
    var activeDriveAccountId: String? = null,
)

data class GoogleDriveAccount(
    val id: String,
    val email: String,
    val displayName: String,
    val clientId: String,
    val clientSecret: String = "",
    val refreshToken: String,
    var accessToken: String = "",
    var tokenExpiresAtMs: Long = 0L,
)

data class OAuthClientCreds(
    val clientId: String,
    val clientSecret: String = "",
    val authUri: String = "https://accounts.google.com/o/oauth2/v2/auth",
    val tokenUri: String = "https://oauth2.googleapis.com/token",
    val isWebClient: Boolean = false,
)

data class DriveItem(
    val id: String,
    val name: String,
    val mimeType: String,
    val size: Long? = null,
    val isDir: Boolean = false,
    val driveId: String? = null,
    val isSharedDrive: Boolean = false,
)

data class KodiAudioTrack(
    val index: Int,
    val name: String,
    val language: String,
    val codec: String,
    val channels: Int,
) {
    fun displayLabel(): String {
        val parts = mutableListOf<String>()
        if (name.isNotBlank()) parts += name else parts += "Track ${index + 1}"
        if (language.isNotBlank() && !name.contains(language, ignoreCase = true)) parts += "[${language.uppercase()}]"
        val meta = buildString {
            if (codec.isNotBlank()) append(codec.uppercase())
            if (channels > 0) {
                if (isNotEmpty()) append(" ")
                append("${channels}ch")
            }
        }
        if (meta.isNotBlank()) parts += "($meta)"
        return parts.joinToString(" ")
    }
}

data class KodiSubtitleTrack(
    val index: Int,
    val name: String,
    val language: String,
    val isForced: Boolean,
    val isDefault: Boolean,
) {
    fun displayLabel(): String {
        val parts = mutableListOf<String>()
        if (name.isNotBlank()) parts += name else parts += "Subtitle ${index + 1}"
        if (language.isNotBlank() && !name.contains(language, ignoreCase = true)) parts += "[${language.uppercase()}]"
        if (isForced) parts += "(Forced)"
        return parts.joinToString(" ")
    }
}

data class KodiTrackState(
    val audioTracks: List<KodiAudioTrack>,
    val activeAudioIdx: Int,
    val subtitleTracks: List<KodiSubtitleTrack>,
    val activeSubIdx: Int,
    val subtitleEnabled: Boolean,
)

data class RecentItem(
    val title: String,
    val uri: String,
)

object MediaUtils {
    const val USER_AGENT = "Mozilla/5.0"
    const val DLNA_FLAGS = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"

    fun namedProxyUrl(baseUrl: String, ep: Episode, plId: Int): String {
        val raw = ep.title.replace(Regex("[\\\\/:*?\"<>|\\r\\n]+"), " ").trim().ifEmpty { "Episode ${ep.index}" }
        val file = if (raw.endsWith(ep.ext, ignoreCase = true)) raw else "$raw${ep.ext}"
        val encoded = java.net.URLEncoder.encode(file, "UTF-8").replace("+", "%20")
        return "$baseUrl/pl/$plId/ep/${ep.index}/$encoded"
    }

    val MIME_BY_EXT = mapOf(
        ".mkv" to "video/x-matroska",
        ".mp4" to "video/mp4",
        ".m4v" to "video/mp4",
        ".mov" to "video/mp4",
        ".webm" to "video/webm",
        ".avi" to "video/x-msvideo",
        ".ts" to "video/mp2ts",
        ".m2ts" to "video/mp2ts",
        ".m3u8" to "application/vnd.apple.mpegurl",
    )

    fun isVideoFile(name: String, mimeType: String? = null): Boolean {
        val lower = name.lowercase(Locale.US)
        if (MIME_BY_EXT.keys.any { it != ".m3u8" && lower.endsWith(it) }) return true
        val m = mimeType?.lowercase(Locale.US).orEmpty()
        return m.startsWith("video/")
    }

    fun isLoopbackHost(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase(Locale.US) }.getOrNull().orEmpty()
        return host == "127.0.0.1" || host == "localhost" || host == "::1"
    }

    fun extractUrlTitle(url: String, contentDispFilename: String? = null): String {
        val rawName = contentDispFilename?.takeIf { it.isNotBlank() } ?: run {
            val pathSeg = runCatching { Uri.decode(Uri.parse(url).lastPathSegment ?: "") }.getOrNull().orEmpty()
            pathSeg
        }
        return rawName.substringBeforeLast('.').trim().ifBlank { "Network Stream" }
    }

    fun detectExtAndMime(
        url: String,
        filename: String? = null,
        contentType: String? = null,
    ): Pair<String, String> {
        val urlPath = try {
            Uri.parse(url).path.orEmpty()
        } catch (_: Exception) {
            url
        }
        for (cand in listOfNotNull(filename, urlPath)) {
            val lower = cand.lowercase(Locale.US)
            for ((ext, mime) in MIME_BY_EXT) {
                if (lower.endsWith(ext)) return ext to mime
            }
        }
        if (!contentType.isNullOrBlank()) {
            val ct = contentType.substringBefore(";").trim().lowercase(Locale.US)
            when (ct) {
                "video/mp4", "application/mp4" -> return ".mp4" to "video/mp4"
                "video/matroska", "video/x-matroska" -> return ".mkv" to "video/x-matroska"
                "video/mp2t", "video/mp2ts" -> return ".ts" to "video/mp2ts"
                "video/webm" -> return ".webm" to "video/webm"
            }
        }
        return ".mkv" to "video/x-matroska"
    }

    fun parseM3u(stream: InputStream): List<Episode> {
        val episodes = mutableListOf<Episode>()
        var pendingTitle: String? = null
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            reader.forEachLine { raw ->
                val line = raw.trim().trimStart('\uFEFF')
                if (line.isEmpty()) return@forEachLine
                if (line.startsWith("#EXTINF")) {
                    val comma = line.indexOf(',')
                    if (comma >= 0) pendingTitle = line.substring(comma + 1).trim()
                    return@forEachLine
                }
                if (line.startsWith("#")) return@forEachLine

                val (ext, mime) = detectExtAndMime(line)
                val idx = episodes.size + 1
                val title = pendingTitle?.takeIf { it.isNotEmpty() } ?: "Episode $idx"
                episodes.add(Episode(idx, title, line, ext, mime))
                pendingTitle = null
            }
        }
        return episodes
    }

    fun formatM3u(episodes: List<Episode>): String {
        val sb = StringBuilder("#EXTM3U\n")
        for (ep in episodes) {
            sb.append("#EXTINF:-1,").append(ep.title).append('\n')
            sb.append(ep.url).append('\n')
        }
        return sb.toString()
    }

    fun parseHms(hms: String?): Int {
        if (hms.isNullOrBlank() || hms == "NOT_IMPLEMENTED") return 0
        val parts = hms.split(":")
        if (parts.size != 3) return 0
        return try {
            parts[0].toInt() * 3600 + parts[1].toInt() * 60 + parts[2].toDouble().toInt()
        } catch (_: Exception) {
            0
        }
    }

    fun formatHms(seconds: Int): String {
        val s = maxOf(0, seconds)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, sec)
    }

    fun parseSeekTarget(text: String): String? {
        val t = text.trim()
        if (t.matches(Regex("\\d+"))) return formatHms(t.toInt())
        val parts = t.split(":")
        if (parts.size == 2 && parts.all { it.all(Char::isDigit) && it.isNotEmpty() }) {
            return formatHms(parts[0].toInt() * 60 + parts[1].toInt())
        }
        if (parts.size == 3 && parts.all { it.all(Char::isDigit) && it.isNotEmpty() }) {
            return String.format(Locale.US, "%02d:%02d:%02d", parts[0].toInt(), parts[1].toInt(), parts[2].toInt())
        }
        return null
    }

    fun xmlEscape(s: String): String = buildString(s.length) {
        for (ch in s) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    fun queryDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "content") {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return c.getString(idx)
                    }
                }
            } catch (_: Exception) {
            }
        }
        return uri.lastPathSegment
    }

    fun queryFileSize(context: Context, uri: Uri): Long? {
        if (uri.scheme == "content") {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val idx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (idx >= 0 && !c.isNull(idx)) return c.getLong(idx)
                    }
                }
            } catch (_: Exception) {
            }
            try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) return afd.length
                }
            } catch (_: Exception) {
            }
        } else if (uri.scheme == "file" || uri.scheme == null) {
            val f = java.io.File(uri.path ?: uri.toString())
            if (f.isFile) return f.length()
        }
        return null
    }

    fun extractDevSessionToken(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        Regex("(?:sessionToken|SESSION_TOKEN)[=:]\\s*['\"]?([0-9a-zA-Z]+)").find(trimmed)?.let {
            return it.groupValues[1]
        }
        return trimmed.takeIf { Regex("^[0-9a-zA-Z]+$").matches(it) }
    }
}
