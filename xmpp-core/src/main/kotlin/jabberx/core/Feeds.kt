package jabberx.core

import android.util.Log
import org.jivesoftware.smack.SmackException
import org.jivesoftware.smack.XMPPException
import org.jivesoftware.smack.packet.IQ
import org.jivesoftware.smack.packet.StanzaError
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.provider.ExtensionElementProvider
import org.jivesoftware.smack.provider.ProviderManager
import org.jivesoftware.smack.util.StringUtils
import org.jivesoftware.smack.xml.XmlPullParser
import org.jivesoftware.smackx.disco.ServiceDiscoveryManager
import org.jivesoftware.smackx.pubsub.Affiliation
import org.jivesoftware.smackx.pubsub.AffiliationsExtension
import org.jivesoftware.smackx.pubsub.EventElement
import org.jivesoftware.smackx.pubsub.EventElementType
import org.jivesoftware.smackx.pubsub.Item
import org.jivesoftware.smackx.pubsub.Item.ItemNamespace
import org.jivesoftware.smackx.pubsub.ItemsExtension
import org.jivesoftware.smackx.pubsub.PayloadItem
import org.jivesoftware.smackx.pubsub.RetractItem
import org.jivesoftware.smackx.pubsub.SimplePayload
import org.jivesoftware.smackx.pubsub.Subscription
import org.jivesoftware.smackx.pubsub.packet.PubSub
import org.jivesoftware.smackx.pubsub.provider.ItemProvider
import org.jivesoftware.smackx.xdata.packet.DataForm
import org.jxmpp.JxmppContext
import org.jxmpp.jid.impl.JidCreate
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Стрічки новин (XEP-0472) на вузлах PubSub. Частина [SmackTransport].
 *
 * Для ядра стрічка виглядає кімнатою, де пишуть лише автори: підписка замість входу, записи вузла замість архіву.
 * Завдяки цьому черга, правки, сповіщення й закладки для неї ті самі, що й для інших каналів.
 */
internal class Feeds(private val rooms: Rooms, private val ownJid: String, private val listener: TransportListener) {
  /** Стрічки, на які ми підписані: адреса й наше ім'я в них. */
  private val joined = ConcurrentHashMap<String, String>()
  /** Писати дозволено всім. */
  private val open = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

  private fun ask(service: String, type: IQ.Type, inner: String, isOwner: Boolean = false, done: (IQ?, Exception?) -> Unit) =
    rooms.send("pubsub", if (isOwner) OWNER else PUBSUB, inner, service, type, done)

  private fun condition(e: Exception?) = (e as? XMPPException.XMPPErrorException)?.stanzaError?.condition
  private fun text(e: Exception) = (e as? XMPPException.XMPPErrorException)?.stanzaError?.let { it.descriptiveText ?: it.condition.toString() } ?: e.message ?: "error"
  private fun node(room: String) = esc(Address.node(room))
  private fun esc(text: String) = StringUtils.escapeForXml(text).toString()

  // Відомості

  /** Блокує. null: такої стрічки немає. */
  fun info(disco: ServiceDiscoveryManager, room: String): RoomInfo? {
    val node = Address.node(room)
    val service = Address.service(room)
    val info = try {
      disco.discoverInfo(JidCreate.from(service), node)
    } catch (e: XMPPException.XMPPErrorException) {
      // Опис вузла показують не всі сервери, а от записи віддають
      if (e.stanzaError?.condition == StanzaError.Condition.item_not_found || !exists(room)) return null
      null
    }
    if (info != null && (!info.containsFeature(PUBSUB) && info.identities.none { it.category == "pubsub" } || info.hasIdentity("pubsub", "collection"))) return null
    val form = info?.let { DataForm.from(it, "$PUBSUB#meta-data") }
    fun field(name: String) = form?.getField("pubsub#$name")?.firstValue.orEmpty().trim()
    if (field("publish_model") == "open") open += room else open -= room
    return RoomInfo(field("title"), field("description"), true, false, false, true, false, true, field("num_subscribers").toIntOrNull() ?: 0)
  }

