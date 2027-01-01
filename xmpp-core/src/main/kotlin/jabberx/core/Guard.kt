package jabberx.core

import android.annotation.SuppressLint
import android.net.ssl.SSLSockets
import android.os.Build
import android.util.Log
import org.jivesoftware.smack.SASLAuthentication
import org.jivesoftware.smack.SmackConfiguration
import org.jivesoftware.smack.packet.ExtensionElement
import org.jivesoftware.smack.packet.Mechanisms
import org.jivesoftware.smack.packet.XmlElement
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
import org.jivesoftware.smack.provider.ExtensionElementProvider
import org.jivesoftware.smack.provider.ProviderManager
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration
import org.jivesoftware.smack.util.XmlStringBuilder
import org.jivesoftware.smack.xml.XmlPullParser
import org.jxmpp.JxmppContext
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLContextSpi
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.xml.namespace.QName

/** Що вже відомо про захист входу: зникнути він не може, інакше посередник просто сховав би його. */
data class Guard(
  /** Сервер уміє перевіряти пароль, не бачачи його; відкритим його більше не отримає. */
  val isScram: Boolean = false,
  val rule: Rule = Rule.NEW,
) {
  enum class Rule {
    /** Перший вхід: невдачу прив'язки видно людині. */
    NEW,
    /** Обліковий запис уже працював без прив'язки: якщо з нею не виходить, вона вимикається. */
    TRY,
    /** Прив'язка вже працювала, отже обов'язкова. */
    REQUIRED,
    /** Сервер заявляє про неї, але вона в нього не працює. */
    OFF,
  }

  override fun toString() = "$isScram $rule"

  companion object {
    fun parse(text: String?) = text?.split(' ')?.takeIf { it.size == 2 }?.let { (scram, rule) -> Rule.entries.find { it.name == rule }?.let { Guard(scram == "true", it) } } ?: Guard(rule = Rule.TRY)
  }
}

/** Захист, із яким вхід відбувався раніше, зник. */
internal class Unprotected : Exception("The sign-in protection is gone")
/** Сервер відмовив, і причиною може бути як пароль, так і посередник у з'єднанні. */
internal class BindingRefused : Exception("The server refused the channel binding")

/**
 * Прив'язка входу до з'єднання TLS (RFC 5802): посередник із чужим, але довіреним сертифікатом увійти не зможе.
 * За зразком Binding.kt із Homin (Blackflexxy, GPL-3.0). [header]: початок першого повідомлення SCRAM.
 */
internal class Binding(val header: String, val data: ByteArray) {
  val isUsed get() = data.isNotEmpty()
  /** Серверові сказано про прив'язку, тож відмовити він міг саме через неї. */
  val isTold get() = header != NONE.header

  companion object {
    const val PLUS = "-PLUS"
    const val ELEMENT = "sasl-channel-binding"
    const val NAMESPACE = "urn:xmpp:sasl-cb:0"
    private const val EXPORTER = "tls-exporter"
    private const val END_POINT = "tls-server-end-point"
    val NONE = Binding("n,,", ByteArray(0))
    val NOT_OFFERED = Binding("y,,", ByteArray(0))

    /** [types]: види прив'язки, про які сервер повідомив (XEP-0440); невідомі не вгадуються: помилка була б схожа на хибний пароль. */
    fun choose(rule: Guard.Rule, mechanisms: Collection<String>, types: Collection<String>, exporter: () -> ByteArray?, endPoint: () -> ByteArray?): Binding {
      if (rule == Guard.Rule.OFF) return NONE
      if (mechanisms.none { it in Scram.PLUS_NAMES }) return if (rule == Guard.Rule.NEW && types.isEmpty()) NOT_OFFERED else NONE
      for ((type, read) in listOf(EXPORTER to exporter, END_POINT to endPoint)) if (type in types) read()?.let { return Binding("p=$type,,", it) }
      return NONE
    }

    /** Ключі TLS 1.3 (RFC 9266); застосункам їх дає лише новий Android. */
    @SuppressLint("NewApi")
    fun export(socket: SSLSocket): ByteArray? {
      if (Build.VERSION.SDK_INT < 37 || socket.session.protocol != "TLSv1.3") return null
      return try { SSLSockets.exportKeyingMaterial(socket, "EXPORTER-Channel-Binding", ByteArray(0), 32) } catch (e: Exception) { Log.w(TAG, "Ключі TLS: ${e.message}"); null } catch (_: LinkageError) { null }
    }

    /** Відбиток сертифіката сервера (RFC 5929); null, якщо стандарт не визначає, яким він має бути. */
    fun endPoint(certificate: X509Certificate): ByteArray? {
      val name = certificate.sigAlgName.uppercase(Locale.ROOT).replace("-", "")
      val hash = when (name.substringBefore("WITH", "")) { "MD5", "SHA1", "SHA256" -> "SHA-256"; "SHA384" -> "SHA-384"; "SHA512" -> "SHA-512"; else -> return null }
      return MessageDigest.getInstance(hash).digest(certificate.encoded)
    }
  }
}

