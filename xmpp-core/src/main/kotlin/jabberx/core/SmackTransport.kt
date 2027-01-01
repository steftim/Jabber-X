package jabberx.core

import android.util.Log
import org.jivesoftware.smack.XMPPException
import org.jivesoftware.smack.ConnectionConfiguration
import org.jivesoftware.smack.ConnectionListener
import org.jivesoftware.smack.SmackException
import org.jivesoftware.smack.XMPPConnection
import org.jivesoftware.smack.filter.StanzaTypeFilter
import org.jivesoftware.smack.packet.IQ
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.Presence
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.Stanza
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.StanzaError
import org.jivesoftware.smack.packet.XmlElement
import org.jivesoftware.smack.roster.Roster
import org.jivesoftware.smack.roster.RosterEntry
import org.jivesoftware.smack.roster.RosterListener
import org.jivesoftware.smack.roster.RosterLoadedListener
import org.jivesoftware.smack.sasl.SASLError
import org.jivesoftware.smack.sasl.SASLErrorException
import org.jivesoftware.smack.sasl.SASLMechanism
import org.jivesoftware.smack.sm.predicates.ForEveryMessage
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.tcp.XMPPTCPConnectionConfiguration
import org.jivesoftware.smackx.blocking.BlockingCommandManager
import org.jivesoftware.smackx.carbons.packet.Carbon
import org.jivesoftware.smackx.carbons.packet.CarbonExtension
import org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements
import org.jivesoftware.smackx.csi.ClientStateIndicationManager
import org.jivesoftware.smackx.delay.packet.DelayInformation
import org.jivesoftware.smackx.disco.ServiceDiscoveryManager
import org.jivesoftware.smackx.disco.packet.DiscoverInfo
import org.jivesoftware.smackx.hints.element.StoreHint
import org.jivesoftware.smackx.httpfileupload.HttpFileUploadManager
import org.jivesoftware.smackx.iqregister.AccountManager
import org.jivesoftware.smackx.mam.element.MamElements
import org.jivesoftware.smackx.mam.element.MamFinIQ
import org.jivesoftware.smackx.mam.element.MamQueryIQ
import org.jivesoftware.smackx.mam.element.MamVersion
import org.jivesoftware.smackx.muc.packet.MUCUser
import org.jivesoftware.smackx.ping.PingManager
import org.jivesoftware.smackx.ping.packet.Ping
import org.jivesoftware.smackx.push_notifications.PushNotificationsManager
import org.jivesoftware.smackx.receipts.DeliveryReceipt
import org.jivesoftware.smackx.receipts.DeliveryReceiptManager
import org.jivesoftware.smackx.receipts.DeliveryReceiptRequest
import org.jivesoftware.smackx.rsm.packet.RSMSet
import org.jivesoftware.smackx.sid.element.OriginIdElement
import org.jivesoftware.smackx.sid.element.StanzaIdElement
import org.jivesoftware.smackx.xdata.FormField
import org.jivesoftware.smackx.xdata.packet.DataForm
import org.jxmpp.jid.BareJid
import org.jxmpp.jid.Jid
import org.jxmpp.jid.impl.JidCreate
import org.jxmpp.jid.parts.Resourcepart
import org.jxmpp.util.XmppDateTime
import org.jivesoftware.smack.iqrequest.AbstractIqRequestHandler
import org.jivesoftware.smack.iqrequest.IQRequestHandler
import org.jivesoftware.smack.packet.IqData
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.provider.IqProvider
import org.jivesoftware.smack.provider.ProviderManager
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
import org.jivesoftware.smack.xml.XmlPullParser
import org.jxmpp.JxmppContext
import org.minidns.dnsname.DnsName
import java.util.Collections
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Відмови, які не залежать від прив'язки входу до з'єднання. */
private val UNRELATED = setOf(SASLError.account_disabled, SASLError.credentials_expired, SASLError.temporary_auth_failure, SASLError.aborted)

/** З'єднання на бібліотеці Smack. TLS обов'язковий, відкритого тексту не буває. */
class SmackTransport(private val credentials: Credentials, private val listener: TransportListener) : Transport {
  private val io = Executors.newSingleThreadExecutor { Thread(it, "jabberx-io").apply { isDaemon = true } }
  @Volatile private var closed = false
  /** Про невдачу з'єднання повідомляє сам [connect]: лише він знає її причину. */
  @Volatile private var connecting = false
  private val trust = Trust(credentials.certificate)
  private val tls = TlsSocket()
  @Volatile private var guard = credentials.guard
  init { GuardedConnection.prepare(); DirectTls.prepare(); Annotations.register(); ProviderManager.addIQProvider("services", EXTERNAL, ServicesProvider) }

  private val ownJid = JidCreate.entityBareFrom(credentials.jid)
  /** Відповіді архіву, які ще надходять: за номером запиту. */
  private val archived = ConcurrentHashMap<String, Archive>()

  /** [room]: чий це архів; null: власний. Відповіді від інших адрес відкидаються. */
  private inner class Archive(val room: BareJid?) {
    val results: MutableList<MamElements.MamResultExtension> = Collections.synchronizedList(ArrayList())
    fun isFrom(jid: Jid?) = if (room != null) jid?.equals(room) == true else isOwnAccount(jid)
  }