  /** Блокує. Поруч зі стрічками новин служба тримає й технічні вузли, тому питає про кожен. */
  fun listed(disco: ServiceDiscoveryManager, service: String, nodes: List<String>) = nodes.mapNotNull { node ->
    val form = try { DataForm.from(disco.discoverInfo(JidCreate.from(service), node), "$PUBSUB#meta-data") } catch (_: XMPPException) { null } catch (_: SmackException.NoResponseException) { null }
    val title = form?.getField("pubsub#title")?.firstValue.orEmpty().trim()
    val type = form?.getField("pubsub#type")?.firstValue.orEmpty()
    if (type == TYPE || title.isNotEmpty() && type.isEmpty()) PublicRoom(Address.feed(service, node), title.ifEmpty { node }) else null
  }

  private fun exists(room: String): Boolean {
    val answer = java.util.concurrent.ArrayBlockingQueue<Boolean>(1)
    items(room, "max_items='1'") { items, _ -> answer.offer(items != null) }
    return answer.poll(20, java.util.concurrent.TimeUnit.SECONDS) == true
  }

  /** Дізнається наше становище. Чужі сервери відповідають на різні запитання, тому їх до трьох. */
  private fun rank(room: String, done: (Rank) -> Unit) {
    val service = Address.service(room)
    if (service == ownJid) return done(Rank.OWNER)
    affiliations(room) { all -> if (all != null) done(all[ownJid] ?: Rank.OWNER) else ask(service, IQ.Type.get, "<affiliations/>") { reply, _ ->
      val mine = reply?.extensions.orEmpty().filterIsInstance<AffiliationsExtension>().flatMap { it.affiliations }.firstOrNull { it.node == Address.node(room) }
      if (mine != null) return@ask done(rank(mine.affiliation))
      // Права перевіряються раніше за існування запису, тож відмова означає, що ми лише читаємо
      ask(service, IQ.Type.set, "<retract node='${node(room)}'><item id='${UUID.randomUUID()}'/></retract>") { _, e ->
        done(if (e == null || condition(e) == StanzaError.Condition.item_not_found) Rank.MEMBER else Rank.NONE)
      }
    } }
  }

  private fun rank(a: Affiliation.Type) = when (a) {
    Affiliation.Type.owner -> Rank.OWNER
    Affiliation.Type.publisher -> Rank.MEMBER
    Affiliation.Type.outcast -> Rank.OUTCAST
    else -> Rank.NONE
  }

  private fun affiliations(room: String, done: (Map<String, Rank>?) -> Unit) = ask(Address.service(room), IQ.Type.get, "<affiliations node='${node(room)}'/>", true) { reply, _ ->
    done(reply?.extensions?.filterIsInstance<AffiliationsExtension>()?.flatMap { it.affiliations }
      ?.mapNotNull { a -> a.jid?.let { it.toString() to rank(a.affiliation) } }?.filter { it.second != Rank.NONE }?.toMap())
  }

  fun members(room: String, done: (Map<String, Rank>) -> Unit) = affiliations(room) { done(it.orEmpty()) }

  // Підписка

  fun join(room: String, nick: String) {
    ask(Address.service(room), IQ.Type.set, "<subscribe node='${node(room)}' jid='${esc(ownJid)}'/>") { reply, e ->
      val state = reply?.extensions.orEmpty().filterIsInstance<Subscription>().firstOrNull()?.state
      val exit = when {
        state == Subscription.State.pending -> RoomExit.DENIED to "The owner has not approved the subscription yet"
        e == null || Address.service(room) == ownJid -> null
        condition(e) == StanzaError.Condition.feature_not_implemented -> null
        condition(e).let { it == null || it == StanzaError.Condition.remote_server_timeout || it == StanzaError.Condition.remote_server_not_found ||
          it == StanzaError.Condition.resource_constraint || it == StanzaError.Condition.internal_server_error } -> RoomExit.LOST to text(e)
        else -> RoomExit.DENIED to text(e)
      }
      if (exit != null) return@ask listener.onRoomLeft(room, exit.first, exit.second)
      rank(room) { rank ->
        joined[room] = nick
        listener.onOccupant(room, Occupant(nick, ownJid, rank, rank < Rank.NONE || room in open))
        listener.onRoomJoined(room, nick, false)
      }
    }
  }

  fun leave(room: String) {
    joined.remove(room)
    ask(Address.service(room), IQ.Type.set, "<unsubscribe node='${node(room)}' jid='${esc(ownJid)}'/>") { _, _ -> }
  }

