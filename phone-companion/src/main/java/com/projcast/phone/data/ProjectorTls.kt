package com.projcast.phone.data

import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

object ProjectorTls {

    private val json = Json { ignoreUnknownKeys = true }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun formatShortFingerprint(hex: String): String {
        return hex.trim().take(16).uppercase().chunked(4).joinToString("-")
    }

    fun constantTimeEquals(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        return MessageDigest.isEqual(
            a.lowercase().toByteArray(Charsets.UTF_8),
            b.lowercase().toByteArray(Charsets.UTF_8)
        )
    }

    fun createPinnedClient(baseClient: OkHttpClient, expectedCertSha256Hex: String): OkHttpClient {
        val expected = expectedCertSha256Hex.trim().lowercase()
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Empty server certificate chain")
                }
                val observed = sha256Hex(chain[0].publicKey.encoded)
                if (!constantTimeEquals(observed, expected)) {
                    throw CertificateException("Projector TLS SPKI pin mismatch")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trustManager), SecureRandom())
        }

        return baseClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .hostnameVerifier(HostnameVerifier { hostname, _ ->
                ProjectorDiscovery.isValidLanIpv4(hostname)
            })
            .build()
    }

    /**
     * Connects to https://<ip>:<httpsPort>/api/health WITHOUT any Authorization header
     * to capture the server's self-signed X.509 certificate SHA-256 fingerprint for TOFU pairing.
     */
    fun probeUnpairedHealth(
        ip: String,
        baseClient: OkHttpClient,
        expectedUuid: String? = null,
        httpsPort: Int = 8443
    ): Pair<HealthResponse, String>? {
        if (!ProjectorDiscovery.isValidLanIpv4(ip)) return null

        var capturedFingerprint: String? = null
        val captureTrustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("Client certificates not supported")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Empty server certificate chain")
                }
                capturedFingerprint = sha256Hex(chain[0].publicKey.encoded)
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(captureTrustManager), SecureRandom())
        }

        val probeClient = baseClient.newBuilder()
            .sslSocketFactory(sslContext.socketFactory, captureTrustManager)
            .hostnameVerifier(HostnameVerifier { hostname, _ ->
                ProjectorDiscovery.isValidLanIpv4(hostname)
            })
            .build()

        val url = HttpUrl.Builder()
            .scheme("https")
            .host(ip.trim())
            .port(httpsPort)
            .addPathSegments("api/health")
            .build()
        val req = Request.Builder().url(url).get().build()

        return runCatching {
            probeClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                val health = json.decodeFromString<HealthResponse>(body)
                val fp = capturedFingerprint ?: return@use null
                if (health.service != "projcast") return@use null
                if (!expectedUuid.isNullOrBlank() && health.deviceUuid != expectedUuid) return@use null
                if (health.certFingerprint.isNotBlank() && !constantTimeEquals(health.certFingerprint, fp)) {
                    return@use null
                }
                health to fp
            }
        }.getOrNull()
    }

    private val secureRandom = SecureRandom()

    fun generateClientNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun computePairingProof(
        code: String,
        spkiSha256Hex: String,
        serverNonce: String,
        clientNonce: String
    ): String {
        val cleanCode = code.filter { it.isLetterOrDigit() }.uppercase()
        val cleanSpki = spkiSha256Hex.trim().lowercase()
        val salt = "projcast-pair-salt-v1:$cleanSpki".toByteArray(Charsets.UTF_8)
        val spec = PBEKeySpec(cleanCode.toCharArray(), salt, 100_000, 256)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec)
            .encoded
        spec.clearPassword()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(derived, "HmacSHA256"))
        val msg = "projcast-pair-v1:$cleanSpki:$serverNonce:$clientNonce".toByteArray(Charsets.UTF_8)
        return mac.doFinal(msg).joinToString("") { "%02x".format(it) }
    }
}
