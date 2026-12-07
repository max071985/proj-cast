package com.projcast.tv.diag

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

class LocalTlsKeyStore(
    private val keystoreFile: File,
    private val passwordProvider: () -> CharArray
) {
    constructor(context: Context, passwordProvider: () -> CharArray) : this(
        keystoreFile = File(File(context.applicationContext.filesDir, "tls"), "projcast.p12"),
        passwordProvider = passwordProvider
    )

    data class TlsBundle(
        val keyStore: KeyStore,
        val alias: String,
        val password: CharArray,
        val certificate: X509Certificate,
        val certSha256Hex: String,
        val spkiSha256Hex: String,
        val spkiSha256Base64: String,
        val shortFingerprint: String
    )

    @Volatile
    private var cachedBundle: TlsBundle? = null

    @Synchronized
    fun getOrCreate(lanIp: String? = null): TlsBundle {
        cachedBundle?.let { return it }
        val loaded = loadOrCreate(keystoreFile, passwordProvider, lanIp)
        cachedBundle = loaded
        return loaded
    }

    @Synchronized
    fun ensureSanForIp(lanIp: String?): Boolean {
        val cleanIp = lanIp?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val targetAddr = runCatching { InetAddress.getByName(cleanIp) }.getOrNull() as? Inet4Address
            ?: return false
        if (targetAddr.isLoopbackAddress) return false

        val current = getOrCreate(cleanIp)
        val hasSanIp = runCatching {
            current.certificate.subjectAlternativeNames.orEmpty().any { entry ->
                entry.size >= 2 && (entry[0] as? Int) == 7 && entry[1]?.toString() == cleanIp
            }
        }.getOrDefault(false)
        if (hasSanIp) return false

        val privateKey = current.keyStore.getKey(KEY_ALIAS, current.password) as? PrivateKey ?: return false
        val certDer = buildSelfSignedX509v3Der(
            publicKeyEncoded = current.certificate.publicKey.encoded,
            signFunction = { tbs ->
                Signature.getInstance("SHA256withECDSA").run {
                    initSign(privateKey, secureRandom)
                    update(tbs)
                    sign()
                }
            },
            lanIp = cleanIp
        )
        val newCert = CertificateFactory.getInstance("X.509")
            .generateCertificate(certDer.inputStream()) as X509Certificate

        val updatedKs = KeyStore.getInstance(KEYSTORE_TYPE).apply {
            load(null, current.password)
            setKeyEntry(KEY_ALIAS, privateKey, current.password, arrayOf(newCert))
        }
        keystoreFile.parentFile?.mkdirs()
        writeKeyStoreAtomically(keystoreFile, updatedKs, current.password)
        cachedBundle = toBundle(updatedKs, current.password, newCert)
        return true
    }

    @Synchronized
    fun regenerate(lanIp: String? = null): TlsBundle {
        cachedBundle?.password?.fill('\u0000')
        if (keystoreFile.exists()) {
            keystoreFile.delete()
        }
        val created = loadOrCreate(keystoreFile, passwordProvider, lanIp)
        cachedBundle = created
        return created
    }

    companion object {
        private const val KEY_ALIAS = "projcast-tls"
        private const val KEYSTORE_TYPE = "PKCS12"
        private val secureRandom = SecureRandom()

        private val utcTimeFmt = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)
        private val genTimeFmt = DateTimeFormatter.ofPattern("yyyyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)

        fun loadOrCreate(
            file: File,
            passwordProvider: () -> CharArray,
            lanIp: String? = null
        ): TlsBundle {
            val password = passwordProvider()
            if (file.exists()) {
                val loaded = runCatching { loadExisting(file, password) }.getOrNull()
                if (loaded != null) {
                    return loaded
                }
                file.delete()
            }

            file.parentFile?.mkdirs()
            val keyPairGen = KeyPairGenerator.getInstance("EC")
            keyPairGen.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
            val keyPair = keyPairGen.generateKeyPair()

            val certDer = buildSelfSignedX509v3Der(
                publicKeyEncoded = keyPair.public.encoded,
                signFunction = { tbs ->
                    Signature.getInstance("SHA256withECDSA").run {
                        initSign(keyPair.private, secureRandom)
                        update(tbs)
                        sign()
                    }
                },
                lanIp = lanIp
            )

            val cert = CertificateFactory.getInstance("X.509")
                .generateCertificate(certDer.inputStream()) as X509Certificate

            val keyStore = KeyStore.getInstance(KEYSTORE_TYPE).apply {
                load(null, password)
                setKeyEntry(KEY_ALIAS, keyPair.private, password, arrayOf(cert))
            }
            writeKeyStoreAtomically(file, keyStore, password)
            return toBundle(keyStore, password, cert)
        }

        private fun writeKeyStoreAtomically(file: File, keyStore: KeyStore, password: CharArray) {
            val parent = file.parentFile
            parent?.mkdirs()
            val tmpFile = File(parent, "${file.name}.tmp")
            if (tmpFile.exists()) {
                tmpFile.delete()
            }
            FileOutputStream(tmpFile).use { fos ->
                keyStore.store(fos, password)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            applyOwnerOnlyPermissions(tmpFile)
            if (!tmpFile.renameTo(file)) {
                tmpFile.copyTo(file, overwrite = true)
                tmpFile.delete()
            }
            applyOwnerOnlyPermissions(file)
        }

        private fun applyOwnerOnlyPermissions(file: File) {
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
            }
        }

        private fun loadExisting(file: File, password: CharArray): TlsBundle? {
            val ks = KeyStore.getInstance(KEYSTORE_TYPE)
            FileInputStream(file).use { fis ->
                ks.load(fis, password)
            }
            val cert = ks.getCertificate(KEY_ALIAS) as? X509Certificate ?: return null
            if (ks.getKey(KEY_ALIAS, password) == null) return null
            // Regenerate if expired or within 30 days of expiry
            val thirtyDaysFromNow = Instant.now().plusSeconds(30L * 86_400L)
            if (cert.notAfter.toInstant().isBefore(thirtyDaysFromNow)) return null
            return toBundle(ks, password, cert)
        }

        private fun toBundle(ks: KeyStore, password: CharArray, cert: X509Certificate): TlsBundle {
            val md = MessageDigest.getInstance("SHA-256")
            val certHex = md.digest(cert.encoded).joinToString("") { "%02x".format(it) }
            val spkiDigest = md.digest(cert.publicKey.encoded)
            val spkiHex = spkiDigest.joinToString("") { "%02x".format(it) }
            val spkiB64 = "sha256//" + Base64.getEncoder().encodeToString(spkiDigest)
            val shortFp = spkiHex.take(16).uppercase().chunked(4).joinToString("-")
            return TlsBundle(
                keyStore = ks,
                alias = KEY_ALIAS,
                password = password,
                certificate = cert,
                certSha256Hex = certHex,
                spkiSha256Hex = spkiHex,
                spkiSha256Base64 = spkiB64,
                shortFingerprint = shortFp
            )
        }

        internal fun buildSelfSignedX509v3Der(
            publicKeyEncoded: ByteArray,
            signFunction: (ByteArray) -> ByteArray,
            lanIp: String?
        ): ByteArray {
            val serialBytes = ByteArray(16).also { secureRandom.nextBytes(it) }
            serialBytes[0] = ((serialBytes[0].toInt() and 0x7F) or 0x01).toByte()

            // OID 1.2.840.10045.4.3.2 (ecdsa-with-SHA256) - parameters omitted per RFC 5758
            val sigAlgId = derSeq(derOid(1, 2, 840, 10045, 4, 3, 2))
            // CN=ProjCast Receiver
            val cnRdn = derSet(
                derSeq(
                    derOid(2, 5, 4, 3),
                    derUtf8String("ProjCast Receiver")
                )
            )
            val nameDer = derSeq(cnRdn)

            val now = Instant.now()
            val notBefore = now.minusSeconds(86_400L)
            val notAfter = now.plusSeconds(365L * 86_400L)
            val validity = derSeq(derTime(notBefore), derTime(notAfter))

            // Extensions
            val extBasicConstraints = derSeq(
                derOid(2, 5, 29, 19),
                derBoolean(true),
                derOctetString(derSeq())
            )
            // KeyUsage: digitalSignature (bit 0 -> 0x80, 7 unused bits)
            val extKeyUsage = derSeq(
                derOid(2, 5, 29, 15),
                derBoolean(true),
                derOctetString(derBitString(byteArrayOf(0x80.toByte()), unusedBits = 7))
            )
            // ExtKeyUsage: id-kp-serverAuth (1.3.6.1.5.5.7.3.1)
            val extExtendedKeyUsage = derSeq(
                derOid(2, 5, 29, 37),
                derOctetString(derSeq(derOid(1, 3, 6, 1, 5, 5, 7, 3, 1)))
            )

            val sanEntries = mutableListOf(
                derTagged(0x82, "localhost".toByteArray(Charsets.US_ASCII)),
                derTagged(0x87, byteArrayOf(127, 0, 0, 1))
            )
            val cleanLanIp = lanIp?.trim()
            if (!cleanLanIp.isNullOrBlank()) {
                val addr = runCatching { InetAddress.getByName(cleanLanIp) }.getOrNull()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    sanEntries += derTagged(0x87, addr.address)
                }
            }
            val extSan = derSeq(
                derOid(2, 5, 29, 17),
                derOctetString(derSeq(*sanEntries.toTypedArray()))
            )

            val extensions = derTagged(
                0xA3,
                derSeq(extBasicConstraints, extKeyUsage, extExtendedKeyUsage, extSan)
            )

            val version = derTagged(0xA0, derInteger(byteArrayOf(0x02)))
            val tbs = derSeq(
                version,
                derInteger(serialBytes),
                sigAlgId,
                nameDer,
                validity,
                nameDer,
                publicKeyEncoded,
                extensions
            )

            val sigBytes = signFunction(tbs)
            return derSeq(
                tbs,
                sigAlgId,
                derBitString(sigBytes, unusedBits = 0)
            )
        }

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }
                len <= 0xFFFF -> {
                    out.write(0x82)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x83)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun derSeq(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            for (item in items) out.write(item)
            return derTag(0x30, out.toByteArray())
        }

        private fun derSet(vararg items: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            for (item in items) out.write(item)
            return derTag(0x31, out.toByteArray())
        }

        private fun derTagged(tag: Int, content: ByteArray): ByteArray = derTag(tag, content)

        private fun derInteger(bytes: ByteArray): ByteArray = derTag(0x02, bytes)

        private fun derBoolean(value: Boolean): ByteArray =
            derTag(0x01, byteArrayOf(if (value) 0xFF.toByte() else 0x00))

        private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)

        private fun derUtf8String(text: String): ByteArray =
            derTag(0x0C, text.toByteArray(Charsets.UTF_8))

        private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
            val content = ByteArray(bytes.size + 1)
            content[0] = unusedBits.toByte()
            System.arraycopy(bytes, 0, content, 1, bytes.size)
            return derTag(0x03, content)
        }

        private fun derTime(instant: Instant): ByteArray {
            val year = instant.atOffset(ZoneOffset.UTC).year
            return if (year in 1950..2049) {
                derTag(0x17, utcTimeFmt.format(instant).toByteArray(Charsets.US_ASCII))
            } else {
                derTag(0x18, genTimeFmt.format(instant).toByteArray(Charsets.US_ASCII))
            }
        }

        private fun derOid(vararg arcs: Int): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(arcs[0] * 40 + arcs[1])
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                if (v < 0x80) {
                    out.write(v)
                } else {
                    val buf = IntArray(5)
                    var n = 0
                    while (v > 0) {
                        buf[n++] = v and 0x7F
                        v = v ushr 7
                    }
                    for (j in n - 1 downTo 1) {
                        out.write(buf[j] or 0x80)
                    }
                    out.write(buf[0])
                }
            }
            return derTag(0x06, out.toByteArray())
        }
    }
}
