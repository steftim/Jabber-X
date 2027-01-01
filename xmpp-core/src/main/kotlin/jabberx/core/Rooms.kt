package jabberx.core

import android.util.Base64
import android.util.Log
import org.jivesoftware.smack.XMPPException
import org.jivesoftware.smack.packet.IQ
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.Presence
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.Stanza
import org.jivesoftware.smack.packet.StanzaError
import org.jivesoftware.smack.packet.StanzaView
import org.jivesoftware.smack.packet.XmlElement
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
import org.jivesoftware.smack.tcp.XMPPTCPConnection
import org.jivesoftware.smack.util.PacketParserUtils
import org.jivesoftware.smack.util.StringUtils
import org.jivesoftware.smackx.disco.packet.DiscoverInfo
import org.jivesoftware.smackx.muc.packet.GroupChatInvitation
import org.jivesoftware.smackx.muc.packet.MUCAdmin
import org.jivesoftware.smackx.muc.packet.MUCInitialPresence
import org.jivesoftware.smackx.muc.packet.MUCItem
import org.jivesoftware.smackx.muc.packet.MUCUser
import org.jivesoftware.smackx.muc.MUCAffiliation
import org.jivesoftware.smackx.muc.MUCRole
import org.jivesoftware.smackx.pubsub.EventElement
import org.jivesoftware.smackx.pubsub.ItemsExtension
import org.jivesoftware.smackx.pubsub.PayloadItem
import org.jivesoftware.smackx.pubsub.PubSubElementType
import org.jivesoftware.smackx.pubsub.RetractItem
import org.jivesoftware.smackx.pubsub.packet.PubSub
import org.jivesoftware.smackx.vcardtemp.packet.VCard
import org.jivesoftware.smackx.xdata.FormField
import org.jivesoftware.smackx.xdata.packet.DataForm
import org.jxmpp.JxmppContext
import org.jxmpp.jid.EntityFullJid
import org.jxmpp.jid.Jid
import org.jxmpp.jid.impl.JidCreate
import java.security.MessageDigest
import java.util.Date

/** Запит із готовим вмістом. */
private class RawIq(name: String, namespace: String, private val inner: String, private val id: String? = null) : IQ(name, namespace) {
  override fun getIQChildElementBuilder(xml: IQChildElementXmlStringBuilder): IQChildElementXmlStringBuilder {
    xml.optAttribute("id", id)
    if (inner.isEmpty()) xml.setEmptyElement() else { xml.rightAngleBracket(); xml.append(inner) }
    return xml
  }
}

private fun esc(text: String) = StringUtils.escapeForXml(text).toString()

/** Кімнати (XEP-0045), їхні закладки (XEP-0402) та аватари (XEP-0084, XEP-0153). Частина [SmackTransport]. */
internal class Rooms(private val connection: XMPPTCPConnection, private val ownJid: String, private val listener: TransportListener) {
  val feeds = Feeds(this, ownJid, listener)

  // Запити

  private fun ask(to: String?, type: IQ.Type, name: String, namespace: String, inner: String, done: (IQ?, String?) -> Unit) =
    ask(RawIq(name, namespace, inner), to, type, done)

  private fun ask(iq: IQ, to: String?, type: IQ.Type, done: (IQ?, String?) -> Unit) {
    iq.type = type
    if (to != null) iq.to = JidCreate.from(to)
    connection.sendIqRequestAsync(iq).onSuccess { done(it as IQ, null) }.onError { e ->
      done(null, (e as? XMPPException.XMPPErrorException)?.stanzaError?.let { it.descriptiveText ?: it.condition.toString() } ?: e.message ?: "error")
    }
  }


  /** [Feeds] розрізняє види помилок сам. */
  fun send(name: String, namespace: String, inner: String, to: String, type: IQ.Type, done: (IQ?, Exception?) -> Unit) {
    val iq = RawIq(name, namespace, inner)
    iq.type = type
    iq.to = JidCreate.from(to)
    connection.sendIqRequestAsync(iq).onSuccess { done(it as IQ, null) }.onError { done(null, it) }
  }

