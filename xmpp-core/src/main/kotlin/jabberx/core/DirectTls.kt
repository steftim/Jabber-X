package jabberx.core

import android.annotation.SuppressLint
import android.os.Build
import org.jivesoftware.smack.ConnectionConfiguration
import org.jivesoftware.smack.SmackConfiguration
import org.jivesoftware.smack.util.DNSUtil
import org.jivesoftware.smack.util.dns.DNSResolver
import org.jivesoftware.smack.util.rce.RemoteConnectionEndpointLookupFailure
import org.minidns.dnsname.DnsName
import org.minidns.record.SRV
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ConcurrentHashMap
import javax.net.SocketFactory
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket

/**
 * TLS із першого байта (XEP-0368): таке з'єднання схоже на звичайний HTTPS і проходить там, де порт 5222 закрито.
 * Smack цього не вміє, тож записи `_xmpps-client` додаються до його власних, а сокет шифрується сам.
 */
internal object DirectTls {
  /** Порти, вказані людиною вручну, на яких TLS починається одразу. */
  private val PORTS = setOf(443, 5223)
  private const val PLAIN = "_xmpp-client._tcp."
  private const val DIRECT = "_xmpps-client._tcp."
  /** За назвою сервера: його порти з прямим TLS. */
  private val ports = ConcurrentHashMap<String, Set<Int>>()
  private val addresses: MutableSet<InetSocketAddress> = ConcurrentHashMap.newKeySet()

  private fun key(name: DnsName) = name.ace.lowercase().trimEnd('.')

  /** Android не вміє шукати записи SRV сам, це робить бібліотека [real]. */
  class Resolver(private val real: DNSResolver) : DNSResolver(false) {
    override fun lookupSrvRecords0(name: DnsName, failures: MutableList<RemoteConnectionEndpointLookupFailure>, mode: ConnectionConfiguration.DnssecMode): Collection<SRV>? {
      val usual = real.lookupSrvRecords(name, failures, mode)
      if (!key(name).startsWith(PLAIN)) return usual
      val direct = try {
        real.lookupSrvRecords(DnsName.from(DIRECT + key(name).removePrefix(PLAIN)), ArrayList(), mode).orEmpty().filter { it.isServiceAvailable }
      } catch (_: RuntimeException) { emptyList() }
      for ((host, records) in direct.groupBy { key(it.target) }) ports[host] = records.mapTo(HashSet()) { it.port }
      if (direct.isEmpty()) return usual
      // Крапка замість назви означає, що звичайного з'єднання сервер не має
      return usual.orEmpty().filter { it.isServiceAvailable } + direct
    }

    override fun lookupHostAddress0(name: DnsName, failures: MutableList<RemoteConnectionEndpointLookupFailure>, mode: ConnectionConfiguration.DnssecMode): List<InetAddress>? =
      real.lookupHostAddress(name, failures, mode)?.also { found -> for (port in ports[key(name)].orEmpty()) found.mapTo(addresses) { InetSocketAddress(it, port) } }
  }

  private val setUp by lazy {
    SmackConfiguration.getVersion()
    DNSUtil.getDNSResolver()?.let { DNSUtil.setDNSResolver(Resolver(it)) }
  }
  fun prepare() = setUp

  /** [port]: вказаний людиною або 0. */
  class Factory(private val domain: String, private val port: Int, private val trust: Trust, private val tls: TlsSocket) : SocketFactory() {
    override fun createSocket(): Socket = MaybeTls(domain, port, trust, tls)
    // Smack завжди з'єднує сокет сам
    override fun createSocket(host: String, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(host: InetAddress, port: Int): Socket = throw UnsupportedOperationException()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = throw UnsupportedOperationException()
  }

  /** Звичайний сокет або, за адресою з прямим TLS, оболонка зашифрованого. */
  private class MaybeTls(private val domain: String, private val manual: Int, private val trust: Trust, private val tls: TlsSocket) : Socket() {
    @Volatile private var secure: SSLSocket? = null

    override fun connect(endpoint: SocketAddress) = connect(endpoint, 0)

    override fun connect(endpoint: SocketAddress, timeout: Int) {
      val isGuess = manual in PORTS
      if (isGuess || endpoint in addresses) try {
        return connectSecurely(endpoint as InetSocketAddress, timeout)
      } catch (e: SSLException) {
        // На вказаному вручну порту може бути й звичайне з'єднання
        if (!isGuess || trust.rejected != null) throw e
      }
      super.connect(endpoint, timeout)
    }

    private fun connectSecurely(endpoint: InetSocketAddress, timeout: Int) {
      val plain = Socket()
      try {
        plain.connect(endpoint, timeout)
        plain.soTimeout = timeout
        val s = trust.socketFactory(domain).createSocket(plain, domain, endpoint.port, true) as SSLSocket
        s.enabledProtocols = TlsSocket.PROTOCOLS.filter { it in s.supportedProtocols }.toTypedArray()
        setProtocol(s)
        s.startHandshake()
        // Сертифікат має бути для домену адреси, а не для назви, яку повернув DNS
        if (!trust.hostnameVerifier.verify(domain, s.session)) throw SSLPeerUnverifiedException("The certificate isn’t for $domain")
        s.soTimeout = 0
        secure = s
        tls.socket = s
        tls.isDirect = true
      } catch (e: RuntimeException) {
        plain.close(); throw IOException(e)
      } catch (e: IOException) {
        plain.close(); throw e
      }
    }

    /** На одному порту можуть бути різні служби. */
    @SuppressLint("NewApi")
    private fun setProtocol(s: SSLSocket) {
      if (Build.VERSION.SDK_INT >= 29) s.sslParameters = s.sslParameters.also { it.applicationProtocols = arrayOf("xmpp-client") }
    }

    override fun getInputStream() = secure?.inputStream ?: super.getInputStream()!!
    override fun getOutputStream() = secure?.outputStream ?: super.getOutputStream()!!
    override fun isConnected() = secure != null || super.isConnected()
    override fun isClosed() = secure?.isClosed ?: super.isClosed()
    override fun getLocalAddress(): InetAddress = secure?.localAddress ?: super.getLocalAddress()
    override fun getInetAddress(): InetAddress? = secure?.inetAddress ?: super.getInetAddress()
    override fun getPort() = secure?.port ?: super.getPort()
    override fun close() { try { secure?.close() } finally { super.close() } }
  }
}
