package dev.runmeet

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.*

private val inviteExtract = Regex("runmeet://([^/\\s#]+):([0-9]{1,5})/([A-Za-z0-9_-]{16,128})#([0-9A-Fa-f]{64})(?![a-zA-Z0-9_/#-])")
private val hostRegex = Regex("^[A-Za-z0-9.-]+$")

private data class ParsedInvite(val host: String, val port: Int, val token: String, val pin: String)

private fun parseInviteStrict(raw: String): ParsedInvite {
    val text = raw.trim()
    require(text.isNotEmpty()) { "请输入或粘贴会议邀请链接" }
    val match = inviteExtract.find(text)
    if (match == null) {
        when {
            !text.contains("runmeet://", ignoreCase = true) ->
                error("邀请格式不正确，请粘贴以 https://runmeet.stream/#runmeet:// 或 runmeet:// 开头的完整链接")
            !text.substringAfter("runmeet://").contains('#') ->
                error("邀请链接缺少 # 后的 64 位证书指纹，请复制完整邀请链接")
            else ->
                error("邀请链接不完整或格式有误，请核对地址、端口、凭证和证书指纹")
        }
    }
    val (_, host, portStr, token, pin) = match.groupValues
    val port = portStr.toIntOrNull() ?: error("邀请链接中的端口无效")
    require(port in 1..65535) { "邀请链接中的端口超出有效范围（1–65535）" }
    if (host.all { it.isDigit() || it == '.' }) {
        val parts = host.split('.')
        require(parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 && it.toInt().toString() == it }) {
            "邀请链接中的 IPv4 地址无效"
        }
    } else {
        require(host.length in 1..253 && hostRegex.matches(host) && !host.startsWith('.') && !host.endsWith('.')) {
            "邀请链接中的服务器域名无效"
        }
    }
    return ParsedInvite(host, port, token, pin.lowercase())
}

internal fun invitationAddress(raw: String): String? = runCatching {
    val p = parseInviteStrict(raw)
    "${p.host}:${p.port}"
}.getOrNull()

internal fun invitationError(raw: String): String? {
    if (raw.isBlank()) return null
    return runCatching { parseInviteStrict(raw); null }.getOrElse { it.message ?: "邀请链接格式无效" }
}

fun connect(raw: String, listener: WebSocketListener): WebSocket {
    val parsed = parseInviteStrict(raw)
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { throw CertificateException() }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val actual = MessageDigest.getInstance("SHA-256").digest(chain.first().encoded).joinToString("") { "%02x".format(it) }
            if (actual != parsed.pin) throw CertificateException("fingerprint")
        }
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val client = OkHttpClient.Builder()
        .sslSocketFactory(tls.socketFactory, trust)
        .hostnameVerifier { _, _ -> true }
        .followRedirects(false)
        .build()
    val request = Request.Builder().url("wss://${parsed.host}:${parsed.port}/join")
        .header("Authorization", "Bearer ${parsed.token}").build()
    return client.newWebSocket(request, listener)
}
