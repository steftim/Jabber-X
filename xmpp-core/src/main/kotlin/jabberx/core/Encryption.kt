package jabberx.core

/**
 * Один вид шифрування повідомлень: кому можна писати, чим зашифровано, як відкрити. Частина [Account], викликається в [CoreThread].
 *
 * Головне правило: чат, у якому шифрування вже було, ніколи сам не повертається до відкритого тексту.
 */
internal abstract class Encryption(protected val a: Account) {
  protected val store get() = a.store
  protected val transport get() = a.transport
  protected val me get() = a.me.jid

  sealed interface Plan {
    object Plain : Plan
    /** Ключі ще завантажуються; після відповіді черга переглядається знову. */
    object Wait : Plan
    class Encrypt(val scheme: Scheme, val to: List<Pair<String, Int>>) : Plan
    /** Повідомлення чекає, доки людина вирішить, чи довіряти новим ключам. */
    class Ask(val keys: List<EncryptionKey>) : Plan
    /** [isUnreadable]: співрозмовник шифрування не має, тож людина може вирішити написати відкрито. */
    class Fail(val reason: String, val isUnreadable: Boolean = false) : Plan
  }

  /** Відбиток, яким позначаються власні повідомлення; порожній, якщо цей вид автора не засвідчує. */
  open val signer get() = ""

  /**
   * Без [isRequired] відкритим текстом ідуть лише чати, де шифрування неможливе: відкриті кімнати й кімнати зі схованими
   * адресами. Якщо в когось просто немає ключів, повідомлення не надсилається, доки людина сама не вимкне шифрування.
   */
  abstract fun plan(peer: PeerRow, isRequired: Boolean): Plan
  /** Уже відомі ключі учасників чату, про які людину ще не питали. */
  abstract fun undecided(peer: PeerRow): List<EncryptionKey>
  abstract fun seal(o: Outgoing, plan: Plan): Outgoing
  /** Для екрана налаштувань. Без співрозмовника: лише власні ключі. */
  abstract fun describe(peer: PeerRow?, done: (ChatEncryption) -> Unit)
  abstract fun setTrust(jid: String, device: Int, trust: KeyTrust): Boolean
  /** Наступна спроба спитає сервер ще раз про тих, чиїх ключів досі немає. */
  open fun retry(peer: PeerRow) {}
  /** Усе пропущене прочитано. */
  open fun settle() {}

  protected fun isNeverEncrypted(peer: PeerRow) = peer.id == a.me.id || peer.kind == Store.OCCUPANT || peer.isChannel
  protected fun nameOf(jid: String) = store.peer(jid)?.let(a::displayName) ?: jid
  /** Хто читатиме повідомлення, крім нас. null: кімната відкрита або ховає адреси. */
  protected fun readers(peer: PeerRow): List<String>? = if (peer.isRoom) a.groups.readers(peer.id) else listOf(peer.jid)

  /** Чи може чат узагалі бути зашифрованим; null: про кімнату ще невідомо. */
  fun isPossible(peer: PeerRow): Boolean? = when {
    isNeverEncrypted(peer) -> false
    !peer.isRoom -> true
    !a.groups.isDescribed(peer.id) -> null
    else -> a.groups.readers(peer.id) != null
  }

  /** Розшифровує повідомлення; null: показувати нічого. Уже відоме повертається з будь-яким текстом. */
  fun open(m: ChatMessage, isHistory: Boolean): ChatMessage? {
    val (peer, jid, outgoing) = senderOf(m) ?: return null
    if (peer != null) {
      val known = store.same(peer.id, outgoing, m)
      // Прочитати те, що раніше не вдалося, можуть ключі з резервної копії
      if (known != null && !((known.text == Omemo.UNREADABLE || known.text == Pgp.NO_KEY) && isRevealed(m))) return if (m.replaces.isEmpty()) m.copy(body = Omemo.UNREADABLE) else null
      if (m.replaces.isNotEmpty() && store.isAlias(peer.id, m.stanzaId, m.archiveId)) return null
    }
    return open(m, peer, jid, outgoing, isHistory)
  }

  protected open fun isRevealed(m: ChatMessage) = false

  protected data class Sender(val peer: PeerRow?, /** null, якщо адреса прихована. */ val jid: String?, val outgoing: Boolean)

  protected fun senderOf(m: ChatMessage): Sender? {
    val peer = store.peer(m.peer)
    if (m.isRoom && peer?.isRoom != true) return null
    val author = if (m.isRoom && m.nick.isNotEmpty()) a.authorOf(peer!!.id, m) else null
    if (m.isRoom && author == null) return null
    val outgoing = m.outgoing || peer?.id == a.me.id || author?.id == a.me.id
    val jid = when {
      outgoing -> me
      author != null -> author.jid.takeIf { author.kind == Store.PERSON }
      else -> m.peer.takeIf { '/' !in it }
    }
    return Sender(peer, jid, outgoing)
  }

  /** [jid]: справжня адреса автора; null, якщо вона прихована. */
  protected abstract fun open(m: ChatMessage, peer: PeerRow?, jid: String?, outgoing: Boolean, isHistory: Boolean): ChatMessage?

  /** Для видів, що шифрують лише текст: відповідь і посилання на файл розпізнаються після відкриття. */
  protected fun opened(m: ChatMessage, text: String, signer: String = ""): ChatMessage {
    val (body, quote) = if (m.reply == null || m.quoteRange == null) text to "" else Annotations.split(text, m.quoteRange)
    val file = SealedFile.parse(body.trim())
    return m.copy(body = if (file != null) body.trim() else body, reply = m.reply?.copy(quote = quote), attachment = file?.attachment(), signer = signer)
  }
}
