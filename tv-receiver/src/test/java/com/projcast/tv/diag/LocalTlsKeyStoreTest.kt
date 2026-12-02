package com.projcast.tv.diag

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class LocalTlsKeyStoreTest {

    private fun findFreePort(): Int {
        ServerSocket(0).use { return it.localPort }
    }

    private fun createPinnedOkHttp(expectedHex: String): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val cert = chain?.firstOrNull() ?: throw CertificateException("No cert")
                val hex = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    .joinToString("") { "%02x".format(it) }
                if (!ServerSecurity.constantTimeEquals(hex, expectedHex)) {
                    throw CertificateException("Pin mismatch")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(tm), SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier(HostnameVerifier { host, _ -> host == "127.0.0.1" })
            .build()
    }

    @Test
    fun `generates PKCS12 self-signed cert, serves Netty dual-port TLS, and verifies pin`() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"), "projcast-tls-test-${System.nanoTime()}")
        val p12File = File(tmpDir, "test.p12")
        try {
            val bundle = LocalTlsKeyStore.loadOrCreate(
                file = p12File,
                passwordProvider = { "test-password-123".toCharArray() },
                lanIp = "192.168.1.50"
            )
            assertEquals(64, bundle.certSha256Hex.length)
            assertEquals(64, bundle.spkiSha256Hex.length)
            assertTrue(bundle.spkiSha256Base64.startsWith("sha256//"))
            val maxExpectedExpiry = java.time.Instant.now().plusSeconds(366L * 86_400L)
            assertTrue(bundle.certificate.notAfter.toInstant().isBefore(maxExpectedExpiry))

            // Reloading from disk returns identical certificate fingerprint
            val reloaded = LocalTlsKeyStore.loadOrCreate(
                file = p12File,
                passwordProvider = { "test-password-123".toCharArray() },
                lanIp = "192.168.1.50"
            )
            assertEquals(bundle.certSha256Hex, reloaded.certSha256Hex)

            // ensureSanForIp updates IP SAN while preserving SPKI pin
            val ks = LocalTlsKeyStore(p12File) { "test-password-123".toCharArray() }
            val initial = ks.getOrCreate("192.168.1.50")
            assertTrue(ks.ensureSanForIp("10.0.0.33"))
            val refreshed = ks.getOrCreate("10.0.0.33")
            assertEquals(initial.spkiSha256Hex, refreshed.spkiSha256Hex)
            assertEquals(initial.spkiSha256Base64, refreshed.spkiSha256Base64)
            val sanIps = refreshed.certificate.subjectAlternativeNames.orEmpty()
                .filter { (it[0] as? Int) == 7 }
                .map { it[1]?.toString() }
            assertTrue("10.0.0.33" in sanIps)

            val httpPort = findFreePort()
            val httpsPort = findFreePort()
            val server = embeddedServer(Netty, configure = {
                connector {
                    host = "127.0.0.1"
                    port = httpPort
                }
                sslConnector(
                    keyStore = bundle.keyStore,
                    keyAlias = bundle.alias,
                    keyStorePassword = { bundle.password },
                    privateKeyPassword = { bundle.password }
                ) {
                    host = "127.0.0.1"
                    port = httpsPort
                }
            }) {
                install(WebSockets) {
                    maxFrameSize = ParityDiagServer.MAX_WS_FRAME_BYTES
                }
                routing {
                    get("/api/health") {
                        call.respondText("ok", status = HttpStatusCode.OK)
                    }
                    webSocket("/ws/control") {
                        for (frame in incoming) {
                            if (frame is Frame.Text) {
                                send(Frame.Text("echo:${frame.readText()}"))
                            }
                        }
                    }
                }
            }.start(wait = false)

            try {
                val goodClient = createPinnedOkHttp(bundle.certSha256Hex)
                goodClient.newCall(
                    Request.Builder().url("https://127.0.0.1:$httpsPort/api/health").build()
                ).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("ok", resp.body?.string())
                }

                val wrongClient = createPinnedOkHttp("0".repeat(64))
                try {
                    wrongClient.newCall(
                        Request.Builder().url("https://127.0.0.1:$httpsPort/api/health").build()
                    ).execute().close()
                    fail("Expected SSLHandshakeException for wrong pin")
                } catch (_: SSLHandshakeException) {
                    // Expected
                } catch (_: CertificateException) {
                    // Expected
                }
            } finally {
                server.stop(100, 200)
            }
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
