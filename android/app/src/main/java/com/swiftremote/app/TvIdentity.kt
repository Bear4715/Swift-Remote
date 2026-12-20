package com.swiftremote.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Calendar
import java.util.UUID
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

internal object TvIdentity {
    private const val ALIAS = "swiftremote-client-rsa-v1"
    private const val TV_CERT_FILE = "paired-tv-cert.der"

    fun clientCertificate(): X509Certificate {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getCertificate(ALIAS) as? X509Certificate
        if (existing != null) return existing

        val start = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }.time
        val end = Calendar.getInstance().apply { add(Calendar.YEAR, 10) }.time
        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
        generator.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .setCertificateSubject(X500Principal("CN=SwiftRemote-${UUID.randomUUID()}"))
                .setCertificateSerialNumber(BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE))
                .setCertificateNotBefore(start)
                .setCertificateNotAfter(end)
                .build()
        )
        generator.generateKeyPair()
        return (KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getCertificate(ALIAS) as X509Certificate)
    }

    private fun keyManagers(): Array<KeyManager> {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        factory.init(store, null)
        return factory.keyManagers
    }

    fun pairingContext(): SSLContext = SSLContext.getInstance("TLS").apply {
        init(keyManagers(), arrayOf<TrustManager>(TrustAllForPairing), SecureRandom())
    }

    fun remoteContext(context: Context): SSLContext {
        val expected = pairedTvCertificate(context) ?: throw IllegalStateException("This TV has not been paired yet")
        return SSLContext.getInstance("TLS").apply {
            init(keyManagers(), arrayOf<TrustManager>(PinnedTvTrust(expected)), SecureRandom())
        }
    }

    fun saveTvCertificate(context: Context, certificate: X509Certificate) {
        context.openFileOutput(TV_CERT_FILE, Context.MODE_PRIVATE).use { it.write(certificate.encoded) }
    }

    fun pairedTvCertificate(context: Context): X509Certificate? = runCatching {
        context.openFileInput(TV_CERT_FILE).use {
            val bytes = it.readBytes()
            java.security.cert.CertificateFactory.getInstance("X.509")
                .generateCertificate(bytes.inputStream()) as X509Certificate
        }
    }.getOrNull()

    fun clearPairing(context: Context) {
        context.deleteFile(TV_CERT_FILE)
    }

    private object TrustAllForPairing : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            require(!chain.isNullOrEmpty()) { "TV did not provide a certificate" }
            require(chain[0].publicKey is java.security.interfaces.RSAPublicKey) { "TV certificate is not RSA" }
        }
    }

    private class PinnedTvTrust(private val expected: X509Certificate) : X509TrustManager {
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(expected)
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            require(!chain.isNullOrEmpty()) { "TV did not provide a certificate" }
            val actual = chain[0].encoded
            val pinned = expected.encoded
            require(java.security.MessageDigest.isEqual(actual, pinned)) { "TV certificate changed. Pair with the TV again." }
        }
    }
}
