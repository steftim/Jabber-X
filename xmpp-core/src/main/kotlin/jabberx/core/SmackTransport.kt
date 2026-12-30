package jabberx.core

import android.net.http.X509TrustManagerExtensions
import android.util.Log
import org.jivesoftware.smack.ConnectionConfiguration
import org.jivesoftware.smack.ConnectionListener
import org.jivesoftware.smack.SmackException
import org.jivesoftware.smack.XMPPConnection
import org.jivesoftware.smack.filter.StanzaTypeFilter
import org.jivesoftware.smack.packet.IQ
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.Presence
import org.jivesoftware.smack.packet.Stanza
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.StanzaError
import org.jivesoftware.smack.packet.XmlElement
import org.jivesoftware.smack.roster.Roster
import org.jivesoftware.smack.roster.RosterEntry
import org.jivesoftware.smack.roster.RosterListener
import org.jivesoftware.smack.roster.RosterLoadedListener
import org.jivesoftware.smack.sasl.SASLErrorException
import org.jivesoftware.smack.sm.predicates.ForEveryMessage
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration
import org.jivesoftware.smackx.carbons.packet.Carbon
import org.jivesoftware.smackx.carbons.packet.CarbonExtension
import org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements
import org.jivesoftware.smackx.csi.ClientStateIndicationManager
import org.jivesoftware.smackx.delay.packet.DelayInformation
import org.jivesoftware.smackx.disco.ServiceDiscoveryManager
import org.jivesoftware.smackx.hints.element.StoreHint
import org.jivesoftware.smackx.mam.element.MamElements
import org.jivesoftware.smackx.mam.element.MamFinIQ
import org.jivesoftware.smackx.mam.element.MamQueryIQ
import org.jivesoftware.smackx.mam.element.MamVersion
import org.jivesoftware.smackx.ping.PingManager
import org.jivesoftware.smackx.ping.packet.Ping
import org.jivesoftware.smackx.receipts.DeliveryReceipt
import org.jivesoftware.smackx.receipts.DeliveryReceiptManager
import org.jivesoftware.smackx.receipts.DeliveryReceiptRequest
import org.jivesoftware.smackx.rsm.packet.RSMSet
import org.jivesoftware.smackx.sid.element.StanzaIdElement
import org.jivesoftware.smackx.xdata.FormField
import org.jivesoftware.smackx.xdata.packet.DataForm
import org.jxmpp.jid.BareJid
import org.jxmpp.jid.Jid
import org.jxmpp.jid.impl.JidCreate
import org.jxmpp.util.XmppDateTime
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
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

  private val ownJid = JidCreate.entityBareFrom(credentials.jid)
  /** Відповіді архіву, які ще надходять: за номером запиту. */
  private val archived = ConcurrentHashMap<String, MutableList<MamElements.MamResultExtension>>()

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
    // Кінець сторінки архіву має оброблятися після її повідомлень, тому той самий впорядкований шлях
    c.addSyncStanzaListener({ stanza -> onIq(stanza as IQ) }, StanzaTypeFilter.IQ)
    // Підтвердження надсилає ядро: лише контактам і лише для збережених повідомлень
    DeliveryReceiptManager.getInstanceFor(c).autoReceiptMode = DeliveryReceiptManager.AutoReceiptMode.disabled
    ServiceDiscoveryManager.getInstanceFor(c).addFeature(ChatMarkersElements.NAMESPACE)
    c.addConnectionListener(object : ConnectionListener {
      override fun authenticated(connection: XMPPConnection, resumed: Boolean) {
        Log.i(TAG, if (resumed) "З'єднання відновлено" else "Нове з'єднання")
        archived.clear()
        // Без підтримки на сервері відповіддю буде помилка, вона нічого не змінює
        if (!resumed) connection.sendIqRequestAsync(Carbon.Enable())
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

  private fun isOwnAccount(jid: Jid?) = jid == null || jid.equals(ownJid)

  private fun onMessage(message: Message) {
    // Копії та архів приймаються лише від власного сервера, інакше будь-хто міг би підробити чужі повідомлення
    val result = MamElements.MamResultExtension.from(message)
    if (result != null) {
      if (isOwnAccount(message.from)) archived[result.queryId.orEmpty()]?.add(result)
      return
    }
    val carbon = CarbonExtension.from(message)
    if (carbon != null) {
      if (message.from?.equals(ownJid) != true) return
      val copy = carbon.forwarded.forwardedStanza
      parse(copy, carbon.forwarded.delayInformation, "", isCarbon = true)?.let(listener::onMessage)
      return
    }
    if (message.type == Message.Type.error) {
      listener.onRejected(message.stanzaId.orEmpty(), message.error?.let { it.descriptiveText ?: it.condition.toString() } ?: "error")
      return
    }
    parse(message, null, "")?.let(listener::onMessage)
  }

  /** Повертає null, якщо станза не стосується особистого чату. */
  private fun parse(message: Message, forwardDelay: DelayInformation?, archiveId: String, isCarbon: Boolean = false): ChatMessage? {
    // Кімнати з'являться на етапі 4
    if (message.type != Message.Type.chat && message.type != Message.Type.normal) return null
    val outgoing = message.from == null || message.from.asBareJid().equals(ownJid)
    val peer = (if (outgoing) message.to else message.from)?.asBareJid() ?: ownJid
    val body = message.body.orEmpty()
    val delivered = DeliveryReceipt.from(message)?.id ?: ChatMarkersElements.ReceivedExtension.from(message)?.id
    val displayed = ChatMarkersElements.DisplayedExtension.from(message)?.id
    if (body.isEmpty() && delivered == null && displayed == null) return null
    // Номеру вірять, лише якщо його поставив наш сервер
    val sid = archiveId.ifEmpty {
      message.getExtensions(StanzaIdElement::class.java).firstOrNull { it.by == credentials.jid }?.id.orEmpty()
    }
    val stamp = (forwardDelay ?: DelayInformation.from(message))?.stamp?.time
    return ChatMessage(
      peer.toString(), outgoing, message.stanzaId.orEmpty(), sid, body, stamp ?: System.currentTimeMillis(),
      delayed = stamp != null && !isCarbon,
      wantsReceipt = !isCarbon && DeliveryReceiptRequest.from(message) != null,
      markable = ChatMarkersElements.MarkableExtension.from(message) != null,
      deliveredId = delivered.orEmpty(), displayedId = displayed.orEmpty(),
    )
  }

  override fun queryArchive(query: ArchiveQuery) = run("queryArchive") {
    val version = MamVersion.MAM2
    val form = DataForm.builder(DataForm.Type.submit).addField(FormField.buildHiddenFormType(version.namespace))
    query.with?.let { form.addField(FormField.jidSingleBuilder("with").setValue(bare(it)).build()) }
    if (query.startMillis > 0) {
      form.addField(FormField.builder("start").setValue(XmppDateTime.formatXEP0082Date(Date(query.startMillis))).build())
    }
    val iq = MamQueryIQ(version, query.id, form.build())
    iq.type = IQ.Type.set
    iq.stanzaId = query.id
    iq.addExtension(RSMSet(query.after, query.before, -1, -1, null, query.limit, null, -1))
    archived[query.id] = Collections.synchronizedList(ArrayList())
    try {
      connection.sendStanza(iq)
    } catch (e: Exception) {
      archived.remove(query.id)
      listener.onArchiveFailed(query.id, ArchiveFailure.NO_ANSWER)
      throw e
    }
  }

  private fun onIq(iq: IQ) {
    if (iq.type != IQ.Type.result && iq.type != IQ.Type.error || !isOwnAccount(iq.from)) return
    val id = iq.stanzaId ?: return
    val results = archived.remove(id) ?: return
    if (iq !is MamFinIQ) {
      val expired = iq.error?.condition == StanzaError.Condition.item_not_found
      Log.w(TAG, "Архів: ${iq.error?.condition}")
      listener.onArchiveFailed(id, if (expired) ArchiveFailure.EXPIRED else ArchiveFailure.REFUSED)
      return
    }
    val messages = results.mapNotNull { r ->
      try {
        parse(r.forwarded.forwardedStanza, r.forwarded.delayInformation, r.id)
      } catch (e: RuntimeException) {
        Log.w(TAG, "Архів, запис ${r.id}: ${e.message}")
        null
      }
    }
    listener.onArchivePage(id, ArchivePage(messages, iq.rsmSet?.first.orEmpty(), iq.rsmSet?.last.orEmpty(), iq.isComplete))
  }

  override fun sendMessage(to: String, stanzaId: String, body: String) = run("sendMessage") {
    val message = StanzaBuilder.buildMessage(stanzaId)
      .to(JidCreate.bareFrom(to)).ofType(Message.Type.chat).setBody(body)
    if (to != credentials.jid) {
      message.addExtension(DeliveryReceiptRequest()).addExtension(ChatMarkersElements.MarkableExtension.INSTANCE)
    }
    try {
      connection.sendStanza(message.build() as Stanza)
    } catch (e: Exception) {
      listener.onNotSent(stanzaId)
      throw e
    }
    if (!connection.isSmEnabled) listener.onAccepted(stanzaId)
  }

  override fun sendDelivered(to: String, stanzaId: String) = sendMark("sendDelivered", to, DeliveryReceipt(stanzaId))
  override fun sendDisplayed(to: String, stanzaId: String) =
    sendMark("sendDisplayed", to, ChatMarkersElements.DisplayedExtension(stanzaId))

  // Позначка має потрапити в архів, щоб про неї дізналися й інші пристрої
  private fun sendMark(name: String, to: String, mark: XmlElement) = run(name) {
    connection.sendStanza(
      connection.stanzaFactory.buildMessageStanza().to(bare(to)).ofType(Message.Type.chat)
        .addExtension(mark).addExtension(StoreHint.INSTANCE).build()
    )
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
