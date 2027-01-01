package jabberx.core

import org.drinkless.tdlib.TdApi
import java.util.UUID

/** Дія над старішим повідомленням, яка ще чекає на сервер. */
class OutboxRow(val chatId: Long, val kind: Kind, val target: String, val stanzaId: String, val value: String, /** Що повернути, якщо сервер відмовить. */ val before: String,
  /** Чим зашифровано повідомлення, якого стосується дія. */ val encryption: Int = 0) {
  enum class Kind { EDIT, REACT, RETRACT }
}

data class ReactionRow(val target: String, val sender: Long, val emojis: List<String>, val millis: Long, val encryption: Int = 0)

/** Виправлення або видалення повідомлення, якого ще немає в базі: архів читається від нових до старих. */
class WaitingRow(
  val chatId: Long, val target: String, val isRetraction: Boolean, val outgoing: Boolean, val sender: Long, val occupant: String,
  val isModerated: Boolean, val millis: Long, val text: String, val media: Media?, val isPlain: Boolean, val aliases: List<String>,
  val encryption: Int = 0, val signer: String = "",
)

/** Відповіді, виправлення, реакції й видалення в усіх. Частина [Account], викликається в [CoreThread]. */
internal class Changes(private val a: Account) {
  private val store get() = a.store

  /** Повідомлення, які треба оновити в інтерфейсі після запису всієї сторінки. */
  class Batch {
    val edited = LinkedHashSet<Pair<Long, Long>>()
    val reacted = LinkedHashSet<Pair<Long, Long>>()
    val removed = LinkedHashSet<Pair<Long, Long>>()
  }

  /** Номер, яким на це повідомлення посилаються інші. У кімнаті його дає сама кімната, бо номерам авторів вірити не можна. */
  fun refOf(m: MessageRow) = if (m.chatId < 0) m.archiveId.ifEmpty { m.stanzaId } else m.stanzaId

  private fun canRefer(m: MessageRow) = !m.service && m.state == Store.DONE && refOf(m).isNotEmpty()

  // Отримане

  private fun isAuthor(m: MessageRow, outgoing: Boolean, sender: Long, occupant: String) = m.outgoing == outgoing &&
    (outgoing || if (m.occupant.isNotEmpty() && occupant.isNotEmpty()) m.occupant == occupant else m.sender == sender)

  /** Повідомлення PQ-OMEMO2 змінює лише власник того самого ключа, інакше підмінити його міг би сервер. */
  private fun isSignedFor(m: MessageRow, encryption: Int, signer: String) = m.encryption != Omemo.PQ || encryption == Omemo.PQ && signer == m.signer
  /**
   * Те саме для тексту. Зашифроване повідомлення виправляють лише тим самим видом шифрування (SEC-09) або PQ-OMEMO2, де
   * автора засвідчено завжди. OpenPGP без підпису міг би написати й сервер (SEC-25).
   */
  private fun isEditSafe(m: MessageRow, encryption: Int, signer: String) =
    isSignedFor(m, encryption, signer) && (m.encryption == Omemo.OFF || encryption == m.encryption || encryption == Omemo.PQ) &&
      (m.encryption != Omemo.PGP || m.signer.isEmpty() || encryption == Omemo.PGP && signer == m.signer)
  private fun isReactionSafe(target: MessageRow?, encryption: Int) = target?.encryption != Omemo.PQ || encryption == Omemo.PQ

