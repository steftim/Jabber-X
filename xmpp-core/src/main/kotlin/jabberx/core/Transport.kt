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

/** Події з'єднання. Приходять у потоці бібліотеки, приймач сам переходить у CoreThread. */
interface TransportListener {
  fun onOnline(resumed: Boolean)
  fun onOffline(failure: ConnectFailure?)
  fun onRoster(items: List<RosterItem>)
  fun onPresence(jid: String, online: Boolean)
  fun onSubscriptionRequest(jid: String)
  fun onMessage(from: String, stanzaId: String, body: String, millis: Long)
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
