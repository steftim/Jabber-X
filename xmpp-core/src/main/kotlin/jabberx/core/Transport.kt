package jabberx.core

class RosterItem(val jid: String, val name: String, val subscribed: Boolean)

class Credentials(
  val jid: String, val password: String, val host: String, val port: Int, val certificate: String, val resource: String,
)

sealed interface ConnectFailure {
  /** Сервер відхилив ім'я або пароль: повторювати немає сенсу. */
  object BadCredentials : ConnectFailure
  class UntrustedCertificate(val sha256: String) : ConnectFailure
  class Other(val message: String) : ConnectFailure
}

/** Одна станза: повідомлення з текстом або лише позначка доставки чи прочитання. */
class ChatMessage(
  /** Співрозмовник, незалежно від напрямку. */
  val peer: String,
  /** Надіслано нами, зокрема з іншого пристрою. */
  val outgoing: Boolean,
  val stanzaId: String,
  /** Номер в архіві сервера (XEP-0313) або порожньо. */
  val archiveId: String,
  val body: String,
  val millis: Long,
  /** Надійшло не одразу: з архіву або з накопичених сервером. */
  val delayed: Boolean = false,
  val wantsReceipt: Boolean = false,
  val markable: Boolean = false,
  /** Співрозмовник отримав повідомлення з цим stanzaId. */
  val deliveredId: String = "",
  /** Прочитано все до повідомлення з цим stanzaId включно. */
  val displayedId: String = "",
)

/** Запит сторінки архіву. Порожній [before] означає найновішу сторінку, null означає рух уперед. */
class ArchiveQuery(val id: String, val with: String?, val after: String?, val before: String?, val startMillis: Long, val limit: Int)

/** Повідомлення завжди від старих до нових. [complete]: далі в напрямку запиту нічого немає. */
class ArchivePage(val messages: List<ChatMessage>, val first: String, val last: String, val complete: Boolean)

enum class ArchiveFailure {
  /** Сервер уже видалив повідомлення, від якого ми рахували. */
  EXPIRED,
  /** Сервер не має архіву або відмовив. */
  REFUSED,
  NO_ANSWER,
}

/** Події з'єднання. Приходять у потоці бібліотеки, приймач сам переходить у CoreThread. */
interface TransportListener {
  fun onOnline(resumed: Boolean)
  fun onOffline(failure: ConnectFailure?)
  fun onRoster(items: List<RosterItem>)
  fun onPresence(jid: String, online: Boolean)
  fun onSubscriptionRequest(jid: String)
  fun onMessage(message: ChatMessage)
  fun onArchivePage(queryId: String, page: ArchivePage)
  fun onArchiveFailed(queryId: String, failure: ArchiveFailure)
  /** Сервер підтвердив, що прийняв станзу. */
  fun onAccepted(stanzaId: String)
  fun onRejected(stanzaId: String, error: String)
  /** Станза не потрапила до черги з'єднання, її треба надіслати знову. */
  fun onNotSent(stanzaId: String)
}

/** З'єднання з XMPP-сервером. Методи не блокують. */
interface Transport {
  fun connect()
  fun sendMessage(to: String, stanzaId: String, body: String)
  fun sendDelivered(to: String, stanzaId: String)
  fun sendDisplayed(to: String, stanzaId: String)
  /** Відповідь приходить у [TransportListener.onArchivePage] або onArchiveFailed. */
  fun queryArchive(query: ArchiveQuery)
  fun addContact(jid: String, name: String)
  fun removeContact(jid: String)
  fun approveSubscription(jid: String)
  fun setActive(active: Boolean)
  /** Перевіряє, чи з'єднання живе; якщо ні, розриває його. */
  fun ping()
  /** Мережа змінилась: старе з'єднання вважається мертвим. */
  fun drop()
  fun close()

  fun interface Factory {
    fun create(credentials: Credentials, listener: TransportListener): Transport
  }
}