  // Присутність

  /** true, якщо присутність стосується кімнати. */
  fun onPresence(p: Presence): Boolean {
    val from = p.from ?: return false
    val user = MUCUser.from(p)
    if (p.type == Presence.Type.error) {
      if (MUCInitialPresence.from(p) == null && user == null && p.getExtensionElement("x", MUC) == null && !isJoining(from)) return false
      joining.remove(from.asBareJid().toString())
      val exit = when (p.error?.condition) {
        StanzaError.Condition.conflict -> RoomExit.CONFLICT
        StanzaError.Condition.remote_server_timeout, StanzaError.Condition.remote_server_not_found,
        StanzaError.Condition.resource_constraint, StanzaError.Condition.internal_server_error -> RoomExit.LOST
        else -> RoomExit.DENIED
      }
      listener.onRoomLeft(from.asBareJid().toString(), exit, p.error?.let { it.descriptiveText ?: it.condition.toString() }.orEmpty())
      return true
    }
    if (user == null) return false
    val room = from.asBareJid().toString()
    val nick = from.resourceOrNull?.toString() ?: return true
    val isSelf = MUCUser.Status.PRESENCE_TO_SELF_110 in user.status
    if (p.type == Presence.Type.available) {
      val item = user.item
      listener.onOccupant(room, Occupant(nick, item?.jid?.asBareJid()?.toString().orEmpty(), rank(item?.affiliation), item?.role != MUCRole.visitor && item?.role != MUCRole.none, vCardHash(p)))
      val jid = item?.jid?.asBareJid()
      if (jid != null && !isSelf) PgpXml.signed(p)?.let { listener.onSigned(jid.toString(), it, p.status.orEmpty()) }
      if (isSelf && joining.remove(room)) {
        joinedRooms.add(room)
        listener.onRoomJoined(room, nick, MUCUser.Status.ROOM_CREATED_201 in user.status)
      }
      return true
    }
    listener.onOccupantLeft(room, nick)
    if (isSelf && MUCUser.Status.NEW_NICKNAME_303 !in user.status) {
      joinedRooms.remove(room)
      val reason = user.destroy?.reason ?: user.item?.reason.orEmpty()
      listener.onRoomLeft(room, when {
        user.destroy != null -> RoomExit.DESTROYED
        MUCUser.Status.REMOVED_FOR_TECHNICAL_REASONS_333 in user.status -> RoomExit.LOST
        MUCUser.Status.BANNED_301 in user.status || MUCUser.Status.KICKED_307 in user.status ||
          MUCUser.Status.REMOVED_AFFIL_CHANGE_321 in user.status -> RoomExit.KICKED
        else -> RoomExit.LOST
      }, reason)
    }
    return true
  }

  private val joining = java.util.Collections.synchronizedSet(HashSet<String>())
  private val joinedRooms = java.util.Collections.synchronizedSet(HashSet<String>())
  fun isJoined(room: String) = room in joinedRooms
  private fun isJoining(from: Jid) = from.asBareJid().toString() in joining

  private fun rank(a: MUCAffiliation?) = when (a) {
    MUCAffiliation.owner -> Rank.OWNER
    MUCAffiliation.admin -> Rank.ADMIN
    MUCAffiliation.member -> Rank.MEMBER
    MUCAffiliation.outcast -> Rank.OUTCAST
    else -> Rank.NONE
  }

  fun join(room: String, nick: String, password: String, since: Long) {
    joining.add(room)
    val muc = MUCInitialPresence(password.ifEmpty { null }, -1, if (since > 0) -1 else 0, -1, if (since > 0) Date(since) else null)
    connection.sendStanza(connection.stanzaFactory.buildPresenceStanza().to(JidCreate.fullFrom("$room/$nick")).addExtension(muc).build())
  }