  // Записи

  private fun items(room: String, limit: String, ids: List<String> = emptyList(), done: (List<Item>?, Exception?) -> Unit) =
    ask(Address.service(room), IQ.Type.get, "<items node='${node(room)}' $limit>${ids.joinToString("") { "<item id='${esc(it)}'/>" }}</items>") { reply, e ->
      done(if (reply == null) null else (reply as? PubSub)?.extensions.orEmpty().filterIsInstance<ItemsExtension>().flatMap { it.items }.filterIsInstance<Item>(), e)
    }

  private fun post(item: Item): Post? {
    val payload = (item as? PayloadItem<*>)?.payload ?: return null
    return Atom.read(item.id ?: return null, payload.toXML(XmlEnvironment.EMPTY).toString(), (item as? SignedItem)?.publisher.orEmpty())
  }

  /** Один допис може стати кількома повідомленнями: файли окремо, а текст останнім, бо саме він має справжній номер. */
  private fun messages(room: String, p: Post, delayed: Boolean): List<ChatMessage> {
    val body = p.body
    val millis = if (p.published > 0) p.published else System.currentTimeMillis()
    // Лише серверний атрибут publisher засвідчує автора допису (SEC-11)
    val author = if (p.isVerifiedAuthor) p.jid else ""
    fun message(id: String, text: String, file: Attachment?) = ChatMessage(room, false, id, id, text, millis, delayed = delayed, isRoom = true, nick = p.name, author = author,
      attachment = file, reply = if (p.repliesTo.isEmpty()) null else Reply(p.repliesTo, "", ""))
    val files = p.files.mapIndexed { i, f -> message(if (body.isEmpty() && i == p.files.lastIndex) p.id else Address.part(p.id, i + 1), f.url, f) }
    return if (body.isEmpty()) files else files + message(p.id, body, null)
  }

  /** Текст допису, який змінили після публікації. Якщо він і так той самий, ядро нічого не зробить. */
  private fun edition(room: String, p: Post): ChatMessage? = if (p.updated <= p.published || p.body.isEmpty()) null else
    ChatMessage(room, false, "", "", p.body, p.updated, delayed = true, isRoom = true, nick = p.name, author = if (p.isVerifiedAuthor) p.jid else "", replaces = p.id)

  /** Скільки останніх записів довелося взяти, щоб дістатися до вже показаних. */
  private val window = ConcurrentHashMap<String, Int>()

  /**
   * Сторінками сервери віддають записи по-різному й у різному порядку, а «стільки-то останніх» розуміють усі.
   * Тому вікно просто зростає, доки не охопить потрібне.
   */
  fun archive(q: ArchiveQuery, isNeeded: () -> Boolean, done: (ArchivePage?, ArchiveFailure?) -> Unit) {
    val room = q.room!!
    val anchor = q.after ?: q.before!!
    fun take(size: Int) {
      items(room, "max_items='$size'") { items, e ->
        if (!isNeeded()) return@items
        if (items == null) return@items done(null, if (condition(e) == null) ArchiveFailure.NO_ANSWER else ArchiveFailure.REFUSED)
        val posts = items.mapNotNull(::post).sortedBy { it.published }
        // Сервер може віддавати менше, ніж просили, тому межу видно лише з того, що вікно перестало зростати
        val isAll = items.size < size && items.size <= (seen.put(room, items.size) ?: 0) || items.size < minOf(size, q.limit)
        val at = if (anchor.isEmpty()) posts.size else posts.indexOfFirst { it.id == Address.whole(anchor) }
        if (q.after != null) {
          if (at < 0) return@items if (isAll || size >= MAX) done(null, ArchiveFailure.EXPIRED) else take(size * 2)
          val new = posts.drop(at + 1)
          return@items done(page(room, new, posts.take(at + 1).mapNotNull { edition(room, it) } + new.flatMap { messages(room, it, true) }, true), null)
        }
        if (at <= 0 && !isAll && size < MAX) return@items take(size * 2)
        window[room] = size
        val old = if (at < 0) emptyList() else posts.take(at).takeLast(q.limit)
        done(page(room, old, old.flatMap { messages(room, it, true) }, at <= old.size && (isAll || size >= MAX)), null)
      }
    }
    take(if (q.after != null || anchor.isEmpty()) q.limit.also { seen.remove(room); window.remove(room) } else (window[room] ?: q.limit).let { if (it < MAX) it * 2 else it })
  }