  /** false: дію треба показати як звичайне повідомлення. */
  fun apply(m: ChatMessage, origin: Account.Origin, batch: Batch): Boolean {
    val isHistory = origin == Account.Origin.HISTORY
    val peer = when {
      m.isRoom -> store.peer(m.peer)?.takeIf { it.isRoom } ?: return true
      // Незнайомець не створює чат реакцією
      origin == Account.Origin.LIVE && !m.outgoing -> store.peer(m.peer) ?: return m.replaces.isEmpty()
      else -> a.peerFor(m.peer)
    }
    if (peer.isRoom != m.isRoom) return true
    a.ensureChat(peer.id)
    val id = peer.id
    if (m.retracts.isNotEmpty() && m.isModerated) {
      // Модератором може бути лише сама кімната, а не хтось у ній
      if (m.isRoom && m.nick.isEmpty()) {
        retract(id, m, outgoing = false, sender = 0, batch)
        // Файли допису стрічки зникають разом із ним
        for (part in generateSequence(1) { it + 1 }.map { Address.part(m.retracts, it) }.takeWhile { store.byRef(id, it).isNotEmpty() }) retract(id, m.copy(retracts = part), outgoing = false, sender = 0, batch)
      }
      return true
    }
    if (m.isRoom && m.nick.isEmpty()) return true
    val author = if (m.isRoom) a.authorOf(id, m) else null
    val outgoing = m.outgoing || id == a.me.id || author?.id == a.me.id
    val sender = if (outgoing) 0L else author?.id ?: 0L
    fun isBeingChanged(kind: OutboxRow.Kind, target: String) = outgoing && store.outbox(id, kind, target) != null
    when {
      m.retracts.isNotEmpty() -> retract(id, m, outgoing, sender, batch)
      m.reactsTo.isNotEmpty() -> {
        if (isBeingChanged(OutboxRow.Kind.REACT, m.reactsTo)) return true
        val who = if (outgoing) a.me.id else author?.id ?: id
        val old = store.reaction(id, m.reactsTo, who)
        if (isHistory && old != null && old.millis >= m.millis) return true
        // Відкрита реакція не може ні з'явитися під захищеним повідомленням, ні замінити захищену
        if (!isReactionSafe(store.byRef(id, m.reactsTo).firstOrNull(), m.encryption) || old?.encryption == Omemo.PQ && m.encryption != Omemo.PQ) return true
        store.setReaction(id, m.reactsTo, who, m.reactions, m.millis, m.encryption)
        if (old?.emojis.orEmpty() != m.reactions) store.byRef(id, m.reactsTo).firstOrNull()?.let { batch.reacted += id to it.id }
      }
      else -> return edit(id, m, outgoing, sender, isHistory, isBeingChanged(OutboxRow.Kind.EDIT, m.replaces), batch)
    }
    return true
  }

  private fun edit(id: Long, m: ChatMessage, outgoing: Boolean, sender: Long, isHistory: Boolean, isBusy: Boolean, batch: Batch): Boolean {
    if (m.body.isEmpty() || isBusy) return true
    val rows = store.byRef(id, m.replaces)
    val row = rows.firstOrNull { isAuthor(it, outgoing, sender, m.occupant) && isEditSafe(it, m.encryption, m.signer) }
    val aliases = listOf(m.stanzaId, m.archiveId).filter { it.isNotEmpty() }
    if (row == null) {
      // Чуже повідомлення виправити не можна, але сам текст не ховаємо
      if (rows.isNotEmpty()) return false
      if (store.isDeletedRef(id, m.replaces)) return true
      if (!isHistory && !a.canLoadOlder(id) && store.chat(id)!!.cleared == 0L) return false
      store.addWaiting(WaitingRow(id, m.replaces, false, outgoing, sender, m.occupant, false, m.millis, m.body, m.attachment?.let(a::mediaOf), m.isPlain, aliases, m.encryption, m.signer))
      return true
    }
    if (row.state != Store.DONE || isHistory && row.editMillis >= m.millis) return true
    aliases.forEach { store.addAlias(id, it, row.stanzaId) }
    // Відкрите виправлення зашифрованого тексту не повинне виглядати захищеним
    if (m.encryption < row.encryption) store.setEncrypted(row, m.encryption)
    val text = if (m.isPlain) m.body else withoutQuote(row, m.body)
    if (row.text == text && row.isPlain == m.isPlain) return true
    a.keep(row, false, m.millis)
    store.setEdited(row, text, m.attachment?.let(a::mediaOf), m.isPlain, m.millis)
    batch.edited += id to row.id
    return true
  }

  /**
   * Перетворює цитату на початку тексту на звичайну відповідь, якщо процитоване повідомлення відоме.
   * Історія надходить від нових до старих, тож разом зі сторінкою [fresh] перевіряються й новіші за неї цитати.
   */
  fun linkQuotes(chatId: Long, fresh: List<MessageRow>, isHistory: Boolean) {
    val rows = if (isHistory) store.quotations(chatId, fresh.minOf { it.id }) else fresh.filter { it.text.startsWith('>') && it.replyId.isEmpty() && it.media == null && !it.isPlain && !it.service }
    for (row in rows) {
      val (quote, rest) = Quotes.split(row.text) ?: continue
      val target = store.messagesBefore(chatId, row.id, Quotes.DEPTH).firstOrNull { canRefer(it) && isQuoted(quote, it) } ?: continue
      store.setReply(row, rest, Reply(refOf(target), a.addressOf(target), quote))
    }
    // Відповідь позначено, а цитату в тексті ні
    for (row in fresh) if (row.replyId.isNotEmpty() && row.quote.isEmpty()) {
      val text = withoutQuote(row, row.text)
      if (text != row.text) store.setReply(row, text, Reply(row.replyId, row.replyTo, Quotes.split(row.text)!!.first))
    }
  }

