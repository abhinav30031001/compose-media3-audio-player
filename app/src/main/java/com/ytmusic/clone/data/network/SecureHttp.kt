package com.ytmusic.clone.data.network

import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * Phase 2.2 & Tasks C7: Comprehensive SSRF & DNS rebinding protection.
 * Rejects private, loopback, link-local, CGNAT, benchmarking, multicast, and IPv6 unique-local IPs.
 */
object SafeDns : Dns {

    fun isBlocked(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
            addr.isAnyLocalAddress || addr.isMulticastAddress) {
            return true
        }

        val raw = addr.address

        // Check for IPv4-mapped IPv6 address (::ffff:w.x.y.z)
        val ipv4Bytes: ByteArray? = if (raw.size == 16) {
            val isMapped = raw[0] == 0.toByte() && raw[1] == 0.toByte() && raw[2] == 0.toByte() &&
                    raw[3] == 0.toByte() && raw[4] == 0.toByte() && raw[5] == 0.toByte() &&
                    raw[6] == 0.toByte() && raw[7] == 0.toByte() && raw[8] == 0.toByte() &&
                    raw[9] == 0.toByte() && raw[10] == 0xFF.toByte() && raw[11] == 0xFF.toByte()
            if (isMapped) raw.copyOfRange(12, 16) else null
        } else if (raw.size == 4) {
            raw
        } else {
            null
        }

        if (ipv4Bytes != null) {
            val b0 = ipv4Bytes[0].toInt() and 0xFF
            val b1 = ipv4Bytes[1].toInt() and 0xFF

            // 0.0.0.0/8
            if (b0 == 0) return true
            // Loopback 127.0.0.0/8
            if (b0 == 127) return true
            // Private 10.0.0.0/8
            if (b0 == 10) return true
            // Private 172.16.0.0/12
            if (b0 == 172 && (b1 in 16..31)) return true
            // Private 192.168.0.0/16
            if (b0 == 192 && b1 == 168) return true
            // Link-local 169.254.0.0/16
            if (b0 == 169 && b1 == 254) return true
            // CGNAT 100.64.0.0/10 (100.64.0.0 - 100.127.255.255)
            if (b0 == 100 && (b1 in 64..127)) return true
            // IETF Protocol Assignments 192.0.0.0/24
            val b2 = ipv4Bytes[2].toInt() and 0xFF
            if (b0 == 192 && b1 == 0 && b2 == 0) return true
            // TEST-NET-1 192.0.2.0/24, TEST-NET-2 198.51.100.0/24, TEST-NET-3 203.0.113.0/24
            if (b0 == 192 && b1 == 0 && b2 == 2) return true
            if (b0 == 198 && b1 == 51 && b2 == 100) return true
            if (b0 == 203 && b1 == 0 && b2 == 113) return true
            // Benchmarking 198.18.0.0/15 (198.18.0.0 - 198.19.255.255)
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
            // Multicast 224.0.0.0/4
            if (b0 in 224..239) return true
            // Broadcast / Reserved 240.0.0.0/4
            if (b0 >= 240) return true
        } else if (raw.size == 16) {
            val b0 = raw[0].toInt() and 0xFF
            val b1 = raw[1].toInt() and 0xFF
            // IPv6 Unique Local fc00::/7 (fc00:: - fdff::)
            if ((b0 and 0xFE) == 0xFC) return true
            // IPv6 Link-Local fe80::/10 (fe80:: - febf::)
            if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return true
            // 6to4 2002::/16 & Teredo 2001:0000::/32
            if (b0 == 0x20 && b1 == 0x02) return true
            val b2 = raw[2].toInt() and 0xFF
            val b3 = raw[3].toInt() and 0xFF
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return true
            // Local-use NAT64 64:ff9b:1::/48
            val b4 = raw[4].toInt() and 0xFF
            val b5 = raw[5].toInt() and 0xFF
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) return true
            // Well-known NAT64 64:ff9b::/96 -> validate embedded IPv4 tail
            val isNat64WellKnown = b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B &&
                (4..11).all { raw[it] == 0.toByte() }
            if (isNat64WellKnown) {
                val embedded = raw.copyOfRange(12, 16)
                val eb0 = embedded[0].toInt() and 0xFF
                val eb1 = embedded[1].toInt() and 0xFF
                val eb2 = embedded[2].toInt() and 0xFF
                if (eb0 == 0 || eb0 == 127 || eb0 == 10 || eb0 >= 224) return true
                if (eb0 == 172 && eb1 in 16..31) return true
                if (eb0 == 192 && eb1 == 168) return true
                if (eb0 == 169 && eb1 == 254) return true
                if (eb0 == 100 && eb1 in 64..127) return true
                if (eb0 == 198 && (eb1 == 18 || eb1 == 19)) return true
                if (eb0 == 192 && eb1 == 0 && (eb2 == 0 || eb2 == 2)) return true
                if (eb0 == 198 && eb1 == 51 && eb2 == 100) return true
                if (eb0 == 203 && eb1 == 0 && eb2 == 113) return true
            }
        }

        return false
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        val filtered = addresses.filterNot { isBlocked(it) }
        if (filtered.isEmpty()) {
            DiagnosticLogger.log("network", "BLOCKED", "Blocked DNS resolution to non-public IP for $hostname")
            throw UnknownHostException("Blocked DNS resolution to private/local address for host")
        }
        return filtered
    }
}

