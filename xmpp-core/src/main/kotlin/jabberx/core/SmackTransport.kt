package jabberx.core

import android.net.http.X509TrustManagerExtensions
import android.util.Log
import org.jivesoftware.smack.ConnectionConfiguration
import org.jivesoftware.smack.ConnectionListener
import org.jivesoftware.smack.SmackException
import org.jivesoftware.smack.XMPPConnection
import org.jivesoftware.smack.filter.StanzaTypeFilter
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.Presence
import org.jivesoftware.smack.packet.Stanza
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.roster.Roster
import org.jivesoftware.smack.roster.RosterEntry
import org.jivesoftware.smack.roster.RosterListener
import org.jivesoftware.smack.roster.RosterLoadedListener
import org.jivesoftware.smack.sasl.SASLErrorException
import org.jivesoftware.smack.sm.predicates.ForEveryMessage
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration
import org.jivesoftware.smackx.csi.ClientStateIndicationManager
import org.jivesoftware.smackx.delay.packet.DelayInformation
import org.jivesoftware.smackx.ping.PingManager
import org.jivesoftware.smackx.ping.packet.Ping
import org.jxmpp.jid.BareJid
import org.jxmpp.jid.Jid
import org.jxmpp.jid.impl.JidCreate
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** З'єднання на бібліотеці Smack. TLS обов'язковий, відкритого тексту не буває. */
class SmackTransport(private val credentials: Credentials, private val listener: TransportListener) : Transport {
  private val io = Executors.newSingleThreadExecutor { Thread(it, "jabberx-io").apply { isDaemon = true } }
  @Volatile private var closed = false
  /** Про невдачу з'єднання повідомляє сам [connect]: лише він знає її причину. */
  @Volatile private var connecting = false
  /** Відбиток сертифіката, який не пройшов перевірку під час останнього з'єднання. */
  @Volatile private var rejectedCertificate: String? = null

  private val connection: XMPPTCPConnection by lazy(::createConnection)
  private val roster: Roster by lazy { Roster.getInstanceFor(connection) }

  private fun run(name: String, block: () -> Unit) {
    try {
      io.execute {
        try {
          block()
        } catch (e: Exception) {
          Log.w(TAG, "$name: ${e.javaClass.simpleName}: ${e.message}")
        }
      }
    } catch (_: RejectedExecutionException) { }
  }

  override fun connect() = run("connect") {
    if (closed || connection.isAuthenticated) return@run
    rejectedCertificate = null
    connecting = true
    try {
      if (!connection.isConnected) connection.connect()
      connection.login()
    } catch (e: Exception) {
      connection.instantShutdown()
      Log.w(TAG, "З'єднання не вдалося: ${e.javaClass.simpleName}: ${e.message}")
      val certificate = rejectedCertificate
      if (!closed) listener.onOffline(
        when {
          certificate != null -> ConnectFailure.UntrustedCertificate(certificate)
          e is SASLErrorException -> ConnectFailure.BadCredentials
          e is SmackException.NoEndpointsDiscoveredException -> ConnectFailure.Other("server not found")
          e is SmackException.EndpointConnectionException -> ConnectFailure.Other(
            if (e.connectionExceptions.isEmpty()) "server not found" else "server is not responding"
          )
          else -> ConnectFailure.Other(e.message ?: e.javaClass.simpleName)
        }
      )
    } finally {
      connecting = false
    }
  }

  private fun createConnection(): XMPPTCPConnection {
    val jid = JidCreate.entityBareFrom(credentials.jid)
    val config = XMPPTCPConnectionConfiguration.builder()
      .setXmppDomain(jid.asDomainBareJid())
      .setUsernameAndPassword(jid.localpart.asUnescapedString(), credentials.password)
      .setResource(credentials.resource)
      .setSecurityMode(ConnectionConfiguration.SecurityMode.required)
      .setCustomX509TrustManager(trustManager(jid.domain.toString()))
      .setHostnameVerifier(HostnameVerifier { host, session ->
        val leaf = session.peerCertificates.firstOrNull() as? X509Certificate
        isPinned(leaf) || HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session).also {
          if (!it) rejectedCertificate = leaf?.let(::fingerprint)
        }
      })
      .setConnectTimeout(20_000)
      .setSendPresence(false)
      .apply {
        if (credentials.host.isNotEmpty()) setHost(credentials.host).setPort(credentials.port)
      }
      .build()

    val c = XMPPTCPConnection(config)
    c.setUseStreamManagement(true)
    c.setUseStreamManagementResumption(true)
    c.addRequestAckPredicate(ForEveryMessage.INSTANCE)
    c.addStanzaAcknowledgedListener { stanza -> if (stanza is Message) stanza.stanzaId?.let(listener::onAccepted) }

