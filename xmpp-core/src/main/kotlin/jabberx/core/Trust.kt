package jabberx.core

import android.net.http.X509TrustManagerExtensions
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Перевірка сертифікатів: системна, а також за відбитком [pinned], який користувач підтвердив під час входу. */
class Trust(private val pinned: String) {
  /** Відбиток сертифіката, який не пройшов останню перевірку. */
  @Volatile var rejected: String? = null

  private fun fingerprint(certificate: X509Certificate) =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

  private fun isPinned(leaf: X509Certificate?) = leaf != null && pinned.isNotEmpty() && fingerprint(leaf) == pinned

  val hostnameVerifier = HostnameVerifier { host, session ->
    val leaf = session.peerCertificates.firstOrNull() as? X509Certificate
    isPinned(leaf) || HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session).also {
      if (!it) rejected = leaf?.let(::fingerprint)
    }
  }

  fun socketFactory(domain: String) =
    SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager(domain)), null) }.socketFactory!!

  @Suppress("CustomX509TrustManager")
  fun manager(domain: String): X509TrustManager {
    val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
      .apply { init(null as KeyStore?) }.trustManagers.filterIsInstance<X509TrustManager>().first()
    val check = X509TrustManagerExtensions(system)
    return object : X509TrustManager {
      override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
      override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
      override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        if (isPinned(chain.firstOrNull())) return
        try {
          check.checkServerTrusted(chain, authType, domain)
        } catch (e: CertificateException) {
          rejected = chain.firstOrNull()?.let(::fingerprint)
          throw e
        }
      }
    }
  }
}
