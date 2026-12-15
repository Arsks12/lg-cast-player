package com.lgcast.player

import android.net.Uri
import android.util.Base64
import com.google.gson.JsonParser
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class DriveSection { MY_DRIVE, SHARED_DRIVES, SHARED_WITH_ME }

data class DriveListPage(
    val items: List<DriveItem>,
    val nextPageToken: String? = null,
)

class GoogleDriveClient {
    companion object {
        const val DRIVE_SCOPE = "https://www.googleapis.com/auth/drive.readonly"
        const val FOLDER_MIME = "application/vnd.google-apps.folder"
        const val SHORTCUT_MIME = "application/vnd.google-apps.shortcut"
        const val GOOGLE_APPS_PREFIX = "application/vnd.google-apps."

        fun buildGDriveUrl(accountId: String, fileId: String, fileName: String): String {
            val clean = fileName.replace(Regex("[\\r\\n/]+"), " ").trim().ifEmpty { fileId }
            return "gdrive://$accountId/$fileId/${Uri.encode(clean)}"
        }

        fun parseGDriveUrl(url: String): Pair<String, String>? {
            if (!url.startsWith("gdrive://", ignoreCase = true)) return null
            val parts = url.removePrefix("gdrive://").split("/", limit = 3)
            if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank()) return null
            return parts[0] to parts[1]
        }

        fun mediaDownloadUrl(fileId: String): String =
            "https://www.googleapis.com/drive/v3/files/$fileId?alt=media&supportsAllDrives=true"