  fun leave(room: String, nick: String) {
    joinedRooms.remove(room)
    connection.sendStanza(
      connection.stanzaFactory.buildPresenceStanza().to(JidCreate.fullFrom("$room/$nick")).ofType(Presence.Type.unavailable).build()
    )
  }

  fun check(room: String, nick: String, done: (Boolean) -> Unit) {
    val iq = RawIq("ping", "urn:xmpp:ping", "")
    iq.type = IQ.Type.get
    iq.to = JidCreate.from("$room/$nick")
    connection.sendIqRequestAsync(iq).onSuccess { done(true) }.onError { e ->
      val condition = (e as? XMPPException.XMPPErrorException)?.stanzaError?.condition
      // Інші помилки надсилає вже наш власний клієнт або вони не свідчать про вихід
      done(condition != StanzaError.Condition.not_acceptable && condition != StanzaError.Condition.item_not_found)
    }
  }

  // Повідомлення

  /** true, якщо станзу повністю оброблено тут. */
  fun onMessage(m: Message): Boolean {
    val event = EventElement.from(m)
    if (event != null) {
      if (m.from != null && feeds.onEvent(m.from.asBareJid().toString(), event)) return true
      if (m.from == null || m.from is EntityFullJid && !m.from.asBareJid().toString().equals(ownJid)) return true
      onEvent(m.from.asBareJid().toString(), event)
      return true
    }
    if (m.type == Message.Type.error) return false
    val invite = MUCUser.from(m)?.invite
    if (invite != null && m.from != null) {
      if (m.type != Message.Type.groupchat) {
        val room = m.from.asBareJid()
        // Сервер може назвати запрошувача і його ніком у кімнаті
        val from = invite.from?.let { if (it.asBareJid().equals(room)) it else it.asBareJid() }
        listener.onInvitation(room.toString(), from?.toString().orEmpty(), invite.reason.orEmpty(), MUCUser.from(m)?.password.orEmpty(), isDirect = false)
      }
      return true
    }
    val direct = GroupChatInvitation.from(m)
    if (direct != null && m.from != null && m.type != Message.Type.groupchat) {
      if (m.from.asBareJid().toString() != ownJid) {
        listener.onInvitation(direct.roomAddress.toString(), m.from.asBareJid().toString(), direct.reason.orEmpty(), direct.password.orEmpty(), isDirect = true)
      }
      return true
    }
    if (m.type == Message.Type.groupchat && m.subject != null && m.body.isNullOrEmpty()) {
      listener.onRoomSubject(m.from.asBareJid().toString(), m.subject)
      return true
    }
    return false
  }

  fun invite(room: String, jid: String, password: String) = connection.sendStanza(
    connection.stanzaFactory.buildMessageStanza().to(JidCreate.bareFrom(jid)).ofType(Message.Type.normal)
      .addExtension(GroupChatInvitation(JidCreate.entityBareFrom(room), null, password.ifEmpty { null }, false, null)).build()
  )

  fun setSubject(room: String, subject: String) = connection.sendStanza(
    connection.stanzaFactory.buildMessageStanza().to(JidCreate.bareFrom(room)).ofType(Message.Type.groupchat).setSubject(subject).build()
  )

  // Налаштування й учасники

  fun info(info: DiscoverInfo): RoomInfo? {
    if (!info.containsFeature(MUC) || info.getIdentities("conference", "text").isEmpty()) return null
    val form = DataForm.from(info as StanzaView, "$MUC#roominfo")
    return RoomInfo(
      info.getIdentities("conference", "text").firstNotNullOfOrNull { it.name }.orEmpty(),
      form?.getField("muc#roominfo_description")?.firstValue.orEmpty(),
      info.containsFeature("urn:xmpp:mam:2"), info.containsFeature("muc_membersonly"), info.containsFeature("muc_passwordprotected"),
      info.containsFeature(Annotations.MODERATE), info.containsFeature("muc_nonanonymous"),
      info.containsFeature("muc_moderated"), form?.getField("muc#roominfo_occupants")?.firstValue?.toIntOrNull() ?: 0,
    )
  }