  private val seen = ConcurrentHashMap<String, Int>()

  private fun page(room: String, posts: List<Post>, messages: List<ChatMessage>, complete: Boolean) =
    ArchivePage(messages, posts.firstOrNull()?.id.orEmpty(), posts.lastOrNull()?.id.orEmpty(), complete)

  /** true, якщо подія стосується стрічки. */
  fun onEvent(from: String, event: EventElement): Boolean {
    val room = Address.feed(from, event.event?.node ?: return false)
    if (!joined.containsKey(room)) return false
    if (event.eventType == EventElementType.delete) {
      joined.remove(room)
      listener.onRoomLeft(room, RoomExit.DESTROYED, "")
    }
    val items = (event.event as? ItemsExtension)?.items ?: return true
    items.filterIsInstance<RetractItem>().forEach { removed(room, it.id) }
    val (full, empty) = items.filterIsInstance<Item>().partition { it is PayloadItem<*> }
    received(room, full)
    // Вузол може надсилати самі номери
    val ids = empty.mapNotNull { it.id }
    if (ids.isNotEmpty()) items(room, "", ids) { found, _ -> received(room, found.orEmpty()) }
    return true
  }

  private fun received(room: String, items: List<Item>) = items.mapNotNull(::post).sortedBy { it.published }.forEach { p ->
    messages(room, p, false).forEach(listener::onMessage)
    edition(room, p)?.let(listener::onMessage)
  }

  private fun removed(room: String, id: String) =
    listener.onMessage(ChatMessage(room, false, "", "", "", System.currentTimeMillis(), isRoom = true, retracts = id, isModerated = true))

  // Публікація

  fun send(o: Outgoing) {
    val finish = { e: Exception? ->
      when {
        e == null -> listener.onAccepted(o.stanzaId)
        // Відповіді не було: спробуємо після наступного з'єднання, а той самий номер не дасть опублікувати двічі
        condition(e) == null -> listener.onNotSent(o.stanzaId)
        else -> listener.onRejected(o.stanzaId, text(e))
      }
    }
    val now = System.currentTimeMillis()
    when {
      o.retracts.isNotEmpty() -> retract(o.to, o.retracts) { e -> finish(e.takeIf { condition(it) != StanzaError.Condition.item_not_found }) }
      o.reactsTo.isNotEmpty() -> listener.onRejected(o.stanzaId, "Not supported")
      o.replaces.isNotEmpty() -> items(o.to, "", listOf(Address.whole(o.replaces))) { found, e ->
        val old = found?.firstNotNullOfOrNull(::post)
        if (found == null) return@items finish(e)
        if (old == null) return@items listener.onRejected(o.stanzaId, "The post no longer exists")
        val (title, text) = Atom.split(o.body)
        publish(o.to, old.copy(title = title, text = text, links = emptyList(), updated = maxOf(now, old.published + 1000)), finish)
      }
      else -> {
        val (title, text) = if (o.attachment != null) o.attachment.name to "" else Atom.split(o.body)
        val p = Post(o.stanzaId, title, text, now, now, joined[o.to] ?: Address.local(ownJid), ownJid, listOfNotNull(o.attachment), repliesTo = o.reply?.id.orEmpty().let(Address::whole))
        publish(o.to, p) { e ->
          if (e == null) messages(o.to, p, false).forEach(listener::onMessage)
          finish(e)
        }
      }
    }
  }

  private fun publish(room: String, p: Post, done: (Exception?) -> Unit) =
    ask(Address.service(room), IQ.Type.set, "<publish node='${node(room)}'><item id='${esc(p.id)}'>${Atom.write(p, room)}</item></publish>") { _, e -> done(e) }

  private fun retract(room: String, id: String, done: (Exception?) -> Unit) =
    ask(Address.service(room), IQ.Type.set, "<retract node='${node(room)}' notify='true'><item id='${esc(Address.whole(id))}'/></retract>") { _, e -> done(e) }