    val roster = Roster.getInstanceFor(c)
    roster.subscriptionMode = Roster.SubscriptionMode.manual
    roster.addSubscribeListener { from, _ ->
      listener.onSubscriptionRequest(from.asBareJid().toString())
      null
    }
    roster.addRosterLoadedListener(object : RosterLoadedListener {
      override fun onRosterLoaded(roster: Roster) = publishRoster(roster)
      override fun onRosterLoadingFailed(exception: Exception) {
        Log.w(TAG, "Список контактів не завантажено: ${exception.message}")
      }
    })
    roster.addRosterListener(object : RosterListener {
      override fun entriesAdded(addresses: Collection<Jid>) = publishRoster(roster)
      override fun entriesUpdated(addresses: Collection<Jid>) = publishRoster(roster)
      override fun entriesDeleted(addresses: Collection<Jid>) = publishRoster(roster)
      override fun presenceChanged(presence: Presence) {
        val jid = presence.from?.asBareJid() ?: return
        listener.onPresence(jid.toString(), roster.getPresence(jid).isAvailable)
      }
    })

    c.addSyncStanzaListener({ stanza -> onMessage(stanza as Message) }, StanzaTypeFilter.MESSAGE)
    c.addConnectionListener(object : ConnectionListener {
      override fun authenticated(connection: XMPPConnection, resumed: Boolean) {
        // Присутність надсилається останньою: після неї сервер віддає накопичені повідомлення
        if (!resumed) connection.sendStanza(connection.stanzaFactory.buildPresenceStanza().ofType(Presence.Type.available).build())
        listener.onOnline(resumed)
      }
      override fun connectionClosed() { if (!closed && !connecting) listener.onOffline(null) }
      override fun connectionClosedOnError(e: Exception) {
        Log.w(TAG, "З'єднання розірвано: ${e.message}")
        if (!closed && !connecting) listener.onOffline(ConnectFailure.Other(e.message ?: e.javaClass.simpleName))
      }
    })
    return c
  }

  private fun publishRoster(roster: Roster) = listener.onRoster(roster.entries.map(::rosterItem))

  private fun rosterItem(e: RosterEntry) = RosterItem(e.jid.toString(), e.name.orEmpty(), e.canSeeHisPresence())

  private fun onMessage(message: Message) {
    val from = message.from?.asBareJid() ?: return
    val stanzaId = message.stanzaId.orEmpty()
    if (message.type == Message.Type.error) {
      listener.onRejected(stanzaId, message.error?.let { it.descriptiveText ?: it.condition.toString() } ?: "error")
      return
    }
    // Кімнати з'являться на етапі 4
    if (message.type != Message.Type.chat && message.type != Message.Type.normal) return
    val body = message.body
    if (body.isNullOrEmpty()) return
    val sent = DelayInformation.from(message)?.stamp?.time ?: System.currentTimeMillis()
    listener.onMessage(from.toString(), stanzaId, body, sent)
  }

  override fun sendMessage(to: String, stanzaId: String, body: String) = run("sendMessage") {
    val message = StanzaBuilder.buildMessage(stanzaId)
      .to(JidCreate.bareFrom(to)).ofType(Message.Type.chat).setBody(body).build()
    try {
      connection.sendStanza(message as Stanza)
    } catch (e: Exception) {
      listener.onNotSent(stanzaId)
      throw e
    }
    if (!connection.isSmEnabled) listener.onAccepted(stanzaId)
  }

  private fun bare(jid: String): BareJid = JidCreate.bareFrom(jid)

  override fun addContact(jid: String, name: String) = run("addContact") {
    roster.createItemAndRequestSubscription(bare(jid), name, null)
  }

  override fun removeContact(jid: String) = run("removeContact") {
    roster.getEntry(bare(jid))?.let(roster::removeEntry)
  }

  override fun approveSubscription(jid: String) = run("approve") {
    connection.sendStanza(connection.stanzaFactory.buildPresenceStanza().to(bare(jid)).ofType(Presence.Type.subscribed).build())
  }

  override fun setActive(active: Boolean) = run("setActive") {
    if (connection.isAuthenticated && ClientStateIndicationManager.isSupported(connection)) {
      if (active) {
        ClientStateIndicationManager.active(connection)
      } else {
        ClientStateIndicationManager.inactive(connection)
        // Prosody з цієї миті притримує запис у сокет разом із тим, що вже стояло в черзі.
        // Відповідь на ping важлива, тож сервер одразу віддає накопичене.
        connection.sendStanza(Ping(connection.xmppServiceDomain))
      }
    }
  }

  override fun ping() = run("ping") {
    if (connection.isAuthenticated && !PingManager.getInstanceFor(connection).pingMyServer(false, 15_000)) shutdown()
  }

  override fun drop() = run("drop") { if (connection.isConnected) shutdown() }

  // Без </stream>, інакше сервер завершить сесію і відновити її не вийде
  private fun shutdown() {
    connection.instantShutdown()
    if (!closed) listener.onOffline(ConnectFailure.Other("Connection lost"))
  }

  override fun close() {
    closed = true
    run("close") { if (connection.isConnected) connection.disconnect() }
    io.shutdown()
  }

  // Сертифікати

  private fun fingerprint(certificate: X509Certificate) =
    MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

  private fun isPinned(leaf: X509Certificate?) =
    leaf != null && credentials.certificate.isNotEmpty() && fingerprint(leaf) == credentials.certificate

  @Suppress("CustomX509TrustManager")
  private fun trustManager(domain: String): X509TrustManager {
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
          rejectedCertificate = chain.firstOrNull()?.let(::fingerprint)
          throw e
        }
      }
    }
  }
}
