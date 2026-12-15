package dev.pulsevpn.android.util

import dev.pulsevpn.android.model.LocalProxyConfig
import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

object SecurityUtils {
    private val secureRandom = SecureRandom()
    private val sensitiveKeys = setOf(
        "token", "key", "uuid", "id", "auth", "password", "pass", "secret", "sig", "apikey", "api_key"
    )
    private val urlRegex = Regex("""https?://[^\s"'<>()]+""", RegexOption.IGNORE_CASE)

    fun secureRandomHex(numBytes: Int = 24): String {
        val bytes = ByteArray(numBytes.coerceAtLeast(8))
        secureRandom.nextBytes(bytes)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(java.util.Locale.US, "%02x", b))
        }
        return sb.toString()
    }

    fun redactUrl(rawUrl: String): String = runCatching {
        val trimmed = rawUrl.trim()
        val u = URI(trimmed)
        val scheme = u.scheme ?: return "<redacted-url>"
        val host = u.host ?: return "<redacted-url>"
        val port = if (u.port > 0) ":${u.port}" else ""
        val rawPath = u.rawPath ?: ""
        val redactedPath = rawPath.split('/').joinToString("/") { seg ->
            if (seg.length >= 16 && seg.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                "***"
            } else {
                seg
            }
        }
        val q = u.rawQuery?.split('&')?.joinToString("&") { pair ->
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = pair.substring(0, eq)
                if (k.lowercase() in sensitiveKeys) "$k=***" else pair
            } else {
                pair
            }
        }
        buildString {
            append(scheme).append("://").append(host).append(port).append(redactedPath)
            if (!q.isNullOrEmpty()) append('?').append(q)
        }
    }.getOrDefault("<redacted-url>")

    fun redactText(text: String): String {
        if (!text.contains("http://", ignoreCase = true) && !text.contains("https://", ignoreCase = true)) {
            return text
        }
        return urlRegex.replace(text) { match -> redactUrl(match.value) }
    }

    fun File.writeTextAtomically(text: String) {
        parentFile?.mkdirs()
        val tmp = File(parentFile, "$name.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(this)) {
            runCatching {
                Files.move(
                    tmp.toPath(),
                    toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            }.recoverCatching {
                Files.move(tmp.toPath(), toPath(), StandardCopyOption.REPLACE_EXISTING)
            }.getOrElse { e ->
                tmp.delete()
                throw IllegalStateException("Не удалось атомарно записать $name: ${e.message}", e)
            }
        }
    }

    fun OkHttpClient.Builder.applyLocalProxy(proxy: LocalProxyConfig): OkHttpClient.Builder {
        proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.port)))
        if (proxy.password.isNotEmpty()) {
            val credential = Credentials.basic(proxy.username, proxy.password)
            // Preemptively attach Proxy-Authorization on plain HTTP requests to skip 407 round-trips
            addInterceptor { chain ->
                val req = chain.request()
                val next = if (!req.isHttps && req.header("Proxy-Authorization") == null) {
                    req.newBuilder().header("Proxy-Authorization", credential).build()
                } else req
                chain.proceed(next)
            }
            proxyAuthenticator(Authenticator { _, response ->
                if (response.request.header("Proxy-Authorization") != null) {
                    null
                } else {
                    response.request.newBuilder()
                        .header("Proxy-Authorization", credential)
                        .build()
                }
            })
        }
        return this
    }
}
