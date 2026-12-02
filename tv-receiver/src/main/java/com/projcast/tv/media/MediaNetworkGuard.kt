package com.projcast.tv.media

import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException

object MediaNetworkGuard {

    private val httpsRequiredDomains = listOf(
        "youtube.com",
        "googlevideo.com",
        "ytimg.com",
        "twitch.tv",
        "ttvnw.net"
    )

    fun isBlockedMediaAddress(address: InetAddress): Boolean {
        return address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isAnyLocalAddress ||
            address.isMulticastAddress
    }

    fun requiresHttps(host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower.isEmpty()) return false
        return httpsRequiredDomains.any { domain ->
            lower == domain || lower.endsWith(".$domain")
        }
    }

    val safeDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val resolved = Dns.SYSTEM.lookup(hostname)
            val filtered = resolved.filterNot { isBlockedMediaAddress(it) }
            if (filtered.isEmpty()) {
                throw UnknownHostException("Blocked unsafe media address for host: $hostname")
            }
            return filtered
        }
    }

    val strictSchemeInterceptor: Interceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url
        if (requiresHttps(url.host) && !url.isHttps) {
            throw IOException("HTTPS required for host: ${url.host}")
        }
        chain.proceed(req)
    }
}