  fun configure(room: String, values: Map<String, String>, done: (String?) -> Unit) = ask(room, IQ.Type.get, "query", OWNER, "") { reply, error ->
    val form = reply?.let { DataForm.from(it as StanzaView) }
    if (form == null) return@ask done(error ?: "The room has no settings")
    val fields = form.fields.filter { it.type != FormField.Type.fixed && it.fieldName != null }.joinToString("") { f ->
      val list = values[f.fieldName]?.split(SEPARATOR) ?: f.rawValues.map { it.value.toString() }
      "<field var='${esc(f.fieldName)}'>${list.joinToString("") { "<value>${esc(it)}</value>" }}</field>"
    }
    ask(room, IQ.Type.set, "query", OWNER, "<x xmlns='jabber:x:data' type='submit'>$fields</x>") { _, e -> done(e) }
  }

  fun destroy(room: String, done: (String?) -> Unit) = ask(room, IQ.Type.set, "query", OWNER, "<destroy/>") { _, e -> done(e) }

  fun members(room: String, done: (Map<String, Rank>) -> Unit) {
    val found = java.util.concurrent.ConcurrentHashMap<String, Rank>()
    val left = java.util.concurrent.atomic.AtomicInteger(4)
    for (a in arrayOf(MUCAffiliation.owner, MUCAffiliation.admin, MUCAffiliation.member, MUCAffiliation.outcast)) {
      ask(MUCAdmin().apply { addItem(MUCItem(a)) }, room, IQ.Type.get) { reply, _ ->
        (reply as? MUCAdmin)?.items?.forEach { item -> item.jid?.let { found[it.asBareJid().toString()] = rank(item.affiliation) } }
        if (left.decrementAndGet() == 0) done(found)
      }
    }
  }

  fun setRank(room: String, jid: String, rank: Rank, done: (String?) -> Unit) =
    ask(room, IQ.Type.set, "query", ADMIN, "<item affiliation='${rank.name.lowercase()}' jid='${esc(jid)}'/>") { _, e -> done(e) }

  fun kick(room: String, nick: String, done: (String?) -> Unit) =
    ask(room, IQ.Type.set, "query", ADMIN, "<item role='none' nick='${esc(nick)}'/>") { _, e -> done(e) }

  fun moderate(room: String, id: String, done: (String?) -> Unit) =
    ask(RawIq("moderate", Annotations.MODERATE, "<retract xmlns='${Annotations.RETRACT}'/>", id), room, IQ.Type.set) { _, e -> done(e) }

  // Особисті вузли (PEP)

  private fun options(vararg values: Pair<String, String>) = "<publish-options><x xmlns='jabber:x:data' type='submit'>" +
    "<field var='FORM_TYPE' type='hidden'><value>http://jabber.org/protocol/pubsub#publish-options</value></field>" +
    values.joinToString("") { "<field var='pubsub#${it.first}'><value>${it.second}</value></field>" } + "</x></publish-options>"

  private fun publish(node: String, item: String, content: String, options: String, done: (String?) -> Unit) =
    ask(null, IQ.Type.set, "pubsub", PUBSUB, "<publish node='$node'><item id='${esc(item)}'>$content</item></publish>$options") { _, e -> done(e) }

  /** Змінює, кому видно вміст уже створеного вузла і скільки записів він тримає. */
  private fun setAccess(node: String, model: String, keepsAll: Boolean = false, done: (String?) -> Unit) = ask(null, IQ.Type.set, "pubsub", "$PUBSUB#owner",
    "<configure node='$node'><x xmlns='jabber:x:data' type='submit'><field var='FORM_TYPE' type='hidden'><value>$PUBSUB#node_config</value></field>" +
      (if (keepsAll) "<field var='pubsub#max_items'><value>max</value></field>" else "") +
      "<field var='pubsub#access_model'><value>$model</value></field></x></configure>") { _, e -> done(e) }

