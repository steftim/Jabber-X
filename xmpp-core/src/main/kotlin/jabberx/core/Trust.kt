package jabberx.core

import android.net.http.X509TrustManagerExtensions
import android.os.Build
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Перевірка сертифікатів: системна, а також за відбитком [pinned], який користувач підтвердив під час входу. */
class Trust(private val pinned: String, private val pinnedHosts: Set<String> = emptySet()) {
  /** Відбиток сертифіката, який не пройшов останню перевірку. */
  @Volatile var rejected: String? = null

  private fun fingerprint(certificate: X509Certificate) =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

  private fun allowsPinned(host: String) =
    pinnedHosts.isEmpty() || pinnedHosts.any { host.equals(it, true) || host.endsWith(".$it", true) }

  private fun isPinned(leaf: X509Certificate?, host: String) =
    leaf != null && pinned.isNotEmpty() && allowsPinned(host) && fingerprint(leaf) == pinned

  val hostnameVerifier = HostnameVerifier { host, session ->
    val leaf = session.peerCertificates.firstOrNull() as? X509Certificate
    isPinned(leaf, host) || HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session).also {
      if (!it) rejected = leaf?.let(::fingerprint)
    }
  }

  fun socketFactory(domain: String) =
    SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager(domain)), null) }.socketFactory!!

  private fun trusting(roots: KeyStore?) = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    .apply { init(roots) }.trustManagers.filterIsInstance<X509TrustManager>().first()

  private fun accepts(manager: X509TrustManager, chain: Array<X509Certificate>, authType: String) =
    try { manager.checkServerTrusted(chain, authType); true } catch (_: CertificateException) { false }

  /** Кореневих сертифікатів Let's Encrypt немає в Android 7.0 і старіших, а ними підписано більшість серверів XMPP. */
  private val extra by lazy {
    if (Build.VERSION.SDK_INT > Build.VERSION_CODES.N) null
    else trusting(KeyStore.getInstance(KeyStore.getDefaultType()).apply {
      load(null, null)
      letsEncrypt().forEachIndexed { i, c -> setCertificateEntry("isrg$i", c) }
    })
  }

  @Suppress("CustomX509TrustManager")
  fun manager(domain: String): X509TrustManager {
    val system = trusting(null)
    val check = X509TrustManagerExtensions(system)
    return object : X509TrustManager {
      override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers
      override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
      override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        if (isPinned(chain.firstOrNull(), domain)) return
        try {
          check.checkServerTrusted(chain, authType, domain)
        } catch (e: CertificateException) {
          if (extra?.let { accepts(it, chain, authType) } == true) return
          rejected = chain.firstOrNull()?.let(::fingerprint)
          throw e
        }
      }
    }
  }

  companion object {
    internal fun letsEncrypt() = Trust::class.java.getResourceAsStream("/certificates/isrg.pem")!!.use {
      CertificateFactory.getInstance("X.509").generateCertificates(it).map { c -> c as X509Certificate }
    }
  }
}