  private fun isQuoted(quote: String, m: MessageRow) = Quotes.isOf(quote, m.text) || m.media != null && store.file(m.media.file)?.let { quote == it.url || quote == it.name } == true

  /** Виправлення від такого клієнта знову містить цитату. */
  private fun withoutQuote(row: MessageRow, text: String): String {
    val (quote, rest) = (if (row.replyId.isEmpty()) null else Quotes.split(text)) ?: return text
    return if (row.quote.isNotEmpty() && Quotes.isOf(quote, row.quote) || repliedTo(row)?.let { isQuoted(quote, it) } == true) rest else text
  }

  private fun retract(id: Long, m: ChatMessage, outgoing: Boolean, sender: Long, batch: Batch) {
    val rows = store.byRef(id, m.retracts)
    val row = rows.firstOrNull { m.isModerated || isAuthor(it, outgoing, sender, m.occupant) && isSignedFor(it, m.encryption, m.signer) }
    if (row != null) batch.removed += id to row.id
    else if (rows.isEmpty()) store.addWaiting(WaitingRow(id, m.retracts, true, outgoing, sender, m.occupant, m.isModerated, m.millis, "", null, false, emptyList(), m.encryption, m.signer))
  }

  /** Застосовує до щойно доданого повідомлення те, що надійшло раніше за нього; null: його вже прибрано. */
  fun settle(row: MessageRow): MessageRow? {
    val waiting = store.takeWaiting(row).filter { it.isModerated || isAuthor(row, it.outgoing, it.sender, it.occupant) && (if (it.isRetraction) isSignedFor(row, it.encryption, it.signer) else isEditSafe(row, it.encryption, it.signer)) }
    if (waiting.any { it.isRetraction }) {
      store.deleteMessage(row.chatId, row.id)
      return null
    }
    val last = waiting.maxByOrNull { it.millis } ?: return row
    waiting.flatMap { it.aliases }.forEach { store.addAlias(row.chatId, it, row.stanzaId) }
    store.setEdited(row, if (last.isPlain) last.text else withoutQuote(row, last.text), last.media, last.isPlain, last.millis)
    if (last.encryption < row.encryption) store.setEncrypted(row, last.encryption)
    return store.message(row.chatId, row.id)
  }

  fun emitEdited(chatId: Long, id: Long) {
    val m = store.message(chatId, id) ?: return
    a.emit(TdApi.UpdateMessageContent(chatId, id, a.content(m)))
    a.emit(TdApi.UpdateMessageEdited(chatId, id, (m.editMillis / 1000).toInt(), null))
    if (store.lastMessage(chatId)?.id == id) a.emitLastMessage(chatId)
    a.updateNotification(m)
  }

  fun emitReactions(chatId: Long, id: Long) {
    val m = store.message(chatId, id) ?: return
    a.emit(TdApi.UpdateMessageInteractionInfo(chatId, id, interaction(m)))
  }

  // Опис для інтерфейсу

  /** Останні реакції кожного; після виправлення на те саме повідомлення посилаються різними номерами. */
  private fun reactions(m: MessageRow): List<ReactionRow> = store.reactions(m).filter { isReactionSafe(m, it.encryption) }
    .groupBy { it.sender }.map { (_, all) -> all.maxBy { it.millis } }.map { r -> r.copy(emojis = r.emojis.map(Emojis::full).distinct()) }.filter { it.emojis.isNotEmpty() }.sortedBy { it.millis }

  fun interaction(m: MessageRow): TdApi.MessageInteractionInfo? {
    val all = reactions(m).ifEmpty { return null }
    val list = all.flatMap { it.emojis }.distinct().map { emoji ->
      val who = all.filter { emoji in it.emojis }.map { it.sender }
      val isMine = a.me.id in who
      TdApi.MessageReaction(TdApi.ReactionTypeEmoji(emoji), who.size, isMine, if (isMine) TdApi.MessageSenderUser(a.me.id) else null,
        who.takeLast(3).reversed().map { TdApi.MessageSenderUser(it) }.toTypedArray())
    }.sortedByDescending { it.totalCount }
    return TdApi.MessageInteractionInfo(0, 0, null, TdApi.MessageReactions(list.toTypedArray(), false, emptyArray(), true))
  }

