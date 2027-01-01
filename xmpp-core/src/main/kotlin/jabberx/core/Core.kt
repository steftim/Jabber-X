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

  /** Викликається в CoreThread. [canSleep]: про нові повідомлення сповістить шлюз, постійне з'єднання не потрібне. */
  fun interface AccountsListener {
    fun onAccountsChanged(hasAccounts: Boolean, canSleep: Boolean)
  }

  /** Вузол для шлюзу сповіщень (XEP-0357); порожній: шлюз не використовується. Змінюється лише в CoreThread. */
  internal var pushNode = ""
    private set
  private var reported: Pair<Boolean, Boolean>? = null

  /** Чому сервер не будитиме додаток; порожньо, якщо будитиме або ще невідомо. */
  @JvmStatic @Volatile var pushProblem = ""
    private set
  @JvmStatic @Volatile var isPushReady = false
    private set

  @JvmStatic
  fun setPush(node: String) = CoreThread.post {
    if (node != pushNode) {
      pushNode = node
      accounts.forEach { it.syncPush(false) }
      report(true)
    }
  }

  internal fun pushChanged() = report(true)

  private fun report(force: Boolean = false) {
    pushProblem = accounts.firstNotNullOfOrNull { it.pushProblem.ifEmpty { null } }.orEmpty()
    isPushReady = accounts.isNotEmpty() && accounts.all { it.isPushReady }
    val state = accounts.isNotEmpty() to isPushReady
    if (force || state != reported) listener?.onAccountsChanged(state.first, state.second)
    reported = state
  }

  @JvmStatic
  fun initialize(context: Context, listener: AccountsListener) {
    KeystoreVault.context = context.applicationContext
    AndroidSmackInitializer.initialize(context)
    wakeLock = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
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
    if (accounts.add(account)) report()
  }

  internal fun unregister(account: Account) {
    if (accounts.remove(account)) report()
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
  override fun onUploadLimit(bytes: Long) = relay { it.onUploadLimit(bytes) }
  override fun onGuard(guard: Guard, method: String) = relay { it.onGuard(guard, method) }
  override fun onRoster(items: List<RosterItem>) = relay { it.onRoster(items) }
  override fun onPresence(jid: String, online: Boolean) = relay { it.onPresence(jid, online) }
  override fun onSigned(jid: String, signed: String, status: String) = relay { it.onSigned(jid, signed, status) }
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
  override fun onBlocked(jids: Set<String>) = relay { it.onBlocked(jids) }
  override fun onJingle(request: JingleRequest, reply: (String?) -> Unit) = relay { it.onJingle(request, reply) }
  override fun onRoomSubject(room: String, subject: String) = relay { it.onRoomSubject(room, subject) }
  override fun onInvitation(room: String, from: String, reason: String, password: String, isDirect: Boolean) {
    Core.stayAwake(10_000)
    relay { it.onInvitation(room, from, reason, password, isDirect) }
  }
  override fun onBookmarks(bookmarks: List<Bookmark>, isAll: Boolean, areFeeds: Boolean) = relay { it.onBookmarks(bookmarks, isAll, areFeeds) }
  override fun onBookmarkRemoved(room: String) = relay { it.onBookmarkRemoved(room) }
  override fun onAvatar(jid: String, key: String, isVCard: Boolean) = relay { it.onAvatar(jid, key, isVCard) }
  override fun onDevices(scheme: Scheme, jid: String, devices: List<Int>) = relay { it.onDevices(scheme, jid, devices) }
  override fun onNotSent(stanzaId: String) = relay { it.onNotSent(stanzaId) }
}