/**
 * Phase A2 & Tasks C5/C7: Centralized secure OkHttpClient factory.
 *
 * Guarantees across all network clients:
 *  1. DNS pre-resolution gate and SafeDns preventing SSRF and private IP resolution.
 *  2. MODERN_TLS (TLS 1.2+ only, modern cipher suites).
 *  3. Network interceptor (addNetworkInterceptor) enforcing UrlPolicy on every hop and redirect target.
 *  4. followSslRedirects(false) and followRedirects(true) guarded by the network interceptor.
 *  5. Injectable checker, dns, connectionSpecs, and followSslRedirects for testing without global flags.
 */
object SecureHttp {
    private val sharedConnectionPool = ConnectionPool(5, 5, TimeUnit.MINUTES)

    fun newBuilder(
        scope: PolicyScope = PolicyScope.ALL,
        checker: (HttpUrl) -> Boolean = { UrlPolicy.isAllowed(it, scope) },
        dns: Dns = SafeDns,
        connectionSpecs: List<ConnectionSpec> = listOf(ConnectionSpec.MODERN_TLS),
        followSslRedirects: Boolean = false
    ): OkHttpClient.Builder {
        val guardedDns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                val dummyUrl = "https://$hostname/".toHttpUrlOrNull()
                if (dummyUrl != null && !checker(dummyUrl)) {
                    DiagnosticLogger.log("network", "BLOCKED", "Blocked URL: $hostname ($scope)")
                    throw IOException("Blocked URL violating $scope policy: $hostname")
                }
                return dns.lookup(hostname)
            }
        }

        return OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .dns(guardedDns)
            .connectionSpecs(connectionSpecs)
            .callTimeout(if (scope == PolicyScope.STREAM) 180L else 60L, TimeUnit.SECONDS)
            .followSslRedirects(followSslRedirects)
            .followRedirects(true)
            .addNetworkInterceptor(Interceptor { chain ->
                val request = chain.request()
                val url = request.url

                // Validate request URL on every hop (including redirects)
                if (!checker(url)) {
                    DiagnosticLogger.log("network", "BLOCKED", "Blocked URL: ${url.host} ($scope)")
                    throw IOException("Blocked URL violating $scope policy: ${url.host}")
                }

                chain.proceed(request)
            })
    }
}

/**
 * Phase 2.3: Safe response body reader with strict size caps.
 * Reads in buffered chunks and enforces maxBytes limit.
 * Prevents memory exhaustion / zip-bomb denial of service attacks.
 */
fun Response.readCapped(maxBytes: Long): String {
    val body = this.body ?: throw IOException("Empty response body")
    val contentLength = body.contentLength()
    if (contentLength > maxBytes) {
        throw IOException("Response Content-Length ($contentLength bytes) exceeded maximum cap of $maxBytes bytes")
    }

    val source = body.source()
    val buffer = okio.Buffer()
    var totalRead = 0L

    while (totalRead <= maxBytes) {
        val toRead = minOf(8192L, maxBytes + 1L - totalRead)
        val read = source.read(buffer, toRead)
        if (read == -1L) {
            break
        }
        totalRead += read
        if (totalRead > maxBytes) {
            throw IOException("Response size exceeded maximum cap of $maxBytes bytes")
        }
    }
    return buffer.readUtf8()
}

/**
 * Task C5: Bounded raw bytes reader for image artwork and binary responses.
 */
fun Response.readBytesCapped(maxBytes: Long): ByteArray {
    val body = this.body ?: throw IOException("Empty response body")
    val contentLength = body.contentLength()
    if (contentLength > maxBytes) {
        throw IOException("Response Content-Length ($contentLength bytes) exceeded cap of $maxBytes bytes")
    }

    val source = body.source()
    val buffer = okio.Buffer()
    var totalRead = 0L

    while (totalRead <= maxBytes) {
        val toRead = minOf(8192L, maxBytes + 1L - totalRead)
        val read = source.read(buffer, toRead)
        if (read == -1L) {
            break
        }
        totalRead += read
        if (totalRead > maxBytes) {
            throw IOException("Response size exceeded maximum cap of $maxBytes bytes")
        }
    }
    return buffer.readByteArray()
}