  /** Публікує для всіх. Вузол, створений з іншим доступом, спершу відкривається. [keepsAll]: записів у вузлі багато, старі не витісняються. */
  fun publishOpen(node: String, item: String, content: String, keepsAll: Boolean = false, done: (String?) -> Unit) {
    val common = arrayOf("persist_items" to "true", "access_model" to "open")
    val open = if (keepsAll) options(*common, "max_items" to "max") else options(*common)
    publish(node, item, content, open) { refused ->
      if (refused == null) done(null) else setAccess(node, "open", keepsAll) { publish(node, item, content, open) { again ->
        // Сервер без підтримки умов публікації
        if (again == null) done(null) else publish(node, item, content, "", done)
      } }
    }
  }

  fun retract(node: String, item: String, done: (String?) -> Unit = {}) =
    ask(null, IQ.Type.set, "pubsub", PUBSUB, "<retract node='$node' notify='true'><item id='${esc(item)}'/></retract>") { _, error -> done(error) }

  fun deleteNode(node: String) = ask(null, IQ.Type.set, "pubsub", "$PUBSUB#owner", "<delete node='$node'/>") { _, _ -> }

  /** Відмову і мовчання відрізняє від справжньої відсутності пристроїв. */
  fun fetchDevices(scheme: Scheme, jid: String, done: (DeviceList?) -> Unit) {
    val iq = RawIq("pubsub", PUBSUB, "<items node='${if (scheme == Scheme.PQ) PqXml.DEVICES else OmemoXml.DEVICES}'/>")
    iq.type = IQ.Type.get
    iq.to = JidCreate.from(jid)
    connection.sendIqRequestAsync(iq).onSuccess { reply ->
      done(DeviceList(items(reply as IQ).lastOrNull()?.let { devices(scheme, it) }.orEmpty()))
    }.onError { e ->
      when ((e as? XMPPException.XMPPErrorException)?.stanzaError?.condition) {
        null, StanzaError.Condition.remote_server_timeout, StanzaError.Condition.resource_constraint, StanzaError.Condition.internal_server_error -> done(null)
        // Немає вузла, самої людини або підтримки PEP
        StanzaError.Condition.item_not_found, StanzaError.Condition.service_unavailable, StanzaError.Condition.feature_not_implemented,
        StanzaError.Condition.remote_server_not_found -> done(DeviceList(emptyList()))
        else -> done(DeviceList(emptyList(), true))
      }
    }
  }

  private fun devices(scheme: Scheme, item: PayloadItem<*>) = if (scheme == Scheme.PQ) PqXml.devices(tree(item)) else OmemoXml.devices(tree(item))

  fun fetchBundle(scheme: Scheme, jid: String, device: Int, done: (Bundle?) -> Unit) =
    if (scheme == Scheme.PQ) ask(jid, IQ.Type.get, "pubsub", PUBSUB, "<items node='${PqXml.BUNDLES}'><item id='$device'/></items>") { reply, _ ->
      done(items(reply).firstOrNull { it.id == device.toString() }?.let { PqXml.bundle(tree(it)) })
    } else ask(jid, IQ.Type.get, "pubsub", PUBSUB, "<items node='${OmemoXml.BUNDLES}$device'/>") { reply, _ -> done(items(reply).lastOrNull()?.let { OmemoXml.bundle(tree(it)) }) }

  private fun items(iq: IQ?): List<PayloadItem<*>> =
    ((iq as? PubSub)?.getExtension<XmlElement>(PubSubElementType.ITEMS) as? ItemsExtension)?.items?.filterIsInstance<PayloadItem<*>>().orEmpty()

  fun loadBookmarks() = ask(null, IQ.Type.get, "pubsub", PUBSUB, "<items node='$BOOKMARKS'/>") { reply, error ->
    if (reply != null) listener.onBookmarks(items(reply).mapNotNull(::bookmark), true)
    else if (error?.contains("item-not-found") != true) Log.i(TAG, "Закладки: $error")
  }