  fun moderate(room: String, id: String, done: (String?) -> Unit) = retract(room, id) { e ->
    if (e == null) removed(room, Address.whole(id))
    done(e?.let(::text))
  }

  // Керування

  private fun form(kind: String, fields: Map<String, String>) = "<x xmlns='jabber:x:data' type='submit'><field var='FORM_TYPE' type='hidden'><value>$PUBSUB#$kind</value></field>" +
    fields.entries.joinToString("") { "<field var='pubsub#${it.key}'><value>${esc(it.value)}</value></field>" } + "</x>"

  /** Створює стрічку на першій службі, яка дозволить, а якщо такої немає, то на власній адресі. Блокує. */
  fun create(disco: ServiceDiscoveryManager, title: String, description: String, done: (String?, String) -> Unit) {
    val found = disco.findServicesDiscoverInfo(PUBSUB, false, true).filter { it.hasIdentity("pubsub", "service") }.mapNotNull { it.from?.toString() }
    val name = UUID.randomUUID().toString().replace("-", "").take(16)
    val basic = mapOf("title" to title, "description" to description, "access_model" to "open", "persist_items" to "true")
    val full = basic + mapOf("type" to TYPE, "publish_model" to "publishers", "max_items" to "max", "notify_retract" to "true",
      "send_last_published_item" to "never", "itemreply" to "publisher")
    fun attempt(places: List<String>, fields: Map<String, String>) {
      val service = places.first()
      ask(service, IQ.Type.set, "<create node='$name'/><configure>${form("node_config", fields)}</configure>") { _, e ->
        val c = condition(e)
        when {
          e == null -> done(Address.feed(service, name), "")
          c == null -> done(null, text(e))
          // Сервер не зрозумів чогось із налаштувань
          fields !== basic && (c == StanzaError.Condition.bad_request || c == StanzaError.Condition.not_acceptable || c == StanzaError.Condition.conflict) -> attempt(places, basic)
          places.size > 1 -> attempt(places.drop(1), full)
          else -> done(null, text(e))
        }
      }
    }
    attempt(found + ownJid, full)
  }

  fun configure(room: String, values: Map<String, String>, done: (String?) -> Unit) {
    val fields = values.mapNotNull { (k, v) -> if (k == "muc#roomconfig_roomname") "title" to v else if (k == "description") k to v else null }.toMap()
    ask(Address.service(room), IQ.Type.set, "<configure node='${node(room)}'>${form("node_config", fields)}</configure>", true) { _, e -> done(e?.let(::text)) }
  }

  fun describe(room: String, text: String) = configure(room, mapOf("description" to text)) { e ->
    if (e == null) listener.onRoomSubject(room, text) else Log.w(TAG, "Опис стрічки: $e")
  }

  fun setRank(room: String, jid: String, rank: Rank, done: (String?) -> Unit) {
    val name = when (rank) { Rank.OWNER, Rank.ADMIN -> "owner"; Rank.MEMBER -> "publisher"; Rank.NONE -> "none"; Rank.OUTCAST -> "outcast" }
    ask(Address.service(room), IQ.Type.set, "<affiliations node='${node(room)}'><affiliation jid='${esc(jid)}' affiliation='$name'/></affiliations>", true) { _, e -> done(e?.let(::text)) }
  }

  fun destroy(room: String, done: (String?) -> Unit) = ask(Address.service(room), IQ.Type.set, "<delete node='${node(room)}'/>", true) { _, e ->
    if (e == null) joined.remove(room)
    done(e?.let(::text))
  }

  // Список підписок для інших пристроїв (XEP-0330)

  private val ids = ConcurrentHashMap<String, String>()

  private fun idOf(room: String) = ids[room] ?: MessageDigest.getInstance("SHA-1").digest("${Address.service(room)}<${Address.node(room)}<$ownJid".toByteArray()).joinToString("") { "%02x".format(it) }

  private fun bookmark(item: PayloadItem<*>): Bookmark? {
    val e = Rooms.tree(item) ?: return null
    val room = Address.feed("xmpp:${e.getAttributeValue("server")}", e.getAttributeValue("node") ?: return null)
    ids[room] = item.id ?: return null
    return Bookmark(room, e.getFirstElement("title", SUBSCRIPTION)?.text.orEmpty(), "", "", true)
  }

