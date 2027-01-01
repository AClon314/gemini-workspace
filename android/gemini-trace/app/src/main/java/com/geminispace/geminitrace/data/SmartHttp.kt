package com.geminispace.geminitrace.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

class InsecureHttpBlockedException(
    val url: String,
    val host: String,
    message: String = "出于安全限制，非本地地址 ($host) 禁止使用明文 http:// 协议。请改用 https://，或在「高级设置 → 危险区域」中显式允许。",
) : IOException(message)

/**
 * Zero-dependency dual-stack (Happy Eyeballs-style) SSLSocketFactory for Android HttpURLConnection.
 *
 * When a device's IPv4 route to Cloudflare is blackholed while IPv6 works (or vice versa),
 * default HttpURLConnection waits the full 10s connectTimeout on the dead address family before failing.
 * This factory interleaves IPv6 and IPv4 candidates (preferring the last-working family per host)
 * with a fast per-candidate TCP connect timeout (2.5s) and wraps the winning TCP socket with the
 * platform default SSLSocketFactory (preserving full SNI and TLS certificate validation).
 */
object SmartHttp {
    private val preferredIpv6ByHost = ConcurrentHashMap<String, Boolean>()
    private val baseSslFactory: SSLSocketFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val smartSslFactory: SSLSocketFactory = DualStackSslSocketFactory(baseSslFactory)

    fun isLocalHost(rawHost: String?): Boolean {
        val host = rawHost?.trim()?.lowercase(Locale.US)?.trim('[', ']') ?: return false
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
        if (host == "127.0.0.1" || host.startsWith("127.")) return true
        return false
    }

    fun isInsecureRemoteHttp(url: String): Boolean {
        val parsed = runCatching { URL(url.trim()) }.getOrNull() ?: return false
        return parsed.protocol.equals("http", ignoreCase = true) && !isLocalHost(parsed.host)
    }

    fun validateUrlPolicy(url: String, allowInsecureHttp: Boolean) {
        val parsed = runCatching { URL(url.trim()) }.getOrNull()
            ?: throw IOException("无效的服务器地址：$url")
        val scheme = parsed.protocol.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") {
            throw IOException("仅支持 https:// 或本地 http:// 协议（当前：$scheme）")
        }
        if (scheme == "http" && !isLocalHost(parsed.host) && !allowInsecureHttp) {
            throw InsecureHttpBlockedException(url.trim(), parsed.host.orEmpty())
        }
    }

    fun openConnection(url: String, allowInsecureHttp: Boolean = false): HttpURLConnection {
        validateUrlPolicy(url, allowInsecureHttp)
        val conn = URL(url).openConnection() as HttpURLConnection
        if (conn is HttpsURLConnection) {
            conn.sslSocketFactory = smartSslFactory
        }
        return conn
    }

    private fun orderedAddresses(host: String): List<InetAddress> {
        val all = InetAddress.getAllByName(host).toList()
        if (all.size <= 1) return all
        val v6 = all.filterIsInstance<Inet6Address>()
        val v4 = all.filter { it !is Inet6Address }
        if (v6.isEmpty() || v4.isEmpty()) return all

        val preferV6 = preferredIpv6ByHost[host] ?: true
        val primary = if (preferV6) v6 else v4
        val secondary = if (preferV6) v4 else v6
        val interleaved = ArrayList<InetAddress>(all.size)
        val maxLen = maxOf(primary.size, secondary.size)
        for (i in 0 until maxLen) {
            if (i < primary.size) interleaved.add(primary[i])
            if (i < secondary.size) interleaved.add(secondary[i])
        }
        return interleaved
    }

    private fun connectFastDualStack(host: String, port: Int): Socket {
        val candidates = orderedAddresses(host)
        var lastError: IOException? = null
        val perAttemptTimeoutMs = if (candidates.size > 1) 2_500 else 8_000
        for (addr in candidates) {
            val raw = Socket()
            try {
                raw.connect(InetSocketAddress(addr, port), perAttemptTimeoutMs)
                preferredIpv6ByHost[host] = addr is Inet6Address
                return raw
            } catch (e: IOException) {
                lastError = e
                runCatching { raw.close() }
            }
        }
        throw lastError ?: IOException("Unable to connect to $host:$port")
    }

    private class DualStackSslSocketFactory(
        private val delegate: SSLSocketFactory,
    ) : SSLSocketFactory() {
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            delegate.createSocket(s, host, port, autoClose)

        override fun createSocket(host: String, port: Int): Socket {
            val raw = connectFastDualStack(host, port)
            return delegate.createSocket(raw, host, port, true)
        }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket {
            val raw = connectFastDualStack(host, port)
            return delegate.createSocket(raw, host, port, true)
        }

        override fun createSocket(host: InetAddress, port: Int): Socket =
            delegate.createSocket(host, port)

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            delegate.createSocket(address, port, localAddress, localPort)
    }
}
