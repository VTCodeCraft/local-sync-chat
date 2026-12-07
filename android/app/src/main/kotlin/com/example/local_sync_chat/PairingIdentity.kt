package com.example.local_sync_chat

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Principal
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Locale
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager

internal class PairingIdentity private constructor(
    private val entry: KeyStore.PrivateKeyEntry,
) {
    val id = fingerprint(entry.certificate as X509Certificate)

    fun tlsContext(expectedPeer: String? = null): SSLContext {
        val keys = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String, issuers: Array<Principal>?) = aliases(keyType)
            override fun getServerAliases(keyType: String, issuers: Array<Principal>?) = aliases(keyType)
            override fun chooseClientAlias(keyTypes: Array<String>, issuers: Array<Principal>?, socket: Socket?) =
                keyTypes.firstNotNullOfOrNull { aliases(it)?.first() }
            override fun chooseServerAlias(keyType: String, issuers: Array<Principal>?, socket: Socket?) =
                aliases(keyType)?.first()
            override fun getCertificateChain(alias: String) = entry.certificateChain.map { it as X509Certificate }.toTypedArray()
            override fun getPrivateKey(alias: String): PrivateKey = entry.privateKey
            private fun aliases(type: String) = if (type == "EC") arrayOf(KEY_ALIAS) else null
        }

        // Provisional acceptance is scoped to this pairing listener. Approval or
        // an existing pin is required before treating the session as trusted.
        val peerCertificates = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = check(chain)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = check(chain)

            private fun check(chain: Array<X509Certificate>) {
                val leaf = chain.singleOrNull() ?: throw CertificateException("Expected one device certificate.")
                leaf.checkValidity()
                if (leaf.publicKey.algorithm != "EC" || leaf.subjectX500Principal != leaf.issuerX500Principal) {
                    throw CertificateException("Invalid device certificate.")
                }
                try {
                    leaf.verify(leaf.publicKey)
                } catch (error: java.security.GeneralSecurityException) {
                    throw CertificateException("Invalid device certificate signature.", error)
                }
                if (expectedPeer != null && fingerprint(leaf) != expectedPeer) {
                    throw CertificateException("The device key does not match the advertised identity.")
                }
            }
        }

        return SSLContext.getInstance("TLS").apply {
            init(arrayOf(keys), arrayOf(peerCertificates), null)
        }
    }

    companion object {
        private const val KEY_ALIAS = "local_sync_chat_device_v1"

        fun load(): PairingIdentity {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!store.containsAlias(KEY_ALIAS)) {
                KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                    initialize(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_SIGN)
                        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                        .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                        .build())
                    generateKeyPair()
                }
            }
            return PairingIdentity(store.getEntry(KEY_ALIAS, null) as KeyStore.PrivateKeyEntry)
        }

        fun fingerprint(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.publicKey.encoded)
                .joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xff) }
    }
}