  fun saveBookmark(b: Bookmark, done: (String?) -> Unit) = publishPrivate(BOOKMARKS, b.room,
    "<conference xmlns='$BOOKMARKS' name='${esc(b.name)}' autojoin='${b.autojoin}'><nick>${esc(b.nick)}</nick>" +
      (if (b.password.isEmpty()) "" else "<password>${esc(b.password)}</password>") + "</conference>", done)

  /** Без цих параметрів список бачили б контакти. Вузол, який сама людина відкрила в іншому клієнті, лишається відкритим. */
  fun publishPrivate(node: String, item: String, content: String, done: (String?) -> Unit) {
    val options = options("persist_items" to "true", "max_items" to "max", "send_last_published_item" to "never", "access_model" to "whitelist")
    publish(node, item, content, options) { refused -> if (refused == null || node == BOOKMARKS) done(refused) else publish(node, item, content, "", done) }
  }

  fun removeBookmark(room: String, done: (String?) -> Unit) = retract(BOOKMARKS, room, done)

  private fun onEvent(from: String, event: EventElement) {
    val list = event.event as? ItemsExtension ?: return
    when (list.node) {
      BOOKMARKS -> if (from == ownJid) {
        list.items.filterIsInstance<RetractItem>().forEach { listener.onBookmarkRemoved(it.id) }
        list.items.filterIsInstance<PayloadItem<*>>().mapNotNull(::bookmark).ifEmpty { null }?.let { listener.onBookmarks(it, false) }
      }
      Feeds.SUBSCRIPTIONS -> if (from == ownJid) feeds.onBookmarks(list)
      OmemoXml.DEVICES, PqXml.DEVICES -> list.items.filterIsInstance<PayloadItem<*>>().lastOrNull()?.let {
        val scheme = if (list.node == PqXml.DEVICES) Scheme.PQ else Scheme.OMEMO
        listener.onDevices(scheme, from, devices(scheme, it))
      }
      METADATA -> {
        val item = list.items.filterIsInstance<PayloadItem<*>>().firstOrNull() ?: return
        val info = tree(item)?.getElements("info", METADATA).orEmpty()
        // Варіанти з url лежать на чужих серверах: обходимося тим, що у вузлі
        val hash = info.firstOrNull { it.getAttributeValue("url") == null }?.getAttributeValue("id")
        listener.onAvatar(from, if (hash.isNullOrEmpty()) "" else "pep:$from:$hash", false)
      }
    }
  }

  // Аватари

  private fun vCardHash(p: Presence) =
    (p.getExtensionElement("x", VCARD_UPDATE) as? StandardExtensionElement)?.getFirstElement("photo", VCARD_UPDATE)?.let { it.text.orEmpty().trim() }

  /** Старий спосіб: відбиток фото з vCard у присутності. Його ж мають кімнати й учасники кімнат. */
  fun onVCardHash(p: Presence) {
    val hash = vCardHash(p) ?: return
    if (MUCUser.from(p) != null) return
    val from = p.from?.asBareJid()?.toString() ?: return
    listener.onAvatar(from, if (hash.isEmpty()) "" else "vcard:$from:$hash", true)
  }

  fun fetchAvatar(key: String, done: (ByteArray?) -> Unit) {
    val source = key.substringBefore(':')
    val hash = key.substringAfterLast(':')
    val jid = key.substringAfter(':').substringBeforeLast(':')
    val check = { bytes: ByteArray? -> done(bytes?.takeIf { sha1(it).equals(hash, true) }) }
    val published = {
      ask(jid, IQ.Type.get, "pubsub", PUBSUB, "<items node='$DATA'><item id='${esc(hash)}'/></items>") { reply, _ ->
        val text = items(reply).firstOrNull()?.let(::tree)?.text
        check(try { text?.let { Base64.decode(it, Base64.DEFAULT) } } catch (_: IllegalArgumentException) { null })
      }
    }
    if (source != "vcard") return published()
    ask(VCard(), jid, IQ.Type.get) { reply, _ ->
      val photo = (reply as? VCard)?.avatar
      // Відбиток у присутності додає сервер, а в самій vCard фото може й не бути; в учасника кімнати вузлів немає
      if (photo == null && '/' !in jid) published() else check(photo)
    }
  }