        fun parseCredentialsJson(raw: String): Result<OAuthClientCreds> = runCatching {
            val trimmed = raw.trim()
            val el = JsonParser.parseString(trimmed)
            require(el.isJsonObject) { "Invalid JSON format" }
            val root = el.asJsonObject
            val installed = root.getAsJsonObject("installed")
            val web = root.getAsJsonObject("web")
            val node = installed ?: web ?: root
            val cid = node.get("client_id")?.asString?.trim().orEmpty()
            require(cid.isNotBlank()) { "Missing 'client_id' in credentials JSON" }
            val secret = node.get("client_secret")?.asString?.trim().orEmpty()
            val authUri = node.get("auth_uri")?.asString?.trim()?.takeIf { it.isNotBlank() }
                ?: "https://accounts.google.com/o/oauth2/v2/auth"
            val tokenUri = node.get("token_uri")?.asString?.trim()?.takeIf { it.isNotBlank() }
                ?: "https://oauth2.googleapis.com/token"
            OAuthClientCreds(cid, secret, authUri, tokenUri, isWebClient = (installed == null && web != null))
        }
    }

    private val http = OkHttpClient.Builder()
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    private val refreshLocks = ConcurrentHashMap<String, Mutex>()

    fun runLoopbackOAuth(creds: OAuthClientCreds, openBrowser: (String) -> Unit): Result<GoogleDriveAccount> = runCatching {
        val verifierBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val codeVerifier = Base64.encodeToString(verifierBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val challengeBytes = MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.US_ASCII))
        val codeChallenge = Base64.encodeToString(challengeBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val state = UUID.randomUUID().toString().replace("-", "")

        ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).use { ss ->
            ss.soTimeout = 180_000
            val redirectUri = "http://127.0.0.1:${ss.localPort}"
            val authUrl = Uri.parse(creds.authUri).buildUpon()
                .appendQueryParameter("client_id", creds.clientId)
                .appendQueryParameter("redirect_uri", redirectUri)
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("scope", DRIVE_SCOPE)
                .appendQueryParameter("access_type", "offline")
                .appendQueryParameter("prompt", "consent")
                .appendQueryParameter("code_challenge", codeChallenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("state", state)
                .build()
                .toString()

            openBrowser(authUrl)

            var authCode: String? = null
            var authError: String? = null
            val deadline = System.currentTimeMillis() + 180_000L

            while (System.currentTimeMillis() < deadline && authCode == null && authError == null) {
                ss.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
                    val reqLine = reader.readLine().orEmpty()
                    val path = reqLine.split(" ").getOrNull(1).orEmpty()
                    if (path.isEmpty() || path.startsWith("/favicon.ico")) {
                        sock.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    } else {
                        val query = path.substringAfter("?", "")
                        val params = parseQueryParams(query)
                        if (params.containsKey("error")) {
                            authError = params["error"] ?: "Authorization denied"
                        } else if (params.containsKey("code")) {
                            if (params["state"] != state) {
                                authError = "OAuth state mismatch"
                            } else {
                                authCode = params["code"]
                            }
                        }
                        val ok = authCode != null
                        val html = oauthResultHtml(ok, authError)
                        val bodyBytes = html.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bodyBytes.size}\r\nConnection: close\r\n\r\n"
                        sock.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.US_ASCII))
                            write(bodyBytes)
                            flush()
                        }
                    }
                }
            }

            if (authError != null) throw RuntimeException("Google OAuth failed: $authError")
            val code = authCode ?: throw RuntimeException("Timed out waiting for Google sign-in callback")

            val formB = FormBody.Builder()
                .add("code", code)
                .add("client_id", creds.clientId)
                .add("redirect_uri", redirectUri)
                .add("grant_type", "authorization_code")
                .add("code_verifier", codeVerifier)
            if (creds.clientSecret.isNotBlank()) formB.add("client_secret", creds.clientSecret)

            val tokReq = Request.Builder().url(creds.tokenUri).post(formB.build()).build()
            val tokObj = http.newCall(tokReq).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                val obj = runCatching { JsonParser.parseString(txt).asJsonObject }.getOrNull()
                if (!r.isSuccessful || obj == null) {
                    val err = obj?.get("error_description")?.asString ?: obj?.get("error")?.asString ?: "HTTP ${r.code}"
                    throw RuntimeException("Token exchange failed: $err")
                }
                obj
            }

            val accessTok = tokObj.get("access_token")?.asString.orEmpty()
            val refreshTok = tokObj.get("refresh_token")?.asString.orEmpty()
            val expiresIn = tokObj.get("expires_in")?.asLong ?: 3600L
            require(accessTok.isNotBlank() && refreshTok.isNotBlank()) {
                "Google did not return a refresh_token. Ensure prompt=consent and retry."
            }

            val (email, dispName) = fetchUserProfile(accessTok)
            GoogleDriveAccount(
                id = UUID.randomUUID().toString(),
                email = email,
                displayName = dispName.ifBlank { email.ifBlank { "Google Drive" } },
                clientId = creds.clientId,
                clientSecret = creds.clientSecret,
                refreshToken = refreshTok,
                accessToken = accessTok,
                tokenExpiresAtMs = System.currentTimeMillis() + expiresIn * 1000L,
            )
        }
    }

    suspend fun getValidAccessToken(
        account: GoogleDriveAccount,
        forceRefresh: Boolean = false,
        onTokenUpdated: (GoogleDriveAccount) -> Unit = {},
    ): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh && account.accessToken.isNotBlank() && now < account.tokenExpiresAtMs - 120_000L) {
            return account.accessToken
        }
        val mutex = refreshLocks.getOrPut(account.id) { Mutex() }
        return mutex.withLock {
            val tNow = System.currentTimeMillis()
            if (!forceRefresh && account.accessToken.isNotBlank() && tNow < account.tokenExpiresAtMs - 120_000L) {
                return@withLock account.accessToken
            }
            val formB = FormBody.Builder()
                .add("client_id", account.clientId)
                .add("refresh_token", account.refreshToken)
                .add("grant_type", "refresh_token")
            if (account.clientSecret.isNotBlank()) formB.add("client_secret", account.clientSecret)

            val req = Request.Builder().url("https://oauth2.googleapis.com/token").post(formB.build()).build()
            http.newCall(req).execute().use { r ->
                val txt = r.body?.string().orEmpty()
                val obj = runCatching { JsonParser.parseString(txt).asJsonObject }.getOrNull()
                if (!r.isSuccessful || obj == null) {
                    val err = obj?.get("error_description")?.asString ?: obj?.get("error")?.asString ?: "HTTP ${r.code}"
                    throw RuntimeException("Google token refresh failed: $err")
                }
                val newTok = obj.get("access_token")?.asString.orEmpty()
                val expiresIn = obj.get("expires_in")?.asLong ?: 3600L
                require(newTok.isNotBlank()) { "Empty access_token from Google refresh" }
                account.accessToken = newTok
                account.tokenExpiresAtMs = System.currentTimeMillis() + expiresIn * 1000L
                onTokenUpdated(account)
                newTok
            }
        }
    }

    private fun fetchUserProfile(accessToken: String): Pair<String, String> = runCatching {
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/about?fields=user(emailAddress,displayName)&supportsAllDrives=true")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        http.newCall(req).execute().use { r ->
            val obj = JsonParser.parseString(r.body?.string().orEmpty()).asJsonObject.getAsJsonObject("user")
            val email = obj?.get("emailAddress")?.asString.orEmpty()
            val name = obj?.get("displayName")?.asString.orEmpty()
            email to name
        }
    }.getOrDefault("" to "")

    private suspend fun driveApiGet(
        account: GoogleDriveAccount,
        url: String,
        onTokenUpdated: (GoogleDriveAccount) -> Unit,
    ): String {
        for (attempt in 0..1) {
            val tok = getValidAccessToken(account, forceRefresh = attempt > 0, onTokenUpdated = onTokenUpdated)
            val req = Request.Builder().url(url).header("Authorization", "Bearer $tok").get().build()
            http.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                if (resp.code == 401 && attempt == 0) return@use
                if (!resp.isSuccessful) {
                    val msg = runCatching {
                        JsonParser.parseString(txt).asJsonObject.getAsJsonObject("error")?.get("message")?.asString
                    }.getOrNull() ?: "HTTP ${resp.code}"
                    throw RuntimeException("Google Drive API: $msg")
                }
                return txt
            }
        }
        throw RuntimeException("Google Drive authorization failed")
    }

    suspend fun getFileMeta(
        account: GoogleDriveAccount,
        fileId: String,
        onTokenUpdated: (GoogleDriveAccount) -> Unit,
    ): DriveItem {
        val url = "https://www.googleapis.com/drive/v3/files/$fileId?fields=id,name,mimeType,size&supportsAllDrives=true"
        val txt = driveApiGet(account, url, onTokenUpdated)
        val obj = JsonParser.parseString(txt).asJsonObject
        val name = obj.get("name")?.asString ?: fileId
        val mime = obj.get("mimeType")?.asString ?: "video/x-matroska"
        val size = obj.get("size")?.asString?.toLongOrNull()
        return DriveItem(id = obj.get("id")?.asString ?: fileId, name = name, mimeType = mime, size = size, isDir = mime == FOLDER_MIME)
    }

    suspend fun listSharedDrives(
        account: GoogleDriveAccount,
        onTokenUpdated: (GoogleDriveAccount) -> Unit,
    ): List<DriveItem> {
        val url = "https://www.googleapis.com/drive/v3/drives?pageSize=100&fields=drives(id,name)"
        val txt = driveApiGet(account, url, onTokenUpdated)
        val arr = JsonParser.parseString(txt).asJsonObject.getAsJsonArray("drives") ?: return emptyList()
        return arr.mapNotNull { el ->
            val o = el.asJsonObject
            val id = o.get("id")?.asString ?: return@mapNotNull null
            val name = o.get("name")?.asString ?: id
            DriveItem(id = id, name = name, mimeType = FOLDER_MIME, isDir = true, driveId = id, isSharedDrive = true)
        }.sortedBy { it.name.lowercase(Locale.US) }
    }

    suspend fun listFiles(
        account: GoogleDriveAccount,
        section: DriveSection,
        folderId: String? = null,
        driveId: String? = null,
        searchQuery: String? = null,
        pageToken: String? = null,
        onTokenUpdated: (GoogleDriveAccount) -> Unit,
    ): DriveListPage {
        val cleanSearch = searchQuery?.trim().orEmpty()
        if (cleanSearch.isEmpty() && section == DriveSection.SHARED_DRIVES && folderId == null) {
            return DriveListPage(listSharedDrives(account, onTokenUpdated))
        }

        val query = when {
            cleanSearch.isNotEmpty() -> {
                val esc = cleanSearch.replace("\\", "\\\\").replace("'", "\\'")
                "name contains '$esc' and trashed = false"
            }
            section == DriveSection.SHARED_WITH_ME && folderId == null -> "sharedWithMe = true and trashed = false"
            else -> {
                val parent = folderId ?: "root"
                "'$parent' in parents and trashed = false"
            }
        }

        val u = Uri.parse("https://www.googleapis.com/drive/v3/files").buildUpon()
            .appendQueryParameter("q", query)
            .appendQueryParameter("pageSize", "200")
            .appendQueryParameter("orderBy", "folder,name_natural")
            .appendQueryParameter("fields", "nextPageToken,files(id,name,mimeType,size,driveId,shortcutDetails)")
            .appendQueryParameter("supportsAllDrives", "true")
            .appendQueryParameter("includeItemsFromAllDrives", "true")
        if (!driveId.isNullOrBlank() && cleanSearch.isEmpty()) {
            u.appendQueryParameter("corpora", "drive")
            u.appendQueryParameter("driveId", driveId)
        } else {
            u.appendQueryParameter("corpora", "allDrives")
        }
        if (!pageToken.isNullOrBlank()) u.appendQueryParameter("pageToken", pageToken)

        val txt = driveApiGet(account, u.build().toString(), onTokenUpdated)
        val obj = JsonParser.parseString(txt).asJsonObject
        val nextTok = obj.get("nextPageToken")?.asString?.takeIf { it.isNotBlank() }
        val files = obj.getAsJsonArray("files") ?: return DriveListPage(emptyList(), nextTok)

        val items = mutableListOf<DriveItem>()
        for (el in files) {
            val f = el.asJsonObject
            var id = f.get("id")?.asString ?: continue
            val name = f.get("name")?.asString ?: id
            var mime = f.get("mimeType")?.asString.orEmpty()
            if (mime == SHORTCUT_MIME) {
                val sc = f.getAsJsonObject("shortcutDetails")
                val targetId = sc?.get("targetId")?.asString
                val targetMime = sc?.get("targetMimeType")?.asString
                if (!targetId.isNullOrBlank() && !targetMime.isNullOrBlank()) {
                    id = targetId
                    mime = targetMime
                }
            }
            val isDir = mime == FOLDER_MIME
            if (!isDir) {
                if (mime.startsWith(GOOGLE_APPS_PREFIX)) continue
                if (!MediaUtils.isVideoFile(name, mime)) continue
            }
            val size = f.get("size")?.asString?.toLongOrNull()
            val dId = f.get("driveId")?.asString ?: driveId
            items += DriveItem(id = id, name = name, mimeType = mime, size = size, isDir = isDir, driveId = dId)
        }
        val sorted = items.sortedWith(compareBy<DriveItem>({ !it.isDir }, { it.name.lowercase(Locale.US) }))
        return DriveListPage(sorted, nextTok)
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        return query.split("&").mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) null
            else runCatching {
                URLDecoder.decode(pair.substring(0, eq), "UTF-8") to URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            }.getOrNull()
        }.toMap()
    }

    private fun oauthResultHtml(ok: Boolean, error: String?): String {
        val title = if (ok) "Google Drive Connected" else "Authorization Failed"
        val msg = if (ok) "Sign-in succeeded. Returning to LG Cast Player..." else "Error: ${error ?: "Denied"}"
        val refreshTag = if (ok) """<meta http-equiv="refresh" content="0;url=lgcast://oauth-done">""" else ""
        return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">$refreshTag
            <style>body{background:#0B0E14;color:#F8FAFC;font-family:sans-serif;display:flex;align-items:center;justify-content:center;min-height:100vh;margin:0;padding:24px;text-align:center}
            .card{background:#121722;border:1px solid #273248;border-radius:18px;padding:28px;max-width:380px}
            a{display:inline-block;margin-top:18px;padding:12px 20px;background:#E11D48;color:#fff;text-decoration:none;border-radius:12px;font-weight:bold}</style>
            </head><body><div class="card"><h2>$title</h2><p>$msg</p><a href="lgcast://oauth-done">Open LG Cast Player</a></div></body></html>"""
    }
}
