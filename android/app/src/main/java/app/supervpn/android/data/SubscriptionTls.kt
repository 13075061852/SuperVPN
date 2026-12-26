package app.supervpn.android.data

import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

internal object SubscriptionTls {
    private fun fingerprint(leaf: X509Certificate) =
        MessageDigest.getInstance("SHA-256").digest(leaf.encoded).joinToString("") { "%02X".format(it) }

    // Only the credential-free probe uses a null pin. Keep platform hostname verification
    // enabled on both the probe and the actual request. Never modify shared TLS defaults.
    private fun selfSignedFactory(pin: String?): SSLSocketFactory {
        val trust = object : X509TrustManager {
            override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
                throw CertificateException("Client certificates not supported")
            }

            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                val leaf = chain.firstOrNull() ?: throw CertificateException("Missing certificate")
                leaf.checkValidity()
                if (leaf.subjectX500Principal != leaf.issuerX500Principal) throw CertificateException("Not self-issued")
                val purposes = leaf.extendedKeyUsage
                if (purposes != null && "1.3.6.1.5.5.7.3.1" !in purposes && "2.5.29.37.0" !in purposes) {
                    throw CertificateException("Not a TLS server certificate")
                }
                try {
                    leaf.verify(leaf.publicKey)
                } catch (error: java.security.GeneralSecurityException) {
                    throw CertificateException("Invalid self-signature", error)
                }
                if (pin != null && fingerprint(leaf) != pin) throw CertificateException("Certificate changed")
            }
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }.socketFactory
    }

    fun pinnedFactory(fingerprint: String): SSLSocketFactory = selfSignedFactory(fingerprint)

    /** Check only the original origin. Never send the subscription path while probing. */
    fun firstUseFingerprint(origin: URL): String {
        val root = URL("https", origin.host, origin.port, "/")
        val connection = root.openConnection() as HttpsURLConnection
        try {
            connection.apply {
                requestMethod = "HEAD"
                useCaches = false
                instanceFollowRedirects = false
                connectTimeout = 6000
                readTimeout = 6000
                sslSocketFactory = selfSignedFactory(null)
                connect()
            }
            val leaf = connection.serverCertificates.first() as X509Certificate
            return fingerprint(leaf)
        } finally {
            connection.disconnect()
        }
    }
}