  private val connection: GuardedConnection by lazy(::createConnection)
  private val rooms by lazy { Rooms(connection, credentials.jid, listener) }
  private val feeds get() = rooms.feeds
  /** Для запитів, які чекають на відповідь: вони не повинні затримувати надсилання. */
  private val slow = Executors.newCachedThreadPool { Thread(it, "jabberx-ask").apply { isDaemon = true } }
  private val roster: Roster by lazy { Roster.getInstanceFor(connection) }

  /** [failed] отримує причину, якщо [block] не вдалося виконати. */
  private fun run(name: String, failed: (String) -> Unit = {}, block: () -> Unit) {
    try {
      io.execute {
        try {
          block()
        } catch (e: Exception) {
          Log.w(TAG, "$name: ${e.javaClass.simpleName}: ${e.message}")
          failed(e.message ?: e.javaClass.simpleName)
        }
      }
    } catch (_: RejectedExecutionException) {
      failed("closed")
    }
  }

  private inline fun ask(crossinline block: () -> Unit, crossinline failed: (String) -> Unit) {
    try {
      slow.execute {
        try {
          block()
        } catch (e: Exception) {
          Log.w(TAG, "${e.javaClass.simpleName}: ${e.message}")
          failed(e.message ?: e.javaClass.simpleName)
        }
      }
    } catch (_: RejectedExecutionException) {
      failed("closed")
    }
  }

