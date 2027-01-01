package jabberx.core

import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.MessageBuilder
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
import org.jivesoftware.smack.provider.ProviderManager
import org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements
import org.jivesoftware.smackx.hints.element.NoStoreHint
import org.jivesoftware.smackx.hints.element.StoreHint
import org.jivesoftware.smackx.message_correct.element.MessageCorrectExtension
import org.jivesoftware.smackx.receipts.DeliveryReceipt

/** Те, що додає до повідомлень зв'язки між ними: відповіді, виправлення, реакції, видалення. */
internal object Annotations {
  const val REPLY = "urn:xmpp:reply:0"
  const val FALLBACK = "urn:xmpp:fallback:0"
  const val REPLACE = "urn:xmpp:message-correct:0"
  const val REACTIONS = "urn:xmpp:reactions:0"
  const val RETRACT = "urn:xmpp:message-retract:1"
  const val MODERATE = "urn:xmpp:message-moderate:1"
  const val STYLING = "urn:xmpp:styling:0"
  private const val OLD_RETRACT = "urn:xmpp:message-retract:0"
  private const val OLD_MODERATE = "urn:xmpp:message-moderate:0"
  private const val FASTEN = "urn:xmpp:fasten:0"
  private const val OCCUPANT = "urn:xmpp:occupant-id:0"
  private const val MAX_REACTIONS = 20

  /** Власний розбір Smack губить у цих елементах потрібне: наприклад, межі запасного тексту. */
  fun register() {
    Feeds.register()
    val provider = StandardExtensionElementProvider.INSTANCE
    ProviderManager.addExtensionProvider("fallback", FALLBACK, provider)
    ProviderManager.addExtensionProvider("retract", OLD_RETRACT, provider)
    ProviderManager.addExtensionProvider("apply-to", FASTEN, provider)
  }

  class Parsed(
    /** Текст без частин, призначених для клієнтів без підтримки. */
    val body: String,
    val reply: Reply?, val replaces: String, val retracts: String, val isModerated: Boolean,
    val reactsTo: String, val reactions: List<String>, val occupant: String, val isPlain: Boolean, val quoteRange: IntRange?,
  )

  private fun Message.child(name: String, namespace: String) = getExtensionElement(name, namespace) as? StandardExtensionElement
  private fun StandardExtensionElement.id() = getAttributeValue("id").orEmpty()

  fun read(m: Message): Parsed {
    // Поза конвертом PQ-OMEMO2 не довіряємо нічому, крім номера, який поставила сама кімната
    if (PqXml.isIn(m)) return Parsed("", null, "", "", false, "", emptyList(), m.child("occupant-id", OCCUPANT)?.id().orEmpty(), false, null)
    val retract = m.child("retract", RETRACT)
    val fastened = m.child("apply-to", FASTEN)
    val oldModerated = fastened?.getFirstElement("moderated", OLD_MODERATE)?.takeIf { it.getFirstElement("retract", OLD_RETRACT) != null }
    val retracts = retract?.id() ?: fastened?.takeIf { oldModerated != null || it.getFirstElement("retract", OLD_RETRACT) != null }?.id()
    val reactions = m.child("reactions", REACTIONS)
    val reply = m.child("reply", REPLY)?.takeIf { it.id().isNotEmpty() }
    val range = if (reply == null) null else quoteRange(m)
    val (body, quote) = if (range == null) m.body.orEmpty() to "" else split(m.body.orEmpty(), range)
    return Parsed(
      body, reply?.let { Reply(it.id(), it.getAttributeValue("to").orEmpty(), quote) },
      MessageCorrectExtension.from(m)?.idInitialMessage.orEmpty(),
      retracts.orEmpty(), oldModerated != null || retract?.getFirstElement("moderated", MODERATE) != null,
      reactions?.id().orEmpty(),
      reactions?.getElements("reaction", REACTIONS).orEmpty().map { Emojis.full(it.text.orEmpty().trim()) }.filter(::isReaction).distinct().take(MAX_REACTIONS),
      m.child("occupant-id", OCCUPANT)?.id().orEmpty(),
      m.getExtensionElement("unstyled", STYLING) != null, range,
    )
  }

  /** Реакцією може бути будь-який рядок, а показується вона зображенням: довільний текст відкидається. */
  fun isReaction(text: String) = text.length in 1..32 && text.none { it.isLetter() || it.isWhitespace() || it.isISOControl() } &&
    Emojis.points(text).any { it >= 0xA9 && !Character.isDigit(it) }

  private fun quoteRange(m: Message): IntRange? {
    val range = m.getExtensions("fallback", FALLBACK).filterIsInstance<StandardExtensionElement>()
      .firstOrNull { it.getAttributeValue("for") == REPLY }?.getFirstElement("body", FALLBACK) ?: return null
    return (range.getAttributeValue("start")?.toIntOrNull() ?: 0)..(range.getAttributeValue("end")?.toIntOrNull() ?: Int.MAX_VALUE)
  }