  fun added(m: MessageRow, type: TdApi.ReactionType?, offset: String, limit: Int): TdApi.AddedReactions {
    val wanted = (type as? TdApi.ReactionTypeEmoji)?.emoji?.let(Emojis::full)
    val all = reactions(m).sortedByDescending { it.millis }.flatMap { r ->
      r.emojis.filter { wanted == null || it == wanted }
        .map { TdApi.AddedReaction(TdApi.ReactionTypeEmoji(it), TdApi.MessageSenderUser(r.sender), r.sender == a.me.id, (r.millis / 1000).toInt()) }
    }
    val from = offset.toIntOrNull()?.coerceIn(0, all.size) ?: 0
    val to = minOf(all.size, from + limit.coerceIn(1, 100))
    return TdApi.AddedReactions(all.size, all.subList(from, to).toTypedArray(), if (to < all.size) to.toString() else "")
  }

  fun available(m: MessageRow): TdApi.AvailableReactions {
    val list = if (canRefer(m) && a.canWrite(m.chatId)) Emojis.active.map { TdApi.AvailableReaction(TdApi.ReactionTypeEmoji(it), false) } else emptyList()
    return TdApi.AvailableReactions(list.toTypedArray(), emptyArray(), emptyArray(), false, false, null)
  }

  fun repliedTo(m: MessageRow): MessageRow? = if (m.replyId.isEmpty()) null else store.byRef(m.chatId, m.replyId).firstOrNull()

  fun replyTo(m: MessageRow): TdApi.MessageReplyToMessage? {
    if (m.replyId.isEmpty()) return null
    val target = repliedTo(m)
    val quote = m.quote.trim()
    val reply = TdApi.MessageReplyToMessage().apply { chatId = m.chatId; pollOptionId = "" }
    if (target != null) {
      reply.messageId = target.id
      // Клієнти цитують початок самі; виділеною людиною вважаємо лише частину з середини
      if (quote.isNotEmpty() && target.media == null && !target.text.trim().startsWith(quote.removeSuffix("…"))) {
        val position = target.text.indexOf(quote)
        if (position > 0) reply.quote = TdApi.TextQuote(Styling.decode(quote), emptyArray(), position, true)
      }
    } else if (quote.isNotEmpty()) {
      reply.quote = TdApi.TextQuote(Styling.decode(quote), emptyArray(), 0, false)
      val author = if (m.chatId < 0) m.replyTo.substringAfter('/', "") else ""
      val person = if (m.chatId > 0) store.peer(m.replyTo.substringBefore('/')) else null
      reply.origin = if (person != null && !person.isRoom) TdApi.MessageOriginUser(person.id) else TdApi.MessageOriginHiddenUser(author.ifEmpty { m.replyTo })
    }
    return reply
  }

  fun properties(m: MessageRow) = TdApi.MessageProperties().apply {
    val canChange = canRefer(m) && a.canWrite(m.chatId)
    canBeCopied = true
    canBeDeletedOnlyForSelf = true
    canBeSaved = true
    canBeReplied = canChange
    canBeEdited = canChange && canEdit(m)
    canGetViewers = m.chatId < 0 && m.outgoing && !m.service && a.groups.sharesReads(m.chatId)
    canBeDeletedForAllUsers = canChange && (m.outgoing || canModerate(m))
    customEmojiIds = LongArray(0)
  }

  private fun canEdit(m: MessageRow) = m.outgoing && m.media == null && m.stanzaId.isNotEmpty()
  private fun canModerate(m: MessageRow) = !m.outgoing && m.chatId < 0 && m.archiveId.isNotEmpty() && a.isModerator(m.chatId)

  // Дії користувача

  /** Для відповіді на [messageId]; null, якщо на нього відповісти не можна. */
  fun makeReply(chatId: Long, to: TdApi.InputMessageReplyTo?): Reply? {
    val q = to as? TdApi.InputMessageReplyToMessage ?: return null
    val m = store.message(chatId, q.messageId)?.takeIf(::canRefer) ?: return null
    val chosen = q.quote?.text?.let(Styling::encode).orEmpty().trim()
    val text = chosen.ifEmpty {
      val whole = m.media?.let { store.file(it.file)?.name } ?: m.text
      if (whole.length <= MAX_QUOTE) whole else whole.take(MAX_QUOTE).trimEnd().let { if (it.last().isHighSurrogate()) it.dropLast(1) else it } + "…"
    }
    return Reply(refOf(m), a.addressOf(m), text)
  }

