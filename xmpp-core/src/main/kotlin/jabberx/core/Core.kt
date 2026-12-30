package jabberx.core

import android.content.Context
import android.os.PowerManager
import android.util.Log
import org.jivesoftware.smack.android.AndroidSmackInitializer

/** Спільний для всіх облікових записів стан ядра і зв'язок із системою Android. */
object Core {
  /** Для тестів підставляється інша реалізація. */
  @JvmField var transportFactory = Transport.Factory(::SmackTransport)
  @JvmField var webFactory = Web.Factory(::HttpsWeb)
  @JvmField var vault: PasswordVault = KeystoreVault

  private var wakeLock: PowerManager.WakeLock? = null
  private val accounts = LinkedHashSet<Account>()
  private var listener: AccountsListener? = null

  /** Повідомляє, чи потрібне постійне з'єднання. Викликається в CoreThread. */
  fun interface AccountsListener {
    fun onAccountsChanged(hasAccounts: Boolean)
  }

  @JvmStatic
  fun initialize(context: Context, listener: AccountsListener) {
    AndroidSmackInitializer.initialize(context)
    wakeLock = context.getSystemService(PowerManager::class.java)
      ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jabberx:connection")
      ?.apply { setReferenceCounted(false) }
    CoreThread.post { this.listener = listener }
  }

  /** Не дає процесору заснути, поки повідомлення не оброблено і сповіщення не показано. */
  fun stayAwake(millis: Long) {
    try {
      wakeLock?.acquire(millis)
    } catch (e: RuntimeException) {
      Log.w(TAG, "WakeLock: ${e.message}")
    }
  }

  /** Періодична перевірка з'єднань. Викликається за будильником, бо таймери процесу сплять разом із процесором. */
  @JvmStatic
  fun checkConnections() {
    stayAwake(20_000)
    CoreThread.post { accounts.forEach(Account::checkConnection) }
  }

  internal fun register(account: Account) {
    if (accounts.add(account) && accounts.size == 1) listener?.onAccountsChanged(true)
  }

  internal fun unregister(account: Account) {
    if (accounts.remove(account) && accounts.isEmpty()) listener?.onAccountsChanged(false)
  }
}

/** Переносить події транспорту в CoreThread. До появи [target] події накопичуються. */
class EventRelay : TransportListener {
  private var target: TransportListener? = null
  private val waiting = ArrayList<(TransportListener) -> Unit>()

  fun attach(listener: TransportListener) {
    target = listener
    val events = waiting.toList()
    waiting.clear()
    events.forEach { it(listener) }
  }

  /** Викликається першою; true означає, що подію вже оброблено. */
  var onConnectResult: ((ConnectFailure?, online: Boolean) -> Boolean)? = null

  private fun relay(event: (TransportListener) -> Unit) = CoreThread.post { target?.let(event) ?: waiting.add(event) }

  override fun onOnline(resumed: Boolean) = CoreThread.post {
    if (onConnectResult?.invoke(null, true) != true) target?.onOnline(resumed)
  }
  override fun onOffline(failure: ConnectFailure?) = CoreThread.post {
    if (onConnectResult?.invoke(failure, false) != true) target?.onOffline(failure)
  }
  override fun onRoster(items: List<RosterItem>) = relay { it.onRoster(items) }
  override fun onPresence(jid: String, online: Boolean) = relay { it.onPresence(jid, online) }
  override fun onSubscriptionRequest(jid: String) = relay { it.onSubscriptionRequest(jid) }
  override fun onMessage(message: ChatMessage) {
    Core.stayAwake(10_000)
    relay { it.onMessage(message) }
  }
  override fun onArchivePage(queryId: String, page: ArchivePage) {
    Core.stayAwake(10_000)
    relay { it.onArchivePage(queryId, page) }
  }
  override fun onArchiveFailed(queryId: String, failure: ArchiveFailure) = relay { it.onArchiveFailed(queryId, failure) }
  override fun onAccepted(stanzaId: String) = relay { it.onAccepted(stanzaId) }
  override fun onRejected(stanzaId: String, error: String) = relay { it.onRejected(stanzaId, error) }
  override fun onRoomJoined(room: String, nick: String, created: Boolean) = relay { it.onRoomJoined(room, nick, created) }
  override fun onRoomLeft(room: String, exit: RoomExit, reason: String) = relay { it.onRoomLeft(room, exit, reason) }
  override fun onOccupant(room: String, occupant: Occupant) = relay { it.onOccupant(room, occupant) }
  override fun onOccupantLeft(room: String, nick: String) = relay { it.onOccupantLeft(room, nick) }
  override fun onRoomSubject(room: String, subject: String) = relay { it.onRoomSubject(room, subject) }
  override fun onInvitation(room: String, from: String, reason: String, password: String) {
    Core.stayAwake(10_000)
    relay { it.onInvitation(room, from, reason, password) }
  }
  override fun onBookmarks(bookmarks: List<Bookmark>, isAll: Boolean) = relay { it.onBookmarks(bookmarks, isAll) }
  override fun onBookmarkRemoved(room: String) = relay { it.onBookmarkRemoved(room) }
  override fun onAvatar(jid: String, key: String, isVCard: Boolean) = relay { it.onAvatar(jid, key, isVCard) }
  override fun onNotSent(stanzaId: String) = relay { it.onNotSent(stanzaId) }
}