  fun loadBookmarks() = ask(ownJid, IQ.Type.get, "<items node='$SUBSCRIPTIONS'/>") { reply, _ ->
    val items = (reply as? PubSub)?.extensions?.filterIsInstance<ItemsExtension>()?.flatMap { it.items }?.filterIsInstance<PayloadItem<*>>() ?: return@ask
    listener.onBookmarks(items.mapNotNull(::bookmark), true, true)
  }

  fun onBookmarks(list: ItemsExtension) {
    for (r in list.items.filterIsInstance<RetractItem>()) ids.entries.firstOrNull { it.value == r.id }?.let { ids.remove(it.key); listener.onBookmarkRemoved(it.key) }
    list.items.filterIsInstance<PayloadItem<*>>().mapNotNull(::bookmark).ifEmpty { null }?.let { listener.onBookmarks(it, false, true) }
  }

  fun saveBookmark(b: Bookmark, done: (String?) -> Unit) = rooms.publishPrivate(SUBSCRIPTIONS, idOf(b.room),
    "<subscription xmlns='$SUBSCRIPTION' server='${esc(Address.service(b.room))}' node='${node(b.room)}'><title>${esc(b.name)}</title></subscription>") { e ->
    if (e == null) ids[b.room] = idOf(b.room)
    done(e)
  }

  fun removeBookmark(room: String, done: (String?) -> Unit) = rooms.retract(SUBSCRIPTIONS, idOf(room)) { e -> done(if (e != null && "not" in e && "found" in e) null else e) }

  /** Запис разом із тим, хто його опублікував: Smack цього не зберігає. */
  private class SignedItem(namespace: ItemNamespace, id: String?, node: String?, payload: SimplePayload, val publisher: String) : PayloadItem<SimplePayload>(namespace, id, node, payload)

  private class SignedItemProvider : ItemProvider() {
    override fun parse(parser: XmlPullParser, initialDepth: Int, environment: XmlEnvironment?, context: JxmppContext?): Item {
      val publisher = parser.getAttributeValue("publisher")
      val item = super.parse(parser, initialDepth, environment, context)
      val payload = (item as? PayloadItem<*>)?.payload as? SimplePayload ?: return item
      val jid = try { publisher?.let { JidCreate.bareFrom(it).toString() } } catch (_: Exception) { null } ?: return item
      return SignedItem(ItemNamespace.fromXmlns(item.namespace), item.id, item.node, payload, jid)
    }
  }

  /** Бібліотека розриває з'єднання на невідомому їй становищі, як-от publish-only, і на адресі без імені. */
  private class AffiliationProvider : ExtensionElementProvider<Affiliation>() {
    override fun parse(parser: XmlPullParser, initialDepth: Int, environment: XmlEnvironment?, context: JxmppContext?): Affiliation {
      val name = parser.getAttributeValue("affiliation")
      val type = if (name == "publish-only") Affiliation.Type.publisher else Affiliation.Type.entries.firstOrNull { it.name == name } ?: Affiliation.Type.none
      val space = Affiliation.AffiliationNamespace.fromXmlns(parser.namespace)
      val jid = try { parser.getAttributeValue("jid")?.let(JidCreate::bareFrom) } catch (_: Exception) { null }
      return if (jid != null) Affiliation(jid, type, space) else Affiliation(parser.getAttributeValue("node") ?: "?", type, space)
    }
  }

  companion object {
    const val PUBSUB = "http://jabber.org/protocol/pubsub"
    private const val OWNER = "$PUBSUB#owner"
    /** Вид вузла з Pubsub Social Feed. */
    const val TYPE = "urn:xmpp:pubsub-social-feed:1"
    const val SUBSCRIPTIONS = "urn:xmpp:pubsub:subscription"
    private const val SUBSCRIPTION = "urn:xmpp:pubsub:subscription:0"
    /** Глибше за стільки записів не гортаємо. */
    private const val MAX = 3200

    fun register() {
      for (space in listOf(PUBSUB, "$PUBSUB#event")) ProviderManager.addExtensionProvider("item", space, SignedItemProvider())
      for (space in listOf(PUBSUB, OWNER)) ProviderManager.addExtensionProvider("affiliation", space, AffiliationProvider())
    }
  }
}
