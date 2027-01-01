package dev.runmeet

import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

internal const val APP_VERSION = "0.4.1"
internal const val GITHUB_REPO = "yuitoTDF/RunMeet"

data class SavedServer(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val address: String,
    val adminKey: String,
    val certPin: String = ""
)

data class ServerStatus(
    val url: String,
    val title: String,
    val address: String,
    val id: String,
    val names: List<String>,
    val certPin: String
) {
    val running: Boolean get() = id.isNotBlank() && url.isNotBlank()
}

data class MeetingRecord(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val serverAddress: String,
    val invite: String,
    val startedAt: Long,
    val durationSec: Long,
    val hosted: Boolean = false
)

data class RoomPolicy(
    val hostId: String = "",
    val locked: Boolean = false,
    val muteLocked: Boolean = false,
    val hostOnlyShare: Boolean = false,
    val spotlightId: String = ""
)

data class UpdateInfo(
    val latestVersion: String,
    val releaseUrl: String
)

enum class RemoteControlRole { NONE, REQUESTING, CONTROLLING }

internal object SuiteCodec {
    fun encodeServers(list: List<SavedServer>): String = JSONArray().apply {
        list.forEach { s ->
            put(JSONObject()
                .put("id", s.id)
                .put("label", s.label)
                .put("address", s.address)
                .put("adminKey", s.adminKey)
                .put("certPin", s.certPin))
        }
    }.toString()

    fun decodeServers(raw: String): List<SavedServer> = runCatching {
        if (raw.isBlank()) return emptyList()
        val arr = JSONArray(raw)
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            SavedServer(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                label = o.optString("label"),
                address = o.optString("address"),
                adminKey = o.optString("adminKey"),
                certPin = o.optString("certPin")
            )
        }.filter { it.address.isNotBlank() && it.adminKey.isNotBlank() }
    }.getOrDefault(emptyList())

    fun encodeHistory(list: List<MeetingRecord>): String = JSONArray().apply {
        list.take(30).forEach { r ->
            put(JSONObject()
                .put("id", r.id)
                .put("title", r.title)
                .put("serverAddress", r.serverAddress)
                .put("invite", r.invite)
                .put("startedAt", r.startedAt)
                .put("durationSec", r.durationSec)
                .put("hosted", r.hosted))
        }
    }.toString()

    fun decodeHistory(raw: String): List<MeetingRecord> = runCatching {
        if (raw.isBlank()) return emptyList()
        val arr = JSONArray(raw)
        List(arr.length()) { i ->
            val o = arr.getJSONObject(i)
            MeetingRecord(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                title = o.optString("title"),
                serverAddress = o.optString("serverAddress"),
                invite = o.optString("invite"),
                startedAt = o.optLong("startedAt"),
                durationSec = o.optLong("durationSec"),
                hosted = o.optBoolean("hosted")
            )
        }.filter { it.title.isNotBlank() }
    }.getOrDefault(emptyList())
}

internal fun findAdminKeyForInvite(invite: String, servers: List<SavedServer>): String? {
    val addr = invitationAddress(invite) ?: return null
    return servers.firstOrNull { it.address.trim() == addr }?.adminKey
}

internal object ServerAdmin {
    private fun certSha256(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

    private fun buildClient(expectedPin: String, onPin: (String) -> Unit): OkHttpClient {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException()
            }
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val actual = certSha256(chain.first())
                if (expectedPin.isNotBlank() && !actual.equals(expectedPin.trim(), ignoreCase = true)) {
                    throw CertificateException("服务端证书指纹不匹配")
                }
                onPin(actual)
            }
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
        return OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    private fun request(server: SavedServer, method: String, path: String): ServerStatus {
        val addr = server.address.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
        require(addr.isNotBlank()) { "请填写服务端地址（如 1.2.3.4:8443）" }
        var observedPin = server.certPin.trim()
        val client = buildClient(server.certPin) { observedPin = it }
        val reqBuilder = Request.Builder()
            .url("https://$addr$path")
            .header("Authorization", "Bearer ${server.adminKey.trim()}")
        if (method == "POST") reqBuilder.post(ByteArray(0).toRequestBody(null))
        else reqBuilder.get()

        client.newCall(reqBuilder.build()).execute().use { resp ->
            val body = resp.body?.string().orEmpty().trim()
            if (!resp.isSuccessful) {
                error(body.ifBlank { "服务端返回错误 (${resp.code})" })
            }
            val j = JSONObject(body)
            val namesArr = j.optJSONArray("names")
            val names = if (namesArr != null) List(namesArr.length()) { namesArr.optString(it) } else emptyList()
            return ServerStatus(
                url = j.optString("url"),
                title = j.optString("title"),
                address = j.optString("address"),
                id = j.optString("id"),
                names = names,
                certPin = observedPin
            )
        }
    }

    fun fetchStatus(server: SavedServer): ServerStatus = request(server, "GET", "/status")

    fun setAddress(server: SavedServer, publicAddr: String): ServerStatus =
        request(server, "POST", "/address?address=${URLEncoder.encode(publicAddr.trim(), "UTF-8")}")

    fun startMeeting(server: SavedServer, title: String): ServerStatus =
        request(server, "POST", "/start?title=${URLEncoder.encode(title.trim(), "UTF-8")}")

    fun endMeeting(server: SavedServer, tokenId: String): ServerStatus =
        request(server, "POST", "/end?id=${URLEncoder.encode(tokenId.trim(), "UTF-8")}")
}

internal object UpdateChecker {
    private val semverRegex = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)$")

    internal fun parseSemVer(tag: String): Triple<Int, Int, Int>? {
        val m = semverRegex.matchEntire(tag.trim()) ?: return null
        return Triple(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt())
    }

    internal fun isNewer(candidate: String, current: String): Boolean {
        val a = parseSemVer(candidate) ?: return false
        val b = parseSemVer(current) ?: return false
        return when {
            a.first != b.first -> a.first > b.first
            a.second != b.second -> a.second > b.second
            else -> a.third > b.third
        }
    }

    fun checkLatest(currentVersion: String = APP_VERSION): UpdateInfo? = runCatching {
        val client = OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder()
            .url("https://api.github.com/repos/$GITHUB_REPO/tags?per_page=15")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "RunMeet/$currentVersion")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@runCatching null
            val arr = JSONArray(resp.body?.string().orEmpty())
            var bestTag: String? = null
            for (i in 0 until arr.length()) {
                val name = arr.getJSONObject(i).optString("name")
                if (parseSemVer(name) != null) {
                    if (bestTag == null || isNewer(name, bestTag)) bestTag = name
                }
            }
            val latest = bestTag ?: return@runCatching null
            if (isNewer(latest, currentVersion)) {
                val clean = latest.removePrefix("v")
                UpdateInfo(clean, "https://github.com/$GITHUB_REPO/releases/tag/$latest")
            } else null
        }
    }.getOrNull()
}

internal fun formatTimestamp(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
    return fmt.format(java.util.Date(epochMs))
}

internal fun formatDuration(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "${h}小时${m}分" else if (m > 0) "${m}分${sec}秒" else "${sec}秒"
}