  override fun connect() = run("connect") {
    if (closed || connection.isAuthenticated) return@run
    trust.rejected = null
    connecting = true
    try {
      logIn()
    } catch (e: Exception) {
      connection.instantShutdown()
      Log.w(TAG, "З'єднання не вдалося: ${e.javaClass.simpleName}: ${e.message}")
      val certificate = trust.rejected
      if (!closed) listener.onOffline(
        when {
          certificate != null -> ConnectFailure.UntrustedCertificate(certificate)
          e is SASLErrorException -> ConnectFailure.BadCredentials
          e is Unprotected -> ConnectFailure.Unprotected
          e is BindingRefused -> ConnectFailure.BindingRefused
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

  private fun logIn() {
    if (!connection.isConnected) { tls.reset(); connection.connect() }
    val rule = guard.rule
    connection.chooseBinding(rule)
    val binding = connection.binding
    if (rule == Guard.Rule.REQUIRED && !binding.isUsed || guard.isScram && connection.mechanisms.none { it in Scram.NAMES || it in Scram.PLUS_NAMES }) throw Unprotected()
    try {
      connection.login(ownJid.localpart.asUnescapedString(), password, Resourcepart.from(credentials.resource))
    } catch (e: SASLErrorException) {
      if (!binding.isTold || e.saslFailure.saslError in UNRELATED) throw e
      if (rule == Guard.Rule.NEW) throw BindingRefused()
      if (rule != Guard.Rule.TRY) throw e
      // Сервер за посередником, який сам веде TLS: прив'язка не зійдеться ніколи
      Log.w(TAG, "Прив'язка входу не діє, повторюю без неї")
      connection.instantShutdown()
      guard = guard.copy(rule = Guard.Rule.OFF)
      try { return logIn() } catch (again: Exception) { guard = guard.copy(rule = rule); throw again }
    }
    val method = connection.usedSaslMechansism.orEmpty()
    guard = Guard(guard.isScram || method.startsWith("SCRAM"), if (binding.isUsed) Guard.Rule.REQUIRED else if (rule == Guard.Rule.NEW) Guard.Rule.TRY else rule)
    listener.onGuard(guard, listOfNotNull(method, tls.socket?.session?.protocol?.let { if (tls.isDirect) "direct $it" else it }).joinToString(", "))
  }

  @Volatile private var password = credentials.password

  override fun usePassword(password: String) { this.password = password }

  override fun changePassword(password: String, done: (error: String?, isUnknown: Boolean) -> Unit) = ask({
    try {
      AccountManager.getInstance(connection).changePassword(password)
      this.password = password
      done(null, false)
    } catch (e: XMPPException.XMPPErrorException) {
      done(e.stanzaError?.descriptiveText?.ifEmpty { null } ?: e.stanzaError?.condition?.toString() ?: "The server refused to change the password", false)
    } catch (e: SmackException.NotConnectedException) {
      done(null, true)
    } catch (e: SmackException.NoResponseException) {
      done(null, true)
    }
  }, { done(it, false) })

  override fun resetGuard() = run("resetGuard") { guard = Guard(rule = Guard.Rule.TRY) }

  private fun createConnection(): GuardedConnection {
    val jid = JidCreate.entityBareFrom(credentials.jid)
    val domain = try { DnsName.from(jid.domain.toString()).ace } catch (_: RuntimeException) { jid.domain.toString() }
    val config = XMPPTCPConnectionConfiguration.builder()
      .setXmppDomain(jid.asDomainBareJid())
      .setUsernameAndPassword(jid.localpart.asUnescapedString(), credentials.password)
      .setResource(credentials.resource)
      .setSecurityMode(ConnectionConfiguration.SecurityMode.required)
      .setCustomX509TrustManager(trust.manager(jid.domain.toString()))
      .setHostnameVerifier(trust.hostnameVerifier)
      .setSslContextFactory(tls::context)
      .setEnabledSSLProtocols(TlsSocket.PROTOCOLS)
      .setSocketFactory(DirectTls.Factory(domain, if (credentials.host.isEmpty()) 0 else credentials.port, trust, tls))
      .apply { for (name in Scram.PLUS_NAMES + Scram.NAMES + SASLMechanism.PLAIN) addEnabledSaslMechanism(name) }
      .setConnectTimeout(20_000)
      .setSendPresence(false)
      .apply {
        if (credentials.host.isNotEmpty()) setHost(credentials.host).setPort(credentials.port)
      }
      .build()

    val c = GuardedConnection(config, tls)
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
    c.addSyncStanzaListener({ stanza ->
      val p = stanza as Presence
      if (!rooms.onPresence(p)) {
        rooms.onVCardHash(p)
        val from = p.from?.asBareJid()
        if (from != null && p.type == Presence.Type.available) PgpXml.signed(p)?.let { listener.onSigned(from.toString(), it, p.status.orEmpty()) }
      }
    }, StanzaTypeFilter.PRESENCE)
    // Кінець сторінки архіву має оброблятися після її повідомлень, тому той самий впорядкований шлях
    c.addSyncStanzaListener({ stanza -> onIq(stanza as IQ) }, StanzaTypeFilter.IQ)
    // Підтвердження надсилає ядро: лише контактам і лише для збережених повідомлень
    DeliveryReceiptManager.getInstanceFor(c).autoReceiptMode = DeliveryReceiptManager.AutoReceiptMode.disabled
    ServiceDiscoveryManager.getInstanceFor(c).apply {
      // Без цього інші клієнти показують назву бібліотеки
      setIdentity(DiscoverInfo.Identity("client", "JabberX", "phone"))
      addFeature(ChatMarkersElements.NAMESPACE)
      addFeature("jabber:x:conference")
      for (f in Jingle.FEATURES) addFeature(f)
      for (f in listOf(Annotations.REPLACE, Annotations.REACTIONS, Annotations.REPLY, Annotations.RETRACT, Annotations.STYLING)) addFeature(f)
      // «+notify» просить сервер надсилати зміни цих вузлів
      addFeature("${Rooms.METADATA}+notify")
      addFeature("${Rooms.BOOKMARKS}+notify")
      addFeature("${Feeds.SUBSCRIPTIONS}+notify")
      addFeature(Feeds.TYPE)
      addFeature("${OmemoXml.DEVICES}+notify")
      if (PqNative.isAvailable) addFeature("${PqXml.DEVICES}+notify")
    }
    listenForCalls(c)
    BlockingCommandManager.getInstanceFor(c).apply {
      addJidsBlockedListener { publishBlocked() }
      addJidsUnblockedListener { publishBlocked() }
      addAllJidsUnblockedListener { publishBlocked() }
    }
    c.addConnectionListener(object : ConnectionListener {
      override fun authenticated(connection: XMPPConnection, resumed: Boolean) {
        Log.i(TAG, if (resumed) "З'єднання відновлено" else "Нове з'єднання")
        archived.clear()
        // Без підтримки на сервері відповіддю буде помилка, вона нічого не змінює
        if (!resumed) connection.sendIqRequestAsync(Carbon.Enable())
        // Присутність надсилається останньою: після неї сервер віддає накопичені повідомлення
        if (!resumed) connection.sendStanza(presence().build())
        if (!resumed) { rooms.loadBookmarks(); feeds.loadBookmarks(); publishBlocked(); publishUploadLimit() }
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

  @Volatile private var signed: String? = null
  private fun presence() = connection.stanzaFactory.buildPresenceStanza().ofType(Presence.Type.available).also { p -> signed?.let { p.addExtension(PgpXml.signed(it)) } }

  override fun setSigned(signed: String?) = run("setSigned") {
    if (this.signed == signed) return@run
    this.signed = signed
    if (connection.isAuthenticated) connection.sendStanza(presence().build())
  }

  override fun introduce(room: String, nick: String) = run("introduce") {
    connection.sendStanza(presence().to(JidCreate.fullFrom("$room/$nick")).build())
  }

  private fun publishRoster(roster: Roster) = listener.onRoster(roster.entries.map(::rosterItem))

  private fun rosterItem(e: RosterEntry) = RosterItem(e.jid.toString(), e.name.orEmpty(), e.canSeeHisPresence())

  private fun isOwnAccount(jid: Jid?) = jid == null || jid.equals(ownJid)

  private fun onMessage(message: Message) {
    // Копії та архів приймаються лише від власного сервера, інакше будь-хто міг би підробити чужі повідомлення
    val result = MamElements.MamResultExtension.from(message)
    if (result != null) {
      val archive = archived[result.queryId.orEmpty()] ?: return
      if (archive.isFrom(message.from) && archive.results.size < MAX_ARCHIVE_RESULTS) archive.results.add(result)
      return
    }
    val carbon = CarbonExtension.from(message)
    if (carbon != null) {
      if (message.from?.equals(ownJid) != true) return
      val copy = carbon.forwarded.forwardedStanza
      // Кімната надсилає повідомлення кожному пристрою сама
      if (copy.type == Message.Type.groupchat) return
      parse(copy, carbon.forwarded.delayInformation, "", isCarbon = true)?.let(listener::onMessage)
      return
    }
    if (rooms.onMessage(message)) return
    if (message.type == Message.Type.error) {
      listener.onRejected(message.stanzaId.orEmpty(), message.error?.let { it.descriptiveText ?: it.condition.toString() } ?: "error")
      return
    }
    parse(message, null, "")?.let(listener::onMessage)
  }

  /** Повертає null, якщо у станзі немає нічого для чату. Дії мають і текст, але він лише для клієнтів без підтримки. */
  private fun parse(message: Message, forwardDelay: DelayInformation?, archiveId: String, isCarbon: Boolean = false): ChatMessage? {
    if (message.type == Message.Type.groupchat) return parseRoom(message, forwardDelay, archiveId)
    if (message.type != Message.Type.chat && message.type != Message.Type.normal) return null
    val outgoing = message.from == null || message.from.asBareJid().equals(ownJid)
    val other = (if (outgoing) message.to else message.from) ?: ownJid
    // Особисте повідомлення учасникові кімнати адресують на його нік (лише для відомих кімнат або архіву, SEC-21)
    val peer = if (MUCUser.from(message) != null && (archiveId.isNotEmpty() || forwardDelay != null || rooms.isJoined(other.asBareJid().toString()))) other else other.asBareJid()
    val extra = Annotations.read(message)
    val sealed = sealed(message)
    val attachment = if (sealed != null) null else Attachments.read(message, extra.body)
    val body = if (sealed != null) "" else attachment?.url ?: extra.body
    val isPq = sealed?.pq != null
    val delivered = if (isPq) null else DeliveryReceipt.from(message)?.id ?: ChatMarkersElements.ReceivedExtension.from(message)?.id
    val displayed = if (isPq) null else ChatMarkersElements.DisplayedExtension.from(message)?.id
    val call = if (MUCUser.from(message) == null) signal(message) else null
    if (body.isEmpty() && call == null && sealed == null && delivered == null && displayed == null && extra.retracts.isEmpty() && extra.reactsTo.isEmpty()) return null
    // Номеру вірять, лише якщо його поставив наш сервер
    val sid = archiveId.ifEmpty {
      message.getExtensions(StanzaIdElement::class.java).firstOrNull { it.by == credentials.jid }?.id.orEmpty()
    }
    val stamp = if (forwardDelay != null) forwardDelay.stamp?.time else delayOf(message, credentials.jid)
    return ChatMessage(
      peer.toString(), outgoing, message.stanzaId.orEmpty(), sid, body, stamp ?: System.currentTimeMillis(),
      delayed = stamp != null && !isCarbon,
      wantsReceipt = !isCarbon && DeliveryReceiptRequest.from(message) != null,
      markable = ChatMarkersElements.MarkableExtension.from(message) != null,
      deliveredId = delivered.orEmpty(), displayedId = displayed.orEmpty(),
      attachment = attachment,
      reply = extra.reply, replaces = extra.replaces, retracts = extra.retracts, isModerated = extra.isModerated,
      reactsTo = extra.reactsTo, reactions = extra.reactions, occupant = extra.occupant, isPlain = extra.isPlain,
      call = call, sealed = sealed, quoteRange = extra.quoteRange,
    )
  }

  private fun parseRoom(message: Message, forwardDelay: DelayInformation?, archiveId: String): ChatMessage? {
    val room = message.from.asBareJid().toString()
    val extra = Annotations.read(message)
    val sealed = sealed(message)
    val attachment = if (sealed != null) null else Attachments.read(message, extra.body)
    val body = if (sealed != null) "" else attachment?.url ?: extra.body
    // Відкриту позначку біля шифру PQ-OMEMO2 міг додати сервер
    val displayed = if (sealed?.pq != null) "" else ChatMarkersElements.DisplayedExtension.from(message)?.id.orEmpty()
    if (body.isEmpty() && sealed == null && displayed.isEmpty() && extra.retracts.isEmpty() && extra.reactsTo.isEmpty()) return null
    val sid = archiveId.ifEmpty {
      message.getExtensions(StanzaIdElement::class.java).firstOrNull { it.by == room }?.id.orEmpty()
    }
    val stamp = if (forwardDelay != null) forwardDelay.stamp?.time else delayOf(message, credentials.jid, room)
    return ChatMessage(room, false, message.stanzaId.orEmpty(), sid, body, stamp ?: System.currentTimeMillis(),
      delayed = stamp != null, displayedId = displayed, isRoom = true, nick = message.from.resourceOrNull?.toString().orEmpty(),
      author = if (archiveId.isNotEmpty() || forwardDelay != null) MUCUser.from(message)?.item?.jid?.asBareJid()?.toString().orEmpty() else "", attachment = attachment,
      reply = extra.reply, replaces = extra.replaces, retracts = extra.retracts, isModerated = extra.isModerated,
      reactsTo = extra.reactsTo, reactions = extra.reactions, occupant = extra.occupant, isPlain = extra.isPlain,
      sealed = sealed, quoteRange = extra.quoteRange)
  }

  private fun sealed(message: Message) = if (PqXml.isIn(message)) PqXml.read(message) else OmemoXml.read(message) ?: PgpXml.read(message)

  override fun moderate(room: String, id: String, done: (String?) -> Unit) = run("moderate", { done(it) }) { if (Address.isFeed(room)) feeds.moderate(room, id, done) else rooms.moderate(room, id, done) }

  override fun queryArchive(query: ArchiveQuery) = run("queryArchive") {
    if (query.room != null && Address.isFeed(query.room)) {
      wanted += query.id
      return@run feeds.archive(query, { query.id in wanted }) { page, failure ->
        if (wanted.remove(query.id)) if (page != null) listener.onArchivePage(query.id, page) else listener.onArchiveFailed(query.id, failure!!)
      }
    }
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
    query.room?.let { iq.to = bare(it) }
    archived[query.id] = Archive(query.room?.let(::bare))
    try {
      connection.sendStanza(iq)
    } catch (e: Exception) {
      archived.remove(query.id)
      listener.onArchiveFailed(query.id, ArchiveFailure.NO_ANSWER)
      throw e
    }
  }

  /** Запити до стрічок, на які ще чекають. */
  private val wanted: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

  override fun forgetArchive(queryId: String) { archived.remove(queryId); wanted.remove(queryId) }

  // Дзвінки

  private class JingleIq(val jingle: StandardExtensionElement?, private val head: Map<String, String> = emptyMap(), private val inner: String = "") : IQ("jingle", Jingle.NS) {
    override fun getIQChildElementBuilder(xml: IQChildElementXmlStringBuilder): IQChildElementXmlStringBuilder {
      head.forEach { (name, value) -> xml.attribute(name, value) }
      if (inner.isEmpty()) xml.setEmptyElement() else { xml.rightAngleBracket(); xml.append(inner) }
      return xml
    }
  }

  private object JingleProvider : IqProvider<IQ>() {
    override fun parse(parser: XmlPullParser, initialDepth: Int, iqData: IqData, environment: XmlEnvironment?, context: JxmppContext?): IQ = try {
      JingleIq(StandardExtensionElementProvider.INSTANCE.parse(parser, initialDepth, environment, context))
    } catch (_: StackOverflowError) {
      JingleIq(null)
    }
  }

  /** Запити одного сеансу важливо обробляти по черзі. */
  private fun listenForCalls(c: XMPPTCPConnection) {
    ProviderManager.addIQProvider("jingle", Jingle.NS, JingleProvider)
    c.registerIQRequestHandler(object : AbstractIqRequestHandler("jingle", Jingle.NS, IQ.Type.set, IQRequestHandler.Mode.sync) {
      override fun handleIQRequest(request: IQ): IQ? {
        val jingle = (request as? JingleIq)?.jingle
        val action = jingle?.getAttributeValue("action")
        val sid = jingle?.getAttributeValue("sid")
        if (request.from == null || action == null || sid.isNullOrEmpty()) return IQ.createErrorResponse(request, StanzaError.Condition.bad_request)
        val reason = jingle.getFirstElement("reason")?.elements?.firstOrNull { it.elementName != "text" }?.elementName.orEmpty()
        listener.onJingle(JingleRequest(request.from.toString(), action, sid, reason, jingle)) { problem ->
          run("jingle") {
            c.sendStanza(if (problem == null) IQ.createResultIQ(request) else IQ.createErrorResponse(request, StanzaError.getBuilder()
              .setCondition(if (problem == Calls.UNKNOWN) StanzaError.Condition.item_not_found else StanzaError.Condition.conflict)
              .setExtensions(listOf(StandardExtensionElement.builder(problem, "urn:xmpp:jingle:errors:1").build())).build()))
          }
        }
        return null
      }
    })
  }

  private fun signal(message: Message): CallSignal? {
    val e = message.extensions.firstOrNull { it.namespace == Jingle.MESSAGE } as? StandardExtensionElement ?: return null
    return CallSignal.read(e, message.from?.toString().orEmpty(), message.from?.equals(connection.user) == true)
  }

  override fun sendCall(to: String, action: String, sid: String, media: List<String>, device: Int?, reason: String) = run("sendCall") {
    val e = StandardExtensionElement.builder(action, Jingle.MESSAGE).addAttribute("id", sid)
    for (m in media) e.addElement(StandardExtensionElement.builder("description", Jingle.RTP).addAttribute("media", m).build())
    if (device != null) e.addElement(StandardExtensionElement.builder("device", Jingle.SEALED_DTLS).addAttribute("id", device.toString()).build())
    if (reason.isNotEmpty()) e.addElement(StandardExtensionElement.builder("reason", Jingle.NS).addElement(StandardExtensionElement.builder(reason, Jingle.NS).build()).build())
    val stanza = StanzaBuilder.buildMessage(if (action == "propose") Calls.PROPOSE_ID + sid else java.util.UUID.randomUUID().toString()).to(JidCreate.from(to)).ofType(Message.Type.chat)
      .addExtension(e.build()).addExtension(StoreHint.INSTANCE)
    if (action == "propose") stanza.addExtension(DeliveryReceiptRequest())
    connection.sendStanza(stanza.build() as Stanza)
  }

  override fun sendJingle(to: String, action: String, sid: String, inner: String, done: (String?) -> Unit) = run("sendJingle", { done(it) }) {
    val head = linkedMapOf("action" to action, "sid" to sid)
    if (action == "session-initiate") head["initiator"] = connection.user.toString()
    if (action == "session-accept") head["responder"] = connection.user.toString()
    val iq = JingleIq(null, head, inner)
    iq.type = IQ.Type.set
    iq.to = JidCreate.from(to)
    connection.sendIqRequestAsync(iq, 15_000).onSuccess { done(null) }.onError { done(it.message ?: "error") }
  }

  override fun iceServers(done: (List<IceServer>) -> Unit) = run("iceServers", { done(emptyList()) }) {
    rooms.send("services", EXTERNAL, "", credentials.jid.substringAfter('@'), IQ.Type.get) { iq, _ -> done((iq as? ServicesIq)?.services.orEmpty()) }
  }

  private class ServicesIq(val services: List<IceServer>) : IQ("services", EXTERNAL) {
    override fun getIQChildElementBuilder(xml: IQChildElementXmlStringBuilder) = xml.apply { setEmptyElement() }
  }

  private object ServicesProvider : IqProvider<IQ>() {
    override fun parse(parser: XmlPullParser, initialDepth: Int, iqData: IqData, environment: XmlEnvironment?, context: JxmppContext?): IQ {
      val list = StandardExtensionElementProvider.INSTANCE.parse(parser, initialDepth, environment, context)
      return ServicesIq(list.elements.filter { it.elementName == "service" }.mapNotNull { s ->
        val type = s.getAttributeValue("type")?.lowercase().takeIf { it == "stun" || it == "turn" || it == "turns" } ?: return@mapNotNull null
        val host = s.getAttributeValue("host")?.trim()?.ifEmpty { null } ?: return@mapNotNull null
        val port = s.getAttributeValue("port")?.toIntOrNull() ?: if (type == "turns") 5349 else 3478
        val way = s.getAttributeValue("transport")?.lowercase()?.takeIf { it == "udp" || it == "tcp" }
        val name = s.getAttributeValue("username").orEmpty()
        val password = s.getAttributeValue("password").orEmpty()
        // Без пароля ретранслятор відмовить, а бібліотека відкине весь список
        if (type != "stun" && (name.isEmpty() || password.isEmpty())) return@mapNotNull null
        IceServer("$type:${if (':' in host && !host.startsWith("[")) "[$host]" else host}:$port${if (type == "stun" || way == null) "" else "?transport=$way"}", name, password)
      })
    }
  }

  private fun onIq(iq: IQ) {
    if (iq.type != IQ.Type.result && iq.type != IQ.Type.error || iq.stanzaId == null) return
    val id = iq.stanzaId
    val archive = archived[id]?.takeIf { it.isFrom(iq.from) } ?: return
    archived.remove(id)
    if (iq !is MamFinIQ) {
      val expired = iq.error?.condition == StanzaError.Condition.item_not_found
      Log.w(TAG, "Архів: ${iq.error?.condition}")
      listener.onArchiveFailed(id, if (expired) ArchiveFailure.EXPIRED else ArchiveFailure.REFUSED)
      return
    }
    val messages = archive.results.toList().mapNotNull { r ->
      try {
        parse(r.forwarded.forwardedStanza, r.forwarded.delayInformation, r.id)?.takeIf { it.isRoom == (archive.room != null) && (archive.room == null || it.peer == archive.room.toString()) }
      } catch (e: RuntimeException) {
        Log.w(TAG, "Архів, запис ${r.id}: ${e.message}")
        null
      }
    }
    listener.onArchivePage(id, ArchivePage(messages, iq.rsmSet?.first.orEmpty(), iq.rsmSet?.last.orEmpty(), iq.isComplete))
  }

  override fun sendMessage(message: Outgoing) = run("sendMessage") {
    val o = message
    if (Address.isFeed(o.to)) return@run feeds.send(o)
    val stanza = StanzaBuilder.buildMessage(o.stanzaId)
      .to(JidCreate.from(o.to)).ofType(if (o.isRoom) Message.Type.groupchat else Message.Type.chat)
    Annotations.write(stanza, o)
    if (o.isRoom) {
      stanza.addExtension(OriginIdElement(o.stanzaId))
      if (o.wantsMarks) stanza.addExtension(ChatMarkersElements.MarkableExtension.INSTANCE)
    } else if (o.to != credentials.jid && o.sealed?.isService != true && !o.isMark && o.replaces.isEmpty() && o.retracts.isEmpty() && o.reactsTo.isEmpty()) {
      stanza.addExtension(DeliveryReceiptRequest()).addExtension(ChatMarkersElements.MarkableExtension.INSTANCE)
    }
    try {
      connection.sendStanza(stanza.build() as Stanza)
    } catch (e: Exception) {
      listener.onNotSent(o.stanzaId)
      throw e
    }
    if (!connection.isSmEnabled) listener.onAccepted(o.stanzaId)
  }

  override fun sendDelivered(to: String, stanzaId: String) = sendMark("sendDelivered", to, DeliveryReceipt(stanzaId))
  override fun sendDisplayed(to: String, stanzaId: String, isRoom: Boolean) =
    sendMark("sendDisplayed", to, ChatMarkersElements.DisplayedExtension(stanzaId), if (isRoom) Message.Type.groupchat else Message.Type.chat)

  // Позначка має потрапити в архів, щоб про неї дізналися й інші пристрої
  private fun sendMark(name: String, to: String, mark: XmlElement, type: Message.Type = Message.Type.chat) = run(name) {
    connection.sendStanza(
      connection.stanzaFactory.buildMessageStanza().to(JidCreate.from(to)).ofType(type)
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

  /** Сервер без XEP-0191 списку не має, тоді лишається те, що знало ядро. */
  private fun publishBlocked() = ask({
    val blocking = BlockingCommandManager.getInstanceFor(connection)
    if (blocking.isSupportedByServer) listener.onBlocked(blocking.blockList.mapTo(HashSet()) { it.toString() })
  }) {}

  override fun setBlocked(jid: String, blocked: Boolean, done: (String?) -> Unit) = ask({
    val blocking = BlockingCommandManager.getInstanceFor(connection)
    if (!blocking.isSupportedByServer) done("The server doesn’t support blocking") else {
      val list = listOf(JidCreate.from(jid))
      if (blocked) blocking.blockContacts(list) else blocking.unblockContacts(list)
      done(null)
    }
  }, { done(it) })

  override fun approveSubscription(jid: String) = run("approve") {
    connection.sendStanza(connection.stanzaFactory.buildPresenceStanza().to(bare(jid)).ofType(Presence.Type.subscribed).build())
  }

  private fun publishUploadLimit() = ask({
    val manager = HttpFileUploadManager.getInstanceFor(connection)
    if (manager.isUploadServiceDiscovered || manager.discoverUploadService()) listener.onUploadLimit(manager.defaultUploadService.takeIf { it.hasMaxFileSizeLimit() }?.maxFileSize ?: 0L)
  }) {}

  override fun requestSlot(name: String, size: Long, mime: String, done: (Slot?, String) -> Unit) = ask({
    val manager = HttpFileUploadManager.getInstanceFor(connection)
    if (!manager.isUploadServiceDiscovered && !manager.discoverUploadService()) {
      done(null, "The server does not support file sharing")
    } else {
      val limit = manager.defaultUploadService.takeIf { it.hasMaxFileSizeLimit() }?.maxFileSize ?: Long.MAX_VALUE
      if (size > limit) {
        done(null, "The file is too large: the server allows ${limit / 1024 / 1024} MB")
      } else {
        val slot = try {
          manager.requestSlot(name, size, mime)
        } catch (e: XMPPException.XMPPErrorException) {
          // Відмова самого сервера; решта винятків означає, що відповіді не було
          return@ask done(null, e.stanzaError?.descriptiveText?.ifEmpty { null } ?: e.message ?: "Upload refused")
        }
        done(Slot(slot.putUrl.toString(), slot.getUrl.toString(), slot.headers.orEmpty()), "")
      }
    }
  }, { done(null, "") })

  override fun roomInfo(room: String, done: (RoomInfo?) -> Unit) =
    if (Address.isFeed(room)) ask({ done(feeds.info(ServiceDiscoveryManager.getInstanceFor(connection), room)) }, { done(null) })
    else ask({ done(rooms.info(ServiceDiscoveryManager.getInstanceFor(connection).discoverInfo(bare(room)))) }, { done(null) })

  override fun roomService(done: (String?) -> Unit) = ask({
    val found = ServiceDiscoveryManager.getInstanceFor(connection).findServicesDiscoverInfo(Rooms.MUC, false, true)
    done(found.firstOrNull { it.getIdentities("conference", "text").isNotEmpty() }?.from?.toString())
  }, { done(null) })

  override fun publicRooms(server: String, done: (List<PublicRoom>?) -> Unit) = ask({
    val disco = ServiceDiscoveryManager.getInstanceFor(connection)
    fun info(jid: Jid) = try { disco.discoverInfo(jid) } catch (_: XMPPException) { null } catch (_: SmackException.NoResponseException) { null }
    fun isService(i: DiscoverInfo?) = i != null && (i.hasIdentity("conference", "text") && i.containsFeature(Rooms.MUC) || i.hasIdentity("pubsub", "service"))
    val home = if (server.isEmpty()) connection.xmppServiceDomain else JidCreate.domainBareFrom(server)
    // Людина може назвати як сам сервер, так і його службу кімнат
    val itself = if (server.isEmpty()) null else info(home)
    val services = if (isService(itself)) listOf(itself!!) else disco.discoverItems(home).items.map { it.entityID }.distinct().take(SERVICES).mapNotNull(::info).filter(::isService)
    done(services.flatMap { service ->
      val items = try { disco.discoverItems(service.from).items } catch (_: XMPPException) { emptyList() } catch (_: SmackException.NoResponseException) { emptyList() }
      if (service.hasIdentity("conference", "text")) items.filter { it.entityID.hasLocalpart() && it.node.isNullOrEmpty() }.map { PublicRoom(bare(it.entityID.toString()).toString(), it.name.orEmpty().trim()) }
      else feeds.listed(disco, service.from.toString(), items.mapNotNull { it.node }.take(FEEDS))
    }.distinctBy { it.room })
  }, { done(null) })

  override fun createFeed(title: String, description: String, done: (String?, String) -> Unit) =
    ask({ feeds.create(ServiceDiscoveryManager.getInstanceFor(connection), title, description, done) }, { done(null, it) })

  override fun joinRoom(room: String, nick: String, password: String, sinceMillis: Long) = run("joinRoom") { if (Address.isFeed(room)) feeds.join(room, nick) else rooms.join(room, nick, password, sinceMillis) }
  override fun leaveRoom(room: String, nick: String) = run("leaveRoom") { if (Address.isFeed(room)) feeds.leave(room) else rooms.leave(room, nick) }
  override fun checkRoom(room: String, nick: String, done: (Boolean) -> Unit) = run("checkRoom", { done(true) }) { if (Address.isFeed(room)) done(true) else rooms.check(room, nick, done) }
  override fun configureRoom(room: String, values: Map<String, String>, done: (String?) -> Unit) = run("configureRoom", { done(it) }) { if (Address.isFeed(room)) feeds.configure(room, values, done) else rooms.configure(room, values, done) }
  override fun setSubject(room: String, subject: String) = run("setSubject") { if (Address.isFeed(room)) feeds.describe(room, subject) else rooms.setSubject(room, subject) }
  override fun roomMembers(room: String, done: (Map<String, Rank>) -> Unit) = run("roomMembers", { done(emptyMap()) }) { if (Address.isFeed(room)) feeds.members(room, done) else rooms.members(room, done) }
  override fun setRank(room: String, jid: String, rank: Rank, done: (String?) -> Unit) = run("setRank", { done(it) }) { if (Address.isFeed(room)) feeds.setRank(room, jid, rank, done) else rooms.setRank(room, jid, rank, done) }
  override fun kick(room: String, nick: String, done: (String?) -> Unit) = run("kick", { done(it) }) { if (Address.isFeed(room)) done("Not supported") else rooms.kick(room, nick, done) }
  override fun destroyRoom(room: String, done: (String?) -> Unit) = run("destroyRoom", { done(it) }) { if (Address.isFeed(room)) feeds.destroy(room, done) else rooms.destroy(room, done) }
  override fun invite(room: String, jid: String, password: String) = run("invite") { rooms.invite(room, jid, password) }
  override fun saveBookmark(bookmark: Bookmark, done: (String?) -> Unit) = run("saveBookmark", { done(it) }) { if (Address.isFeed(bookmark.room)) feeds.saveBookmark(bookmark, done) else rooms.saveBookmark(bookmark, done) }
  override fun removeBookmark(room: String, done: (String?) -> Unit) = run("removeBookmark", { done(it) }) { if (Address.isFeed(room)) feeds.removeBookmark(room, done) else rooms.removeBookmark(room, done) }
  override fun fetchAvatar(key: String, done: (ByteArray?) -> Unit) = run("fetchAvatar", { done(null) }) { rooms.fetchAvatar(key, done) }
  override fun publishAvatar(image: ByteArray?, width: Int, height: Int, isOpen: Boolean?, done: (String?) -> Unit) =
    run("publishAvatar", { done(it) }) { rooms.publishAvatar(image, width, height, isOpen, done) }
  override fun setAvatarOpen(isOpen: Boolean, done: (String?) -> Unit) = run("setAvatarOpen", { done(it) }) { rooms.setAvatarOpen(isOpen, done) }
  override fun fetchDevices(scheme: Scheme, jid: String, done: (DeviceList?) -> Unit) = run("fetchDevices", { done(null) }) { rooms.fetchDevices(scheme, jid, done) }
  override fun fetchBundle(scheme: Scheme, jid: String, device: Int, done: (Bundle?) -> Unit) = run("fetchBundle", { done(null) }) { rooms.fetchBundle(scheme, jid, device, done) }
  override fun publishDevices(scheme: Scheme, devices: List<Int>, done: (String?) -> Unit) = run("publishDevices", { done(it) }) {
    if (scheme == Scheme.PQ) rooms.publishOpen(PqXml.DEVICES, "current", PqXml.devices(devices), done = done)
    else rooms.publishOpen(OmemoXml.DEVICES, "current", OmemoXml.devices(devices), done = done)
  }
  override fun publishBundle(scheme: Scheme, device: Int, bundle: Bundle, done: (String?) -> Unit) = run("publishBundle", { done(it) }) {
    if (scheme == Scheme.PQ) rooms.publishOpen(PqXml.BUNDLES, device.toString(), PqXml.bundle(bundle), true, done)
    else rooms.publishOpen(OmemoXml.BUNDLES + device, "current", OmemoXml.bundle(bundle), done = done)
  }
  override fun removeBundle(scheme: Scheme, device: Int) = run("removeBundle") {
    if (scheme == Scheme.PQ) rooms.retract(PqXml.BUNDLES, device.toString()) else rooms.deleteNode(OmemoXml.BUNDLES + device)
  }
  override fun publishRoomAvatar(room: String, image: ByteArray?, done: (String?) -> Unit) =
    run("publishRoomAvatar", { done(it) }) { if (Address.isFeed(room)) done("News feeds have no photo") else rooms.publishRoomAvatar(room, image, done) }

  override fun enablePush(node: String, done: (service: String, error: String) -> Unit) = ask({
    val disco = ServiceDiscoveryManager.getInstanceFor(connection)
    if (!PushNotificationsManager.getInstanceFor(connection).isSupported) done("", "The XMPP server does not support push notifications (XEP-0357).") else {
      val found = disco.discoverItems(connection.xmppServiceDomain).items.map { it.entityID }.firstOrNull { jid ->
        try { disco.discoverInfo(jid).hasIdentity("pubsub", "push") } catch (_: XMPPException) { false } catch (_: SmackException.NoResponseException) { false }
      }
      if (found == null) done("", "The XMPP server has no push gateway.") else {
        PushNotificationsManager.getInstanceFor(connection).enable(found, node)
        done(found.toString(), "")
      }
    }
  }, { done("", it) })

  override fun disablePush(service: String, node: String) = ask({
    PushNotificationsManager.getInstanceFor(connection).disable(JidCreate.from(service), node)
  }, {})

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
    slow.shutdown()
  }

  private companion object {
    /** Скільки служб і стрічок оглядати під час пошуку. */
    const val SERVICES = 30
    const val FEEDS = 50
    /** Верхня межа результатів на одну сторінку архіву (захист від OOM, SEC-18). */
    const val MAX_ARCHIVE_RESULTS = 5000
    /** Служби, про які повідомляє сервер (XEP-0215). */
    const val EXTERNAL = "urn:xmpp:extdisco:2"
  }
}

/**
 * Час, коли повідомлення затримав наш сервер або сама кімната [room]. Іншим позначкам не вірять: дату в минулому
 * міг би вписати сам відправник, щоб пройшов підпис відкликаним ключем (SEC-24).
 */
internal fun delayOf(m: Message, own: String, room: String = ""): Long? = m.getExtensions(DelayInformation::class.java).firstOrNull {
  val from = it.from.orEmpty().substringBefore('/').lowercase()
  from.isNotEmpty() && (from == own || from == own.substringAfter('@') || from == room)
}?.stamp?.time