  fun edit(m: MessageRow, content: TdApi.InputMessageContent?): Boolean {
    if (!canRefer(m) || !canEdit(m)) return false
    val text = (content as? TdApi.InputMessageText)?.text?.let(Styling::encode)?.trim().orEmpty()
    if (text.isEmpty()) return false
    if (text == m.text) return true
    store.setEdited(m, text, null, false, System.currentTimeMillis())
    store.addAlias(m.chatId, queue(m, OutboxRow.Kind.EDIT, m.stanzaId, text, m.text), m.stanzaId)
    emitEdited(m.chatId, m.id)
    return true
  }

  fun react(m: MessageRow, change: (List<String>) -> List<String>): Boolean {
    if (!canRefer(m)) return false
    val old = reactions(m).firstOrNull { it.sender == a.me.id }?.emojis.orEmpty()
    val new = change(old).filter(Annotations::isReaction).distinct()
    if (new == old) return true
    store.setReaction(m.chatId, refOf(m), a.me.id, new, System.currentTimeMillis(), m.encryption)
    queue(m, OutboxRow.Kind.REACT, refOf(m), new.joinToString("\n"), old.joinToString("\n"))
    emitReactions(m.chatId, m.id)
    return true
  }

  /** Просить прибрати повідомлення в усіх; локально його видаляє [Account]. */
  fun retract(m: MessageRow) {
    if (!m.outgoing || !canRefer(m)) return
    store.forgetOutbox(m.chatId, listOf(m.stanzaId, refOf(m)))
    queue(m, OutboxRow.Kind.RETRACT, refOf(m), "", "")
  }

  /** Чужі повідомлення, які прибирає модератор. Із чату вони зникнуть, коли про це оголосить кімната. */
  fun toModerate(chatId: Long, ids: LongArray) = ids.toList().mapNotNull { store.message(chatId, it) }.filter { canRefer(it) && canModerate(it) }

  private fun queue(m: MessageRow, kind: OutboxRow.Kind, target: String, value: String, before: String): String {
    val id = UUID.randomUUID().toString()
    val old = store.outbox(m.chatId, kind, target)
    store.setOutbox(OutboxRow(m.chatId, kind, target, id, value, old?.before ?: before, m.encryption))
    a.flushPending()
    return id
  }

  fun toSend(o: OutboxRow, peer: PeerRow): Outgoing = when (o.kind) {
    OutboxRow.Kind.EDIT -> {
      val m = store.byRef(o.chatId, o.target).firstOrNull { it.outgoing }
      Outgoing(peer.jid, o.stanzaId, peer.isRoom, o.value, reply = m?.let(::replyOf), replaces = o.target)
    }
    OutboxRow.Kind.REACT -> Outgoing(peer.jid, o.stanzaId, peer.isRoom, reactsTo = o.target, reactions = o.value.split('\n').filter { it.isNotEmpty() })
    OutboxRow.Kind.RETRACT -> Outgoing(peer.jid, o.stanzaId, peer.isRoom, retracts = o.target)
  }

  fun replyOf(m: MessageRow) = if (m.replyId.isEmpty()) null else Reply(m.replyId, m.replyTo, m.quote)

  /** Сервер відмовив: повертає попередній стан. */
  fun onRejected(o: OutboxRow) {
    store.removeOutbox(o.stanzaId)
    val m = store.byRef(o.chatId, o.target).firstOrNull() ?: return
    when (o.kind) {
      OutboxRow.Kind.EDIT -> { store.setEdited(m, o.before, null, false, System.currentTimeMillis()); emitEdited(m.chatId, m.id) }
      OutboxRow.Kind.REACT -> {
        store.setReaction(o.chatId, o.target, a.me.id, o.before.split('\n').filter { it.isNotEmpty() }, System.currentTimeMillis(), o.encryption)
        emitReactions(m.chatId, m.id)
      }
      OutboxRow.Kind.RETRACT -> {}
    }
  }

  private companion object {
    const val MAX_QUOTE = 300
  }
}