  fun publishAvatar(image: ByteArray?, width: Int, height: Int, isOpen: Boolean?, done: (String?) -> Unit) {
    val hash = image?.let(::sha1)
    val model = if (isOpen == true) "open" else "presence"
    fun send(node: String, item: String, content: String, then: () -> Unit) =
      publish(node, item, content, options("access_model" to model)) { refused ->
        val again = { publish(node, item, content, "") { error -> if (error == null) then() else done(error) } }
        // Вузол, який інший клієнт створив з іншим доступом, з нашою умовою не приймається: без вибору людини лишаємо як було
        if (refused == null) then() else if (isOpen == null) again() else setAccess(node, model) { again() }
      }
    if (image == null || hash == null) return send(METADATA, "current", "<metadata xmlns='$METADATA'/>") { done(null) }
    send(DATA, hash, "<data xmlns='$DATA'>${Base64.encodeToString(image, Base64.NO_WRAP)}</data>") {
      send(METADATA, hash, "<metadata xmlns='$METADATA'><info bytes='${image.size}' id='$hash' type='image/jpeg' width='$width' height='$height'/></metadata>") { done(null) }
    }
  }

  fun setAvatarOpen(isOpen: Boolean, done: (String?) -> Unit) {
    val model = if (isOpen) "open" else "presence"
    // Якщо аватара немає, вузлів теж може не бути, і це не помилка
    fun change(node: String, then: () -> Unit) = setAccess(node, model) { e -> if (e == null || "item-not-found" in e || "not exist" in e) then() else done(e) }
    change(DATA) { change(METADATA) { done(null) } }
  }

  fun publishRoomAvatar(room: String, image: ByteArray?, done: (String?) -> Unit) = ask(room, IQ.Type.set, "vCard", "vcard-temp",
    if (image == null) "" else "<PHOTO><TYPE>image/jpeg</TYPE><BINVAL>${Base64.encodeToString(image, Base64.NO_WRAP)}</BINVAL></PHOTO>") { _, e -> done(e) }

  private fun sha1(bytes: ByteArray) = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

  companion object {
    /** Smack віддає невідомий вміст PEP сирим текстом, а власного розбору для нього не приймає: тоді губиться вся станза. */
    fun tree(item: PayloadItem<*>): StandardExtensionElement? = try {
      StandardExtensionElementProvider.INSTANCE.parse(PacketParserUtils.getParserFor(item.payload.toXML().toString()), null, JxmppContext.getDefaultContext())
    } catch (e: Exception) {
      Log.w(TAG, "Вміст PEP", e)
      null
    } catch (e: StackOverflowError) {
      Log.w(TAG, "Вміст PEP надто глибокий")
      null
    }

    fun bookmark(item: PayloadItem<*>): Bookmark? {
      val room = Address.normalize(item.id ?: return null) ?: return null
      val e = tree(item) ?: return null
      return Bookmark(room, e.getAttributeValue("name").orEmpty(), e.getFirstElement("nick", BOOKMARKS)?.text.orEmpty(),
        e.getFirstElement("password", BOOKMARKS)?.text.orEmpty(), e.getAttributeValue("autojoin").let { it == "true" || it == "1" })
    }

    /** Між кількома значеннями одного поля налаштувань. */
    const val SEPARATOR = '\u001f'
    const val MUC = "http://jabber.org/protocol/muc"
    private const val OWNER = "$MUC#owner"
    private const val ADMIN = "$MUC#admin"
    private const val PUBSUB = "http://jabber.org/protocol/pubsub"
    const val BOOKMARKS = "urn:xmpp:bookmarks:1"
    const val METADATA = "urn:xmpp:avatar:metadata"
    const val DATA = "urn:xmpp:avatar:data"
    private const val VCARD_UPDATE = "vcard-temp:x:update"
  }
}