  /** Відділяє від тексту цитату, додану для клієнтів без підтримки відповідей. Межі рахуються в символах Unicode, кінець не входить. */
  fun split(body: String, range: IntRange): Pair<String, String> {
    val length = body.codePointCount(0, body.length)
    val start = range.first.coerceIn(0, length)
    val end = range.last.coerceIn(start, length)
    val from = body.offsetByCodePoints(0, start)
    val to = body.offsetByCodePoints(from, end - start)
    val quote = body.substring(from, to).trim('\n').split('\n').joinToString("\n", transform = Styling::unquote)
    return (body.substring(0, from) + body.substring(to)).trimStart('\n') to quote
  }

  private fun element(name: String, namespace: String) = StandardExtensionElement.builder(name, namespace)

  // Посилання на файл впізнають, лише коли воно є всім текстом
  private fun quoteOf(o: Outgoing): String {
    val quote = o.reply?.quote.orEmpty()
    return if (quote.isEmpty() || o.attachment != null) "" else quote.split('\n').joinToString("") { "> $it\n" }
  }

  /** Увесь текст повідомлення разом із цитатою. */
  fun text(o: Outgoing) = quoteOf(o) + o.body

  /** Усе повідомлення як вміст конверта PQ-OMEMO2. */
  fun content(o: Outgoing): String {
    val m = StanzaBuilder.buildMessage()
    if (o.isMark) {
      if (o.deliveredId.isNotEmpty()) m.addExtension(DeliveryReceipt(o.deliveredId))
      if (o.displayedId.isNotEmpty()) m.addExtension(ChatMarkersElements.DisplayedExtension(o.displayedId))
    } else write(m, o.copy(sealed = null))
    val message = m.build()
    // Підказки призначені серверові, а він сюди не зазирає
    val rest = message.extensions.filter { it !is Message.Body && it !is StoreHint }.joinToString("") { it.toXML(XmlEnvironment.EMPTY) }
    return (message.body?.let { "<body xmlns='jabber:client'>${Envelope.esc(it)}</body>" }.orEmpty()) + rest
  }

  private fun writeSealed(m: MessageBuilder, s: Sealed) {
    m.addExtension(PqXml.write(s)).addExtension(PqXml.method()).addExtension(if (s.isService) NoStoreHint.INSTANCE else StoreHint.INSTANCE)
    if (!s.isService) m.setBody(PqXml.FALLBACK)
  }

  /** Додає до станзи текст, вкладення і зв'язки. */
  fun write(m: MessageBuilder, o: Outgoing) {
    if (o.sealed?.pq != null) return writeSealed(m, o.sealed)
    val id = o.retracts.ifEmpty { o.reactsTo }
    if (id.isNotEmpty()) {
      if (o.retracts.isNotEmpty()) {
        m.setBody("This person deleted a message, but your app does not support this.")
        m.addExtension(element("retract", RETRACT).addAttribute("id", id).build())
        m.addExtension(element("fallback", FALLBACK).addAttribute("for", RETRACT).build())
      } else {
        val all = element("reactions", REACTIONS).addAttribute("id", id)
        o.reactions.forEach { all.addElement(element("reaction", REACTIONS).setText(it).build()) }
        m.addExtension(all.build())
      }
      // Без тексту сервер не зберіг би станзу в архіві, і про неї не дізналися б інші пристрої
      m.addExtension(StoreHint.INSTANCE)
      return
    }
    val reply = o.reply
    val quote = quoteOf(o)
    if (o.sealed == null) m.setBody(text(o)) else {
      val isPgp = o.sealed.isPgp
      m.addExtension(if (isPgp) PgpXml.write(o.sealed) else OmemoXml.write(o.sealed))
      m.addExtension(StoreHint.INSTANCE)
      if (o.sealed.payload == null) return
      m.addExtension(if (isPgp) PgpXml.method() else OmemoXml.method())
      m.setBody(if (isPgp) PgpXml.FALLBACK else OmemoXml.FALLBACK)
    }
    if (reply != null) m.addExtension(element("reply", REPLY).addAttribute("to", reply.to).addAttribute("id", reply.id).build())
    if (quote.isNotEmpty()) {
      val range = element("body", FALLBACK).addAttribute("start", "0").addAttribute("end", quote.codePointCount(0, quote.length).toString())
      m.addExtension(element("fallback", FALLBACK).addAttribute("for", REPLY).addElement(range.build()).build())
    }
    if (o.replaces.isNotEmpty()) m.addExtension(MessageCorrectExtension(o.replaces))
    if (o.sealed == null) o.attachment?.let(Attachments::write)?.forEach(m::addExtension)
  }
}
