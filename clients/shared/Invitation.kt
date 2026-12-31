package dev.runmeet

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import okhttp3.*

private val invite = Regex("runmeet://([0-9.]+):([0-9]{1,5})/([A-Za-z0-9_-]{32})#([0-9a-f]{64})")

private fun parseInvite(raw: String): List<String> {
    val fields = requireNotNull(invite.matchEntire(raw.removePrefix("https://runmeet.stream/#"))).groupValues
    val (_, host, port) = fields
    val parts = host.split('.')
    require(parts.size == 4 && parts.all { it.toInt() in 0..255 && it.toInt().toString() == it })
    require(port.toInt() in 1..65535)
    return fields
}

internal fun invitationAddress(raw: String): String? = runCatching {
    val (_, host, port) = parseInvite(raw)
    "$host:$port"
}.getOrNull()

fun connect(raw: String, listener: WebSocketListener): WebSocket {
    val (_, host, port, token, pin) = parseInvite(raw)
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) { throw CertificateException() }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val actual = MessageDigest.getInstance("SHA-256").digest(chain.first().encoded).joinToString("") { "%02x".format(it) }
            if (actual != pin) throw CertificateException("fingerprint")
        }
    }
    val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }
    val client = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, trust).followRedirects(false).build()
    val request = Request.Builder().url("wss://$host:$port/join").header("Authorization", "Bearer $token").build()
    return client.newWebSocket(request, listener)
}