/** Види прив'язки, які вміє сервер. */
internal class BindingTypes(val types: List<String>) : ExtensionElement {
  override fun getElementName() = Binding.ELEMENT
  override fun getNamespace() = Binding.NAMESPACE
  override fun toXML(environment: XmlEnvironment): XmlStringBuilder = XmlStringBuilder(this).closeEmptyElement()

  object Provider : ExtensionElementProvider<BindingTypes>() {
    override fun parse(parser: XmlPullParser, initialDepth: Int, environment: XmlEnvironment?, context: JxmppContext?) =
      BindingTypes(StandardExtensionElementProvider.INSTANCE.parse(parser).getElements("channel-binding").orEmpty().mapNotNull { it.getAttributeValue("type") })
  }
}

/** Запам'ятовує сокет TLS, якого Smack не показує. */
internal class TlsSocket {
  @Volatile var socket: SSLSocket? = null
  /** TLS почався ще до XMPP, і Smack про нього не знає. */
  @Volatile var isDirect = false

  fun reset() { socket = null; isDirect = false }

  fun context(): SSLContext {
    val real = SSLContext.getInstance("TLS") // ініціалізує Smack
    return object : SSLContext(Spi(real), real.provider, real.protocol) {}
  }

  private inner class Spi(private val real: SSLContext) : SSLContextSpi() {
    override fun engineInit(keys: Array<KeyManager>?, trust: Array<TrustManager>?, random: SecureRandom?) = real.init(keys, trust, random)
    override fun engineGetSocketFactory(): SSLSocketFactory = Factory(real.socketFactory)
    override fun engineGetServerSocketFactory() = real.serverSocketFactory
    override fun engineCreateSSLEngine() = real.createSSLEngine()
    override fun engineCreateSSLEngine(host: String?, port: Int) = real.createSSLEngine(host, port)
    override fun engineGetServerSessionContext() = real.serverSessionContext
    override fun engineGetClientSessionContext() = real.clientSessionContext
  }

  private inner class Factory(private val real: SSLSocketFactory) : SSLSocketFactory() {
    private fun keep(s: Socket) = s.also { socket = it as? SSLSocket }
    override fun getDefaultCipherSuites(): Array<String> = real.defaultCipherSuites
    override fun getSupportedCipherSuites(): Array<String> = real.supportedCipherSuites
    override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean) = keep(real.createSocket(s, host, port, autoClose))
    override fun createSocket(host: String?, port: Int) = keep(real.createSocket(host, port))
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int) = keep(real.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress?, port: Int) = keep(real.createSocket(host, port))
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int) = keep(real.createSocket(address, port, localAddress, localPort))
  }

  companion object {
    /** Старіші мають відомі вади. */
    val PROTOCOLS = arrayOf("TLSv1.3", "TLSv1.2")
  }
}

/** З'єднання Smack, яке знає про прив'язку. */
internal class GuardedConnection(configuration: XMPPTCPConnectionConfiguration, private val tls: TlsSocket) : XMPPTCPConnection(configuration) {
  @Volatile var binding = Binding.NONE
    private set

  val mechanisms: Collection<String> get() = super.getFeature<Mechanisms>(Mechanisms.QNAME)?.mechanisms.orEmpty()

  override fun isSecureConnection() = tls.isDirect || super.isSecureConnection()

  /** Після кожного з'єднання, перед входом. */
  fun chooseBinding(rule: Guard.Rule) {
    val socket = tls.socket
    val types = super.getFeature<BindingTypes>(QName(Binding.NAMESPACE, Binding.ELEMENT))?.types.orEmpty()
    binding = if (socket == null) Binding.NONE else Binding.choose(rule, mechanisms, types, { Binding.export(socket) }) {
      (socket.session.peerCertificates.firstOrNull() as? X509Certificate)?.let(Binding::endPoint)
    }
  }

  /** Smack бере найкращий спільний спосіб, тож ті, якими зараз не скористатися, він бачити не повинен. */
  @Suppress("UNCHECKED_CAST")
  override fun <F : XmlElement?> getFeature(name: QName): F? {
    val feature = super.getFeature<F>(name)
    return if (feature is Mechanisms && !binding.isUsed) Mechanisms(feature.mechanisms.filter { it !in Scram.PLUS_NAMES }) as F else feature
  }

  companion object {
    private val setUp by lazy {
      SmackConfiguration.getVersion() // завантажує Smack разом з його власними способами входу
      SASLAuthentication.getRegisterdSASLMechanisms().filterValues { it.startsWith("SCRAM-") }.keys.forEach(SASLAuthentication::unregisterSASLMechanism)
      Scram.all().forEach(SASLAuthentication::registerSASLMechanism)
      SASLAuthentication.unBlacklistSASLMechanism("SCRAM-SHA-1-PLUS")
      ProviderManager.addStreamFeatureProvider(Binding.ELEMENT, Binding.NAMESPACE, BindingTypes.Provider)
    }
    fun prepare() = setUp
  }
}
